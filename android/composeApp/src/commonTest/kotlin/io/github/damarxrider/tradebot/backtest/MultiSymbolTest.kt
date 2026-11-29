// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Ohlc
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MultiSymbolTest {
    private fun frame(n: Int, seed: Int, start: Double = 1_600_000_000.0): Ohlc =
        sampleOhlc(n, 86_400.0, seed).let { o -> Ohlc(o.open, o.high, o.low, o.close, DoubleArray(n) { start + it * 86_400.0 }, o.volume) }

    @Test
    fun aggregatesAreTheDesktops() {
        val x = listOf(1.0, 3.0, 2.0, 6.0)
        assertEquals(3.0, Aggregate.Mean.of(x))
        assertEquals(2.5, Aggregate.Median.of(x))
        assertEquals(1.0, Aggregate.Min.of(x))
        assertEquals(3.0 - kotlin.math.sqrt(3.5), Aggregate.MeanStd.of(x), 1e-12) // population std, as NumPy
    }

    @Test
    fun shortHistoriesAreLeftOutAndAligningCutsToTheCommonDates() {
        val (kept, skipped) = selectFrames(mapOf("A" to frame(300, 1), "B" to frame(100, 2), "C" to frame(0, 3)), align = false)
        assertEquals(listOf("A"), kept.keys.toList())
        assertEquals(mapOf("C" to "no data", "B" to "only 100 of 300 candles"), skipped)
        val (aligned, _) = selectFrames(mapOf("A" to frame(300, 1), "B" to frame(300, 2, 1_600_000_000.0 + 50 * 86_400.0)), align = true)
        assertEquals(listOf(250, 250), aligned.values.map { it.size })
        assertFailsWith<IllegalArgumentException> { selectFrames(mapOf("C" to frame(0, 3)), align = false) }
    }

    @Test
    fun aCandidateMustBeatBuyAndHoldOnEnoughSymbols() = runTest {
        val frames = mapOf("A" to frame(400, 1), "B" to frame(400, 2), "C" to frame(400, 3))
        val all = MultiSymbolSearch(SmaCross, frames, Aggregate.Mean, 3, 0.001, 0.0, Objective.Sharpe, 16, 3)
        val none = MultiSymbolSearch(SmaCross, frames, Aggregate.Mean, 0, 0.001, 0.0, Objective.Sharpe, 16, 3)
        val p = SmaCross.resolve()
        assertTrue(none.score(p) != REJECTED)
        val per = frames.values.map { Optimizer(SmaCross, it, 0.001, 0.0, Objective.Sharpe) }
        val beating = per.count { it.rawScore(p) > it.buyHoldScore }
        assertEquals(if (beating < 3) REJECTED else none.score(p), all.score(p))
        val r = none.run(SearchMethod.Genetic)
        assertEquals(setOf("A", "B", "C"), r.perSymbol.keys)
        assertTrue(r.perSymbol.values.all { it.params == r.lead.params }) // one parameter set for all
    }

    @Test
    fun walkForwardOverSeveralSymbolsAndAMetaSearch() = runTest {
        val frames = mapOf("A" to frame(500, 1), "B" to frame(500, 2))
        val (wf, multis) = walkForwardMulti(SmaCross, frames, 3, SearchMethod.Genetic, Objective.Sharpe, 16, 3, 0.001, 0.0, Aggregate.Mean, holdout = 60)
        assertEquals(3, wf.folds.size)
        assertTrue(wf.holdout != null)
        assertEquals(4, multis.size)
        val phases = mutableListOf<String>()
        val meta = metaSearch(SmaCross, frames, MetaSettings(16, 3, 0), 3, 2, 60, SearchMethod.Genetic, Objective.Sharpe, Aggregate.Mean, 0.001, 0.0, phase = { phases += it })
        assertEquals(3, meta.trials.size)
        assertEquals(MetaSettings(16, 3, 0), meta.trials.first().settings) // the user's own settings first
        assertEquals(meta.trials.mapNotNull { it.score }.max(), meta.winner!!.score)
        assertTrue(meta.holdoutScore != null)
        assertTrue(phases.first().startsWith("combination 1/3"))
        assertFailsWith<IllegalArgumentException> {
            metaSearch(SmaCross, frames, MetaSettings(16, 3, 0), 2, 2, 0, SearchMethod.Genetic, Objective.Sharpe, Aggregate.Mean, 0.001, 0.0)
        }
    }
}
