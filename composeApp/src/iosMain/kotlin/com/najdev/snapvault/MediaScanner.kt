package com.najdev.snapvault

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.najdev.snapvault.metadata.SupportedMediaExtensions
import com.najdev.snapvault.ui.LibraryItem
import okio.FileSystem
import okio.Path.Companion.toPath
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Image as SkiaImage
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter

private val videoExtensions = SupportedMediaExtensions.VIDEO
private val fs = FileSystem.SYSTEM
private const val THUMBNAIL_TARGET_SIZE = 320

actual fun scanMediaFiles(folderPath: String): List<LibraryItem> {
    val folder = folderPath.toPath()
    if (!fs.exists(folder)) return emptyList()

    val files = fs.list(folder).mapNotNull { path ->
        val metadata = fs.metadata(path)
        if (!metadata.isRegularFile || !isLibraryMedia(path.name)) return@mapNotNull null
        ScannedFile(path.toString(), path.name, metadata.lastModifiedAtMillis ?: 0L, metadata.size ?: 0L)
    }
    return libraryItems(
        files,
        index = VaultIndex.read(fs, folderPath),
        formatCaptureDate = ::formatCaptureDate,
        formatFileDate = ::formatFileDate,
    )
}

// Video/GIF thumbnails aren't implemented on iOS yet (would need AVAssetImageGenerator);
// ImageIO-backed decoding below only covers still images.
actual fun loadThumbnail(path: String): ImageBitmap? {
    val ext = path.substringAfterLast('.', "").lowercase()
    if (ext in videoExtensions || ext == "gif") return null
    val bytes = readBytesOrNull(path) ?: return null
    return runCatching {
        downsample(SkiaImage.makeFromEncoded(bytes), THUMBNAIL_TARGET_SIZE).toComposeImageBitmap()
    }.getOrNull()
}

actual fun loadFullImage(path: String): ImageBitmap? {
    val ext = path.substringAfterLast('.', "").lowercase()
    if (ext in videoExtensions || ext == "gif") return null
    val bytes = readBytesOrNull(path) ?: return null
    return runCatching { SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()
}

private fun readBytesOrNull(path: String): ByteArray? {
    val p = path.toPath()
    if (!fs.exists(p)) return null
    return runCatching { fs.read(p) { readByteArray() } }.getOrNull()
}

private fun downsample(image: SkiaImage, targetSize: Int): SkiaImage {
    val width = image.width
    val height = image.height
    if (width <= targetSize && height <= targetSize) return image

    val (newWidth, newHeight) = if (width > height) {
        targetSize to (height * targetSize / width).coerceAtLeast(1)
    } else {
        (width * targetSize / height).coerceAtLeast(1) to targetSize
    }

    val bitmap = Bitmap().apply { allocN32Pixels(newWidth, newHeight) }
    Canvas(bitmap).drawImageRect(
        image,
        Rect.makeWH(width.toFloat(), height.toFloat()),
        Rect.makeWH(newWidth.toFloat(), newHeight.toFloat())
    )
    return SkiaImage.makeFromBitmap(bitmap)
}

// NSDate only exposes a reference-date constructor here, so shift from Unix epoch (1970-01-01)
// to NSDate's reference date (2001-01-01); the formatter defaults to the local time zone.
private const val REFERENCE_DATE_OFFSET_SECONDS = 978307200.0

private fun formatFileDate(millis: Long): String {
    val date = NSDate(timeIntervalSinceReferenceDate = millis / 1000.0 - REFERENCE_DATE_OFFSET_SECONDS)
    // No explicit locale: NSDateFormatter defaults to the user's, which is what a displayed
    // date wants. en_US_POSIX was pinned here, which is the right choice for a machine-read
    // format and the wrong one for text on screen.
    val formatter = NSDateFormatter().apply { dateFormat = DISPLAY_DATE_PATTERN }
    return formatter.stringFromDate(date).uppercase()
}

private const val DISPLAY_DATE_PATTERN = "MMM dd, yyyy"

// The month name comes from the locale's own abbreviations rather than a hardcoded English
// list. Taken as a symbol rather than by formatting an NSDate on purpose: this is a plain
// calendar date, and turning it into an instant is the UTC-midnight bug that would show
// west-of-UTC users the previous day.
private fun formatCaptureDate(date: CaptureDate): String {
    val symbols = NSDateFormatter().shortMonthSymbols
    val month = (symbols.getOrNull(date.month - 1) as? String)?.uppercase()
        ?: date.month.toString().padStart(2, '0')
    return "$month ${date.day.toString().padStart(2, '0')}, ${date.year}"
}
