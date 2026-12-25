// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Yahoo's live daily row given the bar it belongs to, and which stamps merge without a full load (#360). */
class LiveRowTest {
    private val day = Timeframe.D1.millis
    private val hour = 3_600_000L

    // UTC; 2026-12-11 was a Friday
    private val friday = 1_796_947_200_000L

    private fun c(time: Long, close: Double = 1.0, volume: Double = 1.0) = Candle(time, close, close, close, close, volume)

    /** Monday to Friday of that week, stamped 00:00 UTC + [stamp], then [live]. */
    private fun week(stamp: Long, live: Candle) = (4 downTo 0).map { c(friday - it * day + stamp) } + live

    @Test
    fun forexSundayEveningIsMondaysBar() {
        // EURUSD=X: days stamped 00:00 London, the market opens Sunday evening
        val live = c(friday + 2 * day + 23 * hour + 39 * 60_000L, close = 2.0)
        val bars = foldLiveRow(week(0, live), day, exchangeOffset = 0)
        assertEquals(friday + 3 * day, bars.last().time)
        assertEquals(6, bars.size)
    }

    @Test
    fun futuresSundayEveningNewYorkIsMondaysBar() {
        // GC=F: days stamped 05:00 UTC (00:00 New York); a trade at 00:08 UTC Monday is Sunday 19:08 there
        val live = c(friday + 3 * day + 8 * 60_000L, close = 2.0)
        val bars = foldLiveRow(week(5 * hour, live), day, exchangeOffset = -5 * hour)
        assertEquals(friday + 3 * day + 5 * hour, bars.last().time)
    }

    @Test
    fun aStockAfterTheCloseFoldsIntoTodaysBar() {
        // AAPL: today's bar at 14:30 UTC, the live row at 21:00:01
        val live = c(friday + 21 * hour + 1_000L, close = 2.0, volume = 5.0)
        val bars = foldLiveRow(week(14 * hour + 30 * 60_000L, live), day, exchangeOffset = -5 * hour)
        assertEquals(5, bars.size)
        assertEquals(friday + 14 * hour + 30 * 60_000L, bars.last().time)
        assertEquals(2.0, bars.last().close)
    }

    @Test
    fun theFirstDayAfterSummerTimeStartsIsNotDatedADayEarly() {
        // New York, 2026-03-06 (Fri, 14:30 UTC open) to Monday 03-09 (13:30 UTC open, offset now -4 h)
        val prevFriday = 1_772_807_400_000L
        val bars = listOf(c(prevFriday - day), c(prevFriday), c(1_773_063_900_000L)) // Monday 13:45 UTC
        val folded = foldLiveRow(bars, day, exchangeOffset = -4 * hour)
        assertEquals((1_773_063_900_000L - 13 * hour - 45 * 60_000L).floorDiv(day), folded.last().time.floorDiv(day))
        assertEquals(3, folded.size)
    }

    @Test
    fun aSundayAfterAThursdayIsItsOwnDay() {
        // 2222.SR (Riyadh, +3 h) trades Sunday to Thursday: a window of Sunday to Thursday, then Sunday's live row
        val days = (5 downTo 1).map { c(friday - it * day + 7 * hour) }
        val sunday = c(friday + 2 * day + 12 * hour + 17 * 60_000L, close = 2.0)
        val bars = foldLiveRow(days + sunday, day, exchangeOffset = 3 * hour)
        assertEquals(friday + 2 * day + 7 * hour, bars.last().time)
        assertEquals(6, bars.size)
        // Monday to Thursday only, as the 5d range gives on a Sunday
        assertEquals(friday + 2 * day + 7 * hour, foldLiveRow(days.drop(1) + sunday, day, exchangeOffset = 3 * hour).last().time)
    }

    @Test
    fun withoutAnOffsetTheSpansAreCounted() {
        val live = c(friday + 2 * day + 23 * hour, close = 2.0)
        assertEquals(friday + 2 * day, foldLiveRow(week(0, live), day, exchangeOffset = null).last().time)
    }

    @Test
    fun cryptoKeepsItsWeekendBars() {
        val days = (0 until 9).map { c(friday - 8 * day + it * day) } // every day, Saturdays and Sundays too
        val saturday = c(friday + day + 10 * hour, close = 2.0)
        assertEquals(friday + day, foldLiveRow(days + saturday, day, exchangeOffset = 0).last().time)
    }

    @Test
    fun daysStampedAtAnotherHourAreAHole() {
        // Xetra: Yahoo stamps the open (08:00 UTC), EODHD the exchange's midnight (23:00 UTC the day before)
        val yahoo = (0 until 5).map { c(friday - (4 - it) * day + 8 * hour) }
        val eodhd = (0 until 5).map { c(friday - (4 - it) * day - hour) }
        assertFalse(overlaps(yahoo, eodhd.takeLast(3), Timeframe.D1))
        assertFalse(overlaps(eodhd, yahoo.takeLast(3), Timeframe.D1))
        assertTrue(overlaps(yahoo, yahoo.takeLast(3), Timeframe.D1))
    }

    // New York leaves summer time on Sunday 2026-11-01: bars before it are stamped 04:00 UTC, the offset is now -5 h.
    private val november1 = friday - 40 * day

    @Test
    fun theSundayTheClocksGoBackStartsOneNewWeek() {
        val weeks = listOf(c(november1 - 13 * day + 4 * hour), c(november1 - 6 * day + 4 * hour)) // Mondays, October 19 and 26
        val sunday = c(november1 + 23 * hour + 30 * 60_000L, close = 2.0) // 18:30 in New York
        val bars = foldLiveRow(weeks + sunday, 7 * day, exchangeOffset = -5 * hour, sundayOpens = true)
        assertEquals(november1 + day + 4 * hour, bars.last().time)
    }

    @Test
    fun theMondayAfterTheClocksWentBackIsNotDatedTuesday() {
        val days = listOf(c(november1 - 3 * day + 4 * hour), c(november1 - 2 * day + 4 * hour)) // Thursday, Friday
        val monday = c(november1 + day + 15 * hour, close = 2.0)
        assertEquals(november1 + day + 4 * hour, foldLiveRow(days + monday, day, exchangeOffset = -5 * hour, sundayOpens = true).last().time)
    }

    @Test
    fun aSundayEveningAfterAFridayHolidayIsMondaysBar() {
        // GC=F with the Friday closed: Monday to Thursday, then Sunday 19:00 in New York
        val days = (4 downTo 1).map { c(friday - it * day + 5 * hour) }
        val sunday = c(friday + 3 * day, close = 2.0)
        assertEquals(friday + 3 * day + 5 * hour, foldLiveRow(days + sunday, day, exchangeOffset = -5 * hour, sundayOpens = true).last().time)
    }
}
