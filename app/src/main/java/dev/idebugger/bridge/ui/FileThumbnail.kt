package dev.idebugger.bridge.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.CallReceived
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Slideshow
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.idebugger.bridge.transfer.Thumbnails
import java.io.File
import kotlinx.coroutines.delay

/**
 * 2.2.15: the thumbnail for one file row on the Send and Receive
 * pages. The bitmap loads lazily, only when this row is composed,
 * on Dispatchers.IO inside [Thumbnails.load], so the UI thread
 * never waits for a decode.
 *
 * Every thumbnail carries a small file-type badge in its
 * bottom-right corner, so the kind is clear even before you read
 * the name: a play triangle for video, a picture for an image,
 * the PDF mark, the Android robot for an APK. The badge is a
 * dark scrim with a white glyph, so it reads on any picture.
 * When there is no thumbnail — any other type, a file with no
 * path on disk, or a decode that failed — the row shows the same
 * type icon on its own instead of the generic file icon, so the
 * row never sits empty and the kind is still visible.
 */
@Composable
fun FileThumbnail(
    file: File?,
    size: Dp = 48.dp,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val sizePx = with(LocalDensity.current) { size.toPx().toInt() }
    // 2.3.35: peek the cache first, so a row scrolling back shows
    // its thumbnail at once. A cache miss waits 120 ms before it
    // loads — a fast scroll composes and disposes rows in
    // milliseconds, so the delay means rows that only flash past
    // never start a decode at all, and the scroll stays smooth.
    // The effect is cancelled when the row leaves the screen, so a
    // load that waited out the delay but never got seen is dropped.
    var bitmap by remember(file) { mutableStateOf(file?.let { Thumbnails.peek(it) }) }
    LaunchedEffect(file, sizePx) {
        if (bitmap == null && file != null) {
            delay(120)
            bitmap = Thumbnails.load(context, file, sizePx)
        }
    }
    val kind = file?.let { Thumbnails.kindFor(it.name) } ?: Thumbnails.Kind.OTHER
    FileThumbnailContent(bitmap, kind, size, modifier)
}

/**
 * The same thumbnail for a file addressed by a content URI — a
 * file on an SD card tree, which has no plain path. [fileName] is
 * the file's name, used only to tell the kind.
 */
@Composable
fun FileThumbnailUri(
    uri: Uri?,
    fileName: String,
    size: Dp = 48.dp,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val sizePx = with(LocalDensity.current) { size.toPx().toInt() }
    // 2.3.35: same cache peek + 120 ms settle delay as
    // FileThumbnail, so a fast scroll never starts a decode for a
    // row that only flashes past.
    var bitmap by remember(uri) { mutableStateOf(uri?.let { Thumbnails.peekUri(it) }) }
    LaunchedEffect(uri, sizePx) {
        if (bitmap == null && uri != null) {
            delay(120)
            bitmap = Thumbnails.loadUri(context, uri, fileName, sizePx)
        }
    }
    FileThumbnailContent(bitmap, Thumbnails.kindFor(fileName), size, modifier)
}

@Composable
private fun FileThumbnailContent(
    bitmap: Bitmap?,
    kind: Thumbnails.Kind,
    size: Dp,
    modifier: Modifier
) {
    if (bitmap != null) {
        Box(
            modifier = modifier
                .size(size)
                .clip(RoundedCornerShape(8.dp))
        ) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize()
            )
            // The type badge, bottom-right, on a dark scrim so it
            // reads on any picture. Bottom-right is where video
            // overlays live everywhere (duration, play), so that
            // is where the eye already looks for "what media is
            // this", and it sits on the content instead of hanging
            // off the row's outer edge.
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(3.dp)
                    .size(20.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.45f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    typeIcon(kind),
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    } else {
        Icon(
            typeIcon(kind),
            contentDescription = null,
            modifier = modifier.size(24.dp)
        )
    }
}

/** The glyph for a file kind: play for video, picture for an
 * image, the PDF mark, the Android robot for an APK, a music note
 * for audio, a zipped folder for an archive, a document for a
 * text file, a grid for a spreadsheet, a slideshow for a
 * presentation, and the generic file icon for anything else. */
private fun typeIcon(kind: Thumbnails.Kind): ImageVector = when (kind) {
    Thumbnails.Kind.IMAGE -> Icons.Filled.Image
    Thumbnails.Kind.VIDEO -> Icons.Filled.PlayArrow
    Thumbnails.Kind.PDF -> Icons.Filled.PictureAsPdf
    Thumbnails.Kind.APK -> Icons.Filled.Android
    Thumbnails.Kind.AUDIO -> Icons.Filled.MusicNote
    Thumbnails.Kind.ARCHIVE -> Icons.Filled.FolderZip
    Thumbnails.Kind.DOCUMENT -> Icons.Filled.Description
    Thumbnails.Kind.SPREADSHEET -> Icons.Filled.TableChart
    Thumbnails.Kind.PRESENTATION -> Icons.Filled.Slideshow
    Thumbnails.Kind.OTHER -> Icons.Filled.InsertDriveFile
}

/**
 * 2.2.17: the thumbnail for one entry in the You page's recent
 * list and the History page, from a stored location string — a
 * plain file path, or a content URI string for a file on an SD
 * card tree. Images, videos, PDFs, APKs and audio with embedded
 * art show their thumbnail with just the small direction glyph
 * (paper plane for sent, down-left arrow for received) at the
 * bottom-left — the only badge on a thumbnail, so the row is
 * not busy. The kind is clear from the picture itself and from
 * the extension in the name. A video adds a small play triangle
 * in the middle, the way video thumbnails look everywhere.
 * Anything else shows its file-type icon — a zipped folder for
 * an archive, a music note for a song without art, a document,
 * a spreadsheet, a slideshow — on a surface box, with the same
 * direction glyph at the bottom-left, so the row still says
 * which way it went.
 * When the file is gone, the thumbnail has not generated yet,
 * or there is no single file, the same type icon and direction
 * badge show, because the kind comes from the name, not the
 * file. The bitmap loads lazily, only when this row is composed,
 * on Dispatchers.IO inside [Thumbnails.load], so a long history
 * list never blocks the UI thread.
 */
@Composable
fun TransferThumbnail(
    path: String,
    sent: Boolean,
    size: Dp = 48.dp,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val sizePx = with(LocalDensity.current) { size.toPx().toInt() }
    // 2.3.35: same cache peek + 120 ms settle delay as the file
    // rows, so a fast scroll through History never starts a decode
    // for a row that only flashes past.
    var bitmap by remember(path) {
        mutableStateOf(
            when {
                path.isBlank() -> null
                path.startsWith("content://") -> Thumbnails.peekUri(Uri.parse(path))
                else -> Thumbnails.peek(File(path))
            }
        )
    }
    LaunchedEffect(path, sizePx) {
        if (bitmap != null) return@LaunchedEffect
        delay(120)
        bitmap = when {
            path.isBlank() -> null
            path.startsWith("content://") -> {
                val uri = Uri.parse(path)
                val fileName = uri.lastPathSegment?.substringAfterLast("/") ?: ""
                Thumbnails.loadUri(context, uri, fileName, sizePx)
            }
            else -> {
                val file = File(path)
                if (file.exists()) Thumbnails.load(context, file, sizePx) else null
            }
        }
    }
    // A local copy: bitmap is a delegated var, so the compiler
    // cannot smart-cast it after the null check.
    val bmp = bitmap
    if (bmp != null) {
        // A thumbnail: the picture plus the direction glyph
        // bottom-left, and a play triangle in the middle for a
        // video. No type badge — the picture and the extension
        // in the name already say what it is, and two badges
        // made the row feel busy.
        val kind = Thumbnails.kindFor(path.substringAfterLast("/"))
        Box(
            modifier = modifier
                .size(size)
                .clip(RoundedCornerShape(8.dp))
        ) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize()
            )
            if (kind == Thumbnails.Kind.VIDEO) {
                Icon(
                    Icons.Filled.PlayArrow,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(16.dp)
                )
            }
            DirectionBadge(
                sent = sent,
                modifier = Modifier.align(Alignment.BottomStart)
            )
        }
    } else {
        // No thumbnail: the kind comes from the name, so the row
        // still shows what the file is, and the small direction
        // glyph at the bottom-left says which way it went.
        val kind = Thumbnails.kindFor(path.substringAfterLast("/"))
        Box(
            modifier = modifier
                .size(size)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                typeIcon(kind),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp)
            )
            DirectionBadge(
                sent = sent,
                modifier = Modifier.align(Alignment.BottomStart)
            )
        }
    }
}

/** The small direction glyph — paper plane for sent, down-left
 * arrow for received — on a dark scrim, so it reads on any
 * picture. One badge per row, always bottom-left. */
@Composable
private fun DirectionBadge(
    sent: Boolean,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .padding(3.dp)
            .size(20.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(Color.Black.copy(alpha = 0.45f)),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            if (sent) Icons.Filled.Send else Icons.Filled.CallReceived,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(12.dp)
        )
    }
}
