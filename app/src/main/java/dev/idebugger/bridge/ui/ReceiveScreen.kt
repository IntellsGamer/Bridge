package dev.idebugger.bridge.ui

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.tween
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import dev.idebugger.bridge.model.connectFailureMessage
import dev.idebugger.bridge.model.formatSize
import dev.idebugger.bridge.model.formatSpeedLine
import dev.idebugger.bridge.model.truncateMiddle
import dev.idebugger.bridge.model.truncatePath
import dev.idebugger.bridge.transfer.ApkInstaller
import dev.idebugger.bridge.transfer.BluetoothHandshake
import dev.idebugger.bridge.transfer.BluetoothHello
import dev.idebugger.bridge.transfer.DirectConnectionException
import dev.idebugger.bridge.transfer.DirectMode
import dev.idebugger.bridge.transfer.DirectNetworkJoiner
import dev.idebugger.bridge.transfer.ManifestEntry
import dev.idebugger.bridge.transfer.P2pClient
import dev.idebugger.bridge.transfer.PackageManifest
import dev.idebugger.bridge.transfer.QrCode
import dev.idebugger.bridge.transfer.ReceiveLocation
import dev.idebugger.bridge.transfer.SpeedMeter
import dev.idebugger.bridge.transfer.TransferClient
import dev.idebugger.bridge.transfer.TransferDescriptor
import dev.idebugger.bridge.transfer.TransferService
import dev.idebugger.bridge.transfer.bluetoothPermissions
import dev.idebugger.bridge.transfer.TransferStats
import dev.idebugger.bridge.transfer.localIpv4Addresses
import dev.idebugger.bridge.transfer.manifestCandidates
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.common.InputImage
import androidx.camera.core.ImageProxy
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class ReceivePhase { SCANNING, JOINING, CONNECTING, DOWNLOADING, VERIFYING, DONE, FAILED }

/**
 * 1.0.24: open a received file in the app that handles it. The
 * file lives in Downloads, so it goes through the FileProvider
 * (a file:// URI is refused on Android 7+). No handler, no crash:
 * a toast says so instead.
 */
/**
 * Open a received file. On an SD card tree the file is opened by
 * its DocumentFile URI; on a plain path it goes through the
 * FileProvider, as before. [dest] is the sender folder the file
 * landed in; [destDir] is its display path, used only for the
 * plain-path case.
 */
private fun openReceivedFile(
    context: android.content.Context,
    dest: dev.idebugger.bridge.transfer.ReceiveDest?,
    destDir: String,
    path: String
) {
    // 2.2.15: a tree (SD card) has a content URI for the file.
    val treeUri = dest?.openUri(path)
    if (treeUri != null) {
        val mime = android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(path.substringAfterLast('.', "").lowercase()) ?: "*/*"
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
            setDataAndType(treeUri, mime)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(context, "No app can open this file", android.widget.Toast.LENGTH_SHORT).show()
        }
        return
    }
    val file = java.io.File(destDir, path)
    if (!file.exists()) return
    val uri = try {
        androidx.core.content.FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", file
        )
    } catch (_: IllegalArgumentException) {
        return
    }
    val mime = android.webkit.MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime)
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(intent)
    } catch (_: android.content.ActivityNotFoundException) {
        android.widget.Toast.makeText(context, "No app can open this file", android.widget.Toast.LENGTH_SHORT).show()
    }
}

/**
 * Install a received .apk/.apks. On a plain path it installs
 * straight from the file; on an SD card tree the package
 * installer needs a real file, so the APK is copied to a temp
 * file first and installed from there.
 */
private fun installReceivedApk(
    context: android.content.Context,
    dest: dev.idebugger.bridge.transfer.ReceiveDest?,
    destDir: String,
    path: String
) {
    val file = dest?.thumbnailFile(path) ?: java.io.File(destDir, path)
    if (file.exists()) {
        ApkInstaller.installWithPrompt(context, file)
        return
    }
    // Tree (SD card): no plain file, so copy it to a temp file.
    val treeUri = dest?.openUri(path) ?: return
    try {
        val tmp = java.io.File(context.cacheDir, "bridge-install-${System.currentTimeMillis()}.apk")
        context.contentResolver.openInputStream(treeUri)?.use { input ->
            tmp.outputStream().use { output -> input.copyTo(output) }
        } ?: return
        ApkInstaller.installWithPrompt(context, tmp)
    } catch (_: Exception) {
        android.widget.Toast.makeText(context, "Could not open the APK", android.widget.Toast.LENGTH_SHORT).show()
    }
}

// 1.0.16: the receive session state lives in a holder owned by
// MainActivity, above the tab branch. Same bug 1.0.13 fixed on the
// Send side: switching tabs removed ReceiveScreen from composition
// and destroyed every remember inside it, including the download
// progress, the files already saved, and the coroutine running the
// download. Now the state, the download scope and the network
// joiner all live in MainActivity, so an accidental tap on Send no
// longer wipes a receive in progress. The camera and Wi-Fi
// permission flags stay in the screen: they are re-checked every
// time it comes back, which is what you want for permissions.
// 2.2.54: one file currently downloading, for the multi-card UI.
data class ActiveDownload(val index: Int, val name: String, val downloaded: Long, val total: Long)

// 2.3.33: one card for one file being received. Its own
// composable, so the only progress it reads is its own key
// from the snapshot map — when that file moves, only this
// card recomposes, not the other cards or the header. The
// fallback covers the old single-file display when the map
// is empty but a current file is set.
@Composable
fun ReceiveFileCard(
    index: Int,
    fileCount: Int,
    activeDownloads: SnapshotStateMap<Int, ActiveDownload>,
    fallback: ActiveDownload?,
    modifier: Modifier = Modifier
) {
    val a = activeDownloads[index] ?: fallback ?: return
    Card(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "File ${a.index + 1} of $fileCount",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                truncateMiddle(a.name),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1
            )
            if (a.total > 0) {
                val filePct = (a.downloaded * 100 / a.total).coerceIn(0, 100)
                LinearProgressIndicator(
                    progress = { (a.downloaded.toFloat() / a.total.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "${formatSize(a.downloaded)} of ${formatSize(a.total)} ($filePct%)",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}

// 2.2.54: files smaller than this download up to 3 at a time over
// parallel HTTP/1.1 connections. A small file's whole transfer is
// mostly one round trip plus its hash and ack, so downloading
// three at once keeps the link busy while each file's hash and
// ack finish. A big file (16 MiB or more) never runs alongside
// another big file: one big stream already saturates the link,
// and parallel big streams just split it. When a big file is
// running, at most one small file joins it, so the window is
// 3 small, or 1 big + 1 small, or 1 big alone when the next
// file is big too.
// 2.3.35: the window is 5, not 3 — but only 3 max are
// downloading at once (not 100% yet). The other 2 slots are for
// files that hit 100% and are checksumming: when a file finishes
// downloading, it moves to a checksumming slot and frees its
// downloading slot at once, so the next download starts
// immediately instead of waiting for the finished file to clear.
// The pipeline holds up to 5 files at once (3 downloading + up
// to 2 checksumming), but only 3 ever download at a time.
const val SMALL_FILE_MAX_BYTES = 16L * 1024 * 1024
const val PARALLEL_DOWNLOADS = 5
const val MAX_DOWNLOADING = 3

// 2.2.54: one file's download outcome, for the parallel batches.
// Done carries the saved path and size; Failed means all 3
// attempts failed (a connection problem, stops the transfer);
// Rejected is a zip-slip bad path (per-file, does not stop it).
sealed interface FileOutcome {
    data class Done(val savedPath: String, val size: Long) : FileOutcome
    data class Failed(val path: String) : FileOutcome
    data class Rejected(val path: String) : FileOutcome
    // 2.3.42: free space hit the headroom floor. Stops the
    // transfer like Failed, but the message is storage, the
    // .part stays, and pairing again after making room resumes.
    data class StorageFull(val path: String) : FileOutcome
}

// 2.3.42: the pre-transfer storage warning. The download
// coroutine parks on [decision] until the user picks Continue
// anyway or Cancel in the dialog.
// 2.3.42: warn when what remains does not fit above the
// headroom floor. Unknown free space never warns.
// 2.3.45: ENOSPC by errno, not localized message text.
fun isNoSpace(e: Throwable): Boolean {
    var cur: Throwable? = e
    while (cur != null) {
        if (cur is android.system.ErrnoException && cur.errno == android.system.OsConstants.ENOSPC) {
            return true
        }
        if (cur.message?.contains("No space", ignoreCase = true) == true) return true
        cur = cur.cause
    }
    return false
}

fun storageWarningNeeded(remainingBytes: Long, freeBytes: Long?, headroomBytes: Long): Boolean =
    freeBytes != null && remainingBytes > freeBytes - headroomBytes

class StorageWarning(
    val neededBytes: Long,
    val freeBytes: Long,
    val headroomBytes: Long,
    val decision: kotlinx.coroutines.CompletableDeferred<Boolean>
)

// 2.2.54: the next batch of file indices to download together.
// Small files go up to 3 at a time (the downloading cap); a large
// file goes alone. Skips indices already completed. Returns the
// batch and the index to resume scanning from after it.
// 2.3.35: the batch is the downloading cap (3), not the whole
// window (5) — the other 2 window slots are for files at 100%
// checksumming, which never start a new download.
fun nextDownloadBatch(
    sizes: List<Long>,
    start: Int,
    completed: Set<Int>,
): Pair<List<Int>, Int> {
    var j = start
    while (j < sizes.size && j in completed) j++
    if (j >= sizes.size) return emptyList<Int>() to j
    if (sizes[j] >= SMALL_FILE_MAX_BYTES) return listOf(j) to j + 1
    val batch = mutableListOf<Int>()
    while (j < sizes.size && batch.size < MAX_DOWNLOADING) {
        if (j in completed) { j++; continue }
        if (sizes[j] >= SMALL_FILE_MAX_BYTES) break
        batch.add(j)
        j++
    }
    return batch to j
}

class ReceiveState {
    val phase = mutableStateOf(ReceivePhase.SCANNING)
    val descriptor = mutableStateOf<TransferDescriptor?>(null)
    val error = mutableStateOf<String?>(null)
    val imported = mutableStateOf<List<String>>(emptyList())
    val failedFiles = mutableStateOf<List<String>>(emptyList())
    val destDir = mutableStateOf("")
    // 2.2.15: the destination the files actually went to, as a
    // ReceiveDest (plain path or SD card tree). The UI opens files
    // and loads thumbnails through it, so it works for a tree too.
    val receiveDest = mutableStateOf<dev.idebugger.bridge.transfer.ReceiveDest?>(null)
    val downloadedBytes = mutableStateOf(0L)
    val totalBytes = mutableStateOf(0L)
    val status = mutableStateOf("")
    val attempt = mutableStateOf(0)
    val currentFile = mutableStateOf("")
    val currentFileIndex = mutableStateOf(0)
    val fileCount = mutableStateOf(0)
    val currentFileDownloaded = mutableStateOf(0L)
    val currentFileTotal = mutableStateOf(0L)
    // 2.2.54: the files currently downloading, one entry per
    // active file (up to 5 in the window: 3 downloading, or 1 big
    // + 1 small downloading plus up to 2 at 100% checksumming).
    // The UI shows a card per active file, each with its own
    // progress bar.
    // 2.3.33: a snapshot map keyed by file index, not a list.
    // The old list was read whole (toList) inside the header,
    // so one file's chunk recomposed every card at once — the
    // same massive rebuild as the sender. A snapshot map
    // notifies per key, so a card that reads only its own index
    // recomposes only when that file moves.
    val activeDownloads = mutableStateMapOf<Int, ActiveDownload>()
    // 2.3.38: every write to activeDownloads happens under this
    // lock. The downloads run on IO threads — up to 3 putting
    // progress at once, plus removals at 100% — while the main
    // thread composes the cards from the same map. Unsynchronized
    // concurrent writes to a snapshot map can throw, which is
    // part of why the receiver force-stopped at 100% when several
    // files landed together. Reads in composition stay as they
    // are; snapshot reads are isolated.
    val activeDownloadsLock = Any()
    // 2.3.40: snapshot map/list mutations must happen on the main
    // thread. The 2.3.38 lock stopped concurrent-write corruption,
    // but a snapshot map entry created by an IO thread's write is
    // not visible to the composition snapshot, and reading it
    // throws "Reading a state that was created after the snapshot
    // was taken or in a snapshot that has not yet been applied" —
    // the crash the 2.3.39 crash log caught on the Nokia G20
    // (2026-12-12, main thread, during a frame). Plain state
    // writes from IO are fine; map/list writes go through here.
    private val mainHandler = Handler(Looper.getMainLooper())
    fun postMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }
    val reconnecting = mutableStateOf(false)
    val completedIndices = mutableSetOf<Int>()
    val disconnected = mutableStateOf(false)
    val showDisconnectDialog = mutableStateOf(false)
    val downloadCancelled = AtomicBoolean(false)
    // 2.3.46: the running download job, so Cancel can join it
    // before the scanner reopens (rescan race).
    @Volatile var downloadJob: kotlinx.coroutines.Job? = null
    // 2.3.56: generation guard so detached ack/done from a
    // cancelled run cannot tear down a relaunched transfer.
    val downloadGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    // 1.0.17: the files already received, as (path, size), so the
    // transfer screen can list them as they land, like the Send
    // page lists the files to send. A state list, so each arrival
    // recomposes the list. Lives in the holder, so it survives a
    // tab switch mid-transfer.
    val receivedFiles = mutableStateListOf<Pair<String, Long>>()
    // 1.0.24: the live speed and ETA line under the overall
    // progress bar. Lives in the holder, so it survives a tab
    // switch mid-transfer, like the rest of the session.
    val speedText = mutableStateOf("")
    // 2.3.42: manual pause. pauseRequested is read from IO
    // threads (the stream gate, the window fill); paused is the
    // UI copy. The sender is told over /pause and every ping.
    val paused = mutableStateOf(false)
    val pauseRequested = AtomicBoolean(false)
    val storageWarning = mutableStateOf<StorageWarning?>(null)
    // 2.3.42: custom disconnect-dialog text (storage-full uses
    // the same Pair again / Scan new QR / Cancel choices).
    val disconnectMessage = mutableStateOf<String?>(null)
    val resumeWithNewQr = mutableStateOf(false)
    val resumeSession = mutableStateOf<String?>(null)
    // 2.2.15: when this receive first started downloading, for the
    // Bridge tab's "Time transferring". Set at the start of a fresh
    // download, read on DONE. A resume keeps the original start.
    var transferStartMs = 0L
}

@Composable
fun ReceiveScreen(
    modifier: Modifier = Modifier,
    state: ReceiveState,
    scope: CoroutineScope,
    joiner: DirectNetworkJoiner,
    p2pClient: P2pClient,
    sendState: SendState
) {
    val context = LocalContext.current
    var phase by state.phase
    // 2.3.35: one direction at a time. While a send is running
    // (preparing, waiting for a scan, downloading), this phone
    // cannot start a receive — the radio and the transfer session
    // are already busy, and a second transfer in the other direction
    // would fight it for the same link. The scanner below stays
    // blocked until the send finishes.
    val sendPhase by sendState.phase
    val sendBusy = sendPhase == SendPhase.PREPARING ||
        sendPhase == SendPhase.WAITING ||
        sendPhase == SendPhase.DOWNLOADING
    // 2.2.52: keep the screen awake while joining, connecting,
    // downloading or verifying, so the phone cannot lock
    // mid-transfer and drop the Wi-Fi link.
    KeepScreenOn(
        phase == ReceivePhase.JOINING ||
            phase == ReceivePhase.CONNECTING ||
            phase == ReceivePhase.DOWNLOADING ||
            phase == ReceivePhase.VERIFYING
    )
    var descriptor by state.descriptor
    var error by state.error
    var imported by state.imported
    var failedFiles by state.failedFiles
    var destDir by state.destDir
    var receiveDest by state.receiveDest
    var downloadedBytes by state.downloadedBytes
    var totalBytes by state.totalBytes
    var status by state.status
    var attempt by state.attempt
    var currentFile by state.currentFile
    var currentFileIndex by state.currentFileIndex
    var fileCount by state.fileCount
    // 1.0.9: per-file progress for the transfer screen, the set of
    // files already saved (so a reconnect resumes instead of
    // restarting), and the disconnect popup state.
    var currentFileDownloaded by state.currentFileDownloaded
    var currentFileTotal by state.currentFileTotal
    var reconnecting by state.reconnecting
    val completedIndices = state.completedIndices
    val receivedFiles = state.receivedFiles
    // 2.2.54: the files currently downloading, for the multi-card UI.
    val activeDownloads = state.activeDownloads
    var disconnected by state.disconnected
    var showDisconnectDialog by state.showDisconnectDialog
    val downloadCancelled = state.downloadCancelled
    var paused by state.paused
    var storageWarning by state.storageWarning
    var disconnectMessage by state.disconnectMessage
    // 1.0.24: live speed and ETA. The meter is local (its samples
    // are only for the current download), the text lives in the
    // holder so the screen can read it.
    var speedText by state.speedText
    val speedMeter = remember { SpeedMeter() }
    // 1.0.30: the receive location. Shown in the Save-to row below
    // and read fresh when a transfer starts, so a change made here
    // applies to the next transfer. The dialog edits a draft; Save
    // persists it as the default.
    var receiveLocation by remember { mutableStateOf(ReceiveLocation.displayPath(context)) }
    var showLocationDialog by remember { mutableStateOf(false) }
    // 1.0.15: the receiver needs Wi-Fi on to connect at all, so it
    // is prompted to turn it on, like the sender's pre-send check.
    // And the disconnect popup gains Scan new QR: it keeps the
    // files already saved and resumes them from the sender's new
    // QR, instead of praying on Pair again or wiping progress
    // with Cancel.
    var wifiOn by remember { mutableStateOf(true) }
    var resumeWithNewQr by state.resumeWithNewQr
    var resumeSession by state.resumeSession
    fun checkWifiOn() {
        wifiOn = try {
            (context.getSystemService(Context.WIFI_SERVICE) as WifiManager).isWifiEnabled
        } catch (_: Exception) {
            true
        }
    }
    val wifiSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { checkWifiOn() }
    // 2.2.42: the receiver never checked Location services — only
    // the sender did (its pre-send check). Stolen from TrebleShot,
    // which checks it on both sides before any P2P work: with
    // Location off, the discovery fallback silently finds nothing,
    // so the sender takes forever to show up. Same check as the
    // sender — GPS or network provider on; if the permission is
    // missing the call throws, and then we do not block.
    var locationOn by remember { mutableStateOf(true) }
    fun checkLocationOn() {
        locationOn = try {
            val loc = context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            loc.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                loc.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) {
            true
        }
    }
    val locationSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { checkLocationOn() }
    // 1.0.17: a VPN on the receiver breaks the transfer even
    // though the join looks fine: the VPN sends the traffic
    // through the internet instead of the sender's network, so
    // the download fails with "could not connect" and the sweep
    // finds nothing. That was the Android 11 failure.
    var vpnOn by remember { mutableStateOf(false) }
    fun checkVpn() {
        vpnOn = try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.allNetworks.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        } catch (_: Exception) {
            false
        }
    }
    val vpnSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { checkVpn() }
    // 1.0.11: on Android 12 and below there is no Nearby devices
    // permission; joining a direct network needs ACCESS_FINE_LOCATION
    // instead. The old check assumed it was granted below Android 13.
    val wifiPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.NEARBY_WIFI_DEVICES
    } else {
        Manifest.permission.ACCESS_FINE_LOCATION
    }
    var wifiGranted by remember { mutableStateOf(
        ContextCompat.checkSelfPermission(context, wifiPermission) ==
            PackageManager.PERMISSION_GRANTED
    ) }
    var cameraGranted by remember { mutableStateOf(
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    ) }
    // 1.0.26: the notification permission is no longer asked on
    // entry. It lives on the requirements page that comes before
    // Send and Receive, so nothing is prompted before the user has
    // seen what it is for. This screen only re-checks the state.
    fun recheck() {
        checkWifiOn()
        checkVpn()
        checkLocationOn()
        wifiGranted = ContextCompat.checkSelfPermission(context, wifiPermission) ==
            PackageManager.PERMISSION_GRANTED
        cameraGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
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

    // 1.0.17: re-check Wi-Fi and the VPN every 2s, so turning
    // Wi-Fi on or the VPN off by hand (quick settings, another
    // app) is picked up without tapping a settings button and
    // coming back. Stops when this screen leaves composition.
    // 1.0.18: the Wi-Fi permission is re-checked here too, so
    // granting it in Settings unblocks the scanner below.
    LaunchedEffect(Unit) {
        while (true) {
            recheck()
            delay(2000)
        }
    }
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> cameraGranted = granted }
    val wifiLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> wifiGranted = granted }

    // 2.1.0: Bluetooth handshake. The receiver scans for nearby
    // phones, the user picks the sender, and the two swap addresses
    // over RFCOMM. The sender's addresses become the manifest
    // candidates, tried first. Bonded devices are listed first —
    // the sender is often already paired.
    var bluetoothGranted by remember {
        mutableStateOf(
            bluetoothPermissions().all {
                ContextCompat.checkSelfPermission(context, it) ==
                    PackageManager.PERMISSION_GRANTED
            }
        )
    }
    val btDevices = remember { mutableStateListOf<BluetoothDevice>() }
    var btScanning by remember { mutableStateOf(false) }
    var btStatus by remember { mutableStateOf<String?>(null) }
    var showBtPicker by remember { mutableStateOf(false) }
    var btConnecting by remember { mutableStateOf(false) }
    var btScanRequest by remember { mutableStateOf(0) }

    val btPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        // 2.2.4: name the missing permission(s), same as the sender
        // side, so a "no permission" failure says which one is
        // still denied.
        val missing = bluetoothPermissions().filter {
            ContextCompat.checkSelfPermission(context, it) !=
                PackageManager.PERMISSION_GRANTED
        }
        bluetoothGranted = missing.isEmpty()
        if (bluetoothGranted) btScanRequest++
        else btStatus = "Bluetooth permission is needed: " +
            missing.joinToString(", ") { it.removePrefix("android.permission.") } +
            ". Allow it in Settings if the prompt doesn't appear."
    }
    val btEnableLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) btScanRequest++
        else btStatus = "Turn on Bluetooth to use it."
    }

    // 2.1.0: while scanning, collect the phones discovery finds.
    // Unregisters when scanning stops, so the receiver is not left
    // registered after the picker closes.
    DisposableEffect(btScanning) {
        if (!btScanning) return@DisposableEffect onDispose {}
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val dev = intent.getParcelableExtra<BluetoothDevice>(
                            BluetoothDevice.EXTRA_DEVICE
                        ) ?: return
                        if (btDevices.none { it.address == dev.address }) btDevices.add(dev)
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        btScanning = false
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        context.registerReceiver(receiver, filter)
        onDispose {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
        }
    }

    // 2.1.0: the Bluetooth scan, driven by btScanRequest. The
    // button bumps the counter; each step either launches the next
    // system prompt or starts discovery and opens the picker.
    // 2.2.2: same crash guard as the sender side. Tapping Bluetooth
    // on the sender crashed the app, and this scan flow launches
    // the same system prompts unguarded. A failed step now shows a
    // status instead of crashing.
    LaunchedEffect(btScanRequest) {
        if (btScanRequest == 0) return@LaunchedEffect
        try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter == null) {
                btStatus = "This device has no Bluetooth."
                return@LaunchedEffect
            }
            // 2.2.4: permission FIRST, before touching the adapter.
            // On Android 12+ adapter.isEnabled needs
            // BLUETOOTH_CONNECT, so calling it before the permission
            // is granted throws SecurityException and the flow dies
            // before the permission prompt ever appears. Same bug as
            // the sender side.
            if (!bluetoothGranted) {
                btStatus = "Bluetooth permission is needed."
                btPermissionLauncher.launch(bluetoothPermissions())
                return@LaunchedEffect
            }
            if (!adapter.isEnabled) {
                btStatus = "Turning on Bluetooth…"
                btEnableLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                return@LaunchedEffect
            }
            try {
                adapter.cancelDiscovery()
            } catch (_: Exception) {
            }
            btDevices.clear()
            try {
                adapter.bondedDevices?.let { btDevices.addAll(it) }
            } catch (_: Exception) {
            }
            btScanning = true
            showBtPicker = true
            btStatus = "Looking for nearby phones over Bluetooth…"
            try {
                adapter.startDiscovery()
            } catch (_: Exception) {
                btStatus = "Bluetooth scan didn't start."
                btScanning = false
            }
        } catch (e: Exception) {
            btScanning = false
            btStatus = "Bluetooth couldn't start (${e.message ?: "unknown error"}). Try again."
        }
    }

    fun stopBluetoothScan() {
        btScanning = false
        showBtPicker = false
        try {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.cancelDiscovery()
        } catch (_: Exception) {
        }
    }


    /** Probe every host on the receiver's /24 for the manifest, in
     * batches of 40 with a 700 ms timeout each, like BIShare's
     * probeSubnet. Returns the manifest and the host that answered,
     * or null. Skips the receiver itself and hosts already tried.
     * [network] is the joined network to pin the probes to, or null
     * for a plain connection (P2P client mode, where the group is
     * the active Wi-Fi). */
    suspend fun sweepForManifest(
        desc: TransferDescriptor,
        base: String,
        self: Int,
        skip: Set<String>,
        network: Network? = null
    ): Pair<PackageManifest, String>? = coroutineScope {
        val batch = 40
        var start = 1
        while (start <= 254) {
            val hosts = (start until (start + batch).coerceAtMost(255))
                .filter { it != self && "$base.$it" !in skip }
                .map { "$base.$it" }
            val found = hosts.map { host ->
                async {
                    val trial = desc.copy(host = host)
                    // 2.3.43: with a session key, identify the
                    // sender by HMAC proof; the token/key never
                    // go to the 254 probed hosts. Legacy QRs keep
                    // the manifest probe.
                    if (desc.key.isNotBlank()) {
                        if (TransferClient.probeHost(trial, connectTimeoutMs = 700, network = network)) {
                            val m = try {
                                TransferClient.downloadManifest(trial, connectTimeoutMs = 700, network = network)
                            } catch (_: Exception) {
                                null
                            }
                            if (m != null) host to m else null
                        } else null
                    } else {
                        val m = TransferClient.probeManifest(trial, connectTimeoutMs = 700, network = network)
                        if (m != null) host to m else null
                    }
                }
            }.awaitAll().firstOrNull { it != null }
            if (found != null) return@coroutineScope found.second to found.first
            start += batch
        }
        null
    }

    // 1.0.3: no zip. Download the manifest, then each file as-is
    // straight to its final folder, checking its hash as it lands.
    // A bad file is re-downloaded on its own, not a whole zip.
    // 1.0.9: resume-aware. Files already saved stay saved; a
    // reconnect re-fetches the manifest, re-acks what it has, and
    // downloads only the rest. A disconnect mid-transfer pops up
    // Pair again / Cancel instead of failing the whole transfer.
    // 2.2.6: [p2pClientMode] means the receiver joined as a real
    // P2P client (P2pClient), so the group is the phone's active
    // Wi-Fi and the download uses plain connections (network null).
    // The joiner's network is never consulted in that mode.
    fun downloadAndImport(desc: TransferDescriptor, resume: Boolean = false, p2pClientMode: Boolean = false, p2pNetwork: Network? = null) {
        if (!resume) phase = ReceivePhase.CONNECTING
        reconnecting = resume
        error = null
        disconnected = false
        showDisconnectDialog = false
        downloadCancelled.set(false)
        state.pauseRequested.set(false)
        paused = false
        disconnectMessage = null
        // 1.0.22: keep the transfer alive in the background, with a
        // progress notification. Idempotent: a resume reuses the
        // service that is already running.
        TransferService.start(context, sending = false)
        var lastServicePushMs = 0L
        // 2.3.40: per-file throttle for posting card progress to
        // the main thread (see the progress callback).
        val lastCardPostMs = java.util.concurrent.ConcurrentHashMap<Int, Long>()
        // 2.2.54: always start with a clean active-file list, fresh
        // or resume. A previous run's batch normally empties it via
        // awaitAll, but a cancelled run can leave a stale card, and
        // a resume would then show a ghost file that is not
        // downloading. The completed set and received list below are
        // the ones a resume must keep, not this.
        state.postMain {
            synchronized(state.activeDownloadsLock) { activeDownloads.clear() }
            if (!resume) receivedFiles.clear()
        }
        if (!resume) {
            completedIndices.clear()
            downloadedBytes = 0L
            speedMeter.reset()
            speedText = ""
            totalBytes = desc.totalBytes
            currentFile = ""
            currentFileIndex = 0
            currentFileDownloaded = 0L
            currentFileTotal = 0L
            // 2.2.15: fresh download starts the clock, for the
            // Bridge tab's "Time transferring". A resume keeps the
            // original start, so a re-paired transfer counts its
            // whole time, not just the tail.
            state.transferStartMs = System.currentTimeMillis()
        }
        status = if (resume) "Reconnecting to sender…" else "Connecting to sender…"
        val previousJob = state.downloadJob
        previousJob?.cancel()
        val generation = state.downloadGeneration.incrementAndGet()
        state.downloadJob = scope.launch(Dispatchers.IO) {
            // 2.3.58: relaunch joins the previous run first, so
            // in-flight parallel writes finish before new ones.
            if (previousJob != null &&
                kotlinx.coroutines.withTimeoutOrNull(30_000) { previousJob.join() } == null
            ) {
                android.util.Log.w("Bridge", "previous download join timed out")
            }
            try {
                // 2.2.6: in P2P client mode the group is the phone's
                // active Wi-Fi, so the download uses plain connections
                // (null network) and the joiner's network is never
                // consulted. Every other direct mode pins the calls
                // to the joiner's network. The "network gone" guard
                // only applies to the joiner modes.
                val directGone: () -> Boolean =
                    { desc.isDirect && !p2pClientMode && joiner.joinedNetwork() == null }
                // 2.2.46: the credential join (2.2.44) connects but
                // does NOT promote the group to the active Wi-Fi (no
                // Wi-Fi icon), so plain connections ride the routing
                // table unpinned — slow, and the link drops
                // mid-transfer. When the caller resolved the P2P
                // network, pin every call to it instead; null keeps
                // the old behaviour.
                val downloadNet: () -> Network? =
                    { if (p2pClientMode) p2pNetwork else joiner.joinedNetwork() }
                // 1.0.23: each sender gets their own folder,
                // Downloads/Bridge/<sender's device name>, so a file
                // from one person never overwrites the same-named
                // file from another. An old sender (no name in the
                // QR) keeps the flat Downloads/Bridge folder.
                // 1.0.30: the base is the user's receive location
                // (Downloads/Bridge by default, changeable on the
                // Receive screen), with the sender's folder under it.
                // 2.2.15: the destination is a ReceiveDest, so a
                // folder on an SD card (a tree URI, written through
                // the Storage Access Framework) works the same as a
                // plain path on the phone's own storage.
                val dest = ReceiveLocation.resolveDest(context)
                    .senderDir(desc.senderName)
                destDir = dest.displayPath
                receiveDest = dest
                // 1.0.11: the sender's address is not trusted from the
                // QR alone. Try every candidate host for the manifest:
                // the DHCP server, the route gateway, the .1 of the
                // receiver's own subnet, then the QR's host. The first
                // that answers is the sender, and the whole transfer
                // then uses that address.
                // 1.0.32: the receiver network can go away mid-transfer
                // (the tablet drops the no-internet hotspot and falls
                // back to home Wi-Fi). The joiner now reports the loss
                // (onLost), so retry the fetch with a fresh join, at
                // most twice, instead of sweeping a dead network and
                // blaming the sender. BIShare only detects the loss and
                // surfaces it; Bridge re-joins on its own, so the user
                // changes no Wi-Fi setting.
                var fetchedManifest: PackageManifest? = null
                var workingDesc = desc
                var lastCandidates: List<String> = emptyList()
                var sweptNetwork = false
                var lostAndCouldNotRejoin = false
                // 2.2.0: keep servicing the old channel while a re-join
                // is pending (Quick Share / Bada #288). The old loop
                // joined FIRST at the top of attempts 1 and 2, blocking
                // up to 30s before trying anything — so a network that
                // had come back on its own was never tried, and the
                // sender looked dead while the receiver waited on the
                // join. Now each attempt tries the current network
                // first (candidates, then the sweep), and the re-join
                // only happens after that pass fails AND the network is
                // actually lost. The join still blocks, but only when
                // there is nothing left to try on the old network.
                for (attempt in 0..2) {
                    // 2.1.0: Bluetooth already gave us the sender's
                    // real addresses. Try those first, and skip the
                    // joiner's 5s wait for guesses when we already
                    // have them — the Bluetooth list is the list.
                    // 2.2.6: P2P client mode has no joiner network,
                    // so there are no joiner candidates to wait for;
                    // the host is the owner's real address already.
                    val candidates = manifestCandidates(
                        desc.extraHosts,
                        if (p2pClientMode || desc.extraHosts.isNotEmpty()) joiner.candidateHosts()
                        else joiner.waitForCandidates(),
                        desc.host
                    )
                    lastCandidates = candidates
                    for (host in candidates) {
                        // The network can go away mid-loop; stop burning
                        // timeouts on a dead network and go re-join.
                        if (directGone()) break
                        val trial = desc.copy(host = host)
                        status = "Connecting to $host…"
                        try {
                            // 2.2.52: the sender's own address gets
                            // a 15s retry budget — the network may
                            // have just joined and not be usable yet
                            // (DHCP still pending), so one failed
                            // connect is not proof it is gone. Other
                            // candidates are guesses, no retry.
                            fetchedManifest = TransferClient.downloadManifest(
                                trial,
                                network = downloadNet(),
                                retryBudgetMs = if (host == desc.host) 15_000 else 0
                            )
                            workingDesc = trial
                            break
                        } catch (_: Exception) {
                        }
                    }
                    if (fetchedManifest != null) break
                    // 1.0.11: last resort, BIShare-style subnet sweep. The
                    // sender is on this network somewhere even if every
                    // guessed address was wrong, so probe the receiver's
                    // own /24 and take the first host that answers.
                    // A dead network makes the sweep pointless; skip it
                    // and go to the re-join below instead of waiting
                    // ~30s on it.
                    if (directGone()) {
                        // Dead network: no sweep. Fall through to the
                        // re-join below.
                    } else {
                        val subnet = joiner.ownSubnet()
                        if (subnet != null) {
                            sweptNetwork = true
                            val (base, self) = subnet
                            status = "Looking for the sender on this network…"
                            val swept = sweepForManifest(desc, base, self, candidates.toSet(), downloadNet())
                            if (swept != null) {
                                fetchedManifest = swept.first
                                workingDesc = desc.copy(host = swept.second)
                                break
                            }
                        }
                    }
                    // This pass failed. If the network is lost and this
                    // is a direct mode with attempts left, re-join and
                    // try again on the fresh network. Otherwise the
                    // sender genuinely did not answer, so stop here.
                    // 2.2.6: P2P client mode never re-joins through
                    // the specifier; the P2P connection is the
                    // system's to hold, and a drop there ends the
                    // transfer with an error to rescan.
                    if (directGone()
                        && attempt < 2 && desc.ssid != null && desc.hotspotPass != null) {
                        status = "Rejoining the sender network…"
                        try {
                            joiner.join(desc.ssid!!, desc.hotspotPass!!, 30_000)
                        } catch (_: Exception) {
                            lostAndCouldNotRejoin = true
                            break
                        }
                        continue
                    }
                    break
                }
                val manifest = fetchedManifest ?: throw TransferClient.DownloadException(
                    connectFailureMessage(lastCandidates, sweptNetwork, joiner.ownAddress(), lostAndCouldNotRejoin, bluetoothTried = desc.extraHosts.isNotEmpty())
                )
                descriptor = workingDesc
                fileCount = manifest.files.size
                totalBytes = manifest.files.sumOf { it.size }
                // 2.2.14: the "Pair again" QR carries how many
                // leading files the sender has acked. Seed them as
                // already done, so the receiver only downloads the
                // rest — even if this app was closed and reopened
                // and its in-memory resume state is gone. The
                // sender is the authority on what landed. Clamp to
                // the manifest so a stale count can never skip a
                // file that is actually here. A resume in the same
                // run already has its in-memory set, so it is left
                // alone.
                if (!resume && desc.doneCount > 0) {
                    val done = desc.doneCount.coerceIn(0, manifest.files.size)
                    for (i in 0 until done) completedIndices.add(i)
                }
                // 2.3.42: storage precheck. Remaining bytes vs
                // free space minus the headroom floor. Not a
                // hard refusal: the user can continue anyway and
                // take what fits, then make room and resume. The
                // floor is still enforced mid-transfer either way.
                // Deduped files already on disk count as remaining
                // here (worst case), so the warning can only be
                // early, never late. Unknown free space (some SAF
                // trees) skips the warning; the floor check also
                // skips, and a real ENOSPC still stops cleanly.
                val headroomBytes = loadHeadroomMb(context).toLong() * 1024 * 1024
                // 2.3.45: credit existing .part bytes; they are
                // already on disk and will not be written again.
                val remainingBytes = manifest.files.indices
                    .filter { it !in completedIndices }
                    .sumOf { i ->
                        // 2.4.2: credit only a plausible .part at
                        // the real path; uniqueName here reserved
                        // names and credited the wrong file.
                        val size = manifest.files[i].size.coerceAtLeast(0)
                        val partBytes = try {
                            dest.length(manifest.files[i].path + ".part")
                        } catch (_: Exception) {
                            0L
                        }.let { if (it in 0..size) it else 0L }
                        size - partBytes
                    }
                val freeNow = dest.freeSpaceBytes()
                if (storageWarningNeeded(remainingBytes, freeNow, headroomBytes)) {
                    val warning = StorageWarning(
                        remainingBytes, freeNow ?: 0L, headroomBytes,
                        kotlinx.coroutines.CompletableDeferred()
                    )
                    withContext(Dispatchers.Main) {
                        phase = ReceivePhase.DOWNLOADING
                        storageWarning = warning
                    }
                    // 2.3.45: bounded wait; an abandoned dialog
                    // must not park the transfer forever.
                    val goAhead = kotlinx.coroutines.withTimeoutOrNull(5 * 60_000L) {
                        warning.decision.await()
                    } ?: false
                    withContext(Dispatchers.Main) { storageWarning = null }
                    if (!goAhead) {
                        downloadCancelled.set(true)
                        withContext(Dispatchers.Main) {
                            phase = ReceivePhase.SCANNING
                            descriptor = null
                            joiner.release()
                            p2pClient.release()
                            TransferService.stop(context)
                        }
                        return@launch
                    }
                }
                // Re-ack everything already saved, so the sender
                // learns about files whose ack was lost with the
                // connection, and can tell when the transfer is done.
                for (i in completedIndices.toList()) {
                    TransferClient.ack(workingDesc, i, network = downloadNet())
                }
                // Overall progress counts what is already saved.
                // 2.2.54: an AtomicLong — the parallel batches read
                // it from their progress callbacks on other threads.
                val totalDownloaded = AtomicLong(completedIndices.sumOf { manifest.files.getOrNull(it)?.size ?: 0L })
                downloadedBytes = totalDownloaded.get()
                val importedList = mutableListOf<String>()
                val failedList = mutableListOf<String>()
                for (i in completedIndices.toList()) {
                    manifest.files.getOrNull(i)?.let { importedList.add(it.path) }
                }
                // 2.2.0: keep-alive (Quick Share). While the files
                // download, ping the sender every 10s on its own
                // coroutine, so a dead sender is noticed in ~20s
                // instead of at the 30s read timeout. Two missed
                // pings in a row means the sender is gone; the loop
                // below checks between files. The ping is best-effort
                // and never throws, so it cannot break the download.
                val keepAliveFailures = java.util.concurrent.atomic.AtomicInteger(0)
                val keepAliveJob = launch {
                    while (true) {
                        delay(10_000)
                        val ok = TransferClient.ping(workingDesc, network = downloadNet(), paused = state.pauseRequested.get())
                        if (ok) keepAliveFailures.set(0) else keepAliveFailures.incrementAndGet()
                    }
                }
                var disconnectedMidway = false
                var storageFailed = false
                // 1.0.14: drop temp files left by earlier transfers.
                // A failed move used to leave the whole download in
                // the cache, so the 3 GB that never landed is still
                // sitting there taking space. Each attempt makes a
                // fresh temp, so nothing here is ever reused.
                // (A ".part" file in the destination is NOT deleted
                // here: it may hold a complete, hash-valid file
                // whose rename failed, and streamFile recovers it
                // instead of re-downloading. A bad part is deleted
                // by streamFile itself when it is retried.)
                try {
                    context.cacheDir.listFiles()
                        ?.filter { it.name.startsWith("bridge-part-") }
                        ?.forEach { it.delete() }
                } catch (_: Exception) {
                }
                // 2.2.54: parallel downloads for small files. The
                // per-file work is downloadOneFile, which returns
                // what happened; the batch loop applies the result
                // to the shared lists on this one thread, so no
                // list is ever mutated from two coroutines at once.
                // Progress during a batch is tracked in inFlight
                // (index -> bytes so far); downloadedBytes is the
                // completed total plus the in-flight sum.
                val inFlight = java.util.concurrent.ConcurrentHashMap<Int, Long>()
                // 2.3.35: the window is 5 (3 downloading + 2
                // checksumming). A file is "downloading" until it
                // hits 100% and is verified; then it moves to a
                // checksumming slot and frees its downloading slot
                // at once, so the next download starts immediately.
                // downloadOneFile signals the move by sending its
                // index on this channel; the window loop removes it
                // from the downloading set when it receives the
                // signal. The channel is unbounded, so the signal
                // never blocks a download.
                val downloadedChannel = Channel<Int>(Channel.UNLIMITED)
                val downloading = mutableSetOf<Int>()
                // One file's download: guards, dedup, retries, hash,
                // ack. Does not touch the shared lists — it returns
                // the outcome and the caller applies it.
                suspend fun downloadOneFile(index: Int, entry: ManifestEntry): FileOutcome {
                    // Zip-slip guard: the file must stay inside the
                    // destination folder.
                    if (entry.size < 0) return FileOutcome.Rejected(entry.path)
                    if (!dest.isInside(entry.path)) return FileOutcome.Rejected(entry.path)
                    // 2.2.14: literal-duplicate guard. The ack for a
                    // file can be lost after the file itself landed
                    // 100%, so the sender still lists it as unsent.
                    // If this exact file (same name, same size, same
                    // hash) is already on disk, it is the same file:
                    // mark it done and ack it, do not download it
                    // again and do not save a "(1)" copy.
                    if (entry.xxhash.isNotEmpty()) {
                        if (dest.exists(entry.path) && dest.length(entry.path) == entry.size) {
                            val existingHash = dest.hash(entry.path) ?: ""
                            if (existingHash == entry.xxhash) {
                                TransferClient.ack(workingDesc, index, network = downloadNet())
                                return FileOutcome.Done(entry.path, entry.size)
                            }
                        }
                    }
                    // 1.0.23: if this name already exists, save as
                    // "name (1)", " (2)", … instead of overwriting.
                    val savedPath = dest.uniqueName(entry.path)
                    var attempts = 0
                    while (attempts < 3 && !downloadCancelled.get()) {
                        attempts++
                        attempt = attempts
                        // 1.0.21: a transient blip must not burn all
                        // 3 attempts in one go. Give the network a
                        // second to recover before retrying.
                        if (attempts > 1) delay(1000)
                        withContext(Dispatchers.Main) {
                            phase = ReceivePhase.DOWNLOADING
                            reconnecting = false
                            synchronized(state.activeDownloadsLock) {
                                if (index !in activeDownloads) {
                                    activeDownloads[index] = ActiveDownload(index, entry.path, 0L, entry.size)
                                }
                            }
                        }
                        try {
                            // 2.2.15: stream straight into the
                            // destination. The bytes land in a ".part"
                            // file and are renamed to the final name
                            // only when the hash checks out.
                            // 2.3.42: storage floor, checked about
                            // once a second per file from the
                            // progress callback. Throwing here
                            // stops the stream mid-file; the .part
                            // is kept as the resume point.
                            var lastSpaceCheckMs = 0L
                            val ok = dest.streamFile(savedPath, entry.xxhash, entry.size) { output, offset ->
                                TransferClient.downloadFileToStream(
                                    workingDesc, index, output, network = downloadNet(),
                                    pauseGate = { state.pauseRequested.get() && !downloadCancelled.get() },
                                    resumeOffset = offset
                                ) { downloaded, total ->
                                    val spaceNow = System.currentTimeMillis()
                                    if (headroomBytes > 0 && spaceNow - lastSpaceCheckMs >= 1000) {
                                        lastSpaceCheckMs = spaceNow
                                        val free = dest.freeSpaceBytes()
                                        if (free != null && free < headroomBytes) {
                                            throw TransferClient.StorageFullException(
                                                "Storage full: ${formatSize(free)} free, below the ${formatSize(headroomBytes)} headroom"
                                            )
                                        }
                                    }
                                    inFlight[index] = downloaded
                                    val overall = totalDownloaded.get() + inFlight.values.sum()
                                    downloadedBytes = overall
                                    // The single-file display follows
                                    // the batch's first file; the
                                    // per-file card reads
                                    // activeDownloads, updated here.
                                    // 2.3.33: put by file index into
                                    // the snapshot map, so only this
                                    // file's card is notified.
                                    if (index + 1 == currentFileIndex) {
                                        currentFileDownloaded = downloaded
                                        currentFileTotal = entry.size
                                    }
                                    // 2.3.38: under the lock — three
                                    // downloads put progress from
                                    // three threads at once. This
                                    // used to be a bare put wrapped
                                    // in try/catch, which swallowed
                                    // the collision instead of
                                    // preventing it.
                                    // 2.3.40: and on the main thread
                                    // (see postMain) — an IO-thread
                                    // map write creates a snapshot
                                    // record composition cannot read,
                                    // which crashed the receiver on
                                    // the Nokia G20. Throttled to
                                    // ~20/s per file so the main
                                    // queue is not flooded per chunk;
                                    // 100% always goes through.
                                    val postNow = System.currentTimeMillis()
                                    val lastPost = lastCardPostMs[index] ?: 0L
                                    if (downloaded >= entry.size || postNow - lastPost >= 50) {
                                        lastCardPostMs[index] = postNow
                                        val card = ActiveDownload(index, entry.path, downloaded, entry.size) // encrypted stream has no Content-Length, total=offset
                                        state.postMain {
                                            synchronized(state.activeDownloadsLock) {
                                                activeDownloads[index] = card
                                            }
                                        }
                                    }
                                    // 1.0.22 / 1.0.24: push the
                                    // foreground-service notification
                                    // and the speed line, at most
                                    // once a second.
                                    val now = System.currentTimeMillis()
                                    if (now - lastServicePushMs >= 1000 || downloaded >= entry.size) {
                                        lastServicePushMs = now
                                        TransferService.update(context, overall, totalBytes, entry.path)
                                        speedMeter.add(now, overall)
                                        speedText = formatSpeedLine(overall, totalBytes, speedMeter.bytesPerSecond(now))
                                    }
                                    val pct = if (totalBytes > 0) (overall * 100 / totalBytes).coerceIn(0, 100) else 0
                                    val filePct = if (entry.size > 0) (downloaded * 100 / entry.size).coerceIn(0, 100) else 0
                                    status = "File ${index + 1} of ${manifest.files.size}: ${entry.path}, $filePct% • " +
                                        "${formatSize(overall)} of ${formatSize(totalBytes)} ($pct%)"
                                }
                            }
                            if (!ok) {
                                throw TransferClient.DownloadException("Hash mismatch for ${entry.path}")
                            }
                            inFlight.remove(index)
                            // 2.3.40: main thread (see postMain).
                            state.postMain {
                                synchronized(state.activeDownloadsLock) { activeDownloads.remove(index) }
                            }
                            // 2.3.35: the file hit 100% and is
                            // verified — it moves to a checksumming
                            // slot now, freeing its downloading slot
                            // at once so the next download starts
                            // immediately instead of waiting for the
                            // ack. The window loop removes it from
                            // the downloading set when it receives
                            // this signal.
                            downloadedChannel.trySend(index)
                            // 2.3.33: ack in the background. The file
                            // is verified and its slot frees now,
                            // instead of after the ack round trip, so
                            // the next download starts at once while
                            // this ack flies. The final /done drain
                            // re-acks everything, so a lost ack is
                            // covered and the sender still learns
                            // the file landed. The network is pinned
                            // before launching, so a later network
                            // change cannot misroute the ack.
                            val ackNet = downloadNet()
                            scope.launch(Dispatchers.IO) {
                                try {
                                    if (state.downloadGeneration.get() == generation &&
                                        !downloadCancelled.get()
                                    ) TransferClient.ack(workingDesc, index, network = ackNet)
                                } catch (_: Exception) {
                                }
                            }
                            return FileOutcome.Done(savedPath, entry.size)
                        } catch (e: TransferClient.StorageFullException) {
                            // 2.3.42: no retries against a full
                            // disk. Stop the whole transfer with a
                            // storage outcome; pairing again after
                            // making room resumes from the .part.
                            inFlight.remove(index)
                            state.postMain {
                                synchronized(state.activeDownloadsLock) { activeDownloads.remove(index) }
                            }
                            return FileOutcome.StorageFull(entry.path)
                        } catch (e: Exception) {
                            // 2.3.42: a real ENOSPC (headroom off,
                            // or free space unknowable on this
                            // destination) is storage too, not a
                            // connection blip to retry three times.
                            if (e is java.io.IOException && isNoSpace(e)) {
                                inFlight.remove(index)
                                state.postMain {
                                    synchronized(state.activeDownloadsLock) { activeDownloads.remove(index) }
                                }
                                return FileOutcome.StorageFull(entry.path)
                            }
                            // A failed attempt can mean the network
                            // is gone, not just a blip. The tablet
                            // drops the no-internet hotspot and falls
                            // back to home Wi-Fi mid-transfer, so a
                            // retry on a dead network burns all 3
                            // attempts and kills the transfer at 98%.
                            // If the direct network is lost, re-join
                            // it before the next attempt, so the
                            // retry actually reaches the sender.
                            if (directGone() && desc.ssid != null && desc.hotspotPass != null) {
                                try {
                                    joiner.join(desc.ssid!!, desc.hotspotPass!!, 30_000)
                                } catch (_: Exception) {
                                }
                            }
                            // Retry (up to 3 attempts).
                        }
                    }
                    inFlight.remove(index)
                    // 2.3.40: main thread (see postMain).
                    state.postMain {
                        synchronized(state.activeDownloadsLock) { activeDownloads.remove(index) }
                    }
                    return FileOutcome.Failed(entry.path)
                }
                // Apply one file's outcome to the shared lists. Runs
                // on this thread only, after a batch (or a single
                // large file) finishes. Returns false when the file
                // failed all attempts, which stops the transfer.
                fun applyOutcome(index: Int, outcome: FileOutcome): Boolean {
                    when (outcome) {
                        is FileOutcome.Done -> {
                            completedIndices.add(index)
                            totalDownloaded.addAndGet(outcome.size)
                            downloadedBytes = totalDownloaded.get()
                            importedList.add(outcome.savedPath)
                            // 2.3.38: the Files list keys rows by
                            // path, and a duplicate key crashes
                            // the list outright. A dedup ack can
                            // report a path that is already listed
                            // (same file twice in one manifest),
                            // so only list each path once.
                            // 2.3.40: on the main thread (see
                            // postMain) — this list is a snapshot
                            // list and applyOutcome runs on IO.
                            // The duplicate check runs inside the
                            // post so it is atomic with the add.
                            val donePath = outcome.savedPath
                            val doneSize = outcome.size
                            state.postMain {
                                if (receivedFiles.none { it.first == donePath }) {
                                    receivedFiles.add(donePath to doneSize)
                                }
                            }
                            return true
                        }
                        is FileOutcome.Rejected -> {
                            failedList.add(outcome.path)
                            return true
                        }
                        is FileOutcome.StorageFull -> {
                            storageFailed = true
                            return false
                        }
                        is FileOutcome.Failed -> return false
                    }
                }
                // 2.2.64: sliding window, not batches. Up to 3 files
                // download at once; the moment one hits 100%, the
                // next starts in its place. Before this, a batch
                // of 3 waited for its slowest file before the next
                // batch started, so fast files' slots sat idle while
                // the tail crawled. A large file never runs
                // alongside another large file. When one is running,
                // at most one small file joins it, so the window is
                // 3 small, or 1 big + 1 small, or 1 big alone when
                // the next file is big too.
                // 2.3.35: the window is 5 (3 downloading + 2
                // checksumming). A file that hits 100% moves to a
                // checksumming slot and frees its downloading slot
                // at once, so the next download starts while the
                // finished file is still clearing. Only 3 ever
                // download at a time.
                val pending = ArrayDeque<Int>()
                for (i in manifest.files.indices) {
                    if (i !in completedIndices) pending.addLast(i)
                }
                val running = mutableMapOf<Int, Deferred<FileOutcome>>()
                // 2.3.26: re-join attempts for a lost direct network.
                // The keep-alive check below used to abort the whole
                // transfer the moment two pings failed, but a dropped
                // hotspot is recoverable — the file retry already
                // re-joins it, and the keep-alive was killing the
                // transfer before any retry got the chance. A re-join
                // here only happens when the network itself is gone;
                // a dead sender (network fine, no answer) still
                // aborts at once, and a failed re-join aborts too,
                // so this cannot spin forever.
                var rejoinTries = 0
                while (pending.isNotEmpty() || running.isNotEmpty()) {
                    if (downloadCancelled.get()) break
                    // 2.2.0: keep-alive. Two missed pings means the
                    // sender is gone; stop here and offer to pair
                    // again, instead of burning 3 attempts per file.
                    // 2.3.26: but first, if the direct network itself
                    // is gone, re-join the hotspot and keep going —
                    // the sender is still alive, only the link broke.
                    if (keepAliveFailures.get() >= 2) {
                        if (rejoinTries < 3 && directGone() && workingDesc.ssid != null && workingDesc.hotspotPass != null) {
                            rejoinTries++
                            val rejoined = try {
                                joiner.join(workingDesc.ssid!!, workingDesc.hotspotPass!!, 30_000)
                                true
                            } catch (_: Exception) {
                                false
                            }
                            if (rejoined) {
                                keepAliveFailures.set(0)
                                continue
                            }
                        }
                        disconnectedMidway = true
                        break
                    }
                    // Fill free slots. A large file only starts
                    // when no other large file is downloading, so it
                    // may run alongside one small file but never
                    // alongside another large file. If the next
                    // file is large and one is already downloading,
                    // wait — do not put a second large file in
                    // the window. A small file joins when a
                    // downloading slot is free, but when a large
                    // file is downloading the window caps at 2
                    // downloading total (1 big + 1 small), so the
                    // big stream keeps most of the link and the
                    // small file still finishes fast instead of
                    // splitting the remainder three ways.
                    // 2.3.35: the window is 5 (3 downloading + 2
                    // checksumming). A slot frees when a file hits
                    // 100% and moves to checksumming, not when its
                    // ack lands — so the fill is gated on the
                    // downloading set alone. The total stays around
                    // 5 because only 3 download at once and a
                    // checksumming file clears in an ack round trip;
                    // the window never waits for a checksumming file
                    // to clear before starting the next download.
                    // The big-file rules read the downloading set
                    // too: a checksumming file uses no bandwidth.
                    // 2.3.42: paused fills no new slots. Running
                    // streams hold in their pause gate; when the
                    // last one lands, the loop waits below instead
                    // of breaking on an empty running set.
                    while (!state.pauseRequested.get() && downloading.size < MAX_DOWNLOADING && pending.isNotEmpty()) {
                        val next = pending.first()
                        val bigDownloading = downloading.any { manifest.files[it].size >= SMALL_FILE_MAX_BYTES }
                        if (manifest.files[next].size >= SMALL_FILE_MAX_BYTES) {
                            if (!bigDownloading) {
                                pending.removeFirst()
                                downloading.add(next)
                                running[next] = async { downloadOneFile(next, manifest.files[next]) }
                            }
                            break
                        }
                        if (bigDownloading && downloading.size >= 2) break
                        pending.removeFirst()
                        downloading.add(next)
                        running[next] = async { downloadOneFile(next, manifest.files[next]) }
                    }
                    if (running.isEmpty()) {
                        if (state.pauseRequested.get() && pending.isNotEmpty() && !downloadCancelled.get()) {
                            delay(300)
                            continue
                        }
                        break
                    }
                    // The single-file display follows the earliest
                    // file still downloading.
                    withContext(Dispatchers.Main) {
                        phase = ReceivePhase.DOWNLOADING
                        reconnecting = false
                        val firstIdx = running.keys.min()
                        val first = manifest.files[firstIdx]
                        currentFile = first.path
                        currentFileIndex = firstIdx + 1
                        currentFileTotal = first.size
                        currentFileDownloaded = inFlight[firstIdx] ?: 0L
                    }
                    // Wait for the next thing to happen: either a
                    // download finishes outright (its Deferred
                    // completes — apply it, then loop around to
                    // fill the freed slot), or a file hits 100%
                    // and moves to checksumming (its downloading
                    // slot frees at once, so a new download can
                    // start even though the finished file is still
                    // in the window until its ack lands).
                    select<Unit> {
                        for ((index, deferred) in running) {
                            deferred.onAwait { result ->
                                running.remove(index)
                                downloading.remove(index)
                                if (!applyOutcome(index, result)) {
                                    // All 3 attempts failed for a
                                    // file: the connection is gone,
                                    // not the file. Cancel the rest
                                    // and offer to pair again and
                                    // resume, instead of failing the
                                    // whole transfer.
                                    for ((_, d) in running) d.cancel()
                                    disconnectedMidway = true
                                }
                            }
                        }
                        downloadedChannel.onReceive { index ->
                            downloading.remove(index)
                        }
                        // 2.3.42: wake once a second so cancel and
                        // keep-alive are re-checked even while
                        // every stream is held by the pause gate.
                        onTimeout(1000) { }
                    }
                    if (disconnectedMidway) break
                    downloadedBytes = totalDownloaded.get() + inFlight.values.sum()
                }
                // If the loop broke on cancel or a dead keep-alive,
                // stop the downloads still in flight so the transfer
                // ends cleanly.
                if (downloadCancelled.get() || keepAliveFailures.get() >= 2) {
                    for ((_, deferred) in running) deferred.cancel()
                }
                // 2.3.61: await every parallel deferred, whatever
                // path broke the loop, so no write outlives the run.
                if (running.isNotEmpty()) {
                    // 2.3.62: cancel first on every exit path, and
                    // a cancelled deferred must not skip cleanup.
                    if (downloadCancelled.get() || disconnectedMidway || storageFailed ||
                        keepAliveFailures.get() >= 2
                    ) {
                        for ((_, deferred) in running) deferred.cancel()
                    }
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        if (kotlinx.coroutines.withTimeoutOrNull(30_000) {
                            running.values.forEach {
                                try { it.await() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) {}
                            }
                        } == null) {
                            android.util.Log.w("Bridge", "parallel await timed out")
                        }
                    }
                }
                // 2.2.0: safe-disconnect drain (Quick Share). The files
                // are all here; give the sender one final complete ack
                // set and a second to process it before the receiver
                // closes, so a lost last ack does not leave the
                // sender thinking the transfer is unfinished.
                // 2.2.64: the drain and /done run in the background
                // now. Each ack is a network call and there is one
                // per file, so doing them first kept the receiver on
                // the transfer screen at 100% while the sender was
                // slow to answer, even though every file had landed.
                // DONE shows right away below; the network is
                // released only after /done goes out, so it is not
                // lost.
                keepAliveJob.cancel()
                val allDone = !disconnectedMidway && !storageFailed && !downloadCancelled.get()
                if (allDone) {
                    // 2.2.64: no final ack drain any more. Each file
                    // is already acked the moment it lands (in
                    // downloadOneFile), so re-acking everything at
                    // the end was one network call per file for
                    // nothing. Only /done goes out now, once, when
                    // the overall transfer is 100%. The sender
                    // treats /done as "everything landed", so a
                    // lost ack cannot leave it waiting.
                    val doneDesc = workingDesc
                    val doneNet = downloadNet()
                    scope.launch(Dispatchers.IO) {
                        try {
                            // 2.3.6: /done is the only signal the sender
                            // gets, and it used to go out once, best
                            // effort. A single lost request left the
                            // sender warning forever that the receiver
                            // had not finished, even though every file
                            // had landed. Retry up to 3 times so one
                            // dropped request does not strand it.
                            for (attempt in 0 until 3) {
                                if (state.downloadGeneration.get() != generation) break
                                if (attempt > 0) delay(1000) else delay(500)
                                if (state.downloadGeneration.get() != generation) break
                                if (TransferClient.done(doneDesc, network = doneNet)) break
                            }
                        } finally {
                            // 2.3.57: a stale generation must not
                            // release a relaunched transfer's
                            // transports.
                            if (state.downloadGeneration.get() == generation) {
                                withContext(NonCancellable) {
                                    withContext(Dispatchers.Main) {
                                        joiner.release()
                                        p2pClient.release()
                                        TransferService.stop(context)
                                    }
                                }
                            }
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    reconnecting = false
                    if (downloadCancelled.get()) {
                        phase = ReceivePhase.SCANNING
                        descriptor = null
                        joiner.release()
                        p2pClient.release()
                        TransferService.stop(context)
                    } else if (disconnectedMidway || storageFailed) {
                        // Stay on the transfer screen, pop up the
                        // choice: pair again and resume, or cancel.
                        // The service keeps running so the resume
                        // works; the notification shows it is waiting.
                        // 2.3.42: storage-full lands here too, with
                        // its own message: make room, pair again,
                        // and it resumes from what already landed.
                        disconnected = true
                        showDisconnectDialog = true
                        if (storageFailed) {
                            disconnectMessage =
                                "Storage full. Free space dropped below your ${formatSize(headroomBytes)} headroom, so receiving stopped before the phone filled up. " +
                                "Move or delete some files, then pair again to resume from where it stopped."
                            TransferService.update(context, downloadedBytes, totalBytes, "Storage full — make room, then pair again")
                        } else {
                            TransferService.update(context, downloadedBytes, totalBytes, "Waiting to reconnect…")
                        }
                    } else {
                        imported = importedList
                        failedFiles = failedList
                        // 2.2.15: record the completed receive for
                        // the Bridge tab's stats. downloadedBytes is
                        // the total that landed; importedList is the
                        // files saved. Duration is from the first
                        // download, so a resumed transfer counts its
                        // whole time.
                        val started = state.transferStartMs
                        if (started > 0L) {
                            // 2.2.15: the recent list shows the file's
                            // name for a single file, or "N files" when
                            // several landed at once.
                            val displayName = if (importedList.size == 1) {
                                File(importedList[0]).name
                            } else {
                                "${importedList.size} files"
                            }
                            // 2.2.17: a single file's location goes
                            // into the history so the You page can
                            // show its thumbnail — the absolute
                            // path on internal storage, the
                            // DocumentFile URI on an SD card. A
                            // multi-file transfer has no single
                            // file, so its row falls back to the
                            // direction glyph.
                            val thumbPath = if (importedList.size == 1) {
                                val rel = importedList[0]
                                receiveDest?.thumbnailFile(rel)?.absolutePath
                                    ?: receiveDest?.openUri(rel)?.toString()
                                    ?: ""
                            } else ""
                            TransferStats.recordReceived(
                                context,
                                downloadedBytes,
                                importedList.size,
                                System.currentTimeMillis() - started,
                                displayName,
                                thumbPath
                            )
                            state.transferStartMs = 0L
                        }
                        phase = ReceivePhase.DONE
                        speedText = ""
                        // 2.2.64: the network is released by the
                        // background /done coroutine above, after
                        // /done goes out — not here, or /done would
                        // be lost. This branch only runs when the
                        // transfer completed, so that coroutine is
                        // always the one that releases.
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    reconnecting = false
                    if (downloadCancelled.get()) {
                        phase = ReceivePhase.SCANNING
                        descriptor = null
                        joiner.release()
                        p2pClient.release()
                        TransferService.stop(context)
                    } else if (completedIndices.isNotEmpty()) {
                        // The manifest fetch itself failed on a
                        // resume: the sender is unreachable for now.
                        // Keep what was saved and offer to pair again.
                        disconnected = true
                        showDisconnectDialog = true
                        TransferService.update(context, downloadedBytes, totalBytes, "Waiting to reconnect…")
                    } else {
                        phase = ReceivePhase.FAILED
                        // The download error already says to ask the sender
                        // for a new QR, do not repeat it a second time.
                        error = "Download failed: ${e.message}"
                        joiner.release()
                        p2pClient.release()
                        TransferService.stop(context)
                    }
                }
            }
        }
    }

    fun onQrCode(raw: String) {
        // 2.3.35: one direction at a time. A scan while a send is
        // running is refused — the radio and the transfer session
        // are already busy. The scanner card below is blocked too;
        // this is the safety net in case a code still arrives.
        if (sendBusy) {
            error = "A send is already running — finish it before receiving."
            return
        }
        val desc = TransferDescriptor.fromQrPayload(raw)
        if (desc == null) {
            error = "That QR code is not a Bridge transfer. Scan the sender's QR again."
            return
        }
        descriptor = desc
        // 1.0.17: block the scan while the VPN is on, before the
        // resume state is consumed, so scanning again after
        // turning it off still resumes the files already saved.
        checkVpn()
        if (vpnOn) {
            error = "Turn off your VPN to receive."
            return
        }
        // 1.0.15: a new QR scanned after a disconnect resumes the
        // files already saved, but only when it is the same session
        // the receiver was on. A different session starts fresh, so
        // saved files are never matched against the wrong transfer.
        val resume = resumeWithNewQr && desc.session == resumeSession
        resumeWithNewQr = false
        resumeSession = null
        if (desc.isDirect) {
            // Join the sender's temporary network first, then download.
            if (!wifiOn) {
                checkWifiOn()
                if (!wifiOn) {
                    error = "Turn on Wi-Fi to join the sender's network."
                    return
                }
            }
            // 2.2.42: same Location guard as the Wi-Fi one above.
            // With Location off the discovery fallback finds
            // nothing, so a failed direct connect degrades to a
            // scan that never shows the sender.
            if (!locationOn) {
                checkLocationOn()
                if (!locationOn) {
                    error = "Turn on Location to receive — Wi-Fi Direct can't find the sender without it."
                    return
                }
            }
            if (!wifiGranted) {
                error = "Wi-Fi permission is needed to join the sender's direct network."
                wifiLauncher.launch(wifiPermission)
                return
            }
            phase = ReceivePhase.JOINING
            scope.launch(Dispatchers.IO) {
                // 2.2.6: Wi-Fi Direct with a device address joins as
                // a real P2P client first. A legacy join never gets
                // an IP from an Android 17 group, so the HTTP connect
                // times out even though Wi-Fi shows connected. If the
                // P2P connect fails, fall back to the legacy join,
                // which is what old QR codes (no device address)
                // and hotspot mode use.
                val p2pAddr = desc.p2pDeviceAddress?.takeIf { it.isNotBlank() }
                val isP2p = DirectMode.fromWire(desc.mode) == DirectMode.P2P
                if (isP2p && p2pAddr != null) {
                    try {
                        // 2.2.50: credential fast join first (15s, one
                        // retry), then the MAC direct connect (120s)
                        // as the last resort. The credential join goes
                        // through AOSP's CONNECTION_FAST branch — no
                        // Provision Discovery, no WPS — so it is the
                        // fast path; the 2.2.46 P2P pin binds the
                        // transfer to the group network, which is what
                        // 2.2.44 was missing when it crawled.
                        val goIp = run {
                            val ssid = desc.ssid
                            val pass = desc.hotspotPass
                            if (!ssid.isNullOrBlank() && !pass.isNullOrBlank()) {
                                try {
                                    p2pClient.connectWithCredentials(ssid, pass, desc.frequencyMHz)
                                } catch (_: Exception) {
                                    try {
                                        p2pClient.connectWithCredentials(ssid, pass, desc.frequencyMHz)
                                    } catch (_: Exception) {
                                        p2pClient.connect(p2pAddr, 120_000)
                                    }
                                }
                            } else {
                                p2pClient.connect(p2pAddr, 120_000)
                            }
                        }
                        // 2.2.46: resolve the P2P network itself and
                        // pin the download to it (see downloadNet).
                        val p2pNet = p2pClient.p2pNetwork()
                        withContext(Dispatchers.Main) {
                            downloadAndImport(desc.copy(host = goIp), resume = resume, p2pClientMode = true, p2pNetwork = p2pNet)
                        }
                        return@launch
                    } catch (_: Exception) {
                        // Fall through to the legacy join below.
                    }
                }
                try {
                    joiner.join(desc.ssid!!, desc.hotspotPass!!, 30_000)
                    // 1.0.11: the working host is resolved inside the
                    // download, trying every candidate address in turn,
                    // instead of trusting one guess from the QR.
                    withContext(Dispatchers.Main) { downloadAndImport(desc, resume = resume) }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        phase = ReceivePhase.FAILED
                        error = "Could not join the sender network: ${e.message}. Move closer and try again, or ask the sender to try same Wi-Fi."
                        joiner.release()
                        p2pClient.release()
                    }
                }
            }
        } else {
            downloadAndImport(desc, resume = resume)
        }
    }

    /** 2.1.0: connect to the sender over Bluetooth, swap addresses,
     * and start the download with the sender's addresses as the
     * candidates. The files still travel over Wi-Fi — Bluetooth
     * only found the addresses, so the VPN and Wi-Fi guards from a
     * scanned QR still apply here. Defined after downloadAndImport,
     * which it calls. */
    fun connectBluetoothDevice(device: BluetoothDevice) {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            error = "This device has no Bluetooth."
            return
        }
        btConnecting = true
        showBtPicker = false
        btScanning = false
        try {
            adapter.cancelDiscovery()
        } catch (_: Exception) {
        }
        btStatus = "Connecting to ${try { device.name } catch (_: SecurityException) { null } ?: device.address} over Bluetooth…"
        scope.launch(Dispatchers.IO) {
            // 2.3.47: receiver hello carries no addresses; the
            // sender does not need them and they only leak LAN
            // topology to whoever is listening.
            val myHello = BluetoothHello(senderName = Build.MODEL)
            val peer = BluetoothHandshake.connectAndExchange(device, myHello)
            withContext(Dispatchers.Main) {
                btConnecting = false
                if (peer == null) {
                    error = "Couldn't connect over Bluetooth. Make sure the sender tapped Bluetooth, then try again. If it stalls, wait a minute and retry."
                    btStatus = null
                    return@withContext
                }
                if (peer.port <= 0 || peer.token.isBlank() ||
                    peer.session.isBlank() || peer.ips.isEmpty()
                ) {
                    error = "That phone didn't send a valid transfer."
                    btStatus = null
                    return@withContext
                }
                checkVpn()
                if (vpnOn) {
                    error = "Turn off your VPN to receive."
                    btStatus = null
                    return@withContext
                }
                if (!wifiOn) {
                    checkWifiOn()
                    if (!wifiOn) {
                        error = "Turn on Wi-Fi to receive."
                        btStatus = null
                        return@withContext
                    }
                }
                val resume = resumeWithNewQr && peer.session == resumeSession
                resumeWithNewQr = false
                resumeSession = null
                val desc = TransferDescriptor(
                    session = peer.session, host = peer.ips.first(),
                    port = peer.port, token = peer.token,
                    expiresAt = peer.expiresAt, senderName = peer.senderName,
                    extraHosts = peer.ips, key = peer.key
                )
                descriptor = desc
                btStatus = "Bluetooth handshake done — trying ${peer.ips.size} addresses…"
                downloadAndImport(desc, resume = resume)
            }
        }
    }

    Column(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1.0.9: once the download starts, the scanner goes away
        // and a dedicated transfer screen takes its place, overall
        // progress on top and the current file below it. This
        // transfer screen is left exactly as it was.
        if (phase == ReceivePhase.DOWNLOADING || phase == ReceivePhase.DONE) {
            // 1.0.17: the transfer screen is also the finished
            // screen. It lists the files as they land, like the
            // Send page lists the files to send, and when it is
            // done it just reads 100% and Done instead of showing
            // the same list a second time. Cancel stays pinned at
            // the bottom while the list scrolls.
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
                    // 2.3.36: every item has a stable key, so the
                    // scroll position anchors by identity and cards
                    // finishing above the viewport never move the
                    // user's place, even mid-scroll in Files.
                    item(key = "header") {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (phase == ReceivePhase.DONE) "Done" else if (paused) "Paused" else "Receiving…", style = MaterialTheme.typography.headlineMedium)
                    descriptor?.let {
                        val transport = when (DirectMode.fromWire(it.mode)) {
                            DirectMode.P2P -> "Wi-Fi Direct"
                            DirectMode.HOTSPOT -> "Hotspot"
                            else -> "Same Wi-Fi"
                        }
                        Text(
                            (it.senderName?.let { n -> dev.idebugger.bridge.transfer.BluetoothHandshake.stripIdentity(n) }?.takeIf { n -> n.isNotBlank() }?.let { name -> "From $name" } ?: "${it.fileCount} files") + " • $transport",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (totalBytes > 0) {
                        val pct = (downloadedBytes * 100 / totalBytes).coerceIn(0, 100)
                        val speed = speedText.substringBefore(" • ").takeIf { it.isNotEmpty() }
                        val eta = speedText.substringAfter(" • ", "").takeIf { it.isNotEmpty() }
                        Row(
                            Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "${formatSize(downloadedBytes)} of ${formatSize(totalBytes)} ($pct%)",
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
                            progress = { (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) },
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
                    if (phase == ReceivePhase.DONE) {
                        // 2.2.13: the grey "Saving to…" line below
                        // already names the destination, and the
                        // headline already says Done — so the blue
                        // line is just the success message.
                        Text("${receivedFiles.size} ${if (receivedFiles.size == 1) "file" else "files"} saved successfully", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                        if (failedFiles.isNotEmpty()) {
                            Text(
                                "${failedFiles.size} files failed their check and were not kept: ${failedFiles.joinToString(", ")}",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                    } // end of the header Column
                    } // end of the header item
                    // 2.2.54: one card per file currently downloading
                    // (up to 5 in the window: 3 downloading, or 1
                    // big + 1 small downloading plus up to 2 at
                    // 100% checksumming), each with its own progress
                    // bar. Falls back to the single current-file
                    // card when the active map is empty.
                    // 2.3.33: each card is its own composable
                    // (ReceiveFileCard) reading only its own key
                    // from the snapshot map, so one file's chunk
                    // recomposes only its card.
                    // 2.3.36: the cards are their own keyed items
                    // now, not part of the header, so the list
                    // holds the scroll position by key while
                    // files land above the Files list.
                    // 2.3.37: no finish animation — cards appear
                    // and vanish instantly, same as the sender.
                    if (phase == ReceivePhase.DOWNLOADING) {
                        if (activeDownloads.isNotEmpty()) {
                            items(activeDownloads.keys.sorted(), key = { "dl-$it" }) { idx ->
                                ReceiveFileCard(idx, fileCount, activeDownloads, null)
                            }
                        } else if (currentFile.isNotEmpty()) {
                            item(key = "dl-${currentFileIndex - 1}") {
                                ReceiveFileCard(
                                    currentFileIndex - 1, fileCount, activeDownloads,
                                    ActiveDownload(currentFileIndex - 1, currentFile, currentFileDownloaded, currentFileTotal)
                                )
                            }
                        }
                    }
                    item(key = "status") {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("Saving to $destDir", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (reconnecting) {
                                Text("Reconnecting to sender…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                            } else if (disconnected) {
                                Text(
                                    "Waiting for the sender…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                    // 2.2.21: the "Files" heading separates the live
                    // file progress above from the list of files
                    // already received below. It only shows once at
                    // least one file has landed, so it never heads
                    // an empty list.
                    if (receivedFiles.isNotEmpty()) {
                        item(key = "files-heading") {
                            Text(
                                "Files",
                                style = MaterialTheme.typography.headlineSmall,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }
                    }
                    // 1.0.17: the files as they land, same rows as
                    // the Send page: an icon, the name, the size.
                    // No bullets, no second list when it finishes.
                    // 1.0.24: tapping a row opens the file.
                    // 1.0.28: the name is truncated in the middle
                    // so a long one cannot push the row's buttons
                    // off the screen, and an .apk or .apks gets an
                    // Install button on its right, installed by
                    // Bridge itself with PackageInstaller.
                    // 2.2.52: lazy — only the rows on screen are
                    // composed, so a 736-file transfer does not
                    // compose 736 cards and thumbnails at once.
                    // 2.3.36: keyed by path, so the scroll holds
                    // still while rows land above the view.
                    // 2.3.37: rows appear instantly, no fade.
                    items(receivedFiles, key = { "done-" + it.first }) { (path, size) ->
                        Card(
                            onClick = { openReceivedFile(context, receiveDest, destDir, path) }
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                // 2.2.15: a real thumbnail for images,
                                // videos, PDFs and APKs, loaded lazily
                                // off the main thread. On an SD card
                                // tree the file is addressed by its
                                // content URI; on a plain path, by its
                                // file. Any other type keeps the
                                // generic file icon.
                                val dest = receiveDest
                                if (dest is dev.idebugger.bridge.transfer.TreeDest) {
                                    FileThumbnailUri(dest.openUri(path), path.substringAfterLast("/"))
                                } else {
                                    FileThumbnail(dest?.thumbnailFile(path))
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        truncateMiddle(path),
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1
                                    )
                                    Text(formatSize(size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (ApkInstaller.isInstallableFile(path)) {
                                    TextButton(onClick = {
                                        installReceivedApk(context, receiveDest, destDir, path)
                                    }) { Text("Install") }
                                }
                            }
                        }
                    }
                }
                if (phase == ReceivePhase.DONE) {
                    Button(
                        onClick = {
                            phase = ReceivePhase.SCANNING
                            descriptor = null
                            imported = emptyList()
                            failedFiles = emptyList()
                            receivedFiles.clear()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Done") }
                } else {
                    // 2.3.42: manual pause/resume. The sender is
                    // told at once and on every keep-alive, so it
                    // holds the session instead of disconnecting.
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Button(
                            onClick = {
                                val nowPaused = !state.pauseRequested.get()
                                state.pauseRequested.set(nowPaused)
                                paused = nowPaused
                                if (nowPaused) speedText = ""
                                val descNow = descriptor
                                if (descNow != null) {
                                    val netNow = joiner.joinedNetwork()
                                    scope.launch(Dispatchers.IO) {
                                        TransferClient.pause(descNow, nowPaused, network = netNow)
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text(if (paused) "Resume" else "Pause") }
                        OutlinedButton(
                            onClick = {
                                downloadCancelled.set(true)
                                state.pauseRequested.set(false)
                                paused = false
                                TransferClient.cancelActive()
                                // 2.3.46: join the download job
                                // before releasing transports and
                                // reopening the scanner.
                                val job = state.downloadJob
                                scope.launch {
                                    job?.cancel()
                                    job?.join()
                                    joiner.release()
                                    p2pClient.release()
                                    phase = ReceivePhase.SCANNING
                                    descriptor = null
                                    TransferService.stop(context)
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) { Text("Cancel transfer") }
                    }
                }
            }
        } else {
            // 1.0.15: the scanner page scrolls. 1.0.17: DONE no
            // longer lives here; the transfer screen above is the
            // finished screen too, so the list is not shown twice.
            // The gates are blocked until every requirement is met.
            // Defined here, outside the SCANNING block, so the
            // "Can't scan?" card below can read it too.
            val gatesBlocked = !cameraGranted || !wifiOn || vpnOn || !locationOn || !wifiGranted
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Receive", style = MaterialTheme.typography.headlineMedium)

                // 2.2.7: the top description is back, on its own. The
                // 2.2.1 declutter removed it along with the gate
                // cards, but the screen reads better with one line
                // saying what to do. Only the description came back,
                // not the clutter.
                if (phase == ReceivePhase.SCANNING) {
                    Text(
                        "Scan the QR code on the sender's phone to receive their files.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // 2.2.10: the scanner is a card now, the same card
                // language as the Send screen's file and access
                // cards — camera, hint. The page was a headline, one
                // line of text and a bare camera rectangle next to
                // a full Send page, so it read as empty.
                // 2.2.13: no card title. The description above the
                // card and the hint under the camera already say
                // "scan the QR code" — a title said it a third time.
                if (phase == ReceivePhase.SCANNING) {
                    // The gates live in their own section before the
                    // scanner, with the fix right there, instead of
                    // rows crammed inside the scanner card.
                    if (gatesBlocked) {
                        Text("Before you scan", style = MaterialTheme.typography.titleMedium)
                        Card(Modifier.fillMaxWidth()) {
                            Column(
                                Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                            ) {
                                GateRow(
                                    icon = Icons.Filled.Wifi,
                                    title = "Wi-Fi",
                                    subtitle = if (wifiOn) "On, ready to join the sender." else "Off — needed to join the sender.",
                                    ok = wifiOn,
                                    actionLabel = "Turn on",
                                    onAction = { wifiSettingsLauncher.launch(Intent(Settings.ACTION_WIFI_SETTINGS)) }
                                )
                                GateRow(
                                    icon = Icons.Filled.VpnKey,
                                    title = "VPN",
                                    subtitle = if (vpnOn) "On — it blocks the transfer." else "Off.",
                                    ok = !vpnOn,
                                    actionLabel = "Turn off",
                                    onAction = { vpnSettingsLauncher.launch(Intent(Settings.ACTION_VPN_SETTINGS)) }
                                )
                                GateRow(
                                    icon = Icons.Filled.LocationOn,
                                    title = "Location",
                                    subtitle = if (locationOn) "On, needed to find the sender." else "Off — Wi-Fi Direct can't find the sender.",
                                    ok = locationOn,
                                    actionLabel = "Turn on",
                                    onAction = { locationSettingsLauncher.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                                )
                                GateRow(
                                    icon = Icons.Filled.PhotoCamera,
                                    title = "Camera permission",
                                    subtitle = if (cameraGranted) "Granted." else "Needed to scan the QR code.",
                                    ok = cameraGranted,
                                    actionLabel = "Allow",
                                    onAction = { cameraLauncher.launch(Manifest.permission.CAMERA) }
                                )
                                GateRow(
                                    icon = Icons.Filled.Wifi,
                                    title = "Wi-Fi permission",
                                    subtitle = if (wifiGranted) "Granted." else "Needed to find the sender.",
                                    ok = wifiGranted,
                                    actionLabel = "Grant",
                                    onAction = { wifiLauncher.launch(wifiPermission) }
                                )
                            }
                        }
                    }
                    // The scanner card is always there, so the page
                    // keeps its shape instead of collapsing to just
                    // the requirements and the folder card. The
                    // camera only runs when every requirement is
                    // met and no send is running; until then the box
                    // shows a camera-off placeholder. Plain camera,
                    // no overlay on it.
                    // 2.3.35: one direction at a time — a send
                    // running blocks the scanner the same way a
                    // missing requirement does.
                    Card(Modifier.fillMaxWidth()) {
                        Column(
                            Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                Modifier.fillMaxWidth().height(320.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .then(
                                        if (gatesBlocked || sendBusy) Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                        else Modifier
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                if (!gatesBlocked && !sendBusy) {
                                    QrScannerView(
                                        onCode = { raw -> onQrCode(raw) },
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(12.dp),
                                        modifier = Modifier.padding(24.dp)
                                    ) {
                                        Icon(
                                            Icons.Filled.VideocamOff,
                                            contentDescription = null,
                                            modifier = Modifier.size(48.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            if (sendBusy) "A send is already running — finish it before receiving."
                                            else "Fix the items above to start scanning.",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            textAlign = TextAlign.Center
                                        )
                                    }
                                }
                            }
                            if (!gatesBlocked && !sendBusy) {
                                Text(
                                    "Point the camera at the sender's QR code.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                // 2.2.10: save location as a card, like the Send
                // screen's file cards — folder icon, label, path,
                // Change action.
                Card(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Filled.Folder, contentDescription = null)
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Save received files to",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                truncatePath(receiveLocation),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1
                            )
                        }
                        TextButton(onClick = {
                            showLocationDialog = true
                        }) { Text("Change") }
                    }
                }

                // 2.2.10: Bluetooth as a card, same shape as the
                // scanner card — title, button.
                // 2.2.13: no hint line. The title "Can't scan?"
                // already states the condition, so "If the QR won't
                // scan, use Bluetooth." just repeated it.
                // 2.3.14: hidden until every requirement is met —
                // the Bluetooth fallback needs the same gates as the
                // camera, so it stays off while the page is blocked.
                if (!gatesBlocked) {
                    Card(Modifier.fillMaxWidth()) {
                        Column(
                            Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("Can't scan?", style = MaterialTheme.typography.titleMedium)
                            OutlinedButton(
                                onClick = { btScanRequest++ },
                                enabled = !btConnecting && phase == ReceivePhase.SCANNING
                            ) { Text(if (btConnecting) "Connecting…" else "Bluetooth") }
                            btStatus?.let {
                                Text(it, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }

                // 2.1.0: the Bluetooth device picker. Bonded phones
                // come first, then phones found by the scan.
                if (showBtPicker) {
                    Dialog(onDismissRequest = { stopBluetoothScan() }) {
                        Card {
                            Column(
                                Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    "Pick the sender's phone",
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    if (btScanning) "Scanning for nearby phones…"
                                    else "Tap the sender's phone to connect.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (btDevices.isEmpty()) {
                                    Text(
                                        if (btScanning) "No phones found yet — make sure the sender tapped Bluetooth and their Bluetooth is on."
                                        else "No phones found. Make sure the sender tapped Bluetooth and their Bluetooth is on, then try again.",
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                                btDevices.forEach { device ->
                                    TextButton(
                                        onClick = { connectBluetoothDevice(device) },
                                        enabled = !btConnecting
                                    ) {
                                        Text(try { device.name } catch (_: SecurityException) { null } ?: device.address)
                                    }
                                }
                                if (btScanning) {
                                    CircularProgressIndicator(Modifier.size(24.dp))
                                }
                                TextButton(onClick = { stopBluetoothScan() }) {
                                    Text("Cancel")
                                }
                            }
                        }
                    }
                }

                descriptor?.let {
                    Text(
                        "${it.fileCount} files, ${formatSize(it.totalBytes)}" +
                            if (it.isDirect) " • direct connection" else " • same Wi-Fi",
                        style = MaterialTheme.typography.titleMedium
                    )
                }

                if (phase == ReceivePhase.JOINING) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                    Text("Joining the sender's network…")
                }
                if (phase == ReceivePhase.CONNECTING) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                    Text(status)
                }
                if (phase == ReceivePhase.VERIFYING) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                    Text("Checking every file…")
                }

                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(onClick = {
                        error = null
                        phase = ReceivePhase.SCANNING
                        descriptor = null
                    }) { Text("Scan again") }
                }

            } // scrollable scanner content
        } // else: scanner layout
    }

    // 2.3.42: not enough space for this transfer. Continue
    // anyway takes what fits and stops at the headroom floor
    // with a storage error; Cancel stops before any byte moves.
    storageWarning?.let { warning ->
        Dialog(onDismissRequest = { warning.decision.complete(false) }) {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Not enough space", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "This transfer needs ${formatSize(warning.neededBytes)}, but only ${formatSize(warning.freeBytes)} is free" +
                            if (warning.headroomBytes > 0) " and receiving keeps ${formatSize(warning.headroomBytes)} of headroom." else ".",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        "Continue anyway and it will receive what fits, then stop with a storage error. Make room and pair again to resume from where it stopped.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Button(onClick = { warning.decision.complete(true) }) { Text("Continue anyway") }
                    OutlinedButton(onClick = { warning.decision.complete(false) }) { Text("Cancel") }
                }
            }
        }
    }

    // 1.0.9: a disconnect does not bounce back to the scanner. It
    // pops up here, with Pair again to resume or Cancel to stop.
    if (showDisconnectDialog && disconnected) {
        Dialog(onDismissRequest = { /* 2.4.24: dismiss keeps dialog choices reachable */ }) {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(if (disconnectMessage != null) "Storage full" else "Connection lost", style = MaterialTheme.typography.titleMedium)
                        IconButton(onClick = { showDisconnectDialog = false }) {
                            Icon(Icons.Filled.Close, contentDescription = "Close")
                        }
                    }
                    Text(
                        disconnectMessage
                            ?: "The sender disconnected. Pair again to retry the same connection, scan the sender's new QR to resume from where it stopped, or cancel to go back.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Button(onClick = {
                        showDisconnectDialog = false
                        descriptor?.let { downloadAndImport(it, resume = true) }
                    }) { Text("Pair again") }
                    Button(onClick = {
                        showDisconnectDialog = false
                        disconnected = false
                        resumeWithNewQr = true
                        resumeSession = descriptor?.session
                        joiner.release()
                        p2pClient.release()
                        phase = ReceivePhase.SCANNING
                        descriptor = null
                    }) { Text("Scan new QR") }
                    OutlinedButton(onClick = {
                        showDisconnectDialog = false
                        disconnected = false
                        downloadCancelled.set(true)
                        TransferClient.cancelActive()
                        // 2.3.55: join before reopening scanner.
                        val job = state.downloadJob
                        scope.launch {
                            job?.cancel()
                            job?.join()
                            TransferService.stop(context)
                            completedIndices.clear()
                            joiner.release()
                            p2pClient.release()
                            phase = ReceivePhase.SCANNING
                            descriptor = null
                        }
                    }) { Text("Cancel") }
                }
            }
        }
    }

    // 1.0.30: change where received files are saved. The folder is
    // a name under Downloads (e.g. "Bridge") or a full path (e.g. a
    // folder under Documents picked with Browse). Saving persists
    // it, so it is the default for the next transfer. An empty
    // folder goes back to the default, Downloads/Bridge.
    // 2.2.17: the location dialog is shared with the Settings
    // page (ReceiveLocationDialog); saving refreshes the
    // displayed path here.
    if (showLocationDialog) {
        ReceiveLocationDialog(
            onDismiss = { showLocationDialog = false },
            onSaved = { receiveLocation = ReceiveLocation.displayPath(context) }
        )
    }
}

// Shared QR scanner view, used by the Receive screen.
@Composable
fun QrScannerView(
    onCode: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    // 2.2.40: back to bundled ML Kit. The 2.2.39 unbundled model
    // never detected on the Tab A (the Play Services model
    // download never landed, so ML Kit returned nothing and the
    // Receive page lagged and crashed). Bundled costs ~20MB but
    // the model is in the APK and always works, on any device.
    val mlKitScanner = remember {
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                .build()
        )
    }
    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val lastDelivered = remember { object { @Volatile var value: String? = null } }

    val scanExecutor = remember { java.util.concurrent.Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) {
        onDispose {
            cameraProvider?.unbindAll()
            mlKitScanner.close()
            scanExecutor.shutdown()
        }
    }

    AndroidView(
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply {
                // 2.2.11: COMPATIBLE (TextureView) so the preview
                // scrolls with the page. The default PERFORMANCE
                // (SurfaceView) has a separate surface that the
                // window manager positions, so while the page
                // scrolls the preview stretches and only snaps back
                // when the scroll stops.
                implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            }
            val executor = scanExecutor
            val providerFuture = ProcessCameraProvider.getInstance(ctx)
            providerFuture.addListener({
                val provider = providerFuture.get()
                cameraProvider = provider
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(executor) { imageProxy ->
                    val mediaImage = imageProxy.image
                    if (mediaImage == null) {
                        imageProxy.close()
                        return@setAnalyzer
                    }
                    val image = InputImage.fromMediaImage(
                        mediaImage, imageProxy.imageInfo.rotationDegrees
                    )
                    mlKitScanner.process(image)
                        .addOnSuccessListener { barcodes ->
                            val raw = barcodes.firstOrNull()?.rawValue
                            if (raw != null && raw != lastDelivered.value) {
                                lastDelivered.value = raw
                                onCode(raw)
                            }
                        }
                        .addOnCompleteListener { imageProxy.close() }
                        .addOnFailureListener { imageProxy.close() }
                }
                try {
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis
                    )
                } catch (e: Exception) {
                }
            }, ContextCompat.getMainExecutor(ctx))
            previewView
        },
        modifier = modifier
    )
}

// One gate row in the "Before you scan" section: a Material icon
// in a circle, the gate name and state, and the fix action when it
// is not OK (a check mark when it is). Every icon uses the same
// tint so no gate looks different from the others.
@Composable
private fun GateRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    ok: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            Modifier.size(40.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (ok) {
            Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        } else {
            TextButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}
