// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The Engle-Granger test of the pairs list against the desktop's `tradebot.analysis.pairs.cointegration`. */
class CointegrationGoldenTest {
    private val coint: Map<String, Any?> = golden["pairs"].obj()["cointegration"].obj()

    @Test
    fun statHedgeRatioPValueAndLevelMatchTheDesktop() {
        for (case in coint["tests"].list().map { it.obj() }) {
            val got = Cointegration.test(case["a"].doubles(), case["b"].doubles())
            val name = case["name"]
            assertSeries(
                doubleArrayOf(case["stat"] as Double, case["beta"] as Double, case["p"] as Double),
                doubleArrayOf(got.stat, got.beta, got.p),
                "$name stat, beta, p", 1e-8,
            )
            assertEquals(case["level"] as Double, got.level, "$name level")
        }
    }

    @Test
    fun theFixturePairPassesAtFivePercentOneWayAndARandomWalkDoesNot() {
        val tests = coint["tests"].list().map { it.obj() }.associateBy { it["name"] }
        val ba = tests.getValue("b~a")
        assertTrue(Cointegration.test(ba["a"].doubles(), ba["b"].doubles()).passed)
        val walk = tests.getValue("a~walk")
        assertEquals(1.0, Cointegration.test(walk["a"].doubles(), walk["b"].doubles()).p)
    }

    @Test
    fun pValueInterpolationMatches() {
        val p = coint["p_value"].obj()
        val stats = p["stat"].doubles()
        assertSeries(p["p"].doubles(), DoubleArray(stats.size) { Cointegration.pValue(stats[it]) }, "p_value", 1e-12)
    }

    @Test
    fun lagCountsMatch() {
        for ((n, lags) in coint["lags"].obj()) assertEquals((lags as Double).toInt(), Cointegration.lags(n.toInt()), "lags($n)")
    }

    @Test
    fun tooFewCommonCandlesAreRefused() {
        val a = DoubleArray(29) { 100.0 + it }
        assertFailsWith<IllegalArgumentException> { Cointegration.test(a, a) }
    }

    @Test
    fun identicalLegsGiveNoVerdictInsteadOfCrashing() {
        val a = DoubleArray(100) { 100.0 + it % 7 }
        val r = Cointegration.test(a, a)
        assertEquals(1.0, r.p)
        assertEquals(1.0, r.level)
    }
}
