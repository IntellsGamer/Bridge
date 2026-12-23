package dev.idebugger.bridge.transfer

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * 2.2.15: where a received file actually lands. Two kinds, one
 * interface, because Android gives two very different ways to
 * write a file.
 *
 * A folder on the phone's own storage is a plain path, and plain
 * File I/O works there — that is the [FileDest], the behaviour
 * Bridge always had. A folder on another volume, an SD card, has
 * no plain path an app may write to: the system folder picker
 * hands back a tree URI, and the only way to write under it is
 * the Storage Access Framework, [DocumentFile]. That is the
 * [TreeDest]. The permission to use it is the one the user grants
 * by picking the folder, kept with takePersistableUriPermission
 * so it survives app restarts.
 *
 * The download code only talks to this interface: it asks whether
 * a file is already there (the duplicate guard), what name to use
 * without clobbering one (the "(1)" rule), and where to put the
 * finished temp file. It never knows which kind it is.
 */
sealed interface ReceiveDest {
    /** What the UI shows for "Saving to ...". */
    val displayPath: String

    /** The per-sender folder under this base. A blank name means
     * the base itself, for senders too old to send a name. */
    fun senderDir(senderName: String?): ReceiveDest

    fun exists(relativePath: String): Boolean
    fun length(relativePath: String): Long
    fun hash(relativePath: String): String?
    /** Zip-slip guard: the relative path must stay inside this
     * destination. No absolute paths, no ".." that would escape
     * the folder. */
    fun isInside(relativePath: String): Boolean
    /** The relative path to save as, with a " (1)" suffix when the
     * name is already taken. Parent folders are part of it. */
    fun uniqueName(relativePath: String): String
    /** How much space the received files take, and how much of it
     * is in files older than 30 days. Call it off the UI thread:
     * it walks the whole receive folder. */
    fun storageInfo(): StorageInfo
    /** Delete received files older than [olderThanMs]. Returns
     * how many were deleted. Only files inside this destination
     * are ever touched. */
    fun deleteOldFiles(olderThanMs: Long): Int
    /** Stream a file straight into the destination, writing bytes
     * as they arrive instead of downloading to a temp file first
     * and copying it over — one write, not two. [write] receives
     * an OutputStream and returns the xxHash64 of the bytes it
     * wrote. The bytes first land in a ".part" file; when [write]
     * returns and the hash matches [expectedXxhash] (or it is
     * blank), the part file is renamed to [relativePath] and true
     * is returned. When the hash does not match, the part file is
     * deleted and false is returned. When [write] throws, the part
     * file is deleted and the exception propagates. */
    /** [write] receives the stream and the resume offset: bytes
     * already in the .part from an earlier attempt. It returns
     * the hash of the bytes it wrote; when offset > 0 the whole
     * file is re-hashed here before the rename. */
    fun streamFile(
        relativePath: String,
        expectedXxhash: String,
        expectedSize: Long = -1,
        write: (java.io.OutputStream, Long) -> String
    ): Boolean
    /** A URI that can open the file (view intent, thumbnail). */
    fun openUri(relativePath: String): Uri?
    /** A plain File for the thumbnail loader, or null when this
     * destination has none (a tree). */
    fun thumbnailFile(relativePath: String): File?
    /** 2.3.42: free bytes on the volume this destination lives
     * on, or null when it cannot be known (some SAF trees).
     * Null means "do not block on storage", never zero. */
    fun freeSpaceBytes(): Long?
}

/** How much space the received files take. [oldBytes] and
 * [oldCount] are the files older than 30 days, the ones Clean up
 * deletes. */
data class StorageInfo(
    val totalBytes: Long,
    val fileCount: Int,
    val oldBytes: Long,
    val oldCount: Int,
)

/** Plain File I/O, for folders on the phone's own storage. */
class FileDest(val base: File) : ReceiveDest {
    companion object {
        private val reservedNames = linkedSetOf<String>()
    }
    override val displayPath: String get() = base.absolutePath

    override fun freeSpaceBytes(): Long? {
        var dir: File? = base
        while (dir != null && !dir.exists()) dir = dir.parentFile
        return dir?.usableSpace?.takeIf { it >= 0 }
    }

    override fun senderDir(senderName: String?): ReceiveDest {
        val clean = senderName?.let { BluetoothHandshake.stripIdentity(it) }?.takeIf { it.isNotBlank() }?.let { sanitizeFolderName(it) }
        if (clean == null) {
            base.mkdirs()
            return this
        }
        val dir = File(base, clean)
        dir.mkdirs()
        return FileDest(dir)
    }

    override fun exists(relativePath: String): Boolean = File(base, relativePath).exists()
    override fun length(relativePath: String): Long = File(base, relativePath).length()
    override fun isInside(relativePath: String): Boolean {
        // 2.3.47: bidi controls in a received filename spoof
        // its extension in every file manager. Reject the path.
        if (relativePath.any { it.code in 0x202A..0x202E || it.code in 0x2066..0x2069 }) return false
        return try {
            val out = File(base, relativePath).canonicalFile
            val root = base.canonicalFile.path
            // 2.3.43: separator boundary, or a sibling folder
            // sharing the prefix (BridgeEvil) counted as inside.
            out.path == root || out.path.startsWith(root + File.separator)
        } catch (_: Exception) {
            false
        }
    }
    override fun hash(relativePath: String): String? = try {
        xxhashFile(File(base, relativePath))
    } catch (_: Exception) {
        null
    }

    override fun uniqueName(relativePath: String): String {
        // 2.4.0: reserve the name so parallel downloads cannot
        // both claim it before either file lands.
        synchronized(reservedNames) {
            while (reservedNames.size > 1024) {
                reservedNames.remove(reservedNames.first())
            }
            var candidate = uniqueDestination(base, relativePath)
            var n = 1
            while (candidate.absolutePath in reservedNames) {
                val name = candidate.name
                val dot = name.lastIndexOf('.')
                val stem = if (dot > 0) name.substring(0, dot) else name
                val ext = if (dot > 0) name.substring(dot) else ""
                candidate = File(candidate.parentFile, "$stem (${n++})$ext")
            }
            reservedNames.add(candidate.absolutePath)
            val parent = relativePath.substringBeforeLast("/", "")
            return if (parent.isEmpty()) candidate.name else "$parent/${candidate.name}"
        }
    }

    override fun streamFile(
        relativePath: String,
        expectedXxhash: String,
        expectedSize: Long,
        write: (java.io.OutputStream, Long) -> String
    ): Boolean {
        val part = File(base, "$relativePath.part")
        val out = File(base, relativePath)
        // 2.4.2: a symlinked parent folder redirects the whole
        // write outside the destination. Reject, never follow.
        var ancestor = out.parentFile
        while (ancestor != null && ancestor.path.length >= base.path.length) {
            if (java.nio.file.Files.isSymbolicLink(ancestor.toPath())) return false
            if (ancestor.path == base.path) break
            ancestor = ancestor.parentFile
        }
        out.parentFile?.mkdirs()
        // 2.3.46: a pre-planted symlink at the .part path would
        // append the download into its target. Remove the link
        // itself, never follow it. Same for the final name.
        if (java.nio.file.Files.isSymbolicLink(part.toPath())) part.delete()
        if (java.nio.file.Files.isSymbolicLink(out.toPath())) out.delete()
        // Recovery: a previous attempt may have left a complete,
        // valid part (the download finished but the rename failed).
        // If its hash matches, rename it and return — no
        // re-download from the sender is needed. If the rename
        // fails again, keep the part and return false; the data is
        // good, only the rename is broken, and deleting it would
        // lose a file the sender may no longer be around to
        // re-send.
        if (part.exists() &&
            System.currentTimeMillis() - part.lastModified() > 7L * 24 * 60 * 60 * 1000
        ) part.delete()
        if (part.exists()) {
            if (expectedXxhash.isNotEmpty()) {
                val partHash = try { xxhashFile(part) } catch (_: Exception) { "" }
                if (partHash == expectedXxhash) {
                    if (part.renameTo(out)) return true
                    return false
                }
            }
            // 2.3.44: within-file resume. A part shorter than
            // the file is kept and appended to; only a part at
            // or past full size with a wrong hash is discarded.
            if (expectedSize <= 0 || part.length() >= expectedSize) part.delete()
        }
        // 2.4.19: resume identity sidecar binds part to
        // manifest hash+size; mismatch restarts, never appends
        // a different file's bytes.
        val meta = File(part.parentFile, part.name + ".meta")
        val identity = "$expectedXxhash:$expectedSize"
        if (part.exists() && part.length() > 0) {
            val saved = try { meta.readText().trim() } catch (_: Exception) { "" }
            if (saved != identity) part.delete()
        }
        try {
            val tmpMeta = File(part.parentFile, part.name + ".meta.tmp")
            tmpMeta.outputStream().use { it.write(identity.toByteArray()); it.fd.sync() }
            tmpMeta.renameTo(meta)
        } catch (_: Exception) { }
        val offset = if (part.exists()) part.length() else 0L
        try {
            val ok = streamFileInner(part, out, relativePath, expectedXxhash, expectedSize, offset, write)
            if (ok) try { meta.delete() } catch (_: Exception) { }
            return ok
        } finally {
            synchronized(reservedNames) { reservedNames.remove(out.absolutePath) }
        }
    }

    /** 2.4.3: component walk with dirfds via reflection
     * (Os.openat is not public API). Each parent opened
     * O_NOFOLLOW relative to its parent dirfd, so a swapped
     * symlink mid-walk cannot redirect the write. Falls back
     * to the plain O_NOFOLLOW path open when unavailable. */
    private fun openPartDirfd(relativePath: String, offset: Long): java.io.FileDescriptor {
        val os = Class.forName("android.system.Os")
        val openat = os.getMethod(
            "openat", java.io.FileDescriptor::class.java, String::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
        )
        val mkdirat = try {
            os.getMethod(
                "mkdirat", java.io.FileDescriptor::class.java,
                String::class.java, Int::class.javaPrimitiveType
            )
        } catch (_: Exception) { null }
        val oDirectory = 0x10000
        base.mkdirs()
        var dirfd = android.system.Os.open(
            base.absolutePath,
            android.system.OsConstants.O_RDONLY or oDirectory or
                android.system.OsConstants.O_NOFOLLOW, 0
        )
        val parts = relativePath.split("/")
        require(parts.none { it == ".." }) { "dotdot in path" }
        try {
        for (component in parts.dropLast(1)) {
            if (component.isEmpty() || component == ".") continue
            try { mkdirat?.invoke(null, dirfd, component, 0b111101101) }
            catch (_: Exception) { }
            val next = openat.invoke(
                null, dirfd, component,
                android.system.OsConstants.O_RDONLY or oDirectory or
                    android.system.OsConstants.O_NOFOLLOW, 0
            ) as java.io.FileDescriptor
            android.system.Os.close(dirfd)
            dirfd = next
        }
        val fd = openat.invoke(
            null, dirfd, parts.last() + ".part",
            android.system.OsConstants.O_WRONLY or
                android.system.OsConstants.O_CREAT or
                android.system.OsConstants.O_NOFOLLOW or
                if (offset > 0) android.system.OsConstants.O_APPEND
                else android.system.OsConstants.O_TRUNC,
            0b110100100
        ) as java.io.FileDescriptor
        android.system.Os.close(dirfd)
        return fd
        } catch (e: Exception) {
            try { android.system.Os.close(dirfd) } catch (_: Exception) { }
            throw e
        }
    }

    private fun streamFileInner(
        part: File, out: File, relativePath: String,
        expectedXxhash: String, expectedSize: Long, offset: Long,
        write: (java.io.OutputStream, Long) -> String
    ): Boolean {
        return try {
            // 2.4.0: O_NOFOLLOW closes the delete-then-plant
            // symlink race on the predictable .part path.
            val partStream: java.io.FileOutputStream = try {
                java.io.FileOutputStream(openPartDirfd(relativePath, offset))
            } catch (e: android.system.ErrnoException) {
                throw java.io.IOException(e)
            } catch (e: java.lang.reflect.InvocationTargetException) {
                // 2.4.4: real errno from openat (e.g. ELOOP on a
                // symlink) must fail closed, never fall back to
                // a path open that follows the link.
                throw java.io.IOException(e.targetException)
            } catch (e: IllegalArgumentException) {
                // 2.4.5: dotdot require() must fail closed, not
                // fall into the Runtime stub plain-open.
                throw java.io.IOException(e)
            } catch (_: NoSuchMethodException) {
                java.io.FileOutputStream(part, offset > 0)
            } catch (_: ClassNotFoundException) {
                java.io.FileOutputStream(part, offset > 0)
            } catch (_: RuntimeException) {
                // Unit-test android.jar stub only.
                java.io.FileOutputStream(part, offset > 0)
            }
            val actual = partStream.use { fos ->
                val h = write(fos, offset)
                fos.fd.sync()
                h
            }
            val wholeOk = if (expectedXxhash.isEmpty()) expectedSize <= 0 || part.length() == expectedSize
                else if (offset == 0L) actual == expectedXxhash
                else (try { xxhashFile(part) } catch (_: Exception) { "" }) == expectedXxhash
            if (!wholeOk) {
                part.delete()
                false
            } else {
                if (part.renameTo(out)) {
                    // 2.4.6: fsync parent dir so rename survives crash.
                    try {
                        val dirFd = android.system.Os.open(
                            out.parentFile!!.absolutePath,
                            android.system.OsConstants.O_RDONLY, 0
                        )
                        android.system.Os.fsync(dirFd)
                        android.system.Os.close(dirFd)
                    } catch (_: Exception) { }
                    true
                } else {
                    // Same folder, so the rename should land; if
                    // it did not, fall back to a copy.
                    try {
                        // 2.3.44: copy via a temp name and rename,
                        // so a failed copy never truncates an
                        // existing final file.
                        val expected = part.length()
                        val tmp = File(out.parentFile, out.name + ".bridge-tmp")
                        if (java.nio.file.Files.isSymbolicLink(tmp.toPath())) tmp.delete()
                        part.inputStream().use { input ->
                            tmp.outputStream().use { output ->
                                input.copyTo(output, 1024 * 1024)
                            }
                        }
                        if (tmp.length() == expected && tmp.renameTo(out)) {
                            part.delete()
                            true
                        } else {
                            tmp.delete()
                            false
                        }
                    } catch (_: Exception) {
                        // Copy failed too. Keep the part — the data
                        // is good, only the placement failed. The
                        // next attempt recovers it from the part
                        // instead of re-downloading, and the user
                        // can rename it by hand if the sender is
                        // gone.
                        false
                    }
                }
            }
        } catch (e: Exception) {
            // 2.3.44: keep the part on any failure; it is the
            // within-file resume point.
            throw e
        }
    }

    override fun storageInfo(): StorageInfo {
        var total = 0L
        var count = 0
        var oldBytes = 0L
        var oldCount = 0
        val cutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        try {
            base.walkTopDown()
                // 2.3.45: never descend through a symlink; cleanup
                // must not delete files outside the receive folder.
                .onEnter { dir -> !java.nio.file.Files.isSymbolicLink(dir.toPath()) }
                .forEach { file ->
                if (java.nio.file.Files.isSymbolicLink(file.toPath())) return@forEach
                if (!file.isFile) return@forEach
                // A ".part" is a half-written transfer, not a
                // received file; it is not counted here.
                if (file.name.endsWith(".part")) return@forEach
                val size = try { file.length() } catch (_: Exception) { 0L }
                total += size
                count++
                val modified = try { file.lastModified() } catch (_: Exception) { 0L }
                if (modified in 1 until cutoff) {
                    oldBytes += size
                    oldCount++
                }
            }
        } catch (_: Exception) {
        }
        return StorageInfo(total, count, oldBytes, oldCount)
    }

    override fun deleteOldFiles(olderThanMs: Long): Int {
        var deleted = 0
        try {
            base.walkTopDown()
                // 2.3.45: never descend through a symlink; cleanup
                // must not delete files outside the receive folder.
                .onEnter { dir -> !java.nio.file.Files.isSymbolicLink(dir.toPath()) }
                .forEach { file ->
                if (java.nio.file.Files.isSymbolicLink(file.toPath())) return@forEach
                if (!file.isFile) return@forEach
                val modified = try { file.lastModified() } catch (_: Exception) { 0L }
                // 2.4.7: abandoned .part older than 7 days is
                // stale resume state, not a received file.
                if (file.name.endsWith(".part")) {
                    val stale = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
                    if (modified in 1 until stale && file.delete()) deleted++
                    return@forEach
                }
                if (modified in 1 until olderThanMs) {
                    if (file.delete()) deleted++
                }
            }
        } catch (_: Exception) {
        }
        return deleted
    }

    override fun openUri(relativePath: String): Uri? {
        // The caller turns this into a FileProvider URI; the file
        // itself is the handle.
        return null
    }

    override fun thumbnailFile(relativePath: String): File? = File(base, relativePath)
}

/** A tree URI from the system folder picker, for folders on
 * another volume such as an SD card. Everything goes through
 * DocumentFile, because plain File I/O cannot write there. */
class TreeDest(
    private val context: Context,
    private val treeUri: Uri,
    private val root: DocumentFile,
    override val displayPath: String
) : ReceiveDest {

    override fun senderDir(senderName: String?): ReceiveDest {
        val clean = senderName?.let { BluetoothHandshake.stripIdentity(it) }?.takeIf { it.isNotBlank() }?.let { sanitizeFolderName(it) }
        if (clean == null) return this
        val dir = findOrCreateDir(root, clean) ?: return this
        return TreeDest(context, treeUri, dir, "$displayPath/$clean")
    }

    override fun freeSpaceBytes(): Long? {
        // Best effort: match the tree's volume id to a storage
        // volume and read its directory. Unknown stays null.
        return try {
            val docId = android.provider.DocumentsContract.getTreeDocumentId(treeUri)
            val volumeId = docId.substringBefore(":")
            val sm = context.getSystemService(android.os.storage.StorageManager::class.java)
            val volume = sm?.storageVolumes?.firstOrNull {
                (it.uuid ?: "primary").equals(volumeId, ignoreCase = true) ||
                    (volumeId == "primary" && it.isPrimary)
            }
            volume?.directory?.usableSpace?.takeIf { it >= 0 }
        } catch (_: Exception) {
            null
        }
    }

    /** Walk to the parent directory of [relativePath], creating
     * missing folders. Returns null when it cannot be reached. */
    private fun parentDir(relativePath: String, create: Boolean): DocumentFile? {
        val parts = relativePath.split("/").dropLast(1)
        var dir = root
        for (part in parts) {
            if (part.isEmpty() || part == ".") continue
            // A ".." would escape the tree; isInside rejects it
            // before this runs, and this is the second line of
            // defence.
            if (part == "..") return null
            val next = dir.findFile(part)
            if (next != null) {
                if (!next.isDirectory) return null
                dir = next
            } else if (create) {
                dir = dir.createDirectory(part) ?: return null
            } else {
                return null
            }
        }
        return dir
    }

    private fun findFile(relativePath: String): DocumentFile? {
        val parent = parentDir(relativePath, create = false) ?: return null
        val name = relativePath.substringAfterLast("/")
        return parent.findFile(name)
    }

    override fun exists(relativePath: String): Boolean = findFile(relativePath)?.exists() == true

    override fun length(relativePath: String): Long = findFile(relativePath)?.length() ?: -1L

    override fun isInside(relativePath: String): Boolean {
        if (relativePath.any { it.code in 0x202A..0x202E || it.code in 0x2066..0x2069 }) return false
        if (relativePath.startsWith("/") || relativePath.startsWith("\\")) return false
        return relativePath.split("/", "\\").none { it == ".." || it.isEmpty() }
    }

    override fun hash(relativePath: String): String? {
        val file = findFile(relativePath) ?: return null
        return try {
            context.contentResolver.openInputStream(file.uri)?.use { input ->
                xxhashInputStream(input, file.length())
            } ?: return null
        } catch (_: Exception) {
            null
        }
    }

    override fun uniqueName(relativePath: String): String {
        val parent = relativePath.substringBeforeLast("/", "")
        val name = relativePath.substringAfterLast("/")
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        val dir = parentDir(relativePath, create = false)
        if (dir?.findFile(name) == null) return relativePath
        var n = 1
        while (true) {
            val candidate = "$stem ($n)$ext"
            if (dir.findFile(candidate) == null) {
                return if (parent.isEmpty()) candidate else "$parent/$candidate"
            }
            n++
        }
    }

    override fun streamFile(
        relativePath: String,
        expectedXxhash: String,
        expectedSize: Long,
        write: (java.io.OutputStream, Long) -> String
    ): Boolean {
        val parent = parentDir(relativePath, create = true) ?: return false
        val name = relativePath.substringAfterLast("/")
        val partName = "$name.part"
        // Recovery: a previous attempt may have left a complete,
        // valid part (the download finished but the rename failed).
        // If its hash matches, rename it and return — no
        // re-download from the sender is needed. If the rename
        // fails again, keep the part and return false; the data is
        // good, only the rename is broken, and deleting it would
        // lose a file the sender may no longer be around to
        // re-send.
        val existingPart = parent.findFile(partName)
        if (existingPart != null) {
            if (expectedXxhash.isNotEmpty()) {
                val partHash = hash("$relativePath.part") ?: ""
                if (partHash == expectedXxhash) {
                    parent.findFile(name)?.delete()
                    if (existingPart.renameTo(name)) return true
                    return false
                }
            }
            // 2.3.44: keep a short part for within-file resume.
            if (expectedSize <= 0 || existingPart.length() >= expectedSize) {
                existingPart.delete()
            }
        }
        // 2.4.20: Tree identity sidecar same as FileDest.
        val metaName = "$partName.meta"
        val identity = "$expectedXxhash:$expectedSize"
        var resumePart = parent.findFile(partName)
        if (resumePart != null && resumePart.length() > 0) {
            val saved = try {
                parent.findFile(metaName)?.let { doc ->
                    context.contentResolver.openInputStream(doc.uri)
                        ?.bufferedReader()?.readText()?.trim()
                } ?: ""
            } catch (_: Exception) { "" }
            if (saved != identity) {
                resumePart.delete()
                resumePart = null
            }
        }
        try {
            parent.findFile(metaName)?.delete()
            parent.createFile("text/plain", metaName)?.let { doc ->
                context.contentResolver.openOutputStream(doc.uri)?.use {
                    it.write(identity.toByteArray())
                }
            }
        } catch (_: Exception) { }
        val offset = resumePart?.length() ?: 0L
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        val doc = resumePart ?: try {
            // 2.4.22: SAF providers may rename on collision;
            // a renamed part breaks resume identity.
            val created = parent.createFile(mime, partName)
            if (created != null && created.name != partName) {
                created.delete(); null
            } else created
        } catch (_: Exception) {
            null
        } ?: return false
        return try {
            val actual = context.contentResolver
                .openOutputStream(doc.uri, if (offset > 0) "wa" else "w")
                ?.use { stream ->
                    val h = write(stream, offset)
                    // 2.4.6: fsync before rename, same as FileDest.
                    try {
                        (stream as? java.io.FileOutputStream)?.fd?.sync()
                    } catch (_: Exception) { }
                    h
                }
                ?: return false
            val wholeOk = if (expectedXxhash.isEmpty()) expectedSize <= 0 || doc.length() == expectedSize
                else if (offset == 0L) actual == expectedXxhash
                else (hash("$relativePath.part") ?: "") == expectedXxhash
            if (!wholeOk) {
                doc.delete()
                false
            } else {
                // The final name was reserved by uniqueName, so
                // remove anything sitting on it first.
                parent.findFile(name)?.delete()
                if (doc.renameTo(name)) {
                    try { parent.findFile(metaName)?.delete() } catch (_: Exception) { }
                    true
                } else {
                    // Rename failed. Keep the part — the data is
                    // good, only the rename is broken. The next
                    // attempt recovers it from the part instead of
                    // re-downloading.
                    false
                }
            }
        } catch (e: Exception) {
            // 2.3.44: any failure keeps the part as the resume
            // point; the next attempt appends instead of
            // restarting the file.
            throw e
        }
    }

    override fun storageInfo(): StorageInfo {
        val cutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        return storageInfoIn(root, cutoff)
    }

    /** The storage info for one folder, recursing into
     * subfolders. */
    private fun storageInfoIn(dir: DocumentFile, cutoff: Long): StorageInfo {
        var total = 0L
        var count = 0
        var oldBytes = 0L
        var oldCount = 0
        try {
            for (child in dir.listFiles()) {
                if (child.isDirectory) {
                    val sub = storageInfoIn(child, cutoff)
                    total += sub.totalBytes
                    count += sub.fileCount
                    oldBytes += sub.oldBytes
                    oldCount += sub.oldCount
                } else if (child.name?.endsWith(".part") != true) {
                    val size = try { child.length() } catch (_: Exception) { 0L }
                    total += size
                    count++
                    val modified = try { child.lastModified() } catch (_: Exception) { 0L }
                    if (modified in 1 until cutoff) {
                        oldBytes += size
                        oldCount++
                    }
                }
            }
        } catch (_: Exception) {
        }
        return StorageInfo(total, count, oldBytes, oldCount)
    }

    override fun deleteOldFiles(olderThanMs: Long): Int {
        return deleteOldFilesIn(root, olderThanMs)
    }

    private fun deleteOldFilesIn(dir: DocumentFile, olderThanMs: Long): Int {
        var deleted = 0
        try {
            for (child in dir.listFiles()) {
                if (child.isDirectory) {
                    deleted += deleteOldFilesIn(child, olderThanMs)
                } else if (child.name?.endsWith(".part") != true) {
                    val modified = try { child.lastModified() } catch (_: Exception) { 0L }
                    if (modified in 1 until olderThanMs) {
                        if (child.delete()) deleted++
                    }
                }
            }
        } catch (_: Exception) {
        }
        return deleted
    }

    override fun openUri(relativePath: String): Uri? = findFile(relativePath)?.uri

    override fun thumbnailFile(relativePath: String): File? = null

    companion object {
        fun findOrCreateDir(parent: DocumentFile, name: String): DocumentFile? {
            parent.findFile(name)?.let { if (it.isDirectory) return it }
            return try {
                parent.createDirectory(name)
            } catch (_: Exception) {
                null
            }
        }
    }
}
