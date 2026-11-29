// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The pairs list's search against the desktop's `find_pairs` (`android/tools/indicator_goldens.py`). */
class PairSearchGoldenTest {
    private val search = golden["pairs"].obj()["search"].obj()
    private val closes: Map<String, DoubleArray> = search["closes"].obj().mapValues { it.value.doubles() }

    @Test
    fun countsAndFoundPairsMatchTheDesktop() {
        for (run in search["runs"].list().map { it.obj() }) {
            val correction = PairSearch.Correction.entries.first { it.name.lowercase() == run["correction"] }
            val got = PairSearch.search(closes, minCorrelation = run["min_correlation"] as Double, correction = correction)
            val what = run["correction"]
            assertEquals((run["tested"] as Double).toInt(), got.tested, "$what tested")
            assertEquals((run["skipped"] as Double).toInt(), got.skipped, "$what skipped")
            assertEquals((run["passed_train"] as Double).toInt(), got.passedTrain, "$what passed_train")
            assertEquals(run["expected_by_chance"] as Double, got.expectedByChance, 1e-12)
            val want = run["found"].list().map { it.obj() }
            assertEquals(want.map { "${it["a"]}/${it["b"]}" }, got.found.map { "${it.a}/${it.b}" }, "$what found")
            for ((w, c) in want.zip(got.found)) {
                assertSeries(
                    listOf("correlation", "train_stat", "test_stat", "beta", "half_life", "zscore")
                        .map { w[it] as Double }.toDoubleArray(),
                    doubleArrayOf(c.correlation, c.train.stat, c.test.stat, c.beta, c.halfLife ?: Double.NaN, c.zscore),
                    "$what ${c.a}/${c.b}", 1e-8,
                )
            }
        }
    }

    @Test
    fun theDriftingPairIsNotFound() {
        val found = PairSearch.search(closes, minCorrelation = 0.0, correction = PairSearch.Correction.None).found
        assertTrue(found.none { "DRIFT" in listOf(it.a, it.b) })
    }

    @Test
    fun correctionsMatchTheDesktop() {
        val s = search["significant"].obj()
        val p = s["p"].doubles().toList()
        for (c in PairSearch.Correction.entries) {
            assertEquals(s[c.name.lowercase()], PairSearch.significant(p, c, 0.05), c.name)
        }
    }

    @Test
    fun tooShortAHistoryIsRefused() {
        assertFailsWith<IllegalArgumentException> {
            PairSearch.search(closes.mapValues { it.value.copyOfRange(0, 100) })
        }
    }
}
