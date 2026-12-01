// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.data.Day
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/*
 * Portfolio analytics (desktop #169, src/tradebot/portfolio_analytics.py): value over time rebuilt from the journal's
 * fills, time- and money-weighted return, a benchmark, correlation, risk shares and rebalancing. Days are UTC days
 * (epoch day numbers); a close series is (epoch millis, close) pairs, oldest first.
 */

typealias Closes = List<Pair<Long, Double>>

private fun dayOf(millis: Long): Long = Day.ofMillis(millis).epochDay.toLong()

/** Money paid in (+) or taken out (−) per day: a buy is amount × price + fee, a sell −(proceeds − fee). */
fun cashFlows(fills: List<Fill>): Map<Long, Double> {
    val rows = sortedMapOf<Long, Double>()
    for (f in fills) {
        val gross = f.amount * f.price
        val flow = if (f.side == "buy") gross + f.fee else -(gross - f.fee)
        val d = dayOf(f.time)
        rows[d] = (rows[d] ?: 0.0) + flow
    }
    return rows
}

/** The last close per UTC day. */
fun daily(close: Closes): Map<Long, Double> = sortedMapOf<Long, Double>().also { m -> close.forEach { (t, c) -> m[dayOf(t)] = c } }

/** Daily value per held symbol and in total, from the first fill to the last close (desktop `value_history`). */
class ValueHistory(val days: List<Long>, val bySymbol: Map<String, DoubleArray>, val total: DoubleArray)

fun valueHistory(fillsIn: List<Fill>, closes: Map<String, Closes>, end: Long? = null): ValueHistory? {
    val fills = fillsIn.filter { closes[it.symbol]?.isNotEmpty() == true }
    if (fills.isEmpty()) return null
    val start = fills.minOf { dayOf(it.time) }
    val dailies = fills.map { it.symbol }.distinct().associateWith { daily(closes.getValue(it)) }
    val last = dailies.values.maxOf { it.keys.last() }
    val stop = end?.let { dayOf(it) } ?: maxOf(last, start)
    val days = (start..stop).toList()
    val bySymbol = sortedMapOf<String, DoubleArray>()
    for ((sym, d) in dailies) {
        val moves = sortedMapOf<Long, Double>()
        fills.filter { it.symbol == sym }.forEach { f -> moves[dayOf(f.time)] = (moves[dayOf(f.time)] ?: 0.0) + (if (f.side == "buy") 1 else -1) * f.amount }
        var q = 0.0
        var px = Double.NaN
        val keys = d.keys.toList()
        var k = 0
        // closes on or before the first day carry in (desktop: reindex on the union, then ffill)
        while (k < keys.size && keys[k] < start) { px = d.getValue(keys[k]); k++ }
        bySymbol[sym] = DoubleArray(days.size) { i ->
            val day = days[i]
            moves[day]?.let { q += it }
            while (k < keys.size && keys[k] <= day) { px = d.getValue(keys[k]); k++ }
            q * px
        }
    }
    val total = DoubleArray(days.size) { i -> bySymbol.values.sumOf { v -> v[i].takeIf { !it.isNaN() } ?: 0.0 } }
    return ValueHistory(days, bySymbol, total)
}

/** Cumulative time-weighted return per day: day t is (V_t − F_t) / V_{t−1} − 1, so deposits don't count as gains. */
fun timeWeightedReturn(value: DoubleArray, days: List<Long>, flows: Map<Long, Double>): DoubleArray {
    var acc = 1.0
    return DoubleArray(value.size) { i ->
        val r = if (i == 0 || !(value[i - 1] > 0)) 0.0 else ((value[i] - (flows[days[i]] ?: 0.0)) / value[i - 1] - 1).let { if (it.isNaN()) 0.0 else it }
        acc *= 1 + r
        acc - 1
    }
}

/** (total, annualised) money-weighted return; null where there is no answer (no flows, under a day of history). */
fun moneyWeightedReturn(flows: Map<Long, Double>, endValue: Double, endDay: Long): Pair<Double?, Double?> {
    if (flows.isEmpty()) return null to null
    val paid = flows.values.filter { it > 0 }.sum()
    val total = if (paid != 0.0) (endValue + -flows.values.filter { it < 0 }.sum() - paid) / paid else null
    val years = flows.keys.map { (endDay - it) / 365.0 }
    val amounts = flows.values.map { -it }
    fun npv(r: Double) = amounts.indices.sumOf { amounts[it] * (1 + r).pow(years[it]) } + endValue
    var lo = -0.999
    var hi = 100.0
    if (years.max() <= 0 || npv(lo) * npv(hi) > 0) return total to null
    repeat(200) {
        val mid = (lo + hi) / 2
        if (npv(lo) * npv(mid) <= 0) hi = mid else lo = mid
    }
    return total to (lo + hi) / 2
}

/** Cumulative return of a benchmark from [startDay] (its last close on or before that day is the base). */
fun benchmarkReturn(close: Closes, startDay: Long, endDay: Long? = null): List<Pair<Long, Double>> {
    val c = daily(close)
    val s = c.filterKeys { it >= startDay }
    if (s.isEmpty()) return emptyList()
    val base = c.filterKeys { it <= startDay }.values.lastOrNull() ?: s.values.first()
    return s.filterKeys { endDay == null || it <= endDay }.map { it.key to it.value / base - 1 }
}

class PerformanceSummary(
    val value: Double, val invested: Double, val profit: Double, val twr: Double,
    val mwr: Double?, val mwrAnnual: Double?, val benchmark: Double?, val excess: Double?,
    /** The same money in the benchmark (#276): its value, money-weighted return, and how far the portfolio is ahead. */
    val shadow: Double? = null, val shadowMwr: Double? = null, val shadowMwrAnnual: Double? = null,
    val ahead: Double? = null, val aheadPp: Double? = null,
)

class Performance(
    val history: ValueHistory, val twr: DoubleArray, val bench: List<Pair<Long, Double>>, val summary: PerformanceSummary,
    /** The same money in the benchmark per day of [history] (#276); empty without a benchmark. */
    val shadow: DoubleArray = DoubleArray(0),
)

/**
 * The same money in the benchmark (desktop `shadow_benchmark`, #276): each day's net flow buys (in) or sells (out)
 * benchmark units at that day's close, valued over [days]. A flow before the first close uses the first close;
 * selling more than the shadow holds empties it.
 */
fun shadowBenchmark(flows: Map<Long, Double>, close: Closes, days: List<Long>): DoubleArray {
    val c = daily(close)
    if (c.isEmpty() || days.isEmpty()) return DoubleArray(0)
    val keys = c.keys.toList()
    var k = 0
    var px = c.getValue(keys.first()) // bfill for days before the first close
    var units = 0.0
    return DoubleArray(days.size) { i ->
        while (k < keys.size && keys[k] <= days[i]) { px = c.getValue(keys[k]); k++ }
        val f = flows[days[i]] ?: 0.0
        if (f != 0.0 && px > 0) units = maxOf(0.0, units + f / px)
        units * px
    }
}

/** The first day of a period chip (desktop `period_start`) ending on [endDay]: "1m", "3m", "ytd", "1y"; "all" is null. */
fun periodStart(name: String, endDay: Long): Long? {
    val e = Day.ofEpochDay(endDay)
    fun monthsBack(n: Int): Long {
        val total = e.year * 12 + (e.month - 1) - n
        val y = total.floorDiv(12)
        val m = total.mod(12) + 1
        val last = Day(if (m == 12) y + 1 else y, if (m == 12) 1 else m + 1, 1).plusDays(-1).day
        return Day(y, m, minOf(e.day, last)).epochDay
    }
    return when (name) {
        "1m" -> monthsBack(1)
        "3m" -> monthsBack(3)
        "ytd" -> Day(e.year, 1, 1).epochDay
        "1y" -> monthsBack(12)
        "all" -> null
        else -> throw IllegalArgumentException("unknown period $name: 1m, 3m, ytd, 1y or all")
    }
}

/**
 * The portfolio's performance from the journal's fills, against a benchmark (desktop `performance`). [startDay] (a
 * period's first day) restarts it there: the value on the day before is the first deposit, into both.
 */
fun performance(fills: List<Fill>, closes: Map<String, Closes>, benchmark: Closes? = null, startDay: Long? = null): Performance? {
    val full = valueHistory(fills, closes) ?: return null
    var flows: Map<Long, Double> = cashFlows(fills.filter { closes[it.symbol]?.isNotEmpty() == true })
    var h = full
    if (startDay != null && startDay > full.days.first()) {
        val i0 = full.days.indexOfFirst { it >= startDay }
        if (i0 < 0) return null
        h = ValueHistory(full.days.drop(i0), full.bySymbol.mapValues { it.value.copyOfRange(i0, it.value.size) }, full.total.copyOfRange(i0, full.total.size))
        val opening = if (i0 > 0) full.total[i0 - 1] else 0.0
        val kept = flows.filterKeys { it >= h.days.first() }.toSortedMap()
        if (opening != 0.0) kept[h.days.first()] = (kept[h.days.first()] ?: 0.0) + opening
        flows = kept
    }
    val twr = timeWeightedReturn(h.total, h.days, flows)
    val endValue = h.total.last()
    val (mwr, annual) = moneyWeightedReturn(flows, endValue, h.days.last())
    val hasBench = benchmark != null && benchmark.isNotEmpty()
    val bench = if (hasBench) benchmarkReturn(benchmark!!, h.days.first(), h.days.last()) else emptyList()
    val shadow = if (hasBench) shadowBenchmark(flows, benchmark!!, h.days) else DoubleArray(0)
    val b = bench.lastOrNull()?.second
    val sv = shadow.lastOrNull()
    val (sMwr, sAnnual) = if (sv != null) moneyWeightedReturn(flows, sv, h.days.last()) else null to null
    val aheadPp = if (annual != null && sAnnual != null) annual - sAnnual else if (mwr != null && sMwr != null) mwr - sMwr else null
    val invested = flows.values.sum()
    val summary = PerformanceSummary(
        endValue, invested, endValue - invested, twr.last(), mwr, annual, b, b?.let { twr.last() - it },
        sv, sMwr, sAnnual, sv?.let { endValue - it }, aheadPp,
    )
    return Performance(h, twr, bench, summary, shadow)
}

/** Daily returns per symbol on the days all of them trade (desktop `returns_frame`). */
fun returnsFrame(closes: Map<String, Closes>): Pair<List<String>, List<DoubleArray>> {
    val dailies = closes.filterValues { it.isNotEmpty() }.mapValues { daily(it.value) }
    val names = dailies.keys.toList()
    val common = dailies.values.map { it.keys }.reduce { a, b -> a intersect b }.sorted()
    val rows = common.zipWithNext { a, b -> DoubleArray(names.size) { j -> dailies.getValue(names[j]).getValue(b) / dailies.getValue(names[j]).getValue(a) - 1 } }
    return names to rows
}

/** Correlation matrix of the daily returns. */
fun correlationOf(closes: Map<String, Closes>): Pair<List<String>, Array<DoubleArray>> {
    val (names, rows) = returnsFrame(closes)
    val n = names.size
    val means = DoubleArray(n) { j -> rows.sumOf { it[j] } / rows.size }
    return names to Array(n) { a ->
        DoubleArray(n) { b ->
            val cov = rows.sumOf { (it[a] - means[a]) * (it[b] - means[b]) }
            val sa = sqrt(rows.sumOf { (it[a] - means[a]).pow(2) })
            val sb = sqrt(rows.sumOf { (it[b] - means[b]).pow(2) })
            cov / (sa * sb)
        }
    }
}

data class RiskShare(val symbol: String, val weight: Double, val volatility: Double, val riskShare: Double)

/** Per holding: weight, annualised volatility and its share of the portfolio's variance (the shares add up to 1). */
fun riskContributions(closes: Map<String, Closes>, weights: Map<String, Double>): List<RiskShare> {
    val (names, rows) = returnsFrame(closes.filterKeys { it in weights })
    if (rows.size < 2) return emptyList() // no common trading days to measure
    val n = names.size
    var w = DoubleArray(n) { weights.getValue(names[it]) }
    val sum = w.sum()
    if (sum != 0.0) w = DoubleArray(n) { w[it] / sum }
    val means = DoubleArray(n) { j -> rows.sumOf { it[j] } / rows.size }
    val cov = Array(n) { a -> DoubleArray(n) { b -> rows.sumOf { (it[a] - means[a]) * (it[b] - means[b]) } / (rows.size - 1) * 252 } }
    val cw = DoubleArray(n) { a -> (0 until n).sumOf { b -> cov[a][b] * w[b] } }
    val variance = (0 until n).sumOf { w[it] * cw[it] }
    return names.indices.map { i -> RiskShare(names[i], w[i], sqrt(cov[i][i]), if (variance > 0) w[i] * cw[i] / variance else Double.NaN) }
}

/** "AAPL=40, MSFT=60" (or AAPL:40, any scale) → weights adding up to 1 (desktop `parse_targets`). */
fun parseTargets(text: String): Map<String, Double> {
    val out = LinkedHashMap<String, Double>()
    for (part in text.replace(';', ',').split(',')) {
        if (part.isBlank()) continue
        val p = part.replace(':', '=')
        val eq = p.indexOf('=')
        val sym = (if (eq < 0) p else p.substring(0, eq)).trim()
        require(eq >= 0 && sym.isNotEmpty()) { "target '${part.trim()}': expected SYMBOL=percent" }
        require(sym !in out) { "target $sym is given twice" }
        val v = p.substring(eq + 1).trim()
        val weight = v.removeSuffix("%").trim().toDoubleOrNull() ?: throw IllegalArgumentException("target '${part.trim()}': '$v' is not a number")
        require(weight.isFinite()) { "target '${part.trim()}': the weight must be a finite number" }
        out[sym] = weight
    }
    val total = out.values.sum()
    require(out.isNotEmpty() && total > 0 && out.values.none { it < 0 }) { "targets must be positive numbers" }
    return out.mapValues { it.value / total }
}

data class RebalanceRow(val symbol: String, val value: Double, val weight: Double, val target: Double, val tradeValue: Double, val quantity: Double, val action: String)

/** What to buy or sell to reach the target weights with the money kept constant; drifts within [tolerance] stay. */
fun rebalance(values: Map<String, Double>, prices: Map<String, Double>, targets: Map<String, Double>, tolerance: Double = 0.0): List<RebalanceRow> {
    val total = values.values.sum()
    val tsum = targets.values.sum()
    val t = targets.mapValues { it.value / tsum }
    return (values.keys + t.keys).sortedBy { -(values[it] ?: 0.0) }.map { sym ->
        val cur = values[sym] ?: 0.0
        val tgt = t[sym] ?: 0.0
        val diff = tgt * total - cur
        val px = prices[sym]
        val skip = if (total != 0.0) abs(diff / total) <= tolerance else true
        val trade = if (skip) 0.0 else diff
        RebalanceRow(sym, cur, if (total != 0.0) cur / total else 0.0, tgt, trade, if (px != null && px != 0.0) trade / px else Double.NaN, if (trade == 0.0) "hold" else if (trade > 0) "buy" else "sell")
    }
}
