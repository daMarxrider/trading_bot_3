// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.indicators.Ohlc
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.sqrt

/*
 * Portfolio backtest (desktop #148, src/tradebot/backtest/portfolio.py), ported line by line: one shared account trades
 * several symbols with the same strategy. At most max_positions positions at a time (held ones keep their slot, free
 * slots go to the strongest new signals); the held slots' capital is split equally, by signal strength or by inverse
 * volatility; between rebalance dates positions drift with their prices. Fills at the close, fee + slippage on every
 * weight change, no leverage. The benchmark is buy & hold of the same basket.
 */

private const val EPS = 1e-9

enum class Allocation(val key: String, val label: String, val description: String) {
    Equal("equal", "Equal", "the same share for every held position"),
    Signal("signal", "By signal", "in proportion to the signal's strength"),
    Volatility("volatility", "Inverse volatility", "inverse volatility: calm symbols get more"),
}

enum class Rebalance(val key: String, val label: String, val description: String) {
    None("none", "Never", "never: positions drift with their prices"),
    Candle("candle", "Every candle", "every candle"),
    Week("week", "Weekly", "on the first candle of each week"),
    Month("month", "Monthly", "on the first candle of each month"),
    Quarter("quarter", "Quarterly", "on the first candle of each quarter"),
}

/** ISO year × 53 + ISO week of a UTC day (pandas' isocalendar, as the desktop keys weeks). */
private fun isoWeekKey(d: Day): Long {
    val thursday = d.plusDays(3 - d.weekday)
    val jan1 = Day(thursday.year, 1, 1)
    val week = (thursday.epochDay - jan1.epochDay) / 7 + 1
    return thursday.year * 53L + week
}

/** True on the candles where everything is set back to its target weight (never the first candle). */
fun rebalanceDays(timeSeconds: DoubleArray, rule: Rebalance): BooleanArray {
    val n = timeSeconds.size
    if (rule == Rebalance.None || n == 0) return BooleanArray(n)
    val keys = LongArray(n) { i ->
        val d = Day.ofMillis((timeSeconds[i] * 1000).toLong())
        when (rule) {
            Rebalance.Candle -> i.toLong()
            Rebalance.Week -> isoWeekKey(d)
            Rebalance.Month -> d.year * 12L + d.month
            else -> d.year * 4L + (d.month - 1) / 3
        }
    }
    return BooleanArray(n) { it > 0 && keys[it] != keys[it - 1] }
}

/** Closes and signals of all symbols on one time axis: the union of their candles inside the span all cover, carried forward. */
fun alignBasket(frames: Map<String, Ohlc>, signals: Map<String, DoubleArray>): Triple<DoubleArray, Array<DoubleArray>, Array<DoubleArray>> {
    val start = frames.values.maxOf { it.time!!.first() }
    val end = frames.values.minOf { it.time!!.last() }
    require(start < end) { "the symbols' histories do not overlap" }
    val index = frames.values.flatMap { f -> f.time!!.filter { it in start..end } }.toSortedSet().toDoubleArray()
    fun reindex(t: DoubleArray, v: DoubleArray, fill: Double): DoubleArray {
        var j = -1
        return DoubleArray(index.size) { i ->
            while (j + 1 < t.size && t[j + 1] <= index[i]) j++
            if (j < 0) fill else v[j]
        }
    }
    val symbols = frames.keys.toList()
    val close = Array(symbols.size) { k -> frames.getValue(symbols[k]).let { reindex(it.time!!, it.close, Double.NaN) } }
    val sig = Array(symbols.size) { k -> frames.getValue(symbols[k]).let { f -> reindex(f.time!!, signals.getValue(symbols[k]), Double.NaN).map { if (it.isNaN()) 0.0 else it }.toDoubleArray() } }
    return Triple(index, close, sig)
}

/** One symbol's trade in the shared account. */
data class BasketTrade(val symbol: String, val trade: Trade)

class BasketRun(
    val time: DoubleArray,
    val returns: DoubleArray,
    val equity: DoubleArray,
    /** Share of the account per symbol after each candle's trades (row per candle). */
    val weights: Array<DoubleArray>,
    /** Money each symbol made or lost, costs included (sums to the account's P&L). */
    val contribution: DoubleArray,
    val trades: List<BasketTrade>,
    val metrics: Metrics,
    val avgPositions: Double,
    val xirr: Double,
)

/** The shared account on aligned [close] and [signals] (one array per symbol, in [symbols] order). */
fun runPortfolio(
    symbols: List<String>,
    time: DoubleArray,
    close: Array<DoubleArray>,
    signals: Array<DoubleArray>,
    maxPositions: Int? = null,
    allocation: Allocation = Allocation.Equal,
    rebalance: Rebalance = Rebalance.None,
    fee: Double = 0.001,
    slippage: Double = 0.0,
    capital: Double = 10_000.0,
    volWindow: Int = 20,
): BasketRun {
    val nSym = symbols.size
    val bigT = time.size
    require(bigT >= 2) { "need at least two candles to backtest" }
    val slots = maxPositions ?: nSym
    require(slots >= 1) { "max_positions must be at least 1" }
    val cost = fee + slippage
    val r = Array(bigT) { t -> DoubleArray(nSym) { j -> if (t == 0) 0.0 else (close[j][t] / close[j][t - 1] - 1).let { x -> if (x.isNaN() || x.isInfinite()) 0.0 else x } } }
    // rolling std of the returns over vol_window candles, at least half of them (pandas' min_periods), ddof 1
    val minPeriods = maxOf(2, volWindow / 2)
    val vol = Array(bigT) { t ->
        DoubleArray(nSym) { j ->
            val from = maxOf(0, t - volWindow + 1)
            val xs = (from..t).map { r[it][j] }
            if (xs.size < minPeriods) Double.NaN else xs.average().let { m -> sqrt(xs.sumOf { (it - m) * (it - m) } / (xs.size - 1)) }
        }
    }
    val rebal = rebalanceDays(time, rebalance)
    val weights = Array(bigT) { DoubleArray(nSym) }
    val ret = DoubleArray(bigT)
    val contrib = DoubleArray(nSym)
    var w = DoubleArray(nSym)
    var prevSig = DoubleArray(nSym)
    var equity = capital
    for (t in 0 until bigT) {
        val gross = (0 until nSym).sumOf { w[it] * r[t][it] }
        val drift = if (1 + gross > EPS) DoubleArray(nSym) { w[it] * (1 + r[t][it]) / (1 + gross) } else DoubleArray(nSym)
        val s = DoubleArray(nSym) { signals[it][t] }
        val want = BooleanArray(nSym) { abs(s[it]) > EPS }
        val keep = BooleanArray(nSym) { want[it] && abs(drift[it]) > EPS && sign(drift[it]) == sign(s[it]) }
        var newOnes = BooleanArray(nSym) { want[it] && !keep[it] }
        val free = slots - keep.count { it }
        if (newOnes.count { it } > free) { // strongest signals first, ties in the given order
            val ranked = (0 until nSym).filter { newOnes[it] }.sortedWith(compareBy({ -abs(s[it]) }, { it }))
            newOnes = BooleanArray(nSym)
            ranked.take(maxOf(free, 0)).forEach { newOnes[it] = true }
        }
        val held = BooleanArray(nSym) { keep[it] || newOnes[it] }
        val target = DoubleArray(nSym)
        if (held.any { it }) {
            val share = held.count { it }.toDouble() / slots
            val hi = (0 until nSym).filter { held[it] }
            if (allocation == Allocation.Signal) {
                val total = hi.sumOf { abs(s[it]) }
                hi.forEach { target[it] = sign(s[it]) * share * abs(s[it]) / total }
            } else {
                val a = if (allocation == Allocation.Equal) DoubleArray(nSym) { 1.0 } else {
                    val v = vol[t]
                    val ok = BooleanArray(nSym) { v[it].isFinite() && v[it] > EPS }
                    val fill = hi.filter { ok[it] }.map { v[it] }.takeIf { it.isNotEmpty() }?.average() ?: 1.0 // warm-up: the others' average
                    DoubleArray(nSym) { 1.0 / (if (ok[it]) v[it] else fill) }
                }
                val total = hi.sumOf { a[it] }
                hi.forEach { target[it] = s[it] * share * a[it] / total }
            }
        }
        val reset = BooleanArray(nSym) { held[it] && (newOnes[it] || rebal[t] || abs(s[it] - prevSig[it]) > EPS) }
        val nw = DoubleArray(nSym) { if (held[it] && !reset[it]) drift[it] else 0.0 }
        for (i in 0 until nSym) if (reset[i]) nw[i] = target[i]
        val fixed = (0 until nSym).filter { held[it] && !reset[it] }.sumOf { abs(nw[it]) }
        val moved = (0 until nSym).filter { reset[it] }.sumOf { abs(nw[it]) }
        if (fixed + moved > 1 + EPS) { // no leverage: what is bought this candle gets the cash that is left
            val room = maxOf(1.0 - fixed, 0.0)
            for (i in 0 until nSym) if (reset[i]) nw[i] *= if (moved > 0) room / moved else 0.0
            if (fixed > 1) {
                val total = nw.sumOf { abs(it) }
                for (i in 0 until nSym) nw[i] /= total
            }
        }
        var paidTotal = 0.0
        for (i in 0 until nSym) {
            val paid = cost * abs(nw[i] - drift[i])
            paidTotal += paid
            contrib[i] += equity * (w[i] * r[t][i] - paid)
        }
        ret[t] = gross - paidTotal
        equity *= 1 + ret[t]
        w = nw
        weights[t] = nw.copyOf()
        prevSig = DoubleArray(nSym) { if (held[it]) s[it] else 0.0 }
    }
    val exposure = DoubleArray(bigT) { t -> weights[t].sumOf { abs(it) } }
    val trades = symbols.indices.flatMap { j -> // per symbol: the price move while held, its own fees
        val side = DoubleArray(bigT) { sign(weights[it][j]) }
        val unit = simulate(close[j], side, cost, 0.0)
        extractTrades(side, unit).map { BasketTrade(symbols[j], it) }
    }.sortedWith(compareBy({ it.trade.entry }, { it.symbol }))
    var eq = capital
    val equityCurve = DoubleArray(bigT) { eq *= 1 + ret[it]; eq }
    val metrics = computeMetrics(ret, exposure, trades.map { it.trade }, periodsPerYear(time))
    val avgPositions = weights.map { row -> row.count { abs(it) > EPS } }.average()
    val xirr = xirr(doubleArrayOf(time.first(), time.last()), doubleArrayOf(-capital, equityCurve.last()))
    return BasketRun(time, ret, equityCurve, weights, contrib, trades, metrics, avgPositions, xirr)
}

/** A basket run and its benchmark, buy & hold of the same basket. */
class BasketResult(val symbols: List<String>, val run: BasketRun, val benchmark: BasketRun, val closes: Array<DoubleArray>) {
    /** Portfolio XIRR minus the basket's: positive = the portfolio did better. */
    val excess: Double get() = run.xirr - benchmark.xirr

    /** Per symbol: P&L contribution, share of the time held, average weight while held, trades. */
    fun perSymbol(): List<List<Any>> = symbols.mapIndexed { j, s ->
        val w = run.weights.map { it[j] }
        val held = w.filter { abs(it) > EPS }
        listOf(s, run.contribution[j], held.size.toDouble() / w.size, if (held.isEmpty()) 0.0 else held.map { abs(it) }.average(), run.trades.count { it.symbol == s })
    }

    /** Pearson correlation of the symbols' candle returns on the aligned time axis (mockup C). */
    fun correlation(): Array<DoubleArray> {
        val rets = closes.map { c -> DoubleArray(c.size - 1) { (c[it + 1] / c[it] - 1).let { x -> if (x.isFinite()) x else 0.0 } } }
        return Array(symbols.size) { a ->
            DoubleArray(symbols.size) { b ->
                val x = rets[a]
                val y = rets[b]
                val mx = x.average()
                val my = y.average()
                val cov = x.indices.sumOf { (x[it] - mx) * (y[it] - my) }
                val sx = sqrt(x.sumOf { (it - mx) * (it - mx) })
                val sy = sqrt(y.sumOf { (it - my) * (it - my) })
                if (sx > 0 && sy > 0) cov / (sx * sy) else Double.NaN
            }
        }
    }
}

/** Trade [strategy] on every symbol of [frames] from one account, next to buy & hold of the same basket. */
fun basketBacktest(
    frames: Map<String, Ohlc>,
    strategy: Strategy,
    params: Map<String, Double> = emptyMap(),
    maxPositions: Int? = null,
    allocation: Allocation = Allocation.Equal,
    rebalance: Rebalance = Rebalance.None,
    fee: Double = 0.001,
    slippage: Double = 0.0,
    capital: Double = 10_000.0,
    volWindow: Int = 20,
): BasketResult {
    require(frames.isNotEmpty()) { "need at least one symbol" }
    val signals = frames.mapValues { (_, o) -> strategy.positions(o, params) } // each on its own full history (warm-up)
    val (time, close, sig) = alignBasket(frames, signals)
    val symbols = frames.keys.toList()
    val run = runPortfolio(symbols, time, close, sig, maxPositions, allocation, rebalance, fee, slippage, capital, volWindow)
    val bench = runPortfolio(symbols, time, close, Array(symbols.size) { DoubleArray(time.size) { 1.0 } }, null, Allocation.Equal, Rebalance.None, fee, slippage, capital)
    return BasketResult(symbols, run, bench, close)
}
