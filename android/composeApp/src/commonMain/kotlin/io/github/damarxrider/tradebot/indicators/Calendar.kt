// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

/** UTC calendar arithmetic on Unix seconds, for the VWAP / pivot anchors and the halving clock (no time zone data). */
internal object Calendar {
    const val DAY = 86_400.0

    /** Days since 1970-01-01 of a proleptic Gregorian date (Howard Hinnant's days_from_civil). */
    fun daysFromCivil(year: Long, month: Int, day: Int): Long {
        val y = if (month <= 2) year - 1 else year
        val era = floorDiv(y, 400L)
        val yoe = y - era * 400
        val mp = (month + 9) % 12
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }

    /** (year, month 1-12) of a day count since 1970-01-01. */
    fun civilFromDays(days: Long): Pair<Long, Int> {
        val z = days + 719_468
        val era = floorDiv(z, 146_097L)
        val doe = z - era * 146_097
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val month = (if (mp < 10) mp + 3 else mp - 9).toInt()
        return Pair(yoe + era * 400 + if (month <= 2) 1 else 0, month)
    }

    fun isValidDate(year: Long, month: Int, day: Int): Boolean {
        if (month !in 1..12 || day < 1) return false
        val leap = year % 4 == 0L && (year % 100 != 0L || year % 400 == 0L)
        val length = intArrayOf(31, if (leap) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)[month - 1]
        return day <= length
    }

    /**
     * True on the first candle of each UTC day (anchor 0), week starting Monday (1), month (2) or year (3), and on
     * the first candle; a NaN time never starts a period.
     */
    fun periodStarts(time: DoubleArray, anchor: Int): BooleanArray {
        require(anchor in 0..3) { "anchor must be 0 (day), 1 (week), 2 (month) or 3 (year), not $anchor" }
        val keys = LongArray(time.size) { t ->
            val seconds = if (time[t].isFinite()) time[t].toLong() else 0L // truncated, as NumPy's astype(int64)
            val day = floorDiv(seconds, 86_400L)
            when (anchor) {
                0 -> day
                1 -> floorDiv(day + 3, 7L) // 1970-01-01 was a Thursday
                else -> civilFromDays(day).let { (y, m) -> if (anchor == 2) (y - 1970) * 12 + (m - 1) else y - 1970 }
            }
        }
        return BooleanArray(time.size) { t -> t == 0 || (time[t].isFinite() && keys[t] != keys[t - 1]) }
    }

    private fun floorDiv(a: Long, b: Long): Long {
        val q = a / b
        return if ((a % b != 0L) && ((a < 0) != (b < 0))) q - 1 else q
    }
}
