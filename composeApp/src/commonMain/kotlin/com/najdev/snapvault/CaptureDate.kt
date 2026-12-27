package com.najdev.snapvault

internal const val MILLIS_PER_DAY = 86_400_000L

private val snapVaultFileDate = Regex("""^(\d{4})-(\d{2})-(\d{2})_""")

/** A plain calendar date, never an instant: turning it into one is how it slips back a day west of UTC. */
internal data class CaptureDate(val year: Int, val month: Int, val day: Int) {
    val dayMillis: Long get() = daysFromCivil(year, month, day) * MILLIS_PER_DAY
}

/** The date a SnapVault file name starts with, or null when it has none or it is not a real date. */
internal fun captureDateFromFileName(name: String): CaptureDate? {
    val match = snapVaultFileDate.find(name) ?: return null
    val (year, month, day) = match.destructured.toList().map { it.toIntOrNull() ?: return null }
    if (month !in 1..12 || day !in 1..daysInMonth(year, month)) return null
    return CaptureDate(year, month, day)
}

private fun daysInMonth(year: Int, month: Int): Int = when (month) {
    2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
    4, 6, 9, 11 -> 30
    else -> 31
}

// Howard Hinnant's public-domain days-since-epoch algorithm for the proleptic Gregorian
// calendar (http://howardhinnant.github.io/date_algorithms.html#days_from_civil). Used
// instead of a datetime library so this stays dependency-free in commonMain.
internal fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val y = if (month <= 2) year - 1 else year
    val era = (if (y >= 0) y else y - 399) / 400
    val yoe = (y - era * 400).toLong() // [0, 399]
    val mp = (month + 9) % 12 // [0, 11]
    val doy = (153 * mp + 2) / 5 + day - 1 // [0, 365]
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy // [0, 146096]
    return era * 146097L + doe - 719468L
}
