// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** Decimals for a price, as the mockups show them: 2 from 1 up, 4 below 1, 6 below 0.01 (e.g. 0.002309). */
fun priceDecimals(price: Double): Int {
    val p = abs(price)
    return when {
        p >= 1 -> 2
        p >= 0.01 -> 4
        else -> 6
    }
}

/** A price for lists ("64,218.50", "0.3621"); "—" when missing. */
fun formatPrice(price: Double?): String =
    if (price == null || !price.isFinite()) "—" else formatFixed(price, priceDecimals(price))

/** A price where space is short (chart readout, axis tag): whole numbers from 10,000 up ("63,980"). */
fun formatPriceCompact(price: Double): String =
    if (!price.isFinite()) "—" else formatFixed(price, if (abs(price) >= 10_000) 0 else priceDecimals(price))

/** An order book amount: 4 decimals below 1, 3 below 1,000, whole numbers above. */
fun formatAmount(amount: Double): String = when {
    !amount.isFinite() -> "—"
    abs(amount) < 1 -> formatFixed(amount, 4)
    abs(amount) < 1000 -> formatFixed(amount, 3)
    else -> formatFixed(amount, 0)
}

/** A 1-2-5 step that splits [range] into about [target] intervals. */
fun niceStep(range: Double, target: Int): Double {
    if (range <= 0 || !range.isFinite()) return 1.0
    val raw = range / target
    val magnitude = 10.0.pow(floor(log10(raw)))
    val f = raw / magnitude // 1 <= f < 10
    val step = when {
        f < 1.5 -> 1.0
        f < 3.0 -> 2.0
        f < 7.0 -> 5.0
        else -> 10.0
    }
    return step * magnitude
}

/** Grid values: multiples of [niceStep] inside [lo]..[hi]. */
fun niceTicks(lo: Double, hi: Double, target: Int): List<Double> {
    val step = niceStep(hi - lo, target)
    val first = ceil(lo / step) * step
    return generateSequence(first) { it + step }.takeWhile { it <= hi + step * 1e-9 }.take(50).toList()
}

/** Decimals that tell grid values [step] apart, at most 8. */
fun stepDecimals(step: Double): Int =
    if (step >= 1 || step <= 0) 0 else (-floor(log10(step))).toInt().coerceIn(0, 8)
