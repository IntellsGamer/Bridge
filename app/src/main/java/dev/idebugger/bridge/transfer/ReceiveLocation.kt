package dev.idebugger.bridge.transfer

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File

/**
 * 1.0.30: where received files are saved. The base folder is a
 * persisted setting, so the user can change it and it stays changed
 * (that is the "set default"). The per-person folder (<sender's
 * device name>) is still appended under it, exactly like before,
 * so a file from one person never overwrites the same-named file
 * from another.
 *
 * A stored value is either a name relative to Downloads (e.g.
 * "Bridge", the default, or "MyFiles") or an absolute path (e.g.
 * a folder under Documents picked with the system folder picker).
 * A missing or blank value means the default, Downloads/Bridge.
 */
object ReceiveLocation {
    private const val PREFS = "bridge_prefs"
    private const val KEY_BASE = "receive_base_dir"
    private const val KEY_TREE_URI = "receive_tree_uri"

    /** The stored base dir, or null when the user has never changed it. */
    fun storedBasePath(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_BASE, null)

    /** Save the base dir. Null (or blank) clears it back to the default. */
    fun setBasePath(context: Context, path: String?) {
        // 2.4.22: plain path replaces tree; release grant.
        storedTreeUri(context)?.let { uri ->
            try {
                context.contentResolver.releasePersistableUriPermission(
                    uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) { }
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_BASE, path?.takeIf { it.isNotBlank() })
            .remove(KEY_TREE_URI).apply()
    }

    /** The stored tree URI (an SD card or other volume picked with
     * the system folder picker), or null when the location is a
     * plain path. */
    fun storedTreeUri(context: Context): Uri? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TREE_URI, null) ?: return null
        return try { Uri.parse(raw) } catch (_: Exception) { null }
    }

    /** Save a folder picked with the system folder picker on
     * another volume (an SD card). Takes the persistable
     * permission, so the app may still write there after a
     * restart, stores the tree URI, and clears the plain-path
     * setting, so the tree takes over. */
    fun setTreeUri(context: Context, treeUri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Exception) {
            // The permission may already be held; the write will
            // fail later if it is not.
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TREE_URI, treeUri.toString())
            .remove(KEY_BASE)
            .apply()
    }

    /** Clear a stored tree URI, for example when the user picks a
     * folder on the phone's own storage instead. */
    fun clearTreeUri(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_TREE_URI)
            .apply()
    }

    /** Whether the app still holds the persisted permission for a
     * tree URI. The user can revoke it in system settings, and
     * then the tree is unusable and the default takes over. */
    fun holdsTreePermission(context: Context, treeUri: Uri): Boolean =
        context.contentResolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isReadPermission && it.isWritePermission
        }

    /** The destination received files go to: a tree (SD card or
     * other volume) when one is stored and the permission is
     * still held, otherwise the plain-path folder. */
    fun resolveDest(context: Context): ReceiveDest {
        val treeUri = storedTreeUri(context)
        if (treeUri != null && holdsTreePermission(context, treeUri)) {
            val root = androidx.documentfile.provider.DocumentFile
                .fromTreeUri(context, treeUri)
            if (root != null && root.exists()) {
                return TreeDest(context, treeUri, root, treeDisplayName(context, treeUri))
            }
        }
        return FileDest(resolveBaseDir(context))
    }

    /** A readable name for a tree URI, e.g. "SD card/MyFolder".
     * The volume part of the document ID is the card's UUID, so
     * it is shown as "SD card" instead of the raw ID. */
    fun treeDisplayName(context: Context, treeUri: Uri): String {
        val docId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            null
        }
        if (docId != null) {
            val colon = docId.indexOf(':')
            if (colon > 0) {
                val volume = docId.substring(0, colon)
                val relative = docId.substring(colon + 1)
                val label = if (volume == "primary") "Storage" else "SD card"
                return if (relative.isEmpty()) label else "$label/$relative"
            }
        }
        return androidx.documentfile.provider.DocumentFile
            .fromTreeUri(context, treeUri)?.name ?: "External storage"
    }

    /** The default base dir: Downloads/Bridge when the app has
     * all-files access, otherwise its own external files dir, same
     * as before. */
    fun defaultBaseDir(context: Context): File =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Bridge")
        } else {
            File(context.getExternalFilesDir(null), "Bridge")
        }

    /** Resolve the base dir from the setting. A stored absolute path
     * is used as-is; a stored relative path is under Downloads; a
     * missing or blank setting means the default. */
    fun resolveBaseDir(context: Context): File =
        resolveBaseDir(
            storedBasePath(context),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            defaultBaseDir(context)
        )

    /** Pure resolution, testable without Android: a blank stored
     * value means the default; an absolute stored value is used
     * as-is; a relative stored value is under [downloadsDir]. */
    fun resolveBaseDir(stored: String?, downloadsDir: File, defaultDir: File): File {
        if (stored.isNullOrBlank()) return defaultDir
        if (stored.split("/").any { it == ".." }) return defaultDir
        return if (stored.startsWith("/")) File(stored)
        else File(downloadsDir, stored)
    }

    /** The path shown in the UI, as the user would recognise it.
     * A tree (SD card) shows as "SD card/MyFolder"; a plain path
     * drops the internal-storage root, so "Download/Bridge" shows
     * instead of the raw absolute path. */
    fun displayPath(context: Context): String {
        val dest = resolveDest(context)
        return if (dest is TreeDest) dest.displayPath
        else displayPath(
            resolveBaseDir(context).absolutePath,
            Environment.getExternalStorageDirectory()?.absolutePath
        )
    }

    /**
     * 1.0.31: a path as the user would recognise it. The
     * internal-storage root ("/storage/emulated/0/", the same on
     * every phone) is dropped, so "Download/Bridge" shows instead
     * of the raw absolute path. Before this, the row showed the
     * raw path and the middle truncation hid the folder the files
     * actually land in, so it read like they just go to Downloads.
     * A path outside internal storage is shown as-is. Pure and
     * testable: the root is a parameter, not read here.
     */
    fun displayPath(absolutePath: String, storageRoot: String?): String {
        return if (storageRoot != null && absolutePath.startsWith("$storageRoot/")) {
            absolutePath.removePrefix("$storageRoot/")
        } else {
            absolutePath
        }
    }

    /** The text the Change dialog starts with: what is stored, or
     * "Bridge" for the default. */
    fun editablePath(context: Context): String = storedBasePath(context) ?: "Bridge"

    /**
     * Turn a folder picked with the system folder picker (a tree
     * URI) into a path this app can use with plain File I/O. A tree
     * URI on the primary storage volume looks like
     * "primary:Download/MyFolder" and maps to
     * <external storage>/Download/MyFolder. A URI on another volume
     * has no plain path, so this returns null and the caller keeps
     * the old location.
     */
    fun pathFromTreeUri(context: Context, treeUri: Uri): String? {
        val docId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            null
        } ?: return null
        val colon = docId.indexOf(':')
        if (colon <= 0) return null
        val volume = docId.substring(0, colon)
        val relative = docId.substring(colon + 1)
        if (volume != "primary") return null
        val base = Environment.getExternalStorageDirectory() ?: return null
        return File(base, relative).absolutePath
    }
}
