// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import kotlin.math.abs
import kotlin.math.max

/*
 * Shorts, leverage, liquidation, borrow fees and funding (desktop #149, src/tradebot/backtest/margin.py), ported line
 * by line. A target position p (-1..1) puts |p| of the equity up as margin for a position of leverage * |p|; while
 * the target stays the same the units are fixed at the entry price, and the first candle whose worst price brings
 * the margin down to the maintenance margin liquidates it (the margin is lost; flat until the target changes).
 * Fees and slippage are charged on the traded notional, a short pays the borrow fee per year on its notional, every
 * position pays funding (a constant rate per 8 hours, or historical rates per candle).
 */

/** Funding periods per year of a perpetual future that settles every 8 hours. */
const val FUNDING_PER_YEAR = 3 * 365.25

/**
 * Margin settings: [leverage] notional per unit of margin (1..125), [maintenance] the maintenance margin rate,
 * [borrow] a short's yearly borrow fee, [funding] the funding rate per 8 hours.
 */
data class Margin(val leverage: Double = 1.0, val maintenance: Double = 0.005, val borrow: Double = 0.0, val funding: Double = 0.0) {
    init {
        require(leverage in 1.0..125.0) { "leverage must be between 1 and 125" }
        require(maintenance >= 0 && maintenance < 1.0 / leverage) { "the maintenance margin must be between 0 and 1/leverage" }
        require(borrow >= 0 && borrow.isFinite()) { "the borrow fee must be a finite number, not negative" }
        require(funding.isFinite()) { "the funding rate must be a finite number" }
    }

    /** Changes nothing for a long-only strategy (no leverage, no funding). */
    val plain: Boolean get() = leverage == 1.0 && funding == 0.0
}

/** Whether the margin model is needed: leverage or funding set, or any short position. */
fun needsMargin(positions: DoubleArray, margin: Margin?): Boolean = (margin != null && !margin.plain) || positions.any { it < 0 }

/** Per-candle returns of [positions] under [margin], and the candles in which a position was liquidated. */
fun simulateMargin(
    close: DoubleArray,
    positions: DoubleArray,
    fee: Double,
    slippage: Double,
    margin: Margin? = null,
    low: DoubleArray? = null,
    high: DoubleArray? = null,
    funding: DoubleArray? = null,
    periodsPerYear: Double = 365.0,
): Pair<DoubleArray, BooleanArray> {
    val m = margin ?: Margin()
    val lev = m.leverage
    val mm = m.maintenance
    val n = close.size
    val pos = DoubleArray(n) { if (positions[it].isNaN()) 0.0 else positions[it] }
    val held = DoubleArray(n) { if (it == 0) 0.0 else pos[it - 1] }
    val prevClose = DoubleArray(n) { if (it == 0 || close[it - 1].isNaN()) close[it] else close[it - 1] }
    val start = BooleanArray(n) { held[it] != (if (it == 0) 0.0 else held[it - 1]) }
    val seg = DoubleArray(n)
    var count = 0.0
    for (t in 0 until n) {
        if (start[t]) count += 1
        seg[t] = count
    }
    // the fill at the close before the segment's first candle
    val entry = DoubleArray(n)
    var startIdx = 0
    for (t in 0 until n) {
        if (start[t]) startIdx = t
        entry[t] = prevClose[startIdx]
    }
    val out = DoubleArray(n)
    val liq = BooleanArray(n)
    val dead = BooleanArray(n)
    val g = DoubleArray(n)
    var lastLiq = 0.0
    for (t in 0 until n) {
        val a = abs(held[t])
        val s = if (held[t] > 0) 1.0 else if (held[t] < 0) -1.0 else 0.0
        val x = close[t] / entry[t]
        val worst = if (held[t] > 0) (low ?: close)[t] else (high ?: close)[t]
        val xw = worst / entry[t]
        liq[t] = a > 0 && 1 + s * lev * (xw - 1) <= mm * lev * xw
        lastLiq = max(lastLiq, if (liq[t]) seg[t] else 0.0)
        dead[t] = lastLiq == seg[t] && a > 0
        g[t] = if (dead[t]) 0.0 else 1 + s * lev * (x - 1)
    }
    for (t in 0 until n) {
        val a = abs(held[t])
        val s = if (held[t] > 0) 1.0 else if (held[t] < 0) -1.0 else 0.0
        val gPrev = if (start[t]) 1.0 else if (t == 0) 1.0 else g[t - 1]
        val xPrev = if (start[t]) 1.0 else prevClose[t] / entry[t]
        val dPrev = 1 - a + a * gPrev // equity before the candle, relative to the segment's start
        val safe = max(dPrev, 1e-12)
        var r = if (dPrev > 1e-12) a * (g[t] - gPrev) / safe else 0.0
        val exposure = if (gPrev > 0) s * a * lev * xPrev / safe else 0.0 // signed notional / equity
        // nothing to close once liquidated, and no new position while the target is the liquidated one
        val aliveHeld = if (dead[t]) 0.0 else held[t]
        val target = if (dead[t] && pos[t] == held[t]) 0.0 else pos[t]
        r -= (fee + slippage) * abs(target - aliveHeld) * lev
        if (m.borrow != 0.0) r -= m.borrow / periodsPerYear * max(-exposure, 0.0)
        if (funding != null) {
            r -= exposure * (funding[t].takeIf { !it.isNaN() } ?: 0.0)
        } else if (m.funding != 0.0) {
            r -= exposure * m.funding * FUNDING_PER_YEAR / periodsPerYear
        }
        out[t] = r
    }
    // a liquidation counts once: not again on the later candles of the same dead segment
    val counted = BooleanArray(n) { t -> liq[t] && !(t > 0 && dead[t - 1] && !start[t]) }
    return out to counted
}
