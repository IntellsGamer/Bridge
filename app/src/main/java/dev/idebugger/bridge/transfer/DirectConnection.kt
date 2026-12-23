package dev.idebugger.bridge.transfer

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.NetworkRequest
import android.net.wifi.WifiAvailableChannel
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * ShareIt-style direct transfer: no router, no shared Wi-Fi, no internet.
 *
 * The sender creates a temporary network and the receiver joins it just
 * long enough to download the package:
 *  - [DirectMode.HOTSPOT]: WifiManager.startLocalOnlyHotspot() (API 26+).
 *    Android creates a temporary hotspot with a system-generated SSID and
 *    passphrase. Its IP is read live from the network interfaces, usually
 *    192.168.43.1, never assumed blindly.
 *  - [DirectMode.P2P]: WifiP2pManager.createGroup() (Wi-Fi Direct). The
 *    group owner exposes a WPA2 network (SSID "DIRECT-xy-DeviceName", group
 *    passphrase). Its IP is read live, usually 192.168.49.1. The receiver
 *    joins it as an ordinary Wi-Fi network, so no device address or WPS
 *    exchange is needed.
 *
 * Both networks are stopped as soon as the session ends (complete, cancel,
 * expiry or failure). The QR payload still holds only the session
 * descriptor plus, for a direct mode, the temporary network SSID and
 * passphrase. It never holds file content or the backup passphrase.
 */

enum class DirectMode(val wire: String) {
    SAME_WIFI("same-wifi"),
    HOTSPOT("hotspot"),
    P2P("p2p"),
    // 2.2.13: Auto is a sender-side default, not a transport. It
    // rates the phone and picks the fastest transport for it, then
    // falls back to the other one if that fails. It never goes on
    // the wire: a descriptor always carries the transport actually
    // used (hotspot, p2p or same-wifi).
    AUTO("auto");

    companion object {
        fun fromWire(value: String?): DirectMode =
            entries.firstOrNull { it.wire == value } ?: SAME_WIFI
    }
}

/** 2.2.9: the order the sender tries the direct transports in,
 * for a given default. Hotspot first by default; Wi-Fi Direct
 * first when the sender picked it as the default. Same-Wi-Fi is
 * not in the list: it is only a fallback when both fail, never a
 * chosen default. */
fun directTransportOrder(defaultMode: DirectMode): List<DirectMode> =
    if (defaultMode == DirectMode.P2P) listOf(DirectMode.P2P, DirectMode.HOTSPOT)
    else listOf(DirectMode.HOTSPOT, DirectMode.P2P)

/** 2.2.13: Auto rates the phone and picks the fastest transport
 * for it. Wi-Fi Direct gets a point for existing — it is faster
 * than the hotspot on 2.4 GHz too (measured 8 vs 2 MB/s to a
 * Tab A), because it negotiates the channel while the hotspot's
 * band is picked by the system and usually lands on 2.4 GHz —
 * and a point for 5 GHz, which it can land on when the phone
 * supports it. The hotspot gets a point for always being
 * available. The higher score goes first; the other is the
 * fallback when the first fails. */
fun autoTransportOrder(
    supports5GHz: Boolean,
    p2pAvailable: Boolean,
    // 2.2.51: the SDK level is a parameter (defaulting to the real
    // one) so unit tests can exercise both branches. In plain JUnit
    // Build.VERSION.SDK_INT is 0, which the old code read directly —
    // so the 2.2.46 Android 12-and-below rule fired in every test
    // and the P2P-first branch was untestable.
    sdkInt: Int = Build.VERSION.SDK_INT
): List<DirectMode> {
    // 2.2.46: Android 12 and below use the hotspot in Auto. Wi-Fi Direct
    // on those versions is slow to discover, slow to join, and drops
    // mid-transfer (measured on the Tab A and the Nokia G20); the hotspot
    // is slower on paper but actually finishes the transfer. P2P stays
    // the fallback if the hotspot fails to start.
    if (sdkInt <= Build.VERSION_CODES.S) {
        return listOf(DirectMode.HOTSPOT, DirectMode.P2P)
    }
    val directScore = (if (p2pAvailable) 2 else 0) +
        (if (p2pAvailable && supports5GHz) 1 else 0)
    val hotspotScore = 1
    return if (directScore > hotspotScore) listOf(DirectMode.P2P, DirectMode.HOTSPOT)
    else listOf(DirectMode.HOTSPOT, DirectMode.P2P)
}

/** Can this phone host a 5 GHz P2P group.
 *
 * 2.2.58: the real check. `is5GHzBandSupported` alone lies on some
 * 2.4 GHz-only phones (Nokia G20): the chipset reports 5 GHz even
 * though the phone cannot host a 5 GHz group. The proper check — the
 * one the AOSP Settings app uses for its 5 GHz hotspot toggle — is
 * to also ask for usable 5 GHz channels: `getUsableChannels` (API
 * 30+) returns an empty list on a 2.4 GHz-only phone, even when the
 * chipset check says true. So: chipset support AND at least one
 * usable 5 GHz channel in Wi-Fi Direct GO / SoftAP mode.
 *
 * The result is SAVED (bridge_prefs): when a check finds no 5 GHz,
 * that is remembered so the option stays greyed out. But it is NOT
 * locked forever — the check runs fresh every time a share starts,
 * and if a later share finds a 5 GHz channel, the saved flag is
 * cleared and 5 GHz is offered again (unlock). While a share is
 * running the result is held (the Send screen remembers it), and
 * it is re-checked on the next share. If the channels cannot be
 * read (permission, location off), the saved value is used.
 */
// WifiScanner.WIFI_BAND_5_GHZ_WITH_DFS is hidden from the public
// SDK; its value is 6. 5 GHz must include DFS for getUsableChannels.
private const val WIFI_BAND_5_GHZ_WITH_DFS = 6

private const val PREF_NO_5GHZ = "no_5ghz"

private fun loadNo5GHz(context: Context): Boolean =
    context.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE)
        .getBoolean(PREF_NO_5GHZ, false)

/** The saved 5 GHz answer, with no channel check. Safe to read
 * anywhere, including on app open — it never touches Wi-Fi, so
 * it cannot crash. */
fun savedSupports5GHz(context: Context): Boolean = !loadNo5GHz(context)

/** Whether Wi-Fi is on. The channel check is meaningless with
 * Wi-Fi off, so it is skipped then. */
fun isWifiEnabled(context: Context): Boolean = try {
    val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    wifiManager?.isWifiEnabled == true
} catch (_: Throwable) {
    false
}

/** Save the "no 5 GHz" flag. Public so the Send screen can grey
 * out 5 GHz when a 5 GHz group fails or comes up on 2.4 GHz,
 * and Settings can clear it again. */
fun saveNo5GHz(context: Context, no5GHz: Boolean) {
    context.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE).edit()
        .putBoolean(PREF_NO_5GHZ, no5GHz)
        .apply()
}

/** Clear the saved "no 5 GHz" flag, so 5 GHz is offered again.
 * For Settings, in case the detection was wrong. */
fun unlock5GHz(context: Context) = saveNo5GHz(context, false)

fun supports5GHzP2p(context: Context): Boolean {
    val wifiManager = try {
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    } catch (_: Throwable) {
        null
    } ?: return !loadNo5GHz(context)
    if (wifiManager.is5GHzBandSupported != true) {
        saveNo5GHz(context, true)
        return false
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        try {
            val channels = wifiManager.getUsableChannels(
                WIFI_BAND_5_GHZ_WITH_DFS,
                WifiAvailableChannel.OP_MODE_WIFI_DIRECT_GO or
                    WifiAvailableChannel.OP_MODE_SAP
            )
            val supports = channels.isNotEmpty()
            // Save the result. Finding 5 GHz now clears a previously
            // saved "no 5 GHz" (unlock); finding none saves it.
            saveNo5GHz(context, !supports)
            return supports
        } catch (_: Throwable) {
            // Channels unreadable — or the call itself missing on
            // this phone (NoSuchMethod / NoClassDef, an Error not
            // an Exception, which used to crash the app on launch).
            // Fall back to the saved value.
            return !loadNo5GHz(context)
        }
    }
    return !loadNo5GHz(context)
}

// 2.3.29: the Wi-Fi Direct group name. "DIRECT-xy-DeviceName":
// the DIRECT- prefix is required — Wi-Fi Direct itself
// enforces it, so dropping it does not work. The two random
// letters stay (the system's DIRECT-xy shape), and the tail is
// this phone's device name (the name in Settings), falling back
// to the model when no name is set. The receiver joins the exact
// network from the QR, so the name does not need to be unique.
// Trimmed so the whole SSID stays within the 32-byte limit.
fun p2pGroupName(context: Context): String {
    val deviceName = try {
        Settings.Global.getString(
            context.contentResolver, Settings.Global.DEVICE_NAME
        )
    } catch (_: Throwable) {
        null
    }?.trim().takeIf { !it.isNullOrBlank() } ?: Build.MODEL
    val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    val random = java.security.SecureRandom()
    val xy = (1..2).map { chars[random.nextInt(chars.length)] }.joinToString("")
    val prefix = "DIRECT-$xy-"
    // 2.3.31: the tail falls back in steps, never trimmed mid-word.
    // The SSID is 32 bytes and the prefix takes 10, so 22 bytes
    // are left for the tail. Device name if it fits, else the
    // model, else "Bridge" — which always fits.
    val maxTail = 32 - prefix.toByteArray(Charsets.UTF_8).size
    val name = when {
        deviceName.toByteArray(Charsets.UTF_8).size <= maxTail -> deviceName
        Build.MODEL.toByteArray(Charsets.UTF_8).size <= maxTail -> Build.MODEL
        else -> "Bridge"
    }
    return prefix + name
}

data class DirectNetworkInfo(
    val mode: DirectMode,
    val ssid: String,
    val passphrase: String,
    val hostIp: String,
    // 2.2.6: the group owner's P2P device address (its Wi-Fi Direct
    // MAC), so a receiver can join as a real P2P client with
    // WifiP2pManager.connect instead of as a legacy Wi-Fi station.
    // A legacy join never gets a usable IP from an Android 17
    // group, so the HTTP connect to the owner times out even though
    // Wi-Fi shows connected. Null for hotspot mode.
    val p2pDeviceAddress: String? = null,
    // 2.2.50: the group's live operating frequency in MHz (from
    // WifiP2pGroup.getFrequency), for the QR. 0 = unknown.
    val frequencyMHz: Int = 0
)

class DirectConnectionException(message: String) : Exception(message)

object DirectNetworkHelper {
    /** First site-local IPv4 on an interface in the given /24, or null. */
    fun ipInSubnet(prefix24: String): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { addr ->
                addr is Inet4Address && !addr.isLoopbackAddress &&
                    (addr.hostAddress ?: "").startsWith(prefix24)
            }?.hostAddress
    } catch (e: Exception) {
        null
    }

    /** Live IP of a local-only hotspot, usually 192.168.43.1. */
    fun hotspotIpAddress(): String? = ipInSubnet("192.168.43.")

    /** Live IP of a Wi-Fi Direct group owner, usually 192.168.49.1. */
    fun p2pIpAddress(): String? = ipInSubnet("192.168.49.")

    /** Every usable site-local IPv4 on this phone right now. */
    fun interfaceAddresses(): Set<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .mapNotNull { addr ->
                val ip = addr.hostAddress
                if (addr is Inet4Address && !addr.isLoopbackAddress && ip != null &&
                    (ip.startsWith("192.168.") || ip.startsWith("10.") ||
                        ip.startsWith("172."))) ip else null
            }.toSet()
    } catch (e: Exception) {
        emptySet()
    }

    /** Blocking wait (call off the main thread) for an address that
     * was not there before the hotspot or group started: the new
     * interface IS the direct network. BIShare's method. Guessing by
     * subnet (192.168.43.x) misses hotspots on other ranges, and the
     * first site-local address is often the mobile-data one instead.
     * Returns null after ~3.6s. */
    fun waitForNewAddressBlocking(before: Set<String>, tries: Int = 12): String? {
        repeat(tries) {
            interfaceAddresses().firstOrNull { it !in before }?.let { return it }
            try {
                Thread.sleep(300)
            } catch (_: InterruptedException) {
                return null
            }
        }
        return interfaceAddresses().firstOrNull { it !in before }
    }

    suspend fun waitForIp(getIp: () -> String?, tries: Int = 10): String? {
        repeat(tries) {
            getIp()?.let { return it }
            delay(500)
        }
        return getIp()
    }
}

/** Sender side: a temporary local-only hotspot. */
class LocalHotspotManager(context: Context) {
    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    // 2.2.12: the radio needs a moment to settle after a P2P group
    // or a previous hotspot is torn down. Starting immediately
    // fails with ERROR_GENERIC / ERROR_INCOMPATIBLE_MODE, which is
    // exactly the hotspot -> cancel -> Wi-Fi Direct -> hotspot
    // sequence: the first start hits a radio still in flux, and the
    // P2P fallback then fails too, so the whole setup reports "no
    // direct connection worked". Same resilience
    // WifiDirectManager.startGroup already has: close any stale
    // reservation, try, and retry once after a 1s settle.
    @SuppressLint("MissingPermission")
    suspend fun start(): DirectNetworkInfo {
        stop()
        var lastError: DirectConnectionException? = null
        for (attempt in 0..1) {
            try {
                return startOnce()
            } catch (e: DirectConnectionException) {
                lastError = e
                if (attempt == 0) {
                    stop()
                    delay(1000)
                    continue
                }
                throw e
            }
        }
        throw lastError ?: DirectConnectionException("hotspot failed to start")
    }

    @SuppressLint("MissingPermission")
    private suspend fun startOnce(): DirectNetworkInfo {
        // 1.0.7: no turn-Wi-Fi-on step. setWifiEnabled is a no-op for
        // regular apps on Android 10+, and a local-only hotspot brings
        // up its own access point whether Wi-Fi is on or off, so the
        // old step only wasted 1.5s and could not help.
        // 1.0.12: snapshot the addresses BEFORE the hotspot starts, so
        // the fresh one after it starts can be told apart from the
        // mobile-data address that was already there.
        val before = DirectNetworkHelper.interfaceAddresses()
        return suspendCancellableCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            try {
                wifiManager.startLocalOnlyHotspot(
                    object : WifiManager.LocalOnlyHotspotCallback() {
                        override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                            reservation = r
                            // Android 11+ (API 30): the local-only hotspot
                            // uses WPA3 SAE by default, and the old
                            // getWifiConfiguration() returns null for
                            // anything that is not None or WPA2_PSK, so
                            // the old code threw "no network name" on
                            // every modern phone and the hotspot never
                            // worked. Use getSoftApConfiguration() on
                            // API 30+, which is never null, and only
                            // fall back to the deprecated call below 30.
                            val ssid: String?
                            val pass: String?
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                val softAp = try {
                                    r.softApConfiguration
                                } catch (e: Exception) {
                                    null
                                }
                                // Android 13+: the SSID moved to wifiSsid
                                // and ssid is deprecated. wifiSsid prints
                                // the name in quotes when it is text.
                                ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    softAp?.wifiSsid?.toString()?.removeSurrounding("\"")
                                } else {
                                    softAp?.ssid
                                }
                                pass = softAp?.passphrase
                            } else {
                                val config = try {
                                    @Suppress("DEPRECATION")
                                    r.wifiConfiguration
                                } catch (e: Exception) {
                                    null
                                }
                                ssid = config?.SSID?.trim('"')
                                pass = config?.preSharedKey
                            }
                            if (ssid.isNullOrBlank() || pass.isNullOrBlank()) {
                                stop()
                                if (cont.isActive) {
                                    cont.resumeWithException(
                                        DirectConnectionException(
                                            "Hotspot started but Android gave no network name"
                                        )
                                    )
                                }
                                return
                            }
                            // Resolve the hotspot IP live, off the callback thread.
                            Thread {
                                // 1.0.12: the address that appeared after
                                // the hotspot started IS the hotspot. The
                                // old guess (192.168.43.x, then the first
                                // site-local address) gave the mobile-data
                                // address on Ilya's phone, 10.29.31.111.
                                val hostIp = DirectNetworkHelper.waitForNewAddressBlocking(before)
                                    ?: DirectNetworkHelper.hotspotIpAddress()
                                    ?: DirectNetworkHelper.ipInSubnet("192.168.")
                                    ?: TransferServer.localIpv4Address()
                                if (hostIp == null) {
                                    stop()
                                    if (cont.isActive) {
                                        cont.resumeWithException(
                                            DirectConnectionException(
                                                "Hotspot started but no local address was found"
                                            )
                                        )
                                    }
                                } else if (cont.isActive) {
                                    cont.resume(
                                        DirectNetworkInfo(
                                            DirectMode.HOTSPOT, ssid, pass, hostIp
                                        )
                                    )
                                }
                            }.also { it.isDaemon = true; it.start() }
                        }

                        override fun onStopped() {
                            reservation = null
                        }

                        override fun onFailed(reason: Int) {
                            val why = when (reason) {
                                WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
                                    "hotspot is not allowed on this device"
                                WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
                                    "Wi-Fi is in an incompatible mode"
                                WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL ->
                                    "no Wi-Fi channel is available"
                                WifiManager.LocalOnlyHotspotCallback.ERROR_GENERIC ->
                                    "hotspot failed to start"
                                else -> "hotspot failed (code $reason)"
                            }
                            if (cont.isActive) {
                                cont.resumeWithException(DirectConnectionException(why))
                            }
                        }
                    },
                    handler
                )
            } catch (e: SecurityException) {
                if (cont.isActive) {
                    cont.resumeWithException(
                        DirectConnectionException(
                            "Wi-Fi permission was denied, hotspot cannot start"
                        )
                    )
                }
            } catch (e: Exception) {
                if (cont.isActive) {
                    cont.resumeWithException(
                        DirectConnectionException("Hotspot failed: ${e.message}")
                    )
                }
            }
        }
    }

    fun stop() {
        try {
            reservation?.close()
        } catch (_: Exception) {
        }
        reservation = null
    }

    // 2.4.30: stale teardown only stops its own hotspot.
    fun stopIfSsid(expected: String?) {
        val current = try {
            @Suppress("DEPRECATION")
            reservation?.wifiConfiguration?.SSID?.trim('"')
        } catch (_: Exception) { null }
        if (expected != null && current != null && current == expected) stop() // fail closed
    }
}

/** Sender side: a Wi-Fi Direct group (fallback when the hotspot fails). */
class WifiDirectManager(context: Context) {
    private val appContext = context.applicationContext
    private val manager: WifiP2pManager? =
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    // 2.4.9: only ever remove a group we created, never
    // another app's P2P group.
    // 2.4.10: persisted so process death does not orphan
    // our group or make us remove someone else's.
    private var ownGroupName: String?
        get() = appContext.getSharedPreferences("bridge_p2p", Context.MODE_PRIVATE)
            .getString("own_group", null)
        set(v) {
            appContext.getSharedPreferences("bridge_p2p", Context.MODE_PRIVATE)
                .edit().apply { if (v == null) remove("own_group") else putString("own_group", v) }.commit()
        }

    /** 2.2.13: is Wi-Fi Direct available on this phone at all?
     * Auto uses it to rate the phone: no P2P, no Direct to pick. */
    fun isAvailable(): Boolean = manager != null

    // 2.4.12: compare current group to ours before remove.
    private suspend fun removeOwnGroup(
        mgr: WifiP2pManager, ch: WifiP2pManager.Channel
    ) {
        val own = ownGroupName ?: return
        val info = suspendCancellableCoroutine<android.net.wifi.p2p.WifiP2pGroup?> { cont ->
            try {
                mgr.requestGroupInfo(ch) { if (cont.isActive) cont.resume(it) }
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }
        if (info?.networkName == own) {
            try { mgr.removeGroup(ch, null) } catch (_: Exception) { }
        }
        ownGroupName = null
    }

    @SuppressLint("MissingPermission")
    suspend fun startGroup(requestedFreqMHz: Int? = null): DirectNetworkInfo {
        val mgr = manager
            ?: throw DirectConnectionException("Wi-Fi Direct is not available on this device")
        val ch = mgr.initialize(appContext, Looper.getMainLooper(), null)
            ?: throw DirectConnectionException("Wi-Fi Direct could not start")
        channel = ch
        // 2.2.48: the 2.2.44 prime is gone. It ran discoverPeers +
        // a 1s wait before createGroup to wake a lazy P2P stack,
        // but the sender already retries createGroup, and the
        // waits are suspected of breaking the invitation prompt.
        // 1.0.12: snapshot the addresses before the group starts, so
        // the fresh one after it starts can be told apart from the
        // mobile-data address that was already there.
        val beforeP2p = DirectNetworkHelper.interfaceAddresses()
        // Wi-Fi Direct needs Wi-Fi on, and createGroup fails BUSY if
        // a stale group is still around, which happens after a failed
        // hotspot attempt or a previous transfer. Clear any old group,
        // turn Wi-Fi on if it is off, then try, and retry once on BUSY.
        removeOwnGroup(mgr, ch)
        // 1.0.7: give the old group time to tear down. 500ms was short
        // enough that the next createGroup could hit a radio still in
        // flux and fail with ERROR instead of BUSY.
        delay(1000)
        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiManager != null && !wifiManager.isWifiEnabled) {
            try {
                @Suppress("DEPRECATION")
                wifiManager.isWifiEnabled = true
            } catch (_: Exception) { }
            delay(1500)
        }
        // 2.2.52: the group's operating frequency. The caller may
        // request one (the band switch). Otherwise 5 GHz (5180,
        // channel 36) when this phone supports it, else 2.4 GHz
        // channel 6 (2437) — 5 GHz is the default because that is
        // the whole point of Wi-Fi Direct speed, and a 2.4 GHz-only
        // receiver is handled by the sender's band switch / auto
        // downgrade, not by giving up 5 GHz for everyone. The
        // receiver scans only the frequency in the QR, instead of
        // all channels. The OS may still pick another frequency,
        // so the QR carries the LIVE value read back below, not
        // this request.
        val effectiveFreqMHz = requestedFreqMHz ?: run {
            if (supports5GHzP2p(appContext)) 5180 else 2437
        }
        // 2.2.51: the createGroup config needs an explicit network
        // name and passphrase — a config with nulls fails with
        // "network name should be non empty" (only the no-arg
        // createGroup generates them). The passphrase is random
        // each time; the name is fixed (see p2pGroupName).
        // 2.3.29: the name is now "DIRECT-xy-DeviceName" — the
        // DIRECT- prefix is required by Wi-Fi Direct itself, the
        // two random letters are the system's DIRECT-xy shape,
        // and the tail is the phone's device name.
        // 2.3.30: a device name longer than the 22 bytes left
        // after the prefix is not trimmed mid-word — the model
        // is used instead.
        val secureRandom = java.security.SecureRandom()
        fun randomAlphanumeric(n: Int): String {
            val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            return (1..n).map { chars[secureRandom.nextInt(chars.length)] }.joinToString("")
        }
        val groupConfig = WifiP2pConfig.Builder()
            .setNetworkName(p2pGroupName(appContext))
            .setPassphrase(randomAlphanumeric(16))
            .apply {
                // setGroupOperatingFrequency is API 29+; older devices
                // get an unpinned group (the framework picks).
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setGroupOperatingFrequency(effectiveFreqMHz)
                }
            }.build()
        var lastError: DirectConnectionException? = null
        for (attempt in 0..1) {
            try {
                suspendCancellableCoroutine<Unit> { cont ->
                    mgr.createGroup(
                        ch, groupConfig,
                        object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                if (cont.isActive) cont.resume(Unit)
                            }

                            override fun onFailure(reason: Int) {
                                val why = when (reason) {
                                    WifiP2pManager.BUSY -> "Wi-Fi Direct is busy"
                                    WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct is not supported"
                                    WifiP2pManager.ERROR -> "Wi-Fi Direct group failed to start"
                                    else -> "Wi-Fi Direct group failed (code $reason)"
                                }
                                if (cont.isActive) {
                                    cont.resumeWithException(DirectConnectionException(why))
                                }
                            }
                        }
                    )
                }
                lastError = null
                break
            } catch (e: DirectConnectionException) {
                lastError = e
                // 1.0.7: retry once on any failure, not just BUSY. After
                // a failed hotspot attempt the radio can still be
                // settling, and createGroup then fails with ERROR even
                // though a retry a second later works.
                if (attempt == 0) {
                    removeOwnGroup(mgr, ch)
                    delay(1000)
                    continue
                }
                throw e
            }
        }
        lastError?.let { throw it }
        // 2.2.23: createGroup onSuccess only means the request was
        // accepted, not that the group actually formed and is
        // beaconing. The docs say to confirm group formation with
        // requestConnectionInfo. Poll it until this phone is the
        // group owner. If it never confirms, the group did not
        // really start — throw instead of showing a QR for a group
        // that is not in the Wi-Fi list.
        var isOwner = false
        for (attempt in 0..9) {
            isOwner = suspendCancellableCoroutine<Boolean> { cont ->
                mgr.requestConnectionInfo(ch) { info ->
                    if (cont.isActive) cont.resume(info?.isGroupOwner == true)
                }
            }
            if (isOwner) break
            if (attempt < 9) delay(500)
        }
        if (!isOwner) {
            stop()
            throw DirectConnectionException("Wi-Fi Direct group did not start")
        }
        // 2.2.12: the group can exist before its info is queryable —
        // createGroup succeeded but requestGroupInfo still returns
        // null right after a radio in flux, which is the second half
        // of the hotspot -> Wi-Fi Direct -> hotspot failure. Ask once
        // more after a short wait before giving up.
        // 2.2.22: the group can also exist before its OWNER address
        // is queryable — the group is there but the owner field is
        // still empty, so the QR carries no device address and the
        // receiver never even tries the P2P connect. Keep asking
        // until the owner address is there, a few times, before
        // giving up and falling back to a QR without it.
        var group: WifiP2pGroup? = null
        for (attempt in 0..2) {
            group = suspendCancellableCoroutine<WifiP2pGroup?> { cont ->
                mgr.requestGroupInfo(
                    ch
                ) { info ->
                    if (cont.isActive) cont.resume(info)
                }
            }
            if (group != null && !group.owner?.deviceAddress.isNullOrBlank()) break
            if (attempt < 2) delay(500)
        }
        group ?: throw DirectConnectionException("Wi-Fi Direct group has no network info")
        val ssid = group.networkName
        val pass = group.passphrase
        // 2.2.50: the live operating frequency. Do not trust the
        // requested value — the OS may pick another channel.
        val freqMHz = group.frequency
        if (ssid.isNullOrBlank() || pass.isNullOrBlank()) {
            stop()
            throw DirectConnectionException("Wi-Fi Direct group gave no network name")
        }
        // 1.0.12: same before/after diff as the hotspot. The group
        // owner's address is the one that appears when the group starts.
        // 2.2.23: the host IP must be the P2P owner address. The old
        // chain fell back to ipInSubnet("192.168.") and
        // localIpv4Address(), which can return the home Wi-Fi or
        // mobile-data address when the group never actually formed —
        // that masked the failure and produced a QR for a group that
        // is not there. Now only a live 192.168.49.x P2P address
        // counts; otherwise throw so setupDirect falls back to the
        // hotspot with a clear warning.
        val hostIp = DirectNetworkHelper.waitForIp(DirectNetworkHelper::p2pIpAddress)
            ?: DirectNetworkHelper.waitForNewAddressBlocking(beforeP2p)
                ?.takeIf { it.startsWith("192.168.49.") }
            ?: throw DirectConnectionException("Wi-Fi Direct started but no local address was found")
        // 2.2.6: the group owner's P2P device address, so a receiver
        // can join as a real P2P client. The sender IS the owner, so
        // the owner's address is this phone's P2P address.
        val ownerAddress = group.owner?.deviceAddress?.takeIf { it.isNotBlank() }
        ownGroupName = ssid
        return DirectNetworkInfo(DirectMode.P2P, ssid, pass, hostIp, ownerAddress, freqMHz)
    }

    // 2.4.30: stale teardown only stops its own group.
    fun stopIfGroup(expected: String?) {
        if (expected != null && ownGroupName != expected) return
        stop()
    }

    fun stop() {
        val mgr = manager
        val ch = channel
        val own = ownGroupName
        if (mgr != null && ch != null && own != null) {
            // 2.4.11: only remove if current group IS ours.
            try {
                mgr.requestGroupInfo(ch) { info ->
                    if (info?.networkName == own) {
                        try { mgr.removeGroup(ch, null) } catch (_: Exception) { }
                    }
                    ownGroupName = null
                }
            } catch (_: Exception) {
                ownGroupName = null
            }
        }
        channel = null
    }

    /** 2.2.30: stop the group AND wait until it is actually gone.
     * removeGroup is async — it only requests the teardown, and the
     * radio can still be in P2P mode seconds later. The old stop()
     * + fixed delay was not enough: after switching to Wi-Fi Direct,
     * the hotspot would never start until the app was closed, because
     * the group was still holding the radio. This polls
     * requestGroupInfo until it returns null (group gone) or times
     * out, so the caller knows the radio is really free. */
    suspend fun stopAndWait(timeoutMs: Long = 5000L) {
        val mgr = manager
        val ch = channel
        if (mgr == null || ch == null) {
            channel = null
            return
        }
        removeOwnGroup(mgr, ch)
        channel = null
        // Poll until the group is gone. requestGroupInfo returns null
        // once there is no group. Give it up to timeoutMs.
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val gone = suspendCancellableCoroutine<Boolean> { cont ->
                try {
                    mgr.requestGroupInfo(ch) { info ->
                        if (cont.isActive) cont.resume(info == null)
                    }
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(true)
                }
            }
            if (gone) return
            delay(250)
        }
    }
}

/**
 * Receiver side, 2.2.6: join a Wi-Fi Direct group as a real P2P
 * client, the way Quick Share does, instead of as a legacy Wi-Fi
 * station through WifiNetworkSpecifier.
 *
 * A legacy join only associates at layer 2. On an Android 17 group
 * owner the client never gets a usable IP, so the HTTP connect to
 * the owner times out even though Wi-Fi shows connected, and even
 * with mobile data off, so it is not a routing problem. A real P2P
 * client negotiates through WPS, the group becomes the phone's
 * active Wi-Fi, and WifiP2pInfo hands back the owner's real
 * address, so a plain socket to it just works. The receiver only
 * needs the owner's P2P device address, which the sender puts in
 * the QR (DirectNetworkInfo.p2pDeviceAddress).
 *
 * The connection stays up until [release] is called. The caller
 * falls back to the specifier join when the descriptor has no
 * device address (an old QR) or this connect fails.
 */
class P2pClient(context: Context) {
    private val appContext = context.applicationContext
    private val manager: WifiP2pManager? =
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    @Volatile private var joinedSsid: String? = null

    /**
     * One single-shot connect() with the given config, then wait on
     * the connection-changed broadcast for the group owner's IP.
     * Shared by both join paths below: the credential fast join
     * (primary) and the MAC direct connect (last resort). No
     * discovery anywhere around it — see 2.2.49. Throws on failure
     * or timeout.
     *
     * 2.2.32: connect DIRECTLY first, like Quick Share. The QR
     * already carries the sender's P2P device address, so there is
     * no need to wait for a discovery scan to find it — the old
     * code sat on discoverPeers until the peer appeared, and that
     * scan is what ate the 30s. Quick Share skips the scan the
     * same way: it learns the peer over Bluetooth and connects
     * straight to the known address, and the framework negotiates
     * the group join. (2.2.49: the discovery fallback this paragraph
     * used to promise is gone — discovery around the connect is what
     * starved the Provision Discovery exchange, so a failed direct
     * connect now just fails.)
     *
     * 2.2.47: the 2.2.44 credential join is gone. It connected, but
     * it did not promote the group to the phone's active Wi-Fi (no
     * Wi-Fi icon), so the transfer crawled and dropped mid-transfer
     * — every version since 2.2.44 made it worse. Back to the MAC
     * direct connect first, the 2.2.33 behaviour that made Android
     * 17 instant.
     * 2.2.48: the 2.2.43 retries are gone too — one direct try,
     * then the discovery fallback, exactly like 2.2.33.
     * 2.2.49: NO discovery around the connect at all. Web research
     * (AOSP WifiP2pServiceImpl): the framework rejects discovery
     * during group creation — "Discovery will break negotiation".
     * One connect(), then wait on the connection-changed broadcast
     * up to the 120s framework deadline. No parallel scan, no
     * 2s ticks, no discovery fallback, no removeGroup preamble.
     * The credential join stays reverted; MAC only, like 2.2.33.
     * 2.2.50: the credential fast join is PRIMARY again (see
     * connectWithCredentials). Research verdict: the MAC+PBC path
     * cannot be made fast — random Search/Listen rendezvous plus
     * WPS, no API knob — while the credential join goes through
     * AOSP's CONNECTION_FAST branch: no Provision Discovery, no GO
     * negotiation, no WPS. The 2.2.44 no-icon/slow problem is
     * addressed by the 2.2.46 P2P pin, which binds the transfer to
     * the group network. Both paths go through connectOnce.
     */
    @SuppressLint("MissingPermission")
    private suspend fun connectOnce(
        config: WifiP2pConfig,
        timeoutMs: Long
    ): String {
        val mgr = manager
            ?: throw DirectConnectionException("Wi-Fi Direct is not available on this device")
        val ch = mgr.initialize(appContext, Looper.getMainLooper(), null)
            ?: throw DirectConnectionException("Wi-Fi Direct could not start")
        channel = ch
        // 2.2.49: no removeGroup preamble. The 500ms wait was not a
        // state guarantee, and it left a window where discovery could
        // re-arm. A stale group surfaces as BUSY on connect() instead.
        return try {
            withTimeout(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    var connectStarted = false
                    // 2.2.49: one direct try, no discovery anywhere
                    // around it. Web research (AOSP WifiP2pServiceImpl):
                    // the framework rejects discovery during group
                    // creation — "Discovery will break negotiation" —
                    // because the Provision Discovery exchange needs
                    // the radios to rendezvous on a social channel.
                    // Our parallel scans, 2s ticks and re-scans kept
                    // the radio channel-hopping, so the GO never got
                    // the request and never showed the prompt.
                    fun startConnect() {
                        if (connectStarted) return
                        connectStarted = true
                        mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                // The connection broadcast is the real
                                // signal; nothing to do here but wait.
                            }

                            override fun onFailure(reason: Int) {
                                // Terminal event — one try only, no
                                // discovery fallback. A failed direct
                                // connect means the group is not up or
                                // the radio is busy; scanning for it
                                // would only starve the next attempt.
                                val why = when (reason) {
                                    WifiP2pManager.BUSY -> "Wi-Fi Direct is busy"
                                    WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct is not supported"
                                    WifiP2pManager.ERROR -> "Wi-Fi Direct connection failed"
                                    else -> "Wi-Fi Direct connection failed (code $reason)"
                                }
                                if (cont.isActive) {
                                    cont.resumeWithException(DirectConnectionException(why))
                                }
                            }
                        })
                    }
                    val filter = IntentFilter().apply {
                        addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                    }
                    val recv = object : BroadcastReceiver() {
                        override fun onReceive(ctx: Context?, intent: Intent?) {
                            when (intent?.action) {
                                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                                    val netInfo = intent.getParcelableExtra<NetworkInfo>(
                                        WifiP2pManager.EXTRA_NETWORK_INFO
                                    )
                                    if (netInfo?.isConnected != true) return
                                    mgr.requestConnectionInfo(ch) { info ->
                                        val host = info?.groupOwnerAddress?.hostAddress
                                        if (host.isNullOrBlank()) {
                                            if (cont.isActive) {
                                                cont.resumeWithException(
                                                    DirectConnectionException(
                                                        "Wi-Fi Direct connected but the sender gave no address"
                                                    )
                                                )
                                            }
                                        } else {
                                            if (cont.isActive) cont.resume(host)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    receiver = recv
                    appContext.registerReceiver(recv, filter)
                    cont.invokeOnCancellation {
                        try {
                            appContext.unregisterReceiver(recv)
                        } catch (_: Exception) { }
                        receiver = null
                        try {
                            mgr.cancelConnect(ch, null)
                        } catch (_: Exception) { }
                    }
                    // 2.2.49: ONE connect, then wait on the broadcast.
                    // No discovery, no ticks, no scans — connect()
                    // stops discovery itself, and an explicit
                    // stopPeerDiscovery would flush the peer table.
                    // The framework deadline is 120s; the GO prompt
                    // needs that long to be seen and answered.
                    startConnect()
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw DirectConnectionException("Wi-Fi Direct connection timed out")
        } finally {
            // The receiver only served the handshake. Unregister it
            // on every path, success included: resumeWithException
            // does not run invokeOnCancellation, so without this the
            // receiver leaks on a failed connect. The P2P connection
            // itself stays up until release() removes the group.
            try {
                receiver?.let { appContext.unregisterReceiver(it) }
            } catch (_: Exception) { }
            receiver = null
        }
    }

    /** 2.2.49: MAC direct connect (2.2.33 behaviour) — the last
     * resort. One try, no discovery, 120s broadcast wait.
     */
    @SuppressLint("MissingPermission")
    suspend fun connect(
        deviceAddress: String,
        timeoutMs: Long = 120_000
    ): String {
        val config = WifiP2pConfig().apply {
            this.deviceAddress = deviceAddress
            wps.setup = WpsInfo.PBC
        }
        return connectOnce(config, timeoutMs)
    }

    /** 2.2.50: credential fast join — the primary path. The QR
     * carries the group's SSID, passphrase and live frequency, so
     * this goes through AOSP's CONNECTION_FAST branch: no Provision
     * Discovery, no GO negotiation, no WPS, no prompt — just a
     * normal Wi-Fi join, on one frequency when frequencyMHz > 0.
     * 15s budget: a join that needs longer is a failed join.
     */
    @SuppressLint("MissingPermission")
    suspend fun connectWithCredentials(
        ssid: String,
        passphrase: String,
        frequencyMHz: Int,
        timeoutMs: Long = 15_000
    ): String {
        val config = WifiP2pConfig.Builder()
            .setNetworkName(ssid)
            .setPassphrase(passphrase)
            .enablePersistentMode(false)
            .apply {
                // setGroupOperatingFrequency is API 29+; older devices
                // scan all frequencies.
                if (frequencyMHz > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setGroupOperatingFrequency(frequencyMHz)
                }
            }
            .build()
        joinedSsid = ssid
        return connectOnce(config, timeoutMs)
    }

    /** 2.2.46: the Network behind the P2P group, so the download can be
     * pinned to it. The credential join (2.2.44) connects but does not
     * promote the group to the phone's active Wi-Fi (no Wi-Fi icon), so
     * plain connections ride the routing table unpinned — slow, and the
     * link drops mid-transfer. Find the network whose link properties
     * hold a 192.168.49.x address. Null when it cannot be found; the
     * caller then falls back to plain connections. */
    fun p2pNetwork(): Network? {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return null
        return try {
            cm.allNetworks.firstOrNull { net ->
                val props = try {
                    cm.getLinkProperties(net)
                } catch (_: Exception) {
                    null
                }
                props?.linkAddresses?.any {
                    it.address.hostAddress?.startsWith("192.168.49.") == true
                } == true
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Tear the P2P connection down and stop listening. */
    fun release() {
        try {
            receiver?.let { appContext.unregisterReceiver(it) }
        } catch (_: Exception) { }
        receiver = null
        try {
            val mgr = manager
            val ch = channel
            val joined = joinedSsid
            if (mgr != null && ch != null && joined != null) {
                mgr.requestGroupInfo(ch) { info ->
                    if (info?.networkName == joined) {
                        try { mgr.removeGroup(ch, null) } catch (_: Exception) { }
                    }
                }
            }
            joinedSsid = null
        } catch (_: Exception) { }
        channel = null
    }
}

/**
 * Receiver side: join a temporary direct network (hotspot or Wi-Fi Direct
 * group) just long enough to download, then release it and restore the
 * previous Wi-Fi. Uses WifiNetworkSpecifier (API 29+); on older Android
 * the direct modes are unavailable and the caller must fall back.
 */
class DirectNetworkJoiner(context: Context) {
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var network: Network? = null

    @SuppressLint("MissingPermission")
    suspend fun join(ssid: String, passphrase: String, timeoutMs: Long = 30_000): Network {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw DirectConnectionException(
                "Direct connection needs Android 10 or later on this device"
            )
        }
        // 1.0.32: clear any previous join first (BIShare does the same),
        // so a re-join after a lost network does not leave a stale
        // callback registered alongside the new one.
        release()
        // 2.2.3: try WPA2 first, then WPA3. Android 17's local-only
        // hotspot (and its Wi-Fi Direct group) is WPA3-SAE only, so a
        // WPA2 passphrase specifier sees the "androidshare_xxxx"
        // network but can never join it — the receiver tries and
        // fails. Android 13's hotspot is WPA2/WPA3 transitional, so
        // WPA2 still works there and stays first. A wrong-security
        // attempt ends fast (auth failure -> onUnavailable), so the
        // fallback does not double the wait. Each specifier is built
        // inside the try, so a WPA3 build failure cannot break the
        // WPA2 attempt that already ran.
        val attempts = listOf("WPA2", "WPA3")
        var lastError: Exception? = null
        for (security in attempts) {
            try {
                val specifier = when (security) {
                    "WPA3" -> WifiNetworkSpecifier.Builder()
                        .setSsid(ssid).setWpa3Passphrase(passphrase).build()
                    else -> WifiNetworkSpecifier.Builder()
                        .setSsid(ssid).setWpa2Passphrase(passphrase).build()
                }
                return requestOnce(specifier, timeoutMs)
            } catch (e: Exception) {
                lastError = e
                // The failed attempt's callback is released here, so
                // the next attempt starts clean.
                release()
            }
        }
        throw lastError ?: DirectConnectionException(
            "Could not join the sender network, move closer and retry"
        )
    }

    /** One join attempt with a single specifier. Registers a fresh
     * callback and waits for onAvailable/onUnavailable. */
    @SuppressLint("MissingPermission")
    private suspend fun requestOnce(specifier: WifiNetworkSpecifier, timeoutMs: Long): Network {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        return suspendCancellableCoroutine { cont ->
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(net: Network) {
                    network = net
                    try {
                        connectivityManager.bindProcessToNetwork(net)
                    } catch (_: Exception) {
                    }
                    if (cont.isActive) cont.resume(net)
                }

                override fun onUnavailable() {
                    if (cont.isActive) {
                        cont.resumeWithException(
                            DirectConnectionException(
                                "Could not join the sender network, move closer and retry"
                            )
                        )
                    }
                }

                // 1.0.32: the receiver network can go away after joining
                // (the tablet drops the no-internet hotspot and falls back
                // to home Wi-Fi). BIShare has this handler and tells its
                // app layer; Bridge did not, so it kept using a dead
                // network, swept nowhere, and blamed the sender. Clear
                // the stored network so the transfer re-joins instead.
                // The callback stays registered, so if the system
                // reconnects, onAvailable fires again and re-binds.
                override fun onLost(net: Network) {
                    if (network == net) {
                        network = null
                        try {
                            connectivityManager.bindProcessToNetwork(null)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            callback = cb
            try {
                connectivityManager.requestNetwork(request, cb, timeoutMs.toInt())
            } catch (e: SecurityException) {
                if (cont.isActive) {
                    cont.resumeWithException(
                        DirectConnectionException(
                            "Wi-Fi permission was denied, cannot join the sender network"
                        )
                    )
                }
            } catch (e: Exception) {
                if (cont.isActive) {
                    cont.resumeWithException(
                        DirectConnectionException("Could not join the sender network: ${e.message}")
                    )
                }
            }
            cont.invokeOnCancellation { release() }
        }
    }

    /** The network this joiner is currently joined to, or null when
     * it has not joined one (same-Wi-Fi mode). The HTTP client opens
     * its connections on this network directly, instead of relying
     * only on the process-wide bind. */
    fun joinedNetwork(): Network? = network

    /** The receiver's own address on the joined network, or null when
     * it has not joined one. Shown in the failure message so the next
     * failure says which network the receiver was actually on. */
    fun ownAddress(): String? {
        val (base, self) = ownSubnet() ?: return null
        return "$base.$self"
    }

    /** Candidate addresses for the sender on the joined network, in
     * order: the DHCP server, the default route gateway, and the
     * first address of the receiver's own subnet (a hotspot host is
     * almost always .1). The DHCP server and gateway are missing on
     * some devices, so the derived .1 is the fallback that does not
     * depend on them. */
    /** The receiver's own IPv4 link address on the joined network,
     * or null when there is no joined network or no address yet. */
    private fun ownLinkAddress(): LinkAddress? {
        val net = network ?: return null
        val props = try {
            connectivityManager.getLinkProperties(net)
        } catch (_: Exception) {
            null
        } ?: return null
        return props.linkAddresses.firstOrNull { it.address is Inet4Address }
    }

    fun candidateHosts(): List<String> {
        val net = network ?: return emptyList()
        val props = try {
            connectivityManager.getLinkProperties(net)
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        val out = mutableListOf<String>()
        props.dhcpServerAddress?.hostAddress?.let { out.add(it) }
        props.routes.firstOrNull { it.isDefaultRoute }?.gateway?.hostAddress?.let { out.add(it) }
        val link = ownLinkAddress()
        if (link != null) {
            gatewayFromLinkAddress(link)?.let { out.add(it) }
        }
        return out.distinct()
    }

    /** The receiver's own /24 on the joined network, as (base, self):
     * e.g. ("192.168.43", 5) for 192.168.43.5. The sweep probes the
     * rest of the /24 when no candidate host answered. Null when
     * there is no joined network, so same-Wi-Fi never sweeps. */
    fun ownSubnet(): Pair<String, Int>? {
        val link = ownLinkAddress() ?: return null
        val parts = link.address.hostAddress?.split(".") ?: return null
        if (parts.size != 4) return null
        val self = parts[3].toIntOrNull() ?: return null
        return parts.take(3).joinToString(".") to self
    }

    /** First address of the subnet the receiver sits on. A hotspot
     * host is almost always .1 of its own subnet. */
    private fun gatewayFromLinkAddress(link: LinkAddress): String? {
        return try {
            val addr = link.address as? Inet4Address ?: return null
            val bytes = addr.address.copyOf()
            var bits = link.prefixLength
            for (i in bytes.indices) {
                val keep = minOf(8, maxOf(0, bits))
                val mask = if (keep == 0) 0 else (0xFF shl (8 - keep)) and 0xFF
                bytes[i] = (bytes[i].toInt() and mask).toByte()
                bits -= 8
            }
            bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() + 1).toByte()
            InetAddress.getByAddress(bytes).hostAddress
        } catch (_: Exception) {
            null
        }
    }

    /** Polls briefly for at least one candidate host, because the
     * link properties can lag the onAvailable callback while DHCP is
     * still finishing. Returns what there is, possibly empty. */
    suspend fun waitForCandidates(timeoutMs: Long = 5_000): List<String> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val found = candidateHosts()
            if (found.isNotEmpty()) return found
            delay(250)
        }
        return candidateHosts()
    }

    /** Always called after success or failure: release the direct network. */
    fun release() {
        try {
            connectivityManager.bindProcessToNetwork(null)
        } catch (_: Exception) {
        }
        try {
            callback?.let { connectivityManager.unregisterNetworkCallback(it) }
        } catch (_: Exception) {
        }
        callback = null
        network = null
    }
}
