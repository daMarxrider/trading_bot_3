// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

// The desktop's tradebot/indicators/builtin.py: averages, RSI, MACD, bands, ATR, stochastics, channels, Ichimoku,
// the halving clock and the volume indicators.

private val CROSS_ALERTS = mapOf(
    "cross_up" to "Close crosses above the average",
    "cross_down" to "Close crosses below the average",
)

object Sma : Indicator(
    "sma", "SMA", "Simple moving average of the close", Category.Trend,
    listOf(intParam("period", 20, 2, 400)), listOf("value", "cross_up", "cross_down"), overlay = true,
    alerts = CROSS_ALERTS,
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val ma = sma(o.close, p.int("period"))
        return mapOf("value" to ma, "cross_up" to cross(o.close, ma, true), "cross_down" to cross(o.close, ma, false))
    }
}

object Ema : Indicator(
    "ema", "EMA", "Exponential moving average of the close", Category.Trend,
    listOf(intParam("period", 20, 2, 400)), listOf("value", "cross_up", "cross_down"), overlay = true,
    alerts = CROSS_ALERTS,
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val ma = ema(o.close, p.int("period"))
        return mapOf("value" to ma, "cross_up" to cross(o.close, ma, true), "cross_down" to cross(o.close, ma, false))
    }
}

object Rsi : Indicator(
    "rsi", "RSI", "Relative Strength Index (Wilder)", Category.Oscillator,
    listOf(intParam("period", 14, 2, 100)), listOf("value", "cross_up", "cross_down"), overlay = false,
    levels = listOf(30.0, 70.0),
    alerts = mapOf("cross_up" to "RSI crosses above 70", "cross_down" to "RSI crosses below 30"),
) {
    /** The RSI line alone, also used by [StochasticShortWaves]. */
    fun line(close: DoubleArray, period: Int): DoubleArray {
        val delta = series(close.size) { if (it == 0) NAN else close[it] - close[it - 1] }
        // the first delta is NaN and must stay NaN so the averages seed on the first real one
        val gain = wilder(series(close.size) { if (delta[it] < 0) 0.0 else delta[it] }, period)
        val loss = wilder(series(close.size) { if (delta[it] > 0) 0.0 else -delta[it] }, period)
        val back = shift(close, period)
        return series(close.size) { t ->
            when {
                back[t].isNaN() -> NAN // Wilder's average is undefined until `period` deltas have been seen
                loss[t] == 0.0 -> 100.0
                else -> 100 - 100 / (1 + gain[t] / loss[t])
            }
        }
    }

    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val rsi = line(o.close, p.int("period"))
        return mapOf("value" to rsi, "cross_up" to cross(rsi, 70.0, true), "cross_down" to cross(rsi, 30.0, false))
    }
}

object Macd : Indicator(
    "macd", "MACD", "Moving Average Convergence/Divergence", Category.Oscillator,
    listOf(intParam("fast", 12, 2, 100), intParam("slow", 26, 3, 200), intParam("signal", 9, 2, 100)),
    listOf("macd", "signal", "hist", "cross_up", "cross_down"), overlay = false, levels = listOf(0.0),
    alerts = mapOf("cross_up" to "MACD crosses above the signal line", "cross_down" to "MACD crosses below the signal line"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val fast = ema(o.close, p.int("fast"))
        val slow = ema(o.close, p.int("slow"))
        val macd = series(o.size) { fast[it] - slow[it] }
        val sig = ema(macd, p.int("signal"))
        return mapOf(
            "macd" to macd, "signal" to sig, "hist" to series(o.size) { macd[it] - sig[it] },
            "cross_up" to cross(macd, sig, true), "cross_down" to cross(macd, sig, false),
        )
    }
}

object Bollinger : Indicator(
    "bbands", "Bollinger Bands", "Bollinger Bands", Category.Volatility,
    listOf(intParam("period", 20, 2, 200), param("width", 2.0, 0.5, 4.0)),
    listOf("upper", "middle", "lower", "above_upper", "below_lower"), overlay = true,
    alerts = mapOf("above_upper" to "Close is above the upper band", "below_lower" to "Close is below the lower band"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val mid = sma(o.close, p.int("period"))
        val std = rollingStd(o.close, p.int("period"))
        val dev = series(o.size) { std[it] * p["width"] }
        val upper = series(o.size) { mid[it] + dev[it] }
        val lower = series(o.size) { mid[it] - dev[it] }
        return mapOf(
            "upper" to upper, "middle" to mid, "lower" to lower,
            "above_upper" to flag({ o.close[it] > upper[it] }, upper),
            "below_lower" to flag({ o.close[it] < lower[it] }, lower),
        )
    }
}

object MaCross : Indicator(
    "ma_cross", "MA Cross", "Fast and slow moving average (SMA or EMA) with cross alerts", Category.Trend,
    listOf(intParam("fast", 9, 2, 200), intParam("slow", 21, 3, 400), intParam("ema", 0, 0, 1, "0: simple averages, 1: exponential")),
    listOf("fast", "slow", "cross_up", "cross_down"), overlay = true,
    alerts = mapOf("cross_up" to "Fast MA crosses above slow MA", "cross_down" to "Fast MA crosses below slow MA"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val avg: (DoubleArray, Int) -> DoubleArray = if (p.int("ema") != 0) ::ema else ::sma
        val f = avg(o.close, p.int("fast"))
        val s = avg(o.close, p.int("slow"))
        return mapOf("fast" to f, "slow" to s, "cross_up" to cross(f, s, true), "cross_down" to cross(f, s, false))
    }
}

object Atr : Indicator(
    "atr", "ATR", "Average True Range (Wilder)", Category.Volatility,
    listOf(intParam("period", 14, 2, 100)), listOf("value"), overlay = false,
) {
    fun line(o: Ohlc, period: Int): DoubleArray = wilder(trueRange(o), period)

    override fun calculate(o: Ohlc, p: Params) = mapOf("value" to line(o, p.int("period")))
}

object Stochastic : Indicator(
    "stoch", "Stochastic", "Stochastic oscillator %K/%D", Category.Oscillator,
    listOf(intParam("period", 14, 2, 100), intParam("smooth", 3, 1, 20)),
    listOf("k", "d", "cross_up", "cross_down"), overlay = false, levels = listOf(20.0, 80.0),
    alerts = mapOf("cross_up" to "%K crosses above %D", "cross_down" to "%K crosses below %D"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val hh = rollingMax(o.high, p.int("period"))
        val ll = rollingMin(o.low, p.int("period"))
        val k = series(o.size) { 100 * (o.close[it] - ll[it]) / (hh[it] - ll[it]) }
        val d = sma(k, p.int("smooth"))
        return mapOf("k" to k, "d" to d, "cross_up" to cross(k, d, true), "cross_down" to cross(k, d, false))
    }
}

/**
 * Stochastic Short Waves (SSW), a custom indicator by daMarxrider: the SMA of a fast (5) and a slow (14) RSI, with
 * three signal levels, translated from the Pine Script study of that name.
 */
object StochasticShortWaves : Indicator(
    "ssw", "Stochastic Short Waves", "Stochastic Short Waves: smoothed fast and slow RSI with signal levels",
    Category.Oscillator,
    listOf(
        intParam("period", 22, 1, 200, "SMA length applied to both RSIs"),
        intParam("first_drop", 66, 1, 100, "first-drop level (orange)"),
        intParam("ath", 83, 1, 100, "all-time-high level (red)"),
        intParam("lower", 35, 1, 100, "lower level (green)"),
    ),
    listOf("fast", "slow", "lower", "first_drop", "ath"), overlay = false,
) {
    override fun calculate(o: Ohlc, p: Params) = mapOf(
        "fast" to sma(Rsi.line(o.close, 5), p.int("period")),
        "slow" to sma(Rsi.line(o.close, 14), p.int("period")),
        "lower" to constant(o.close, p["lower"]),
        "first_drop" to constant(o.close, p["first_drop"]),
        "ath" to constant(o.close, p["ath"]),
    )
}

object Donchian : Indicator(
    "donchian", "Donchian Channel", "Donchian channel (highest high / lowest low)", Category.Volatility,
    listOf(intParam("period", 20, 2, 200)), listOf("upper", "lower", "breakout_up", "breakout_down"), overlay = true,
    alerts = mapOf(
        "breakout_up" to "Close breaks above the previous upper band",
        "breakout_down" to "Close breaks below the previous lower band",
    ),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val upper = rollingMax(o.high, p.int("period"))
        val lower = rollingMin(o.low, p.int("period"))
        val prevUp = shift(upper) // the band before this bar's own high / low
        val prevLow = shift(lower)
        return mapOf(
            "upper" to upper, "lower" to lower,
            "breakout_up" to flag({ o.close[it] > prevUp[it] }, prevUp),
            "breakout_down" to flag({ o.close[it] < prevLow[it] }, prevLow),
        )
    }
}

/** Ichimoku cloud. The spans are not displaced forward, so no future value leaks into a bar. */
object Ichimoku : Indicator(
    "ichimoku", "Ichimoku Cloud", "Ichimoku Kinko Hyo (conversion, base, span A/B)", Category.Trend,
    listOf(
        intParam("conversion", 9, 2, 60, "Candles for the fast midpoint line (highest high plus lowest low, halved)."),
        intParam("base", 26, 5, 120, "Candles for the slower midpoint line. Span A, one edge of the cloud, is the average of the two."),
        intParam("span_b", 52, 10, 240, "Candles for span B, the cloud's slowest edge."),
    ),
    listOf("conversion", "base", "span_a", "span_b", "above_cloud", "below_cloud"), overlay = true,
    alerts = mapOf("above_cloud" to "Close is above the cloud", "below_cloud" to "Close is below the cloud"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        fun mid(n: Int): DoubleArray {
            val hh = rollingMax(o.high, n)
            val ll = rollingMin(o.low, n)
            return series(o.size) { (hh[it] + ll[it]) / 2 }
        }
        val conv = mid(p.int("conversion"))
        val base = mid(p.int("base"))
        val spanA = series(o.size) { (conv[it] + base[it]) / 2 }
        val spanB = mid(p.int("span_b"))
        return mapOf(
            "conversion" to conv, "base" to base, "span_a" to spanA, "span_b" to spanB,
            "above_cloud" to flag({ o.close[it] > nanMax(spanA[it], spanB[it]) }, spanA, spanB),
            "below_cloud" to flag({ o.close[it] < nanMin(spanA[it], spanB[it]) }, spanA, spanB),
        )
    }
}

/** Bitcoin halving cycle: a calendar clock, so it needs timestamped candles (NaN without). */
object Halving : Indicator(
    "halving", "Halving Cycle", "Days since the last Bitcoin halving, and until the predicted next one", Category.Market,
    emptyList(), listOf("days", "days_to_next", "phase"), overlay = false,
    levels = listOf(0.0, 530.0, 850.0, HalvingClock.NOMINAL_DAYS_ROUNDED),
    hidden = listOf("phase"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val time = o.time ?: return outputs.associateWith { DoubleArray(o.size) { NAN } }
        return HalvingClock.cycle(time)
    }
}

// -- volume ------------------------------------------------------------------------------------------------------

object Volume : Indicator(
    "volume", "Volume", "Volume bars (up/down by candle) with their moving average", Category.Volume,
    listOf(
        intParam("period", 20, 2, 200, "candles of the average"),
        param("spike", 2.0, 1.1, 10.0, "a spike is volume above this multiple of the average"),
    ),
    listOf("volume", "sma", "spike"), overlay = false,
    alerts = mapOf("spike" to "Volume spike: above N× its average"), usesVolume = true,
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val v = o.volume
        val ma = sma(v, p.int("period"))
        return mapOf("volume" to v.copyOf(), "sma" to ma, "spike" to flag({ v[it] > p["spike"] * ma[it] }, ma, v))
    }
}

object Obv : Indicator(
    "obv", "OBV", "On-balance volume: volume added on up closes, subtracted on down closes", Category.Volume,
    listOf(intParam("period", 20, 2, 200, "candles of its moving average")),
    listOf("value", "sma", "cross_up", "cross_down"), overlay = false,
    alerts = mapOf("cross_up" to "OBV crosses above its average", "cross_down" to "OBV crosses below its average"),
    usesVolume = true,
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val c = o.close
        val v = o.volume
        val signed = series(o.size) { t ->
            val delta = if (t == 0) NAN else c[t] - c[t - 1]
            if (delta > 0) v[t] else if (delta < 0) -v[t] else v[t] * 0.0
        }
        val obv = cumsum(signed) // starts at 0 on the first bar; NaN without volume
        val ma = sma(obv, p.int("period"))
        return mapOf("value" to obv, "sma" to ma, "cross_up" to cross(obv, ma, true), "cross_down" to cross(obv, ma, false))
    }
}

object Vwap : Indicator(
    "vwap", "VWAP", "Volume-weighted average price, restarting every day, week, month or year (UTC)", Category.Volume,
    listOf(intParam("anchor", 0, 0, 3, "a new average starts each 0: day, 1: week, 2: month, 3: year")),
    listOf("value", "cross_up", "cross_down"), overlay = true,
    alerts = mapOf("cross_up" to "Close crosses above the VWAP", "cross_down" to "Close crosses below the VWAP"),
    usesVolume = true,
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val v = o.volume
        val time = o.time
        // no timestamps: one average from the first candle
        val start = if (time == null) BooleanArray(o.size) else Calendar.periodStarts(time, p.int("anchor"))
        val weighted = cumsumSince(series(o.size) { zeroIfNaN(o.typical[it] * v[it]) }, start)
        val total = cumsumSince(series(o.size) { zeroIfNaN(v[it]) }, start)
        val vwap = series(o.size) { if (total[it] > 0) weighted[it] / total[it] else NAN }
        return mapOf("value" to vwap, "cross_up" to cross(o.close, vwap, true), "cross_down" to cross(o.close, vwap, false))
    }
}

object Mfi : Indicator(
    "mfi", "MFI", "Money Flow Index: a volume-weighted RSI of the typical price", Category.Oscillator,
    listOf(intParam("period", 14, 2, 100)), listOf("value", "cross_up", "cross_down"), overlay = false,
    levels = listOf(20.0, 80.0),
    alerts = mapOf("cross_up" to "MFI crosses above 80", "cross_down" to "MFI crosses below 20"), usesVolume = true,
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val tp = o.typical
        val prev = shift(tp)
        val flow = series(o.size) { tp[it] * o.volume[it] }
        // the first candle has no direction: NaN, so the average waits for `period` flows
        val up = series(o.size) { if (prev[it].isNaN()) NAN else if (tp[it] > prev[it]) flow[it] else 0.0 }
        val down = series(o.size) { if (prev[it].isNaN()) NAN else if (tp[it] < prev[it]) flow[it] else 0.0 }
        val pos = sma(up, p.int("period"))
        val neg = sma(down, p.int("period"))
        val mfi = series(o.size) { if (neg[it] == 0.0 && !pos[it].isNaN()) 100.0 else 100 - 100 / (1 + pos[it] / neg[it]) }
        return mapOf("value" to mfi, "cross_up" to cross(mfi, 80.0, true), "cross_down" to cross(mfi, 20.0, false))
    }
}

object VolumeRatio : Indicator(
    "volume_ratio", "Volume Ratio", "Volume relative to its moving average (2 = twice the usual volume)", Category.Volume,
    listOf(intParam("period", 20, 2, 200, "candles of the average"), param("spike", 2.0, 1.1, 10.0, "a spike is a ratio above this")),
    listOf("value", "spike"), overlay = false, levels = listOf(1.0),
    alerts = mapOf("spike" to "Volume above N× its average"), usesVolume = true,
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val ma = sma(o.volume, p.int("period"))
        val ratio = series(o.size) { o.volume[it] / ma[it] }
        return mapOf("value" to ratio, "spike" to flag({ ratio[it] > p["spike"] }, ratio))
    }
}

internal fun zeroIfNaN(x: Double): Double = if (x.isNaN()) 0.0 else x
