// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Atr
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import io.github.damarxrider.tradebot.indicators.rollingStd
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** How a strategy is traded (desktop #149): long only, short only, or both. */
enum class Direction(val key: String, val label: String, val description: String) {
    Long("long", "Long", "Long only"),
    Short("short", "Short", "Short only: short on the strategy's sell signal"),
    LongShort("long_short", "Long & short", "Long and short: long on the buy signal, short on the sell signal"),
}

/**
 * Position sizing (desktop #147, src/tradebot/algorithms/sizing.py): how much to put on, a multiplier 0..1 on any
 * strategy's target. fixed: a fixed fraction; vol: volatility targeting; risk: fixed risk per trade (stop
 * [stop_atr] ATRs away, fixed at the entry); kelly: fractional Kelly from the strategy's own recent returns.
 */
enum class SizingModel(val key: String, val label: String, val description: String, val params: List<ParamSpec>) {
    Fixed("fixed", "Fixed", "Fixed fraction of the capital", listOf(
        ParamSpec("fraction", 0.5, 0.05, 1.0, "Share of the capital put on at each entry.", share = true),
    )),
    Vol("vol", "Volatility target", "Volatility target: a bigger position in quiet markets", listOf(
        ParamSpec("target_vol", 0.2, 0.02, 1.0, "Annual volatility the position aims for (0.2 = 20%). The size shrinks when the market gets wilder and grows when it calms down."),
        ParamSpec("window", 20.0, 5.0, 100.0, "Candles the volatility is measured over.", integer = true),
    )),
    Risk("risk", "Risk per trade", "Fixed risk per trade: the distance to the stop decides the size", listOf(
        ParamSpec("risk", 0.01, 0.002, 0.05, "Share of the capital lost when the stop is hit (0.01 = 1%).", share = true),
        ParamSpec("stop_atr", 2.0, 0.5, 6.0, "How far below the entry the stop sits, in ATRs. A wider stop means a smaller position."),
        ParamSpec("atr_period", 14.0, 5.0, 50.0, "Candles in the ATR.", integer = true),
    )),
    Kelly("kelly", "Kelly", "Fractional Kelly from the strategy's recent returns", listOf(
        ParamSpec("kelly_fraction", 0.5, 0.1, 1.0, "Share of the Kelly fraction to use (0.5 = half Kelly). Full Kelly is very aggressive.", share = true),
        ParamSpec("window", 100.0, 20.0, 500.0, "Candles the strategy's recent returns are measured over.", integer = true),
    )),
    ;

    /** Defaults filled in and every value checked. */
    fun resolve(given: Map<String, Double>): Map<String, Double> = params.associate { it.name to it.resolve(given[it.name] ?: it.default) }

    companion object {
        const val MIN_KELLY_BARS = 10
        fun of(key: String?): SizingModel? = entries.firstOrNull { it.key == key }
    }
}

/** Candles per year from the candle times (252 without them), as the sizing models count them. */
fun sizingPeriodsPerYear(o: Ohlc): Double {
    val t = o.time ?: return 252.0
    if (t.size < 2) return 252.0
    val diffs = DoubleArray(t.size - 1) { t[it + 1] - t[it] }.sorted()
    val step = if (diffs.size % 2 == 1) diffs[diffs.size / 2] else (diffs[diffs.size / 2 - 1] + diffs[diffs.size / 2]) / 2
    return if (step > 0) 365.25 * 86400 / step else 252.0
}

/** The size 0..1 per candle of [model] with parameters [p] for the signal [pos] (desktop `multiplier`). */
fun sizeMultiplier(model: SizingModel, o: Ohlc, pos: DoubleArray, p: Map<String, Double>): DoubleArray {
    val n = pos.size
    val close = o.close
    val ret = DoubleArray(n) { if (it == 0) 0.0 else (close[it] / close[it - 1] - 1).let { r -> if (r.isNaN()) 0.0 else r } }
    val m: DoubleArray = when (model) {
        SizingModel.Fixed -> DoubleArray(n) { p.getValue("fraction") }
        SizingModel.Vol -> {
            val w = p.getValue("window").toInt()
            val ppy = sizingPeriodsPerYear(o)
            val vol = rollingStd(ret, w)
            DoubleArray(n) { if (vol[it].isNaN()) 1.0 else p.getValue("target_vol") / max(vol[it] * sqrt(ppy), 1e-9) }
        }
        SizingModel.Risk -> {
            val atr = Atr.line(o, p.getValue("atr_period").toInt())
            val raw = DoubleArray(n) {
                val stop = max(p.getValue("stop_atr") * atr[it] / close[it], 1e-9)
                if (stop.isNaN() || atr[it].isNaN()) 1.0 else min(p.getValue("risk") / stop, 1.0)
            }
            // fixed at the last entry (flat to invested) until the position is closed
            var last = 0
            DoubleArray(n) { t ->
                val entry = abs(pos[t]) > 1e-9 && abs(if (t == 0) 0.0 else pos[t - 1]) <= 1e-9
                if (entry) last = t
                raw[last]
            }
        }
        SizingModel.Kelly -> {
            val w = p.getValue("window").toInt()
            val held = DoubleArray(n) { if (it == 0) 0.0 else pos[it - 1] }
            val inm = DoubleArray(n) { if (abs(held[it]) > 1e-9) 1.0 else 0.0 }
            val sret = DoubleArray(n) { (if (held[it] > 0) 1.0 else -1.0) * inm[it] * ret[it] }
            DoubleArray(n) { t ->
                if (t < w - 1) return@DoubleArray 1.0 * p.getValue("kelly_fraction") // window_sum is NaN: warm-up
                var cnt = 0.0
                var sum = 0.0
                var sq = 0.0
                for (i in t - w + 1..t) {
                    cnt += inm[i]
                    sum += sret[i]
                    sq += sret[i] * sret[i]
                }
                if (cnt < SizingModel.MIN_KELLY_BARS) return@DoubleArray p.getValue("kelly_fraction")
                val mean = sum / max(cnt, 1.0)
                val variance = max(sq / max(cnt, 1.0) - mean * mean, 1e-12)
                max(mean, 0.0) / variance * p.getValue("kelly_fraction")
            }
        }
    }
    return DoubleArray(n) { val v = if (m[it].isNaN()) 0.0 else m[it]; min(max(v, 0.0), 1.0) }
}

private fun abs(x: Double) = kotlin.math.abs(x)
