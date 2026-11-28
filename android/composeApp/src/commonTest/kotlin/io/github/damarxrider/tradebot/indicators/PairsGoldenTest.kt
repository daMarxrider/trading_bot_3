// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The pairs numbers against the desktop. The z-score divides a small gap by a small spread, so rounding differences
 * in the rolling statistics grow there; 1e-7 relative is still far below anything the page shows.
 */
class PairsGoldenTest {
    private val pairs = golden["pairs"].obj()
    private val a = pairs["a"].doubles()
    private val b = pairs["b"].doubles()

    @Test
    fun zScoreHedgeRatioAndChanceToCloseMatchTheDesktop() {
        for (case in pairs["cases"].list().map { it.obj() }) {
            val window = (case["window"] as Double).toInt()
            val kalman = case["method"] == "kalman"
            val got = Pairs.analyse(
                a, b, window, kalman, horizon = case["horizon"] as Double, exit = case["exit"] as Double,
                stop = case["stop"] as Double,
            )
            val what = "${case["method"]}($window, ${case["horizon"]}, ${case["exit"]}, ${case["stop"]})"
            assertSeries(case["beta"].doubles(), got.beta, "$what beta", 1e-7)
            assertSeries(case["correlation"].doubles(), got.correlation, "$what correlation", 1e-7)
            assertSeries(case["zscore"].doubles(), got.zscore, "$what zscore", 1e-7)
            assertSeries(case["half_life"].doubles(), got.halfLife, "$what half_life", 1e-6)
            assertSeries(case["probability"].doubles(), got.probability, "$what probability", 1e-6)
            assertTrue(got.probability.count { !it.isNaN() } > 50, "$what: too few probabilities to compare")
        }
    }

    @Test
    fun singleProbabilitiesIncludingTheEdgesMatch() {
        val p = pairs["probabilities"].obj()
        val z = p["z"].doubles()
        val kappa = p["kappa"].doubles()
        val got = DoubleArray(z.size) {
            Reversion.probability(z[it], kappa[it], p["horizon"] as Double, p["exit"] as Double, p["stop"] as Double)
        }
        assertSeries(p["probability"].doubles(), got, "probability", 1e-9)
    }

    @Test
    fun statsMatchTheDesktop() {
        val s = pairs["stats"].obj()
        val got = Pairs.stats(a, b)
        assertEquals((s["bars"] as Double).toInt(), got.bars)
        assertSeries(
            doubleArrayOf(s["correlation"] as Double, s["beta"] as Double, s["zscore"] as Double, s["half_life"] as Double,
                s["spread_mean"] as Double, s["spread_std"] as Double),
            doubleArrayOf(got.correlation, got.beta, got.zscore, assertNotNull(got.halfLife), got.spreadMean, got.spreadStd),
            "stats", 1e-9,
        )
    }

    @Test
    fun theChanceNeedsAnExitBelowTheStopAndAPositiveHorizon() {
        assertFailsWith<IllegalArgumentException> { Reversion.probability(1.0, 0.1, 30.0, 2.0, 2.0) }
        assertFailsWith<IllegalArgumentException> { Reversion.probability(1.0, 0.1, 0.0, 0.5, 4.0) }
        assertFailsWith<IllegalArgumentException> { Reversion.reversionSpeed(DoubleArray(10), window = 2) }
    }

    @Test
    fun aLongerHorizonNeverLowersTheChance() {
        val chances = listOf(1.0, 5.0, 30.0, 200.0, 5000.0).map { Reversion.probability(2.0, 0.05, it, 0.5, 4.0) }
        assertEquals(chances.sorted(), chances)
        assertTrue(chances.all { it in 0.0..1.0 })
    }
}
