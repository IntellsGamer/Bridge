package dev.idebugger.bridge.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.idebugger.bridge.model.formatSize
import dev.idebugger.bridge.model.truncateMiddle
import dev.idebugger.bridge.transfer.TransferStats
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 2.2.17: the full transfer history, opened from the You page's
 * second "Show more". Every finished transfer, newest first, up
 * to the 500 the history keeps. A LazyColumn, so only the rows on
 * screen are composed and a 500-row list scrolls without lag —
 * the thumbnails load lazily per row, on Dispatchers.IO inside
 * [TransferThumbnail], and the 8 MB thumbnail cache keeps
 * scrolling smooth. Each row shows the file's thumbnail when it
 * is still there, and the direction glyph when it is not. The
 * title row (back button + "History" + count) sits outside the
 * scrolling list, so it stays pinned at the top while the list
 * scrolls and the back button is always in reach.
 */
@Composable
fun HistoryScreen(
    modifier: Modifier = Modifier,
    onBackClick: () -> Unit = {},
) {
    val context = LocalContext.current
    val stats = remember { TransferStats.load(context) }
    // The title row sits outside the scrolling list, so it stays
    // pinned at the top while the list scrolls and the back
    // button is always in reach.
    // 2.2.20: same fix as Settings — the page paints the theme
    // background and respects the system bars, so the title is
    // not under the status bar, the list is not under the
    // gesture bar, and a forced Light/Dark theme does not show
    // the system window background behind the theme's text.
    // 2.2.22: surface, not background, so it matches the tab
    // pages exactly (same reason as Settings).
    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface
    ) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, top = 12.dp, end = 20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBackClick) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
            Column {
                Text(
                    text = "History",
                    style = MaterialTheme.typography.headlineLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "${stats.recentTransfers.size} transfers, all time",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        if (stats.recentTransfers.isEmpty()) {
            Text(
                text = "No transfers yet",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp)
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(0.dp)
            ) {
                itemsIndexed(
                    items = stats.recentTransfers,
                    key = { index, transfer -> "${transfer.timeMs}-$index" }
                ) { index, transfer ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        TransferThumbnail(
                            path = transfer.path,
                            sent = transfer.sent,
                            size = 48.dp
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = truncateMiddle(transfer.name, 28),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1
                            )
                            Text(
                                text = "${if (transfer.sent) "Sent" else "Received"} · ${formatHistoryTime(transfer.timeMs)}",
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
                    if (index < stats.recentTransfers.lastIndex) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(MaterialTheme.colorScheme.outlineVariant)
                        )
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
    }
}

/** "today, 14:02", "yesterday", or "Dec 3". */
private fun formatHistoryTime(timeMs: Long): String {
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
