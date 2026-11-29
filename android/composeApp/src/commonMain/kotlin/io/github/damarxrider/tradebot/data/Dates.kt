// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

/**
 * A calendar day (proleptic Gregorian), with just the arithmetic the calendars need. No time zone: [epochDay] counts
 * days from 1970-01-01. Kept here instead of a date library, the app needs only this.
 */
data class Day(val year: Int, val month: Int, val day: Int) : Comparable<Day> {
    /** Days since 1970-01-01 (Howard Hinnant's days_from_civil). */
    val epochDay: Long
        get() {
            val y = (if (month <= 2) year - 1 else year).toLong()
            val era = (if (y >= 0) y else y - 399) / 400
            val yoe = y - era * 400
            val mp = (month + 9) % 12
            val doy = (153 * mp + 2) / 5 + day - 1
            val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
            return era * 146_097 + doe - 719_468
        }

    /** Monday 0 ... Sunday 6, as Python's `weekday()`. */
    val weekday: Int get() = (((epochDay + 3) % 7 + 7) % 7).toInt()

    fun plusDays(n: Int): Day = ofEpochDay(epochDay + n)

    override fun compareTo(other: Day): Int = epochDay.compareTo(other.epochDay)

    /** "2026-01-28". */
    override fun toString(): String = "$year-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"

    companion object {
        fun ofEpochDay(epochDay: Long): Day {
            val z = epochDay + 719_468
            val era = (if (z >= 0) z else z - 146_096) / 146_097
            val doe = z - era * 146_097
            val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
            val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
            val mp = (5 * doy + 2) / 153
            val d = (doy - (153 * mp + 2) / 5 + 1).toInt()
            val m = (if (mp < 10) mp + 3 else mp - 9).toInt()
            return Day((yoe + era * 400 + if (m <= 2) 1 else 0).toInt(), m, d)
        }

        /** The UTC day of [epochMillis]. */
        fun ofMillis(epochMillis: Long): Day = ofEpochDay(epochMillis.floorDiv(86_400_000L))

        /** "2026-01-28" (anything after the date is ignored), or null. */
        fun parse(s: String): Day? {
            val m = Regex("""^(\d{4})-(\d{2})-(\d{2})""").find(s.trim()) ?: return null
            return Day(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
        }
    }
}

/** Epoch milliseconds of [day] at [hour]:[minute] local time in [zone] (an IANA id such as "America/New_York"). */
expect fun zonedMillis(day: Day, hour: Int, minute: Int, zone: String): Long
