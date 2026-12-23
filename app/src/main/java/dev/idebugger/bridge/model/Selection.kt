package dev.idebugger.bridge.model

import dev.idebugger.bridge.transfer.xxhashBytes


/**
 * One picked file, from a direct path (full file access) or a SAF Uri.
 * relativePath is the path inside the transfer package, so a folder
 * keeps its structure on the other phone.
 */
data class SelectedFile(
    val key: String,
    val name: String,
    val relativePath: String,
    val size: Long,
    val lastModified: Long = 0L,
    val uriString: String? = null,
    val filePath: String? = null,
    val xxhash: String? = null
) {
    /** Dedup key: same file picked twice, by path or by content identity. */
    val dedupKey: String
        get() = filePath ?: uriString ?: "$name:$size:$lastModified"
}

data class AddResult(
    val added: List<SelectedFile>,
    val duplicatesSkipped: Int
)

/** Add [incoming] to [current], deduplicating. Returns what was added. */
fun addWithDedup(current: List<SelectedFile>, incoming: List<SelectedFile>): AddResult {
    val seen = current.map { it.dedupKey }.toMutableSet()
    // Also dedup by name+size, so the same file picked via a different
    // route (file path once, SAF Uri once) is still caught.
    val seenNameSize = current.map { "${it.relativePath}:${it.size}" }.toMutableSet()
    val added = mutableListOf<SelectedFile>()
    var skipped = 0
    for (item in incoming) {
        val nameSize = "${item.relativePath}:${item.size}"
        if (item.dedupKey in seen || nameSize in seenNameSize) {
            skipped++
        } else {
            seen.add(item.dedupKey)
            seenNameSize.add(nameSize)
            added.add(item)
        }
    }
    return AddResult(added, skipped)
}

fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024 * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
}

/** 1.0.24: a transfer speed as "12.4 MB/s". */
fun formatSpeed(bytesPerSecond: Double): String =
    formatSize(bytesPerSecond.toLong()) + "/s"

/** 1.0.24: the time left as "about 3 min left", "" when unknown. */
fun formatEta(remainingBytes: Long, bytesPerSecond: Double): String {
    if (bytesPerSecond <= 0 || remainingBytes <= 0) return ""
    val seconds = (remainingBytes / bytesPerSecond).toLong()
    return when {
        seconds < 60 -> "about $seconds s left"
        seconds < 3600 -> "about ${seconds / 60} min left"
        else -> "about ${seconds / 3600} h ${seconds % 3600 / 60} min left"
    }
}

/**
 * 1.0.24: the one speed line under the overall progress bar:
 * "12.4 MB/s • about 3 min left", just the speed while the ETA is
 * unknown, "" when nothing is moving yet.
 */
fun formatSpeedLine(sent: Long, total: Long, bytesPerSecond: Double): String {
    if (bytesPerSecond <= 0) return ""
    val eta = formatEta(total - sent, bytesPerSecond)
    return if (eta.isEmpty()) formatSpeed(bytesPerSecond) else "${formatSpeed(bytesPerSecond)} • $eta"
}

/**
 * 1.0.28: shorten a long file name or path in the middle, keeping
 * the start and the end visible. A long name must never push a
 * row's trailing button off the screen: "ajhdskjahds...skjashd.pdf"
 * and "Transfer/Bruh/Photos/.../To/like.pdf" stay readable and the
 * row keeps its shape. Short names come back untouched.
 */
fun truncateMiddle(text: String, maxLength: Int = 42): String {
    if (text.length <= maxLength) return text
    val keep = maxLength - 3
    val head = (keep + 1) / 2
    val tail = keep - head
    // 2.4.14: grapheme-safe cuts (Persian ZWNJ, emoji pairs).
    return graphemeTake(text, head) + "..." + graphemeTakeLast(text, tail)
}

private fun graphemeBounds(text: String): List<Int> {
    val it = java.text.BreakIterator.getCharacterInstance()
    it.setText(text)
    val out = mutableListOf<Int>()
    var b = it.first()
    while (b != java.text.BreakIterator.DONE) {
        out.add(b); b = it.next()
    }
    return out
}

private fun graphemeTake(text: String, chars: Int): String {
    val bounds = graphemeBounds(text)
    val cut = bounds.lastOrNull { it <= chars } ?: 0
    return text.substring(0, cut)
}

private fun graphemeTakeLast(text: String, chars: Int): String {
    val bounds = graphemeBounds(text)
    val start = text.length - chars
    val cut = bounds.firstOrNull { it >= start } ?: text.length
    return text.substring(cut)
}

/**
 * 1.0.31: shorten a long PATH from the front, keeping the end
 * visible. For a path the end is the folder the files actually
 * land in, so it must never be the part that gets cut: the
 * receive-location row used truncateMiddle, which kept the
 * "/storage/emulated/0/" boilerplate and hid the folder name,
 * so it read like files just go to Downloads. Short paths come
 * back untouched.
 */
fun truncatePath(text: String, maxLength: Int = 42): String {
    if (text.length <= maxLength) return text
    return "..." + graphemeTakeLast(text, maxLength - 3)
}

fun xxhash(bytes: ByteArray): String =
    xxhashBytes(bytes)

/** 1.0.32: the message for a manifest fetch that found no sender.
 * A network that was lost and could not be rejoined says so plainly
 * instead of blaming the sender, so the user knows the tablet left
 * the sender network rather than the sender being unreachable.
 * Lives here (pure Kotlin, no Android imports) so plain JUnit can
 * load it; ReceiveScreen.kt references Android classes and cannot
 * be loaded by the direct JUnit run. */
fun connectFailureMessage(
    triedHosts: List<String>,
    sweptNetwork: Boolean,
    ownAddress: String?,
    lostAndCouldNotRejoin: Boolean,
    bluetoothTried: Boolean = false
): String {
    if (lostAndCouldNotRejoin) {
        return "The tablet left the sender network and could not rejoin it. Move closer and try again."
    }
    // Built piece by piece: the old one-liner hid a precedence bug — the
    // own-address part sat inside the if's else branch, so it vanished
    // whenever the sweep text was shown.
    var msg = "Could not connect to the sender. Tried: ${triedHosts.joinToString(", ")}."
    if (sweptNetwork) msg += " Searched the whole network and found no sender."
    if (ownAddress != null) msg += " This phone is $ownAddress on the sender network."
    // 2.2.0: fail fast with guidance (Quick Share). Bluetooth already
    // found the sender's real addresses and none of them answered, so
    // the Wi-Fi link itself is the problem, not the addresses — say so
    // plainly, with what to do. The 7-second stall note comes from the
    // same research: an unassociated phone's Wi-Fi scanning starves
    // Bluetooth, so letting both phones sit for a minute backs the
    // scanning off and the retry works.
    if (bluetoothTried) {
        msg += " Bluetooth found the sender's addresses but none of them answered, so the Wi-Fi link itself may be down — move the phones closer, or let both sit for a minute and try again."
    }
    return msg
}
