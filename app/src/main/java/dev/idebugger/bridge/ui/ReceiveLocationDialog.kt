package dev.idebugger.bridge.ui

import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.idebugger.bridge.transfer.ReceiveLocation
import java.io.File

/**
 * 2.2.17: the "Save received files to" dialog, shared by the
 * Receive page and the Settings page. A folder name saves under
 * Downloads; a full path saves there instead. To save on an SD
 * card, "Browse folders" picks the folder there and the tree URI
 * is kept, written through the Storage Access Framework. The pick
 * is only stored when Save is tapped, so Cancel leaves the old
 * location alone. [onSaved] runs after a save, so the caller can
 * refresh its displayed path.
 */
@Composable
fun ReceiveLocationDialog(
    onDismiss: () -> Unit,
    onSaved: () -> Unit = {},
) {
    val context = LocalContext.current
    var locationDraft by remember { mutableStateOf(ReceiveLocation.editablePath(context)) }
    var locationError by remember { mutableStateOf<String?>(null) }
    var locationTreeUri by remember { mutableStateOf<android.net.Uri?>(null) }
    val folderPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        // A folder on the phone's own storage becomes a plain
        // path; a folder on another volume (an SD card) is kept
        // as a tree URI and written through the Storage Access
        // Framework. Either way the pick is kept, and the
        // permission the picker grants is the one that makes the
        // write possible.
        val path = ReceiveLocation.pathFromTreeUri(context, uri)
        if (path != null) {
            locationDraft = path
            locationTreeUri = null
            locationError = null
        } else {
            locationTreeUri = uri
            locationDraft = ReceiveLocation.treeDisplayName(context, uri)
            locationError = null
        }
    }
    Dialog(onDismissRequest = onDismiss) {
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Save received files to", style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, contentDescription = "Close")
                    }
                }
                Text(
                    "A folder name saves under Downloads. A full path saves there instead. To save on an SD card, use Browse folders and pick the folder there.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = locationDraft,
                    onValueChange = { locationDraft = it; locationTreeUri = null; locationError = null },
                    label = { Text("Folder") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { locationDraft = "Bridge"; locationTreeUri = null; locationError = null }) {
                        Text("Downloads/Bridge")
                    }
                    TextButton(onClick = {
                        locationDraft = File(
                            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
                            "Bridge"
                        ).absolutePath
                        locationTreeUri = null
                        locationError = null
                    }) { Text("Documents/Bridge") }
                }
                OutlinedButton(onClick = { folderPickerLauncher.launch(null) }) {
                    Text("Browse folders")
                }
                locationError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            // A tree URI picked with Browse folders
                            // (an SD card) is stored as a tree; a
                            // plain path is stored as a path and
                            // clears any tree, so the two never
                            // fight.
                            val treeUri = locationTreeUri
                            if (treeUri != null) {
                                ReceiveLocation.setTreeUri(context, treeUri)
                            } else {
                                val trimmed = locationDraft.trim()
                                ReceiveLocation.setBasePath(context, trimmed.ifBlank { null })
                                ReceiveLocation.clearTreeUri(context)
                            }
                            onSaved()
                            onDismiss()
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("Save") }
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f)
                    ) { Text("Cancel") }
                }
            }
        }
    }
}
