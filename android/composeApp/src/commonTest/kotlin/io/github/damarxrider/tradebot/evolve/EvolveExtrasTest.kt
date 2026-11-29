// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import io.github.damarxrider.tradebot.backtest.sampleOhlc
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import io.github.damarxrider.tradebot.indicators.doubles
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EvolveExtrasTest {
    private val golden = parseJson(readTestResource("evolve/deflated.json")).obj()

    @Test
    fun theNormalDistributionMatchesPythons() {
        golden["cdf"].list().map { it.list() }.forEach { (x, y) -> assertEquals(y as Double, normalCdf(x as Double), 1e-14, "cdf($x)") }
        golden["inv"].list().map { it.list() }.forEach { (p, x) -> assertEquals(x as Double, normalInvCdf(p as Double), 1e-12, "inv($p)") }
    }

    @Test
    fun theDeflatedSharpeRatioMatchesTheDesktop() {
        golden["cases"].list().map { it.obj() }.forEach { c ->
            val (p, luck) = deflatedSharpe(c["returns"].doubles(), c["trials"].doubles(), (c["n"] as Double).toInt())
            assertEquals(c["p"] as Double, p, 1e-10)
            assertEquals(c["luck"] as Double, luck, 1e-12)
        }
    }

    private fun rsi(ps: PrimitiveSet, window: Double): Node {
        val diff = Node(ps["diff:price"], listOf(Node(ps["close"]), const(LAG, 1.0)))
        val up = Node(ps["wilder:dist"], listOf(Node(ps["pos:dist"], listOf(diff)), const(WINDOW, window)))
        val down = Node(ps["wilder:dist"], listOf(Node(ps["neg:dist"], listOf(diff)), const(WINDOW, window)))
        return Node(ps["div:dist,dist"], listOf(up, Node(ps["add:dist,dist"], listOf(up, down))))
    }

    @Test
    fun aSharedSubtreeBecomesAModuleWhoseConstantsStillVary() {
        val ps = PrimitiveSet.fromScratch()
        val level = ps["below:ratio"].args[1] as ParamSpec
        val programs = listOf(14.0, 20.0, 9.0, 14.0).map { w ->
            Program(Node(ps["below:ratio"], listOf(rsi(ps, w), const(level, 0.3))), Node(ps["held"], listOf(const(HOLD, 10.0))))
        }
        val lib = Library()
        val (grown, new) = lib.grow(programs, ps)
        assertTrue(new.isNotEmpty(), "the RSI shape repeats in all four programs")
        assertTrue(new.first().name in grown)
        val rewritten = lib.rewrite(programs[1])
        assertTrue(rewritten.entry.nodes().any { it.second.prim?.kind == "module" }, "$rewritten")
        // the module and its expansion trade the same way, and the window stays a parameter (20 here)
        val o = sampleOhlc(400)
        assertEquals(Evaluator(o).positions(programs[1]).toList(), Evaluator(o).positions(rewritten).toList())
        assertEquals(programs[1].key, expandModules(rewritten).key)
        assertTrue(rewritten.entry.nodes().any { (_, n) -> n.isConst && (n.value as Number).toDouble() == 20.0 })
    }

    @Test
    fun fromScratchUsesTheWholeToolkitAndStaysValid() = runTest {
        val o: Ohlc = sampleOhlc(900, 86_400.0, 11)
        val s = EvolveSettings(population = 24, generations = 6, fromScratch = true, joint = 4, polish = 1, libraryEvery = 2, seed = 5, permutations = 0, folds = 0)
        val r = Evolver(mapOf("X" to o), s).run()
        assertTrue(r.program.depth <= SCRATCH_LIMITS.first && r.program.entry.size <= SCRATCH_LIMITS.second)
        assertNotNull(r.deflated, "from scratch reports the deflated Sharpe ratio")
        assertTrue(r.deflated!!.trials >= 1)
        assertEquals("test", r.unseen)
        val again = Evolver(mapOf("X" to o), s).run()
        assertEquals(r.program.key, again.program.key, "a seeded run repeats")
    }

    @Test
    fun walkForwardFoldsAndTheLuckCheckRunAsOnTheDesktop() = runTest {
        val o: Ohlc = sampleOhlc(1200, 86_400.0, 4)
        val phases = mutableListOf<String>()
        val r = evolve(mapOf("X" to o), EvolveSettings(population = 16, generations = 3, seed = 9, permutations = 2, folds = 2), phase = { phases += it })
        assertEquals(listOf("Evolving", "Shuffled prices 1/2", "Shuffled prices 2/2", "Walk-forward fold 1/2", "Walk-forward fold 2/2"), phases)
        assertEquals("test", r.permutation!!.part)
        assertEquals(r.aggregated("test")!!, r.permutation!!.score, 1e-12, "compared on the unseen part, not training")
        assertEquals(2, r.walkForward!!.folds.size)
        assertEquals(2, r.walkForward!!.scores().size)
        // the desktop's defaults: from scratch checks itself, otherwise not
        assertEquals(SCRATCH_PERMUTATIONS to SCRATCH_FOLDS, EvolveSettings(fromScratch = true).let { it.permutationRuns to it.foldRuns })
        assertEquals(0 to 0, EvolveSettings().let { it.permutationRuns to it.foldRuns })
    }
}

class AutoConfigTest {
    @Test
    fun autoConfigureKeepsTheTestPartOutAndHalvesThePool() = kotlinx.coroutines.test.runTest {
        val o = io.github.damarxrider.tradebot.backtest.sampleOhlc(1000, 86_400.0, 8)
        val labels = mutableListOf<String>()
        val c = autoConfigure(mapOf("X" to o), level = "good", candidates = 4, rounds = 2, population = 12, generations = 4, seed = 3, onTrial = { _, _, l -> labels += l })
        assertEquals(4 + 2, c.trials.size, "4 candidates, then the better half")
        assertEquals(listOf(0, 0, 0, 0, 1, 1), c.trials.map { it.round })
        assertEquals(0.2, c.settings.test)
        assertEquals(12, c.settings.population)
        assertTrue(labels.all { it.startsWith("round ") })
        assertTrue(c.report().first().startsWith("Chosen: max_depth"))
        assertTrue(c.report().last().startsWith("The newest 20 % of the data was kept out"))
        val held = holdOut(mapOf("X" to o), 0.2).getValue("X")
        assertEquals(800, held.size)
    }
}
