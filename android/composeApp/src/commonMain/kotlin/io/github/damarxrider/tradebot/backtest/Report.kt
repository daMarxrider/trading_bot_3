// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.Regime
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlin.math.abs
import kotlin.math.sqrt

/*
 * The report's extra numbers and the exports (desktop src/tradebot/backtest/report.py): the underwater curve, the
 * statistics the metrics lack, per-regime metrics (#168), the trade list as CSV and a self-contained HTML report.
 */

private const val DAY_SECONDS = 86_400.0

/** Fall from the running peak as a fraction (0 at a new high, -0.2 at 20 % below it). */
fun drawdownSeries(equity: DoubleArray): DoubleArray {
    var peak = Double.NEGATIVE_INFINITY
    return DoubleArray(equity.size) { peak = maxOf(peak, equity[it]); equity[it] / peak - 1.0 }
}

/** The numbers the metrics lack (desktop `report_stats`): fractions per trade, times in days. */
data class ReportStats(
    val expectancy: Double,
    val avgWin: Double,
    val avgLoss: Double,
    val longestLosingStreak: Int,
    val timeUnderWater: Double,
    val longestUnderWaterDays: Double,
    val avgHoldingDays: Double,
) {
    /** (label, value as the desktop's `fmt_stat` writes it). */
    val rows: List<Pair<String, String>>
        get() = listOf(
            "expectancy" to pct(expectancy), "avg win" to pct(avgWin), "avg loss" to pct(avgLoss),
            "longest losing streak" to longestLosingStreak.toString(), "time under water" to pct(timeUnderWater),
            "longest under water days" to "${formatFixed(longestUnderWaterDays, 1)} d", "avg holding days" to "${formatFixed(avgHoldingDays, 1)} d",
        )

    private fun pct(v: Double) = formatFixed(v * 100, 2).replace(",", "") + "%"
}

fun reportStats(equity: DoubleArray, timeSeconds: DoubleArray, trades: List<Trade>): ReportStats {
    val ret = trades.map { it.ret }
    val wins = ret.filter { it > 0 }
    val losses = ret.filter { it <= 0 }
    val dd = drawdownSeries(equity)
    val below = BooleanArray(dd.size) { dd[it] < 0 }
    var longest = 0.0
    var start: Int? = null
    for (i in below.indices) { // longest stretch from a peak until equity is back at it (or the end)
        if (below[i] && start == null) start = i
        val s = start
        if ((!below[i] || i == below.lastIndex) && s != null) {
            longest = maxOf(longest, (timeSeconds[i] - timeSeconds[if (s > 0) s - 1 else 0]) / DAY_SECONDS)
            start = null
        }
    }
    var best = 0
    var run = 0
    for (r in ret) {
        run = if (r <= 0) run + 1 else 0
        best = maxOf(best, run)
    }
    val hold = trades.map { (timeSeconds[it.exit] - timeSeconds[it.entry]) / DAY_SECONDS }
    return ReportStats(
        expectancy = if (ret.isNotEmpty()) ret.average() else 0.0,
        avgWin = if (wins.isNotEmpty()) wins.average() else 0.0,
        avgLoss = if (losses.isNotEmpty()) losses.average() else 0.0,
        longestLosingStreak = best,
        timeUnderWater = if (below.isNotEmpty()) below.count { it }.toDouble() / below.size else 0.0,
        longestUnderWaterDays = longest,
        avgHoldingDays = if (hold.isNotEmpty()) hold.average() else 0.0,
    )
}

/** One regime's row (desktop `regime_table`). */
data class RegimeRow(
    val regime: String,
    val bars: Int,
    val share: Double,
    val ret: Double,
    val meanReturn: Double,
    val sharpe: Double,
    val exposure: Double,
    val trades: Int,
    val winRate: Double,
)

/**
 * How the strategy did in bull / bear / sideways markets and in high / low volatility (#168). A bar's regime is the
 * one known when its position was taken (the bar before the return is earned).
 */
fun regimeTable(o: Ohlc, res: BacktestResult, params: Map<String, Double> = emptyMap()): List<RegimeRow> {
    val out = Regime.compute(o, params)
    val ret = res.returns
    val n = ret.size
    val ppy = periodsPerYear(o.time!!)
    val pos = DoubleArray(n) { if (it == 0) 0.0 else abs(res.positions[it - 1]) }
    val names = linkedMapOf("bull" to "bull", "bear" to "bear", "sideways" to "sideways", "high_vol" to "high volatility", "low_vol" to "low volatility")
    return names.map { (key, name) ->
        val at = out.getValue(key)
        val sel = BooleanArray(n) { it > 0 && at[it - 1] == 1.0 }
        val r = ret.filterIndexed { i, _ -> sel[i] }
        val count = r.size
        val mean = if (count > 0) r.average() else 0.0
        val std = if (count > 1) sqrt(r.sumOf { (it - mean) * (it - mean) } / (count - 1)) else 0.0
        val entered = res.trades.filter { at[it.entry] == 1.0 }
        RegimeRow(
            name, count, if (n > 0) count.toDouble() / n else 0.0,
            if (count > 0) r.fold(1.0) { acc, x -> acc * (1 + x) } - 1 else 0.0,
            mean, if (std > 0) mean / std * sqrt(ppy) else 0.0,
            if (count > 0) pos.filterIndexed { i, _ -> sel[i] }.average() else 0.0,
            entered.size, if (entered.isNotEmpty()) entered.count { it.ret > 0 }.toDouble() / entered.size else 0.0,
        )
    }
}

private fun isoDay(seconds: Double): String = Day.ofMillis((seconds * 1000).toLong()).toString()

private fun isoTime(seconds: Double): String {
    val day = isoDay(seconds)
    val sec = ((seconds % DAY_SECONDS) + DAY_SECONDS) % DAY_SECONDS
    val h = (sec / 3600).toInt()
    val m = ((sec % 3600) / 60).toInt()
    val s = (sec % 60).toInt()
    return "$day ${h.toString().padStart(2, '0')}:${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}+00:00"
}

/** The trade list as CSV, the desktop's columns: entry, exit, side, return, holding_days. */
fun tradesCsv(res: BacktestResult, timeSeconds: DoubleArray): String = buildString {
    append("entry,exit,side,return,holding_days\n")
    for (t in res.trades) {
        append(isoTime(timeSeconds[t.entry])).append(',').append(isoTime(timeSeconds[t.exit])).append(',')
        append(if (t.long) "long" else "short").append(',').append(t.ret).append(',')
        append((timeSeconds[t.exit] - timeSeconds[t.entry]) / DAY_SECONDS).append('\n')
    }
}

private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

private fun svgLine(values: DoubleArray, w: Int, h: Int, color: String, fill: Boolean = false, lo: Double? = null, hi: Double? = null): String {
    if (values.size < 2) return ""
    val low = lo ?: values.filter { !it.isNaN() }.minOrNull() ?: 0.0
    val high = hi ?: values.filter { !it.isNaN() }.maxOrNull() ?: 1.0
    val span = (high - low).takeIf { it != 0.0 } ?: 1.0
    val pts = values.indices.joinToString(" ") { i ->
        val x = w.toDouble() * i / (values.size - 1)
        val y = h - (values[i] - low) / span * h
        "${formatFixed(x, 1).replace(",", "")},${formatFixed(y, 1).replace(",", "")}"
    }
    if (fill) {
        val base = formatFixed(h - (0 - low) / span * h, 1).replace(",", "")
        return """<polygon points="0,$base $pts $w,$base" fill="$color" opacity="0.5"/>"""
    }
    return """<polyline points="$pts" fill="none" stroke="$color" stroke-width="1.5"/>"""
}

/** A self-contained HTML page (inline SVG, no external files): metrics, equity, underwater, monthly returns, regimes, trades. */
fun htmlReport(res: BacktestResult, o: Ohlc, title: String, regimes: List<RegimeRow>?): String {
    val time = o.time!!
    val eq = res.equity
    val dd = drawdownSeries(eq)
    val stats = reportStats(eq, time, res.trades)
    val m = res.metrics
    fun pct(v: Double, signed: Boolean = false) = (if (signed && v >= 0) "+" else "") + formatFixed(v * 100, 2).replace(",", "") + "%"
    val metricRows = listOf(
        "total return" to pct(m.totalReturn, true), "cagr" to pct(m.cagr, true), "sharpe" to formatFixed(m.sharpe, 2),
        "sortino" to formatFixed(m.sortino, 2), "max drawdown" to pct(m.maxDrawdown), "trades" to m.trades.toString(),
        "win rate" to pct(m.winRate), "profit factor" to formatFixed(m.profitFactor.takeIf { it.isFinite() } ?: 0.0, 2), "exposure" to pct(m.exposure),
    ) + stats.rows
    val rows = metricRows.joinToString("") { (k, v) -> "<tr><td>${esc(k)}</td><td>${esc(v)}</td></tr>" }
    val tradeRows = res.trades.joinToString("") { t ->
        "<tr><td>${isoDay(time[t.entry])}</td><td>${isoDay(time[t.exit])}</td><td>${if (t.long) "long" else "short"}</td>" +
            "<td>${formatFixed(t.ret * 100, 2)}%</td><td>${formatFixed((time[t.exit] - time[t.entry]) / DAY_SECONDS, 1)}</td></tr>"
    }
    val monthly = monthlyReturns(time, res.returns)
    val monthRows = monthly.groupBy { it.first }.toSortedMap().entries.joinToString("") { (year, cells) ->
        "<tr><td>$year</td>" + (1..12).joinToString("") { mo ->
            val v = cells.firstOrNull { it.second == mo }?.third
            "<td>${v?.let { formatFixed(it * 100, 1) }.orEmpty()}</td>"
        } + "</tr>"
    }
    val regimeHtml = regimes?.takeIf { it.isNotEmpty() }?.let { rs ->
        "<h2>By market regime</h2><table><tr><th>regime</th><th>bars</th><th>share</th><th>return</th><th>mean return</th><th>sharpe</th><th>exposure</th><th>trades</th><th>win rate</th></tr>" +
            rs.joinToString("") { r ->
                "<tr><td>${esc(r.regime)}</td><td>${r.bars}</td><td>${pct(r.share)}</td><td>${pct(r.ret)}</td><td>${pct(r.meanReturn)}</td>" +
                    "<td>${formatFixed(r.sharpe, 2)}</td><td>${pct(r.exposure)}</td><td>${r.trades}</td><td>${pct(r.winRate)}</td></tr>"
            } + "</table>"
    }.orEmpty()
    val worst = dd.minOrNull() ?: 0.0
    val span = if (time.isNotEmpty()) "${isoDay(time.first())} to ${isoDay(time.last())}" else ""
    return """<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>Backtest report: ${esc(title)}</title>
<style>body{background:#161a22;color:#dde;font-family:sans-serif;max-width:900px;margin:2em auto}
table{border-collapse:collapse}td,th{padding:3px 10px;border-bottom:1px solid #333;text-align:right}
td:first-child{text-align:left}svg{background:#1d222c}</style></head><body>
<h1>${esc(title)}</h1><p>$span</p>
<h2>Metrics</h2><table>$rows</table>
<h2>Equity</h2><svg width="800" height="200">${svgLine(eq, 800, 200, "#4aa3ff")}</svg>
<h2>Underwater (drawdown, worst ${formatFixed(worst * 100, 1)}%)</h2><svg width="800" height="120">${svgLine(dd, 800, 120, "#d64541", fill = true, lo = minOf(worst, -1e-9), hi = 0.0)}</svg>
<h2>Monthly returns (%)</h2><table><tr><th></th>${listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec").joinToString("") { "<th>$it</th>" }}</tr>$monthRows</table>
$regimeHtml
<h2>Trades (${res.trades.size})</h2><table><tr><th>entry</th><th>exit</th><th>side</th><th>return</th><th>days held</th></tr>$tradeRows</table>
</body></html>"""
}
