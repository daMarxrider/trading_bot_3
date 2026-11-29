// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.indicators.Ohlc

/**
 * How a backtest trades a strategy, besides its own parameters (the desktop's backtest form): [direction] (#149),
 * [sizing] with its parameters (#147), [margin] (leverage, maintenance, borrow fee, funding; #149), an earnings
 * blackout of [earningsDays] before each date in [earnings] (#165), and staying flat [flatHours] around the
 * high-impact releases at [events] (epoch ms, #167).
 */
data class TradeOptions(
    val direction: Direction = Direction.Long,
    val sizing: SizingModel? = null,
    val sizingParams: Map<String, Double> = emptyMap(),
    val margin: Margin? = null,
    val earningsDays: Int = 0,
    val earnings: List<Day> = emptyList(),
    val flatHours: Double = 0.0,
    val events: List<Long> = emptyList(),
)

/** [strategy]'s target positions on [o] under [options]: direction, then sizing, then the blackout and flat rules. */
fun tradedPositions(o: Ohlc, strategy: Strategy, params: Map<String, Double>, options: TradeOptions): DoubleArray =
    traded(o, strategy, params, options).first

/** [tradedPositions] and the intrabar fills (only a long, unsized strategy keeps them; the desktop refuses mixing). */
fun traded(o: Ohlc, strategy: Strategy, params: Map<String, Double>, options: TradeOptions): Pair<DoubleArray, Fills?> {
    if (options.direction == Direction.Long && options.sizing == null && options.earningsDays == 0 && options.flatHours == 0.0) {
        val (pos, fills) = strategy.run(o, params)
        if (fills != null) {
            require(options.margin == null || options.margin.plain) { "intrabar fills cannot be combined with shorts or leverage yet; use fills=close" }
            return pos to fills
        }
    }
    var pos = strategy.directedPositions(o, params, options.direction)
    options.sizing?.let { model ->
        val size = sizeMultiplier(model, o, pos, model.resolve(options.sizingParams))
        pos = DoubleArray(pos.size) { pos[it] * size[it] }
    }
    val time = o.time
    if (time != null && options.earningsDays > 0 && options.earnings.isNotEmpty()) {
        pos = applyBlackout(pos, blackoutMask(time, options.earnings, options.earningsDays))
    }
    if (time != null && options.flatHours > 0 && options.events.isNotEmpty()) {
        pos = applyFlat(pos, flatMask(time, options.events, options.flatHours))
    }
    return pos to null
}

/** Backtests [strategy] with [params] on [o] traded under [options]. */
fun backtest(
    o: Ohlc,
    strategy: Strategy,
    params: Map<String, Double>,
    options: TradeOptions,
    fee: Double = 0.001,
    capital: Double = 10_000.0,
    slippage: Double = 0.0,
): BacktestResult {
    val (pos, fills) = traded(o, strategy, params, options)
    return fromPositions(o, pos, strategy.id, strategy.resolve(params), fee, capital, slippage, options.margin, fills = fills)
}

/** True for the candles within [days] calendar days before an earnings date, the day itself included (UTC days). */
fun blackoutMask(timeSeconds: DoubleArray, earnings: List<Day>, days: Int): BooleanArray {
    val e = earnings.map { it.epochDay }
    return BooleanArray(timeSeconds.size) { i ->
        val d = kotlin.math.floor(timeSeconds[i] / 86_400).toLong()
        days > 0 && e.any { d <= it && d >= it - days }
    }
}

/**
 * No new entry inside the blackout: a candle that would go from flat (or from the other side) to a position stays
 * flat; a position opened before is kept, the rule never forces an exit (desktop `apply_blackout`).
 */
fun applyBlackout(positions: DoubleArray, blackout: BooleanArray): DoubleArray {
    val pos = positions.copyOf()
    var prev = 0.0
    for (i in pos.indices) {
        if (blackout[i] && pos[i] != 0.0 && (prev == 0.0 || kotlin.math.sign(pos[i]) != kotlin.math.sign(prev))) pos[i] = 0.0
        prev = pos[i]
    }
    return pos
}

/** True for the candles that touch the window from [hours] before to [hours] after an event (desktop `flat_mask`). */
fun flatMask(timeSeconds: DoubleArray, eventsMs: List<Long>, hours: Double): BooleanArray {
    val n = timeSeconds.size
    if (n == 0 || hours <= 0 || eventsMs.isEmpty()) return BooleanArray(n)
    val opens = LongArray(n) { (timeSeconds[it] * 1000).toLong() }
    val steps = (1 until n).map { opens[it] - opens[it - 1] }.sorted()
    val step = if (steps.isEmpty()) 86_400_000L else if (steps.size % 2 == 1) steps[steps.size / 2] else (steps[steps.size / 2 - 1] + steps[steps.size / 2]) / 2
    val pad = (hours * 3_600_000).toLong()
    return BooleanArray(n) { i -> eventsMs.any { t -> opens[i] <= t + pad && opens[i] + step > t - pad } }
}

/** Every candle inside [flat] forced flat: positions are closed before the event, nothing opened during it. */
fun applyFlat(positions: DoubleArray, flat: BooleanArray): DoubleArray = DoubleArray(positions.size) { if (flat[it]) 0.0 else positions[it] }
