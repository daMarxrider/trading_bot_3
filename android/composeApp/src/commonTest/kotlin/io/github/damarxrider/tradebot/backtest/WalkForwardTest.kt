// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.doubles
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WalkForwardTest {
    @Test
    fun foldsAreLaidOutAsOnTheDesktop() {
        // the desktop's optimize.walkforward.plan for the same arguments
        assertEquals(listOf(Triple(0, 290, 412), Triple(122, 412, 534), Triple(244, 534, 656), Triple(366, 656, 778), Triple(488, 778, 900)), walkForwardPlan(900, 5))
        assertEquals(listOf(Triple(0, 290, 412), Triple(0, 412, 534), Triple(0, 534, 656), Triple(0, 656, 778), Triple(0, 778, 900)), walkForwardPlan(900, 5, anchored = true))
        assertEquals(listOf(Triple(0, 350, 500), Triple(150, 500, 650), Triple(300, 650, 800), Triple(450, 800, 900)), walkForwardPlan(900, 3, holdout = 100))
        assertEquals(listOf(Triple(0, 200, 275), Triple(75, 275, 350), Triple(150, 350, 425), Triple(225, 425, 500)), walkForwardPlan(500, 4, trainLength = 200))
        assertEquals(
            listOf(Triple(0, 250, 300), Triple(0, 300, 350), Triple(0, 350, 400), Triple(0, 400, 450), Triple(0, 450, 500)),
            walkForwardPlan(500, 4, testLength = 50, anchored = true, holdout = 50),
        )
        assertEquals(Triple(672, 904, 1000), walkForwardPlan(1000, 8).last())
    }

    @Test
    fun foldsThatDontFitSaySo() {
        val e = assertFailsWith<IllegalArgumentException> { walkForwardPlan(20, 5) }
        assertTrue(e.message!!.startsWith("5 folds don't fit into 20 candles"))
        assertFailsWith<IllegalArgumentException> { walkForwardPlan(100, 0) }
        assertFailsWith<IllegalArgumentException> { walkForwardPlan(100, 3, holdout = 100) }
    }

    @Test
    fun aWalkForwardRunTunesEveryFoldAndReportsTheHoldout() = runTest {
        val golden = parseJson(readTestResource("backtest/golden.json")).obj()
        val o = golden["candles"].obj().let { c ->
            Ohlc(c["open"].doubles(), c["high"].doubles(), c["low"].doubles(), c["close"].doubles(), c["time"].doubles(), c["volume"].doubles())
        }
        val phases = mutableListOf<String>()
        val r = walkForward(SmaCross, o, 3, SearchMethod.Genetic, Objective.Sharpe, Effort.Fast, 0.001, 0.0005, holdout = 100, phase = { phases += it })
        assertEquals(listOf("fold 1/3", "fold 2/3", "fold 3/3", "holdout"), phases)
        assertEquals(3, r.folds.size)
        assertTrue(r.holdout != null && r.holdout!!.holdout)
        r.folds.forEach { f -> assertEquals(f.end - f.split, r.testLength); assertTrue(f.outOfSample != null) }
        assertEquals(r.folds.map { it.outOfSample!! }.average(), r.mean!!, 1e-12)
        assertTrue(r.stability().keys.all { it in setOf("fast", "slow") })
        assertTrue(r.stability().values.all { it in 0.0..1.0 })
    }
}
