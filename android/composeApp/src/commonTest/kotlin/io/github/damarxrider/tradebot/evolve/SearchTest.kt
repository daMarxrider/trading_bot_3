// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import io.github.damarxrider.tradebot.backtest.sampleOhlc
import io.github.damarxrider.tradebot.indicators.Ohlc
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SearchTest {
    private val o: Ohlc = sampleOhlc(700, 86_400.0, 5)
    private val small = EvolveSettings(population = 24, generations = 4, seed = 7)

    @Test
    fun aSeededSearchIsRepeatableAndItsResultIsAValidProgram() = runTest {
        val a = Evolver(mapOf("X" to o), small).run()
        val b = Evolver(mapOf("X" to o), small).run()
        assertEquals(a.program.key, b.program.key)
        assertTrue(a.program.depth <= 6 && a.program.entry.size <= 40 && a.program.exit.size <= 40)
        assertEquals(4, a.history.size)
        val r = a.reports.single()
        assertTrue(r.test != null && r.validation != null && r.testBuyHold != null)
        assertEquals(o.size, r.train.positions.size + r.validation!!.positions.size + r.test!!.positions.size)
    }

    @Test
    fun theInitialPopulationIsRampedAndDistinct() {
        val e = Evolver(mapOf("X" to o), small)
        val pop = e.initialPopulation(40)
        assertEquals(40, pop.map { it.key }.distinct().size)
        assertTrue(pop.map { it.depth }.toSet().size > 1)
    }

    @Test
    fun variationKeepsProgramsValidAndWithinTheLimits() {
        val e = Evolver(mapOf("X" to o), small)
        val pop = e.initialPopulation(20)
        repeat(50) { i ->
            val c = e.mutate(e.crossover(pop[i % 20], pop[(i * 7) % 20]))
            assertTrue(c.depth <= e.maxDepth && c.entry.size <= e.maxSize, "$c")
            assertTrue(c.entry.unit == BOOL && c.exit.unit == BOOL)
            assertTrue(!c.entry.usesState, "the entry rule can't look at an open trade: $c")
        }
    }

    @Test
    fun fitnessPaysParsimonyPerNode() {
        val e = Evolver(mapOf("X" to o), small.copy(parsimony = 0.01, minTrades = 0))
        val ps = e.ps
        val close = Node(ps["close"])
        val sma = Node(ps["sma.value:price"], listOf(const(ps["sma.value:price"].args[0] as io.github.damarxrider.tradebot.indicators.ParamSpec, 20.0)))
        val p = Program(Node(ps["gt:price"], listOf(close, sma)), Node(ps["lt:price"], listOf(close, sma)))
        val raw = Evolver(mapOf("X" to o), small.copy(parsimony = 0.0, minTrades = 0)).fitness(p)
        assertEquals(raw - 0.01 * p.size, e.fitness(p), 1e-12)
    }

    @Test
    fun shuffledCandlesKeepEveryMove() {
        val s = shuffleCandles(o, Random(3))
        val moves = { x: Ohlc -> (1 until x.size).map { Math.round(x.close[it] / x.open[it] * 1e9) }.sorted() }
        assertEquals(moves(o), moves(s))
        assertEquals(o.close[0], s.close[0])
    }

    @Test
    fun thePermutationTestRunsTheSearchOnNoise() = runTest {
        val phases = mutableListOf<String>()
        val r = evolve(mapOf("X" to o), small.copy(permutations = 2), phase = { phases += it })
        assertEquals(listOf("Evolving", "Shuffled prices 1/2", "Shuffled prices 2/2"), phases)
        assertEquals(2, r.permutation!!.shuffled.size)
        assertTrue(r.permutation!!.p in 0.0..1.0)
    }

    @Test
    fun tooLittleDataSaysSo() {
        assertFailsWith<IllegalArgumentException> { Evolver(mapOf("X" to sampleOhlc(40, 86_400.0, 1)), small.copy(segments = 8)) } // 24 training candles, 26 needed
        assertFailsWith<IllegalArgumentException> { Evolver(mapOf("X" to o), small.copy(validation = 0.5, test = 0.5)) }
    }

    @Test
    fun theBestResultPresetMatchesTheDesktop() {
        // desktop best_result_settings(1000, 1, level="best") and (500, 2, from_scratch=True, level="good")
        val b = EvolveSettings.bestResult(1000)
        assertEquals(listOf(1000, 120, 6, 40, 100, 3, 6), listOf(b.population, b.generations, b.maxDepth, b.maxSize, b.hallOfFame, b.segments, b.minTrades))
        assertEquals(io.github.damarxrider.tradebot.backtest.Aggregate.MeanStd, b.aggregate)
        val g = EvolveSettings.bestResult(500, 2, fromScratch = true, level = "good")
        assertEquals(listOf(1000, 120, 10, 70, 50, 3, 4, 10), listOf(g.population, g.generations, g.maxDepth, g.maxSize, g.hallOfFame, g.segments, g.minTrades, g.permutations))
        // desktop folds: good 0 below 1500 candles, else 3; best 0 below 600, else min(5, max(3, n / 1000))
        assertEquals(listOf(3, 0, 3, 5, 0), listOf(b.folds, g.folds, EvolveSettings.bestResult(2000, level = "good").folds, EvolveSettings.bestResult(9000).folds, EvolveSettings.bestResult(500).folds))
    }
}
