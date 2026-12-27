// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.heatmap

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The first screen's fields (#452): as large as their share, but none without room for its words. */
class HeatLayoutTest {
    private val world = listOf(38.0, 22.0, 12.0, 11.0, 10.0, 9.0, 6.0, 5.0, 3.5, 2.5, 1.0)
    private val funds = listOf(9500.0, 2100.0, 260.0, 120.0, 90.0, 12.0)

    @Test
    fun smallSharesGrowAndTheOthersKeepTheirProportions() {
        val shares = atLeast(listOf(80.0, 16.0, 3.0, 1.0), 0.1)
        assertEquals(1.0, shares.sum(), 1e-9)
        assertEquals(listOf(0.1, 0.1), shares.takeLast(2).map { (it * 1e9).toLong() / 1e9 })
        assertEquals(5.0, shares[0] / shares[1], 1e-9)
    }

    @Test
    fun aShareThatFallsBelowTheLeastBecauseOthersGrewGrowsToo() = assertTrue(atLeast(listOf(100.0, 11.0, 1.0, 1.0, 1.0), 0.1).all { it >= 0.1 - 1e-9 })

    @Test
    fun withTooManyForTheLeastAllAreAlike() = assertEquals(List(20) { 0.05 }, atLeast(List(20) { it + 1.0 }, 0.06))

    @Test
    fun everySectorHasRoomForItsWords() {
        // phones upright and on their side, a tablet; the system's font up to twice as large
        for ((w, h) in listOf(328f to 480f, 360f to 628f, 640f to 190f, 1100f to 640f)) for (scale in listOf(1f, 1.3f, 2f)) for (values in listOf(world, funds, listOf(1.0))) {
            val (fields, high) = roomyFields(values, w, h, 100 * scale, 68 * scale)
            val what = "$w x $h, font $scale, ${values.size}"
            assertTrue(fields.all { it.w >= 100 * scale - 1 && it.h >= 68 * scale - 1 }, "$what: $fields")
            assertTrue(high >= h && fields.all { it.x + it.w <= w + 0.5f && it.y + it.h <= high + 0.5f }, what)
            assertTrue(abs(fields.sumOf { (it.w * it.h).toDouble() } - w * high) < w * high * 0.001, what)
            if (scale == 1f) assertTrue(high < maxOf(h, 340f) * 1.05f, "$what is $high high") // no needless scrolling
        }
    }

    @Test
    fun nothingToShowIsNoField() {
        assertEquals(emptyList(), roomyFields(emptyList(), 300f, 300f, 100f, 60f).first)
        assertEquals(listOf(Field(0f, 0f, 0f, 0f)), squarify(listOf(1.0), 0.0, 10.0))
    }
}
