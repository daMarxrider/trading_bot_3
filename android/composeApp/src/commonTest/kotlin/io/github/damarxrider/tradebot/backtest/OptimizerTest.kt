// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.assertSeries
import io.github.damarxrider.tradebot.indicators.doubles
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class OptimizerTest {
    private val golden = parseJson(readTestResource("backtest/golden.json")).obj()
    private val o: Ohlc = golden["candles"].obj().let { c ->
        Ohlc(c["open"].doubles(), c["high"].doubles(), c["low"].doubles(), c["close"].doubles(), c["time"].doubles(), c["volume"].doubles())
    }
    private val fee = golden["fee"] as Double
    private val slippage = golden["slippage"] as Double

    @Test
    fun fitnessMatchesTheDesktopOptimizer() {
        for (case in golden["fitness"].list().map { it.obj() }) {
            val strategy = Strategies[case["name"] as String]
            val objective = Objective.entries.first { it.name.lowercase() == case["objective"] }
            val opt = Optimizer(strategy, o, fee, slippage, objective)
            val params = case["params"].list().map { p -> p.obj().mapValues { it.value as Double } }
            assertSeries(case["fitness"].doubles(), params.map { opt.evaluate(it) }.toDoubleArray(), "${strategy.id} $objective", 1e-9)
        }
    }

    @Test
    fun decodingClipsAndRoundsLikeTheDesktop() {
        val opt = Optimizer(RsiThreshold, o)
        val p = opt.decode(doubleArrayOf(0.5, 1.2, -0.1))
        assertEquals(26.0, p.getValue("period")) // 2 + 0.5 * 48
        assertEquals(50.0, p.getValue("lower"))
        assertEquals(50.0, p.getValue("upper"))
        assertEquals(mapOf("period" to 14.0, "lower" to 33.0, "upper" to 66.0), opt.decode(opt.encode(RsiThreshold.resolve())))
    }

    @Test
    fun tooFewTradesAreRejected() {
        val opt = Optimizer(RangeTrader, o, minTrades = 2)
        assertEquals(REJECTED, opt.evaluate(mapOf("buy_price" to 0.0, "sell_price" to 1e9, "stop_price" to 0.0)))
    }

    @Test
    fun bothSearchesNeverEndBelowTheStartingParameters() = runTest {
        for (method in SearchMethod.entries) {
            val opt = Optimizer(SmaCross, o, fee, slippage, population = 16, generations = 6, seed = 7)
            val start = opt.evaluate(SmaCross.resolve())
            val res = if (method == SearchMethod.Genetic) opt.genetic() else opt.swarm()
            assertTrue(res.fitness >= start, "$method: ${res.fitness} < $start")
            assertEquals(res.fitness, opt.evaluate(res.params), 1e-12, "$method: the reported fitness is the parameters' own")
            assertTrue(res.history.zipWithNext().all { (a, b) -> b >= a - 1e-12 }, "$method: the best only improves")
            assertNotNull(res.test, "out-of-sample backtest")
            assertEquals(o.size, res.train.positions.size + res.test!!.positions.size)
        }
    }

    @Test
    fun aSeedRepeatsTheSearch() = runTest {
        val a = Optimizer(BollingerReversion, o, population = 12, generations = 4, seed = 3).genetic()
        val b = Optimizer(BollingerReversion, o, population = 12, generations = 4, seed = 3).genetic()
        assertEquals(a.params, b.params)
        assertEquals(a.history, b.history)
    }

    @Test
    fun theGeneticSearchFindsAPlantedOptimum() = runTest {
        // RSI bounds shape the trades; on these candles a wide grid gives the best Sharpe a search should reach
        val opt = Optimizer(RsiThreshold, o, objective = Objective.Sharpe, population = 40, generations = 15, seed = 11)
        val res = opt.genetic()
        var gridBest = Double.NEGATIVE_INFINITY
        for (period in listOf(5.0, 14.0, 30.0)) for (lower in listOf(10.0, 25.0, 40.0)) for (upper in listOf(55.0, 70.0, 90.0)) {
            gridBest = maxOf(gridBest, opt.evaluate(mapOf("period" to period, "lower" to lower, "upper" to upper)))
        }
        assertTrue(res.fitness >= gridBest - 0.05, "search ${res.fitness} vs coarse grid $gridBest")
    }

    @Test
    fun aStrategyWithoutParametersCannotBeSearched() {
        assertFailsWith<IllegalArgumentException> { Optimizer(SmaCross, o, fixed = mapOf("fast" to 10.0, "slow" to 30.0)) }
    }
}
