package com.najdev.snapvault

import com.najdev.snapvault.ui.LibraryItem
import okio.FileSystem
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/**
 * Shared JVM/Android directory scanner for the Library screen (#52).
 *
 * Avoids `java.time.*` so the implementation stays compatible with Android `minSdk = 24`
 * without requiring core library desugaring, while preserving the UTC calendar-date
 * invariant (a `YYYY-MM-DD_` prefix must never shift backward by one day for users west of
 * UTC) and dynamic `Locale.getDefault()` month formatting.
 */
fun scanJvmMediaFiles(folderPath: String): List<LibraryItem> {
    val folder = File(folderPath)
    if (!folder.exists() || !folder.isDirectory) return emptyList()

    val files = (folder.listFiles() ?: return emptyList())
        .filter { it.isFile && isLibraryMedia(it.name) }
        .map { ScannedFile(it.absolutePath, it.name, it.lastModified(), it.length()) }
    return libraryItems(
        files,
        index = VaultIndex.read(FileSystem.SYSTEM, folderPath),
        formatCaptureDate = { formatCaptureDate(it) },
        formatFileDate = { formatFileDate(it) },
    )
}

private const val DISPLAY_DATE_PATTERN = "MMM dd, yyyy"
private const val NOON_UTC_HOUR = 12
private val UTC_ZONE: TimeZone = TimeZone.getTimeZone("UTC")

private fun formatFileDate(millis: Long, locale: Locale = Locale.getDefault()): String =
    SimpleDateFormat(DISPLAY_DATE_PATTERN, locale)
        .apply { timeZone = TimeZone.getDefault() }
        .format(Date(millis))
        .uppercase(locale)

// Both GregorianCalendar and SimpleDateFormat are pinned to UTC at noon so a plain calendar
// date (`YYYY-MM-DD`) never rolls backward into the prior day in Americas time zones, while
// month abbreviations still follow `locale`.
private fun formatCaptureDate(date: CaptureDate, locale: Locale = Locale.getDefault()): String {
    val cal = GregorianCalendar(UTC_ZONE, locale).apply {
        clear()
        set(Calendar.YEAR, date.year)
        set(Calendar.MONTH, date.month - 1)
        set(Calendar.DAY_OF_MONTH, date.day)
        set(Calendar.HOUR_OF_DAY, NOON_UTC_HOUR)
    }
    return SimpleDateFormat(DISPLAY_DATE_PATTERN, locale)
        .apply { timeZone = UTC_ZONE }
        .format(cal.time)
        .uppercase(locale)
}
