// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.theme

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LiquidTest {
    @Test
    fun liquidIsItsOwnDarkThemeThatNeverFollowsTheSystem() {
        for (dark in listOf(true, false)) assertSame(LiquidColors, resolveColors(ThemeChoice.Liquid, dark))
        assertTrue(LiquidColors.liquid && LiquidColors.isDark)
        assertTrue(!GraphiteColors.liquid && !PaperColors.liquid)
        assertEquals(6, LiquidColors.series.size)
    }

    @Test
    fun solidSurfaceIsTheSurfaceWhereItIsOpaqueAlready() {
        assertEquals(GraphiteColors.surface, GraphiteColors.solidSurface)
        assertEquals(1f, LiquidColors.solidSurface.alpha)
        assertEquals(1f, LiquidColors.toColorScheme().surfaceContainer.alpha) // menus and dialogs hide what's under them
    }

    @Test
    fun textStaysReadableAtTheBrightestSpotOfTheScreen() {
        val c = LiquidColors
        for (light in BACKDROP_LIGHTS) {
            val peak = c.bg.copy(alpha = SCREEN_VEIL).compositeOver(light.color.compositeOver(BACKDROP_BASE))
            assertTrue(contrast(c.text, peak) >= 7.0, "text at ${light.color}")
            assertTrue(contrast(c.muted, peak) >= 4.5, "muted at ${light.color}")
            assertTrue(contrast(c.accent, peak) >= 4.5, "accent at ${light.color}")
            assertTrue(contrast(c.up, peak) >= 3.0, "up at ${light.color}")
            assertTrue(contrast(c.down, peak) >= 3.0, "down at ${light.color}")
            // a glass panel: the lights unveiled under the glass's tint, with the shader's glow and sheen on top
            val tinted = GLASS_TINT.compositeOver(light.color.compositeOver(BACKDROP_BASE))
            fun lift(v: Float) = (v + GLASS_HIGHLIGHT).coerceAtMost(1f)
            val glass = Color(lift(tinted.red), lift(tinted.green), lift(tinted.blue))
            assertTrue(contrast(c.muted, glass) >= 4.5, "muted on glass at ${light.color}")
            assertTrue(contrast(c.down, glass) >= 3.0, "down on glass at ${light.color}")
        }
    }

    @Test
    fun systemMotionIsFullUnlessTheSystemAsksForLess() {
        assertEquals(MotionLevel.Full, motionLevel(GlassMotion.System, reducedMotion = false))
        assertEquals(MotionLevel.Calm, motionLevel(GlassMotion.System, reducedMotion = true))
        assertEquals(MotionLevel.Full, motionLevel(GlassMotion.Full, reducedMotion = true)) // asked for: it wins
        assertEquals(MotionLevel.Off, motionLevel(GlassMotion.Off, reducedMotion = false))
    }

    @Test
    fun fullMotionRipplesCalmOnlyMovesTheLightOffKeepsStill() {
        val full = LiquidState().apply { motion = MotionLevel.Full }
        full.touch(Offset(10f, 10f), down = true, step = 14f)
        full.touch(Offset(15f, 10f), down = false, step = 14f) // too close for another
        full.touch(Offset(40f, 10f), down = false, step = 14f)
        assertEquals(2, full.ripples.size)
        assertEquals(Offset(40f, 10f), full.light)

        val calm = LiquidState().apply { motion = MotionLevel.Calm }
        calm.touch(Offset(10f, 10f), down = true, step = 14f)
        assertTrue(calm.ripples.isEmpty())
        assertNotNull(calm.light)

        val off = LiquidState().apply { motion = MotionLevel.Off }
        off.touch(Offset(10f, 10f), down = true, step = 14f)
        assertTrue(off.ripples.isEmpty())
        assertNull(off.light)
    }

    @Test
    fun ripplesStartOnTheNextFrameAndGoWhenTheyRunOut() {
        val s = LiquidState()
        repeat(TRAIL + 2) { s.touch(Offset(it * 100f, 0f), down = true, step = 14f) }
        assertEquals(TRAIL, s.ripples.size) // the oldest make room
        assertTrue(rippleAges(s.ripples, 0L).all { it == -1f }) // not started yet
        s.frame(1_000_000_000L)
        s.frame(3_000_000_000L)
        assertContentEquals(FloatArray(TRAIL) { 2f }, rippleAges(s.ripples, s.now))
        s.frame(5_500_000_000L)
        assertTrue(s.ripples.isEmpty())
    }

    private fun contrast(a: Color, b: Color): Double {
        val (hi, lo) = listOf(a.luminance().toDouble(), b.luminance().toDouble()).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    @Test
    fun glassRunsPastTheEdgesIntoTheScreenOnly() {
        val (shift, box) = glassBox(Size(400f, 80f), setOf(Edge.Start, Edge.End, Edge.Bottom), bleed = 64f)
        assertEquals(Offset(-64f, 0f), shift)
        assertEquals(Size(528f, 144f), box) // the panel lies wholly inside it, so all of it is painted
        assertEquals(Offset.Zero to Size(400f, 80f), glassBox(Size(400f, 80f), emptySet(), bleed = 64f))
    }

    @Test
    fun calmingDropsTheRipplesAndOffAlsoTheLight() {
        val s = LiquidState()
        s.touch(Offset(5f, 5f), down = true, step = 14f)
        s.motion = MotionLevel.Calm
        s.calm()
        assertTrue(s.ripples.isEmpty())
        assertNotNull(s.light)
        s.motion = MotionLevel.Off
        s.calm()
        assertNull(s.light)
    }

    @Test
    fun aGlassThatCanNotShowTouchesDoesNotRecordThem() {
        val s = LiquidState().apply { animated = false }
        s.touch(Offset(5f, 5f), down = true, step = 14f)
        assertNull(s.light)
        assertTrue(s.ripples.isEmpty())
    }

    @Test
    fun rippleSlotsAreRelativeToTheGlass() {
        val r = Ripple(Offset(100f, 50f), start = 0L)
        val slots = rippleSlots(listOf(r), 1_000_000_000L, at = Offset(40f, 20f))
        assertEquals(60f, slots[0])
        assertEquals(30f, slots[1])
        assertEquals(1f, slots[2])
        assertEquals(-1f, slots[5]) // an empty slot
    }
}
