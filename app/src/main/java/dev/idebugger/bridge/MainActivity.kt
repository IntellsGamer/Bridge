package dev.idebugger.bridge

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallReceived
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import dev.idebugger.bridge.model.SelectedFile
import dev.idebugger.bridge.model.addWithDedup
import dev.idebugger.bridge.transfer.DirectNetworkJoiner
import dev.idebugger.bridge.transfer.LocalHotspotManager
import dev.idebugger.bridge.transfer.P2pClient
import dev.idebugger.bridge.transfer.WifiDirectManager
import dev.idebugger.bridge.transfer.sanitizeFileName
import dev.idebugger.bridge.transfer.sanitizeFolderName
import dev.idebugger.bridge.ui.HistoryScreen
import dev.idebugger.bridge.ui.ReceiveScreen
import dev.idebugger.bridge.ui.ReceiveState
import dev.idebugger.bridge.ui.RequirementsScreen
import dev.idebugger.bridge.ui.SendScreen
import dev.idebugger.bridge.ui.SendState
import dev.idebugger.bridge.ui.SettingsScreen
import dev.idebugger.bridge.ui.ThemeMode
import dev.idebugger.bridge.ui.YouScreen
import dev.idebugger.bridge.ui.loadThemeMode
import dev.idebugger.bridge.ui.stopSendSession
import dev.idebugger.bridge.ui.theme.BridgeTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class MainActivity : ComponentActivity() {
    // 1.0.26: files shared into Bridge from another app (Files,
    // Gallery, a browser…). The share intent arrives in onCreate
    // on a cold start or onNewIntent when the app is already open;
    // the URIs are converted to SelectedFiles and handed to the
    // Send tab. Kept here, above setContent, so both entry points
    // can write it. singleTop in the manifest makes a share while
    // Bridge is open reuse this activity (onNewIntent) instead of
    // stacking a second one.
    private val incomingShared = mutableStateOf<List<SelectedFile>>(emptyList())
    private val scanningShared = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleShareIntent(intent)
        setContent {
            val context = LocalContext.current
            // 2.2.17: the theme follows the Settings choice — System
            // follows the phone, Light and Dark force one. It is
            // read once when the activity starts, so a change in
            // Settings takes effect after the app restarts.
            val themeMode = remember { loadThemeMode(context) }
            val dark = when (themeMode) {
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            SideEffect {
                WindowInsetsControllerCompat(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            BridgeTheme(darkTheme = dark) {
                var tab by remember { mutableStateOf(0) }
                // 2.2.17: which page is showing. 0 is the tabs
                // (Send / Receive / You), 1 is the full History
                // page, 2 is Settings. History and Settings are
                // pushed on top of the tabs, with a back arrow,
                // and the bottom bar is hidden while they show.
                var page by remember { mutableStateOf(0) }
                // 2.2.29: the system back button on a pushed page
                // (History, Settings) goes back to the tabs instead
                // of closing the app. Without this the Activity
                // finishes and the app exits, which is what Ilya
                // reported on the Settings page.
                BackHandler(enabled = page != 0) { page = 0 }
                // 1.0.13: the queued files live here, above the tab
                // branch. The branch below is a conditional composition,
                // so when the Receive tab was showing, the whole Send
                // screen left the composition and every remember inside
                // it was destroyed, including the queue. Keeping the
                // list here means an accidental tab switch no longer
                // wipes it.
                var sendSelected by remember { mutableStateOf<List<SelectedFile>>(emptyList()) }
                // 1.0.16: the receive session lives here too, for the
                // same reason as the send queue above. Switching tabs
                // used to destroy ReceiveScreen and with it the
                // download progress, the files already saved, and the
                // coroutine running the download. Now the state, the
                // download scope and the network joiner survive a tab
                // switch, so a receive keeps running while you glance
                // at Send and come back.
                val receiveState = remember { ReceiveState() }
                val receiveScope = rememberCoroutineScope()
                val receiveJoiner = remember { DirectNetworkJoiner(context) }
                val receiveP2pClient = remember { P2pClient(context) }
                DisposableEffect(Unit) {
                    onDispose {
                        receiveJoiner.release()
                        receiveP2pClient.release()
                    }
                }
                // 2.2.20: the send session lives here too, for the
                // same reason as the receive session above. A send
                // used to die the moment you left the Send tab —
                // the You tab, Settings, History all destroyed the
                // screen and its onDispose stopped the server. Now
                // the state, the scope and the hotspot / Wi-Fi
                // Direct managers live here, so a send keeps
                // running while you glance at another page and
                // come back. Only the activity dying stops it.
                val sendState = remember { SendState() }
                val sendScope = rememberCoroutineScope()
                val sendHotspotManager = remember { LocalHotspotManager(context) }
                val sendP2pManager = remember { WifiDirectManager(context) }
                DisposableEffect(Unit) {
                    onDispose {
                        stopSendSession(context, sendState, sendHotspotManager, sendP2pManager)
                    }
                }
                // 1.0.26: the requirements page comes before Send and
                // Receive. It asks for the Nearby devices permission
                // and, as an optional extra, Notifications, before
                // anything is prompted. Once the required items are
                // met the tabs appear; the state lives here so a tab
                // switch never brings the gate back.
                // 1.0.27: bypass the gate when everything is already
                // met. If the Nearby devices permission is already
                // granted there is nothing to ask for, so the tabs
                // open straight away instead of making the user tap
                // Continue every launch. The Send and Receive screens
                // still re-check the permission themselves, so a
                // permission revoked mid-session is caught there.
                var gatePassed by remember {
                    mutableStateOf(
                        ContextCompat.checkSelfPermission(
                            context,
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                Manifest.permission.NEARBY_WIFI_DEVICES
                            } else {
                                Manifest.permission.ACCESS_FINE_LOCATION
                            }
                        ) == PackageManager.PERMISSION_GRANTED
                    )
                }
                // 1.0.26: consume files shared in from another app.
                // Runs even while the requirements page is showing,
                // so the files are already queued when the tabs appear.
                // 2.3.92: shared-in files wait for Add/Discard;
                // a hostile app must not silently queue a send.
                val incoming = incomingShared.value
                if (scanningShared.value && incoming.isEmpty()) {
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = {},
                        title = { androidx.compose.material3.Text("Scanning shared files…") },
                        text = {
                            androidx.compose.material3.Row(
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)
                            ) {
                                androidx.compose.material3.CircularProgressIndicator()
                                androidx.compose.material3.Text("Reading the files you shared.")
                            }
                        },
                        confirmButton = {}
                    )
                }
                if (incoming.isNotEmpty()) {
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = { incomingShared.value = emptyList() },
                        title = { androidx.compose.material3.Text("Add shared files?") },
                        text = {
                            androidx.compose.material3.Text(
                                incoming.take(20).joinToString("\n") { it.name } +
                                    if (incoming.size > 20) "\n…and ${incoming.size - 20} more" else ""
                            )
                        },
                        confirmButton = {
                            androidx.compose.material3.TextButton(onClick = {
                                val result = addWithDedup(sendSelected, incoming)
                                sendSelected = sendSelected + result.added
                                incomingShared.value = emptyList()
                                tab = 0
                            }) { androidx.compose.material3.Text("Add") }
                        },
                        dismissButton = {
                            androidx.compose.material3.TextButton(
                                onClick = { incomingShared.value = emptyList() }
                            ) { androidx.compose.material3.Text("Discard") }
                        }
                    )
                }
                if (!gatePassed) {
                    RequirementsScreen(onContinue = { gatePassed = true })
                    return@BridgeTheme
                }
                // 2.2.24: the History and Settings pages slide in
                // from the right (and slide back out to the right
                // when closed), instead of appearing instantly.
                // Material 3 shared-axis style: the incoming page
                // slides in full-width, the outgoing page slides
                // a quarter-width the other way and fades. The tab
                // state stays underneath, so going back lands on
                // the same tab.
                AnimatedContent(
                    targetState = page,
                    transitionSpec = {
                        if (targetState > initialState) {
                            (slideInHorizontally { it } + fadeIn()) togetherWith
                                (slideOutHorizontally { -it / 4 } + fadeOut())
                        } else {
                            (slideInHorizontally { -it / 4 } + fadeIn()) togetherWith
                                (slideOutHorizontally { it } + fadeOut())
                        }
                    },
                    label = "page"
                ) { targetPage ->
                    when (targetPage) {
                        1 -> HistoryScreen(onBackClick = { page = 0 })
                        2 -> SettingsScreen(onBackClick = { page = 0 })
                        else -> Scaffold(
                    bottomBar = {
                        NavigationBar {
                            NavigationBarItem(
                                selected = tab == 0,
                                onClick = { tab = 0 },
                                icon = { Icon(Icons.Filled.Send, contentDescription = "Send") },
                                label = { Text("Send") }
                            )
                            NavigationBarItem(
                                selected = tab == 1,
                                onClick = { tab = 1 },
                                icon = { Icon(Icons.Filled.CallReceived, contentDescription = "Receive") },
                                label = { Text("Receive") }
                            )
                            // 2.2.17: the tab is "You" again, with
                            // the person icon. It is your page —
                            // your stats and your settings — and the
                            // gear on it opens Settings.
                            NavigationBarItem(
                                selected = tab == 2,
                                onClick = { tab = 2 },
                                icon = { Icon(Icons.Filled.Person, contentDescription = "You") },
                                label = { Text("You") }
                            )
                        }
                    }
                ) { inner ->
                    // M3 Fade Through for bottom-nav tab switches (peers, no direction):
                    // outgoing fades out 90ms + shrinks to 92%, incoming fades in 210ms
                    // + grows to 100%, 300ms total, sequential.
                    AnimatedContent(
                        targetState = tab,
                        transitionSpec = {
                            (fadeIn(animationSpec = tween(210, delayMillis = 90)) +
                                scaleIn(initialScale = 0.92f, animationSpec = tween(210, delayMillis = 90))) togetherWith
                                (fadeOut(animationSpec = tween(90)) +
                                    scaleOut(targetScale = 0.92f, animationSpec = tween(90)))
                        },
                        label = "tab"
                    ) { targetTab ->
                    when (targetTab) {
                        0 -> SendScreen(
                            Modifier.padding(inner),
                            selected = sendSelected,
                            onSelectedChange = { sendSelected = it },
                            state = sendState,
                            scope = sendScope,
                            hotspotManager = sendHotspotManager,
                            p2pManager = sendP2pManager,
                            receiveState = receiveState
                        )
                        1 -> ReceiveScreen(
                            Modifier.padding(inner),
                            state = receiveState,
                            scope = receiveScope,
                            joiner = receiveJoiner,
                            p2pClient = receiveP2pClient,
                            sendState = sendState
                        )
                        else -> YouScreen(
                            Modifier.padding(inner),
                            onSettingsClick = { page = 2 },
                            onHistoryClick = { page = 1 }
                        )
                    }
                    }
                }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    /** Pull the shared files (or text) out of a SEND / SEND_MULTIPLE
     * intent and queue them for the Send tab. The URIs are resolved
     * the same way the file picker resolves them (DocumentFile name
     * + size, parent folder kept in the relative path). No copy is
     * made: the transfer streams from the shared Uri, which the
     * share intent grants this activity read access to. Shared text
     * with no file becomes a small .txt in the cache dir. */
    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        val uris = mutableListOf<Uri>()
        // 2.3.43: exported share intent: a hostile/broken sender
        // can put the wrong type in EXTRA_STREAM and crash the
        // parcelable read. Guard the whole extraction.
        try {
            if (action == Intent.ACTION_SEND) {
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
            } else {
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
            }
        } catch (_: Exception) {
        }
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
        scanningShared.value = true
        lifecycleScope.launch(Dispatchers.IO) {
            val files = uris.take(1000).mapNotNull { uri ->
                // 2.3.54: per-URI guard. A hostile sender can hand
                // a URI whose provider throws SecurityException on
                // name/length; that must skip the file, not crash.
                try {
                    val doc = DocumentFile.fromSingleUri(this@MainActivity, uri)
                        ?: return@mapNotNull null
                    // 2.3.90: provider names are hostile input:
                    // no separators, dot segments or bidi, clamped.
                    val rawName = doc.name ?: return@mapNotNull null
                    val name = sanitizeFileName(rawName)
                        .takeIf { it.isNotBlank() && it != "." && it != ".." && it != "Unknown device" }
                        ?: return@mapNotNull null
                    val size = doc.length().coerceAtLeast(0)
                    val parent = doc.parentFile?.name
                        ?.let { sanitizeFolderName(it) }
                        ?.takeIf {
                            it.isNotBlank() && it != "0" && it != "primary" &&
                                it != name && it != "." && it != ".." && it != "Unknown device"
                        }
                    val relativePath = if (parent != null) "$parent/$name" else name
                    SelectedFile(
                        key = uri.toString(), name = name, relativePath = relativePath,
                        size = size, uriString = uri.toString()
                    )
                } catch (_: Exception) {
                    null
                }
            }.toMutableList()
            if (files.isEmpty() && !sharedText.isNullOrBlank()) {
                // Name the file from the text itself: the first line,
                // cleaned up, so sharing "Hello, check this out"
                // becomes "Hello, check this out.txt". Falls back to
                // "Shared text" when the first line is empty, and
                // adds " (1)", " (2)"… when a file with that name is
                // already in the cache.
                val firstLine = sharedText.lineSequence().firstOrNull()?.trim().orEmpty()
                val base = sanitizeFolderName(firstLine.take(40))
                    .takeIf { it != "Unknown device" } ?: "Shared text"
                var textFile = File(cacheDir, "$base.txt")
                var n = 0
                while (textFile.exists()) {
                    n += 1
                    textFile = File(cacheDir, "$base ($n).txt")
                }
                try {
                    FileOutputStream(textFile).use { it.write(sharedText.toByteArray(Charsets.UTF_8)) }
                    files.add(
                        SelectedFile(
                            key = textFile.absolutePath, name = textFile.name,
                            relativePath = textFile.name, size = textFile.length(),
                            filePath = textFile.absolutePath
                        )
                    )
                } catch (_: Exception) { }
            }
            withContext(Dispatchers.Main) {
                scanningShared.value = false
                if (files.isNotEmpty()) {
                    incomingShared.value = incomingShared.value + files
                }
            }
        }
    }
}
