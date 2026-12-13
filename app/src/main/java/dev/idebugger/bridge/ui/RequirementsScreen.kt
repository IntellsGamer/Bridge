package dev.idebugger.bridge.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay

/**
 * 1.0.26: the requirements page, shown before Send and Receive.
 * Inspired by Samsung Secure Folder's permissions page: a big
 * title, a "Required" section, one row per item with an icon, a
 * bold title and a plain-language reason in grey, and a big blue
 * pill button at the bottom. Bridge adds a status and a Grant
 * button per row, and an "Optional" section for Notifications.
 *
 * 1.0.27: Wi-Fi and Location are NOT on this page. They are not
 * a startup check; they are checked when you actually send or
 * receive, on the Send and Receive screens, which already prompt
 * for them there. This page is only about permissions. So the
 * only required item is the Nearby devices permission, and
 * Notifications stays optional and never blocks Continue. If the
 * user denies Nearby devices, the page says plainly that Bridge
 * can't send or receive without it, with a button to open the
 * app's Settings page.
 *
 * 2.2.13: All files access joins the Required section. Bridge
 * reads any file or folder the sender picks and saves received
 * files where the receiver chose, both through plain file paths,
 * so it needs the all-files-access grant. Same pattern as the
 * Send screen: on Android 11+ it is the manage-all-files
 * Settings page, below that it is the storage permission in the
 * app's Settings.
 *
 * The outer Column uses systemBarsPadding: MainActivity runs
 * edge-to-edge, so without it the title slides under the status
 * bar and the Continue button slides under the navigation bar
 * and both get cut off.
 */
@Composable
fun RequirementsScreen(onContinue: () -> Unit) {
    val context = LocalContext.current

    // 1.0.11: on Android 12 and below there is no Nearby devices
    // permission at all; the same operations need
    // ACCESS_FINE_LOCATION instead.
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
    // 2.2.13: all-files access, same check as the Send screen.
    // On Android 11+ it is the manage-all-files grant; below
    // that it is the storage permission.
    fun hasFullAccess(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }
    var filesGranted by remember { mutableStateOf(hasFullAccess()) }
    var filesDenied by remember { mutableStateOf(false) }
    var notificationGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
        )
    }
    var wifiDenied by remember { mutableStateOf(false) }
    var notificationDenied by remember { mutableStateOf(false) }

    fun recheck() {
        wifiGranted = ContextCompat.checkSelfPermission(context, wifiPermission) ==
            PackageManager.PERMISSION_GRANTED
        filesGranted = hasFullAccess()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationGranted =
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
        }
    }

    val wifiLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        wifiGranted = granted
        wifiDenied = !granted
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        notificationGranted = granted
        notificationDenied = !granted
    }

    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { recheck() }

    // 2.2.13: the all-files-access Settings page. On Android 11+
    // it is the manage-all-files page for this app; below that it
    // is the app's Settings page, where the storage permission
    // lives. Coming back without granting it sets the denied flag,
    // so the row says plainly what is missing.
    val filesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        recheck()
        filesDenied = !hasFullAccess()
    }

    fun openFullAccessSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
            }
        }
        filesLauncher.launch(intent)
    }

    fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
        }
        settingsLauncher.launch(intent)
    }

    // Re-check every 2s, so granting the permission in Settings
    // and coming back updates the page live.
    LaunchedEffect(Unit) {
        while (true) {
            recheck()
            delay(2000)
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .systemBarsPadding()
    ) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp)
        ) {
            Text(
                "Before you can send or receive",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Bridge needs permission to find nearby devices and read your files first. Nothing is asked for until you tap Grant.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(16.dp))
            Text(
                "Required",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(4.dp))
            RequirementRow(
                icon = Icons.Filled.Devices,
                title = "Nearby devices",
                reason = "Lets Bridge start a hotspot and connect directly to the other phone.",
                met = wifiGranted,
                actionLabel = "Grant",
                onAction = { wifiLauncher.launch(wifiPermission) }
            )
            if (wifiDenied && !wifiGranted) {
                Text(
                    "Bridge can't send or receive without Nearby devices.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(start = 48.dp, top = 4.dp)
                )
                TextButton(
                    onClick = { openAppSettings() },
                    modifier = Modifier.padding(start = 40.dp)
                ) {
                    Text("Open Settings")
                }
            }
            // 2.2.13: all-files access is required too. Bridge
            // reads any file or folder the sender picks and saves
            // received files where the receiver chose, both through
            // plain file paths, so it needs this grant to work.
            RequirementRow(
                icon = Icons.Filled.Folder,
                title = "All files access",
                reason = "Lets Bridge read any file or folder you pick to send, and save received files where you choose.",
                met = filesGranted,
                actionLabel = "Grant",
                onAction = { openFullAccessSettings() }
            )
            if (filesDenied && !filesGranted) {
                Text(
                    "Bridge can't send or receive files without all-files access.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(start = 48.dp, top = 4.dp)
                )
                TextButton(
                    onClick = { openFullAccessSettings() },
                    modifier = Modifier.padding(start = 40.dp)
                ) {
                    Text("Open Settings")
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(
                "Optional",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(4.dp))
            RequirementRow(
                icon = Icons.Filled.Notifications,
                title = "Notifications",
                reason = "Shows a progress notification while a transfer runs in the background. Transfers work fine without it.",
                met = notificationGranted,
                actionLabel = "Grant",
                onAction = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            )
            if (notificationDenied && !notificationGranted) {
                Text(
                    "No problem — transfers still work, you just won't see a progress notification.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(start = 48.dp, top = 4.dp)
                )
            }
        }
        Button(
            onClick = onContinue,
            enabled = wifiGranted && filesGranted,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp)
                .height(56.dp),
            shape = RoundedCornerShape(28.dp)
        ) {
            Text("Continue")
        }
    }
}

/** One row on the requirements page: an icon, a bold title and a
 * plain-language reason, with a check when it is met and a Grant
 * button when it is not. */
@Composable
private fun RequirementRow(
    icon: ImageVector,
    title: String,
    reason: String,
    met: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp)
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(32.dp)
        )
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                reason,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (met) {
            Icon(
                Icons.Filled.CheckCircle,
                contentDescription = "Done",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp).padding(start = 8.dp)
            )
        } else {
            OutlinedButton(
                onClick = onAction,
                modifier = Modifier.padding(start = 8.dp)
            ) {
                Text(actionLabel)
            }
        }
    }
}
