// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Ohlc
import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sqrt
import kotlin.random.Random

// The desktop backtester (src/tradebot/backtest/engine.py, metrics.py, baselines.py) for long-only strategies filled
// at the close: the position decided on candle t is filled at its close and earns the close-to-close return of
// t + 1; every change of position pays fee + slippage on the turnover. No look-ahead by construction.

const val SECONDS_PER_YEAR = 365.25 * 24 * 3600

/** Basis points as a fraction (5 -> 0.0005). */
fun bps(value: Double): Double = value / 10_000.0

/** Candles per year as observed in the data ([time] in seconds), so stock and crypto days both annualise right. */
fun periodsPerYear(time: DoubleArray): Double {
    if (time.size < 2) return 252.0
    val span = time.last() - time.first()
    return if (span > 0) (time.size - 1) / span * SECONDS_PER_YEAR else 252.0
}

/** Per-candle strategy returns of holding [positions] on [close]. */
fun simulate(close: DoubleArray, positions: DoubleArray, fee: Double = 0.001, slippage: Double = 0.0, fills: Fills? = null): DoubleArray {
    val cost = fee + slippage
    return DoubleArray(close.size) { t ->
        val pos = positions[t].let { if (it.isNaN()) 0.0 else it }
        val held = if (t == 0) 0.0 else positions[t - 1].let { if (it.isNaN()) 0.0 else it }
        val asset = if (t == 0) 0.0 else (close[t] / close[t - 1] - 1).let { if (it.isNaN()) 0.0 else it }
        var r = held * asset - cost * kotlin.math.abs(pos - held)
        if (fills != null) r += fills.adjust[t].let { if (it.isNaN()) 0.0 else it } - cost * fills.turnover[t].let { if (it.isNaN()) 0.0 else it }
        r
    }
}

/**
 * Fills away from the close per candle (desktop `Fills`, #150): [adjust] is added to the candle's return (the
 * fills' prices against what the close model would have earned), [turnover] is the turnover beyond the change of
 * position (2 for a buy and a sell inside one candle), charged the fee. Both 0 on candles filled at the close.
 */
class Fills(val adjust: DoubleArray, val turnover: DoubleArray)

/** One contiguous holding period: entry and exit candle indices, side and compounded return. */
data class Trade(val entry: Int, val exit: Int, val long: Boolean, val ret: Double)

/**
 * One trade per run of candles with the same position sign. A trade compounds the returns from its entry candle
 * (entry fee) through its exit candle (last move and exit fee); one still open is closed on the last candle.
 */
fun extractTrades(positions: DoubleArray, returns: DoubleArray, roundTrips: BooleanArray? = null): List<Trade> {
    val out = ArrayList<Trade>()
    var start = 0
    var side = 0.0
    for (t in 0..positions.size) {
        val cur = if (t < positions.size) sign(positions[t]) else 0.0
        if (cur != side) {
            if (side != 0.0) {
                val exit = minOf(t, positions.size - 1)
                var r = 1.0
                for (i in start..exit) r *= 1 + returns[i]
                out += Trade(start, exit, side > 0, r - 1)
            }
            start = t
            side = cur
        }
    }
    // a long trade opened and closed inside one candle (intrabar fills) is one more trade
    if (roundTrips != null && roundTrips.any { it }) {
        for (t in roundTrips.indices) if (roundTrips[t]) out += Trade(t, t, true, returns[t])
        out.sortBy { it.entry } // stable: a candle's regular trade before its round trip, as the desktop's sort
    }
    return out
}

fun maxDrawdown(equity: DoubleArray): Double {
    var peak = Double.NEGATIVE_INFINITY
    var worst = 0.0
    for (e in equity) {
        peak = max(peak, e)
        worst = max(worst, 1 - e / peak)
    }
    return worst
}

/** NumPy's population standard deviation (ddof 0); NaN for an empty array. */
private fun std(x: DoubleArray): Double {
    if (x.isEmpty()) return Double.NaN
    val m = x.average()
    return sqrt(x.sumOf { (it - m) * (it - m) } / x.size)
}

/** The desktop's metrics: the same keys and meanings as `compute_metrics`. */
data class Metrics(
    val totalReturn: Double,
    val cagr: Double,
    val sharpe: Double,
    val sortino: Double,
    val maxDrawdown: Double,
    val trades: Int,
    val winRate: Double,
    val profitFactor: Double,
    val exposure: Double,
)

fun computeMetrics(returns: DoubleArray, positions: DoubleArray, trades: List<Trade>, ppy: Double): Metrics {
    var eq = 1.0
    val equity = DoubleArray(returns.size) { eq *= 1 + returns[it]; eq }
    val last = equity.lastOrNull() ?: 1.0
    val years = if (returns.size > 1) (returns.size - 1) / ppy else 0.0
    val cagr = if (years > 0 && last > 0) last.pow(1 / years) - 1 else Double.NaN
    val sd = std(returns)
    val negatives = returns.filter { it < 0 }.toDoubleArray()
    val downside = if (negatives.size > 1) std(negatives) else 0.0
    val mean = returns.average()
    val wins = trades.map { it.ret }.filter { it > 0 }
    val losses = trades.map { it.ret }.filter { it <= 0 }
    val grossLoss = -losses.sum()
    return Metrics(
        totalReturn = last - 1,
        cagr = cagr,
        sharpe = if (sd > 0) mean / sd * sqrt(ppy) else 0.0,
        sortino = if (downside > 0) mean / downside * sqrt(ppy) else 0.0,
        maxDrawdown = maxDrawdown(equity),
        trades = trades.size,
        winRate = if (trades.isNotEmpty()) wins.size.toDouble() / trades.size else 0.0,
        profitFactor = if (grossLoss > 0) wins.sum() / grossLoss else if (wins.isNotEmpty()) Double.POSITIVE_INFINITY else 0.0,
        exposure = positions.count { it != 0.0 }.toDouble() / positions.size,
    )
}

/** A backtest: positions, per-candle returns, the account's equity, trades and metrics; [xirr] money-weighted. */
class BacktestResult(
    val name: String,
    val params: Map<String, Double>,
    val positions: DoubleArray,
    val returns: DoubleArray,
    val equity: DoubleArray,
    val trades: List<Trade>,
    val metrics: Metrics,
    val xirr: Double,
    /** Candles in which a position was liquidated (shorts / leverage); null when the margin model wasn't needed. */
    val liquidations: BooleanArray? = null,
)

/** Backtests given [positions] (one per candle) on [o]; the desktop's `from_positions` plus the lump-sum XIRR. */
fun fromPositions(
    o: Ohlc,
    positions: DoubleArray,
    name: String,
    params: Map<String, Double> = emptyMap(),
    fee: Double = 0.001,
    capital: Double = 10_000.0,
    slippage: Double = 0.0,
    margin: Margin? = null,
    funding: DoubleArray? = null,
    fills: Fills? = null,
): BacktestResult {
    require(o.size >= 2) { "need at least two candles to backtest" }
    val time = requireNotNull(o.time) { "candles need times" }
    val pos = DoubleArray(positions.size) { if (positions[it].isNaN()) 0.0 else positions[it] }
    var liquidations: BooleanArray? = null
    val returns = if (funding != null || needsMargin(pos, margin)) {
        require(fills == null) { "intrabar fills cannot be combined with shorts or leverage yet; use fills=close" }
        val (ret, liq) = simulateMargin(o.close, pos, fee, slippage, margin, o.low, o.high, funding, periodsPerYear(time))
        liquidations = liq
        ret
    } else {
        simulate(o.close, pos, fee, slippage, fills)
    }
    var eq = capital
    val equity = DoubleArray(returns.size) { eq *= 1 + returns[it]; eq }
    // a buy and a sell inside one candle that starts and ends flat
    val trips = fills?.let { f -> BooleanArray(pos.size) { t -> pos[t] == 0.0 && (t == 0 || pos[t - 1] == 0.0) && f.turnover[t] > 1.5 } }
    val trades = extractTrades(pos, returns, trips)
    val metrics = computeMetrics(returns, pos, trades, periodsPerYear(time))
    val xirr = xirr(doubleArrayOf(time.first(), time.last()), doubleArrayOf(-capital, equity.last()))
    return BacktestResult(name, params, pos, returns, equity, trades, metrics, xirr, liquidations)
}

/** Runs [strategy] with [params] on [o]. */
fun backtest(
    o: Ohlc,
    strategy: Strategy,
    params: Map<String, Double> = emptyMap(),
    fee: Double = 0.001,
    capital: Double = 10_000.0,
    slippage: Double = 0.0,
): BacktestResult {
    val (pos, fills) = strategy.run(o, params)
    return fromPositions(o, pos, strategy.id, strategy.resolve(params), fee, capital, slippage, fills = fills)
}

/**
 * Yearly rate at which the payments (negative [amounts]) grow into the payouts (positive), dated by [time] in
 * seconds; NaN if there is none. Bisection on log(1 + r), as the desktop's `xirr`.
 */
fun xirr(time: DoubleArray, amounts: DoubleArray): Double {
    val t = DoubleArray(time.size) { (time[it] - time[0]) / SECONDS_PER_YEAR }
    if (t.last() <= 0 || amounts.none { it < 0 } || amounts.none { it > 0 }) return Double.NaN
    val left = DoubleArray(t.size) { t.last() - t[it] }
    fun future(x: Double): Double = amounts.indices.sumOf { amounts[it] * exp(x * left[it]) }
    var lo = -10.0
    var hi = 10.0
    if (future(lo) < 0 || future(hi) > 0) return Double.NaN
    repeat(200) {
        val mid = (lo + hi) / 2
        if (future(mid) > 0) lo = mid else hi = mid
    }
    return expm1((lo + hi) / 2)
}

/** Everything invested at the close of the first candle and held: the first baseline a strategy has to beat. */
fun buyAndHold(o: Ohlc, fee: Double = 0.001, capital: Double = 10_000.0, slippage: Double = 0.0): BacktestResult =
    fromPositions(o, DoubleArray(o.size) { 1.0 }, BUY_HOLD, fee = fee, capital = capital, slippage = slippage)

const val BUY_HOLD = "buy & hold"
const val MONTHLY = "monthly investing"

/** True on the first candle of each UTC calendar month; the first candle always counts. */
fun monthStarts(time: DoubleArray): BooleanArray {
    fun month(s: Double): Long {
        val days = kotlin.math.floor(s / 86_400).toLong()
        val z = days + 719_468
        val era = z.floorDiv(146_097L)
        val doe = z - era * 146_097
        val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val m = if (mp < 10) mp + 3 else mp - 9
        val y = yoe + era * 400 + if (m <= 2) 1 else 0
        return y * 12 + m
    }
    val months = LongArray(time.size) { month(time[it]) }
    return BooleanArray(time.size) { it == 0 || months[it] != months[it - 1] }
}

/**
 * Invests [amount] (default capital / months) at the close of the first candle of each month. Returns are
 * time-weighted on the money already in; equity is holdings plus the capital still waiting as cash; [BacktestResult.xirr]
 * is the money-weighted return of the payments. The desktop's `monthly_investing`.
 */
fun monthlyInvesting(o: Ohlc, fee: Double = 0.001, capital: Double = 10_000.0, amount: Double? = null, slippage: Double = 0.0): BacktestResult {
    val time = requireNotNull(o.time) { "candles need times" }
    val cost = fee + slippage
    val close = o.close
    val buy = monthStarts(time)
    val each = amount ?: (capital / buy.count { it })
    val paid = DoubleArray(close.size) { if (buy[it]) each else 0.0 }
    val units = DoubleArray(close.size)
    var u = 0.0
    for (t in close.indices) { u += paid[t] * (1 - cost) / close[t]; units[t] = u }
    val returns = DoubleArray(close.size) { t ->
        val held = if (t == 0) 0.0 else units[t - 1]
        val before = held * close[t]
        val previous = if (t == 0) 0.0 else units[t - 1] * close[t - 1]
        val move = if (previous > 0) before / previous else 1.0
        val afterFee = if (before + paid[t] > 0) (before + paid[t] * (1 - cost)) / (before + paid[t]) else 1.0
        move * afterFee - 1
    }
    var spent = 0.0
    val equity = DoubleArray(close.size) { spent += paid[it]; capital - spent + units[it] * close[it] }
    val positions = DoubleArray(close.size) { if (units[it] > 0) 1.0 else 0.0 }
    val trades = extractTrades(positions, returns)
    val metrics = computeMetrics(returns, positions, trades, periodsPerYear(time))
    val buyIdx = buy.indices.filter { buy[it] }
    val xirr = xirr(
        (buyIdx.map { time[it] } + time.last()).toDoubleArray(),
        (buyIdx.map { -paid[it] } + units.last() * close.last()).toDoubleArray(),
    )
    return BacktestResult(MONTHLY, mapOf("amount" to each), positions, returns, equity, trades, metrics, xirr)
}

/** The desktop's Monte Carlo methods: same trades reordered, drawn with replacement, or in blocks. */
enum class McMethod { Shuffle, Bootstrap, Block }

/** Monte Carlo of a backtest's trade returns: final return and max drawdown per run, plus a fan of curves. */
class MonteCarlo(
    val method: McMethod,
    val runs: Int,
    val items: Int,
    val capital: Double,
    val ddThreshold: Double,
    val actualReturn: Double,
    val actualDrawdown: Double,
    val finalReturn: DoubleArray,
    val maxDrawdown: DoubleArray,
    /** Equity at the 5th, 50th and 95th percentile per step, over all runs. */
    val fan: Triple<DoubleArray, DoubleArray, DoubleArray>,
    val actualCurve: DoubleArray,
) {
    val probLoss: Double get() = finalReturn.count { it < 0 }.toDouble() / runs
    val probDrawdown: Double get() = maxDrawdown.count { it > ddThreshold }.toDouble() / runs
    fun band(values: DoubleArray) = Triple(percentile(values, 5.0), percentile(values, 50.0), percentile(values, 95.0))
}

/** NumPy's default (linear) percentile. */
fun percentile(values: DoubleArray, q: Double): Double {
    val s = values.sorted()
    if (s.isEmpty()) return Double.NaN
    val pos = q / 100 * (s.size - 1)
    val lo = pos.toInt()
    val hi = minOf(lo + 1, s.size - 1)
    return s[lo] + (s[hi] - s[lo]) * (pos - lo)
}

private fun curve(returns: DoubleArray, capital: Double): DoubleArray {
    var e = capital
    return DoubleArray(returns.size + 1) { if (it == 0) capital else { e *= 1 + returns[it - 1]; e } }
}

/** The desktop's `monte_carlo` on [returns] (per trade), [runs] times, seeded for repeatable results. */
fun monteCarlo(
    returns: DoubleArray,
    runs: Int = 1000,
    method: McMethod = McMethod.Bootstrap,
    blockLength: Int? = null,
    ddThreshold: Double = 0.2,
    capital: Double = 10_000.0,
    seed: Int = 0,
): MonteCarlo {
    require(runs >= 1) { "runs must be at least 1" }
    val r = returns.filter { it.isFinite() }.toDoubleArray()
    val n = r.size
    require(n > 0) { "nothing to resample: the backtest has no trades" }
    val rng = Random(seed)
    val b = max(1, minOf(blockLength ?: kotlin.math.round(sqrt(n.toDouble())).toInt(), n))
    val curves = Array(runs) {
        val drawn = when (method) {
            McMethod.Shuffle -> r.copyOf().also { a -> for (i in n - 1 downTo 1) { val j = rng.nextInt(i + 1); val t = a[i]; a[i] = a[j]; a[j] = t } }
            McMethod.Bootstrap -> DoubleArray(n) { r[rng.nextInt(n)] }
            McMethod.Block -> {
                val out = DoubleArray(n)
                var i = 0
                while (i < n) {
                    val start = rng.nextInt(n - b + 1)
                    for (k in 0 until b) { if (i < n) out[i++] = r[start + k] }
                }
                out
            }
        }
        curve(drawn, capital)
    }
    val actual = curve(r, capital)
    val steps = n + 1
    val fan = Triple(
        DoubleArray(steps) { s -> percentile(DoubleArray(runs) { curves[it][s] }, 5.0) },
        DoubleArray(steps) { s -> percentile(DoubleArray(runs) { curves[it][s] }, 50.0) },
        DoubleArray(steps) { s -> percentile(DoubleArray(runs) { curves[it][s] }, 95.0) },
    )
    return MonteCarlo(
        method, runs, n, capital, ddThreshold,
        actualReturn = actual.last() / capital - 1,
        actualDrawdown = maxDrawdown(actual),
        finalReturn = DoubleArray(runs) { curves[it].last() / capital - 1 },
        maxDrawdown = DoubleArray(runs) { maxDrawdown(curves[it]) },
        fan = fan,
        actualCurve = actual,
    )
}
