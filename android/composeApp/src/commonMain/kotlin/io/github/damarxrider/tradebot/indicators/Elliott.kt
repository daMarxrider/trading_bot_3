// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.math.abs
import kotlin.math.max

/*
 * Automatic Elliott wave detection (desktop tradebot.analysis.elliott), ported line by line:
 * an ATR zigzag finds the swings (each pivot known from the bar the reversal reached the threshold), impulses
 * 0-5 and A-B-C corrections are checked against the hard rules and graded by their Fibonacci proportions. The
 * labels are a hindsight view for drawing; the per-bar `state` uses confirmed pivots only and is safe for rules.
 */

/** A zigzag pivot: [kind] +1 swing high, -1 swing low; known from bar [confirmed]. */
data class WavePivot(val index: Int, val price: Double, val kind: Int, val confirmed: Int)

object ElliottWaveMath {
    private val IMPULSE_RATIOS = mapOf(
        "w2/w1" to listOf(0.5, 0.618), "w3/w1" to listOf(1.618, 2.618), "w4/w3" to listOf(0.236, 0.382), "w5/w1" to listOf(0.618, 1.0, 1.618),
    )
    private val CORRECTION_RATIOS = mapOf("B/A" to listOf(0.5, 0.618, 0.786), "C/A" to listOf(1.0, 1.618))
    private const val RATIO_TOLERANCE = 0.5

    /** Label text per wave code (hindsight drawing). */
    val LABELS: Map<Int, String> = mapOf(0 to "0", 1 to "1", 2 to "2", 3 to "3", 4 to "4", 5 to "5", 11 to "A", 12 to "B", 13 to "C")

    const val STATE_NONE = 0
    const val STATE_WAVE3 = 3
    const val STATE_WAVE4 = 4
    const val STATE_WAVE5 = 5
    const val STATE_IMPULSE_DONE = 10
    const val STATE_CORRECTION_DONE = 13

    /** Causal ATR zigzag: pivots alternate high / low, [WavePivot.confirmed] is when the reversal reached the threshold. */
    fun zigzag(high: DoubleArray, low: DoubleArray, atr: DoubleArray, swingAtr: Double): List<WavePivot> {
        val pivots = mutableListOf<WavePivot>()
        var direction = 0
        var hiI = -1
        var loI = -1
        var extI = -1
        var hi = 0.0
        var lo = 0.0
        var ext = 0.0
        for (t in atr.indices) {
            val thr = atr[t] * swingAtr
            if (thr.isNaN()) continue // ATR still warming up
            val h = high[t]
            val lw = low[t]
            when (direction) {
                1 -> if (h > ext) {
                    ext = h
                    extI = t
                } else if (ext - lw >= thr) {
                    pivots += WavePivot(extI, ext, 1, t)
                    direction = -1
                    ext = lw
                    extI = t
                }
                -1 -> if (lw < ext) {
                    ext = lw
                    extI = t
                } else if (h - ext >= thr) {
                    pivots += WavePivot(extI, ext, -1, t)
                    direction = 1
                    ext = h
                    extI = t
                }
                else -> {
                    if (hiI < 0 || h > hi) {
                        hi = h
                        hiI = t
                    }
                    if (loI < 0 || lw < lo) {
                        lo = lw
                        loI = t
                    }
                    if (hi - lo >= thr) {
                        if (loI < hiI) { // rose from the low: the low is the first pivot, now searching a high
                            pivots += WavePivot(loI, lo, -1, t)
                            direction = 1
                            ext = hi
                            extI = hiI
                        } else {
                            pivots += WavePivot(hiI, hi, 1, t)
                            direction = -1
                            ext = lo
                            extI = loI
                        }
                    }
                }
            }
        }
        return pivots
    }

    private fun closeness(ratio: Double, ideals: List<Double>): Double {
        val dev = ideals.minOf { abs(ratio - it) / it }
        return max(0.0, 1.0 - dev / RATIO_TOLERANCE)
    }

    /** Score of a (partial) impulse 0..5 in [direction] (+1 bullish), or null when a rule is broken. */
    fun impulseScore(prices: List<Double>, direction: Int): Double? {
        val p = prices.map { it * direction }
        val n = p.size
        if (n < 3 || !(p[1] > p[0])) return null
        val w1 = p[1] - p[0]
        val w2 = p[1] - p[2]
        if (!(0 < w2 && w2 < w1)) return null
        val parts = mutableListOf(closeness(w2 / w1, IMPULSE_RATIOS.getValue("w2/w1")))
        var w3 = 0.0
        if (n >= 4) {
            w3 = p[3] - p[2]
            if (!(p[3] > p[1])) return null
            parts += closeness(w3 / w1, IMPULSE_RATIOS.getValue("w3/w1"))
        }
        if (n >= 5) {
            val w4 = p[3] - p[4]
            if (!(w4 > 0 && p[4] > p[1])) return null // wave 4 must not overlap wave 1
            parts += closeness(w4 / w3, IMPULSE_RATIOS.getValue("w4/w3"))
        }
        if (n >= 6) {
            val w5 = p[5] - p[4]
            if (!(p[5] > p[3])) return null
            if (w3 < w1 && w3 < w5) return null // wave 3 is never the shortest
            parts += closeness(w5 / w1, IMPULSE_RATIOS.getValue("w5/w1"))
        }
        return parts.average()
    }

    /** Score of an A-B-C correction of an impulse in [direction] (prices: impulse end, A, B, C). */
    fun correctionScore(prices: List<Double>, direction: Int): Double? {
        val q = prices.map { it * direction }
        if (q.size != 4) return null
        val a = q[0] - q[1]
        val b = q[2] - q[1]
        if (!(a > 0 && 0 < b && q[2] < q[0] && q[3] < q[1])) return null
        val c = q[2] - q[3]
        return listOf(closeness(b / a, CORRECTION_RATIOS.getValue("B/A")), closeness(c / a, CORRECTION_RATIOS.getValue("C/A"))).average()
    }

    private fun direction(first: WavePivot): Int = if (first.kind == -1) 1 else -1

    /** Best non-overlapping impulses (0-5) and their A-B-C corrections as (pivot, label code). */
    fun labelWaves(pivots: List<WavePivot>, minScore: Double): List<Pair<WavePivot, Int>> {
        data class Candidate(val score: Double, val i: Int, val d: Int)
        val candidates = mutableListOf<Candidate>()
        for (i in 0 until pivots.size - 5) {
            val seq = pivots.subList(i, i + 6)
            val d = direction(seq[0])
            val s = impulseScore(seq.map { it.price }, d)
            if (s != null && s >= minScore) candidates += Candidate(s, i, d)
        }
        val taken = mutableListOf<Pair<Int, Int>>()
        val labels = mutableListOf<Pair<WavePivot, Int>>()
        fun free(a: Int, b: Int) = taken.all { (lo, hi) -> b <= lo || a >= hi }
        val ordered = candidates.sortedWith(compareByDescending<Candidate> { it.score }.thenByDescending { it.i }.thenByDescending { it.d })
        for ((_, i, d) in ordered) {
            if (!free(i, i + 5)) continue
            taken += i to i + 5
            for (k in 0..5) labels += pivots[i + k] to k
            val corr = pivots.subList(i + 5, minOf(i + 9, pivots.size))
            if (corr.size == 4 && free(i + 5, i + 8)) {
                val cs = correctionScore(corr.map { it.price }, d)
                if (cs != null && cs >= minScore) {
                    taken += i + 5 to i + 8
                    for (k in 1..3) labels += corr[k] to 10 + k
                }
            }
        }
        return labels.sortedBy { it.first.index }
    }

    /** (state, the setup's pivots, its score) implied by the confirmed pivots (newest last). */
    private fun classify(confirmed: List<WavePivot>, impulseEnd: Int?): Triple<Int, List<WavePivot>, Double> {
        val n = confirmed.size
        if (impulseEnd != null && n - 1 - impulseEnd in 1..3) {
            val k = n - 1 - impulseEnd
            val d = direction(confirmed[impulseEnd - 5])
            if (k < 3) return Triple(d * (10 + k), confirmed.subList(impulseEnd, n).toList(), 0.0)
            val cs = correctionScore(confirmed.subList(impulseEnd, n).map { it.price }, d)
            if (cs != null) return Triple(d * STATE_CORRECTION_DONE, confirmed.subList(impulseEnd, n).toList(), cs)
        }
        for ((size, state) in listOf(6 to STATE_IMPULSE_DONE, 5 to STATE_WAVE5, 4 to STATE_WAVE4, 3 to STATE_WAVE3)) {
            if (n < size) continue
            val seq = confirmed.subList(n - size, n).toList()
            val d = direction(seq[0])
            val s = impulseScore(seq.map { it.price }, d)
            if (s != null) return Triple(d * state, seq, s)
        }
        return Triple(STATE_NONE, emptyList(), 0.0)
    }

    /** Causal wave state per bar, and per bar where the pivots changed the setup's pivots and score. */
    class WaveStates(val state: IntArray, val score: DoubleArray, val setups: Map<Int, Pair<List<WavePivot>, Double>>)

    /** Per-bar causal wave state: the state at bar t uses only pivots confirmed at or before t. */
    fun waveStates(pivots: List<WavePivot>, bars: Int): IntArray = waveStatesFull(pivots, bars).state

    fun waveStatesFull(pivots: List<WavePivot>, bars: Int): WaveStates {
        val state = IntArray(bars)
        val score = DoubleArray(bars)
        val setups = HashMap<Int, Pair<List<WavePivot>, Double>>()
        val confirmed = mutableListOf<WavePivot>()
        var impulseEnd: Int? = null
        var current = STATE_NONE
        var currentScore = 0.0
        val order = pivots.sortedBy { it.confirmed }
        var j = 0
        for (t in 0 until bars) {
            var changed = false
            while (j < order.size && order[j].confirmed <= t) {
                confirmed += order[j]
                j++
                changed = true
            }
            if (changed) {
                val (st, seq, sc) = classify(confirmed, impulseEnd)
                current = st
                currentScore = sc
                if (abs(current) == STATE_IMPULSE_DONE) {
                    impulseEnd = confirmed.size - 1
                } else if (impulseEnd != null && confirmed.size - 1 - impulseEnd > 3) {
                    impulseEnd = null
                }
                setups[t] = seq to sc
            }
            state[t] = current
            score[t] = currentScore
        }
        return WaveStates(state, score, setups)
    }
}

object ElliottWaves : Indicator(
    "elliott", "Elliott Waves", "Automatic Elliott wave count (zigzag, wave labels, causal wave state)", Category.Levels,
    listOf(intParam("atr_period", 14, 5, 50), param("swing_atr", 4.0, 1.0, 10.0), param("min_score", 0.25, 0.0, 0.9)),
    listOf("zigzag", "wave", "state"), overlay = true,
    hidden = listOf("state"),
    labels = mapOf("wave" to ElliottWaveMath.LABELS),
    labelAnchor = "zigzag",
) {
    /** The zigzag pivots of [o] (shared with the elliott_wave strategy). */
    fun pivots(o: Ohlc, atrPeriod: Int, swingAtr: Double): List<WavePivot> =
        ElliottWaveMath.zigzag(o.high, o.low, Atr.line(o, atrPeriod), swingAtr)

    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val n = o.size
        val pivots = pivots(o, p.int("atr_period"), p["swing_atr"])
        val zz = DoubleArray(n) { Double.NaN }
        if (pivots.size >= 2) {
            for ((a, b) in pivots.zipWithNext()) {
                for (i in a.index..b.index) {
                    zz[i] = if (b.index == a.index) b.price else a.price + (b.price - a.price) * (i - a.index).toDouble() / (b.index - a.index)
                }
            }
        } else if (pivots.isNotEmpty()) {
            zz[pivots[0].index] = pivots[0].price
        }
        val wave = DoubleArray(n) { Double.NaN }
        for ((pivot, code) in ElliottWaveMath.labelWaves(pivots, p["min_score"])) wave[pivot.index] = code.toDouble()
        val state = ElliottWaveMath.waveStates(pivots, n)
        return linkedMapOf("zigzag" to zz, "wave" to wave, "state" to DoubleArray(n) { state[it].toDouble() })
    }
}
