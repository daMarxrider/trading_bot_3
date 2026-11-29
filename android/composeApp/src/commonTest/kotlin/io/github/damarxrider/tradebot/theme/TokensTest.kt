// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.theme

import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TokensTest {
    @Test
    fun followSystemPicksGraphiteWhenDarkAndPaperWhenLight() {
        assertSame(GraphiteColors, resolveColors(ThemeChoice.System, systemDark = true))
        assertSame(PaperColors, resolveColors(ThemeChoice.System, systemDark = false))
    }

    @Test
    fun explicitChoiceIgnoresTheSystemSetting() {
        for (dark in listOf(true, false)) {
            assertSame(GraphiteColors, resolveColors(ThemeChoice.Graphite, dark))
            assertSame(PaperColors, resolveColors(ThemeChoice.Paper, dark))
        }
    }

    @Test
    fun graphiteIsDarkAndPaperIsLight() {
        assertTrue(GraphiteColors.isDark)
        assertTrue(!PaperColors.isDark)
        assertTrue(luminance(GraphiteColors.bg) < luminance(GraphiteColors.text))
        assertTrue(luminance(PaperColors.bg) > luminance(PaperColors.text))
    }

    @Test
    fun textAndFiguresAreReadableOnTheBackground() {
        for (c in listOf(GraphiteColors, PaperColors)) {
            assertTrue(contrast(c.text, c.bg) >= 7.0, "text on bg")
            assertTrue(contrast(c.muted, c.bg) >= 4.5, "muted on bg")
            assertTrue(contrast(c.accent, c.bg) >= 4.5, "accent on bg")
            assertTrue(contrast(c.up, c.bg) >= 3.0, "up on bg")
            assertTrue(contrast(c.down, c.bg) >= 3.0, "down on bg")
            assertTrue(contrast(c.onAccentContainer, c.accentContainer) >= 4.5, "nav pill icon")
        }
    }

    @Test
    fun everyPaletteHasSixSeriesColours() {
        assertEquals(6, GraphiteColors.series.size)
        assertEquals(6, PaperColors.series.size)
    }

    @Test
    fun materialSchemeUsesTheAccentAsPrimary() {
        assertEquals(PaperColors.accent, PaperColors.toColorScheme().primary)
        assertEquals(GraphiteColors.bg, GraphiteColors.toColorScheme().background)
    }

    // WCAG 2 relative luminance and contrast ratio, independent of the Compose implementation.
    private fun luminance(c: Color): Double {
        fun ch(v: Float): Double = if (v <= 0.04045f) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        return 0.2126 * ch(c.red) + 0.7152 * ch(c.green) + 0.0722 * ch(c.blue)
    }

    private fun contrast(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }
}
