// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.indicators.Bollinger
import io.github.damarxrider.tradebot.indicators.Donchian
import io.github.damarxrider.tradebot.indicators.ElliottWaves
import io.github.damarxrider.tradebot.indicators.Ema
import io.github.damarxrider.tradebot.indicators.Halving
import io.github.damarxrider.tradebot.indicators.Macd
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.ParamSpec
import io.github.damarxrider.tradebot.indicators.Rsi
import io.github.damarxrider.tradebot.indicators.Sma
import io.github.damarxrider.tradebot.indicators.Stochastic
import io.github.damarxrider.tradebot.indicators.intParam
import io.github.damarxrider.tradebot.indicators.param

/**
 * The default condition of an indicator in a pool or a combo (desktop `pool.RULES`, #21): while it holds, the
 * indicator allows an entry. [condition] gives 1 / 0 per candle (NaN: not known yet).
 */
class IndicatorRule(val description: String, val params: List<ParamSpec>, val condition: (Ohlc, Map<String, Double>) -> BooleanArray)

private fun gt(a: DoubleArray, b: DoubleArray) = BooleanArray(a.size) { a[it] > b[it] }

/** Indicator id → its rule, as the desktop's. */
val RULES: Map<String, IndicatorRule> = linkedMapOf(
    "sma" to IndicatorRule(
        "Trend filter: buy only while the close is above its simple moving average",
        listOf(intParam("period", 50, 5, 300, "Candles in the moving average the close must be above.")),
    ) { o, p -> gt(o.close, Sma.compute(o, mapOf("period" to p.getValue("period"))).getValue("value")) },
    "ema" to IndicatorRule(
        "Trend filter: buy only while the close is above its exponential moving average",
        listOf(intParam("period", 50, 5, 300, "Candles in the moving average the close must be above.")),
    ) { o, p -> gt(o.close, Ema.compute(o, mapOf("period" to p.getValue("period"))).getValue("value")) },
    "rsi" to IndicatorRule(
        "Oversold: buy only while the RSI is below a level",
        listOf(intParam("period", 14, 2, 50, "How many candles the RSI looks back."), param("level", 40.0, 10.0, 60.0, "Buy only while the RSI is below this.")),
    ) { o, p -> Rsi.compute(o, mapOf("period" to p.getValue("period"))).getValue("value").let { r -> BooleanArray(r.size) { r[it] < p.getValue("level") } } },
    "stoch" to IndicatorRule(
        "Oversold: buy only while the stochastic %K is below a level",
        listOf(intParam("period", 14, 2, 50, "Candles of the high-low range %K is measured in."), param("level", 30.0, 5.0, 60.0, "Buy only while %K is below this.")),
    ) { o, p -> Stochastic.compute(o, mapOf("period" to p.getValue("period"), "smooth" to 1.0)).getValue("k").let { k -> BooleanArray(k.size) { k[it] < p.getValue("level") } } },
    "macd" to IndicatorRule(
        "Momentum: buy only while the MACD line is above zero (short average above the long one)",
        listOf(intParam("fast", 12, 2, 50, "Candles in the short average."), intParam("slow", 26, 5, 120, "Candles in the long average.")),
    ) { o, p -> Macd.compute(o, mapOf("fast" to p.getValue("fast"), "slow" to p.getValue("slow"), "signal" to 2.0)).getValue("macd").let { m -> BooleanArray(m.size) { m[it] > 0 } } },
    "bbands" to IndicatorRule(
        "Breakout: buy only while the close is above the upper Bollinger band",
        listOf(
            intParam("period", 20, 5, 100, "Candles in the average the bands are drawn around."),
            param("width", 1.0, 0.0, 3.0, "Distance of the upper band from the average, in standard deviations."),
        ),
    ) { o, p -> gt(o.close, Bollinger.compute(o, mapOf("period" to p.getValue("period"), "width" to p.getValue("width"))).getValue("upper")) },
    "donchian" to IndicatorRule(
        "Breakout: buy only while the close is above the previous highest high",
        listOf(intParam("period", 20, 5, 200, "Candles the highest high is taken over.")),
    ) { o, p ->
        val upper = Donchian.compute(o, mapOf("period" to p.getValue("period"))).getValue("upper")
        BooleanArray(o.size) { it > 0 && o.close[it] > upper[it - 1] }
    },
    "elliott" to IndicatorRule(
        "Elliott: buy only while wave 3 is expected or running",
        listOf(intParam("atr_period", 14, 5, 50, "ATR period for the swing size."), param("swing_atr", 4.0, 1.5, 10.0, "Minimum swing size in ATRs (zigzag sensitivity).")),
    ) { o, p ->
        val state = ElliottWaves.compute(o, mapOf("atr_period" to p.getValue("atr_period"), "swing_atr" to p.getValue("swing_atr"), "min_score" to 0.0)).getValue("state")
        BooleanArray(state.size) { state[it] == 3.0 }
    },
    "halving" to IndicatorRule(
        "Halving cycle: buy only in a window of days after a Bitcoin halving",
        listOf(
            param("start", 850.0, 0.0, 1500.0, "First day after a halving on which buying is allowed."),
            param("end", 530.0, 0.0, 1500.0, "Day after a halving from which buying is no longer allowed; below start, the window spans the next halving."),
        ),
    ) { o, p -> Halving.compute(o).getValue("days").let { d -> BooleanArray(d.size) { inWindow(d[it], p.getValue("start"), p.getValue("end")) } } },
)
