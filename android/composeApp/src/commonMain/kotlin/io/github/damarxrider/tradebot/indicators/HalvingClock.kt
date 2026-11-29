// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

/**
 * The Bitcoin halving schedule and the forecast of the next halvings, as the desktop's `tradebot.analysis.halving`.
 *
 * A halving comes every 210,000 blocks; the next one is forecast from the last at the mean seconds per block of the
 * completed epochs (the desktop's default estimator). [cycle] only uses halvings that had happened by each bar.
 */
object HalvingClock {
    const val INTERVAL = 210_000
    const val TARGET_SPACING = 600.0
    const val NOMINAL_DAYS = INTERVAL * TARGET_SPACING / Calendar.DAY

    /** [NOMINAL_DAYS] to two decimals (1458.33), the "4-year rule" reference line. */
    const val NOMINAL_DAYS_ROUNDED = 1458.33

    /** Block 0, 2009-01-03 18:15:05 UTC, then every halving so far (block timestamps, Unix seconds). */
    val STARTS: List<Double> = listOf(1_231_006_505.0, 1_354_116_278.0, 1_468_082_773.0, 1_589_225_023.0, 1_713_571_767.0)

    private fun meanSpacing(starts: List<Double>): Double {
        if (starts.size < 2) return TARGET_SPACING
        var sum = 0.0
        for (i in 1 until starts.size) sum += (starts[i] - starts[i - 1]) / INTERVAL
        return sum / (starts.size - 1)
    }

    /** Unix seconds of the next [count] halvings after the last of [starts] (genesis first). */
    fun predict(starts: List<Double> = STARTS, count: Int = 1): List<Double> {
        val step = INTERVAL * meanSpacing(starts)
        return List(count) { starts.last() + step * (it + 1) }
    }

    /** (start, predicted next halving) of each epoch, each predicted from the epochs before it, plus 3 forecast ones. */
    private val segments: List<Pair<Double, Double>> = run {
        val known = STARTS.indices.map { k -> STARTS[k] to predict(STARTS.subList(0, k + 1)).first() }
        val ahead = predict(STARTS, count = 4)
        known + ahead.zipWithNext()
    }

    /**
     * Per bar of [time] (Unix seconds): `days` since the latest halving (since genesis before the first one),
     * `days_to_next` until the next one as predicted at that bar, and `phase`, `days` as a share of the predicted
     * cycle. NaN before genesis and where the time is NaN.
     */
    fun cycle(time: DoubleArray): Map<String, DoubleArray> {
        val last = DoubleArray(time.size) { NAN }
        val next = DoubleArray(time.size) { NAN }
        for ((start, following) in segments) {
            for (t in time.indices) {
                if (time[t] >= start) {
                    last[t] = start
                    next[t] = following
                }
            }
        }
        return mapOf(
            "days" to series(time.size) { (time[it] - last[it]) / Calendar.DAY },
            "days_to_next" to series(time.size) { (next[it] - time[it]) / Calendar.DAY },
            "phase" to series(time.size) { (time[it] - last[it]) / (next[it] - last[it]) },
        )
    }
}
