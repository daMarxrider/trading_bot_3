// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.theme

import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The desktop's themes with distressed popups on the phone (#391). */
class DistressedThemesTest {
    private val themes = mapOf(
        ThemeChoice.Extra to ExtraColors, ThemeChoice.Gazette to GazetteColors,
        ThemeChoice.Phosphor to PhosphorColors, ThemeChoice.Neon to NeonColors,
    )

    @Test
    fun eachChoiceHasItsPaletteWhateverTheSystemSays() {
        for ((choice, palette) in themes) for (dark in listOf(true, false)) assertSame(palette, resolveColors(choice, dark))
    }

    @Test
    fun eachHasItsEdgeAndFaceAsOnTheDesktop() {
        assertEquals(EdgeStyle.Torn, ExtraColors.edge)
        assertEquals(EdgeStyle.Chipped, GazetteColors.edge)
        assertEquals(EdgeStyle.Glitch, PhosphorColors.edge)
        assertEquals(EdgeStyle.Notched, NeonColors.edge)
        assertEquals(Face.Newsprint, ExtraColors.face)
        assertEquals(Face.Serif, GazetteColors.face)
        assertEquals(Face.Terminal, PhosphorColors.face)
        assertTrue(ExtraColors.caps && NeonColors.caps && !GazetteColors.caps && !PhosphorColors.caps)
        assertEquals("> ", EdgeStyle.Glitch.prompt)
        assertEquals("// ", EdgeStyle.Notched.prompt)
    }

    @Test
    fun textAndFiguresAreReadableOnEverySurface() {
        for ((choice, c) in themes) {
            for ((where, ground) in listOf("bg" to c.bg, "surface" to c.surface, "menu" to c.menu, "surfaceHi" to c.surfaceHi)) {
                for ((what, ink) in listOf("text" to c.text, "muted" to c.muted, "up" to c.up, "down" to c.down, "warn" to c.warn)) {
                    assertTrue(contrast(ink, ground) >= 4.5, "${choice.title}: $what on $where is ${contrast(ink, ground)}")
                }
            }
            assertTrue(contrast(c.onAccentContainer, c.accentContainer) >= 4.5, "${choice.title}: nav pill")
            assertTrue(contrast(c.onAccent, c.accent) >= 4.5, "${choice.title}: on accent")
            assertTrue(contrast(c.titleInk, c.bg) >= 4.5, "${choice.title}: titles")
            assertTrue(contrast(c.edgeInk, c.menu) >= 3.0, "${choice.title}: the edge")
            c.headerFill?.let { assertTrue(contrast(c.headerInk, it) >= 4.5, "${choice.title}: table header") }
            c.primary?.let { assertTrue(contrast(assertNotNull(c.onPrimary), it) >= 4.5, "${choice.title}: main button") }
        }
    }

    @Test
    fun everyPopupOfEveryStyleIsNoRectangleAndStaysInItsBox() {
        for (style in EdgeStyle.entries) for (kind in PopupKind.entries) {
            val (w, h) = if (kind == PopupKind.Tip) 180 to 40 else 280 to 360
            val pts = edgePolygon(style, kind, w, h)
            val bottom = if (kind == PopupKind.Sheet) h + 40 else h
            assertTrue(pts.all { it.x in -0.01f..w + 0.01f && it.y in -0.01f..bottom + 0.01f }, "$style $kind leaves its box")
            // a rectangle's outline touches all four corners; a distressed one cuts every corner
            for (corner in listOf(0f to 0f, w.toFloat() to 0f)) {
                assertTrue(pts.none { it.x == corner.first && it.y == corner.second }, "$style $kind keeps a square corner")
            }
            assertTrue(pts.size > 8, "$style $kind is a plain shape")
        }
    }

    @Test
    fun anOutlineKeepsItsEdgeWhenThePopupGrows() {
        for (style in EdgeStyle.entries) {
            // the top side's points over its first 150 dp are the same in a wider popup
            fun top(w: Int) = edgePolygon(style, PopupKind.Menu, w, 300).filter { it.y < style.depth + 1 && it.x in 30f..150f }
            assertEquals(top(320), top(520), "$style: the top edge moved as the menu grew")
        }
    }

    @Test
    fun aPopupsContentKeepsClearOfTheEdge() {
        for (style in EdgeStyle.entries) assertTrue(style.pad() > style.depth, "$style")
    }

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
