// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The evolved rule's equity per part, each continuing where the one before ended (desktop `curves`), #286. */
class ChainedEquityTest {
    @Test
    fun eachPartContinuesTheOneBefore() {
        val train = doubleArrayOf(100.0, 110.0, 120.0)
        val valid = doubleArrayOf(100.0, 90.0)
        val test = doubleArrayOf(50.0, 55.0)
        val parts = chainedEquity(listOf("train" to train, "validation" to valid, "test" to test, "nothing" to DoubleArray(0)))
        assertEquals(listOf("train", "validation", "test"), parts.map { it.first })
        val (t, v, x) = parts.map { it.second }
        assertEquals(listOf(100.0, 110.0, 120.0), t.take(3))
        assertTrue(t.drop(3).all { it.isNaN() })
        assertEquals(listOf(120.0, 108.0), v.slice(3..4), "validation starts at training's end")
        assertEquals(listOf(108.0, 118.8), x.slice(5..6).map { kotlin.math.round(it * 1e9) / 1e9 }, "test starts at validation's end")
        assertTrue(x.take(5).all { it.isNaN() })
    }

    @Test
    fun aBaselineIsRightAlignedToTheParts() {
        assertEquals(listOf(3.0, 4.0), alignBaseline(doubleArrayOf(1.0, 2.0, 3.0, 4.0), 2).toList())
        val longer = alignBaseline(doubleArrayOf(5.0, 6.0), 4)
        assertTrue(longer[0].isNaN() && longer[1].isNaN())
        assertEquals(listOf(5.0, 6.0), longer.drop(2))
    }
}
