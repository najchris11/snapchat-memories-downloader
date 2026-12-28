package com.najdev.snapvault

import com.najdev.snapvault.metadata.SupportedMediaExtensions
import com.najdev.snapvault.model.FileMeta
import com.najdev.snapvault.ui.LibraryItem

/** One media file as a platform scanner found it on disk. */
internal data class ScannedFile(
    val path: String,
    val name: String,
    val lastModifiedMillis: Long,
    val sizeBytes: Long,
)

internal fun isLibraryMedia(fileName: String): Boolean = extensionOf(fileName) in SupportedMediaExtensions.ALL

/**
 * Orders scanned files and describes them for the Library, newest capture day first.
 *
 * The scanners differ only in how they read a folder and format a date; the order is shared so
 * the same library cannot sort differently on two platforms.
 */
internal fun libraryItems(
    files: List<ScannedFile>,
    index: Map<String, FileMeta>,
    formatCaptureDate: (CaptureDate) -> String,
    formatFileDate: (Long) -> String,
): List<LibraryItem> = files
    // Computed once per file, not inside the comparator, so the name isn't re-parsed on every
    // comparison. The day-truncated key gives filename-dated and mtime-fallback files a common
    // scale — comparing raw millis would let an arbitrary fallback file's full-precision
    // timestamp always outrank a dated memory captured earlier the same day. Within a shared
    // day, a dated file still outranks a fallback file outright (provenance beats a foreign
    // mtime), and mtime only breaks ties among files of the same provenance.
    .map { file ->
        val captureDate = captureDateFromFileName(file.name)
        val dayKey = captureDate?.dayMillis
            ?: (file.lastModifiedMillis.floorDiv(MILLIS_PER_DAY) * MILLIS_PER_DAY)
        Triple(file, captureDate, dayKey)
    }
    .sortedWith(
        compareByDescending<Triple<ScannedFile, CaptureDate?, Long>> { (_, _, dayKey) -> dayKey }
            .thenByDescending { (_, captureDate, _) -> captureDate != null }
            .thenByDescending { (file, _, _) -> file.lastModifiedMillis }
            .thenBy { (file, _, _) -> file.name },
    )
    .map { (file, captureDate, _) ->
        val meta = index[file.name]
        LibraryItem(
            id = file.path,
            date = captureDate?.let(formatCaptureDate) ?: formatFileDate(file.lastModifiedMillis),
            title = file.name.substringBeforeLast('.'),
            type = if (extensionOf(file.name) in SupportedMediaExtensions.VIDEO) "video" else "photo",
            hasGps = meta?.hasGps ?: false,
            latitude = meta?.latitude,
            longitude = meta?.longitude,
            hasOverlay = meta?.combined ?: false,
            favorited = meta?.favorited ?: false,
            fileSizeBytes = file.sizeBytes,
        )
    }

private fun extensionOf(fileName: String): String = fileName.substringAfterLast('.', "").lowercase()
