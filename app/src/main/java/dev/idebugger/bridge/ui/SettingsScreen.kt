package dev.idebugger.bridge.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.idebugger.bridge.CrashLog
import dev.idebugger.bridge.transfer.DirectMode
import dev.idebugger.bridge.transfer.ReceiveLocation
import dev.idebugger.bridge.transfer.TransferStats
import dev.idebugger.bridge.transfer.savedSupports5GHz
import dev.idebugger.bridge.transfer.unlock5GHz
import dev.idebugger.bridge.transfer.xxHashImplementation

/** The app version, from the package manager. BuildConfig is
 * not generated for this app, so the version comes from the
 * installed package instead. */
private fun appVersion(context: Context): String {
    return try {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        "${info.versionName} ($code)"
    } catch (_: Exception) {
        "Unknown"
    }
}

/**
 * 2.2.17: the Settings page, opened from the gear on the You
 * page. The settings that live here: where received files are
 * saved, the default transfer mode, the theme, and clearing the
 * stats. The version is at the bottom. The theme takes effect
 * after the app restarts, because the theme is read once when
 * the activity starts.
 */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

fun loadThemeMode(context: Context): ThemeMode {
    val raw = context.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE)
        .getString("theme_mode", null)
    return when (raw) {
        "light" -> ThemeMode.LIGHT
        "dark" -> ThemeMode.DARK
        else -> ThemeMode.SYSTEM
    }
}

// 2.3.42: storage headroom. Receiving stops with a storage
// error before free space drops below this, so a big transfer
// never floods the phone. Default 200 MB.
fun loadHeadroomMb(context: Context): Int =
    context.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE)
        .getInt("storage_headroom_mb", 200)

fun saveHeadroomMb(context: Context, mb: Int) {
    context.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE).edit()
        .putInt("storage_headroom_mb", mb).apply()
}

fun saveThemeMode(context: Context, mode: ThemeMode) {
    val wire = when (mode) {
        ThemeMode.LIGHT -> "light"
        ThemeMode.DARK -> "dark"
        ThemeMode.SYSTEM -> "system"
    }
    context.getSharedPreferences("bridge_prefs", Context.MODE_PRIVATE).edit()
        .putString("theme_mode", wire).apply()
}

@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    onBackClick: () -> Unit = {},
) {
    val context = LocalContext.current
    val scroll = rememberScrollState()
    var showLocationDialog by remember { mutableStateOf(false) }
    var receiveLocation by remember { mutableStateOf(ReceiveLocation.displayPath(context)) }
    var mode by remember { mutableStateOf(loadDefaultTransferMode(context)) }
    var theme by remember { mutableStateOf(loadThemeMode(context)) }
    var headroomMb by remember { mutableStateOf(loadHeadroomMb(context)) }
    var showClearDialog by remember { mutableStateOf(false) }
    // 2.3.39: the last recorded crash, if any. Written by the
    // uncaught-exception handler at crash time; shown here so a
    // crash can be reported with its stack trace instead of from
    // memory.
    var crashLog by remember { mutableStateOf(CrashLog.read(context)) }
    var showCrashLog by remember { mutableStateOf(false) }
    // 2.2.63: whether 5 GHz is currently locked out (a 5 GHz
    // group failed or came up on 2.4 GHz, so the option is greyed
    // out). The section below only shows while it is locked, with
    // a button to try it again.
    var fiveGHzLocked by remember { mutableStateOf(!savedSupports5GHz(context)) }
    // 2.2.20: the page paints the theme background itself and
    // respects the system bars. It used to be a bare Column with
    // no background and no insets, so with edge-to-edge on the
    // title sat under the status bar, the bottom sat under the
    // gesture bar, and a forced Light/Dark theme showed the
    // window background (which follows the system, not the
    // override) behind the theme's text — light on light, dark
    // on dark. A Surface gives it the theme background, and the
    // bar paddings keep the content clear of both system bars.
    // 2.2.22: the Surface uses surface, not background, so the
    // page matches the tab pages exactly. The Scaffold paints
    // surface; background was never set in the theme, so it fell
    // back to the stock Material default and the page looked a
    // slightly different shade from the tabs.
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
        // 2.2.41: the header sits outside the scrolling content,
        // like History — it stays pinned at the top while the
        // sections scroll underneath, so the back button is
        // always in reach. Before this the whole page was one
        // scrolling column and the header scrolled away with it.
        // 2.2.29: the header is full-width, not inside the 20dp
        // content padding — the old layout stacked the column's
        // 20dp + the Row's 4dp + the IconButton's 12dp inset, so
        // the back arrow sat 36dp from the screen edge, 16dp in
        // from the cards below, and the gap to the title felt
        // off. Now the arrow sits 16dp from the edge (M3 top
        // app bar spacing) and the title follows 12dp after it.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, top = 12.dp, end = 20.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBackClick) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = "Settings",
                style = MaterialTheme.typography.headlineLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(scroll)
                .padding(horizontal = 20.dp)
        ) {
        Spacer(Modifier.height(16.dp))
        // Where received files are saved.
        SettingsSection(title = "Receiving", delayMs = 0) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "Save received files to",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = receiveLocation,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = { showLocationDialog = true }) {
                    Text("Change", color = MaterialTheme.colorScheme.primary)
                }
            }
            Column {
                Text(
                    text = "Keep free space above",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp)
                )
                Text(
                    text = "Receiving stops with an error before free space drops below this, so a big transfer never fills the phone.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                )
                for (mb in listOf(0, 100, 200, 500, 1000)) {
                    ModeRow(
                        label = if (mb == 0) "Off" else "$mb MB",
                        description = if (mb == 200) "Recommended" else "",
                        selected = headroomMb == mb,
                        onClick = {
                            headroomMb = mb
                            saveHeadroomMb(context, mb)
                        }
                    )
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        // The default transfer mode. Auto picks the fastest
        // available; Wi-Fi Direct is the fastest on its own;
        // Hotspot is the fallback when Wi-Fi Direct is not
        // available.
        SettingsSection(title = "Transfer mode", delayMs = 80) {
            Column {
                ModeRow(
                    label = "Auto",
                    description = "Picks the fastest available",
                    selected = mode == DirectMode.AUTO,
                    onClick = {
                        mode = DirectMode.AUTO
                        saveDefaultTransferMode(context, DirectMode.AUTO)
                    }
                )
                ModeRow(
                    label = "Wi-Fi Direct",
                    description = "Fastest, when both devices support it",
                    selected = mode == DirectMode.P2P,
                    onClick = {
                        mode = DirectMode.P2P
                        saveDefaultTransferMode(context, DirectMode.P2P)
                    }
                )
                ModeRow(
                    label = "Hotspot",
                    description = "Works when Wi-Fi Direct is not available",
                    selected = mode == DirectMode.HOTSPOT,
                    onClick = {
                        mode = DirectMode.HOTSPOT
                        saveDefaultTransferMode(context, DirectMode.HOTSPOT)
                    }
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        // 2.2.63: 5 GHz unlock. Only shows while 5 GHz is locked
        // out — a 5 GHz group failed or came up on 2.4 GHz, so the
        // option is greyed out on the Send page. Tap to clear the
        // saved answer and offer 5 GHz again on the next share.
        if (fiveGHzLocked) {
            SettingsSection(title = "5 GHz", delayMs = 120) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "5 GHz is turned off",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "This phone could not start a 5 GHz group, so the option is hidden. Tap Unlock to try it again.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = {
                        unlock5GHz(context)
                        fiveGHzLocked = false
                    }) {
                        Text("Unlock", color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
        // The theme. System follows the phone; Light and Dark
        // force one. It takes effect after the app restarts.
        SettingsSection(title = "Appearance", delayMs = 160) {
            Column {
                ModeRow(
                    label = "System",
                    description = "Follows your phone",
                    selected = theme == ThemeMode.SYSTEM,
                    onClick = {
                        theme = ThemeMode.SYSTEM
                        saveThemeMode(context, ThemeMode.SYSTEM)
                    }
                )
                ModeRow(
                    label = "Light",
                    description = "Always light",
                    selected = theme == ThemeMode.LIGHT,
                    onClick = {
                        theme = ThemeMode.LIGHT
                        saveThemeMode(context, ThemeMode.LIGHT)
                    }
                )
                ModeRow(
                    label = "Dark",
                    description = "Always dark",
                    selected = theme == ThemeMode.DARK,
                    onClick = {
                        theme = ThemeMode.DARK
                        saveThemeMode(context, ThemeMode.DARK)
                    }
                )
                Text(
                    text = "The theme takes effect after the app restarts.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        // Clear the stats and history.
        SettingsSection(title = "Data", delayMs = 240) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showClearDialog = true }
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "Clear stats",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Erases all stats and the transfer history",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        // 2.3.39: diagnostics. The last crash the app recorded,
        // with its full stack trace, so it can be copied and sent
        // for debugging. Empty until the app crashes.
        SettingsSection(title = "Diagnostics", delayMs = 280) {
            Column(modifier = Modifier.padding(16.dp)) {
                val log = crashLog
                if (log == null) {
                    Text(
                        text = "Last crash",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "No crashes recorded",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    // Collapsed: the summary lines (time, version,
                    // device, thread, exception). Tap to expand
                    // the full stack trace.
                    val summary = log.lineSequence().take(6).joinToString("\n")
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showCrashLog = !showCrashLog }
                    ) {
                        Text(
                            text = "Last crash",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = if (showCrashLog) log else summary,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = if (showCrashLog) "Tap to hide the full log" else "Tap to show the full log",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("Bridge crash log", log))
                        }) {
                            Text("Copy", color = MaterialTheme.colorScheme.primary)
                        }
                        TextButton(onClick = {
                            CrashLog.clear(context)
                            crashLog = null
                            showCrashLog = false
                        }) {
                            Text("Clear", color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        // About.
        SettingsSection(title = "About", delayMs = 320) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Bridge",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Version ${appVersion(context)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Hash",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = remember { xxHashImplementation() },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        Spacer(Modifier.height(32.dp))
        } // inner content Column (20dp)
    }
    }
    if (showLocationDialog) {
        ReceiveLocationDialog(
            onDismiss = { showLocationDialog = false },
            onSaved = { receiveLocation = ReceiveLocation.displayPath(context) }
        )
    }
    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("Clear stats?") },
            text = { Text("This erases all stats — total data, files, transfers, duration, the weekly chart — and the whole transfer history. It cannot be undone.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        TransferStats.clearStats(context)
                        showClearDialog = false
                    }
                ) { Text("Clear") }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun SettingsSection(
    title: String,
    delayMs: Int = 0,
    content: @Composable () -> Unit,
) {
    // 2.2.24: each section fades and slides up on entrance,
    // staggered by its delay, so the page arrives instead of
    // appearing all at once.
    AnimatedVisibility(
        visible = true,
        enter = fadeIn(animationSpec = tween(450, delayMillis = delayMs)) +
            slideInVertically(animationSpec = tween(450, delayMillis = delayMs)) { it / 3 },
    ) {
        Column {
            Text(
                text = title,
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
                content()
            }
        }
    }
}

@Composable
private fun ModeRow(
    label: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        RadioButton(selected = selected, onClick = onClick)
    }
}
