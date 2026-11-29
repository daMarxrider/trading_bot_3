// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

/**
 * Market regime per bar, as the desktop's `tradebot.indicators.regime`: `trend` is +1 (bull) when the close rose more
 * than `threshold` percent over `period` candles, −1 (bear) when it fell that much, 0 (sideways) in between;
 * `volatility` is 1 while the ATR as a share of the close is above its average over five times as many candles.
 */
object Regime : Indicator(
    "regime", "Market Regime", "Market regime: bull / bear / sideways trend and high / low volatility", Category.Trend,
    listOf(
        intParam("period", 50, 5, 500, "candles the trend is measured over"),
        param("threshold", 5.0, 0.5, 50.0, "percent the close must have risen (fallen) over the period to count as bull (bear); in between is sideways"),
        intParam("vol_period", 14, 2, 100, "candles of the ATR; volatility is high above its average over five times as many candles"),
    ),
    listOf("trend", "volatility", "bull", "bear", "sideways", "high_vol", "low_vol"), overlay = true,
    levels = listOf(-1.0, 1.0),
    // as the desktop's SHADES: bull teal and bear red at 13 %, high volatility amber at 10 %
    shades = mapOf("trend" to mapOf(1 to "up", -1 to "down"), "volatility" to mapOf(1 to "warn")),
    alerts = mapOf(
        "bull" to "bull regime (the close is up more than the threshold over the period)",
        "bear" to "bear regime (the close is down more than the threshold over the period)",
        "sideways" to "sideways regime (neither bull nor bear)",
        "high_vol" to "high volatility (ATR above its longer average)",
        "low_vol" to "low volatility (ATR at or below its longer average)",
    ),
    hidden = listOf("trend", "volatility"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val n = o.size
        val back = shift(o.close, p.int("period"))
        val lim = p["threshold"] / 100.0
        val trend = series(n) { t ->
            val ret = o.close[t] / back[t] - 1.0
            if (ret.isNaN()) NAN else if (ret > lim) 1.0 else if (ret < -lim) -1.0 else 0.0
        }
        val atr = Atr.line(o, p.int("vol_period"))
        val rel = series(n) { atr[it] / o.close[it] }
        val base = sma(rel, p.int("vol_period") * 5)
        val vol = series(n) { if (base[it].isNaN() || rel[it].isNaN()) NAN else if (rel[it] > base[it]) 1.0 else 0.0 }
        return mapOf(
            "trend" to trend, "volatility" to vol,
            "bull" to flag({ trend[it] > 0 }, trend), "bear" to flag({ trend[it] < 0 }, trend),
            "sideways" to flag({ trend[it] == 0.0 }, trend),
            "high_vol" to flag({ vol[it] > 0 }, vol), "low_vol" to flag({ vol[it] == 0.0 }, vol),
        )
    }
}
