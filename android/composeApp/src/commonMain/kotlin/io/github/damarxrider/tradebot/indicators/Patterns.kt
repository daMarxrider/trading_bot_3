// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.math.abs
import kotlin.math.max

/*
 * Chart patterns and support / resistance levels from swing points (desktop #164, tradebot.analysis.patterns).
 * Every function is causal: a swing point at bar p needs `strength` candles on each side, so it (and a pattern
 * built on it) is only known on bar p + strength. Ported line by line and checked against the desktop's values.
 */

/** A swing high ([high]) or low at bar [index]. */
data class SwingPivot(val index: Int, val high: Boolean, val price: Double)

/** NaN if any value in [from]..[toExclusive) is NaN, as NumPy's max; NaN for an empty range. */
private fun maxOf(x: DoubleArray, from: Int, toExclusive: Int): Double {
    if (from >= toExclusive) return Double.NaN
    var m = Double.NEGATIVE_INFINITY
    for (i in from until toExclusive) {
        if (x[i].isNaN()) return Double.NaN
        if (x[i] > m) m = x[i]
    }
    return m
}

private fun minOf(x: DoubleArray, from: Int, toExclusive: Int): Double {
    if (from >= toExclusive) return Double.NaN
    var m = Double.POSITIVE_INFINITY
    for (i in from until toExclusive) {
        if (x[i].isNaN()) return Double.NaN
        if (x[i] < m) m = x[i]
    }
    return m
}

/**
 * Swing highs / lows: the highest high (lowest low) among [strength] candles on each side. Ties on the right are
 * allowed, on the left not, so a flat top counts once. Sorted by bar.
 */
fun swingPoints(high: DoubleArray, low: DoubleArray, strength: Int): List<SwingPivot> {
    val n = high.size
    val s = max(strength, 1)
    val out = mutableListOf<SwingPivot>()
    for (i in s until n - s) {
        if (high[i].isNaN() || low[i].isNaN()) continue
        if (high[i] > maxOf(high, i - s, i) && high[i] >= maxOf(high, i + 1, i + s + 1)) out += SwingPivot(i, true, high[i])
        if (low[i] < minOf(low, i - s, i) && low[i] <= minOf(low, i + 1, i + s + 1)) out += SwingPivot(i, false, low[i])
    }
    return out
}

private fun rel(a: Double, b: Double): Double = abs(a - b) / maxOf(abs(a), abs(b), 1e-12)

val CHART_PATTERNS = listOf(
    "double_top", "double_bottom", "head_shoulders", "inverse_head_shoulders", "ascending_triangle",
    "descending_triangle", "symmetrical_triangle", "bull_flag", "bear_flag", "rising_wedge", "falling_wedge", "bull_pennant",
    "bear_pennant", "cup_handle",
)
val BULLISH_CHART = listOf("double_bottom", "inverse_head_shoulders", "ascending_triangle", "bull_flag", "falling_wedge", "bull_pennant", "cup_handle")
val BEARISH_CHART = listOf("double_top", "head_shoulders", "descending_triangle", "bear_flag", "rising_wedge", "bear_pennant")

/** True on the bar each pattern of [CHART_PATTERNS] is confirmed (desktop `chart_patterns`, same defaults). */
fun chartPatterns(
    high: DoubleArray,
    low: DoubleArray,
    close: DoubleArray,
    strength: Int = 5,
    tol: Double = 0.03,
    depth: Double = 0.03,
    triangleBars: Int = 80,
    poleBars: Int = 10,
    flagBars: Int = 8,
    polePct: Double = 0.08,
    flagRetrace: Double = 0.5,
    cupBars: Int = 20,
    cupDepth: Double = 0.1,
    cupTol: Double = 0.05,
): Map<String, BooleanArray> {
    val n = close.size
    val out = CHART_PATTERNS.associateWith { BooleanArray(n) }
    if (n == 0) return out
    val s = max(strength, 1)
    val highs = mutableListOf<SwingPivot>()
    val lows = mutableListOf<SwingPivot>()
    val last = mutableMapOf<String, Int>()
    for (p in swingPoints(high, low, s)) {
        val bar = p.index + s
        (if (p.high) highs else lows) += p
        val same = if (p.high) highs else lows
        val other = if (p.high) lows else highs
        fun between(a: SwingPivot, b: SwingPivot) = other.filter { a.index < it.index && it.index < b.index }.map { it.price }

        if (same.size >= 2) {
            val a = same[same.size - 2]
            val b = same[same.size - 1]
            val mid = between(a, b)
            if (mid.isNotEmpty() && rel(a.price, b.price) <= tol) {
                val dip = if (p.high) kotlin.math.min(a.price, b.price) - mid.min() else mid.max() - kotlin.math.max(a.price, b.price)
                if (dip >= depth * kotlin.math.max(a.price, b.price)) out.getValue(if (p.high) "double_top" else "double_bottom")[bar] = true
            }
        }
        if (same.size >= 3) {
            val left = same[same.size - 3]
            val head = same[same.size - 2]
            val right = same[same.size - 1]
            val lift = if (p.high) head.price - kotlin.math.max(left.price, right.price) else kotlin.math.min(left.price, right.price) - head.price
            if (lift >= depth * head.price && rel(left.price, right.price) <= tol * 1.5 &&
                between(left, head).isNotEmpty() && between(head, right).isNotEmpty()
            ) {
                out.getValue(if (p.high) "head_shoulders" else "inverse_head_shoulders")[bar] = true
            }
        }
        if (highs.size >= 2 && lows.size >= 2) {
            val h1 = highs[highs.size - 2]
            val h2 = highs[highs.size - 1]
            val l1 = lows[lows.size - 2]
            val l2 = lows[lows.size - 1]
            if (kotlin.math.min(h1.index, l1.index) >= bar - triangleBars && (h2.price - l2.price) < (h1.price - l1.price)) {
                val hflat = rel(h1.price, h2.price) <= tol
                val lflat = rel(l1.price, l2.price) <= tol
                val hfall = h2.price < h1.price && !hflat
                val lrise = l2.price > l1.price && !lflat
                val name = when {
                    hflat && lrise -> "ascending_triangle"
                    lflat && hfall -> "descending_triangle"
                    hfall && lrise -> "symmetrical_triangle"
                    h2.price > h1.price && l2.price > l1.price && !hflat && !lflat -> "rising_wedge"
                    h2.price < h1.price && l2.price < l1.price && !hflat && !lflat -> "falling_wedge"
                    else -> null
                }
                if (name != null && (last[name] ?: -1) <= kotlin.math.min(h1.index, l1.index)) {
                    out.getValue(name)[bar] = true
                    last[name] = bar
                }
            }
        }
        if (!p.high && highs.size >= 2) { // cup and handle: the handle's low is the last swing point
            val a = highs[highs.size - 2]
            val rim = highs[highs.size - 1]
            val cup = lows.filter { a.index < it.index && it.index < rim.index }
            val span = rim.index - a.index
            if (cup.isNotEmpty() && rim.index < p.index && span >= cupBars) {
                val bottom = cup.minOf { it.price }
                val top = kotlin.math.min(a.price, rim.price)
                val size = top - bottom
                val handle = rim.price - p.price
                if (rel(a.price, rim.price) <= cupTol && size >= cupDepth * top && 0 < handle && handle <= 0.5 * size &&
                    p.index - rim.index <= span / 2
                ) {
                    var below = 0
                    for (i in a.index..rim.index) if (close[i] < bottom + 0.25 * size) below++
                    if (below.toDouble() / (rim.index - a.index + 1) >= 0.35 && (last["cup_handle"] ?: -1) <= a.index) {
                        out.getValue("cup_handle")[bar] = true
                        last["cup_handle"] = bar
                    }
                }
            }
        }
    }
    // flags: a sharp pole, then a small counter-move
    val span = poleBars + flagBars
    for (t in span until n) {
        val top = close[t - flagBars]
        val start = close[t - span]
        val fh = maxOf(high, t - flagBars + 1, t + 1)
        val fl = minOf(low, t - flagBars + 1, t + 1)
        val move = top - start
        if (!(start > 0)) continue
        val half = flagBars / 2
        var pennant = false
        if (half >= 2) {
            val first = maxOf(high, t - flagBars + 1, t - flagBars + 1 + half) - minOf(low, t - flagBars + 1, t - flagBars + 1 + half)
            val second = maxOf(high, t - half + 1, t + 1) - minOf(low, t - half + 1, t + 1)
            pennant = second <= 0.6 * first
        }
        if (move / start >= polePct && top - fl <= flagRetrace * move && fh <= maxOf(high, t - span, t - flagBars + 1) * (1 + tol)) {
            out.getValue(if (pennant) "bull_pennant" else "bull_flag")[t] = true
        } else if (-move / start >= polePct && fh - top <= flagRetrace * -move && fl >= minOf(low, t - span, t - flagBars + 1) * (1 - tol)) {
            out.getValue(if (pennant) "bear_pennant" else "bear_flag")[t] = true
        }
    }
    for (k in listOf("bull_flag", "bear_flag", "bull_pennant", "bear_pennant")) { // the first bar of a run only
        val x = out.getValue(k)
        for (i in x.indices.reversed()) if (i > 0 && x[i - 1]) x[i] = false
    }
    return out
}

/**
 * Nearest (support, resistance) per bar from the swing points known by then (desktop `support_resistance`): swing
 * points within [zone] of each other form one level, which counts with [minTouches] points or one on a candle with
 * [volumeMult] times the average volume of the 20 before; only points from the last [lookback] candles count.
 */
fun supportResistance(
    high: DoubleArray,
    low: DoubleArray,
    close: DoubleArray,
    volume: DoubleArray,
    strength: Int = 5,
    zone: Double = 0.01,
    minTouches: Int = 2,
    lookback: Int = 250,
    volumeMult: Double = 1.5,
): Pair<DoubleArray, DoubleArray> {
    val n = close.size
    val sup = DoubleArray(n) { Double.NaN }
    val res = DoubleArray(n) { Double.NaN }
    if (n == 0) return sup to res
    val heavy = BooleanArray(n)
    for (i in 1 until n) {
        val from = kotlin.math.max(0, i - 20)
        val base = (from until i).map { volume[it] }.filter { it.isFinite() }
        if (base.isNotEmpty() && volume[i].isFinite()) heavy[i] = volume[i] >= volumeMult * base.average()
    }
    val s = max(strength, 1)
    val byBar = swingPoints(high, low, s).groupBy { it.index + s }
    var known = listOf<SwingPivot>()
    var levels = DoubleArray(0)
    for (t in 0 until n) {
        val expired = known.isNotEmpty() && known[0].index < t - lookback
        if (t in byBar || expired) {
            known = (known + byBar[t].orEmpty()).filter { it.index >= t - lookback }
            val clusters = mutableListOf<Triple<Double, Int, Boolean>>() // mean price, touches, on heavy volume
            for (p in known.sortedBy { it.price }) {
                val lastCluster = clusters.lastOrNull()
                if (lastCluster != null && rel(lastCluster.first, p.price) <= zone) {
                    val (mean, touches, onHeavy) = lastCluster
                    clusters[clusters.lastIndex] = Triple((mean * touches + p.price) / (touches + 1), touches + 1, onHeavy || heavy[p.index])
                } else {
                    clusters += Triple(p.price, 1, heavy[p.index])
                }
            }
            levels = clusters.filter { it.second >= minTouches || it.third }.map { it.first }.toDoubleArray()
        }
        if (levels.isNotEmpty() && !close[t].isNaN()) {
            sup[t] = levels.filter { it <= close[t] }.maxOrNull() ?: Double.NaN
            res[t] = levels.filter { it > close[t] }.minOrNull() ?: Double.NaN
        }
    }
    return sup to res
}

/**
 * Support, resistance and point of control from the volume profile of the last [lookback] candles (desktop
 * `volume_levels`): rebuilt every [refresh] candles (default a tenth of [lookback]) from the candles up to then.
 */
fun volumeLevels(
    high: DoubleArray,
    low: DoubleArray,
    close: DoubleArray,
    volume: DoubleArray,
    lookback: Int = 250,
    bins: Int = 40,
    nodeMult: Double = 1.5,
    refresh: Int = 0,
): Triple<DoubleArray, DoubleArray, DoubleArray> {
    val n = close.size
    val sup = DoubleArray(n) { Double.NaN }
    val res = DoubleArray(n) { Double.NaN }
    val poc = DoubleArray(n) { Double.NaN }
    if (n == 0) return Triple(sup, res, poc)
    val tp = DoubleArray(n) { (high[it] + low[it] + close[it]) / 3 }
    val look = max(lookback, 2)
    val nb = max(bins, 3)
    val step = if (refresh > 0) refresh else max(look / 10, 1)
    var nodes = DoubleArray(0)
    var centre = Double.NaN
    for (t in 0 until n) {
        if (t % step == 0 && t >= 1) {
            val a = max(0, t - look + 1)
            val ok = (a..t).filter { tp[it].isFinite() && volume[it].isFinite() && high[it].isFinite() && low[it].isFinite() }
            nodes = DoubleArray(0)
            centre = Double.NaN
            if (ok.isNotEmpty()) {
                val loP = ok.minOf { low[it] }
                val hiP = ok.maxOf { high[it] }
                if (hiP > loP && ok.sumOf { volume[it] } > 0) {
                    val width = (hiP - loP) / nb
                    val hist = DoubleArray(nb)
                    for (i in ok) hist[((tp[i] - loP) / width).toInt().coerceIn(0, nb - 1)] += volume[i]
                    val mean = hist.average()
                    val peaks = (0 until nb).filter { b ->
                        val left = if (b == 0) 0.0 else hist[b - 1]
                        val right = if (b == nb - 1) 0.0 else hist[b + 1]
                        hist[b] > left && hist[b] >= right && hist[b] >= nodeMult * mean
                    }
                    nodes = peaks.map { loP + (it + 0.5) * width }.toDoubleArray()
                    var arg = 0
                    for (b in 1 until nb) if (hist[b] > hist[arg]) arg = b
                    centre = loP + (arg + 0.5) * width
                }
            }
        }
        poc[t] = centre
        if (nodes.isNotEmpty() && close[t].isFinite()) {
            sup[t] = nodes.filter { it <= close[t] }.maxOrNull() ?: Double.NaN
            res[t] = nodes.filter { it > close[t] }.minOrNull() ?: Double.NaN
        }
    }
    return Triple(sup, res, poc)
}

private fun flagOf(cond: BooleanArray, warm: Int): DoubleArray = DoubleArray(cond.size) { if (it < warm) Double.NaN else if (cond[it]) 1.0 else 0.0 }

private fun prev(x: DoubleArray): DoubleArray = shift(x, 1)

/** Marker codes per chart pattern: positive bullish, negative bearish, 10 neutral; the first listed wins a bar. */
private val CHART_CODES: Map<String, Int> = linkedMapOf(
    "double_bottom" to 1, "inverse_head_shoulders" to 2, "cup_handle" to 5, "ascending_triangle" to 3,
    "falling_wedge" to 6, "bull_pennant" to 7, "bull_flag" to 4,
    "double_top" to -1, "head_shoulders" to -2, "descending_triangle" to -3, "rising_wedge" to -6,
    "bear_pennant" to -7, "bear_flag" to -4, "symmetrical_triangle" to 10,
)

private val CHART_LABELS: Map<Int, String> = mapOf(
    1 to "▲ W", 2 to "▲ iH&S", 3 to "▲ Asc", 4 to "▲ Flag", 5 to "▲ Cup", 6 to "▲ Wedge", 7 to "▲ Pennant",
    -1 to "▼ M", -2 to "▼ H&S", -3 to "▼ Desc", -4 to "▼ Flag", -6 to "▼ Wedge", -7 to "▼ Pennant", 10 to "◆ Sym",
)

object ChartPatterns : Indicator(
    "chart_patterns", "Chart Patterns",
    "Chart patterns (double top/bottom, head and shoulders, triangles, wedges, flags, cup) with markers and alerts",
    Category.Levels,
    listOf(
        intParam("strength", 5, 2, 30, "candles on each side that make a swing point"),
        param("tolerance", 0.03, 0.005, 0.1, "relative difference still counted as equal (tops, shoulders)"),
        param("depth", 0.03, 0.005, 0.2, "least relative dip between two tops / rise between two bottoms"),
    ),
    listOf("pattern", "anchor", "bullish", "bearish") + CHART_PATTERNS, overlay = true,
    alerts = linkedMapOf(
        "bullish" to "any bullish chart pattern (double bottom, inverse H&S, ascending triangle, falling wedge, bull flag / pennant, cup and handle)",
        "bearish" to "any bearish chart pattern (double top, H&S, descending triangle, rising wedge, bear flag / pennant)",
        "double_top" to "double top confirmed",
        "double_bottom" to "double bottom confirmed",
        "head_shoulders" to "head and shoulders confirmed",
        "inverse_head_shoulders" to "inverse head and shoulders confirmed",
        "ascending_triangle" to "ascending triangle (flat top, rising lows)",
        "descending_triangle" to "descending triangle (flat bottom, falling highs)",
        "symmetrical_triangle" to "symmetrical triangle (falling highs, rising lows)",
        "bull_flag" to "bull flag (sharp rise, then a shallow pullback)",
        "bear_flag" to "bear flag (sharp fall, then a shallow bounce)",
        "rising_wedge" to "rising wedge (both edges rise and converge, bearish)",
        "falling_wedge" to "falling wedge (both edges fall and converge, bullish)",
        "bull_pennant" to "bull pennant (sharp rise, then a narrowing range)",
        "bear_pennant" to "bear pennant (sharp fall, then a narrowing range)",
        "cup_handle" to "cup and handle (rounded bottom between two level rims, then a small dip)",
    ),
    hidden = listOf("anchor"),
    labels = mapOf("pattern" to CHART_LABELS),
    labelAnchor = "anchor",
    labelSigns = true,
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val n = o.size
        val strength = p.int("strength")
        val f = chartPatterns(o.high, o.low, o.close, strength, p["tolerance"], p["depth"])
        val warm = 2 * strength + 1
        val code = DoubleArray(n) { Double.NaN }
        for (name in CHART_CODES.keys.reversed()) {
            val hits = f.getValue(name)
            for (i in 0 until n) if (hits[i]) code[i] = CHART_CODES.getValue(name).toDouble()
        }
        val bull = BooleanArray(n) { i -> BULLISH_CHART.any { f.getValue(it)[i] } }
        val bear = BooleanArray(n) { i -> BEARISH_CHART.any { f.getValue(it)[i] } }
        val out = linkedMapOf(
            "pattern" to DoubleArray(n) { if (it < warm) Double.NaN else code[it] },
            "anchor" to DoubleArray(n) { if (code[it] > 0) o.low[it] else o.high[it] },
            "bullish" to flagOf(bull, warm),
            "bearish" to flagOf(bear, warm),
        )
        for (k in CHART_PATTERNS) out[k] = flagOf(f.getValue(k), warm)
        return out
    }
}

object SupportResistance : Indicator(
    "support_resistance", "Support & Resistance", "Automatic support and resistance levels from swing points and volume",
    Category.Levels,
    listOf(
        intParam("strength", 5, 2, 30, "candles on each side that make a swing point"),
        param("zone", 0.01, 0.001, 0.05, "swing points this close (relative) form one level"),
        intParam("min_touches", 2, 1, 6, "swing points a level needs (or one on a high-volume candle)"),
        intParam("lookback", 250, 20, 2000, "candles back that swing points still count"),
        param("proximity", 0.01, 0.001, 0.05, "how close (relative) the close must be for the near alerts"),
    ),
    listOf("support", "resistance", "near_support", "near_resistance", "breakout_up", "breakout_down"), overlay = true,
    alerts = linkedMapOf(
        "near_support" to "the close is within the proximity of the support level",
        "near_resistance" to "the close is within the proximity of the resistance level",
        "breakout_up" to "the close crosses above the resistance that was valid the bar before",
        "breakout_down" to "the close crosses below the support that was valid the bar before",
    ),
    zones = mapOf("support" to ZoneStyle("up", "S"), "resistance" to ZoneStyle("down", "R")),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val strength = p.int("strength")
        val c = o.close
        val (sup, res) = supportResistance(o.high, o.low, c, o.volume, strength, p["zone"], p.int("min_touches"), p.int("lookback"))
        return levelFlags(c, sup, res, p["proximity"], 2 * strength + 1).let { flags -> linkedMapOf("support" to sup, "resistance" to res) + flags }
    }
}

/** near / breakout alerts of a support and resistance pair, NaN while warming up (shared by both level indicators). */
private fun levelFlags(c: DoubleArray, sup: DoubleArray, res: DoubleArray, band: Double, warm: Int): Map<String, DoubleArray> {
    val n = c.size
    val ps = prev(sup)
    val pr = prev(res)
    val pc = prev(c)
    return linkedMapOf(
        "near_support" to flagOf(BooleanArray(n) { c[it] <= sup[it] * (1 + band) }, warm),
        "near_resistance" to flagOf(BooleanArray(n) { c[it] >= res[it] * (1 - band) }, warm),
        "breakout_up" to flagOf(BooleanArray(n) { c[it] > pr[it] && pc[it] <= pr[it] }, warm),
        "breakout_down" to flagOf(BooleanArray(n) { c[it] < ps[it] && pc[it] >= ps[it] }, warm),
    )
}

object VolumeLevels : Indicator(
    "volume_levels", "Volume Levels", "Support and resistance at the high-volume nodes of the volume profile",
    Category.Levels,
    listOf(
        intParam("lookback", 250, 20, 2000, "candles the volume profile covers"),
        intParam("bins", 40, 10, 200, "price bins of the profile"),
        param("node_mult", 1.5, 1.0, 5.0, "volume a node needs, as a multiple of the average bin"),
        param("zone", 0.006, 0.001, 0.05, "height (relative) of the drawn band and of the near alerts"),
    ),
    listOf("support", "resistance", "poc", "near_support", "near_resistance", "breakout_up", "breakout_down"), overlay = true,
    alerts = linkedMapOf(
        "near_support" to "the close is inside the band of the support node",
        "near_resistance" to "the close is inside the band of the resistance node",
        "breakout_up" to "the close crosses above the resistance node that was valid the bar before",
        "breakout_down" to "the close crosses below the support node that was valid the bar before",
    ),
    hidden = listOf("support", "resistance", "poc"),
    usesVolume = true,
    zones = mapOf("support" to ZoneStyle("up", "S"), "resistance" to ZoneStyle("down", "R"), "poc" to ZoneStyle("muted", "POC", latestOnly = true)),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val c = o.close
        val (sup, res, poc) = volumeLevels(o.high, o.low, c, o.volume, p.int("lookback"), p.int("bins"), p["node_mult"])
        return linkedMapOf("support" to sup, "resistance" to res, "poc" to poc) + levelFlags(c, sup, res, p["zone"], 2)
    }
}
