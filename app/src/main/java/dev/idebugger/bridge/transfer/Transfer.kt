package dev.idebugger.bridge.transfer

import net.jpountz.xxhash.XXHashFactory

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Network
import dev.idebugger.bridge.model.SelectedFile
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

// ---- Descriptor / QR ----

@Serializable
data class TransferDescriptor(
    val v: Int = 1,
    val session: String,
    val host: String,
    val port: Int,
    val token: String,
    val expiresAt: Long,
    val mode: String = DirectMode.SAME_WIFI.wire,
    val ssid: String? = null,
    val hotspotPass: String? = null,
    val fileCount: Int = 0,
    val totalBytes: Long = 0L,
    // 1.0.23: the sender's device name, for the per-person folder
    // on the receiver. Optional: old QR codes have no field, and
    // the receiver falls back to the flat Downloads/Bridge folder.
    val senderName: String? = null,
    // 2.1.0: addresses the sender reported over Bluetooth. Runtime
    // only, never in a QR (@Transient), so old QR codes still parse
    // and QR payloads do not grow. The receiver tries these first.
    @Transient val extraHosts: List<String> = emptyList(),
    // 2.2.6: the sender's P2P device address (its Wi-Fi Direct MAC),
    // so the receiver can join the group as a real P2P client. In
    // the QR, because the receiver needs it before it joins. Null
    // for hotspot and same-Wi-Fi, and for old QR codes, which keep
    // the legacy specifier join.
    val p2pDeviceAddress: String? = null,
    // 2.2.50: the group's live operating frequency in MHz, so the
    // receiver's credential join scans one frequency instead of all
    // of them (setGroupOperatingFrequency). 0 = unknown (old QRs),
    // and the receiver then scans all frequencies.
    val frequencyMHz: Int = 0,
    // 2.2.14: how many leading files the receiver has already
    // acked. Files download in order, so the done set is always a
    // prefix (0, 1, 2, …), and a single count carries it — not a
    // list, which would bloat the QR. The sender is the authority
    // on what landed, so a "Pair again" QR rebuilt from the server
    // tells the receiver exactly where to resume, even if the
    // receiver app was closed and reopened. Old QR codes have no
    // field, so this defaults to 0 (start from the beginning).
    val doneCount: Int = 0,
    // 2.3.43: protocol v2 session key (base64, 32 bytes). In the
    // QR and the confirmed Bluetooth hello only; never sent over
    // the network. Empty = old sender, legacy plain protocol.
    val key: String = ""
) {
    fun toQrPayload(): String = Json.encodeToString(this)
    val isDirect: Boolean get() = DirectMode.fromWire(mode) != DirectMode.SAME_WIFI
    companion object {
        fun fromQrPayload(payload: String): TransferDescriptor? = try {
            // 2.3.43: hostile QR: bound size and field sanity
            // before anything trusts the values.
            if (payload.length > 8192) throw IllegalArgumentException("payload too large")
            val d = Json { ignoreUnknownKeys = true }.decodeFromString<TransferDescriptor>(payload)
            if (d.v != 1 || d.session.isBlank() ||
                !d.host.matches(Regex("[A-Za-z0-9.-]{1,253}")) || d.port !in 1..65535 ||
                d.token.isBlank() || d.fileCount < 0 || d.totalBytes < 0 ||
                d.doneCount < 0 || (d.key.isNotEmpty() && BridgeCrypto.keyBytes(d.key) == null) ||
                (d.isDirect && d.ssid.isNullOrBlank())
            ) null else d.copy(
                senderName = d.senderName
                    ?.let { BluetoothHandshake.stripIdentity(it) }
                    ?.takeIf { it.isNotBlank() }
            )
        } catch (e: Exception) {
            null
        }
    }
}

object QrCode {
    fun render(payload: String, sizePx: Int = 512): Bitmap {
        val hints = mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8")
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        for (y in 0 until sizePx) for (x in 0 until sizePx) {
            bitmap.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
        }
        return bitmap
    }
}

// 2.2.14: the length of the contiguous 0..k-1 prefix of a set of
// acked file indices. Files download in order, so the done set is
// a prefix; a single count carries it in the QR instead of a list.
// The prefix is the safe count: it never claims a file is done
// when an earlier one is not, even if an ack arrived out of order.
fun ackedPrefixCount(acked: Set<Int>): Int {
    var k = 0
    while (k in acked) k++
    return k
}

// ---- Manifest: one entry per file, sent as-is, no zip ----

@Serializable
data class ManifestEntry(val path: String, val size: Long, val xxhash: String)

// 1.0.9: acked lists the files the receiver already confirmed it
// has, hash-verified, so a reconnect resumes instead of restarting.
@Serializable
data class PackageManifest(val files: List<ManifestEntry>, val acked: List<Int> = emptyList())

// 2.3.0: the copy buffer for streaming a file, and the socket
// buffer hint. Was 8 KB; at that size every 8 KB is a separate
// read, write and hash update, and a small file never gets past
// TCP slow start before it is over. 256 KB cuts the per-chunk
// overhead and lets TCP ramp up properly.
// 2.3.3: this is ONLY for the network. File hashing uses
// HASH_BUFFER_SIZE below. On a low-end phone the 256 KB buffer
// made the pre-send file check slower, not faster: every hash
// update pins the whole array for JNI, which stalls the GC,
// and the big allocation itself pressures a small heap. The
// G20 checked files 2-3x slower than SHA-256's 8 KB buffer
// even though xxHash is the faster algorithm — the buffer,
// not the hash, was the cost.
const val IO_BUFFER_SIZE = 256 * 1024

// 2.3.3: buffer for file hashing only (pre-send check, the
// receive-destination hash, xxhashFile). 32 KB is small enough
// to keep the JNI pin and the allocation cheap on a low-end
// phone, and large enough that the read syscalls don't dominate.
// The network streaming above keeps its 256 KB.
const val HASH_BUFFER_SIZE = 32 * 1024

// 2.3.1: xxHash64, not SHA-256. The hash only guards against
// corruption on a trusted local link, it is not a signature, and
// SHA-256 in software on a low-end chip is the bottleneck that
// throttles the download — the hash runs on the same thread as
// the read, so the network waits for it. xxHash64 is roughly
// 10x faster and the transfer stops being CPU-bound. The value
// is the 64-bit hash as 16 lowercase hex chars.
//
// Native, not pure Kotlin: the native implementation is what
// makes xxHash fast. The factory tries the native instance
// first — its .so is packaged in jniLibs for arm64 and x86_64 —
// and falls back to the pure-Java instance on devices with no
// native library (32-bit ARM has none in this library). The R8
// keep rules for the library are what make this work at all:
// the factory loads its implementations by string name, and
// without the keep rules R8 renames them and the first hash
// crashes the app, which is what 2.3.0 did.
// 2.3.4: which xxHash implementation is actually running, for
// Settings. Native means the .so loaded. Java means the native
// load failed and we fell back, which is slower than the chip's
// hardware SHA-256 and explains a slow file check. Shown in
// Settings so it is visible on the device instead of buried
// in a log. Native is probed first so the answer matches what
// the lazy factory above would pick.
fun xxHashImplementation(): String {
    return try {
        XXHashFactory.nativeInstance()
        "Native"
    } catch (_: Throwable) {
        try {
            val java = XXHashFactory.fastestJavaInstance()
            if (java.javaClass.simpleName.contains("Unsafe")) "Java (Unsafe)" else "Java (Safe)"
        } catch (_: Throwable) {
            "Java (Safe)"
        }
    }
}

val xxHashFactory: XXHashFactory by lazy {
    try {
        XXHashFactory.nativeInstance()
    } catch (_: Throwable) {
        XXHashFactory.fastestJavaInstance()
    }
}

fun xxhashFile(file: File): String {
    // 2.3.5: one JNI call when the file fits in memory. The
    // streaming hash crossed JNI once per chunk, and on a
    // low-end phone that JNI + array-pin overhead made the
    // check slower than hardware SHA-256 even though xxHash
    // itself is faster. 138 files / 250 MB took 30s streaming
    // vs 10-20s on SHA-256, with Native confirmed loading.
    // One call per file instead of one per chunk.
    val size = file.length()
    if (size in 1..(16 * 1024 * 1024)) {
        val bytes = file.readBytes()
        return "%016x".format(xxHashFactory.hash64().hash(bytes, 0, bytes.size, 0))
    }
    val hash = xxHashFactory.newStreamingHash64(0)
    FileInputStream(file).use { input ->
        val buf = ByteArray(HASH_BUFFER_SIZE)
        var n: Int
        while (input.read(buf).also { n = it } != -1) hash.update(buf, 0, n)
    }
    return "%016x".format(hash.value)
}

fun xxhashBytes(bytes: ByteArray): String =
    "%016x".format(xxHashFactory.hash64().hash(bytes, 0, bytes.size, 0))

// 2.3.5: hash an input stream with one JNI call when the
// content fits in memory. Same reason as xxhashFile above:
// one call per file instead of one per chunk.
fun xxhashInputStream(input: java.io.InputStream, size: Long): String {
    if (size in 1..(16 * 1024 * 1024)) {
        val bytes = input.readBytes()
        return "%016x".format(xxHashFactory.hash64().hash(bytes, 0, bytes.size, 0))
    }
    val hash = xxHashFactory.newStreamingHash64(0)
    val buf = ByteArray(HASH_BUFFER_SIZE)
    var n: Int
    while (input.read(buf).also { n = it } != -1) {
        hash.update(buf, 0, n)
    }
    return "%016x".format(hash.value)
}

fun xxhashStream(input: java.io.InputStream, output: java.io.OutputStream): String {
    val hash = xxHashFactory.newStreamingHash64(0)
    val buf = ByteArray(HASH_BUFFER_SIZE)
    var n: Int
    while (input.read(buf).also { n = it } != -1) {
        hash.update(buf, 0, n)
        output.write(buf, 0, n)
    }
    return "%016x".format(hash.value)
}

data class ImportResult(
    val imported: List<String>,
    val failed: List<String>,
    val totalBytes: Long
)

/** Zip-slip guard: a manifest path must stay inside [destDir]. */
fun isPathInside(destDir: File, path: String): Boolean {
    val out = File(destDir, path).canonicalFile
    return out.path.startsWith(destDir.canonicalFile.path)
}

/**
 * 1.0.23: make a device name safe to use as a folder name. Illegal
 * filename characters and control characters become "_", ".." and "."
 * (which would escape the folder) become "Unknown device", and the
 * result is capped at 64 characters so a long device name cannot
 * make an over-long path.
 */
fun sanitizeFolderName(name: String): String {
    val cleaned = name
        .map { c ->
            // 2.3.45: strip bidi override/isolate controls
            // (filename spoofing) alongside separators.
            if (c.code < 0x20 || c.code in 0x202A..0x202E || c.code in 0x2066..0x2069 ||
                c.code in setOf(0x200B, 0x200E, 0x200F, 0x2060, 0xFEFF, 0x00AD, 0x180E) ||
                c in "/\\:*?\"<>|"
            ) '_' else c
        }
        .joinToString("")
        .trim()
        .replace(Regex(" +"), " ")
        .take(64)
        .trim()
    return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "Unknown device" else cleaned
}

/** 2.4.22: filename sanitizer: like folder, but 255 cap and
 * extension preserved (shared-in long names kept whole). */
fun sanitizeFileName(name: String): String {
    val cleaned = name.map { c ->
        if (c.code < 0x20 || c.code in 0x202A..0x202E || c.code in 0x2066..0x2069 ||
            c.code in setOf(0x200B, 0x200E, 0x200F, 0x2060, 0xFEFF, 0x00AD, 0x180E) ||
            c in "/\\:*?\"<>|"
        ) '_' else c
    }.joinToString("").trim()
    if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return "Unknown device"
    // 2.4.24: 255 is a BYTE limit (ext4/SAF), not chars.
    if (cleaned.toByteArray(Charsets.UTF_8).size <= 255) return cleaned
    val dot = cleaned.lastIndexOf('.')
    val ext = if (dot > 0 && cleaned.length - dot <= 16) cleaned.substring(dot) else ""
    val budget = 255 - ext.toByteArray(Charsets.UTF_8).size
    val base = cleaned.removeSuffix(ext)
    // 2.4.25: grapheme-safe: never split surrogate/ZWNJ/combining.
    val it = java.text.BreakIterator.getCharacterInstance()
    it.setText(base)
    var end = 0; var next = it.next()
    while (next != java.text.BreakIterator.DONE) {
        if (base.substring(0, next).toByteArray(Charsets.UTF_8).size > budget) break
        end = next; next = it.next()
    }
    return base.substring(0, end).trim().trimEnd('\u200C', '\u200D') + ext
}

/**
 * 1.0.23: this device's name for the QR payload. The user-set device
 * name on Android 12+, otherwise the model name (e.g. SM-T295).
 * Sanitized, so it is always safe as a folder name.
 */
fun senderDeviceName(context: android.content.Context): String {
    val named = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
        try {
            android.provider.Settings.Global.getString(
                context.contentResolver, android.provider.Settings.Global.DEVICE_NAME
            )
        } catch (_: Exception) {
            null
        }
    } else {
        null
    }
    return sanitizeFolderName(named?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL)
}

/**
 * 1.0.24: live transfer speed, averaged over a short sliding window
 * so it does not jump with every chunk. Feed it (now, bytes) as the
 * transfer progresses; bytesPerSecond is 0 until two samples exist.
 * 2.3.38: synchronized. Up to 3 downloads report progress from
 * their own threads, and at 100% the once-a-second throttle is
 * bypassed, so several files finishing together all called add()
 * at the same moment on a plain ArrayDeque. Concurrent addLast /
 * removeFirst corrupts the deque's internal array and throws —
 * the receiver force-stopped right at 100% when multiple files
 * landed while new ones ramped up. The sender shares this class
 * and had the same exposure.
 */
class SpeedMeter {
    private val samples = ArrayDeque<Pair<Long, Long>>()
    @Synchronized
    fun add(nowMs: Long, bytes: Long) {
        samples.addLast(nowMs to bytes)
        while (samples.size > 1 && nowMs - samples.first().first > 3000) samples.removeFirst()
    }

    @Synchronized
    fun bytesPerSecond(nowMs: Long): Double {
        if (samples.size < 2) return 0.0
        val (t0, b0) = samples.first()
        val (t1, b1) = samples.last()
        val dt = (t1 - t0) / 1000.0
        return if (dt > 0) (b1 - b0) / dt else 0.0
    }

    @Synchronized
    fun reset() = samples.clear()
}

/** 1.0.24: the destination for a received file, with dedup. */
fun uniqueDestination(dest: File, relativePath: String): File {
    val base = File(dest, relativePath).canonicalFile
    if (!base.exists()) return base
    val parent = base.parentFile ?: dest
    val name = base.name
    val dot = name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    var n = 1
    while (true) {
        val candidate = File(parent, "$stem ($n)$ext")
        if (!candidate.exists()) return candidate
        n++
    }
}

// ---- Temporary local server, ShareIt style, streaming, no zip ----
//
// 1.0.3: files are sent as-is over the tunnel, not archived first.
// The old zip design meant archive, transfer, unarchive, a second
// copy on disk, and a black freeze while the zip was built. Now the
// sender serves a manifest (name, size, xxHash64 per file) and then
// each file on demand, straight from where it lives. The receiver
// downloads file by file to its final folder, checks each hash as
// it lands, and a bad file is just re-downloaded, not a whole zip.

class TransferServer(
    private val files: List<SelectedFile>,
    private val openFile: (SelectedFile) -> java.io.InputStream,
    private val sessionId: String,
    private val token: String,
    private val expiresAtMs: Long,
    private val fileCount: Int,
    private val totalBytes: Long,
    private val sessionKey: ByteArray? = null
) {
    private val seenNonces = mutableSetOf<String>()
    // 1.0.9: DISCONNECTED means the receiver dropped mid-transfer.
    // The session stays alive so it can pair again and resume.
    enum class State { WAITING, DOWNLOADING, PAUSED, DISCONNECTED, COMPLETED, FAILED, EXPIRED, CANCELLED }

    private val _state = MutableStateFlow(State.WAITING)
    val state: StateFlow<State> = _state.asStateFlow()
    private val _sentBytes = MutableStateFlow(0L)
    val sentBytes: StateFlow<Long> = _sentBytes.asStateFlow()
    // 1.0.9: per-file progress for the sender's transfer screen, and
    // the set of files the receiver confirmed it has.
    private val _currentIndex = MutableStateFlow(-1)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()
    private val _currentSent = MutableStateFlow(0L)
    val currentSent: StateFlow<Long> = _currentSent.asStateFlow()
    private val ackedIndices = Collections.synchronizedSet(mutableSetOf<Int>())
    // 1.0.22: the files the receiver confirmed, as a flow, so the
    // Send screen can list what has landed, like the Receive
    // screen lists what arrived.
    private val _ackedIndices = MutableStateFlow<Set<Int>>(emptySet())
    val ackedIndicesFlow: StateFlow<Set<Int>> = _ackedIndices.asStateFlow()
    // 2.2.60: the receiver is fully done — every file verified
    // AND finalised (renamed, imported). It says so with /done.
    // Until then the sender must not close the connection, even
    // when every file is acked, or the receiver is left stuck
    // at 100% mid-finalise. False until /done arrives.
    private val _receiverDone = MutableStateFlow(false)
    val receiverDone: StateFlow<Boolean> = _receiverDone.asStateFlow()
    // 2.2.14: how many leading files the receiver has acked, for
    // the doneCount in a "Pair again" QR. The server is the
    // authority on what landed.
    fun doneCount(): Int = synchronized(ackedIndices) { ackedPrefixCount(ackedIndices) }
    // 2.2.54: bytes sent per file index, as a flow, so the Send
    // screen can show one card per file currently downloading
    // (up to 3 at a time for small files), each with its own
    // progress bar. Only indices with bytes in flight are in the
    // map; a finished file is removed when its stream closes.
    private val _sentByIndexFlow = MutableStateFlow<Map<Int, Long>>(emptyMap())
    val sentByIndexFlow: StateFlow<Map<Int, Long>> = _sentByIndexFlow.asStateFlow()
    // 2.3.10: one lock for both progress maps. Up to 3 /file
    // handler threads plus the /ack and /done handlers all touch
    // them, and they were plain maps — a race could drop a file
    // from the sender's per-file cards while the receiver still
    // showed it in its 3-file window.
    private val progressLock = Any()
    private val sentByIndex = mutableMapOf<Int, Long>()
    // 2.2.64: bytes of files whose stream already closed, kept
    // apart from sentByIndex (which only holds files still in
    // flight, for the per-file cards). The overall sent count is
    // completed + in-flight. Before this, a finished file was
    // dropped from the map, so the overall bar only counted the
    // file still streaming and fell back to 0% on the last file.
    private val completedBytesByIndex = mutableMapOf<Int, Long>()
    private fun totalSentBytes(): Long = synchronized(progressLock) {
        completedBytesByIndex.values.sum() + sentByIndex.values.sum()
    }
    // 2.2.54: the file streams currently in flight. Was a single
    // socket; parallel downloads run up to 3 at once, so it is a
    // set now. The stall watchdog closes every client in it when
    // no chunk has arrived for 30s.
    private val activeFileClients = Collections.synchronizedSet(mutableSetOf<Socket>())
    // 2.3.44: bounded client threads; a connection flood cannot
    // spawn unbounded threads (slow-loris).
    private val clientPermits = java.util.concurrent.Semaphore(16)
    private val activeFileIndices = Collections.synchronizedSet(mutableSetOf<Int>())
    private var serverSocket: ServerSocket? = null
    private var thread: Thread? = null
    private val stopped = AtomicBoolean(false)
    var port: Int = 0
        private set
    // Timer pause: while a download is running, expiry must not cut it off.
    @Volatile private var downloading = false
    @Volatile private var expiresAtMsMutable = expiresAtMs

    // 1.0.23: the sender's device name, carried in the QR so the
    // receiver can file the transfer under Downloads/Bridge/<name>.
    var senderName: String? = null

    val descriptor: TransferDescriptor
        get() = TransferDescriptor(
            session = sessionId, host = localIpv4Address() ?: "0.0.0.0",
            port = port, token = token, expiresAt = expiresAtMs,
            fileCount = fileCount, totalBytes = totalBytes,
            senderName = senderName, doneCount = doneCount(),
            key = sessionKey?.let {
                java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(it)
            } ?: ""
        )

    fun descriptorFor(info: DirectNetworkInfo): TransferDescriptor = TransferDescriptor(
        session = sessionId, host = info.hostIp, port = port, token = token,
        expiresAt = expiresAtMs, mode = info.mode.wire, ssid = info.ssid,
        hotspotPass = info.passphrase, fileCount = fileCount, totalBytes = totalBytes,
        senderName = senderName, p2pDeviceAddress = info.p2pDeviceAddress,
        frequencyMHz = info.frequencyMHz, doneCount = doneCount(),
        key = sessionKey?.let {
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(it)
        } ?: ""
    )

    // 1.0.15: stall watchdog. A file stream that stops moving bytes
    // for 30s is a dead connection, not a slow one: a live receiver
    // always drains the socket, even slowly. Closing that client
    // makes the stuck write fail fast, so the sender learns about
    // the drop in seconds instead of minutes. Only applies while a
    // file is actually streaming, so the hash/copy gap between files
    // (the receiver is busy, not gone) never trips it.
    @Volatile private var lastChunkMs = 0L
    // 1.0.16: the host of the descriptor the sender actually showed,
    // and the last time any request or chunk arrived. If the shown
    // host leaves this phone's interfaces, the network the receiver
    // was told to join is gone, for example the phone joined a Wi-Fi
    // network and the hotspot was torn down. And if nothing arrives
    // for 30s while a transfer is in progress, the receiver is gone
    // even though the network is fine. Both raise DISCONNECTED so
    // the sender is prompted to show a new QR, instead of waiting
    // forever for a request that can never arrive.
    // 2.2.0: was 90s. The receiver now pings every 10s (keep-alive,
    // Quick Share), so 30s of silence is three missed pings and the
    // receiver is genuinely gone, not just copying a big file — the
    // ping runs on its own coroutine, so it keeps arriving during a
    // copy. A late request still flips the state back to DOWNLOADING,
    // so a slow receiver only gets a popup, not a lost transfer.
    // 2.3.42: the receiver paused the transfer (manual pause, or
    // it is making room). Paused is a state, not silence: the
    // server stays up, the watchdogs stand down, and expiry keeps
    // sliding while the receiver's keep-alive says paused.
    @Volatile private var receiverPaused = false
    @Volatile var shownHost: String? = null
    @Volatile private var lastActivityMs = 0L

    fun start() {
        val socket = ServerSocket(0)
        serverSocket = socket
        port = socket.localPort
        socket.soTimeout = 1000
        lastActivityMs = System.currentTimeMillis()
        thread = Thread({
            while (!stopped.get()) {
                if (!downloading && !receiverPaused && System.currentTimeMillis() > expiresAtMsMutable) {
                    _state.value = State.EXPIRED
                    stop()
                    break
                }
                // 1.0.15: stall watchdog, see the fields above.
                // 1.0.16: plus the network-death check and the
                // silence watchdog. A file that just finished leaves
                // no active stream, so the 30s stream watchdog
                // cannot see the drop; these two can.
                if (_state.value == State.DOWNLOADING && !receiverPaused) {
                    val now = System.currentTimeMillis()
                    // 2.2.54: close every in-flight file stream when
                    // no chunk has arrived for 30s. A single stalled
                    // stream no longer stands for the whole transfer.
                    // toList() iterates the synchronized set, so
                    // snapshot it under the lock — a file starting
                    // or finishing on another thread would otherwise
                    // throw ConcurrentModificationException here and
                    // kill the server thread mid-transfer.
                    val stalled = synchronized(activeFileClients) { activeFileClients.toList() }
                    if (stalled.isNotEmpty() && now - lastChunkMs > 30_000) {
                        stalled.forEach { try { it.close() } catch (_: IOException) { } }
                    } else if (stalled.isEmpty()) {
                        val host = shownHost
                        val addrs = DirectNetworkHelper.interfaceAddresses()
                        if (host != null && host != "0.0.0.0" && addrs.isNotEmpty() && host !in addrs) {
                            // The network we advertised is gone.
                            _state.value = State.DISCONNECTED
                        } else if (now - lastActivityMs > 30_000) {
                            // Nothing arrived for 30s: the receiver
                            // is gone. The receiver pings every 10s,
                            // so this is three missed pings.
                            _state.value = State.DISCONNECTED
                        }
                    }
                }
                val client: Socket = try {
                    socket.accept()
                } catch (e: SocketTimeoutException) {
                    continue
                } catch (e: IOException) {
                    break
                }
                // 1.0.15: each client on its own thread. Before this
                // the accept loop handled clients one by one, so a
                // file stream wedged on a dead connection blocked the
                // receiver's reconnect (its manifest fetch got no
                // answer) for the whole 1-2 minutes the write took
                // to fail. Now a reconnect is answered at once.
                if (!clientPermits.tryAcquire()) {
                    try { client.close() } catch (_: IOException) { }
                    continue
                }
                Thread({
                    try { handleClient(client) } finally { clientPermits.release() }
                }, "bridge-transfer-client").also {
                    it.isDaemon = true; it.start()
                }
                // 2.3.7: do NOT break out of the accept loop when
                // all files are acked. That used to close the
                // door on /done: the receiver sends /done after
                // the last ack, and a keep-alive ping arriving
                // in between made the loop exit, so /done arrived
                // at a server no longer accepting and hung until
                // it timed out. The sender never learned the
                // receiver finished, and "Send more files" warned
                // forever. The loop now runs until stop() is
                // called — /done stops it 500ms after answering,
                // and the 30s fallback stops it if /done never
                // comes.
            }
        }, "bridge-transfer-server").also { it.isDaemon = true; it.start() }
    }

    private fun setReceiverPaused(paused: Boolean) {
        receiverPaused = paused
        if (paused) {
            if (_state.value == State.DOWNLOADING) _state.value = State.PAUSED
            expiresAtMsMutable = minOf(System.currentTimeMillis() + 10 * 60 * 1000, expiresAtMs + 2 * 60 * 60 * 1000)
        } else {
            lastChunkMs = System.currentTimeMillis()
            lastActivityMs = lastChunkMs
            expiresAtMsMutable = minOf(System.currentTimeMillis() + 10 * 60 * 1000, expiresAtMs + 2 * 60 * 60 * 1000)
            if (_state.value == State.PAUSED) _state.value = State.DOWNLOADING
        }
    }

    private fun handleClient(client: Socket) {
        // 2.3.0: tune the socket for throughput. Nagle's delayed
        // ack stalls small writes, and the default kernel buffers
        // are small for a fast local link — a bigger buffer lets
        // TCP keep more data in flight instead of stalling between
        // round trips. Best effort: a socket that refuses a size
        // just keeps its default.
        try {
            client.tcpNoDelay = true
            client.sendBufferSize = IO_BUFFER_SIZE
            client.receiveBufferSize = IO_BUFFER_SIZE
        } catch (_: Exception) { }
        // 2.2.54: which file index this connection is serving, if
        // any — so the catch below can drop it from the per-file
        // progress when the stream breaks.
        var servingIndex: Int? = null
        try {
            client.soTimeout = 120_000
            val input = BufferedInputStream(client.getInputStream())
            val requestLine = readLine(input) ?: return
            lastActivityMs = System.currentTimeMillis()
            val headers = mutableMapOf<String, String>()
            var line: String?
            var headerCount = 0
            do {
                line = readLine(input)
                if (++headerCount > 32) return
                val colon = line?.indexOf(':') ?: -1
                if (line != null && colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            } while (line != null && line.isNotEmpty())
            val parts = requestLine.split(" ")
            if (parts.size < 2 || parts[0] != "GET") {
                writeResponse(client, 405, "Method Not Allowed", ByteArray(0)); return
            }
            val rawPath = parts[1]
            val path = rawPath.substringBefore("?")
            val query = rawPath.substringAfter("?", "")
            val params = query.split("&").mapNotNull {
                val kv = it.split("=", limit = 2)
                if (kv.size == 2) kv[0] to kv[1] else null
            }.toMap()
            // 2.3.43: /probe needs no credential in either
            // direction: the receiver sends a nonce, the sender
            // proves it holds the session key with an HMAC. The
            // sweep uses this instead of spraying the token at
            // every host on the subnet.
            if (path == "/probe") {
                val nonce = params["nonce"] ?: ""
                val key = sessionKey
                if (key == null || nonce.isEmpty() || nonce.length > 64) {
                    writeResponse(client, 404, "Not Found", ByteArray(0)); return
                }
                // 2.3.96: proof covers server time; client learns
                // clock offset so skewed phones still auth.
                val serverTs = System.currentTimeMillis() / 1000
                val proof = BridgeCrypto.hmacHex(
                    BridgeCrypto.subkey(key, "probe"), "probe:$nonce:$serverTs"
                ) + ":" + serverTs
                writeResponse(client, 200, "OK", proof.toByteArray(Charsets.UTF_8))
                return
            }
            // 2.3.43: v2 requests carry an HMAC auth header and
            // no token at all. Legacy token-in-URL is accepted
            // only from old receivers; a new receiver never puts
            // the token on the wire, so there is nothing to sniff.
            val authHeader = headers[BridgeCrypto.AUTH_HEADER.lowercase()]
            val v2 = sessionKey != null && authHeader != null
            // 2.3.46: no downgrade. A sender with a session key
            // accepts v2 HMAC only; the legacy token path exists
            // solely for senders created without a key.
            val authed = if (sessionKey != null) {
                v2 && BridgeCrypto.verifyAuth(sessionKey!!, rawPath, authHeader, seenNonces)
            } else {
                params["token"] == token
            }
            if (!authed) {
                writeResponse(client, 404, "Not Found", ByteArray(0)); return
            }
            if (!downloading && !receiverPaused && System.currentTimeMillis() > expiresAtMsMutable) {
                _state.value = State.EXPIRED
                writeResponse(client, 410, "Gone", ByteArray(0)); return
            }
            when (path) {
                "/manifest" -> {
                    // The receiver has connected and is starting
                    // the transfer. Move to DOWNLOADING now, so
                    // the sender shows the transfer page at once
                    // instead of sitting on the QR page until the
                    // first file actually streams. During dedup
                    // the receiver acks files without downloading
                    // them, so without this the sender never
                    // leaves WAITING until a real download starts.
                    // Also flips DISCONNECTED back: a receiver
                    // that pairs again after a drop fetches the
                    // manifest first, and that is the reconnect,
                    // so the sender leaves the lost-connection
                    // dialog behind instead of staying on it.
                    // Also flips COMPLETED back: a receiver that
                    // resumes after the sender already marked the
                    // transfer done (all files acked, but the
                    // receiver is still deduping or finalising)
                    // fetches the manifest to resume, and that
                    // means the transfer is not over — the 35s
                    // stop timer must not fire while it works.
                    if (_state.value == State.WAITING || _state.value == State.DISCONNECTED || _state.value == State.COMPLETED || _state.value == State.PAUSED) {
                        receiverPaused = false
                        _state.value = State.DOWNLOADING
                    }
                    val manifest = PackageManifest(
                        files.map {
                            ManifestEntry(it.relativePath, it.size, it.xxhash ?: "")
                        },
                        synchronized(ackedIndices) { ackedIndices.sorted() }
                    )
                    val plain = Json.encodeToString(manifest).toByteArray(Charsets.UTF_8)
                    val body = if (v2) BridgeCrypto.encrypt(sessionKey!!, plain, "s2r:manifest:$sessionId") else plain
                    writeResponse(client, 200, "OK", body, "application/json")
                }
                "/ack" -> {
                    val index = params["i"]?.toIntOrNull() ?: run {
                        writeResponse(client, 400, "Bad Request", ByteArray(0)); return
                    }
                    // 2.3.43: an out-of-range ack used to inflate
                    // the acked set until size >= files marked the
                    // transfer COMPLETED with nothing delivered.
                    if (index !in files.indices) {
                        writeResponse(client, 400, "Bad Request", ByteArray(0)); return
                    }
                    ackedIndices.add(index)
                    // The acked set is a synchronized set, so add is
                    // thread-safe, but toSet() iterates it — and two
                    // /ack requests can land at once with parallel
                    // downloads. Iterating while another thread adds
                    // throws ConcurrentModificationException, which
                    // kills the server thread and takes the whole
                    // sender app (and its server) down with it. That
                    // is the 55-61% crash on an 800-file transfer:
                    // after hundreds of acks, the race finally hits.
                    // Synchronize the snapshot like the /manifest
                    // handler already does.
                    _ackedIndices.value = synchronized(ackedIndices) { ackedIndices.toSet() }
                    // 2.3.10: the receiver confirmed this file, so
                    // its card can go away now and its bytes move
                    // to the completed count. A file the receiver
                    // deduped (never streamed) is not in the map,
                    // so it moves its full size instead — the
                    // receiver already has it, so it counts as
                    // done. Without this the sender sits at 0-1%
                    // while the receiver is at 51% after dedup,
                    // because the deduped bytes were never sent.
                    synchronized(progressLock) {
                        val streamed = sentByIndex.remove(index)
                        if (streamed != null) {
                            completedBytesByIndex[index] = streamed
                        } else {
                            files.getOrNull(index)?.let { completedBytesByIndex[index] = it.size }
                        }
                    }
                    _sentBytes.value = totalSentBytes()
                    _sentByIndexFlow.value = synchronized(progressLock) { sentByIndex.toMap() }
                    if (ackedIndices.size >= files.size && files.isNotEmpty()) {
                        _state.value = State.COMPLETED
                        downloading = false
                        // 2.2.60: do NOT stop yet. Every file is
                        // verified, but the receiver may still be
                        // finalising (rename, import). It sends
                        // /done when it is fully done, and only
                        // then is the connection safe to close.
                        // If it never sends /done (an old
                        // receiver), stop after 30s so the server
                        // does not stay up forever.
                        // 2.3.6: when that fallback fires, also mark
                        // the receiver done. All files are acked and
                        // we waited 30s, so the receiver has either
                        // finished or is gone, and starting a new
                        // share is safe. Without this, a single lost
                        // /done left "Send more files" warning
                        // forever about a receiver that already
                        // finished.
                        Thread {
                            Thread.sleep(30_000)
                            if (!_receiverDone.value) {
                                _receiverDone.value = true
                                stop()
                            }
                        }.apply { isDaemon = true }.start()
                    }
                    writeResponse(client, 200, "OK", ByteArray(0))
                }
                "/done" -> {
                    // 2.2.60: the receiver is fully done. Safe to
                    // close the connection now.
                    // 2.2.64: /done means every file landed, even if
                    // an ack was lost on the way. Mark them all acked
                    // and complete the transfer, so the sender does
                    // not sit waiting on a lost ack. (The receiver
                    // no longer re-acks everything at the end, so
                    // /done is the only guarantee the sender gets.)
                    _receiverDone.value = true
                    for (i in files.indices) ackedIndices.add(i)
                    // Same race as /ack above: toSet() iterates the
                    // synchronized set, so snapshot it under the lock.
                    _ackedIndices.value = synchronized(ackedIndices) { ackedIndices.toSet() }
                    // 2.3.10: a lost ack must not leave a file's
                    // card up, or its bytes out of the completed
                    // count. /done means every file landed, so
                    // move whatever is still in flight to
                    // completed and clear the cards.
                    synchronized(progressLock) {
                        for ((i, bytes) in sentByIndex) completedBytesByIndex[i] = bytes
                        sentByIndex.clear()
                    }
                    _sentBytes.value = totalSentBytes()
                    _sentByIndexFlow.value = synchronized(progressLock) { sentByIndex.toMap() }
                    if (files.isNotEmpty()) {
                        _state.value = State.COMPLETED
                        downloading = false
                    }
                    writeResponse(client, 200, "OK", ByteArray(0))
                    // Stop after the response has a moment to flush.
                    Thread {
                        Thread.sleep(500)
                        stop()
                    }.apply { isDaemon = true }.start()
                }
                "/file" -> {
                    val index = params["i"]?.toIntOrNull() ?: run {
                        writeResponse(client, 400, "Bad Request", ByteArray(0)); return
                    }
                    val item = files.getOrNull(index) ?: run {
                        writeResponse(client, 404, "Not Found", ByteArray(0)); return
                    }
                    // 2.3.44: one stream per index; a duplicate
                    // /file would double-count sent bytes.
                    if (!activeFileIndices.add(index)) {
                        writeResponse(client, 409, "Conflict", ByteArray(0)); return
                    }
                    servingIndex = index
                    receiverPaused = false
                    downloading = true
                    expiresAtMsMutable = minOf(System.currentTimeMillis() + 10 * 60 * 1000, expiresAtMs + 2 * 60 * 60 * 1000)
                    _state.value = State.DOWNLOADING
                    // 2.2.54: track this stream in the active set,
                    // and publish the per-file progress so the Send
                    // screen can show one card per active file.
                    activeFileClients.add(client)
                    lastChunkMs = System.currentTimeMillis()
                    // 2.3.44: within-file resume offset.
                    val offset = (params["off"]?.toLongOrNull() ?: 0L)
                        .coerceIn(0L, item.size)
                    // 2.3.43: v2 streams AES-GCM frames; no
                    // Content-Length, the receiver reads frames
                    // to end of stream and checks the hash.
                    val header = if (v2) {
                        "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                            "X-Bridge-Encrypted: 1\r\nConnection: close\r\n\r\n"
                    } else {
                        "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                            "Content-Length: ${item.size - offset}\r\nConnection: close\r\n\r\n"
                    }
                    client.getOutputStream().write(header.toByteArray(Charsets.UTF_8))
                    // 1.0.9: a resumed file is sent again from scratch,
                    // so this file's sent count resets first, or the
                    // overall bar would count its bytes twice. A
                    // re-send also drops its completed bytes, so the
                    // new stream replaces the old attempt, not adds
                    // to it.
                    _currentIndex.value = index
                    _currentSent.value = offset
                    synchronized(progressLock) {
                        sentByIndex[index] = offset
                        completedBytesByIndex.remove(index)
                    }
                    _sentBytes.value = totalSentBytes()
                    _sentByIndexFlow.value = synchronized(progressLock) { sentByIndex.toMap() }
                    val buf = ByteArray(IO_BUFFER_SIZE)
                    var frameCounter = 0L
                    openFile(item).use { fileIn ->
                        var toSkip = offset
                        while (toSkip > 0) {
                            val skipped = fileIn.skip(toSkip)
                            if (skipped <= 0) {
                                if (fileIn.read() == -1) break
                                toSkip--
                            } else toSkip -= skipped
                        }
                        var n: Int
                        while (fileIn.read(buf).also { n = it } != -1) {
                            if (v2) {
                                BridgeCrypto.writeFrame(client.getOutputStream(), sessionKey!!, buf, n, "s2r:f:$sessionId:$index:$offset:${frameCounter++}")
                            } else {
                                client.getOutputStream().write(buf, 0, n)
                            }
                            lastChunkMs = System.currentTimeMillis()
                            lastActivityMs = lastChunkMs
                            val soFar = synchronized(progressLock) {
                                val s = (sentByIndex[index] ?: 0L) + n
                                sentByIndex[index] = s
                                s
                            }
                            _currentSent.value = soFar
                            _sentBytes.value = totalSentBytes()
                            _sentByIndexFlow.value = synchronized(progressLock) { sentByIndex.toMap() }
                        }
                    }
                    client.getOutputStream().flush()
                    // 2.3.10: completion is ack-based now — the
                    // receiver confirms each file after its hash
                    // check and rename, via /ack. The file STAYS in
                    // the per-file map (its card stays, at 100%)
                    // until that ack lands. Dropping it here, at
                    // stream-close, made the sender show fewer
                    // cards than the receiver's 3-file window,
                    // which keeps its cards until the ack. Its
                    // bytes stay in the overall count through
                    // sentByIndex until the ack moves them.
                    _sentBytes.value = totalSentBytes()
                    _sentByIndexFlow.value = synchronized(progressLock) { sentByIndex.toMap() }
                }
                // 2.2.0: keep-alive (Quick Share). The receiver pings
                // every 10s while a transfer is running, so the sender
                // knows it is still there and the receiver knows the
                // sender still answers. lastActivityMs is already set
                // for every request above, so this just answers.
                "/ping" -> {
                    // 2.3.42: the keep-alive carries the pause
                    // state, so a lost /pause still lands within
                    // 10s and the session never expires mid-pause.
                    params["paused"]?.let { setReceiverPaused(it == "1") }
                    writeResponse(client, 200, "OK", "pong".toByteArray(Charsets.UTF_8))
                }
                "/pause" -> {
                    setReceiverPaused(params["state"] == "1")
                    writeResponse(client, 200, "OK", ByteArray(0))
                }
                else -> writeResponse(client, 404, "Not Found", ByteArray(0))
            }
        } catch (e: IOException) {
            // 1.0.9: a dropped connection mid-transfer is not a
            // failure, it is a pause. The session stays alive so the
            // receiver can pair again and resume.
            // 1.0.15: only a dropped FILE stream is a disconnect.
            // Clients now run on their own threads, so a failed
            // probe or manifest fetch must not clear the downloading
            // flag or the state while a file is still streaming.
            // 2.2.54: a single dropped stream is not a disconnect
            // any more — the receiver retries that file, and the
            // other streams keep going. Only when the last active
            // stream is gone does the transfer count as dropped.
            activeFileClients.remove(client)
            // A dropped stream's partial bytes do not count: the
            // file is re-sent from scratch, so they are dropped
            // here and never reach the completed count.
            servingIndex?.let { idx -> synchronized(progressLock) { sentByIndex.remove(idx) } }
            _sentBytes.value = totalSentBytes()
            _sentByIndexFlow.value = synchronized(progressLock) { sentByIndex.toMap() }
            if (activeFileClients.isEmpty()) {
                downloading = false
                if (_state.value == State.DOWNLOADING && !receiverPaused) {
                    _state.value = State.DISCONNECTED
                }
            }
        } finally {
            activeFileClients.remove(client)
            servingIndex?.let { activeFileIndices.remove(it) }
            try { client.close() } catch (_: IOException) { }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var c: Int
        while (input.read().also { c = it } != -1) {
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 4096) return null
        }
        return if (c == -1 && sb.isEmpty()) null else sb.toString()
    }

    private fun writeResponse(client: Socket, code: Int, message: String, body: ByteArray, contentType: String = "text/plain") {
        val header = "HTTP/1.1 $code $message\r\nContent-Type: $contentType\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        client.getOutputStream().write(header.toByteArray(Charsets.UTF_8))
        client.getOutputStream().write(body)
        client.getOutputStream().flush()
    }

    fun stop() {
        if (stopped.compareAndSet(false, true)) {
            try { serverSocket?.close() } catch (_: IOException) { }
            // 2.3.43: cancel actually stops transfers: close the
            // in-flight file streams too, not just the listener.
            val active = synchronized(activeFileClients) { activeFileClients.toList() }
            active.forEach { try { it.close() } catch (_: IOException) { } }
            downloading = false
            receiverPaused = false
            if (_state.value == State.WAITING || _state.value == State.DOWNLOADING ||
                _state.value == State.DISCONNECTED || _state.value == State.PAUSED
            ) {
                _state.value = State.CANCELLED
            }
        }
    }

    companion object {
        fun newSessionId(): String {
            val bytes = ByteArray(12)
            SecureRandom().nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
        fun newToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
        fun localIpv4Address(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { addr ->
                    addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress
                }?.hostAddress
        } catch (e: Exception) {
            null
        }
    }
}

object TransferClient {
    private fun java.io.InputStream.readUpTo(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < max) {
            val n = read(buf, 0, minOf(buf.size, max - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** 2.3.97: clock offset per session, never global. */
    private val clockOffsets = java.util.concurrent.ConcurrentHashMap<String, Long>()
    class DownloadException(message: String) : Exception(message)
    // 2.3.42: free space hit the headroom floor mid-file. Not a
    // connection problem: no retries, the .part is kept, and the
    // transfer stops with a storage error the user can act on.
    class StorageFullException(message: String) : Exception(message)

    // 1.0.21: the connection of the file being downloaded right now,
    // so Cancel can abort it at once instead of waiting for the read
    // timeout. Only one download runs at a time on the receiver.
    // 2.3.43: every in-flight connection, not one slot: up to 3
    // files download at once and Cancel must abort all of them.
    private val activeConnections =
        java.util.Collections.synchronizedSet(mutableSetOf<java.net.HttpURLConnection>())

    @Volatile
    private var activeConnection: java.net.HttpURLConnection? = null

    /** Abort the download in flight, if any. The blocked read throws
     * and the retry loop sees the cancel flag and stops. */
    fun cancelActive() {
        val all = synchronized(activeConnections) { activeConnections.toList() }
        all.forEach { try { it.disconnect() } catch (_: Exception) { } }
        try { activeConnection?.disconnect() } catch (_: Exception) { }
    }

    private fun get(
        descriptor: TransferDescriptor,
        path: String,
        connectTimeoutMs: Int = 5_000,
        network: Network? = null,
        ignoreExpiry: Boolean = false
    ): java.net.HttpURLConnection {
        // 2.3.42: ping/pause ignore the QR expiry. A long pause
        // outlives it by design; the sender slides its own expiry
        // while paused, and these calls are how it knows to.
        if (!ignoreExpiry && System.currentTimeMillis() > descriptor.expiresAt) {
            throw DownloadException("This transfer session has expired")
        }
        val url = java.net.URL("http://${descriptor.host}:${descriptor.port}$path")
        // 1.0.12: on a direct connection, open the connection ON the
        // joined network itself. Relying only on the process-wide bind
        // failed on Ilya's Android 11 receiver: every address on the
        // hotspot, and the whole subnet sweep, came back unreachable,
        // which means the packets never went through the hotspot at
        // all. Network.openConnection is the documented way to pin a
        // connection to a specifier network. Null (same-Wi-Fi mode)
        // keeps the old behaviour.
        val connection = if (network != null) {
            network.openConnection(url)
        } else {
            url.openConnection()
        } as java.net.HttpURLConnection
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = 120_000
        connection.requestMethod = "GET"
        // 2.3.43: v2 auth. The HMAC covers the path only; the
        // token never appears in the URL or anywhere on the wire.
        BridgeCrypto.keyBytes(descriptor.key)?.let { key ->
            connection.setRequestProperty(
                BridgeCrypto.AUTH_HEADER,
                BridgeCrypto.authHeader(key, path, clockOffsets[descriptor.session] ?: 0)
            )
        }
        return connection
    }

    /** 2.3.43: request path with the legacy token only when the
     * descriptor has no session key (old sender). */
    private fun authedPath(descriptor: TransferDescriptor, path: String): String =
        if (descriptor.key.isNotBlank()) path
        else path + (if ("?" in path) "&" else "?") + "token=${descriptor.token}"

    /** 2.3.43: identify the sender without sending any secret:
     * nonce out, HMAC proof back. True only for the real sender. */
    fun probeHost(descriptor: TransferDescriptor, connectTimeoutMs: Int = 700, network: Network? = null): Boolean {
        val key = BridgeCrypto.keyBytes(descriptor.key) ?: return false
        val nonce = BridgeCrypto.newKey().take(22)
        return try {
            val url = java.net.URL("http://${descriptor.host}:${descriptor.port}/probe?nonce=$nonce")
            val connection = (if (network != null) network.openConnection(url)
                else url.openConnection()) as java.net.HttpURLConnection
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = connectTimeoutMs
            try {
                if (connection.responseCode != 200) false else {
                    val body = connection.inputStream.readUpTo(256)
                        .toString(Charsets.UTF_8).trim()
                    val serverTs = body.substringAfterLast(':').toLongOrNull()
                    val ok = serverTs != null && body ==
                        BridgeCrypto.hmacHex(
                            BridgeCrypto.subkey(key, "probe"), "probe:$nonce:$serverTs"
                        ) + ":" + serverTs
                    if (ok && serverTs != null) {
                        if (clockOffsets.size >= 32) clockOffsets.clear()
                        clockOffsets[descriptor.session] =
                            serverTs - System.currentTimeMillis() / 1000
                    }
                    ok
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun downloadManifest(
        descriptor: TransferDescriptor,
        connectTimeoutMs: Int = 5_000,
        network: Network? = null,
        retryBudgetMs: Long = 0
    ): PackageManifest {
        // 2.2.52: the network may have only just joined and not be
        // usable yet — association done, DHCP still pending — so a
        // failed connect right after joining is not proof the sender
        // is gone. Retry inside the budget (the caller passes one
        // only for the sender's own address, never for sweep
        // probes), sleeping 1s between attempts, then throw the
        // last error. A server that answers with an HTTP error is
        // up, so that still fails at once, no retry.
        val deadline = System.currentTimeMillis() + retryBudgetMs
        var lastError: DownloadException? = null
        while (true) {
            val connection = get(descriptor, authedPath(descriptor, "/manifest"), connectTimeoutMs, network)
            try {
                val code = connection.responseCode
                if (code != 200) throw DownloadException("Transfer failed (HTTP $code)")
                val raw = connection.inputStream.readUpTo(16 * 1024 * 1024 + 1)
                if (raw.size > 16 * 1024 * 1024) throw DownloadException("Manifest too large")
                val key = BridgeCrypto.keyBytes(descriptor.key)
                val json = if (key != null) {
                    BridgeCrypto.decrypt(key, raw, "s2r:manifest:${descriptor.session}").toString(Charsets.UTF_8)
                } else raw.toString(Charsets.UTF_8)
                return Json { ignoreUnknownKeys = true }.decodeFromString<PackageManifest>(json)
            } catch (e: java.net.SocketTimeoutException) {
                lastError = DownloadException(
                    "Could not reach the sender at ${descriptor.host}. " +
                        "You are not on the same network as the sender, ask the sender to show a new QR."
                )
            } catch (e: java.net.ConnectException) {
                lastError = DownloadException(
                    "Could not connect to the sender at ${descriptor.host}. " +
                        "You are not on the same network as the sender, ask the sender to show a new QR."
                )
            } finally {
                connection.disconnect()
            }
            if (System.currentTimeMillis() >= deadline) throw lastError!!
            Thread.sleep(1000)
        }
    }

    /** Quiet probe for the subnet sweep: the manifest, or null when
     * this host is not the sender for this transfer. A wrong host
     * answers with a connection failure or an HTTP error, and the
     * token in the URL means another Bridge transfer's server also
     * refuses, so only the right sender ever returns a manifest. */
    fun probeManifest(
        descriptor: TransferDescriptor,
        connectTimeoutMs: Int = 700,
        network: Network? = null
    ): PackageManifest? {
        return try {
            downloadManifest(descriptor, connectTimeoutMs, network)
        } catch (_: Exception) {
            null
        }
    }

    /** Best-effort: tell the sender file [index] arrived and passed
     * its hash check. A lost ack is harmless, the receiver re-acks
     * everything it has when it reconnects to resume. */
    fun ack(descriptor: TransferDescriptor, index: Int, network: Network? = null) {
        try {
            val connection = get(descriptor, authedPath(descriptor, "/ack?i=$index"), network = network)
            try { connection.responseCode } catch (_: Exception) { } finally { connection.disconnect() }
        } catch (_: Exception) { }
    }

    /** 2.2.60: tell the sender the receiver is fully done — every
     * file verified AND finalised. Until the sender hears this it
     * keeps the connection open, so "Send more files" cannot kill
     * a receiver still finalising the last file at 100%.
     * Best-effort; a failure just means the sender falls back to
     * its 30s timeout.
     * 2.3.6: returns true only on HTTP 200, so the caller can
     * retry. A single lost /done used to leave the sender
     * warning forever. Never throws. */
    fun done(descriptor: TransferDescriptor, network: Network? = null): Boolean {
        return try {
            val connection = get(descriptor, authedPath(descriptor, "/done"), network = network)
            try { connection.responseCode == 200 } catch (_: Exception) { false } finally { connection.disconnect() }
        } catch (_: Exception) { false }
    }

    /** 2.2.0: keep-alive (Quick Share). A tiny GET the receiver
     * sends every 10s while a transfer is running, so both sides
     * know the other is still there. Returns true only on HTTP 200.
     * Never throws; a failure is just a missed ping. */
    fun ping(descriptor: TransferDescriptor, network: Network? = null, paused: Boolean = false): Boolean {
        return try {
            val connection = get(descriptor, authedPath(descriptor, "/ping?paused=${if (paused) 1 else 0}"), connectTimeoutMs = 5_000, network = network, ignoreExpiry = true)
            try { connection.responseCode == 200 } catch (_: Exception) { false } finally { connection.disconnect() }
        } catch (_: Exception) {
            false
        }
    }

    /** 2.3.42: tell the sender the receiver paused or resumed, so
     * it holds the session open instead of reading silence as a
     * disconnect. Best-effort: the keep-alive ping carries the
     * same state every 10s, and an old sender just 404s. */
    fun pause(descriptor: TransferDescriptor, paused: Boolean, network: Network? = null) {
        try {
            val connection = get(descriptor, authedPath(descriptor, "/pause?state=${if (paused) 1 else 0}"), connectTimeoutMs = 5_000, network = network, ignoreExpiry = true)
            try { connection.responseCode } catch (_: Exception) { } finally { connection.disconnect() }
        } catch (_: Exception) { }
    }

    /** Download one file, streaming it straight into [output] and
     * returning its xxHash64. The hash is computed from the bytes
     * as they arrive, so no re-read is needed to verify it. This
     * is how the receiver writes directly to its destination
     * (including an SD card tree) instead of downloading to a
     * temp file first and copying it over — one write, not two. */
    fun downloadFileToStream(
        descriptor: TransferDescriptor,
        index: Int,
        output: java.io.OutputStream,
        network: Network? = null,
        // 2.3.42: while this returns true the stream holds still:
        // no reads, the socket stays open, the sender's write
        // blocks in its buffers. Checked between chunks.
        pauseGate: () -> Boolean = { false },
        resumeOffset: Long = 0,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): String {
        return downloadToStream(descriptor, index, output, network, pauseGate, resumeOffset, onProgress)
    }

    private fun downloadToStream(
        descriptor: TransferDescriptor,
        index: Int,
        output: java.io.OutputStream,
        network: Network?,
        pauseGate: () -> Boolean,
        resumeOffset: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): String {
        val connection = get(
            descriptor,
            authedPath(descriptor, "/file?i=$index&off=$resumeOffset"),
            network = network
        )
        // 1.0.9: a dead connection must surface in ~30s, not 120s,
        // so the disconnect popup appears while it still matters.
        connection.readTimeout = 30_000
        activeConnection = connection
        activeConnections.add(connection)
        try {
            val code = connection.responseCode
            if (code != 200) throw DownloadException("Transfer failed (HTTP $code)")
            val encrypted = connection.getHeaderField("X-Bridge-Encrypted") == "1"
            val key = BridgeCrypto.keyBytes(descriptor.key)
            // 2.3.46: encryption is decided by the QR key, not
            // by an unauthenticated response header. A spoofed
            // plaintext stream is rejected, not accepted.
            if (key != null && !encrypted) throw DownloadException("Sender did not encrypt; refusing plaintext")
            if (encrypted && key == null) throw DownloadException("Encrypted stream without a session key")
            val total = (connection.contentLengthLong.takeIf { it > 0 } ?: 0L) + resumeOffset
            var downloaded = resumeOffset
            val hash = xxHashFactory.newStreamingHash64(0)
            val buf = ByteArray(IO_BUFFER_SIZE)
            var frameCounter = 0L
            connection.inputStream.use { input ->
                while (true) {
                    // 2.3.42: pause holds the stream between
                    // chunks. Cancel breaks the hold through
                    // cancelActive disconnecting, and the gate
                    // itself opens on cancel (caller-side).
                    while (pauseGate()) Thread.sleep(200)
                    val chunk: ByteArray
                    val n: Int
                    if (encrypted) {
                        // 2.3.43: AES-GCM frames; a spoofed or
                        // tampered stream fails the tag here.
                        val frame = BridgeCrypto.readFrame(input, key!!, "s2r:f:${descriptor.session}:$index:$resumeOffset:${frameCounter++}") ?: break
                        chunk = frame
                        n = frame.size
                    } else {
                        n = input.read(buf)
                        if (n == -1) break
                        chunk = buf
                    }
                    hash.update(chunk, 0, n)
                    output.write(chunk, 0, n)
                    downloaded += n
                    onProgress(downloaded, total)
                }
            }
            onProgress(downloaded, total)
            return "%016x".format(hash.value)
        } catch (e: java.net.SocketTimeoutException) {
            throw DownloadException(
                "Could not reach the sender at ${descriptor.host}. " +
                    "You are not on the same network as the sender, ask the sender to show a new QR."
            )
        } catch (e: java.net.ConnectException) {
            throw DownloadException(
                "Could not connect to the sender at ${descriptor.host}. " +
                    "You are not on the same network as the sender, ask the sender to show a new QR."
            )
        } finally {
            activeConnection = null
            activeConnections.remove(connection)
            connection.disconnect()
        }
    }
}
