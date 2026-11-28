// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

/**
 * The finest timeframe whose candles still reach back [ageMillis] (about 1000 candles per request, fewer on Yahoo),
 * so a headline from this morning is priced by the minute and one from last month by the hour.
 */
fun timeframeForAge(ageMillis: Long): Timeframe = when {
    ageMillis <= 12 * Timeframe.H1.millis -> Timeframe.M1
    ageMillis <= 8 * Timeframe.D1.millis -> Timeframe.M15
    ageMillis <= 30 * Timeframe.D1.millis -> Timeframe.H1
    else -> Timeframe.D1
}

/**
 * Change in percent from the price at [sinceMillis] (the open of the candle it falls in) to the last close; null
 * when the candles don't reach back that far or [sinceMillis] lies after the last candle.
 */
fun percentChangeSince(candles: List<Candle>, sinceMillis: Long, timeframe: Timeframe): Double? {
    if (candles.isEmpty()) return null
    val at = candles.indexOfLast { it.time <= sinceMillis }
    if (at < 0) return null
    val candle = candles[at]
    if (sinceMillis >= candle.time + timeframe.millis && at == candles.lastIndex) return null
    if (candle.open <= 0) return null
    return (candles.last().close / candle.open - 1) * 100
}

/** [percentChangeSince] with candles from [market]; [nowMillis] picks the timeframe. Throws [MarketDataException]. */
suspend fun MarketData.changeSince(symbol: String, sinceMillis: Long, nowMillis: Long): Double? {
    val timeframe = timeframeForAge(nowMillis - sinceMillis)
    return percentChangeSince(candles(symbol, timeframe), sinceMillis, timeframe)
}
