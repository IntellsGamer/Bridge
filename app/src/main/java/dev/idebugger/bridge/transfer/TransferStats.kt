package dev.idebugger.bridge.transfer

import android.content.Context
import java.util.Calendar

/**
 * 2.2.15: the "You" tab's numbers. Everything the Bridge page shows
 * comes from here: how much data has moved, how many files, how
 * many transfers, how long transferring, and how long Bridge has
 * been used — plus the weekly chart (bytes per day for the last 7
 * days) and the recent transfers list. Stored in the same
 * "bridge_prefs" SharedPreferences as the other settings, so it
 * survives app restarts and updates.
 *
 * A transfer is recorded once, when it completes: the sender
 * records on COMPLETED, the receiver on DONE. A transfer that
 * fails or is cancelled records nothing, so the numbers only ever
 * count files that actually landed. A resumed transfer still
 * counts once, because it is only recorded at its final
 * completion, not per attempt.
 *
 * "This week" is a rolling 7-day window from weekStartMs. When a
 * record lands more than 7 days after the window started, the
 * window resets to now and the week counters start over.
 *
 * The daily buckets and recent list are stored as strings with
 * control-character separators, so a file name can contain any
 * normal punctuation without breaking the parse.
 */
object TransferStats {
    private const val PREFS = "bridge_prefs"
    private const val KEY_SENT_BYTES = "stats_sent_bytes"
    private const val KEY_RECEIVED_BYTES = "stats_received_bytes"
    private const val KEY_SENT_FILES = "stats_sent_files"
    private const val KEY_RECEIVED_FILES = "stats_received_files"
    private const val KEY_TRANSFERS = "stats_transfers"
    private const val KEY_TRANSFER_TIME_MS = "stats_transfer_time_ms"
    private const val KEY_FIRST_USE_MS = "stats_first_use_ms"
    private const val KEY_FASTEST_BPS = "stats_fastest_bps"
    private const val KEY_WEEK_START_MS = "stats_week_start_ms"
    private const val KEY_WEEK_SENT_BYTES = "stats_week_sent_bytes"
    private const val KEY_WEEK_RECEIVED_BYTES = "stats_week_received_bytes"
    private const val KEY_WEEK_FILES = "stats_week_files"
    private const val KEY_WEEKLY_BYTES = "stats_weekly_bytes"
    private const val KEY_WEEKLY_FILES = "stats_weekly_files"
    private const val KEY_RECENT = "stats_recent"

    private const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
    private const val DAY_MS = 24L * 60 * 60 * 1000
    /** 2.2.17: the history keeps the last 500 finished transfers.
     * 500 is the balance: enough to scroll back months of
     * transfers, small enough that the stored string stays
     * around 50 KB and SharedPreferences stays fast. The You page
     * shows the first 3, expands to 10, and the History page
     * shows all 500 in a LazyColumn. */
    private const val MAX_RECENT = 500

    /** One finished transfer, for the recent list and the history
     * page. [sent] is true for a send, false for a receive. [name]
     * is the file's name, or "N files" when several were sent at
     * once. [path] is the file's location for its thumbnail — the
     * absolute path for a plain file, a content URI string for a
     * file on an SD card tree — and empty when there is no single
     * file (a multi-file transfer) or the file has no location.
     * The You page shows the thumbnail when the file is still
     * there, and the direction glyph when it is not. */
    data class RecentTransfer(
        val name: String,
        val bytes: Long,
        val sent: Boolean,
        val timeMs: Long,
        val path: String = "",
    )

    data class Stats(
        val sentBytes: Long,
        val receivedBytes: Long,
        val sentFiles: Int,
        val receivedFiles: Int,
        val transfers: Int,
        val transferTimeMs: Long,
        val firstUseMs: Long,
        val fastestBytesPerSec: Double,
        val weekSentBytes: Long,
        val weekReceivedBytes: Long,
        val weekFiles: Int,
        /** Bytes per week for the last 7 calendar weeks, oldest
         * first, this week last. Weeks with no transfers are 0.
         * Weeks, not days: people do not transfer files every
         * day, so daily bars sit empty most of the time, while a
         * week almost always has something in it. */
        val weeklyBytes: List<Long>,
        /** The Monday (local) start of each week in
         * [weeklyBytes], same order, so the page can label each
         * bar with its week. */
        val weeklyWeekStarts: List<Long>,
        /** Files transferred in the 7 weeks in [weeklyBytes]. */
        val weeklyFiles: Int,
        /** The last few finished transfers, newest first. */
        val recentTransfers: List<RecentTransfer>,
    ) {
        val totalBytes: Long get() = sentBytes + receivedBytes
        val totalFiles: Int get() = sentFiles + receivedFiles
        val weekBytes: Long get() = weekSentBytes + weekReceivedBytes
        /** Whole days since Bridge was first used, at least 1 once used. */
        val daysUsing: Long get() {
            if (firstUseMs == 0L) return 0
            val days = (System.currentTimeMillis() - firstUseMs) / DAY_MS
            return maxOf(1, days)
        }
    }

    /** Midnight (local) at the start of the day containing [timeMs]. */
    private fun dayStartMs(timeMs: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = timeMs
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /** The Monday (local) at the start of the week containing
     * [timeMs]. Monday is the week start, the ISO standard, so a
     * week is Monday to Sunday. */
    private fun weekStartMs(timeMs: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = dayStartMs(timeMs)
        // Calendar.SUNDAY is 1, MONDAY is 2, ... SATURDAY is 7.
        // Days since Monday: Sunday is 6, Monday is 0.
        val daysSinceMonday = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7
        cal.add(Calendar.DAY_OF_YEAR, -daysSinceMonday)
        return cal.timeInMillis
    }

    /** The 7 week starts, oldest first, this week last. */
    private fun last7WeekStarts(now: Long): List<Long> {
        val thisWeek = weekStartMs(now)
        return (6 downTo 0).map { thisWeek - it * WEEK_MS }
    }

    private fun parseWeekly(raw: String): MutableMap<Long, Long> {
        val map = mutableMapOf<Long, Long>()
        if (raw.isBlank()) return map
        for (part in raw.split(",")) {
            val kv = part.split(":")
            if (kv.size != 2) continue
            val week = kv[0].toLongOrNull() ?: continue
            val bytes = kv[1].toLongOrNull() ?: continue
            map[week] = bytes
        }
        return map
    }

    private fun encodeWeekly(map: Map<Long, Long>): String =
        map.entries.joinToString(",") { "${it.key}:${it.value}" }

    private fun parseWeeklyInt(raw: String): MutableMap<Long, Int> {
        val map = mutableMapOf<Long, Int>()
        if (raw.isBlank()) return map
        for (part in raw.split(",")) {
            val kv = part.split(":")
            if (kv.size != 2) continue
            val week = kv[0].toLongOrNull() ?: continue
            val count = kv[1].toIntOrNull() ?: continue
            map[week] = count
        }
        return map
    }

    private fun encodeWeeklyInt(map: Map<Long, Int>): String =
        map.entries.joinToString(",") { "${it.key}:${it.value}" }

    private fun parseRecent(raw: String): List<RecentTransfer> {
        if (raw.isBlank()) return emptyList()
        val out = mutableListOf<RecentTransfer>()
        for (entry in raw.split('\u001E')) {
            val f = entry.split('\u001F')
            if (f.size < 4) continue
            val bytes = f[1].toLongOrNull() ?: continue
            val time = f[3].toLongOrNull() ?: continue
            // 2.2.17: the path is a fifth field. Entries written
            // before it existed have only four fields; those get
            // an empty path and no thumbnail.
            val path = if (f.size >= 5) f[4] else ""
            out.add(RecentTransfer(f[0], bytes, f[2] == "1", time, path))
        }
        return out
    }

    private fun encodeRecent(list: List<RecentTransfer>): String =
        list.joinToString("\u001E") {
            "${it.name}\u001F${it.bytes}\u001F${if (it.sent) "1" else "0"}\u001F${it.timeMs}\u001F${it.path}"
        }

    fun load(context: Context): Stats {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        var firstUse = prefs.getLong(KEY_FIRST_USE_MS, 0L)
        if (firstUse == 0L) {
            firstUse = now
            prefs.edit().putLong(KEY_FIRST_USE_MS, firstUse).apply()
        }
        // Roll the week window forward when it is stale, so "This
        // week" never shows last week's numbers.
        var weekStart = prefs.getLong(KEY_WEEK_START_MS, 0L)
        var weekSent = prefs.getLong(KEY_WEEK_SENT_BYTES, 0L)
        var weekReceived = prefs.getLong(KEY_WEEK_RECEIVED_BYTES, 0L)
        var weekFiles = prefs.getInt(KEY_WEEK_FILES, 0)
        if (weekStart == 0L || now - weekStart > WEEK_MS) {
            weekStart = now
            weekSent = 0L
            weekReceived = 0L
            weekFiles = 0
            prefs.edit()
                .putLong(KEY_WEEK_START_MS, weekStart)
                .putLong(KEY_WEEK_SENT_BYTES, 0L)
                .putLong(KEY_WEEK_RECEIVED_BYTES, 0L)
                .putInt(KEY_WEEK_FILES, 0)
                .apply()
        }
        // Weekly buckets: keep the last 7 weeks, fill gaps with 0.
        val weekStarts = last7WeekStarts(now)
        val weeklyMap = parseWeekly(prefs.getString(KEY_WEEKLY_BYTES, "") ?: "")
        val weeklyBytes = weekStarts.map { weeklyMap[it] ?: 0L }
        val weeklyFileMap = parseWeeklyInt(prefs.getString(KEY_WEEKLY_FILES, "") ?: "")
        val weeklyFiles = weekStarts.sumOf { weeklyFileMap[it] ?: 0 }
        return Stats(
            sentBytes = prefs.getLong(KEY_SENT_BYTES, 0L),
            receivedBytes = prefs.getLong(KEY_RECEIVED_BYTES, 0L),
            sentFiles = prefs.getInt(KEY_SENT_FILES, 0),
            receivedFiles = prefs.getInt(KEY_RECEIVED_FILES, 0),
            transfers = prefs.getInt(KEY_TRANSFERS, 0),
            transferTimeMs = prefs.getLong(KEY_TRANSFER_TIME_MS, 0L),
            firstUseMs = firstUse,
            fastestBytesPerSec = prefs.getFloat(KEY_FASTEST_BPS, 0f).toDouble(),
            weekSentBytes = weekSent,
            weekReceivedBytes = weekReceived,
            weekFiles = weekFiles,
            weeklyBytes = weeklyBytes,
            weeklyWeekStarts = weekStarts,
            weeklyFiles = weeklyFiles,
            recentTransfers = parseRecent(prefs.getString(KEY_RECENT, "") ?: "").take(MAX_RECENT),
        )
    }

    /** Record a completed send. [bytes] is the total sent, [files]
     * the number of files, [durationMs] how long the transfer took
     * from first download to completion, [name] the display name
     * for the recent list. The fastest speed is the best average
     * speed of any single transfer. [path] is the single file's
     * location for its thumbnail, empty for a multi-file
     * transfer. */
    fun recordSent(context: Context, bytes: Long, files: Int, durationMs: Long, name: String, path: String = "") {
        record(context, sentBytes = bytes, sentFiles = files, durationMs = durationMs, name = name, sent = true, path = path)
    }

    /** Record a completed receive. Same shape as [recordSent]. */
    fun recordReceived(context: Context, bytes: Long, files: Int, durationMs: Long, name: String, path: String = "") {
        record(context, receivedBytes = bytes, receivedFiles = files, durationMs = durationMs, name = name, sent = false, path = path)
    }

    /** Clear every stat: totals, week, weekly buckets and the
     * history. The first-use date resets, so "Using Bridge"
     * starts over from today. Used by the Settings screen. */
    fun clearStats(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_SENT_BYTES)
            .remove(KEY_RECEIVED_BYTES)
            .remove(KEY_SENT_FILES)
            .remove(KEY_RECEIVED_FILES)
            .remove(KEY_TRANSFERS)
            .remove(KEY_TRANSFER_TIME_MS)
            .remove(KEY_FIRST_USE_MS)
            .remove(KEY_FASTEST_BPS)
            .remove(KEY_WEEK_START_MS)
            .remove(KEY_WEEK_SENT_BYTES)
            .remove(KEY_WEEK_RECEIVED_BYTES)
            .remove(KEY_WEEK_FILES)
            .remove(KEY_WEEKLY_BYTES)
            .remove(KEY_WEEKLY_FILES)
            .remove(KEY_RECENT)
            .apply()
    }

    @Synchronized
    private fun record(
        context: Context,
        sentBytes: Long = 0L,
        receivedBytes: Long = 0L,
        sentFiles: Int = 0,
        receivedFiles: Int = 0,
        durationMs: Long,
        name: String,
        sent: Boolean,
        path: String = "",
    ) {        val sentBytes = sentBytes.coerceAtLeast(0)
        val receivedBytes = receivedBytes.coerceAtLeast(0)
        val sentFiles = sentFiles.coerceAtLeast(0)
        val receivedFiles = receivedFiles.coerceAtLeast(0)
        val durationMs = durationMs.coerceAtLeast(0)

        val sentBytes = sentBytes.coerceAtLeast(0)
        val receivedBytes = receivedBytes.coerceAtLeast(0)
        val sentFiles = sentFiles.coerceAtLeast(0)
        val receivedFiles = receivedFiles.coerceAtLeast(0)
        val durationMs = durationMs.coerceAtLeast(0)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val current = load(context)
        val avgBps = if (durationMs > 0) (sentBytes + receivedBytes) * 1000.0 / durationMs else 0.0
        // This week's bucket grows by this transfer's bytes and
        // files. Weeks older than the last 7 are pruned.
        val week = weekStartMs(now)
        val weeklyMap = parseWeekly(prefs.getString(KEY_WEEKLY_BYTES, "") ?: "")
        weeklyMap[week] = (weeklyMap[week] ?: 0L) + sentBytes + receivedBytes
        val cutoffWeek = week - 6 * WEEK_MS
        val prunedWeekly = weeklyMap.filterKeys { it >= cutoffWeek }
        val weeklyFileMap = parseWeeklyInt(prefs.getString(KEY_WEEKLY_FILES, "") ?: "")
        weeklyFileMap[week] = (weeklyFileMap[week] ?: 0) + sentFiles + receivedFiles
        val prunedWeeklyFiles = weeklyFileMap.filterKeys { it >= cutoffWeek }
        // The recent list keeps the newest few, this one first.
        val recent = listOf(RecentTransfer(name, sentBytes + receivedBytes, sent, now, path)) +
            parseRecent(prefs.getString(KEY_RECENT, "") ?: "")
        prefs.edit()
            .putLong(KEY_SENT_BYTES, current.sentBytes + sentBytes)
            .putLong(KEY_RECEIVED_BYTES, current.receivedBytes + receivedBytes)
            .putInt(KEY_SENT_FILES, current.sentFiles + sentFiles)
            .putInt(KEY_RECEIVED_FILES, current.receivedFiles + receivedFiles)
            .putInt(KEY_TRANSFERS, current.transfers + 1)
            .putLong(KEY_TRANSFER_TIME_MS, current.transferTimeMs + durationMs)
            .putFloat(KEY_FASTEST_BPS, maxOf(current.fastestBytesPerSec, avgBps).toFloat())
            .putLong(KEY_WEEK_SENT_BYTES, current.weekSentBytes + sentBytes)
            .putLong(KEY_WEEK_RECEIVED_BYTES, current.weekReceivedBytes + receivedBytes)
            .putInt(KEY_WEEK_FILES, current.weekFiles + sentFiles + receivedFiles)
            .putString(KEY_WEEKLY_BYTES, encodeWeekly(prunedWeekly))
            .putString(KEY_WEEKLY_FILES, encodeWeeklyInt(prunedWeeklyFiles))
            .putString(KEY_RECENT, encodeRecent(recent.take(MAX_RECENT)))
            .apply()
    }
}
