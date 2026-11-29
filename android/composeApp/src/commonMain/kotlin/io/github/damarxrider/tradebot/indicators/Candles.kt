// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.math.abs

private val CANDLE_LABELS: Map<Int, String> = mapOf(
    1 to "▲ Ham", 2 to "▲ Eng", 3 to "▲ MStar", 4 to "▲ 3WS", 5 to "▲ Har", 6 to "▲ Pierce", 7 to "▲ Twz",
    -1 to "▼ Star", -2 to "▼ Eng", -3 to "▼ EStar", -4 to "▼ 3BC", -5 to "▼ Har", -6 to "▼ Cloud", -7 to "▼ Twz",
)

/**
 * Candlestick patterns, as the desktop's `candles` indicator (`tradebot.analysis.patterns.candlestick`). Every
 * pattern is an alert output (0/1 per bar); `pattern` is the marker code of the strongest match on the bar
 * ([CODES]: positive bullish, negative bearish), `anchor` the price the marker sits at (under the low of a bullish
 * one, over the high otherwise). Only the current and earlier candles are used.
 */
object Candles : Indicator(
    "candles", "Candlestick Patterns",
    "Candlestick patterns (hammer, engulfing, stars, three soldiers/crows, harami, tweezers) with markers and alerts",
    Category.Levels,
    listOf(
        param("doji_ratio", 0.1, 0.01, 0.4, "largest body, as a share of the candle's range, of a doji", share = true),
        intParam("trend", 5, 1, 50, "candles a hammer / shooting star must follow a fall / rise over"),
        param("long_ratio", 0.6, 0.3, 0.95, "share of its range the first candle of a star must be body", share = true),
    ),
    listOf("pattern", "anchor", "bullish", "bearish") + PATTERNS, overlay = true,
    alerts = linkedMapOf(
        "bullish" to "any bullish candlestick pattern (hammer, bullish engulfing, morning star, three white soldiers, harami, piercing, tweezer bottom)",
        "bearish" to "any bearish candlestick pattern (shooting star, bearish engulfing, evening star, three black crows, harami, dark cloud, tweezer top)",
        "doji" to "doji (open and close almost equal)",
        "hammer" to "hammer (long lower shadow after a fall)",
        "shooting_star" to "shooting star (long upper shadow after a rise)",
        "bull_engulfing" to "bullish engulfing (green body covers the previous red one)",
        "bear_engulfing" to "bearish engulfing (red body covers the previous green one)",
        "morning_star" to "morning star (long red, small body, green closing past its middle)",
        "evening_star" to "evening star (long green, small body, red closing past its middle)",
        "three_white_soldiers" to "three white soldiers (three long green candles, each closing higher)",
        "three_black_crows" to "three black crows (three long red candles, each closing lower)",
        "bull_harami" to "bullish harami (small green body inside the previous long red one, after a fall)",
        "bear_harami" to "bearish harami (small red body inside the previous long green one, after a rise)",
        "piercing" to "piercing line (green candle opening below the previous low, closing past its middle)",
        "dark_cloud" to "dark cloud cover (red candle opening above the previous high, closing past its middle)",
        "tweezer_bottom" to "tweezer bottom (red then green candle with the same low, after a fall)",
        "tweezer_top" to "tweezer top (green then red candle with the same high, after a rise)",
    ),
    hidden = listOf("anchor"),
    labels = mapOf("pattern" to CANDLE_LABELS),
    labelAnchor = "anchor",
    labelSigns = true,
) {
    /** Marker code per pattern; where several match on one bar the first here wins (the stronger patterns first). */
    val CODES: Map<String, Int> = linkedMapOf(
        "morning_star" to 3, "three_white_soldiers" to 4, "bull_engulfing" to 2, "piercing" to 6, "hammer" to 1,
        "bull_harami" to 5, "tweezer_bottom" to 7,
        "evening_star" to -3, "three_black_crows" to -4, "bear_engulfing" to -2, "dark_cloud" to -6,
        "shooting_star" to -1, "bear_harami" to -5, "tweezer_top" to -7,
    )

    /** Marker text per code; the triangle pairs the up / down colour with a shape. */
    val LABELS: Map<Int, String> get() = CANDLE_LABELS

    val BULLISH = listOf("hammer", "bull_engulfing", "morning_star", "three_white_soldiers", "bull_harami", "piercing", "tweezer_bottom")
    val BEARISH = listOf("shooting_star", "bear_engulfing", "evening_star", "three_black_crows", "bear_harami", "dark_cloud", "tweezer_top")

    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val n = o.size
        val found = detect(o, p["doji_ratio"], p.int("trend"), p["long_ratio"])
        val warmBars = minOf(n, maxOf(p.int("trend") + 1, 2) + 1)
        fun warm(t: Int) = t < warmBars
        fun flagOf(hit: BooleanArray) = series(n) { if (warm(it)) NAN else if (hit[it]) 1.0 else 0.0 }
        val code = DoubleArray(n) { NAN }
        for ((name, c) in CODES.entries.reversed()) for (t in 0 until n) if (found.getValue(name)[t]) code[t] = c.toDouble()
        val out = linkedMapOf(
            "pattern" to series(n) { if (warm(it)) NAN else code[it] },
            "anchor" to series(n) { if (code[it] > 0) o.low[it] else o.high[it] },
            "bullish" to flagOf(BooleanArray(n) { t -> BULLISH.any { found.getValue(it)[t] } }),
            "bearish" to flagOf(BooleanArray(n) { t -> BEARISH.any { found.getValue(it)[t] } }),
        )
        for (name in PATTERNS) out[name] = flagOf(found.getValue(name))
        return out
    }

    /** Boolean per pattern and bar (comparisons with a missing value are false, as in NumPy). */
    private fun detect(o: Ohlc, dojiRatio: Double, trend: Int, longRatio: Double): Map<String, BooleanArray> {
        val n = o.size
        val op = o.open
        val h = o.high
        val lo = o.low
        val c = o.close
        val body = series(n) { abs(c[it] - op[it]) }
        val rng = series(n) { h[it] - lo[it] }
        val out = PATTERNS.associateWith { BooleanArray(n) }
        fun at(x: DoubleArray, t: Int, k: Int = 0) = if (t - k >= 0) x[t - k] else NAN
        for (t in 0 until n) {
            val top = nanMax(op[t], c[t])
            val bot = nanMin(op[t], c[t])
            val upper = h[t] - top
            val lower = bot - lo[t]
            val ok = rng[t] > 0
            val down = at(c, t, 1) < at(c, t, trend + 1) // fell before this candle
            val up = at(c, t, 1) > at(c, t, trend + 1)
            val po = at(op, t, 1)
            val pc = at(c, t, 1)
            val pb = at(body, t, 1)
            val strong = body[t] >= 0.5 * rng[t] // a real body, not a candle that is mostly shadow
            val o2 = at(op, t, 2)
            val c2 = at(c, t, 2)
            val b2 = at(body, t, 2)
            val r2 = at(rng, t, 2)
            val small = pb <= 0.5 * b2
            val long2 = b2 >= longRatio * r2 && r2 > 0
            val mid2 = (o2 + c2) / 2
            val ph = at(h, t, 1)
            val pl = at(lo, t, 1)
            val pr = at(rng, t, 1)
            val pUp = pc > po
            val pDown = pc < po
            val pBig = pb >= longRatio * pr && pr > 0
            val big = body[t] >= longRatio * rng[t] && ok
            val inside = body[t] < pb && nanMax(op[t], c[t]) <= nanMax(po, pc) && nanMin(op[t], c[t]) >= nanMin(po, pc)
            val pMid = (po + pc) / 2
            val near = nanMax(rng[t], pr) * 0.1
            fun set(name: String, hit: Boolean) {
                out.getValue(name)[t] = hit
            }
            set("doji", ok && body[t] <= dojiRatio * rng[t])
            set("hammer", ok && lower >= 2 * body[t] && upper <= 0.1 * rng[t] && lower > 0 && down)
            set("shooting_star", ok && upper >= 2 * body[t] && lower <= 0.1 * rng[t] && upper > 0 && up)
            set("bull_engulfing", pc < po && c[t] > op[t] && op[t] <= pc && c[t] >= po && body[t] > pb && strong)
            set("bear_engulfing", pc > po && c[t] < op[t] && op[t] >= pc && c[t] <= po && body[t] > pb && strong)
            set("morning_star", long2 && c2 < o2 && small && nanMax(po, pc) <= c2 && c[t] > op[t] && c[t] > mid2)
            set("evening_star", long2 && c2 > o2 && small && nanMin(po, pc) >= c2 && c[t] < op[t] && c[t] < mid2)
            set(
                "three_white_soldiers",
                c[t] > op[t] && pUp && c2 > o2 && c[t] > pc && pc > c2 && op[t] > po && op[t] < pc && po > o2 &&
                    po < c2 && big && pBig && b2 >= longRatio * r2 && r2 > 0 && upper <= 0.3 * body[t],
            )
            set(
                "three_black_crows",
                c[t] < op[t] && pDown && c2 < o2 && c[t] < pc && pc < c2 && op[t] < po && op[t] > pc && po < o2 &&
                    po > c2 && big && pBig && b2 >= longRatio * r2 && r2 > 0 && lower <= 0.3 * body[t],
            )
            set("bull_harami", pBig && pDown && c[t] > op[t] && inside && down)
            set("bear_harami", pBig && pUp && c[t] < op[t] && inside && up)
            set("piercing", pBig && pDown && c[t] > op[t] && op[t] < pl && c[t] > pMid && c[t] < po && down)
            set("dark_cloud", pBig && pUp && c[t] < op[t] && op[t] > ph && c[t] < pMid && c[t] > po && up)
            set("tweezer_bottom", pDown && c[t] > op[t] && abs(lo[t] - pl) <= near && down && pr > 0 && ok && pb >= 0.3 * pr)
            set("tweezer_top", pUp && c[t] < op[t] && abs(h[t] - ph) <= near && up && pr > 0 && ok && pb >= 0.3 * pr)
        }
        return out
    }
}

private val PATTERNS = listOf(
    "doji", "hammer", "shooting_star", "bull_engulfing", "bear_engulfing", "morning_star", "evening_star",
    "three_white_soldiers", "three_black_crows", "bull_harami", "bear_harami", "piercing", "dark_cloud",
    "tweezer_bottom", "tweezer_top",
)
