package dev.idebugger.bridge.transfer

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 2.2.15: thumbnails for the Send and Receive file lists. Images,
 * videos, PDFs and APKs get a real preview; anything else falls
 * back to the generic file icon the rows already used.
 * 2.2.17: audio files get a thumbnail too, when they have embedded
 * album art — the cover the music app shows. A song without
 * embedded art falls back to the music icon. Archives, documents,
 * spreadsheets and presentations get their own type icon in the
 * rows, so a zip reads as a zip instead of a generic file.
 *
 * Fast on purpose: every source is decoded down to the small size
 * the row actually shows (no full-size bitmap ever exists), the
 * work runs on Dispatchers.IO so the UI thread never waits for a
 * decode, and each result is kept in an in-memory LRU cache keyed
 * by path + last-modified, so scrolling back never re-decodes.
 * A row loads its thumbnail only when it is composed, so a long
 * list does not decode everything up front — and a failed decode
 * just means the generic icon, never a crash or a blank row.
 */
object Thumbnails {
    enum class Kind { IMAGE, VIDEO, PDF, APK, AUDIO, ARCHIVE, DOCUMENT, SPREADSHEET, PRESENTATION, OTHER }

    fun kindFor(path: String): Kind {
        val ext = path.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif" -> Kind.IMAGE
            "mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v" -> Kind.VIDEO
            "pdf" -> Kind.PDF
            "apk", "apks" -> Kind.APK
            "mp3", "wav", "flac", "ogg", "m4a", "aac", "opus", "wma" -> Kind.AUDIO
            "zip", "rar", "7z", "tar", "gz", "bz2", "xz" -> Kind.ARCHIVE
            "doc", "docx", "txt", "md", "rtf", "odt" -> Kind.DOCUMENT
            "xls", "xlsx", "csv", "ods" -> Kind.SPREADSHEET
            "ppt", "pptx", "odp" -> Kind.PRESENTATION
            else -> Kind.OTHER
        }
    }

    // ~100 small thumbnails. Keyed by path + last-modified, so a
    // replaced file never shows a stale preview.
    private val cache = object : LruCache<String, Bitmap>(
        ((Runtime.getRuntime().maxMemory() / 16).coerceAtMost(8 * 1024 * 1024)).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    // 2.3.35: at most 2 decodes at once. A fast scroll composes
    // dozens of rows in a burst, and each one fires a decode
    // (disk read + image/video/PDF decode). Without a cap they all
    // run together and the scroll stutters on IO. With the cap the
    // extras wait, and a row that scrolled off meanwhile is
    // cancelled while it waits, so it never decodes at all.
    private val decodeSlots = Semaphore(2)

    private fun cacheKey(file: File): String = "${file.absolutePath}:${file.lastModified()}"

    /** The cached thumbnail for [file], or null. Synchronous, no
     * IO — the rows peek first so a row scrolling back shows its
     * thumbnail at once instead of waiting out the load delay. */
    fun peek(file: File): Bitmap? = cache.get(cacheKey(file))

    /** The cached thumbnail for a content URI, or null. */
    fun peekUri(uri: android.net.Uri): Bitmap? = cache.get("uri:$uri")

    /** The thumbnail for [file], or null when it has none (wrong
     * type, or the decode failed). Runs on Dispatchers.IO. */
    suspend fun load(context: Context, file: File, sizePx: Int): Bitmap? = withContext(Dispatchers.IO) {
        if (!file.isFile || !file.canRead()) return@withContext null
        val key = cacheKey(file)
        cache.get(key)?.let { return@withContext it }
        val bitmap = decodeSlots.withPermit {
            try {
                when (kindFor(file.name)) {
                    Kind.IMAGE -> loadImage(file, sizePx)
                    Kind.VIDEO -> loadVideo(file, sizePx)
                    Kind.PDF -> loadPdf(file, sizePx)
                    Kind.APK -> loadApkIcon(context, file, sizePx)
                    Kind.AUDIO -> loadAudio(file, sizePx)
                    Kind.ARCHIVE, Kind.DOCUMENT, Kind.SPREADSHEET, Kind.PRESENTATION, Kind.OTHER -> null
                }
            } catch (e: Exception) {
                null
            }
        }
        if (bitmap != null) cache.put(key, bitmap)
        bitmap
    }

    /** The thumbnail for a file addressed by a content URI — a file
     * on an SD card tree, which has no plain path. [fileName] is
     * the file's name, used only to tell the kind. Images and
     * videos decode from the URI; PDFs render page 0 from its file
     * descriptor; APKs have no icon without a real file, so they
     * fall back to the type icon. Runs on Dispatchers.IO. */
    suspend fun loadUri(context: Context, uri: android.net.Uri, fileName: String, sizePx: Int): Bitmap? = withContext(Dispatchers.IO) {
        val key = "uri:$uri"
        cache.get(key)?.let { return@withContext it }
        val bitmap = decodeSlots.withPermit {
            try {
                when (kindFor(fileName)) {
                    Kind.IMAGE -> loadImageUri(context, uri, sizePx)
                    Kind.VIDEO -> loadVideoUri(context, uri, sizePx)
                    Kind.PDF -> loadPdfUri(context, uri, sizePx)
                    Kind.AUDIO -> loadAudioUri(context, uri, sizePx)
                    Kind.APK, Kind.ARCHIVE, Kind.DOCUMENT, Kind.SPREADSHEET, Kind.PRESENTATION, Kind.OTHER -> null
                }
            } catch (e: Exception) {
                null
            }
        }
        if (bitmap != null) cache.put(key, bitmap)
        bitmap
    }

    /** The embedded album art of an audio file, decoded down to
     * about [sizePx]. A song without embedded art returns null,
     * and the row falls back to the music icon. */
    private fun loadAudio(file: File, sizePx: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val art = retriever.embeddedPicture ?: return null
            decodeArt(art, sizePx)
        } catch (e: Exception) {
            null
        } finally {
            try { retriever.release() } catch (_: Exception) { }
        }
    }

    /** The same, for a file addressed by a content URI. */
    private fun loadAudioUri(context: Context, uri: android.net.Uri, sizePx: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val art = retriever.embeddedPicture ?: return null
            decodeArt(art, sizePx)
        } catch (e: Exception) {
            null
        } finally {
            try { retriever.release() } catch (_: Exception) { }
        }
    }

    /** Decode embedded art bytes down to about [sizePx]. Sampling
     * first means a 2000 px cover never becomes a 2000 px
     * bitmap. */
    private fun decodeArt(art: ByteArray, sizePx: Int): Bitmap? {
        // 2.4.14: hostile embedded art cap.
        if (art.size > 8 * 1024 * 1024) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(art, 0, art.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if (bounds.outWidth > 20000 || bounds.outHeight > 20000) return null
        var sample = 1
        val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxSide / sample > sizePx) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(art, 0, art.size, opts)
    }

    /** Decode the image sampled down to about [sizePx], then rotate
     * it upright from its EXIF orientation. On API 29+ the system's
     * own thumbnailer does this (hardware decoder, EXIF handled,
     * downscaled in one step); below that, the manual path.
     * Sampling first means a 12 MP photo never becomes a 12 MP
     * bitmap. */
    private fun loadImage(file: File, sizePx: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                ThumbnailUtils.createImageThumbnail(
                    file, Size(sizePx, sizePx), null
                )?.let { return it }
            } catch (e: Exception) {
                // Fall through to the manual decode below.
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if (bounds.outWidth > 20000 || bounds.outHeight > 20000) return null
        var sample = 1
        val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxSide / sample > sizePx) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        return rotateForExif(file, decoded)
    }

    private fun rotateForExif(file: File, bitmap: Bitmap): Bitmap {
        val orientation = try {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            )
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return bitmap
        val matrix = Matrix().apply { postRotate(degrees) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated != bitmap) bitmap.recycle()
        return rotated
    }

    /** An image addressed by a content URI (an SD card tree).
     * The bytes are read once, decoded sampled, and rotated from
     * their EXIF orientation. On API 29+ the system's own
     * loadThumbnail is tried first. */
    private fun loadImageUri(context: Context, uri: android.net.Uri, sizePx: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                context.contentResolver.loadThumbnail(
                    uri, Size(sizePx, sizePx), null
                )?.let { return it }
            } catch (e: Exception) {
                // Fall through to the manual decode below.
            }
        }
        val bytes = try {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (e: Exception) {
            null
        } ?: return null
        val decoded = decodeSampledBytes(bytes, sizePx) ?: return null
        val orientation = try {
            ExifInterface(java.io.ByteArrayInputStream(bytes)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
            )
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return decoded
        val matrix = Matrix().apply { postRotate(degrees) }
        val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        if (rotated != decoded) decoded.recycle()
        return rotated
    }

    /** A representative frame of the video — NOT the first frame.
     * The first frame is often black (fade-in, the camera still
     * starting), which is why a first-frame thumbnail is usually a
     * black square. File managers and the system thumbnailer do
     * not use it either. Android's own docs say a representative
     * frame "isn't always as straightforward as picking the first
     * frame", and Media3's FrameExtractor.getThumbnail() uses a
     * heuristic to find a good position, falling back to the start
     * only when it finds nothing better.
     *
     * On API 29+ the system's own thumbnailer does this for us:
     * ThumbnailUtils.createVideoThumbnail decodes the
     * representative frame (the largest keyframe, via the
     * hardware decoder) in one call. Below that, the manual path
     * does the same job: first the embedded thumbnail many videos
     * carry (phone recordings especially) — it is free, no decode,
     * and it is the frame the camera app chose. Otherwise a frame
     * from a bit into the video (10% in, then 25%, then 50%) and
     * keep the first one that is not (nearly) all black. The seek
     * uses OPTION_CLOSEST_SYNC, so it lands on the nearest
     * keyframe instead of decoding every frame up to the target,
     * which keeps it fast. */
    private fun loadVideo(file: File, sizePx: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                ThumbnailUtils.createVideoThumbnail(
                    file, Size(sizePx, sizePx), null
                )?.let { return it }
            } catch (e: Exception) {
                // Fall through to the manual path below.
            }
        }
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            return loadVideoFromRetriever(retriever, sizePx)
        } finally {
            try { retriever.release() } catch (e: Exception) { }
        }
    }

    /** A representative frame from a video addressed by a content
     * URI (an SD card tree). On API 29+ the system's own
     * loadThumbnail does it; below that, the same manual
     * embedded-then-positions path as a plain file. */
    private fun loadVideoUri(context: Context, uri: android.net.Uri, sizePx: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                context.contentResolver.loadThumbnail(
                    uri, Size(sizePx, sizePx), null
                )?.let { return it }
            } catch (e: Exception) {
                // Fall through to the manual path below.
            }
        }
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            return loadVideoFromRetriever(retriever, sizePx)
        } finally {
            try { retriever.release() } catch (e: Exception) { }
        }
    }

    /** The manual representative-frame path, shared by the file
     * and URI loaders: the embedded thumbnail first, then a frame
     * from inside the video, keeping the first one that is not
     * (nearly) all black. */
    private fun loadVideoFromRetriever(retriever: MediaMetadataRetriever, sizePx: Int): Bitmap? {
        // 1. Embedded thumbnail, when the file has one.
        retriever.embeddedPicture?.let { bytes ->
            decodeSampledBytes(bytes, sizePx)?.let { return it }
        }
        // 2. A frame from inside the video, not the first one.
        val durationUs = retriever.extractMetadata(
            MediaMetadataRetriever.METADATA_KEY_DURATION
        )?.toLongOrNull()?.times(1000) ?: 0L
        val positions = if (durationUs > 0) {
            listOf(0.10, 0.25, 0.50).map { (durationUs * it).toLong() }
        } else {
            listOf(1_000_000L)
        }
        var fallback: Bitmap? = null
        for (posUs in positions) {
            val frame = frameAt(retriever, posUs, sizePx) ?: continue
            if (fallback == null) fallback = frame
            if (!isMostlyBlack(frame)) {
                if (frame !== fallback) fallback?.recycle()
                return frame
            }
            // Black frame: keep looking, but hold on to the
            // first one as a fallback in case they all are.
            if (frame !== fallback) frame.recycle()
        }
        return fallback
    }

    /** One frame at [timeUs], scaled down to [sizePx].
     * getScaledFrameAtTime does the scaling inside the retriever
     * on API 27+; older devices get the full frame and scale it
     * here. */
    private fun frameAt(retriever: MediaMetadataRetriever, timeUs: Long, sizePx: Int): Bitmap? {
        val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(
                timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, sizePx, sizePx
            )
        } else {
            retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } ?: return null
        if (frame.width <= sizePx && frame.height <= sizePx) return frame
        val scale = sizePx.toFloat() / maxOf(frame.width, frame.height)
        val scaled = Bitmap.createScaledBitmap(
            frame,
            (frame.width * scale).toInt().coerceAtLeast(1),
            (frame.height * scale).toInt().coerceAtLeast(1),
            true
        )
        if (scaled != frame) frame.recycle()
        return scaled
    }

    /** Decode image bytes sampled down to about [sizePx]. */
    private fun decodeSampledBytes(bytes: ByteArray, sizePx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxSide / sample > sizePx) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    /** True when the frame is (nearly) all black: sample a grid of
     * pixels and average their brightness. A fade-in or a camera
     * that has not started yet scores near zero. */
    private fun isMostlyBlack(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return true
        var total = 0L
        var count = 0
        val stepX = maxOf(1, w / 10)
        val stepY = maxOf(1, h / 10)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val pixel = bitmap.getPixel(x, y)
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                total += (r * 299 + g * 587 + b * 114) / 1000
                count++
                x += stepX
            }
            y += stepY
        }
        if (count == 0) return true
        return (total / count) < 12
    }

    /** Page 0 of the PDF, rendered at the size the row shows.
     * PdfRenderer draws straight into the small bitmap, so there
     * is no full-page render to throw away. */
    private fun loadPdf(file: File, sizePx: Int): Bitmap? {
        var fd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        try {
            fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(fd)
            if (renderer.pageCount == 0) return null
            renderer.openPage(0).use { page ->
                val w = page.width
                val h = page.height
                if (w <= 0 || h <= 0) return null
                val scale = sizePx.toFloat() / maxOf(w, h)
                val bitmap = Bitmap.createBitmap(
                    (w * scale).toInt().coerceAtLeast(1),
                    (h * scale).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888
                )
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                return bitmap
            }
        } catch (e: Exception) {
            return null
        } finally {
            try { renderer?.close() } catch (e: Exception) { }
            try { fd?.close() } catch (e: Exception) { }
        }
    }

    /** Page 0 of a PDF addressed by a content URI (an SD card
     * tree), from the URI's file descriptor. */
    private fun loadPdfUri(context: Context, uri: android.net.Uri, sizePx: Int): Bitmap? {
        var fd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        try {
            fd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
            renderer = PdfRenderer(fd)
            if (renderer.pageCount == 0) return null
            renderer.openPage(0).use { page ->
                val w = page.width
                val h = page.height
                if (w <= 0 || h <= 0) return null
                val scale = sizePx.toFloat() / maxOf(w, h)
                val bitmap = Bitmap.createBitmap(
                    (w * scale).toInt().coerceAtLeast(1),
                    (h * scale).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888
                )
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                return bitmap
            }
        } catch (e: Exception) {
            return null
        } finally {
            try { renderer?.close() } catch (e: Exception) { }
            try { fd?.close() } catch (e: Exception) { }
        }
    }

    /** The app icon baked into the APK. getPackageArchiveInfo reads
     * the manifest without installing anything; pointing the
     * ApplicationInfo at the APK lets loadIcon pull the icon out of
     * it. A split (.apks) archive has no single icon, so it falls
     * back to the generic icon. */
    private fun loadApkIcon(context: Context, file: File, sizePx: Int): Bitmap? {
        val pm = context.packageManager
        val info = pm.getPackageArchiveInfo(
            file.absolutePath, PackageManager.GET_ACTIVITIES
        ) ?: return null
        val appInfo = info.applicationInfo ?: return null
        appInfo.sourceDir = file.absolutePath
        appInfo.publicSourceDir = file.absolutePath
        val drawable = try {
            appInfo.loadIcon(pm)
        } catch (e: Exception) {
            return null
        }
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return bitmap
    }
}
