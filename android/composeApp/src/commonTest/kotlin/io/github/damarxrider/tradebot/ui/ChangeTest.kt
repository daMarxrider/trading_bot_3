// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ChangeTest {
    @Test
    fun positiveChangeHasPlusSignAndPointsUp() {
        assertEquals(FormattedChange(Direction.Up, "+2.41%"), formatChange(2.41))
    }

    @Test
    fun negativeChangeUsesTypographicMinusAndPointsDown() {
        assertEquals(FormattedChange(Direction.Down, "−0.86%"), formatChange(-0.86))
    }

    @Test
    fun anUnchangedValuePointsNowhere() {
        assertEquals(FormattedChange(Direction.Flat, "0.00%"), formatChange(0.0))
        assertEquals(FormattedChange(Direction.Flat, "0.00%"), formatChange(0.004))
        assertEquals("unchanged", formatChange(0.0).spoken)
    }

    @Test
    fun negativeValueThatRoundsToZeroIsNotShownAsDown() {
        assertEquals(FormattedChange(Direction.Flat, "0.00%"), formatChange(-0.004))
        assertEquals(FormattedChange(Direction.Down, "−0.01%"), formatChange(-0.005))
    }

    @Test
    fun customDecimalsAndSuffix() {
        assertEquals("+1,234.5 pts", formatChange(1234.46, decimals = 1, suffix = " pts").text)
        assertEquals("−12", formatChange(-12.3, decimals = 0, suffix = "").text)
    }

    @Test
    fun missingValueHasNoDirection() {
        assertEquals(Direction.None, formatChange(Double.NaN).direction)
        assertEquals(Direction.None, formatChange(Double.POSITIVE_INFINITY).direction)
    }

    @Test
    fun spokenTextNamesTheDirection() {
        assertEquals("up 2.41%", formatChange(2.41).spoken)
        assertEquals("down 0.86%", formatChange(-0.86).spoken)
    }

    @Test
    fun fixedFormatGroupsThousands() {
        assertEquals("64,218.50", formatFixed(64218.5, 2))
        assertEquals("1,000,000", formatFixed(999999.6, 0))
        assertEquals("0.3621", formatFixed(0.3621, 4))
        assertEquals("-3,412.07", formatFixed(-3412.07, 2))
        assertEquals("0.00", formatFixed(-0.001, 2))
    }

    @Test
    fun fixedFormatRejectsBadInput() {
        assertFailsWith<IllegalArgumentException> { formatFixed(1.0, -1) }
        assertFailsWith<IllegalArgumentException> { formatFixed(1.0, 10) }
        assertFailsWith<IllegalArgumentException> { formatFixed(Double.NaN, 2) }
    }
}
