package dev.idebugger.bridge.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.idebugger.bridge.model.formatSize
import dev.idebugger.bridge.model.formatSpeed
import dev.idebugger.bridge.model.truncateMiddle
import dev.idebugger.bridge.transfer.ReceiveDest
import dev.idebugger.bridge.transfer.ReceiveLocation
import dev.idebugger.bridge.transfer.StorageInfo
import dev.idebugger.bridge.transfer.TransferStats
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 2.2.17: the "You" tab, to the right of Receive in the bottom
 * row. Its page title says "Bridge"; the tab itself says "You".
 * A dashboard, not a plain stats sheet: the blue hero card with
 * total data and the sent/received split, a row of stats, the
 * weekly chart, the recent transfers list, and the storage row.
 * The numbers come from TransferStats, which records each transfer
 * once, when it completes. A fresh install shows zeros; the page
 * fills in as transfers complete.
 *
 * The gear top-right opens Settings. The recent list shows 3
 * transfers, "Show more" expands it to 10 in place, and a second
 * "Show more" opens the full History page. Each row shows the
 * file's thumbnail when it is still there, and the direction
 * glyph when it is not. The storage row shows how much space the
 * received files take, with a Clean up that deletes received
 * files older than 30 days after a confirmation.
 */
@Composable
fun YouScreen(
    modifier: Modifier = Modifier,
    onSettingsClick: () -> Unit = {},
    onHistoryClick: () -> Unit = {},
) {
    val context = LocalContext.current
    val stats = remember { TransferStats.load(context) }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    // 2.2.17: how many recent transfers the list shows. 3 at
    // first, "Show more" expands to 10, a second "Show more"
    // opens the History page instead.
    var shownCount by remember { mutableStateOf(3) }
    // 2.2.17: the storage row. The walk runs off the UI thread
    // and only once per open, so a big receive folder never
    // stalls the page.
    var storage by remember { mutableStateOf<StorageInfo?>(null) }
    var showCleanupDialog by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        storage = withContext(Dispatchers.IO) {
            try {
                ReceiveLocation.resolveDest(context).storageInfo()
            } catch (_: Exception) {
                null
            }
        }
    }
    Column(
        modifier = modifier
            .verticalScroll(scroll)
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top
        ) {
            Column {
                Text(
                    text = "Bridge",
                    style = MaterialTheme.typography.headlineLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Your stats, all time",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // The gear opens Settings. It sits on the You page
            // because this is your page — your stats and your
            // settings together, the way a profile page works.
            IconButton(onClick = onSettingsClick) {
                Icon(
                    Icons.Filled.Settings,
                    contentDescription = "Settings",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        // The blue hero: total data, sent/received split, and how
        // long transferring, in the corner. primaryContainer, not
        // primary: in dark mode primary is a bright light blue
        // that glares against the dark background, while
        // primaryContainer is a darker muted blue that sits with
        // it. Light mode keeps its light blue the same way.
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer
            )
        ) {
            Column(Modifier.padding(20.dp)) {
                // The transfer time used to sit here, top-right;
                // it cluttered the hero, so it moved to the stats
                // row below as its own card.
                Text(
                    text = "Data transferred",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = formatSize(stats.totalBytes),
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Sent ${formatSize(stats.sentBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Text(
                        text = "Received ${formatSize(stats.receivedBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
                Spacer(Modifier.height(10.dp))
                if (stats.totalBytes > 0) {
                    LinearProgressIndicator(
                        progress = { stats.sentBytes.toFloat() / stats.totalBytes.toFloat() },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        trackColor = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.3f)
                    )
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        // One row of stats: files, transfers, duration.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StatCard(
                modifier = Modifier.weight(1f),
                value = formatNumber(stats.totalFiles),
                label = "Files"
            )
            StatCard(
                modifier = Modifier.weight(1f),
                value = formatNumber(stats.transfers),
                label = "Transfers"
            )
            StatCard(
                modifier = Modifier.weight(1f),
                value = formatDuration(stats.transferTimeMs),
                label = "Duration"
            )
        }
        Spacer(Modifier.height(16.dp))
        // Weekly: a bar per week for the last 7 weeks, plus the
        // fastest transfer. Weeks, not days — people do not
        // transfer files every day, so daily bars sit empty most
        // of the time, while a week almost always has something.
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            )
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Weekly",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "${formatSize(stats.weeklyBytes.sum())} · ${formatNumber(stats.weeklyFiles)} files",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(14.dp))
                val maxWeek = stats.weeklyBytes.maxOrNull() ?: 0L
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(92.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.Bottom
                ) {
                    stats.weeklyBytes.forEachIndexed { index, bytes ->
                        // 2.2.24: square-root scale, not linear. A
                        // linear bar is bytes / maxWeek, so one huge
                        // week flattens every other week to the 8dp
                        // floor and a small week looks empty. The
                        // square root compresses the range: a week
                        // with 1/100th of the max still gets a
                        // visible bar, the max week still gets full
                        // height, and bigger is still taller.
                        val heightFraction = if (maxWeek > 0) sqrt(bytes.toFloat() / maxWeek.toFloat()) else 0f
                        Column(
                            modifier = Modifier.weight(1f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Bottom
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height((8 + heightFraction * 58).dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(
                                        // Same fix as the hero: primary
                                        // is a bright light blue in
                                        // dark mode and glares; the
                                        // bars use primaryContainer
                                        // instead, a darker muted blue.
                                        MaterialTheme.colorScheme.primaryContainer.copy(
                                            alpha = if (heightFraction > 0f) 0.4f + heightFraction * 0.6f else 0.4f
                                        )
                                    )
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = weekLabel(stats.weeklyWeekStarts[index]),
                                // 11sp (not bodySmall 12sp) so "Nov 16"
                                // fits the ~38dp column on a phone.
                                // Ilya picked 11sp over 10sp (2026-12-06).
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Fastest transfer",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (stats.fastestBytesPerSec > 0) formatSpeed(stats.fastestBytesPerSec) else "—",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        // Recent transfers: a thumbnail when the file is still
        // there, the direction glyph when it is not. "Show more"
        // expands 3 to 10 in place; a second "Show more" opens
        // the full History page.
        Text(
            text = "Recent transfers",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
        )
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            )
        ) {
            if (stats.recentTransfers.isEmpty()) {
                Text(
                    text = "No transfers yet",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp)
                )
            } else {
                Column {
                    val shown = stats.recentTransfers.take(shownCount)
                    shown.forEachIndexed { index, transfer ->
                        RecentTransferRow(transfer)
                        if (index < shown.lastIndex) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(MaterialTheme.colorScheme.outlineVariant)
                            )
                        }
                    }
                    if (stats.recentTransfers.size > 3) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(MaterialTheme.colorScheme.outlineVariant)
                        )
                        TextButton(
                            onClick = {
                                if (shownCount < 10) shownCount = 10
                                else onHistoryClick()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "Show more",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        // Storage: how much space the received files take, and a
        // Clean up that deletes received files older than 30 days
        // after a confirmation. Only files inside the Bridge
        // receive folder are ever touched.
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
            )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "Storage used",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = storage?.let {
                            "${formatSize(it.totalBytes)} in ${storageDisplayName(context)}"
                        } ?: "Calculating…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                // Always tappable once the storage walk has
                // finished. It used to be disabled when there
                // was nothing older than 30 days, so it just sat
                // there dead with no explanation. The dialog
                // already says when there is nothing to delete,
                // so let the user reach it.
                TextButton(
                    onClick = { showCleanupDialog = true },
                    enabled = storage != null
                ) {
                    Text(
                        text = "Clean up",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
    // The Clean up confirmation: how many old files and how much
    // space deleting them frees. Nothing is deleted until Delete
    // is tapped.
    if (showCleanupDialog) {
        val info = storage
        AlertDialog(
            onDismissRequest = { showCleanupDialog = false },
            title = { Text("Clean up received files?") },
            text = {
                Text(
                    if (info != null && info.oldCount > 0) {
                        "This deletes ${info.oldCount} received file${if (info.oldCount == 1) "" else "s"} " +
                            "older than 30 days, freeing ${formatSize(info.oldBytes)}. " +
                            "Only files inside the Bridge receive folder are deleted."
                    } else {
                        "There are no received files older than 30 days to delete."
                    }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showCleanupDialog = false
                        // The delete runs off the UI thread; the
                        // storage row refreshes on the main thread
                        // after it finishes.
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                try {
                                    ReceiveLocation.resolveDest(context).deleteOldFiles(
                                        System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
                                    )
                                } catch (_: Exception) {
                                }
                            }
                            storage = withContext(Dispatchers.IO) {
                                try {
                                    ReceiveLocation.resolveDest(context).storageInfo()
                                } catch (_: Exception) {
                                    null
                                }
                            }
                        }
                    },
                    enabled = (info?.oldCount ?: 0) > 0
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { showCleanupDialog = false }) { Text("Cancel") }
            }
        )
    }
}

/** One row in the recent list: the file's thumbnail when it is
 * still there, the direction glyph when it is not. */
@Composable
private fun RecentTransferRow(transfer: TransferStats.RecentTransfer) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TransferThumbnail(
            path = transfer.path,
            sent = transfer.sent,
            size = 48.dp
        )
        Column(Modifier.weight(1f)) {
            // Only the file name, never a full path, and cut in
            // the middle so the start and the extension both stay
            // visible: "SummerVacatio…s2026Final.zip".
            Text(
                text = truncateMiddle(transfer.name, 28),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
            Text(
                text = "${if (transfer.sent) "Sent" else "Received"} · ${formatRecentTime(transfer.timeMs)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(12.dp))
        Text(
            text = formatSize(transfer.bytes),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

/** The short name of the receive folder for the storage row:
 * "Downloads/Bridge", or the SD card folder's display name. */
private fun storageDisplayName(context: android.content.Context): String {
    return ReceiveLocation.displayPath(context)
}

@Composable
private fun StatCard(modifier: Modifier = Modifier, value: String, label: String) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun formatNumber(n: Int): String = "%,d".format(Locale.US, n)

/** "3h 42m", "12m", or "45s". */
private fun formatDuration(ms: Long): String {
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return when {
        hours > 0 -> "${hours}h ${minutes}m"
        minutes > 0 -> "${minutes}m"
        else -> "${seconds}s"
    }
}

/** The week label for a week-start timestamp: "Nov 24", the
 * Monday the week starts on. Kept as "MMM d" per Ilya (2026-12-06)
 * instead of day numbers; the label is set to 11sp and the bar
 * gap to 4dp so it fits the ~38dp column on a phone without
 * wrapping to two lines. */
private fun weekLabel(weekStartMs: Long): String {
    return SimpleDateFormat("MMM d", Locale.US).format(weekStartMs)
}

/** "today, 14:02", "yesterday", or "Dec 3". */
private fun formatRecentTime(timeMs: Long): String {
    val now = System.currentTimeMillis()
    val cal = Calendar.getInstance()
    cal.timeInMillis = now
    cal.set(Calendar.HOUR_OF_DAY, 0)
    cal.set(Calendar.MINUTE, 0)
    cal.set(Calendar.SECOND, 0)
    cal.set(Calendar.MILLISECOND, 0)
    val todayStart = cal.timeInMillis
    val yesterdayStart = todayStart - 24 * 60 * 60 * 1000
    val timeFormat = SimpleDateFormat("HH:mm", Locale.US)
    return when {
        timeMs >= todayStart -> "today, ${timeFormat.format(timeMs)}"
        timeMs >= yesterdayStart -> "yesterday"
        else -> SimpleDateFormat("MMM d", Locale.US).format(timeMs)
    }
}
