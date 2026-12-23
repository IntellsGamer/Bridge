package dev.idebugger.bridge.transfer

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.UUID

// 2.1.0: Bluetooth handshake. The hotspot and Wi-Fi Direct both
// failed for Ilya with no clear reason, so the two phones now swap
// addresses over Bluetooth instead of trusting one guessed IP in a
// QR. Bluetooth is only the handshake: the files still travel over
// Wi-Fi, which is fast. The receiver tries every address the sender
// reports, and the first one whose server answers wins — that try
// is the "ping", and it also proves whether the Wi-Fi link itself
// works at all. A raw ICMP ping needs root on Android, so the ping
// here is a real TCP connect to the sender's server port, which is
// the connection that matters anyway.
// 2.2.0: insecure RFCOMM (Bada / Quick Share). The secure variants
// pop a pairing dialog; insecure skips it, so there is one less tap
// and one less failure mode. The token in the hello is the only gate,
// which is already how the QR works, so the posture is unchanged.
// Files are never sent over Bluetooth — it is far too slow for that.

/** The RFCOMM service both sides use. Fixed, so any Bridge sender
 * and any Bridge receiver find each other. */
val BRIDGE_BT_UUID: UUID = UUID.fromString("7e3f9a2b-4c1d-4e8f-a5b6-9c0d1e2f3a4b")
const val BRIDGE_BT_SERVICE_NAME = "Bridge"

/** What the two phones swap over Bluetooth: every IPv4 address
 * each side has, plus what the receiver needs to reach the sender's
 * server. The receiver's hello carries only its addresses (it has
 * no session yet); the sender reads just the ips from it. */
@Serializable
data class BluetoothHello(
    val v: Int = 1,
    val ips: List<String> = emptyList(),
    val port: Int = 0,
    val token: String = "",
    val session: String = "",
    val senderName: String? = null,
    val expiresAt: Long = 0L,
    // 2.3.43: protocol v2 session key, sender hello only, sent
    // only after the sender user confirms the receiver.
    val key: String = ""
) {
    fun toJson(): String = Json.encodeToString(this)
    companion object {
        fun fromJson(raw: String): BluetoothHello? = try {
            val h = Json { ignoreUnknownKeys = true }.decodeFromString<BluetoothHello>(raw)
            if (h.v != 1) null else h.copy(
                senderName = h.senderName
                    ?.let { BluetoothHandshake.stripIdentity(it) }
                    ?.takeIf { it.isNotBlank() }
            )
        } catch (_: Exception) {
            null
        }
    }
}

/** Every IPv4 address this phone has, on any interface: Wi-Fi,
 * hotspot, Wi-Fi Direct, anything. Loopback is left out. The
 * sender's server listens on 0.0.0.0, so it answers on all of
 * these — the receiver just has to find one it can reach. */
fun localIpv4Addresses(): List<String> {
    val out = mutableListOf<String>()
    try {
        val ifs = NetworkInterface.getNetworkInterfaces() ?: return out
        for (iface in Collections.list(ifs)) {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in Collections.list(iface.inetAddresses)) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    addr.hostAddress?.let { out.add(it) }
                }
            }
        }
    } catch (_: Exception) {
    }
    return out.distinct()
}

/** Runtime permissions for Bluetooth, by API level. Below Android
 * 12 the classic permissions are install-time and only location is
 * asked at runtime (for discovery). Android 12+ needs the three
 * nearby-devices Bluetooth permissions instead. */
fun bluetoothPermissions(): Array<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_ADVERTISE
        )
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

/** The order the receiver tries hosts for the manifest: the
 * addresses Bluetooth gave us first (they are the sender's real
 * addresses, not guesses), then the joiner's usual guesses, then
 * the QR's host. Duplicates and blanks are dropped. */
fun manifestCandidates(
    extraHosts: List<String>,
    joinerCandidates: List<String>,
    qrHost: String
): List<String> =
    (extraHosts + joinerCandidates + qrHost).distinct().filter { it.isNotBlank() }

object BluetoothHandshake {
    /** Identity display only: bidi controls + ZWNJ/ZWJ. Filenames keep theirs. */
    fun stripIdentity(name: String): String =
        // 2.3.81: a name carrying bidi controls is dropped whole,
        // not cleaned into a plausible-looking identity.
        if (name.any { it.code in 0x202A..0x202E || it.code in 0x2066..0x2069 }) ""
        else name.filter { it.code !in setOf(0x200B, 0x200C, 0x200D, 0x200E, 0x200F, 0x2060, 0xFEFF, 0x00AD, 0x180E) }

    /** How long a Bluetooth socket waits for the other side to
     * answer, so a stuck peer cannot hang the handshake forever. */
    const val SOCKET_TIMEOUT_MS = 30_000L

    /** One hello each way over the socket, as a JSON line. The
     * server writes first so the two sides never both wait to
     * read. Returns the peer's hello, or null. */
    /** 2.3.43: bounded line read. An unbounded readLine let a
     * hostile peer stream forever and OOM/hang the handshake. */
    private fun readBoundedLine(inp: BufferedReader): String? {
        val sb = StringBuilder()
        while (true) {
            val c = inp.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString()
            sb.append(c.toChar())
            if (sb.length > 64 * 1024) return null
        }
    }

    private fun writeHello(out: BufferedWriter, hello: BluetoothHello) {
        out.write(hello.toJson())
        out.write("\n")
        out.flush()
    }

    /** Sender side. Listens for one receiver, swaps hellos, and
     * returns the receiver's hello. Cancel() closes the server
     * socket (which unblocks the accept) and the accepted socket
     * (which unblocks a stuck read), so the wait always ends.
     * BluetoothSocket has no read timeout, so the exchange is
     * bounded with withTimeoutOrNull instead. */
    class Listener(private val adapter: BluetoothAdapter) {
        @Volatile
        private var server: BluetoothServerSocket? = null

        @Volatile
        private var client: BluetoothSocket? = null

        fun cancel() {
            try {
                client?.close()
            } catch (_: Exception) {
            }
            try {
                server?.close()
            } catch (_: Exception) {
            }
        }

        /** 2.3.43: the receiver speaks first (its hello carries
         * no secret), the sender user confirms that exact device,
         * and only then does the token/key hello go out. Anyone
         * in Bluetooth range used to get the session key by
         * connecting first. */
        suspend fun acceptAndExchange(
            myHello: BluetoothHello,
            confirm: suspend (deviceName: String, deviceAddress: String) -> Boolean
        ): BluetoothHello? =
            withContext(Dispatchers.IO) {
                val srv = try {
                    adapter.listenUsingInsecureRfcommWithServiceRecord(
                        BRIDGE_BT_SERVICE_NAME, BRIDGE_BT_UUID
                    )
                } catch (_: Exception) {
                    return@withContext null
                }
                server = srv
                val acceptKiller = launch {
                    delay(120_000)
                    try { srv.close() } catch (_: Exception) {}
                }
                try {
                  // 2.4.1: accept loop. One junk connection must not
                  // kill the listener for the real receiver.
                  var failedAttempts = 0
                  while (failedAttempts < 20) {
                    val socket = try {
                        srv.accept()
                    } catch (_: Exception) {
                        return@withContext null
                    }
                    client = socket
                    // 2.3.48: coroutine timeout cannot interrupt a
                    // blocking RFCOMM read; closing the socket can.
                    val killer = launch {
                        delay(15_000)
                        try { socket.close() } catch (_: Exception) {}
                    }
                    val result: BluetoothHello? = try {
                        try {
                        withTimeoutOrNull(75_000) {
                            val out = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
                            val inp = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
                            val peer = readBoundedLine(inp)
                                ?.let { BluetoothHello.fromJson(it) }
                                ?: return@withTimeoutOrNull null
                            val remote = socket.remoteDevice
                            val name = stripIdentity(
                                (try {
                                    remote?.name
                                } catch (_: SecurityException) {
                                    null
                                } ?: "")
                            )
                            val address = try {
                                remote?.address
                            } catch (_: SecurityException) {
                                null
                            } ?: ""
                            if (name.isBlank() || address.isBlank()) {
                                return@withTimeoutOrNull null
                            }
                            killer.cancel()
                            val confirmed = withTimeoutOrNull(60_000) {
                                confirm(name, address)
                            } ?: false
                            if (!confirmed) return@withTimeoutOrNull null
                            writeHello(out, myHello)
                            peer
                        }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    } finally {
                        killer.cancel()
                        client = null
                        try {
                            socket.close()
                        } catch (_: Exception) {
                        }
                    }
                    if (result != null) return@withContext result
                    failedAttempts++
                  }
                  @Suppress("UNREACHABLE_CODE")
                  null
                } finally {
                    acceptKiller.cancel()
                    server = null
                    try {
                        srv.close()
                    } catch (_: Exception) {
                    }
                }
            }
    }

    /** Receiver side. Connects to the sender (pairing, if the two
     * phones are not paired yet, is handled by the system dialog),
     * swaps hellos, and returns the sender's hello. */
    suspend fun connectAndExchange(
        device: BluetoothDevice,
        myHello: BluetoothHello
    ): BluetoothHello? = withContext(Dispatchers.IO) {
        val socket = try {
            device.createInsecureRfcommSocketToServiceRecord(BRIDGE_BT_UUID)
        } catch (_: Exception) {
            return@withContext null
        }
        // 2.3.49: hard timeout for connect+read; closing the
        // socket is the only way to interrupt blocking RFCOMM.
        val killer = launch {
            delay(SOCKET_TIMEOUT_MS)
            try { socket.close() } catch (_: Exception) {}
        }
        try {
            try {
                socket.connect()
            } catch (_: Exception) {
                return@withContext null
            }
            try {
                withTimeoutOrNull(75_000) {
                    val out = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
                    val inp = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
                    writeHello(out, myHello)
                    readBoundedLine(inp)?.let { BluetoothHello.fromJson(it) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } finally {
            killer.cancel()
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }
}
