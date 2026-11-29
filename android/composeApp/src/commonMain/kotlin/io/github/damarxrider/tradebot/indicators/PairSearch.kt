// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.math.ln
import kotlin.math.sqrt

/**
 * The pairs list's search, as the desktop's `find_pairs`: split the history in time, pick pairs on the first part
 * only (return correlation, then the Engle-Granger test corrected for how many pairs were tested), and keep a pair
 * only if it also holds up on the later part it wasn't picked on.
 */
object PairSearch {
    /** How the training test corrects for the number of pairs tested. */
    enum class Correction(val label: String) {
        /** Benjamini-Hochberg: about `level` of the kept pairs are false. */
        Fdr("False discovery rate"),

        /** `p ≤ level / n`: no more than `level` false pairs expected in the whole search. */
        Bonferroni("Bonferroni"),

        /** `p ≤ level`: lets many pairs through by chance in a big search. */
        None("None"),
    }

    class Candidate(
        val a: String,
        val b: String,
        /** Of the log returns, training part. */
        val correlation: Double,
        val train: Cointegration.Result,
        /** The same test on the part the selection never saw. */
        val test: Cointegration.Result,
        val beta: Double,
        /** On the test part with the training β; null when the gap doesn't revert. */
        val halfLife: Double?,
        /** The gap now, against the training part's mean and spread. */
        val zscore: Double,
    )

    class Scan(
        /** Pairs that passed the pre-filter and were tested. */
        val tested: Int,
        /** Pairs dropped by the correlation pre-filter. */
        val skipped: Int,
        /** Pairs the training test let through (after the correction). */
        val passedTrain: Int,
        /** Pairs a 5 % test passes with no real pairs at all. */
        val expectedByChance: Double,
        /** Passed the training test and held up on the test part, most negative test statistic first. */
        val found: List<Candidate>,
    )

    /** Which [pvalues] are significant at [level] after [correction] (the desktop's `significant`). */
    fun significant(pvalues: List<Double>, correction: Correction, level: Double): List<Boolean> {
        val n = pvalues.size
        return when {
            correction == Correction.None || n == 0 -> pvalues.map { it <= level }
            correction == Correction.Bonferroni -> pvalues.map { it <= level / n }
            else -> {
                val order = pvalues.indices.sortedBy { pvalues[it] } // stable, as Python's sorted
                var cut = 0
                order.forEachIndexed { k, i -> if (pvalues[i] <= level * (k + 1) / n) cut = k + 1 }
                val keep = order.take(cut).toSet()
                pvalues.indices.map { it in keep }
            }
        }
    }

    private fun correlation(x: DoubleArray, y: DoubleArray): Double {
        val mx = x.average()
        val my = y.average()
        var sxy = 0.0
        var sxx = 0.0
        var syy = 0.0
        for (t in x.indices) {
            sxy += (x[t] - mx) * (y[t] - my)
            sxx += (x[t] - mx) * (x[t] - mx)
            syy += (y[t] - my) * (y[t] - my)
        }
        return sxy / sqrt(sxx * syy)
    }

    /**
     * Searches [closes] (symbol to close prices on the same candles, NaN where one is missing). Candles where any
     * symbol is missing or not positive are dropped for all; at least 120 must be left.
     */
    fun search(
        closes: Map<String, DoubleArray>,
        split: Double = 0.6,
        minCorrelation: Double = 0.7,
        trainLevel: Double = 0.05,
        testLevel: Double = 0.10,
        halfLifeRange: ClosedFloatingPointRange<Double> = 2.0..60.0,
        correction: Correction = Correction.Fdr,
    ): Scan {
        val names = closes.keys.toList()
        val size = closes.values.firstOrNull()?.size ?: 0
        require(closes.values.all { it.size == size }) { "every symbol needs the same candles" }
        val rows = (0 until size).filter { t -> closes.values.all { it[t] > 0 } } // NaN compares false
        require(rows.size >= 120) { "need at least 120 candles all symbols share, have ${rows.size}" }
        val logs = names.map { n -> val c = closes.getValue(n); DoubleArray(rows.size) { ln(c[rows[it]]) } }
        val cut = (rows.size * split).toInt()
        val train = logs.map { it.copyOfRange(0, cut) }
        val test = logs.map { it.copyOfRange(cut, it.size) }
        val returns = train.map { l -> DoubleArray(l.size - 1) { l[it + 1] - l[it] } }

        val pairs = ArrayList<Pair<Int, Int>>()
        var skipped = 0
        for (i in names.indices) for (j in i + 1 until names.size) {
            if (correlation(returns[i], returns[j]) >= minCorrelation) pairs += i to j else skipped++
        }
        val tested = pairs.map { (i, j) -> Cointegration.testLogs(train[i], train[j]) }
        val keep = significant(tested.map { it.p }, correction, trainLevel)
        val found = ArrayList<Candidate>()
        for (k in pairs.indices) {
            if (!keep[k]) continue
            val (i, j) = pairs[k]
            val tr = tested[k]
            val te = Cointegration.testLogs(test[i], test[j])
            val hl = Pairs.halfLife(DoubleArray(test[i].size) { test[i][it] - tr.beta * test[j][it] })
            if (te.level > testLevel || hl == null || hl !in halfLifeRange) continue
            val spread = DoubleArray(cut) { train[i][it] - tr.beta * train[j][it] }
            val mean = spread.average()
            val std = sqrt(spread.sumOf { (it - mean) * (it - mean) } / (cut - 1))
            val now = (logs[i].last() - tr.beta * logs[j].last() - mean) / std
            found += Candidate(names[i], names[j], correlation(returns[i], returns[j]), tr, te, tr.beta, hl, now)
        }
        return Scan(pairs.size, skipped, keep.count { it }, pairs.size * 0.05, found.sortedBy { it.test.stat })
    }
}
