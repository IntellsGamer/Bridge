package dev.idebugger.bridge.ui


import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import dev.idebugger.bridge.model.SelectedFile
import dev.idebugger.bridge.model.addWithDedup
import dev.idebugger.bridge.model.formatSize
import dev.idebugger.bridge.model.formatSpeedLine
import dev.idebugger.bridge.model.truncateMiddle
import dev.idebugger.bridge.transfer.ApkInstaller
import dev.idebugger.bridge.transfer.BluetoothHandshake
import dev.idebugger.bridge.transfer.BluetoothHello
import dev.idebugger.bridge.transfer.DirectMode
import dev.idebugger.bridge.transfer.autoTransportOrder
import dev.idebugger.bridge.transfer.directTransportOrder
import dev.idebugger.bridge.transfer.DirectNetworkInfo
import dev.idebugger.bridge.transfer.DirectNetworkHelper
import dev.idebugger.bridge.transfer.LocalHotspotManager
import dev.idebugger.bridge.transfer.QrCode
import dev.idebugger.bridge.transfer.SpeedMeter
import dev.idebugger.bridge.transfer.isWifiEnabled
import dev.idebugger.bridge.transfer.saveNo5GHz
import dev.idebugger.bridge.transfer.savedSupports5GHz
import dev.idebugger.bridge.transfer.supports5GHzP2p
import dev.idebugger.bridge.transfer.TransferStats
import dev.idebugger.bridge.transfer.xxhashInputStream
import dev.idebugger.bridge.transfer.TransferDescriptor
import dev.idebugger.bridge.transfer.bluetoothPermissions
import dev.idebugger.bridge.transfer.localIpv4Addresses
import dev.idebugger.bridge.transfer.sanitizeFolderName
import dev.idebugger.bridge.transfer.TransferServer
import dev.idebugger.bridge.transfer.TransferService
import dev.idebugger.bridge.transfer.WifiDirectManager
import dev.idebugger.bridge.transfer.senderDeviceName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class SendPhase { PICKING, PREPARING, WAITING, DOWNLOADING, COMPLETED, FAILED, NO_WIFI }

/** 1.0.24: one installed app, for APK sharing. */
private data class AppEntry(val label: String, val packageName: String, val apkPath: String)

/** 1.0.24: an app icon drawable as a bitmap, for the picker rows. */
private fun drawableToBitmap(drawable: android.graphics.drawable.Drawable): Bitmap {
    if (drawable is BitmapDrawable && drawable.bitmap != null) return drawable.bitmap
    val size = 96
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    drawable.setBounds(0, 0, size, size)
    drawable.draw(canvas)
    return bitmap
}

/** 2.2.9: the sender's default transfer mode, persisted in
 * bridge_prefs so the choice sticks between launches. Only
 * HOTSPOT and P2P are defaults; same-Wi-Fi is a fallback, never
 * a chosen mode.
 * 2.2.13: Auto is the default now. A stored "hotspot" was the
 * old default, not a choice, so it moves to Auto too. An explicit
 * "p2p" or "auto" stays as saved.
 * 2.2.17: public, so the Settings page can read and write the
 * same default. Hotspot is a real choice now, not just the old
 * default — but only when the user picked it explicitly. A
 * "hotspot" stored before 2.2.17 is still the old default, so it
 * still moves to Auto. The explicit flag tells the two apart. */
fun loadDefaultTransferMode(context: Context): DirectMode {
    val prefs = context.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE)
    val raw = prefs.getString("default_transfer_mode", null)
    val explicit = prefs.getBoolean("default_transfer_mode_explicit", false)
    return when (raw) {
        DirectMode.P2P.wire -> DirectMode.P2P
        DirectMode.HOTSPOT.wire -> if (explicit) DirectMode.HOTSPOT else DirectMode.AUTO
        DirectMode.AUTO.wire -> DirectMode.AUTO
        else -> DirectMode.AUTO
    }
}

fun saveDefaultTransferMode(context: Context, mode: DirectMode) {
    context.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE).edit()
        .putString("default_transfer_mode", mode.wire)
        .putBoolean("default_transfer_mode_explicit", true)
        .apply()
}

// 2.2.54: the sender's default Wi-Fi Direct band, in MHz.
// 5180 (5 GHz) is the default because that is the whole point
// of Wi-Fi Direct speed; 2437 (2.4 GHz) is for a 2.4 GHz-only
// receiver. Persisted, so the choice sticks between launches.
// The band bar sets this; the QR dialog's manual switch only
// changes the current group, not the default.
fun loadDefaultBandMHz(context: Context): Int {
    val prefs = context.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE)
    return if (prefs.getInt("default_band_mhz", 5180) == 2437) 2437 else 5180
}

fun saveDefaultBandMHz(context: Context, freqMHz: Int) {
    context.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE).edit()
        .putInt("default_band_mhz", if (freqMHz == 2437) 2437 else 5180)
        .apply()
}

// 2.2.20: the send session, hoisted to MainActivity so a transfer
// survives navigation. Before this, every piece of send state
// lived in SendScreen's remember, and the screen's onDispose
// called stopAll() — so tapping the You tab or opening Settings
// mid-transfer destroyed the server, the scope and the progress,
// and coming back showed a fresh, empty Send page. Now the
// state, the scope and the hotspot / Wi-Fi Direct managers all
// live in MainActivity (the same fix ReceiveState got in 1.0.16),
// and the screen only reads them. The UI-only state — the app
// picker, the folder scan, the permission prompts — stays in the
// screen and can reset when you navigate; the transfer cannot.
// The scope and the managers are passed in separately, like
// ReceiveScreen's scope / joiner / p2pClient.
class SendState {
    val phase = mutableStateOf(SendPhase.PICKING)
    val payload = mutableStateOf<String?>(null)
    val expiresAt = mutableStateOf(0L)
    val remaining = mutableStateOf("")
    val error = mutableStateOf<String?>(null)
    val mode = mutableStateOf<DirectMode?>(null)
    val ssid = mutableStateOf<String?>(null)
    val isWindowsShare = mutableStateOf(false)
    val directWarning = mutableStateOf<String?>(null)
    val server = mutableStateOf<TransferServer?>(null)
    val sentBytes = mutableStateOf(0L)
    val totalBytes = mutableStateOf(0L)
    val currentIndex = mutableStateOf(-1)
    val currentSent = mutableStateOf(0L)
    // 2.2.54: bytes sent per file index, for the multi-card UI —
    // one card per file currently sending (up to 5 at a time: 3
    // downloading plus up to 2 at 100% awaiting ack). Only indices
    // with bytes in flight are in the map.
    // 2.3.33: a snapshot map, not a whole-map state. The server
    // emits a fresh map on every chunk, and a whole-map state
    // invalidates every card that read it — with 800 files that
    // recomposed all 800 cards on every chunk, which is the lag.
    // A snapshot map notifies per key, so a card that reads only
    // its own index recomposes only when that file moves.
    val sentByIndex = mutableStateMapOf<Int, Long>()
    val acked = mutableStateOf<Set<Int>>(emptySet())
    // 2.3.42: the receiver paused; the session is held open.
    val receiverPaused = mutableStateOf(false)
    // 2.3.36: which files have started transferring (bytes in
    // flight, or 100% awaiting ack) — the key set of sentByIndex,
    // kept as its own state so the card list recomposes only when
    // a file starts or confirms, never per chunk. The sender
    // shows normal cards for these, small cards for the next 2
    // files in line, and hides the rest.
    val startedIndices = mutableStateOf<Set<Int>>(emptySet())
    val speedText = mutableStateOf("")
    // 2.3.9: the receiver-done flag, latched. The server's own
    // flow dies with the server (stopAll nulls it, and the UI
    // then reads a fresh false flow), so the completed screen
    // kept warning that the receiver had not finished even
    // after /done arrived. This latch is fed by a collector
    // that holds the server, so it survives the server being
    // stopped and nulled — including the 30s fallback, which
    // marks the receiver done on the stopped server.
    val receiverDoneLatched = MutableStateFlow(false)
    // 2.3.9: the delayed stop after a completed transfer (see
    // the COMPLETED branch). Cancelled when a new session
    // starts or the user cancels, so it never kills a fresh
    // transfer's hotspot.
    var pendingStopJob: Job? = null
    // 2.3.43: parent job for the 7 server collectors, cancelled
    // on stop so they do not accumulate per send.
    var collectorJob: Job? = null
    val disconnected = mutableStateOf(false)
    val showDisconnectDialog = mutableStateOf(false)
    val showQrAgain = mutableStateOf(false)
    // 2.3.24: the "Which transfer to use?" help dialog, opened
    // from the small ? next to Transfer.
    val showTransferHelp = mutableStateOf(false)
    val switchingToP2p = mutableStateOf(false)
    val switchingToHotspot = mutableStateOf(false)
    // 2.2.52: the current P2P group's operating frequency in MHz
    // (0 = unknown / not a P2P group) and the band switch in
    // progress. 2.2.54: the auto-downgrade watchdog is gone — the
    // band only changes when the sender taps the band bar or the
    // QR dialog's switch, never on its own.
    val p2pFreqMHz = mutableStateOf(0)
    val switchingBand = mutableStateOf(false)
    val bluetoothListening = mutableStateOf(false)
    val bluetoothStatus = mutableStateOf<String?>(null)
    val bluetoothListener = mutableStateOf<BluetoothHandshake.Listener?>(null)
    // 2.3.43: pending Bluetooth receiver confirmation. The
    // handshake parks on the deferred until Allow/Deny.
    val btConfirm = mutableStateOf<Pair<String, kotlinx.coroutines.CompletableDeferred<Boolean>>?>(null)
    val btDiscoverableOk = mutableStateOf(false)
    val btListenRequest = mutableStateOf(0)
    val skipped = mutableStateOf(0)
    val preparingStatus = mutableStateOf("")
    val scanJob = mutableStateOf<Job?>(null)
    val prepareJob = mutableStateOf<Job?>(null)
    // Meters and one-shot flags — plain holders, not state.
    val speedMeter = SpeedMeter()
    val lastSpeedMs = longArrayOf(0L)
    val lastServicePush = longArrayOf(0L)
    val transferStartMs = longArrayOf(0L)
    val scanCancelled = AtomicBoolean(false)
    val prepareCancelled = AtomicBoolean(false)
    val scanGen = AtomicInteger(0)
}

// Stops a send session: the server, the hotspot and the Wi-Fi
// Direct group, and the foreground-service progress. Called from
// the screen's Cancel path, and from MainActivity's onDispose so
// the session only dies when the activity itself dies — never
// from navigating to another tab or page.
fun stopSendSession(
    context: Context,
    state: SendState,
    hotspotManager: LocalHotspotManager,
    p2pManager: WifiDirectManager,
) {
    state.pendingStopJob?.cancel()
    state.pendingStopJob = null
    state.collectorJob?.cancel()
    state.collectorJob = null
    state.server.value?.stop()
    state.server.value = null
    hotspotManager.stop()
    p2pManager.stop()
    state.mode.value = null
    state.ssid.value = null
    state.isWindowsShare.value = false
    state.speedMeter.reset()
    state.speedText.value = ""
    TransferService.stop(context)
}

// 2.2.52: keep the screen awake while a transfer is active.
// Android has no runtime permission for this — it is a window
// flag, not a permission — so the app just sets it while sending
// or receiving and clears it when the transfer ends. Without it
// the phone can lock mid-transfer and the Wi-Fi link can drop.
// The flag is cleared when the screen leaves or the transfer
// stops, so it never keeps the screen on outside a transfer.
// 2.3.33: one card for one file being sent. Its own
// composable, so the only progress it reads is its own key
// from the snapshot map — when that file moves, only this
// card recomposes, not the other 799. The map reference
// itself never changes, so passing it in does not read
// state in the caller.
// 2.3.36: two shapes. A file that has started transferring
// gets the normal card: "File X of N", the name, its progress
// bar and bytes line. One of the next 2 files in line gets a
// small card: just the muted name and size. Small is 44dp
// tall, normal 120dp, like the mockup.
// 2.3.37: no animation. The expand animated at first, then
// calmer, and both were wrong at fast pace — too much motion
// with many small files, then empty white gaps while cards
// faded. Ilya's call: cards swap instantly. A small card
// becomes the normal card the frame its file starts, and a
// finished card is gone the frame it confirms. Instant swaps
// plus the keyed list below are also what keeps the scroll
// still: LazyColumn holds position by item key, so changes
// above the Files list never push the view.
@Composable
fun SendFileCard(
    index: Int,
    totalFiles: Int,
    file: SelectedFile,
    sentByIndex: SnapshotStateMap<Int, Long>,
    started: Boolean,
    modifier: Modifier = Modifier
) {
    val sent = sentByIndex[index] ?: 0L
    Card(modifier) {
        Column(
            Modifier.padding(
                horizontal = 16.dp,
                vertical = if (started) 16.dp else 12.dp
            )
        ) {
            if (started) {
                Text(
                    "File ${index + 1} of $totalFiles",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    truncateMiddle(file.relativePath),
                    fontSize = if (started) 16.sp else 14.sp,
                    lineHeight = if (started) 24.sp else 20.sp,
                    fontWeight = if (started) FontWeight.Medium else FontWeight.Normal,
                    color = if (started) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.weight(1f)
                )
                if (!started) {
                    Text(
                        formatSize(file.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (started && file.size > 0) {
                Spacer(Modifier.height(8.dp))
                val filePct = (sent * 100 / file.size).coerceIn(0, 100)
                LinearProgressIndicator(
                    progress = { (sent.toFloat() / file.size.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "${formatSize(sent)} of ${formatSize(file.size)} ($filePct%)",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}

@Composable
fun KeepScreenOn(active: Boolean) {
    val context = LocalContext.current
    DisposableEffect(active) {
        val window = (context as? Activity)?.window
        if (active) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun SendScreen(
    modifier: Modifier = Modifier,
    selected: List<SelectedFile>,
    onSelectedChange: (List<SelectedFile>) -> Unit,
    state: SendState,
    scope: CoroutineScope,
    hotspotManager: LocalHotspotManager,
    p2pManager: WifiDirectManager,
    receiveState: ReceiveState
) {
    val context = LocalContext.current
    var skipped by state.skipped
    var phase by state.phase
    // 2.3.35: one direction at a time. While a receive is running
    // (joining, connecting, downloading, verifying), this phone
    // cannot start a send — the radio and the transfer session are
    // already busy, and a second transfer in the other direction
    // would fight it for the same link. The buttons below are
    // disabled until the receive finishes.
    val receivePhase by receiveState.phase
    val receiveBusy = receivePhase == ReceivePhase.JOINING ||
        receivePhase == ReceivePhase.CONNECTING ||
        receivePhase == ReceivePhase.DOWNLOADING ||
        receivePhase == ReceivePhase.VERIFYING
    // 2.2.52: keep the screen awake while a transfer is being
    // prepared, the QR is up, or files are sending, so the phone
    // cannot lock mid-transfer and drop the Wi-Fi link.
    KeepScreenOn(
        phase == SendPhase.PREPARING ||
            phase == SendPhase.WAITING ||
            phase == SendPhase.DOWNLOADING
    )
    var payload by state.payload
    var expiresAt by state.expiresAt
    var remaining by state.remaining
    var error by state.error
    var mode by state.mode
    // 2.2.9: the sender's default transfer mode — which transport
    // the QR shows first. Hotspot unless the sender picked Wi-Fi
    // Direct. Persisted, so the choice sticks between launches.
    var defaultMode by remember { mutableStateOf(loadDefaultTransferMode(context)) }
    // 2.2.56: whether this phone can host a 5 GHz P2P group.
    // A 2.4 GHz-only phone (Nokia G20) reports false here; on it
    // the 5 GHz option is greyed out in the band bar and in the
    // QR dialog, and the saved default is forced to 2.4 GHz.
    // 2.2.58: the check is getUsableChannels (usable 5 GHz
    // channels), not just the chipset flag. The result is saved:
    // finding no 5 GHz remembers it, but every new share checks
    // again fresh, and finding a channel then unlocks 5 GHz.
    // 2.2.62: the check NEVER runs on app open — it used to run
    // here in remember and crashed the app before the UI opened
    // on phones without that call. This starts from the SAVED
    // answer only. The fresh check runs in startTransfer, only
    // when a send is actually initiated and only with Wi-Fi on.
    var supports5GHz by remember { mutableStateOf(savedSupports5GHz(context)) }
    // 2.2.54: the sender's default Wi-Fi Direct band, in MHz
    // (5180 = 5 GHz, 2437 = 2.4 GHz). The band bar below sets it,
    // and every P2P group start uses it — the first start, the
    // fallback, and the QR dialog's "Try Wi-Fi Direct". The QR
    // dialog's manual band switch only changes the current group,
    // not this default.
    var defaultBandMHz by remember {
        mutableStateOf(
            loadDefaultBandMHz(context).let { if (supports5GHz) it else 2437 }
        )
    }
    var ssid by state.ssid
    // 1.0.20: Share to Windows. Same-Wi-Fi only, no hotspot or
    // Wi-Fi Direct: the PC cannot join the phone's hotspot by
    // itself, and the PC app reads the same QR.
    var isWindowsShare by state.isWindowsShare
    val clipboardManager = LocalClipboardManager.current
    var directWarning by state.directWarning
    var server by state.server
    var sentBytes by state.sentBytes
    var totalBytes by state.totalBytes
    // 1.0.9: per-file progress for the transfer screen, and the
    // disconnect popup state. The server reports the file it is
    // serving and how many bytes of it went out.
    var currentIndex by state.currentIndex
    var currentSent by state.currentSent
    // 2.2.54: bytes sent per file index, for the multi-card UI.
    // 2.3.33: the per-file map is a snapshot map, read directly
    // (not via a delegate) so each card reads only its own key.
    val sentByIndex = state.sentByIndex
    // 1.0.22: the files the receiver confirmed, for the sent list,
    // and a throttle for the foreground-service progress push, so
    // a 3 GB file does not fire a startService per 8 KB chunk.
    var acked by state.acked
    var startedIndices by state.startedIndices
    val lastServicePush = state.lastServicePush
    // 1.0.24: live speed and ETA under the overall progress bar.
    // Same 1 s throttle as the service push, so the line updates
    // once a second instead of per 8 KB chunk.
    var speedText by state.speedText
    val speedMeter = state.speedMeter
    val lastSpeedMs = state.lastSpeedMs
    // 2.2.15: when this transfer first started downloading, for
    // the You tab's "Time transferring". Set on the first
    // DOWNLOADING state, read on COMPLETED, reset there.
    val transferStartMs = state.transferStartMs
    fun pushSpeedLine(force: Boolean = false) {
        val now = System.currentTimeMillis()
        speedMeter.add(now, sentBytes)
        if (!force && now - lastSpeedMs[0] < 1000 && sentBytes < totalBytes) return
        lastSpeedMs[0] = now
        speedText = formatSpeedLine(sentBytes, totalBytes, speedMeter.bytesPerSecond(now))
    }
    fun pushServiceProgress(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastServicePush[0] < 1000 && sentBytes < totalBytes) return
        lastServicePush[0] = now
        TransferService.update(
            context, sentBytes, totalBytes,
            selected.getOrNull(currentIndex)?.relativePath ?: ""
        )
    }
    var disconnected by state.disconnected
    var showDisconnectDialog by state.showDisconnectDialog
    var showQrAgain by state.showQrAgain
    var showTransferHelp by state.showTransferHelp
    // 2.0.0: true while the sender is switching from the hotspot to
    // a Wi-Fi Direct group, so the "Try Wi-Fi Direct" button cannot
    // be tapped twice and start two groups.
    var switchingToP2p by state.switchingToP2p
    // 2.2.9: the mirror — true while switching from a Wi-Fi Direct
    // group back to the hotspot.
    var switchingToHotspot by state.switchingToHotspot
    // 2.2.52: the band switch — the current P2P group's operating
    // frequency, and true while a band switch is running.
    var p2pFreqMHz by state.p2pFreqMHz
    var switchingBand by state.switchingBand
    // 2.1.0: Bluetooth handshake. The sender makes itself
    // discoverable and listens on RFCOMM; the receiver finds it,
    // connects, and the two swap addresses. True while listening,
    // bluetoothStatus says what is happening, and the listener is
    // kept so Cancel can close it. btDiscoverableOk is set only
    // when the system discoverability dialog is accepted, and
    // btListenRequest is bumped to (re)try the listen — the
    // launchers below bump it too, so granting a permission or
    // turning Bluetooth on resumes the flow instead of stalling.
    var bluetoothListening by state.bluetoothListening
    var btConfirm by state.btConfirm
    var bluetoothStatus by state.bluetoothStatus
    var bluetoothListener by state.bluetoothListener
    var btDiscoverableOk by state.btDiscoverableOk
    var btListenRequest by state.btListenRequest
    var bluetoothGranted by remember {
        mutableStateOf(
            bluetoothPermissions().all {
                ContextCompat.checkSelfPermission(context, it) ==
                    PackageManager.PERMISSION_GRANTED
            }
        )
    }
    var scanning by remember { mutableStateOf(false) }
    var scannedCount by remember { mutableStateOf(0) }
    var scanTruncated by remember { mutableStateOf(false) }
    // 1.0.24: APK sharing — the installed-app picker. null means
    // the list is still loading; the dialog opens the moment the
    // user taps "Add app" and fills in when the load lands.
    var showAppPicker by remember { mutableStateOf(false) }
    var installedApps by remember { mutableStateOf<List<AppEntry>?>(null) }
    var appSearch by remember { mutableStateOf("") }
    // 1.0.28: the label of the app being packaged into a .apks
    // right now, so the picker can say "Packaging…" while the zip
    // is built off the main thread. Null when idle.
    var packagingApp by remember { mutableStateOf<String?>(null) }
    var preparingStatus by state.preparingStatus
    val scanCancelled = state.scanCancelled
    // 1.0.13: every pick gets a generation number, and the running
    // scan's Job is kept so a new pick can cancel it. Before this,
    // two scans wrote the same scannedCount at once, so picking a
    // second folder made the number flicker 1, 100, 3, 106.
    val scanGen = state.scanGen
    var scanJob by state.scanJob
    // 1.0.31: the verify (hash) job, kept so the Cancel button can
    // stop it, and a flag the hash loop checks so a big file stops
    // at the next 8 KB read instead of finishing first.
    var prepareJob by state.prepareJob
    val prepareCancelled = state.prepareCancelled

    // Pre-send check, 1.0.5: the hotspot needs Wi-Fi on and location
    // on, and Android 10+ will not let the app turn Wi-Fi on itself.
    // Check first and say what to turn on, with a button that opens
    // the right settings page, instead of starting a transfer that
    // can only fall through to Wi-Fi Direct.
    var missingRequirements by remember { mutableStateOf<List<String>>(emptyList()) }
    var showRequirementsDialog by remember { mutableStateOf(false) }
    // 2.2.60: back-button warning on the transfer page, and the
    // "Send more files" warning when the receiver has not said
    // /done yet. Both are confirm dialogs, not silent cancels.
    var showLeaveDialog by remember { mutableStateOf(false) }
    var showReceiverNotDoneDialog by remember { mutableStateOf(false) }
    // 2.2.60: whether the receiver has said it is fully done.
    // Read from the server's flow so the button enables the
    // moment /done arrives.
    // 2.3.9: the latched receiver-done flag, not the server's
    // flow — the server is nulled when the session stops, and
    // its flow would read false after that.
    val receiverDone by state.receiverDoneLatched.collectAsState()

    // 1.0.7: the hotspot and Wi-Fi Direct both need NEARBY_WIFI_DEVICES
    // on Android 13+, and the Send screen never asked for it, so on a
    // phone where it was never granted both direct modes failed at once
    // with no clear reason. Ask on entry, like the Receive screen does
    // on demand, and treat a missing grant as a pre-send requirement.
    // 1.0.11: on Android 12 and below there is no Nearby devices
    // permission at all; the same operations need ACCESS_FINE_LOCATION
    // instead. On Ilya's Android 11 phone the app never asked for
    // anything, so the hotspot always failed with "Wi-Fi permission
    // was denied" and fell back to same Wi-Fi.
    val wifiPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.NEARBY_WIFI_DEVICES
    } else {
        Manifest.permission.ACCESS_FINE_LOCATION
    }
    var wifiGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, wifiPermission) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    fun requirementsMissing(): List<String> {
        val missing = mutableListOf<String>()
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (!wifi.isWifiEnabled) missing.add("wifi")
        if (!wifiGranted) missing.add("permission")
        val loc = context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val locationOn = try {
            loc.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                loc.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) {
            // Location permission not granted: cannot tell, so do not block.
            true
        }
        if (!locationOn) missing.add("location") // live-tested gate, all versions: docs require Location Mode for P2P APIs, no 13+ exception. If it works, don't touch it.
        return missing
    }

    // 1.0.20: Share to Windows only needs Wi-Fi on, so the phone
    // has a LAN address. No Location and no Wi-Fi permission: those
    // are only for the hotspot and Wi-Fi Direct.
    fun windowsRequirementsMissing(): List<String> {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        return if (!wifi.isWifiEnabled) listOf("wifi") else emptyList()
    }

    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { missingRequirements = requirementsMissing() }

    fun openWifiSettings() {
        settingsLauncher.launch(Intent(Settings.ACTION_WIFI_SETTINGS))
    }

    fun openLocationSettings() {
        settingsLauncher.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
    }

    val wifiLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        wifiGranted = granted
        missingRequirements = requirementsMissing()
    }

    // 2.1.0: Bluetooth handshake launchers. Each one only updates
    // state and bumps btListenRequest when it succeeded, so the
    // LaunchedEffect below resumes the flow. A declined step sets
    // a status and does not bump, so it never loops.
    val btPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        // 2.2.4: name the missing permission(s) in the status, so a
        // "no permission" failure on a phone says exactly which one
        // is still denied instead of a vague message.
        val missing = bluetoothPermissions().filter {
            ContextCompat.checkSelfPermission(context, it) !=
                PackageManager.PERMISSION_GRANTED
        }
        bluetoothGranted = missing.isEmpty()
        if (bluetoothGranted) btListenRequest++
        else bluetoothStatus = "Bluetooth permission is needed: " +
            missing.joinToString(", ") { it.removePrefix("android.permission.") } +
            ". Allow it in Settings if the prompt doesn't appear."
    }
    val btEnableLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) btListenRequest++
        else bluetoothStatus = "Turn on Bluetooth to use it."
    }
    val btDiscoverableLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        // 2.2.4: ACTION_REQUEST_DISCOVERABLE does NOT return
        // RESULT_OK on accept — it returns the discoverable
        // duration in seconds (e.g. 300). The old check for
        // RESULT_OK (-1) was therefore false on every accept, so
        // the app always reported "declined" even when Ilya tapped
        // accept. Only RESULT_CANCELED means declined.
        if (result.resultCode != Activity.RESULT_CANCELED) {
            btDiscoverableOk = true
            btListenRequest++
        } else {
            bluetoothStatus = "Discoverability was declined, so the other phone can't find this one."
        }
    }

    // 2.1.0: the Bluetooth listen, driven by btListenRequest. The
    // button bumps the counter; each step either launches the next
    // system prompt or, when everything is granted and the phone
    // is discoverable, builds the hello from the shown QR and
    // listens for one receiver. The hello carries every address
    // this phone has, so the receiver can try them all.
    // 2.2.2: the whole listen is wrapped in try/catch. Tapping
    // Bluetooth on the sender side crashed the app (no log, so the
    // exact throw is unknown — the system prompts and the RFCOMM
    // listen are the suspects). A failed step now shows a status
    // instead of crashing.
    LaunchedEffect(btListenRequest) {
        if (btListenRequest == 0) return@LaunchedEffect
        try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null) {
                bluetoothStatus = "This device has no Bluetooth."
                bluetoothListening = false
                return@LaunchedEffect
            }
            // 2.2.4: permission FIRST, before touching the adapter.
            // On Android 12+ adapter.isEnabled needs
            // BLUETOOTH_CONNECT, so calling it before the permission
            // is granted throws SecurityException ("Need
            // BLUETOOTH_CONNECT permission") and the flow dies before
            // the permission prompt ever appears. That is exactly
            // what the 17 sender hit: the button failed immediately
            // with insufficient permission. Android 11 does not need
            // it for isEnabled, which is why 11 worked.
            if (!bluetoothGranted) {
                bluetoothStatus = "Bluetooth permission is needed."
                btPermissionLauncher.launch(bluetoothPermissions())
                return@LaunchedEffect
            }
            if (!adapter.isEnabled) {
                bluetoothStatus = "Turning on Bluetooth…"
                btEnableLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                return@LaunchedEffect
            }
            if (!btDiscoverableOk) {
                bluetoothStatus = "Making this phone discoverable…"
                val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).apply {
                    putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
                }
                btDiscoverableLauncher.launch(intent)
                return@LaunchedEffect
            }
            val desc = payload?.let { TransferDescriptor.fromQrPayload(it) }
            if (desc == null) {
                bluetoothStatus = "Start a transfer first, then tap Bluetooth."
                bluetoothListening = false
                return@LaunchedEffect
            }
            val hello = BluetoothHello(
                ips = localIpv4Addresses(),
                port = desc.port, token = desc.token, session = desc.session,
                senderName = desc.senderName, expiresAt = desc.expiresAt,
                key = desc.key
            )
            if (hello.ips.isEmpty()) {
                bluetoothStatus = "This phone has no Wi-Fi address to share."
                bluetoothListening = false
                return@LaunchedEffect
            }
            val listener = BluetoothHandshake.Listener(adapter)
            bluetoothListener = listener
            bluetoothListening = true
            bluetoothStatus = "Waiting for the other phone over Bluetooth… On the other phone, tap Bluetooth and pick this phone."
            val peer = listener.acceptAndExchange(hello) { name, address ->
                val decision = kotlinx.coroutines.CompletableDeferred<Boolean>()
                withContext(Dispatchers.Main) {
                    val cleanName = dev.idebugger.bridge.transfer.BluetoothHandshake.stripIdentity(name).trim()
                    // 2.3.66: fail closed on an identity that is
                    // empty after stripping.
                    if (cleanName.isEmpty() || address.isBlank()) {
                        decision.complete(false)
                    } else {
                        btConfirm = (if (address.isBlank()) cleanName else "$cleanName ($address)") to decision
                    }
                }
                try {
                    decision.await()
                } finally {
                    withContext(Dispatchers.Main) { btConfirm = null }
                }
            }
            bluetoothListening = false
            bluetoothListener = null
            bluetoothStatus = if (peer == null) {
                "Bluetooth handshake didn't complete. Try again."
            } else {
                "Bluetooth handshake done — the other phone has your addresses. It will connect over Wi-Fi now."
            }
        } catch (e: Exception) {
            bluetoothListening = false
            bluetoothListener = null
            bluetoothStatus = "Bluetooth couldn't start (${e.message ?: "unknown error"}). Try again."
        }
    }

    fun cancelBluetoothListen() {
        bluetoothListener?.cancel()
        bluetoothListener = null
        bluetoothListening = false
        bluetoothStatus = "Bluetooth listen cancelled."
    }

    // 1.0.26: the notification and Nearby devices permissions are
    // no longer asked on entry. They live on the requirements page
    // that comes before Send and Receive, so nothing is prompted
    // before the user has seen what it is for. This screen only
    // re-checks the state.
    fun recheck() {
        wifiGranted = ContextCompat.checkSelfPermission(context, wifiPermission) ==
            PackageManager.PERMISSION_GRANTED
        missingRequirements = if (isWindowsShare) windowsRequirementsMissing() else requirementsMissing()
    }

    // 1.0.26: re-check at once when Wi-Fi or Location changes,
    // instead of waiting for the next poll.
    DisposableEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                recheck()
            }
        }
        val filter = IntentFilter().apply {
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(LocationManager.MODE_CHANGED_ACTION)
            addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
        }
        context.registerReceiver(receiver, filter)
        onDispose { context.unregisterReceiver(receiver) }
    }

    LaunchedEffect(Unit) {
        // 1.0.17: re-check Wi-Fi, Location and the permission
        // every 2s, so turning them on by hand (quick settings,
        // another app) or granting the permission in Settings is
        // picked up without tapping a settings button and coming
        // back. The requirements dialog reads missingRequirements,
        // so it updates live. Stops when this screen leaves
        // composition.
        while (true) {
            recheck()
            delay(2000)
        }
    }

    // 1.0.24: load the installed apps the first time the picker
    // opens, on a background thread — PackageManager is slow with
    // a hundred apps, and the list is cached for the session.
    LaunchedEffect(showAppPicker) {
        if (!showAppPicker || installedApps != null) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(main, 0)
                .mapNotNull { resolve ->
                    val info = resolve.activityInfo?.applicationInfo ?: return@mapNotNull null
                    val apk = File(info.sourceDir)
                    if (!apk.exists() || !apk.canRead()) return@mapNotNull null
                    AppEntry(
                        label = pm.getApplicationLabel(info).toString(),
                        packageName = info.packageName,
                        apkPath = info.sourceDir
                    )
                }
                // 2.3.52: one entry per package; multiple launcher
                // activities duplicate the LazyColumn key and crash.
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
            withContext(Dispatchers.Main) { installedApps = apps }
        }
    }

    fun hasFullAccess(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }
    var fullAccess by remember { mutableStateOf(hasFullAccess()) }

    val fullAccessLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { fullAccess = hasFullAccess() }

    fun openFullAccessSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        }
        fullAccessLauncher.launch(intent)
    }

    fun addFiles(incoming: List<SelectedFile>) {
        val result = addWithDedup(selected, incoming)
        onSelectedChange(selected + result.added)
        skipped += result.duplicatesSkipped
    }

    // Folder walk, 1.0.3: runs on a background thread, never on the
    // main thread. The old code walked the whole tree in the picker
    // callback, so a huge folder blocked the UI thread and the app
    // just went black. Now it shows "Scanning… N files" and can be
    // cancelled, and the list is only added when the walk finishes.
    fun collectFromDocumentFile(
        root: DocumentFile,
        prefix: String,
        out: MutableList<SelectedFile>,
        onCount: (Int) -> Unit,
        gen: Int
    ) {
        val stack = ArrayDeque<Triple<DocumentFile, String, Int>>()
        stack.add(Triple(root, prefix, 0))
        while (stack.isNotEmpty()) {
            if (scanCancelled.get() || scanGen.get() != gen) return
            if (out.size > 100_000) { scanTruncated = true; return }
            val (doc, pfx, depth) = stack.removeLast()
            if (depth > 512) { scanTruncated = true; continue }
            if (doc.isFile) {
                val name = doc.name ?: "file"
                out.add(SelectedFile(key = doc.uri.toString(), name = name, relativePath = pfx + name, size = doc.length(), lastModified = doc.lastModified(), uriString = doc.uri.toString()))
                onCount(out.size)
            } else if (doc.isDirectory) {
                val name = doc.name ?: "folder"
                for (child in doc.listFiles()) stack.add(Triple(child, pfx + name + "/", depth + 1))
            }
        }
    }


    fun collectFromFile(root: java.io.File, out: MutableList<SelectedFile>, onCount: (Int) -> Unit, gen: Int) {
        val rootCanon = try { root.canonicalPath } catch (_: Exception) { return }
        val visitedDirs = HashSet<String>()
        val stack = ArrayDeque<Pair<java.io.File, String>>()
        stack.add(root to "")
        while (stack.isNotEmpty()) {
            if (scanCancelled.get() || scanGen.get() != gen) return
            if (out.size > 100_000) { scanTruncated = true; return }
            val (f, prefix) = stack.removeLast()
            val canon = try { f.canonicalPath } catch (_: Exception) { continue }
            if (canon != rootCanon && !canon.startsWith(rootCanon + "/")) continue
            if (f.isFile) {
                out.add(SelectedFile(key = f.absolutePath, name = f.name, relativePath = prefix + f.name, size = f.length(), lastModified = f.lastModified(), filePath = f.absolutePath))
                onCount(out.size)
            } else if (f.isDirectory) {
                if (!visitedDirs.add(canon)) continue
                val kids = f.listFiles() ?: continue
                for (k in kids) stack.add(k to prefix + f.name + "/")
            }
        }
    }

    fun treeUriToFile(uri: Uri): java.io.File? {
        return try {
            val docId = android.provider.DocumentsContract.getTreeDocumentId(uri)
            val parts = docId.split(":", limit = 2)
            if (parts.size < 2) return null
            if (parts[0] != "primary" && !parts[0].matches(Regex("[A-Za-z0-9_-]+"))) return null
            val base = if (parts[0] == "primary") "/storage/emulated/0" else "/storage/${parts[0]}"
            val f = java.io.File(base, parts[1])
            val baseCanon = java.io.File(base).canonicalPath
            val canon = f.canonicalPath
            if (f.exists() && (canon == baseCanon || canon.startsWith(baseCanon + "/"))) f else null
        } catch (_: Exception) { null }
    }

    val pickFiles = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        scanJob?.cancel()
        val gen = scanGen.incrementAndGet()
        scanCancelled.set(false)
        scanning = true
        scannedCount = 0
        scanJob = scope.launch(Dispatchers.IO) {
            val incoming = uris.map { uri ->
                val doc = DocumentFile.fromSingleUri(context, uri)
                val name = doc?.name ?: "file"
                val size = doc?.length() ?: 0L
                val parent = doc?.parentFile?.name?.takeIf {
                    it.isNotBlank() && it != "0" && it != "primary" && it != name
                }
                val relativePath = if (parent != null) "$parent/$name" else name
                SelectedFile(
                    key = uri.toString(), name = name, relativePath = relativePath,
                    size = size, uriString = uri.toString()
                )
            }
            withContext(Dispatchers.Main) {
                if (scanGen.get() == gen) {
                    scanning = false
                    if (!scanCancelled.get()) addFiles(incoming)
                }
            }
        }
    }

    val pickFolder = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) { }
            scanJob?.cancel()
            val gen = scanGen.incrementAndGet()
            scanCancelled.set(false)
            scanning = true
            scannedCount = 0
            scanTruncated = false
            scanJob = scope.launch(Dispatchers.IO) {
                val incoming = mutableListOf<SelectedFile>()
                val fastRoot = if (hasFullAccess()) treeUriToFile(uri) else null
                if (fastRoot != null) {
                    collectFromFile(fastRoot, incoming, { n ->
                        if (scanGen.get() == gen) scannedCount = n
                    }, gen)
                } else {
                    val root = DocumentFile.fromTreeUri(context, uri)
                    if (root != null) {
                        collectFromDocumentFile(root, "", incoming, { n ->
                            if (scanGen.get() == gen) scannedCount = n
                        }, gen)
                    }
                }
                withContext(Dispatchers.Main) {
                    if (scanGen.get() == gen) {
                        scanning = false
                        if (!scanCancelled.get()) addFiles(incoming)
                    }
                }
            }
        }
    }

    // 2.2.20: the session stop lives in stopSendSession now, so
    // MainActivity can call it when the activity dies. The screen
    // keeps this thin wrapper so Cancel / Prepare-cancel read
    // the same.
    fun stopAll() = stopSendSession(context, state, hotspotManager, p2pManager)

    val transportGeneration = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    fun cancelTransfer() {
        transportGeneration.incrementAndGet()
        stopAll()
        phase = SendPhase.PICKING
        payload = null
    }

    // 1.0.31: cancel the file check (hash) that runs after tapping
    // Show QR / Share to Windows. Stops the hash job, releases any
    // server or hotspot that already started, and goes back to
    // picking. The hash loop checks prepareCancelled, so a big file
    // stops at the next 8 KB read instead of finishing first.
    fun cancelPrepare() {
        transportGeneration.incrementAndGet()
        prepareCancelled.set(true)
        prepareJob?.cancel()
        prepareJob = null
        stopAll()
        preparingStatus = ""
        phase = SendPhase.PICKING
    }

    // 1.0.9: closing the QR while waiting cancels the transfer;
    // closing it while re-pairing just hides it, the transfer
    // screen behind it still waits for the receiver.
    fun closeQr() {
        if (phase == SendPhase.WAITING) cancelTransfer() else showQrAgain = false
    }

    // 2.2.20: no onDispose stopAll() here any more. The session
    // lives in MainActivity, so leaving the screen (another tab,
    // Settings, History) must NOT stop it — only the activity
    // dying stops it, from MainActivity's own DisposableEffect.
    // 10-minute timer: ticks only while waiting for a scan. Once the
    // receiver connects and starts downloading, the timer pauses, so a
    // long transfer is never cut off mid-stream.
    LaunchedEffect(phase, expiresAt) {
        if (phase == SendPhase.WAITING) {
            while (phase == SendPhase.WAITING) {
                val left = expiresAt - System.currentTimeMillis()
                if (left <= 0) {
                    phase = SendPhase.FAILED
                    error = "This transfer session expired"
                    stopAll()
                    break
                }
                val mins = left / 60000
                val secs = (left / 1000) % 60
                remaining = "%d:%02d left".format(mins, secs)
                delay(1000)
            }
        }
    }

    fun openSelectedFile(item: SelectedFile): java.io.InputStream {
        // 2.3.53: a revoked share grant throws SecurityException;
        // surface as IOException so callers fail the file, not
        // crash the process.
        return try {
            if (item.filePath != null) FileInputStream(File(item.filePath))
            else context.contentResolver.openInputStream(Uri.parse(item.uriString!!))
                ?: throw java.io.IOException("Cannot open ${item.name}")
        } catch (e: SecurityException) {
            throw java.io.IOException("No access to ${item.name}", e)
        }
    }

    // 1.0.16: the direct-connection setup, shared by the first start
    // and by Pair again. Failover order, fixed in 1.0.2: direct
    // hotspot FIRST, then Wi-Fi Direct, then same Wi-Fi last. The old
    // order used same Wi-Fi whenever the sender had ANY local IP,
    // even when the receiver was on a different Wi-Fi or on mobile
    // data, so the receiver tried an unreachable address and timed
    // out. The sender cannot know the receiver's network, so a direct
    // network the receiver is told to join is the only reliable
    // default. Same Wi-Fi is only a fallback. Returns the descriptor
    // to show and the failure reason, or null and the reason when no
    // mode worked. Sets mode, ssid and directWarning as side effects.
    // 2.2.9: tries the sender's default transport first, then the
    // other one, then same-Wi-Fi. The default is the hotspot unless
    // the sender picked Wi-Fi Direct on the Send screen.
    suspend fun setupDirect(srv: TransferServer): Pair<TransferDescriptor?, String?> {
        var descriptor = srv.descriptor
        var usedMode: DirectMode? = null
        var usedSsid: String? = null
        var usedFreqMHz = 0
        var directError: String? = null
        // 2.2.13: Auto rates the phone and picks the fastest
        // transport for it; a fixed default uses its own order.
        // 2.2.62: uses the state refreshed at send initiation,
        // not a fresh channel call here.
        val order = if (defaultMode == DirectMode.AUTO) {
            autoTransportOrder(supports5GHz, p2pManager.isAvailable())
        } else {
            directTransportOrder(defaultMode)
        }
        val first = order[0]
        val second = order[1]
        val firstName = if (first == DirectMode.HOTSPOT) "Hotspot" else "Wi-Fi Direct"
        val secondName = if (second == DirectMode.HOTSPOT) "Hotspot" else "Wi-Fi Direct"
        // 2.2.30: a stale P2P group kills the hotspot start. The
        // hotspot's own stop() only closes its reservation; it does
        // not tear down a Wi-Fi Direct group, and startLocalOnlyHotspot
        // fails with ERROR_INCOMPATIBLE_MODE while the radio is in
        // P2P mode. The group can linger after a previous transfer
        // (removeGroup is async) or after the app was killed, so a
        // hotspot start right after a P2P transfer always failed,
        // and the retry never helped because nothing ever stopped
        // the group. switchToHotspot already stops the group first
        // (2.2.23); the initial start here did not. Now both paths
        // stop the opposing transport and let the radio settle
        // before starting.
        try {
            val info = if (first == DirectMode.HOTSPOT) {
                // 2.2.30: stop the P2P group AND wait until it is
                // actually gone before starting the hotspot.
                // stopAndWait polls until the group is gone (or 5s),
                // so the radio is really free.
                p2pManager.stopAndWait()
                hotspotManager.start()
            } else {
                hotspotManager.stop()
                p2pManager.startGroup(defaultBandMHz)
            }
            descriptor = srv.descriptorFor(info)
            usedMode = first
            usedSsid = info.ssid
            if (first == DirectMode.P2P) {
                usedFreqMHz = info.frequencyMHz
                // 5 GHz was asked for but the group came up on
                // 2.4 GHz: this phone cannot hold a 5 GHz group,
                // so remember it and grey the option out.
                if (defaultBandMHz == 5180 && usedFreqMHz in 1 until 5000) {
                    saveNo5GHz(context, true)
                    supports5GHz = false
                    defaultBandMHz = 2437
                }
            }
        } catch (e: Exception) {
            directError = e.message
            // 2.2.63: if the first try was 5 GHz Wi-Fi Direct and
            // it failed, retry Wi-Fi Direct on 2.4 GHz BEFORE the
            // hotspot. The hotspot start right after a failed P2P
            // group often fails too (the radio is still settling),
            // so the old order fell straight through to same-Wi-Fi.
            // 2.4 GHz Wi-Fi Direct is the natural retry, and if it
            // works 5 GHz is remembered as failed and greyed out.
            var recovered = false
            if (first == DirectMode.P2P && defaultBandMHz == 5180) {
                try {
                    p2pManager.stopAndWait()
                    val info = p2pManager.startGroup(2437)
                    descriptor = srv.descriptorFor(info)
                    usedMode = DirectMode.P2P
                    usedSsid = info.ssid
                    usedFreqMHz = info.frequencyMHz
                    saveNo5GHz(context, true)
                    supports5GHz = false
                    defaultBandMHz = 2437
                    saveDefaultBandMHz(context, 2437)
                    directWarning = "5 GHz did not start, using 2.4 GHz instead."
                    recovered = true
                } catch (_: Exception) {
                    // 2.4 GHz Wi-Fi Direct failed too, fall through
                    // to the second transport below.
                }
            }
            if (!recovered) {
            try {
                val info = if (second == DirectMode.HOTSPOT) {
                    p2pManager.stopAndWait()
                    hotspotManager.start()
                } else {
                    hotspotManager.stop()
                    p2pManager.startGroup(defaultBandMHz)
                }
                descriptor = srv.descriptorFor(info)
                usedMode = second
                usedSsid = info.ssid
                if (second == DirectMode.P2P) usedFreqMHz = info.frequencyMHz
                // The default transport failed, so the QR shows the
                // other one. Say why on the QR card instead of
                // silently using it, or nobody can tell whether the
                // default ever had a chance.
                directWarning = "$firstName did not start: ${e.message}. " +
                    "Using ${if (second == DirectMode.HOTSPOT) "the hotspot" else "Wi-Fi Direct"} instead."
            } catch (e2: Exception) {
                // 1.0.7: keep the first reason too. Overwriting it
                // with the second reason hid why the default failed,
                // which is the one that matters.
                directError = "$firstName: ${e.message}. $secondName: ${e2.message}."
                if (descriptor.host != "0.0.0.0") {
                    usedMode = DirectMode.SAME_WIFI
                    // Do not silently fall back: same Wi-Fi can fail
                    // when the router blocks phone to phone traffic,
                    // so the sender must see why the direct
                    // connection did not start.
                    directWarning = "Direct connection failed: ${e.message} / ${e2.message}. " +
                        "Using same Wi-Fi instead, which may not work if your router blocks phone to phone traffic."
                }
            }
            }
        }
        return if (usedMode == null) {
            null to directError
        } else {
            mode = usedMode
            ssid = usedSsid
            p2pFreqMHz = usedFreqMHz
            descriptor to directError
        }
    }

    // 1.0.16: Pair again after a disconnect. If the network we
    // advertised is still up, the old QR still works, just show it
    // again. If it died, for example the phone joined a Wi-Fi
    // network and the hotspot was torn down, the old QR points at a
    // dead address, so release the stale hotspot and re-establish
    // the connection, then show a fresh QR for the same session.
    // The receiver scans it with Scan new QR and resumes from
    // where it stopped.
    fun pairAgain() {
        val gen = transportGeneration.incrementAndGet()
        showDisconnectDialog = false
        val srv = server ?: return
        // 2.2.14: rebuild the QR from the server's current done
        // count, so the receiver resumes from the files still
        // unsent instead of from the beginning. The network and
        // session are unchanged, only the done count is fresh.
        fun refreshPayload() {
            payload?.let { old ->
                TransferDescriptor.fromQrPayload(old)?.let { desc ->
                    payload = desc.copy(doneCount = srv.doneCount()).toQrPayload()
                }
            }
        }
        if (isWindowsShare) {
            // The PC reads the same LAN QR and the server is still
            // running on the same address, so just show it again.
            // Re-running setupDirect would switch the phone to a
            // hotspot the PC cannot join by itself.
            refreshPayload()
            showQrAgain = true
            return
        }
        val currentHost = payload?.let { TransferDescriptor.fromQrPayload(it)?.host }
        val addrs = DirectNetworkHelper.interfaceAddresses()
        if (currentHost != null && currentHost != "0.0.0.0" &&
            addrs.isNotEmpty() && currentHost in addrs
        ) {
            refreshPayload()
            showQrAgain = true
            return
        }
        hotspotManager.stop()
        scope.launch(Dispatchers.IO) {
            if (gen != transportGeneration.get()) return@launch
            val (descriptor, directError) = setupDirect(srv)
            if (gen != transportGeneration.get()) { hotspotManager.stopIfSsid(descriptor?.ssid); p2pManager.stopIfGroup(descriptor?.ssid); return@launch }
            withContext(Dispatchers.Main) {
                if (gen != transportGeneration.get()) return@withContext
                if (descriptor == null) {
                    error = "Could not restart the connection: ${directError ?: "no Wi-Fi"}."
                    showDisconnectDialog = true
                } else {
                    srv.shownHost = descriptor.host
                    payload = descriptor.toQrPayload()
                    showQrAgain = true
                }
            }
        }
    }

    // 2.0.0: Wi-Fi Direct fallback, second QR. When the receiver
    // cannot connect over the hotspot (it drops the no-internet
    // network for home Wi-Fi), the sender switches to a Wi-Fi
    // Direct group and shows a second QR. The receiver scans it and
    // joins the group the same way it joined the hotspot. Same
    // session, same files, same token, only the network changes, so
    // a receiver that already saved files resumes them. The server
    // keeps running on all interfaces, so it needs no restart. A
    // P2P group is a direct device-to-device link on its own
    // interface, not a regular Wi-Fi association competing with home
    // Wi-Fi, so the system is much less likely to tear it down.
    // Not for Windows sharing: the PC cannot join a P2P group.
    fun switchToP2p() {
        val srv = server ?: return
        // 2.2.32: also allow switching from same-Wi-Fi (Auto picks
        // same-Wi-Fi first when the sender is on Wi-Fi; if the
        // receiver is not on that network, the sender needs a way
        // to switch to a direct transport).
        if ((mode != DirectMode.HOTSPOT && mode != DirectMode.SAME_WIFI) || isWindowsShare || switchingToP2p) return
        switchingToP2p = true
        val gen = transportGeneration.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            // 2.2.63: try the default band first, then 2.4 GHz if
            // 5 GHz failed, before giving up and restoring the
            // hotspot. A 5 GHz failure here used to go straight to
            // the hotspot, which often failed too right after the
            // failed group, leaving no connection at all.
            var info: DirectNetworkInfo? = null
            var p2pError: Exception? = null
            for (bandMHz in listOf(defaultBandMHz, 2437).distinct()) {
                try {
                    hotspotManager.stop()
                    if (gen != transportGeneration.get()) break
                    info = p2pManager.startGroup(bandMHz)
                    if (gen != transportGeneration.get()) { p2pManager.stopIfGroup(info?.ssid); info = null; break }
                    if (bandMHz == 5180 && info.frequencyMHz in 1 until 5000) {
                        // 5 GHz asked for, group came up on 2.4 GHz.
                        saveNo5GHz(context, true)
                        withContext(Dispatchers.Main) {
                            if (gen != transportGeneration.get()) { switchingToP2p = false; return@withContext }
                            supports5GHz = false
                            defaultBandMHz = 2437
                        }
                    }
                    p2pError = null
                    break
                } catch (e: Exception) {
                    p2pError = e
                    if (bandMHz == 5180) {
                        // 5 GHz failed: remember it and grey it out,
                        // then try 2.4 GHz.
                        saveNo5GHz(context, true)
                        withContext(Dispatchers.Main) {
                            if (gen != transportGeneration.get()) { switchingToP2p = false; return@withContext }
                            supports5GHz = false
                            defaultBandMHz = 2437
                            saveDefaultBandMHz(context, 2437)
                        }
                        try { p2pManager.stopAndWait() } catch (_: Exception) { }
                    }
                }
            }
            val started = info
            if (started != null) {
                val descriptor = srv.descriptorFor(started)
                withContext(Dispatchers.Main) {
                    if (gen != transportGeneration.get()) { switchingToP2p = false; return@withContext }
                    srv.shownHost = descriptor.host
                    mode = DirectMode.P2P
                    ssid = started.ssid
                    p2pFreqMHz = started.frequencyMHz
                    directWarning = null
                    payload = descriptor.toQrPayload()
                    showQrAgain = true
                    switchingToP2p = false
                }
            } else {
                val e = p2pError
                // Wi-Fi Direct would not start: put the hotspot back
                // so the receiver still has a QR to scan.
                try {
                    // 2.2.30: same as switchToHotspot — a partially
                    // formed or stale P2P group holds the radio, so
                    // wait until it is actually gone before the
                    // hotspot starts.
                    p2pManager.stopAndWait()
                    val hotInfo = hotspotManager.start()
                    val descriptor = srv.descriptorFor(hotInfo)
                    withContext(Dispatchers.Main) {
                        if (gen != transportGeneration.get()) { switchingToP2p = false; return@withContext }
                        srv.shownHost = descriptor.host
                        mode = DirectMode.HOTSPOT
                        ssid = hotInfo.ssid
                        p2pFreqMHz = 0
                        directWarning = "Wi-Fi Direct did not start: ${e?.message}. Hotspot restored, scan again."
                        payload = descriptor.toQrPayload()
                        showQrAgain = true
                        switchingToP2p = false
                    }
                } catch (_: Exception) {
                    withContext(Dispatchers.Main) {
                        if (gen != transportGeneration.get()) { switchingToP2p = false; return@withContext }
                        error = "Wi-Fi Direct did not start: ${e?.message}."
                        switchingToP2p = false
                    }
                }
            }
        }
    }

    // 2.2.9: the mirror of switchToP2p — switch back from a Wi-Fi
    // Direct group to the hotspot. Shown when the default is Wi-Fi
    // Direct and the sender wants the hotspot instead. Same session,
    // same files, same token, only the network changes.
    fun switchToHotspot() {
        val srv = server ?: return
        // 2.2.32: also allow switching from same-Wi-Fi (Auto picks
        // same-Wi-Fi first when the sender is on Wi-Fi; if the
        // receiver is not on that network, the sender needs a way
        // to switch to a direct transport).
        if ((mode != DirectMode.P2P && mode != DirectMode.SAME_WIFI) || isWindowsShare || switchingToHotspot) return
        switchingToHotspot = true
        val gen = transportGeneration.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            try {
                // 2.2.30: stop the P2P group AND wait until it is
                // actually gone. The old stop() + fixed 1.5s delay
                // was not enough — removeGroup is async, and the
                // radio stayed in P2P mode, so the hotspot never
                // started until the app was closed. stopAndWait
                // polls until the group is gone (or 5s), so the
                // radio is really free before the hotspot starts.
                p2pManager.stopAndWait()
                if (gen != transportGeneration.get()) { switchingToHotspot = false; return@launch }
                val info = hotspotManager.start()
                if (gen != transportGeneration.get()) { hotspotManager.stopIfSsid(info.ssid); switchingToHotspot = false; return@launch }
                val descriptor = srv.descriptorFor(info)
                withContext(Dispatchers.Main) {
                    if (gen != transportGeneration.get()) { switchingToHotspot = false; return@withContext }
                    srv.shownHost = descriptor.host
                    mode = DirectMode.HOTSPOT
                    ssid = info.ssid
                    p2pFreqMHz = 0
                    directWarning = null
                    payload = descriptor.toQrPayload()
                    showQrAgain = true
                    switchingToHotspot = false
                }
            } catch (e: Exception) {
                // Hotspot would not start: put the Wi-Fi Direct
                // group back so the receiver still has a QR to scan.
                try {
                    val info = p2pManager.startGroup(defaultBandMHz)
                    val descriptor = srv.descriptorFor(info)
                    withContext(Dispatchers.Main) {
                        srv.shownHost = descriptor.host
                        mode = DirectMode.P2P
                        ssid = info.ssid
                        p2pFreqMHz = info.frequencyMHz
                        directWarning = "Hotspot did not start: ${e.message}. Wi-Fi Direct restored, scan again."
                        payload = descriptor.toQrPayload()
                        showQrAgain = true
                        switchingToHotspot = false
                    }
                } catch (_: Exception) {
                    withContext(Dispatchers.Main) {
                        error = "Hotspot did not start: ${e.message}."
                        switchingToHotspot = false
                    }
                }
            }
        }
    }

    // 2.2.52: switch the P2P group's band without changing the
    // transport. The group is torn down and recreated on the
    // requested frequency, same session, same files, same token,
    // only the network changes — the QR refreshes and the receiver
    // scans the new code. Used by the manual band button in the QR
    // dialog and by the auto-downgrade watchdog. If the new group
    // fails to start, the old band is restored so the receiver
    // still has a QR to scan.
    fun switchBand(freqMHz: Int) {
        val srv = server ?: return
        if (mode != DirectMode.P2P || isWindowsShare || switchingBand) return
        if (p2pFreqMHz == freqMHz) return
        switchingBand = true
        val gen = transportGeneration.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            try {
                p2pManager.stopAndWait()
                if (gen != transportGeneration.get()) { switchingBand = false; return@launch }
                val info = p2pManager.startGroup(freqMHz)
                if (gen != transportGeneration.get()) { p2pManager.stopIfGroup(info.ssid); switchingBand = false; return@launch }
                val descriptor = srv.descriptorFor(info)
                withContext(Dispatchers.Main) {
                    if (gen != transportGeneration.get()) { switchingBand = false; return@withContext }
                    srv.shownHost = descriptor.host
                    ssid = info.ssid
                    p2pFreqMHz = info.frequencyMHz
                    directWarning = if (freqMHz >= 5000) {
                        "Switched to 5 GHz — scan the new code."
                    } else {
                        "Switched to 2.4 GHz — scan the new code."
                    }
                    payload = descriptor.toQrPayload()
                    showQrAgain = true
                    switchingBand = false
                }
            } catch (e: Exception) {
                try {
                    val info = p2pManager.startGroup(p2pFreqMHz.takeIf { it > 0 })
                    val descriptor = srv.descriptorFor(info)
                    withContext(Dispatchers.Main) {
                        srv.shownHost = descriptor.host
                        ssid = info.ssid
                        p2pFreqMHz = info.frequencyMHz
                        directWarning = "Band switch failed: ${e.message}. Previous band restored, scan again."
                        payload = descriptor.toQrPayload()
                        showQrAgain = true
                        switchingBand = false
                    }
                } catch (_: Exception) {
                    withContext(Dispatchers.Main) {
                        error = "Band switch failed: ${e.message}."
                        switchingBand = false
                    }
                }
            }
        }
    }

    // 2.2.52: the auto-downgrade watchdog. A 5 GHz group is
    // invisible to a 2.4 GHz-only receiver, and the sender cannot
    // know the receiver's band before the group exists. So after
    fun startTransfer(windows: Boolean = false) {
        if (selected.isEmpty()) return
        isWindowsShare = windows
        // Pre-send check: do not start a transfer that can only fall
        // through to Wi-Fi Direct when Wi-Fi or Location is off.
        // Windows sharing is same-Wi-Fi only, so it only needs
        // Wi-Fi on, no Location and no Wi-Fi permission.
        val missing = if (windows) windowsRequirementsMissing() else requirementsMissing()
        if (missing.isNotEmpty()) {
            missingRequirements = missing
            showRequirementsDialog = true
            return
        }
        missingRequirements = emptyList()
        showRequirementsDialog = false
        // 2.3.16: a new session starts here, so the previous
        // session is struck down now, not 35s later and not
        // after hashing. Cancel its delayed stop first, or the
        // timer can fire mid-hash and stop the transport the
        // new session is about to use. Stop its server too —
        // it has served its files, and the receiver already
        // has them; /done from the old receiver is no longer
        // needed once the user moves on. The hotspot and P2P
        // group are restarted by setupDirect below.
        state.pendingStopJob?.cancel()
        state.pendingStopJob = null
        state.server.value?.stop()
        state.server.value = null
        // 2.2.62: fresh 5 GHz channel check, only now that a send
        // is actually starting — never on app open, and never with
        // Wi-Fi off (the requirements check above already ensures
        // it is on). Updates the saved answer and forces the
        // default band to 2.4 GHz when this phone has no 5 GHz.
        if (isWifiEnabled(context)) {
            supports5GHz = supports5GHzP2p(context)
            if (!supports5GHz) defaultBandMHz = 2437
        }
        phase = SendPhase.PREPARING
        error = null
        directWarning = null
        prepareCancelled.set(false)
        prepareJob = scope.launch(Dispatchers.IO) {
            try {
                // No zip in 1.0.3: files are sent as-is. Hash each file
                // once here, in the background, so the receiver can
                // verify every file as it lands. This is a read pass,
                // not an archive, and nothing is copied to a zip.
                val total = selected.sumOf { it.size }
                val hashed = selected.mapIndexed { i, item ->
                    if (prepareCancelled.get()) throw CancellationException("Verify cancelled")
                    preparingStatus = "Checking files… ${i + 1} of ${selected.size}"
                    val hash = try {
                        openSelectedFile(item).use { input ->
                            xxhashInputStream(input, item.size)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // 2.3.43: a file that cannot be hashed is
                        // not sent unverified. Fail the prepare
                        // with the file named.
                        throw Exception("Could not read ${item.name} to verify it: ${e.message}")
                    }
                    item.copy(xxhash = hash)
                }
                // 2.3.46: cancel during hashing must not start
                // the server/hotspot/QR afterwards.
                if (prepareCancelled.get()) throw CancellationException("Verify cancelled")
                withContext(Dispatchers.Main) { onSelectedChange(hashed) }
                totalBytes = total
                sentBytes = 0L
                speedMeter.reset()
                speedText = ""
                // 2.3.9: fresh session, fresh done flag. The latch
                // starts false. The previous session's delayed stop
                // and server were already struck down when this
                // transfer started, before hashing, so the timer
                // can never fire mid-hash.
                state.receiverDoneLatched.value = false
                val session = TransferServer.newSessionId()
                val token = TransferServer.newToken()
                val expiry = System.currentTimeMillis() + 10 * 60 * 1000
                val srv = TransferServer(
                    hashed, ::openSelectedFile, session, token, expiry, hashed.size, total,
                    sessionKey = dev.idebugger.bridge.transfer.BridgeCrypto.keyBytes(
                        dev.idebugger.bridge.transfer.BridgeCrypto.newKey()
                    )
                )
                // 1.0.23: the receiver files this transfer under
                // Downloads/Bridge/<this device's name>.
                srv.senderName = senderDeviceName(context)
                if (prepareCancelled.get()) throw CancellationException("Verify cancelled")
                srv.start()
                server = srv
                val (descriptor, directError) = if (windows) {
                    // Same-Wi-Fi only: the PC cannot join the phone's
                    // hotspot or a Wi-Fi Direct group by itself. The
                    // plain descriptor already carries the LAN IP and
                    // the same-wifi mode.
                    val d = srv.descriptor
                    if (d.host == "0.0.0.0") {
                        null to "Not connected to Wi-Fi. Join the same network as the PC first."
                    } else {
                        mode = DirectMode.SAME_WIFI
                        ssid = null
                        d to null
                    }
                } else {
                    setupDirect(srv)
                }
                withContext(Dispatchers.Main) {
                    prepareJob = null
                    if (descriptor == null) {
                        phase = SendPhase.NO_WIFI
                        error = if (windows) directError ?: "Not connected to Wi-Fi."
                        else "No direct connection worked: ${directError ?: "no Wi-Fi"}."
                        // 2.2.12: no transport worked, so the server
                        // has nothing to serve. Stop it here, or it
                        // keeps running with no transfer — and the
                        // collectors below would push progress for a
                        // transfer that never started, which starts
                        // the progress service and leaves its
                        // "waiting for receiver" notification stuck,
                        // and the app crashes when it is closed.
                        stopAll()
                    } else {
                        srv.shownHost = descriptor.host
                        payload = descriptor.toQrPayload()
                        expiresAt = expiry
                        phase = SendPhase.WAITING
                        // 1.0.22: keep the transfer alive in the
                        // background from the moment the QR is up.
                        TransferService.start(context, sending = true)
                    }
                }
                // 2.2.12: no transfer started (the server was stopped
                // above), so there is nothing to watch. Skip the
                // collectors, or the sentBytes one fires at once and
                // pushes progress for a transfer that never started.
                if (descriptor == null) return@launch
                // Watch server state and bytes sent, for the progress UI.
                // 2.3.43: all collectors under one job, cancelled
                // by stopSendSession; they used to leak per send.
                state.collectorJob?.cancel()
                state.collectorJob = Job()
                scope.launch(state.collectorJob!!) {
                    srv.sentBytes.collect { sentBytes = it; pushServiceProgress(); pushSpeedLine() }
                }
                scope.launch(state.collectorJob!!) {
                    srv.currentIndex.collect { currentIndex = it }
                }
                scope.launch(state.collectorJob!!) {
                    srv.currentSent.collect { currentSent = it }
                }
                // 2.2.54: per-file sent bytes, for the multi-card UI.
                // 2.3.33: sync per key into the snapshot map, so
                // only the files that actually moved notify their
                // card. Replacing the whole map would invalidate
                // every card on every chunk.
                scope.launch(state.collectorJob!!) {
                    srv.sentByIndexFlow.collect { map ->
                        val stale = sentByIndex.keys.filter { it !in map }
                        for (k in stale) sentByIndex.remove(k)
                        for ((k, v) in map) {
                            if (sentByIndex[k] != v) sentByIndex[k] = v
                        }
                        // 2.3.36: the started set only changes when
                        // a file starts or confirms, so the card
                        // list never recomposes per chunk.
                        val keys = map.keys.toSet()
                        if (startedIndices != keys) startedIndices = keys
                    }
                }
                scope.launch(state.collectorJob!!) {
                    srv.ackedIndicesFlow.collect { acked = it }
                }
                // 2.3.9: mirror the server's receiver-done flag
                // into the latch. This collector holds the server,
                // so it keeps working after stopAll() nulls the
                // session's server reference — the completed
                // screen reads the latch, not the nulled server.
                scope.launch(state.collectorJob!!) {
                    srv.receiverDone.collect { state.receiverDoneLatched.value = it }
                }
                scope.launch(state.collectorJob!!) {
                    // 2.3.9: the parameter is named srvState, not
                    // state — state is the SendState here, and the
                    // COMPLETED branch below needs it (the delayed
                    // stop reads state.pendingStopJob).
                    srv.state.collect { srvState ->
                        when (srvState) {
                            TransferServer.State.PAUSED -> {
                                // 2.3.42: receiver paused. Stay on
                                // the transfer screen, server held
                                // open, no disconnect dialog.
                                phase = SendPhase.DOWNLOADING
                                state.receiverPaused.value = true
                                disconnected = false
                                showDisconnectDialog = false
                            }
                            TransferServer.State.DOWNLOADING -> {
                                phase = SendPhase.DOWNLOADING
                                state.receiverPaused.value = false
                                disconnected = false
                                showDisconnectDialog = false
                                showQrAgain = false
                                // The receiver is back and working
                                // (it fetched the manifest to resume).
                                // If the transfer had already been
                                // marked done, a 35s stop was counting
                                // down — cancel it, or it fires
                                // mid-recovery and kills the session
                                // while the receiver is still deduping.
                                state.pendingStopJob?.cancel()
                                state.pendingStopJob = null
                                // 2.2.15: first download marks the
                                // start, for the You tab's time.
                                // A resume keeps the original start,
                                // so a re-paired transfer still counts
                                // its whole time, not just the tail.
                                if (transferStartMs[0] == 0L) transferStartMs[0] = System.currentTimeMillis()
                                pushServiceProgress(force = true)
                            }
                            // 1.0.9: the receiver dropped mid-transfer.
                            // Stay on the transfer screen and pop up the
                            // choice: pair again and resume, or cancel.
                            TransferServer.State.DISCONNECTED -> {
                                disconnected = true
                                showDisconnectDialog = true
                            }
                            TransferServer.State.COMPLETED -> {
                                phase = SendPhase.COMPLETED
                                disconnected = false
                                showDisconnectDialog = false
                                showQrAgain = false
                                // 2.2.15: record the completed send
                                // for the Bridge tab's stats. All files
                                // are acked here, so totalBytes is what
                                // actually went out. Duration is from
                                // the first download, so a resumed
                                // transfer counts its whole time.
                                val started = transferStartMs[0]
                                if (started > 0L) {
                                    // 2.2.15: the recent list shows the
                                    // file's name for a single file, or
                                    // "N files" when several went at once.
                                    val displayName = if (selected.size == 1) {
                                        selected[0].name
                                    } else {
                                        "${selected.size} files"
                                    }
                                    // 2.2.17: a single file's location
                                    // goes into the history so the You
                                    // page can show its thumbnail. A
                                    // multi-file transfer has no single
                                    // file, so its row falls back to
                                    // the direction glyph.
                                    val thumbPath = if (selected.size == 1) {
                                        selected[0].filePath ?: ""
                                    } else ""
                                    TransferStats.recordSent(
                                        context,
                                        totalBytes,
                                        acked.size,
                                        System.currentTimeMillis() - started,
                                        displayName,
                                        thumbPath
                                    )
                                    transferStartMs[0] = 0L
                                }
                                // 2.3.9: do NOT stop everything
                                // here. The receiver sends /done
                                // only after it has finalised the
                                // last file, which is after the
                                // last ack — so stopping the server
                                // on the last ack closed the door
                                // on /done: all three retries hit a
                                // dead server, and "Send more
                                // files" warned forever that the
                                // receiver had not finished. The
                                // server stops itself — /done stops
                                // it 500ms after answering, and the
                                // 30s fallback stops it if /done
                                // never comes — so the UI only stops
                                // the hotspot and the service 35s
                                // later, and only if no new session
                                // has started since.
                                state.pendingStopJob?.cancel()
                                state.pendingStopJob = scope.launch(state.collectorJob!!) {
                                    delay(35_000)
                                    if (state.server.value == srv) {
                                        stopAll()
                                    }
                                    state.pendingStopJob = null
                                }
                            }
                            TransferServer.State.FAILED -> {
                                phase = SendPhase.FAILED
                                error = "Transfer failed. Tap Start again to retry with a fresh QR."
                                // 2.2.12: the transfer is over, so stop
                                // the server and the progress service,
                                // or its "waiting for receiver"
                                // notification stays up with nothing
                                // behind it. Same as COMPLETED.
                                stopAll()
                            }
                            TransferServer.State.EXPIRED -> {
                                phase = SendPhase.FAILED
                                disconnected = false
                                showDisconnectDialog = false
                                showQrAgain = false
                                error = "This transfer session expired"
                                // 2.2.12: same as FAILED — the session
                                // is over, stop everything.
                                stopAll()
                            }
                            else -> {}
                        }
                    }
                }
            } catch (e: CancellationException) {
                // Cancelled by the user (Cancel button). The UI was
                // already reset by cancelPrepare; do not show an
                // error or change the phase.
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    prepareJob = null
                    phase = SendPhase.FAILED
                    error = "Could not start the transfer: ${e.message}"
                }
            }
        }
    }

    // 1.0.6: the file list used to push the send button far down the
    // scroll. The list scrolls now and the send button stays pinned
    // to the bottom bar, always reachable.
    Column(
        modifier = modifier.fillMaxSize().padding(16.dp)
    ) {
        // 1.0.9: once the receiver connects, the picker goes away
        // and a dedicated transfer screen takes its place, overall
        // progress on top and the current file below it.
        if (phase == SendPhase.FAILED || phase == SendPhase.NO_WIFI) {
            AnimatedContent(targetState = phase, modifier = Modifier.weight(1f), label = "transferState") { statePhase ->
            Column(
                Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                when (statePhase) {
                    SendPhase.COMPLETED -> {
                        Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(72.dp))
                        Spacer(Modifier.height(16.dp))
                        Text("Transfer complete", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            if (isWindowsShare) "All files were downloaded by the PC."
                            else "All files were downloaded by the other phone.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    SendPhase.FAILED -> {
                        Icon(Icons.Filled.Error, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(72.dp))
                        Spacer(Modifier.height(16.dp))
                        Text("Transfer failed", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(8.dp))
                        Text("The connection was lost before everything arrived.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        error?.let {
                            Spacer(Modifier.height(8.dp))
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    else -> {
                        Icon(Icons.Filled.WifiOff, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(72.dp))
                        Spacer(Modifier.height(16.dp))
                        Text("No direct connection", style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.height(8.dp))
                        Text("Turn on Wi-Fi and Location, then try again.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        error?.let {
                            Spacer(Modifier.height(8.dp))
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
                OutlinedButton(
                    onClick = { phase = SendPhase.PICKING },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Cancel") }
            }
            }
        } else if (phase == SendPhase.DOWNLOADING || phase == SendPhase.COMPLETED) {
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 2.2.52: LazyColumn, not a scrolling Column — the
                // file list below is only composed for the rows on
                // screen, so a 736-file transfer no longer composes
                // 736 cards and thumbnails at once and stutters (or
                // nearly crashes) a low-end phone like the Nokia G20.
                LazyColumn(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                // 2.2.52: the header is one item, but its content
                // sits in a Column with the same 12dp gaps the old
                // scrolling Column had — without it the title, mode,
                // progress and file card stack with no gap at all
                // and the spacing looks broken.
                // 2.3.36: every item in this list has a stable
                // key, so the scroll position anchors to the item
                // on screen by identity, not by position. A card
                // expanding or confirming above the viewport then
                // never moves what the user is looking at, even
                // mid-scroll in the Files section.
                item(key = "header") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (phase == SendPhase.COMPLETED) "Done" else if (state.receiverPaused.value) "Paused by receiver" else "Sending…", style = MaterialTheme.typography.headlineMedium)
                Text(
                    when (mode) {
                        DirectMode.HOTSPOT -> "Direct connection • Hotspot"
                        DirectMode.P2P -> "Direct connection • Wi-Fi Direct"
                        else -> "Same Wi-Fi"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (totalBytes > 0) {
                    val pct = (sentBytes * 100 / totalBytes).coerceIn(0, 100)
                    val speed = speedText.substringBefore(" • ").takeIf { it.isNotEmpty() }
                    val eta = speedText.substringAfter(" • ", "").takeIf { it.isNotEmpty() }
                    Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "${formatSize(sentBytes)} of ${formatSize(totalBytes)} ($pct%)",
                            style = MaterialTheme.typography.titleMedium
                        )
                        if (speed != null) {
                            Text(
                                speed,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                    LinearProgressIndicator(
                        progress = { (sentBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    // 2.2.19: the speed sits on the overall row, the
                    // ETA stays under the bar.
                    if (eta != null) {
                        Text(
                            eta,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                } // end of the header Column
                } // end of the header item
                // 2.3.33: one lazy item per shown file, each its
                // own card (SendFileCard). Before this the cards
                // all lived inside the header item, so one file's
                // chunk recomposed every card at once — with 800
                // files that is the lag. Now each card reads only
                // its own key from the snapshot map, so only the
                // file that moved recomposes, and only the cards
                // on screen are composed at all.
                // 2.3.36: only the transferring files and the
                // next 2 in line get cards — normal cards for the
                // transferring ones, small cards for the next 2.
                // Everything past the next 2 stays hidden until
                // it moves up. Confirmed files are in the Files
                // list below.
                // 2.3.37: no finish animation — cards appear and
                // vanish instantly. Every item is keyed, so the
                // list holds the scroll position by key while
                // files finish above the Files list.
                val transferring = selected.indices.filter { it !in acked && it in startedIndices }
                val upcoming = selected.indices.filter { it !in acked && it !in startedIndices }.take(2)
                val activeCards = (transferring + upcoming).distinct().sorted()
                items(activeCards, key = { "card-$it" }) { i ->
                    val current = selected.getOrNull(i) ?: return@items
                    SendFileCard(
                        i, selected.size, current, sentByIndex,
                        started = i in startedIndices
                    )
                }
                // 2.2.21: the "Files" heading separates the live
                // file progress above from the list of files
                // already sent below. It only shows once at least
                // one file is done, so it never heads an empty list.
                if (phase == SendPhase.COMPLETED) {
                    item(key = "success") {
                        Column(
                            Modifier.fillMaxWidth().padding(top = 24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(72.dp))
                            Spacer(Modifier.height(8.dp))
                            Text("Transfer complete", style = MaterialTheme.typography.titleLarge)
                            Text(
                                if (isWindowsShare) "All files were downloaded by the PC."
                                else "All files were downloaded by the other phone.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                if (acked.isNotEmpty()) {
                    item(key = "files-heading") {
                        Text(
                            "Files",
                            style = MaterialTheme.typography.headlineSmall,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                }
                // 1.0.22: the files the receiver confirmed, listed
                // the same way the Receive screen lists what arrived.
                // Lazy: only the rows on screen are composed.
                // 2.3.36: keyed by file, so the scroll holds
                // still while rows land above the view.
                // 2.3.37: rows appear instantly, no fade.
                items(acked.sorted(), key = { "done-$it" }) { i ->
                    val sent = selected.getOrNull(i) ?: return@items
                    Card {
                        Row(
                            Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            // 2.2.15: same thumbnail as the pick list.
                            FileThumbnail(sent.filePath?.let { File(it) })
                            Column(Modifier.weight(1f)) {
                                Text(sent.relativePath, style = MaterialTheme.typography.bodyMedium)
                                Text(formatSize(sent.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                item(key = "trailing") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (phase != SendPhase.COMPLETED) {
                    Text("Timer paused while downloading", style = MaterialTheme.typography.bodyMedium)
                }
                if (disconnected) {
                    Text(
                        "Waiting for the receiver to pair again…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                    Button(onClick = { pairAgain() }) { Text("Show QR again") }
                }
                } // end of the trailing Column
                } // end of the trailing item
                }
                if (phase == SendPhase.COMPLETED) {
                    Button(
                        onClick = {
                            if (receiverDone) {
                                TransferService.stop(context)
                                phase = SendPhase.PICKING; onSelectedChange(emptyList()); skipped = 0; payload = null
                            } else {
                                showReceiverNotDoneDialog = true
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Send more files") }
                } else {
                    OutlinedButton(onClick = { cancelTransfer() }, modifier = Modifier.fillMaxWidth()) { Text("Cancel transfer") }
                }
            }
        } else {
        // 2.2.59: the picker is a LazyColumn, not a scrolling
        // Column — picking a folder with hundreds of files no
        // longer composes every card and thumbnail at once and
        // stutters a low-end phone like the Nokia G20. The header
        // is one item whose content sits in a Column with the same
        // 12dp gaps the old scrolling Column had — without it the
        // title, buttons and count stack with no gap and the
        // spacing looks broken (the 2.2.52 lesson).
        val pickingLocked = scanning || phase == SendPhase.PREPARING || phase == SendPhase.COMPLETED
        val groups = selected.groupBy {
            if (it.relativePath.contains("/")) it.relativePath.substringBefore("/")
            else "file:" + it.key
        }
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
        item {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Bridge", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Move files phone to phone, no internet, no account. Pick files or folders, add more again, duplicates are skipped, then show the QR.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // 2.2.13: no "granted" line when access is on. The card
        // above only appears when access is missing, so its
        // absence already says it is granted — a standalone line
        // just restated that.
        if (!fullAccess) {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Full file access", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Bridge needs All files access to read folders you pick and to save received files to Downloads. Without it, you can still pick single files, but folders may be incomplete.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Button(onClick = { openFullAccessSettings() }) { Text("Grant all files access") }
                }
            }
        }

        // 1.0.28: a FlowRow, not a Row. On a narrow phone the four
        // buttons did not fit and "Clear" wrapped into "C / le /
        // ar" and was cut off at the edge. A FlowRow wraps the
        // buttons cleanly onto a second line instead, so every
        // button stays whole and reachable.
        // 1.0.31: the pick buttons are locked while a folder is
        // scanning or the files are being checked. Before this,
        // picking a second folder mid-scan cancelled the first
        // scan and its files never appeared, and changing the
        // list mid-check left the server with a stale file list.
        // The lock lifts when the scan or the check finishes, or
        // when the user cancels it.
        // 2.2.13: also locked once the send finishes. The list
        // still shows the files that were just sent, and the
        // bottom bar is "Send more files" — changing the list
        // now would leave the finished screen describing files
        // that are no longer there. Tapping "Send more files"
        // goes back to picking and unlocks everything.
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(onClick = { pickFiles.launch(arrayOf("*/*")) }, enabled = !pickingLocked) { Text("Add files") }
            OutlinedButton(onClick = { pickFolder.launch(null) }, enabled = !pickingLocked) { Text("Add folder") }
            // 1.0.24: send an installed app's APK, straight from
            // the app list, instead of hunting for the APK file.
            OutlinedButton(onClick = { showAppPicker = true }, enabled = !pickingLocked) { Text("Add app") }
        }

        // 2.2.18: Clear sits on the selection line now, at the
        // right end, instead of in the pick-button row — it was
        // wrapping onto its own line on narrow phones.
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "${selected.size} files, ${formatSize(selected.sumOf { it.size })}" +
                    if (skipped > 0) "  •  $skipped duplicates skipped" else "",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f)
            )
            if (selected.isNotEmpty()) {
                TextButton(onClick = { onSelectedChange(emptyList()); skipped = 0 }, enabled = phase != SendPhase.PREPARING && phase != SendPhase.COMPLETED) { Text("Clear") }
            }
        }
        } // end of the header Column
        } // end of the header item

        // 1.0.6: a picked folder shows as one folder row, not one
        // card per file. Files sharing a top folder group together;
        // a lone file still shows on its own row.
        items(groups.entries.toList(), key = { (folder, files) ->
            if (files.size == 1) "file:" + files[0].key else "folder:$folder"
        }) { (folder, files) ->
            if (files.size == 1) {
                val item = files[0]
                Card {
                    Row(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // 2.2.15: a real thumbnail for images,
                        // videos, PDFs and APKs, loaded lazily off
                        // the main thread. A file with no path on
                        // disk, or any other type, keeps the generic
                        // file icon.
                        FileThumbnail(item.filePath?.let { File(it) })
                        Column(Modifier.weight(1f)) {
                            // 1.0.28: truncate in the middle, so a
                            // long name never pushes the row's
                            // trailing buttons off the screen.
                            Text(
                                truncateMiddle(item.relativePath),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1
                            )
                            Text(formatSize(item.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(
                            onClick = { onSelectedChange(selected - item) },
                            enabled = phase != SendPhase.PREPARING && phase != SendPhase.COMPLETED
                        ) {
                            Icon(Icons.Filled.Close, contentDescription = "Remove")
                        }
                    }
                }
            } else {
                Card {
                    Row(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Filled.FolderOpen, contentDescription = null)
                        Column(Modifier.weight(1f)) {
                            // 1.0.28: same middle truncation as a
                            // file name, so a long folder name
                            // cannot push the row's X off screen.
                            Text(
                                truncateMiddle(folder),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1
                            )
                            Text(
                                "${files.size} files • ${formatSize(files.sumOf { it.size })}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(
                            onClick = { onSelectedChange(selected - files.toSet()) },
                            enabled = phase != SendPhase.PREPARING && phase != SendPhase.COMPLETED
                        ) {
                            Icon(Icons.Filled.Close, contentDescription = "Remove folder")
                        }
                    }
                }
            }
        } // end of items

        if (scanning) {
            item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.size(24.dp))
                Text("Scanning… $scannedCount files found")
                TextButton(onClick = { scanCancelled.set(true) }) { Text("Cancel") }
            }
            }
        }
        // 2.4.8: persistent truncation banner until dismissed.
        if (!scanning && scanTruncated) {
            item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Folder too large: some files were skipped and will not be sent.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { scanTruncated = false }) { Text("Dismiss") }
            }
            }
        }

        error?.let {
            item { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        }

        item { Spacer(Modifier.height(16.dp)) }
        } // end of the LazyColumn

        // 1.0.8: the requirements card is an overlay over the layout,
        // not a row in the scroll, with a close button.
        if (showRequirementsDialog && missingRequirements.isNotEmpty()) {
            ModalBottomSheet(
                onDismissRequest = { showRequirementsDialog = false },
                sheetState = rememberModalBottomSheetState()
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(Icons.Filled.WifiOff, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp))
                    Text("Turn on before sending", style = MaterialTheme.typography.titleLarge)
                    Text(
                        if (isWindowsShare) "Share to Windows needs Wi-Fi on, with this phone on the same network as the PC."
                        else "Bridge connects directly, so Wi-Fi and Location need to be on. Android requires Location for direct Wi-Fi connections.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (missingRequirements.contains("wifi")) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(Icons.Filled.Wifi, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("Wi-Fi is off", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            Button(onClick = { openWifiSettings() }) { Text("Turn on") }
                        }
                    }
                    if (missingRequirements.contains("location")) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(Icons.Filled.LocationOn, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("Location is off", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            Button(onClick = { openLocationSettings() }) { Text("Turn on") }
                        }
                    }
                    if (missingRequirements.contains("permission")) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Icon(Icons.Filled.Wifi, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) "Wi-Fi permission needed" else "Location permission needed", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            Button(onClick = { wifiLauncher.launch(wifiPermission) }) { Text("Allow") }
                        }
                    }
                    OutlinedButton(onClick = { showRequirementsDialog = false }, modifier = Modifier.fillMaxWidth()) { Text("Not now") }
                    Spacer(Modifier.height(16.dp))
                }
            }
        }

        // Bottom bar, always visible: the send button never scrolls away.
        // 1.0.20: Share to Windows sits next to it, same-Wi-Fi only.
        if (phase == SendPhase.PICKING || phase == SendPhase.FAILED || phase == SendPhase.NO_WIFI) {
            Spacer(Modifier.height(12.dp))
            // 2.2.9: default transfer mode — which transport the QR
            // shows first. Hotspot by default; the choice sticks
            // between launches. The QR dialog still lets the sender
            // switch to the other transport by hand.
            // 2.2.13: Auto is the default now — it rates the phone
            // and picks the fastest transport for it. Hotspot and
            // Wi-Fi Direct are still there to pin one by hand.
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "Transfer:",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium
                )
                // 2.3.24: small help icon. Opens "Which transfer
                // to use?" — Wi-Fi Direct when the other phone
                // supports 5 GHz, Hotspot when it does not or is
                // a different or older model.
                IconButton(
                    onClick = { showTransferHelp = true },
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        Icons.Outlined.HelpOutline,
                        contentDescription = "Which transfer to use?",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                TextButton(onClick = {
                    defaultMode = DirectMode.AUTO
                    saveDefaultTransferMode(context, DirectMode.AUTO)
                }) {
                    Text(
                        "Auto",
                        color = if (defaultMode == DirectMode.AUTO) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = {
                    defaultMode = DirectMode.HOTSPOT
                    saveDefaultTransferMode(context, DirectMode.HOTSPOT)
                }) {
                    Text(
                        "Hotspot",
                        color = if (defaultMode == DirectMode.HOTSPOT) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = {
                    defaultMode = DirectMode.P2P
                    saveDefaultTransferMode(context, DirectMode.P2P)
                }) {
                    Text(
                        "Wi-Fi Direct",
                        color = if (defaultMode == DirectMode.P2P) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            // 2.2.54: the default Wi-Fi Direct band. Shown when the
            // transfer is Wi-Fi Direct, and when it is Auto — Auto
            // may pick Wi-Fi Direct, so the band matters there too,
            // and the label says so. Hotspot has no band, so the row
            // is hidden. The choice is the default for every new
            // P2P group and sticks between launches.
            // 2.2.55: the band row animates open (expand + fade) when
            // it appears, and the hint below it says what each band
            // is for: 5 GHz is faster, 2.4 GHz is more compatible.
            // 2.2.56: the band buttons are compact clickable text,
            // not tall TextButtons — the 40dp buttons pushed the
            // hint too far down and it looked detached. The hint
            // now sits 2dp under the label. 5 GHz is greyed out
            // (disabled) on a phone that cannot host 5 GHz.
            AnimatedVisibility(
                visible = defaultMode == DirectMode.P2P || defaultMode == DirectMode.AUTO,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            if (defaultMode == DirectMode.AUTO) "Frequency Band (Wi-Fi Direct only):"
                            else "Frequency Band:",
                            Modifier.weight(1f),
                            // The full label only fits on one row on a
                            // small phone when it is a touch smaller
                            // than bodyMedium. Tablets keep the old
                            // 14sp; the size comes from the screen
                            // width, 600dp is the tablet break.
                            style = if (LocalConfiguration.current.screenWidthDp >= 600) {
                                MaterialTheme.typography.bodyMedium
                            } else {
                                MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp)
                            }
                        )
                        Text(
                            "5 GHz",
                            modifier = Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable(enabled = supports5GHz) {
                                    defaultBandMHz = 5180
                                    saveDefaultBandMHz(context, 5180)
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            color = if (!supports5GHz) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                            else if (defaultBandMHz == 5180) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            "2.4 GHz",
                            modifier = Modifier
                                .clip(MaterialTheme.shapes.small)
                                .clickable {
                                    defaultBandMHz = 2437
                                    saveDefaultBandMHz(context, 2437)
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            color = if (defaultBandMHz == 2437) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    Text(
                        "5 GHz is faster, 2.4 GHz is more compatible. Switch to 2.4 GHz if the other device can't connect.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { startTransfer() },
                    enabled = selected.isNotEmpty() && !receiveBusy,
                    modifier = Modifier.weight(1f)
                ) { Text("Show QR to send") }
                OutlinedButton(
                    onClick = { startTransfer(windows = true) },
                    enabled = selected.isNotEmpty() && !receiveBusy,
                    modifier = Modifier.weight(1f)
                ) { Text("Share to Windows") }
            }
            // 2.3.35: one direction at a time. While a receive is
            // running the send buttons above are disabled; this
            // line says why, so it does not read as a broken
            // button.
            if (receiveBusy) {
                Text(
                    "A receive is already running — finish it before sending.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        // 1.0.15: Send more sits in the bottom bar too, like Show QR.
        // 2.2.60: if the receiver has not said /done yet, warn
        // first — starting a new share closes the connection and
        // may leave it stuck at 100%. Once /done arrives the
        // button just works.
        if (phase == SendPhase.COMPLETED) {
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = {
                    if (receiverDone) {
                        // The transfer is over, so the progress
                        // notification goes away now, not 35s later
                        // when the delayed session stop fires. The
                        // server stays up for /done; only the
                        // notification is dismissed.
                        TransferService.stop(context)
                        phase = SendPhase.PICKING; onSelectedChange(emptyList()); skipped = 0; payload = null
                    } else {
                        showReceiverNotDoneDialog = true
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Send more files") }
        }
        if (phase == SendPhase.FAILED || phase == SendPhase.NO_WIFI) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { phase = SendPhase.PICKING },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Cancel") }
        }
        // 1.0.15: after tapping Show QR, the counting line sits in
        // the bottom bar, like the Show QR button, so the
        // "Checking files… x of y" count never scrolls away.
        if (phase == SendPhase.PREPARING) {
            Spacer(Modifier.height(12.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator(Modifier.size(24.dp))
                Text(
                    if (preparingStatus.isNotEmpty()) preparingStatus else "Preparing…",
                    modifier = Modifier.weight(1f)
                )
                // 1.0.31: cancel the file check, same as the
                // "Scanning…" row. Goes back to picking; the
                // server and hotspot are released if they already
                // started.
                TextButton(onClick = { cancelPrepare() }) { Text("Cancel") }
            }
        }
        } // else: picker layout
    }

    // 1.0.24: the installed-app picker. Search filters by name or
    // package; tapping an app adds its APK to the selection and
    // closes the picker. The list is a dialog, not a page, so the
    // picked files stay visible behind it.
    if (showAppPicker) {
        Dialog(onDismissRequest = { showAppPicker = false }) {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Send an app", style = MaterialTheme.typography.titleMedium)
                        IconButton(onClick = { showAppPicker = false }) {
                            Icon(Icons.Filled.Close, contentDescription = "Close")
                        }
                    }
                    OutlinedTextField(
                        value = appSearch,
                        onValueChange = { appSearch = it },
                        label = { Text("Search apps") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    // 1.0.28: a split app is zipped into a .apks
                    // off the main thread; say so while it runs.
                    val packaging = packagingApp
                    if (packaging != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(Modifier.size(24.dp))
                            Text("Packaging $packaging…")
                        }
                    }
                    val apps = installedApps
                    if (apps == null) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(Modifier.size(24.dp))
                            Text("Loading apps…")
                        }
                    } else {
                        val query = appSearch.trim().lowercase()
                        val filtered = if (query.isEmpty()) apps else apps.filter {
                            it.label.lowercase().contains(query) || it.packageName.lowercase().contains(query)
                        }
                        if (filtered.isEmpty()) {
                            Text("No apps match.", style = MaterialTheme.typography.bodyMedium)
                        } else {
                            LazyColumn(
                                modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                items(filtered, key = { it.packageName }) { app ->
                                    Card(
                                        onClick = {
                                            // 1.0.28: a lot of apps are
                                            // split APKs, not one .apk.
                                            // Gather the base APK plus
                                            // every split, and send the
                                            // whole set as one .apks
                                            // (a zip of the APKs). A
                                            // single-APK app still goes
                                            // as a plain .apk. The zip
                                            // is built off the main
                                            // thread; a big app takes a
                                            // moment, so the picker
                                            // shows "Packaging…" until
                                            // it lands. Already picked
                                            // is a no-op, not a rebuild.
                                            if (packagingApp != null) return@Card
                                            if (selected.any { it.key == "app:${app.packageName}" }) {
                                                showAppPicker = false
                                                return@Card
                                            }
                                            packagingApp = app.label
                                            scope.launch {
                                                val picked = withContext(Dispatchers.IO) {
                                                    try {
                                                        val paths = ApkInstaller.apkPathsFor(
                                                            context, app.packageName
                                                        ).filter { File(it).exists() }
                                                        if (paths.isEmpty()) {
                                                            null
                                                        } else if (paths.size == 1) {
                                                            val apkFile = File(paths[0])
                                                            val apkName = sanitizeFolderName(app.label) + ".apk"
                                                            SelectedFile(
                                                                key = "app:${app.packageName}",
                                                                name = apkName,
                                                                relativePath = apkName,
                                                                size = apkFile.length(),
                                                                lastModified = apkFile.lastModified(),
                                                                filePath = paths[0]
                                                            )
                                                        } else {
                                                            val apksFile = ApkInstaller.buildApksFile(
                                                                app.label, paths, context.cacheDir
                                                            )
                                                            SelectedFile(
                                                                key = "app:${app.packageName}",
                                                                name = apksFile.name,
                                                                relativePath = apksFile.name,
                                                                size = apksFile.length(),
                                                                lastModified = apksFile.lastModified(),
                                                                filePath = apksFile.absolutePath
                                                            )
                                                        }
                                                    } catch (_: Exception) {
                                                        null
                                                    }
                                                }
                                                if (picked != null) addFiles(listOf(picked))
                                                packagingApp = null
                                                showAppPicker = false
                                            }
                                        }
                                    ) {
                                        Row(
                                            Modifier.fillMaxWidth().padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                                        ) {
                                            val iconBitmap = remember(app.packageName) {
                                                try {
                                                    drawableToBitmap(context.packageManager.getApplicationIcon(app.packageName))
                                                } catch (_: Exception) {
                                                    null
                                                }
                                            }
                                            if (iconBitmap != null) {
                                                Image(
                                                    bitmap = iconBitmap.asImageBitmap(),
                                                    contentDescription = null,
                                                    modifier = Modifier.size(40.dp)
                                                )
                                            } else {
                                                Icon(Icons.Filled.InsertDriveFile, contentDescription = null, modifier = Modifier.size(40.dp))
                                            }
                                            Column(Modifier.weight(1f)) {
                                                Text(app.label, style = MaterialTheme.typography.bodyMedium)
                                                Text(
                                                    app.packageName,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // 1.0.8: the QR is an overlay over the layout, with a close
    // button. 1.0.9: it shows again while re-pairing mid-transfer,
    // with the same session, so the receiver can scan again to
    // resume without starting over.
    if ((phase == SendPhase.WAITING || showQrAgain) && payload != null) {
        Dialog(onDismissRequest = { closeQr() }) {
            Card {
                Column(
                    Modifier.padding(16.dp).verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.QrCode2, contentDescription = null, modifier = Modifier.size(32.dp))
                        IconButton(onClick = { closeQr() }) {
                            Icon(Icons.Filled.Close, contentDescription = "Close")
                        }
                    }
                    Text(
                        if (isWindowsShare) "Share to Windows"
                        else when (mode) {
                            DirectMode.HOTSPOT -> "Direct connection, no Wi-Fi needed"
                            DirectMode.P2P -> "Direct connection, Wi-Fi Direct"
                            else -> "Same Wi-Fi"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center
                    )
                    ssid?.let { Text("Network: $it", style = MaterialTheme.typography.bodyMedium) }
                    directWarning?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
                    }
                    val bitmap = remember(payload) { payload?.let { QrCode.render(it, 512) } }
                    bitmap?.let { Image(it.asImageBitmap(), contentDescription = "Transfer QR code", modifier = Modifier.size(280.dp)) }
                    // 1.0.20: the PC app can also take the code as
                    // text, for when the camera cannot see the QR.
                    if (isWindowsShare) {
                        Text(
                            payload!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(onClick = {
                            payload?.let { clipboardManager.setText(AnnotatedString(it)) }
                        }) { Text("Copy code") }
                    }
                    // 2.2.13: light declutter — the two fallback
                    // buttons share one row under a single hint line,
                    // instead of each carrying its own explainer
                    // paragraph. Same controls, less text. FlowRow so
                    // the buttons wrap on a narrow phone instead of
                    // overflowing the dialog.
                    if (!isWindowsShare) {
                        Text(
                            "If the other phone can't connect:",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            // 2.0.0: Wi-Fi Direct fallback. The
                            // hotspot is a regular Wi-Fi association,
                            // so the receiver can drop it for home
                            // Wi-Fi; a P2P group is a direct link and
                            // sticks. Tapping switches the sender to
                            // a group and shows a second QR to scan.
                            // 2.2.32: also shown from same-Wi-Fi,
                            // for when the receiver is not on the
                            // sender's network.
                            if (mode == DirectMode.HOTSPOT || mode == DirectMode.SAME_WIFI) {
                                OutlinedButton(
                                    onClick = { switchToP2p() },
                                    enabled = !switchingToP2p
                                ) { Text(if (switchingToP2p) "Switching…" else "Try Wi-Fi Direct") }
                            }
                            // 2.2.9: the reverse switch, for when the
                            // default is Wi-Fi Direct and the sender
                            // wants the hotspot instead.
                            // 2.2.32: also shown from same-Wi-Fi.
                            if (mode == DirectMode.P2P || mode == DirectMode.SAME_WIFI) {
                                OutlinedButton(
                                    onClick = { switchToHotspot() },
                                    enabled = !switchingToHotspot
                                ) { Text(if (switchingToHotspot) "Switching…" else "Try hotspot") }
                            }
                            // 2.2.52: the band switch. A 5 GHz group
                            // is fast but invisible to a 2.4 GHz-only
                            // receiver (Nokia G20); a 2.4 GHz group
                            // works with every Wi-Fi Direct device.
                            // Tapping recreates the group on the
                            // other band and shows a new QR to scan.
                            // 2.2.56: "Switch to 5 GHz" is greyed
                            // out on a phone that cannot host 5 GHz
                            // (2.4 GHz-only); switching down to
                            // 2.4 GHz is always allowed.
                            if (mode == DirectMode.P2P && p2pFreqMHz > 0) {
                                val on5GHz = p2pFreqMHz >= 5000
                                OutlinedButton(
                                    onClick = { switchBand(if (on5GHz) 2437 else 5180) },
                                    enabled = !switchingBand && (on5GHz || supports5GHz)
                                ) {
                                    Text(
                                        if (switchingBand) "Switching…"
                                        else if (on5GHz) "Switch to 2.4 GHz"
                                        else "Switch to 5 GHz"
                                    )
                                }
                            }
                            // 2.1.0: Bluetooth handshake. The two
                            // phones swap addresses over Bluetooth,
                            // then the receiver tries every address
                            // until one answers — no QR scan and no
                            // hotspot join needed. Use it when both
                            // the hotspot and Wi-Fi Direct fail.
                            OutlinedButton(
                                onClick = {
                                    if (bluetoothListening) cancelBluetoothListen()
                                    else {
                                        btDiscoverableOk = false
                                        bluetoothStatus = null
                                        btListenRequest++
                                    }
                                }
                            ) { Text(if (bluetoothListening) "Cancel Bluetooth" else "Bluetooth") }
                        }
                        bluetoothStatus?.let {
                            Text(it, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                        }
                    }
                    Text(
                        if (showQrAgain) "Scan again to resume the transfer" else remaining,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        if (showQrAgain) "The receiver picks up from the next file it has not got yet."
                        else if (isWindowsShare) "Waiting for the PC to scan…"
                        else "Waiting for the other phone to scan…",
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }

    // 1.0.9: a disconnect does not bounce back to the picker. It
    // 2.3.24: "Which transfer to use?" help, opened from the
    // small ? next to Transfer.
    if (showTransferHelp) {
        Dialog(onDismissRequest = { showTransferHelp = false }) {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Which transfer to use?", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Wi-Fi Direct — use this if the other phone supports 5 GHz. It's worth trying: on 5 GHz it's the fastest, up to 14 MB/s.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        "Hotspot — use this if the other phone doesn't support 5 GHz, or it's a different or older model. Hotspot can be faster in that case.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = { showTransferHelp = false }) { Text("Got it") }
                    }
                }
            }
        }
    }

    // pops up here, with Pair again to resume or Cancel to stop.
    if (showDisconnectDialog && disconnected) {
        Dialog(onDismissRequest = { showDisconnectDialog = false }) {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Connection lost", style = MaterialTheme.typography.titleMedium)
                        IconButton(onClick = { showDisconnectDialog = false }) {
                            Icon(Icons.Filled.Close, contentDescription = "Close")
                        }
                    }
                    // 2.2.13: the body used to restate the title
                    // ("The receiving phone disconnected") and both
                    // buttons ("or cancel to go back to file
                    // selection"). Only the resume note is new.
                    Text(
                        "Pair again to resume from where it stopped.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Button(onClick = { pairAgain() }) { Text("Pair again") }
                    OutlinedButton(onClick = { cancelTransfer() }) { Text("Cancel") }
                }
            }
        }
    }

    // 2.3.43: Bluetooth receiver confirmation, before any
    // session secret is sent to that device.
    btConfirm?.let { (who, decision) ->
        Dialog(onDismissRequest = { decision.complete(false) }) {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Bluetooth connection", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "$who wants to receive this transfer. Allow only if this is the phone you are sending to.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { decision.complete(false) }) { Text("Deny") }
                        Button(onClick = { decision.complete(true) }) { Text("Allow") }
                    }
                }
            }
        }
    }

    // 2.2.60: back-button warning on the transfer page. While a
    // transfer is running, back does not just leave — it warns
    // first, because leaving cancels the transfer for the other
    // phone too. "Leave" cancels and closes the app; "Stay"
    // dismisses and the transfer keeps going.
    val transferActive = phase == SendPhase.PREPARING || phase == SendPhase.WAITING || phase == SendPhase.DOWNLOADING
    BackHandler(enabled = transferActive) { showLeaveDialog = true }
    BackHandler(enabled = phase == SendPhase.COMPLETED || phase == SendPhase.FAILED || phase == SendPhase.NO_WIFI) {
        if (phase == SendPhase.COMPLETED) {
            TransferService.stop(context)
            onSelectedChange(emptyList()); skipped = 0; payload = null
        }
        phase = SendPhase.PICKING
    }
    if (showLeaveDialog) {
        Dialog(onDismissRequest = { showLeaveDialog = false }) {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Leave the transfer?", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "The other phone is still downloading. Leaving now cancels the transfer.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { showLeaveDialog = false }) { Text("Stay") }
                        Button(onClick = {
                            showLeaveDialog = false
                            cancelTransfer()
                            (context as? Activity)?.finish()
                        }) { Text("Leave") }
                    }
                }
            }
        }
    }

    // 2.2.60: "Send more files" while the receiver has not said
    // /done yet. Starting a new share closes this connection, and
    // the other phone may still be finalising the last file at
    // 100%. Warn first; if the receiver has said /done, the
    // button just works with no dialog.
    if (showReceiverNotDoneDialog) {
        Dialog(onDismissRequest = { showReceiverNotDoneDialog = false }) {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("The other phone is not done yet", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "It has not confirmed it finished the last file. Starting a new share now will close this connection and may leave it stuck at 100%.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { showReceiverNotDoneDialog = false }) { Text("Wait") }
                        Button(onClick = {
                            showReceiverNotDoneDialog = false
                            // Same as the plain "Send more files"
                            // path: the progress notification goes
                            // away now. The server stays up for
                            // /done; only the notification is
                            // dismissed.
                            TransferService.stop(context)
                            phase = SendPhase.PICKING; onSelectedChange(emptyList()); skipped = 0; payload = null
                        }) { Text("Send more anyway") }
                    }
                }
            }
        }
    }
}
