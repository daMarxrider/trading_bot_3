// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MonteCarloTest {
    private val trades = doubleArrayOf(0.1, -0.05, 0.2, -0.15, 0.05, -0.02, 0.08, -0.1)

    @Test
    fun shufflingKeepsTheFinalReturnAndVariesTheDrawdown() {
        val mc = monteCarlo(trades, runs = 300, method = McMethod.Shuffle, seed = 1)
        mc.finalReturn.forEach { assertEquals(mc.actualReturn, it, 1e-12) }
        assertTrue(mc.maxDrawdown.distinct().size > 1)
        assertEquals(if (mc.actualReturn < 0) 1.0 else 0.0, mc.probLoss, "every run ends the same")
    }

    @Test
    fun bootstrapVariesTheReturnAndTheFanIsOrdered() {
        val mc = monteCarlo(trades, runs = 500, seed = 2)
        assertTrue(mc.finalReturn.distinct().size > 10)
        val (lo, mid, hi) = mc.fan
        for (s in lo.indices) assertTrue(lo[s] <= mid[s] && mid[s] <= hi[s])
        assertEquals(10_000.0, mid[0])
        val again = monteCarlo(trades, runs = 500, seed = 2)
        assertEquals(mc.finalReturn.toList(), again.finalReturn.toList(), "a seed repeats")
    }

    @Test
    fun blocksDrawRunsOfConsecutiveTrades() {
        val mc = monteCarlo(doubleArrayOf(0.01, 0.02, 0.03, 0.04), runs = 50, method = McMethod.Block, blockLength = 4, seed = 3)
        mc.finalReturn.forEach { assertEquals(mc.actualReturn, it, 1e-12) } // the only block is the whole list
    }

    @Test
    fun percentileIsNumpysLinearOne() {
        assertEquals(2.5, percentile(doubleArrayOf(1.0, 2.0, 3.0, 4.0), 50.0))
        assertEquals(1.15, percentile(doubleArrayOf(1.0, 2.0, 3.0, 4.0), 5.0), 1e-12)
    }

    @Test
    fun noTradesNoMonteCarlo() {
        assertFailsWith<IllegalArgumentException> { monteCarlo(DoubleArray(0)) }
    }
}
