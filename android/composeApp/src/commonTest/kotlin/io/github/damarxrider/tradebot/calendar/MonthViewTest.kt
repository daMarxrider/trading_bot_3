// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.calendar

import io.github.damarxrider.tradebot.data.Day
import kotlin.test.Test
import kotlin.test.assertEquals

/** The month grid (#330). */
class MonthViewTest {
    @Test
    fun theWeeksStartOnMondayAndCoverTheWholeMonth() {
        val weeks = monthWeeks(Day(2026, 12, 1))
        assertEquals(Day(2026, 11, 30), weeks.first().first())
        assertEquals(Day(2027, 1, 3), weeks.last().last())
        assertEquals(5, weeks.size)
        assertEquals(6, monthWeeks(Day(2027, 5, 1)).size, "a month starting on a Saturday needs six")
        assertEquals(4, monthWeeks(Day(2027, 2, 1)).size, "February starting on a Monday needs four")
    }

    @Test
    fun monthsTurnAcrossTheYear() {
        assertEquals(Day(2027, 1, 1), Day(2026, 12, 1).plusMonths(1))
        assertEquals(Day(2025, 12, 1), Day(2026, 1, 1).plusMonths(-1))
    }
}
