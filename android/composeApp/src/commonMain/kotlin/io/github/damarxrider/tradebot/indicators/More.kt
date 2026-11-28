// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.math.abs

// The desktop's tradebot/indicators/more.py: ADX, Supertrend, Parabolic SAR, Keltner, CCI, Williams %R, ROC,
// momentum, calendar pivots, a rolling volume profile and an anchored VWAP. All use only current and earlier bars.

object Adx : Indicator(
    "adx", "ADX", "Average Directional Index (Wilder): trend strength with +DI / -DI", Category.Trend,
    listOf(intParam("period", 14, 2, 100, "candles of the smoothing; the ADX needs about twice that to settle")),
    listOf("adx", "plus_di", "minus_di", "cross_up", "cross_down"), overlay = false, levels = listOf(25.0),
    alerts = mapOf(
        "cross_up" to "+DI crosses above -DI (uptrend taking over)",
        "cross_down" to "+DI crosses below -DI (downtrend taking over)",
    ),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val period = p.int("period")
        val n = o.size
        val ph = shift(o.high)
        val pl = shift(o.low)
        val up = series(n) { o.high[it] - ph[it] } // NaN on the first bar
        val down = series(n) { pl[it] - o.low[it] }
        val plusDm = series(n) { if (up[it].isNaN()) NAN else if (up[it] > down[it] && up[it] > 0) up[it] else 0.0 }
        val minusDm = series(n) { if (up[it].isNaN()) NAN else if (down[it] > up[it] && down[it] > 0) down[it] else 0.0 }
        val atr = wilder(trueRange(o), period)
        val sp = wilder(plusDm, period)
        val sm = wilder(minusDm, period)
        val pdi = series(n) { 100 * sp[it] / atr[it] }
        val mdi = series(n) { 100 * sm[it] / atr[it] }
        val dx = series(n) { if (pdi[it] + mdi[it] == 0.0) 0.0 else 100 * abs(pdi[it] - mdi[it]) / (pdi[it] + mdi[it]) }
        val adx = wilder(dx, period)
        // the DIs are defined after `period` bars of movement, the ADX after another `period`
        val back = shift(o.close, period)
        val back2 = shift(o.close, 2 * period - 1)
        val pdiOut = series(n) { if (back[it].isNaN()) NAN else pdi[it] }
        val mdiOut = series(n) { if (back[it].isNaN()) NAN else mdi[it] }
        return mapOf(
            "adx" to series(n) { if (back2[it].isNaN()) NAN else adx[it] }, "plus_di" to pdiOut, "minus_di" to mdiOut,
            "cross_up" to cross(pdiOut, mdiOut, true), "cross_down" to cross(pdiOut, mdiOut, false),
        )
    }
}

/** A stop line as two outputs, below the price (uptrend) and above it (downtrend), plus the flip alerts. */
private fun stopLine(line: DoubleArray, direction: DoubleArray, directionName: String): Map<String, DoubleArray> {
    val n = line.size
    val prev = shift(direction)
    return mapOf(
        "up" to series(n) { if (direction[it] > 0) line[it] else NAN },
        "down" to series(n) { if (direction[it] < 0) line[it] else NAN },
        directionName to direction,
        "flip_up" to flag({ direction[it] > 0 && prev[it] < 0 }, direction, prev),
        "flip_down" to flag({ direction[it] < 0 && prev[it] > 0 }, direction, prev),
    )
}

object Supertrend : Indicator(
    "supertrend", "Supertrend", "Supertrend: an ATR band that flips sides when the close breaks through it", Category.Trend,
    listOf(
        intParam("period", 10, 2, 100, "candles of the ATR"),
        param("mult", 3.0, 0.5, 10.0, "band distance from the candle's midpoint, in ATRs"),
    ),
    listOf("up", "down", "direction", "flip_up", "flip_down"), overlay = true,
    alerts = mapOf(
        "flip_up" to "Supertrend turns up (close breaks above the band)",
        "flip_down" to "Supertrend turns down (close breaks below the band)",
    ),
    hidden = listOf("direction"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val period = p.int("period")
        val mult = p["mult"]
        val atr = Atr.line(o, period)
        val n = o.size
        val line = DoubleArray(n) { NAN }
        val direction = DoubleArray(n) { NAN }
        var fub = NAN
        var flb = NAN
        var d = NAN
        for (t in maxOf(period - 1, 0) until n) {
            val hl2 = (o.high[t] + o.low[t]) / 2
            val ub = hl2 + mult * atr[t]
            val lb = hl2 - mult * atr[t]
            if (t == maxOf(period - 1, 0)) {
                fub = ub
                flb = lb
                d = 1.0
            } else {
                val pc = o.close[t - 1]
                fub = if (ub < fub || pc > fub) ub else fub
                flb = if (lb > flb || pc < flb) lb else flb
                d = if (d < 0) (if (o.close[t] > fub) 1.0 else -1.0) else (if (o.close[t] < flb) -1.0 else 1.0)
            }
            direction[t] = d
            line[t] = if (d > 0) flb else fub
        }
        return stopLine(line, direction, "direction")
    }
}

object ParabolicSar : Indicator(
    "psar", "Parabolic SAR", "Parabolic SAR (Wilder): a trailing stop that accelerates towards the price", Category.Trend,
    listOf(
        param("step", 0.02, 0.005, 0.1, "acceleration added each time the trend makes a new extreme"),
        param("max_af", 0.2, 0.05, 0.5, "the acceleration never grows beyond this"),
    ),
    listOf("up", "down", "trend", "flip_up", "flip_down"), overlay = true,
    alerts = mapOf(
        "flip_up" to "SAR flips below the price (uptrend starts)",
        "flip_down" to "SAR flips above the price (downtrend starts)",
    ),
    hidden = listOf("trend"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val step = p["step"]
        val maxAf = p["max_af"]
        val h = o.high
        val l = o.low
        val c = o.close
        val n = o.size
        val sar = DoubleArray(n) { NAN }
        val trend = DoubleArray(n) { NAN }
        if (n >= 2) {
            var up = c[1] >= c[0]
            var s = if (up) l[0] else h[0]
            var ep = if (up) h[1] else l[1]
            var af = step
            sar[1] = s
            trend[1] = if (up) 1.0 else -1.0
            for (t in 2 until n) {
                s += af * (ep - s)
                s = if (up) nanMin(s, nanMin(l[t - 1], l[t - 2])) else nanMax(s, nanMax(h[t - 1], h[t - 2]))
                val flip = if (up) l[t] < s else h[t] > s
                val newEp = if (up) nanMax(ep, h[t]) else nanMin(ep, l[t])
                af = if (flip) step else if (newEp != ep) minOf(af + step, maxAf) else af
                if (flip) s = ep // a reversal starts at the old extreme point
                ep = if (flip) (if (up) l[t] else h[t]) else newEp
                if (flip) up = !up
                sar[t] = s
                trend[t] = if (up) 1.0 else -1.0
            }
        }
        return stopLine(sar, trend, "trend")
    }
}

object Keltner : Indicator(
    "keltner", "Keltner Channel", "Keltner channel: an EMA with bands a multiple of the ATR away", Category.Volatility,
    listOf(
        intParam("period", 20, 2, 200, "candles of the EMA of the close"),
        param("mult", 2.0, 0.5, 6.0, "band distance in ATRs"),
        intParam("atr_period", 10, 2, 100, "candles of the ATR"),
    ),
    listOf("upper", "middle", "lower", "above_upper", "below_lower"), overlay = true,
    alerts = mapOf("above_upper" to "Close is above the upper channel", "below_lower" to "Close is below the lower channel"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val period = p.int("period")
        val atrPeriod = p.int("atr_period")
        val ema = ema(o.close, period)
        val atr = Atr.line(o, atrPeriod)
        val warm = shift(o.close, maxOf(period, atrPeriod) - 1) // NaN until both averages have a full window
        val mid = series(o.size) { if (warm[it].isNaN()) NAN else ema[it] }
        val upper = series(o.size) { mid[it] + atr[it] * p["mult"] }
        val lower = series(o.size) { mid[it] - atr[it] * p["mult"] }
        return mapOf(
            "upper" to upper, "middle" to mid, "lower" to lower,
            "above_upper" to flag({ o.close[it] > upper[it] }, upper),
            "below_lower" to flag({ o.close[it] < lower[it] }, lower),
        )
    }
}

object Cci : Indicator(
    "cci", "CCI", "Commodity Channel Index: how far the typical price is from its average, in mean deviations",
    Category.Oscillator, listOf(intParam("period", 20, 2, 200)), listOf("value", "cross_up", "cross_down"),
    overlay = false, levels = listOf(-100.0, 100.0),
    alerts = mapOf("cross_up" to "CCI crosses above +100", "cross_down" to "CCI crosses below -100"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val period = p.int("period")
        val tp = o.typical
        val cci = series(o.size) { t ->
            if (t < period - 1) return@series NAN
            var sum = 0.0
            for (i in t - period + 1..t) sum += tp[i]
            val mean = sum / period
            var dev = 0.0
            for (i in t - period + 1..t) dev += abs(tp[i] - mean)
            dev /= period // mean absolute deviation
            if (dev == 0.0) 0.0 else (tp[t] - mean) / (0.015 * dev)
        }
        return mapOf("value" to cci, "cross_up" to cross(cci, 100.0, true), "cross_down" to cross(cci, -100.0, false))
    }
}

object WilliamsR : Indicator(
    "williams_r", "Williams %R", "Williams %R: where the close sits in the recent range, from -100 (low) to 0 (high)",
    Category.Oscillator, listOf(intParam("period", 14, 2, 100)), listOf("value", "cross_up", "cross_down"),
    overlay = false, levels = listOf(-80.0, -20.0),
    alerts = mapOf("cross_up" to "%R crosses above -20 (overbought)", "cross_down" to "%R crosses below -80 (oversold)"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val hh = rollingMax(o.high, p.int("period"))
        val ll = rollingMin(o.low, p.int("period"))
        val r = series(o.size) { -100 * (hh[it] - o.close[it]) / (hh[it] - ll[it]) }
        return mapOf("value" to r, "cross_up" to cross(r, -20.0, true), "cross_down" to cross(r, -80.0, false))
    }
}

object Roc : Indicator(
    "roc", "ROC", "Rate of change: the close's percentage change over N candles", Category.Oscillator,
    listOf(intParam("period", 12, 1, 200, "candles to look back")), listOf("value", "cross_up", "cross_down"),
    overlay = false, levels = listOf(0.0),
    alerts = mapOf("cross_up" to "ROC crosses above zero", "cross_down" to "ROC crosses below zero"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val back = shift(o.close, p.int("period"))
        val roc = series(o.size) { (o.close[it] / back[it] - 1) * 100 }
        return mapOf("value" to roc, "cross_up" to cross(roc, 0.0, true), "cross_down" to cross(roc, 0.0, false))
    }
}

object Momentum : Indicator(
    "momentum", "Momentum", "Momentum: the close minus the close N candles ago", Category.Oscillator,
    listOf(intParam("period", 10, 1, 200, "candles to look back")), listOf("value", "cross_up", "cross_down"),
    overlay = false, levels = listOf(0.0),
    alerts = mapOf("cross_up" to "Momentum crosses above zero", "cross_down" to "Momentum crosses below zero"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val back = shift(o.close, p.int("period"))
        val m = series(o.size) { o.close[it] - back[it] }
        return mapOf("value" to m, "cross_up" to cross(m, 0.0, true), "cross_down" to cross(m, 0.0, false))
    }
}

/**
 * Classic pivot points from the previous day / week / month / year's high, low and close (UTC). A calendar clock
 * like the VWAP: it needs timestamped candles (NaN without) and is NaN during the first period.
 */
object Pivots : Indicator(
    "pivots", "Pivot Points", "Classic pivot points (P, R1, R2, S1, S2) from the previous day, week, month or year (UTC)",
    Category.Levels, listOf(intParam("anchor", 0, 0, 3, "pivots of the previous 0: day, 1: week, 2: month, 3: year")),
    listOf("p", "r1", "r2", "s1", "s2", "above_r1", "below_s1"), overlay = true,
    alerts = mapOf("above_r1" to "Close is above the first resistance (R1)", "below_s1" to "Close is below the first support (S1)"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val n = o.size
        val ph = DoubleArray(n) { NAN }
        val pl = DoubleArray(n) { NAN }
        val pc = DoubleArray(n) { NAN }
        val time = o.time
        if (time != null) {
            val start = Calendar.periodStarts(time, p.int("anchor"))
            val firsts = (0 until n).filter { start[it] }
            if (firsts.size >= 2) {
                val ends = firsts.drop(1) + n
                // each period's high, low and last close, shown during the period after it
                for (k in 1 until firsts.size) {
                    val a = firsts[k - 1]
                    val b = ends[k - 1]
                    var hi = o.high[a]
                    var lo = o.low[a]
                    for (i in a + 1 until b) {
                        hi = nanMax(hi, o.high[i])
                        lo = nanMin(lo, o.low[i])
                    }
                    for (i in firsts[k] until ends[k]) {
                        ph[i] = hi
                        pl[i] = lo
                        pc[i] = o.close[b - 1]
                    }
                }
            }
        }
        val pp = series(n) { (ph[it] + pl[it] + pc[it]) / 3 }
        val r1 = series(n) { 2 * pp[it] - pl[it] }
        val s1 = series(n) { 2 * pp[it] - ph[it] }
        return mapOf(
            "p" to pp, "r1" to r1, "r2" to series(n) { pp[it] + (ph[it] - pl[it]) },
            "s1" to s1, "s2" to series(n) { pp[it] - (ph[it] - pl[it]) },
            "above_r1" to flag({ o.close[it] > r1[it] }, r1),
            "below_s1" to flag({ o.close[it] < s1[it] }, s1),
        )
    }
}

/**
 * Volume profile over a rolling window of the last `period` candles: each candle's volume goes into the bin of its
 * typical price; the value area grows from the busiest bin (POC) one bin at a time, taking the busier neighbour,
 * until it holds `value_area` of the volume.
 */
object VolumeProfile : Indicator(
    "volume_profile", "Volume Profile", "Rolling volume profile: point of control and value area of the last N candles",
    Category.Volume,
    listOf(
        intParam("period", 100, 10, 1000, "candles of the window"),
        intParam("bins", 24, 5, 200, "price bins the window's range is split into"),
        param("value_area", 0.7, 0.5, 0.95, "share of the volume the value area holds", share = true),
    ),
    listOf("poc", "vah", "val", "above_value", "below_value"), overlay = true,
    alerts = mapOf("above_value" to "Close is above the value area", "below_value" to "Close is below the value area"),
    usesVolume = true,
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val period = p.int("period")
        val bins = p.int("bins")
        val area = p["value_area"]
        val n = o.size
        val tp = o.typical
        val v = o.volume
        val poc = DoubleArray(n) { NAN }
        val vah = DoubleArray(n) { NAN }
        val valLine = DoubleArray(n) { NAN }
        val hist = DoubleArray(bins)
        for (t in period - 1 until n) {
            val from = t - period + 1
            var ok = true
            var volume = 0.0
            var lo = o.low[from]
            var hi = o.high[from]
            for (i in from..t) {
                if (v[i].isNaN() || tp[i].isNaN()) ok = false
                volume += v[i]
                lo = nanMin(lo, o.low[i])
                hi = nanMax(hi, o.high[i])
            }
            if (!ok || !(volume > 0)) continue
            val width = if (hi > lo) (hi - lo) / bins else 1.0
            hist.fill(0.0)
            for (i in from..t) {
                val pos = (tp[i] - lo) / width
                val idx = if (pos.isNaN()) 0 else pos.toInt().coerceIn(0, bins - 1)
                hist[idx] += v[i]
            }
            var k = 0
            for (j in 1 until bins) if (hist[j] > hist[k]) k = j
            var loI = k
            var hiI = k
            var acc = hist[k]
            val target = area * hist.sum()
            while (acc < target) {
                val above = if (hiI + 1 < bins) hist[hiI + 1] else -1.0
                val below = if (loI - 1 >= 0) hist[loI - 1] else -1.0
                if (above < 0 && below < 0) break
                if (above >= below) {
                    hiI += 1
                    acc += above
                } else {
                    loI -= 1
                    acc += below
                }
            }
            poc[t] = lo + (k + 0.5) * width
            vah[t] = lo + (hiI + 1) * width
            valLine[t] = lo + loI * width
        }
        return mapOf(
            "poc" to poc, "vah" to vah, "val" to valLine,
            "above_value" to flag({ o.close[it] > vah[it] }, vah),
            "below_value" to flag({ o.close[it] < valLine[it] }, valLine),
        )
    }
}

/** VWAP from a fixed start date, given as YYYYMMDD (UTC); 0 starts at the first candle. */
object AnchoredVwap : Indicator(
    "avwap", "Anchored VWAP", "Anchored VWAP: volume-weighted average price since a chosen date (UTC)", Category.Volume,
    listOf(intParam("anchor", 0, 0, 21001231, "start date as YYYYMMDD (UTC); 0: from the first candle")),
    listOf("value", "cross_up", "cross_down"), overlay = true,
    alerts = mapOf("cross_up" to "Close crosses above the anchored VWAP", "cross_down" to "Close crosses below the anchored VWAP"),
    usesVolume = true,
) {
    /** Unix seconds of the anchor date; an impossible day (20240230) means the first of its month. */
    internal fun anchorSeconds(anchor: Long): Double {
        val y = anchor / 10000
        val m = (anchor / 100 % 100).toInt()
        val d = (anchor % 100).toInt()
        val days = if (Calendar.isValidDate(y, m, d)) Calendar.daysFromCivil(y, m, d) else Calendar.daysFromCivil(y, m.coerceIn(1, 12), 1)
        return days * Calendar.DAY
    }

    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val n = o.size
        val anchor = p["anchor"].toLong()
        val time = o.time
        val from = if (anchor > 0 && time != null) anchorSeconds(anchor) else NAN
        val active = BooleanArray(n) { t ->
            !o.close[t].isNaN() && when {
                anchor <= 0 -> true
                time == null -> false // a dated anchor needs timestamps
                else -> time[t] >= from
            }
        }
        val first = BooleanArray(n) { active[it] && !(it > 0 && active[it - 1]) }
        val mask = DoubleArray(n) { if (active[it]) 1.0 else 0.0 }
        val weighted = cumsumSince(series(n) { zeroIfNaN(o.typical[it] * o.volume[it]) * mask[it] }, first)
        val total = cumsumSince(series(n) { zeroIfNaN(o.volume[it]) * mask[it] }, first)
        val vwap = series(n) { if (o.volume[it].isNaN() || !(active[it] && total[it] > 0)) NAN else weighted[it] / total[it] }
        return mapOf("value" to vwap, "cross_up" to cross(o.close, vwap, true), "cross_down" to cross(o.close, vwap, false))
    }
}
