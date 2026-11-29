// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

/*
 * Market data as indicators (desktop #166 / #167, tradebot.indicators.market): funding rate, open interest, Fear &
 * Greed, MVRV, active addresses, exchange net flow and news sentiment. They read the market data columns of the
 * candles ([Ohlc.data]), lined up without look-ahead by the chart's loader; without that data every output is NaN,
 * so rules built on them never fire.
 */

private fun smoothed(x: DoubleArray, n: Int): DoubleArray = if (n <= 1) x else sma(x, n)

private fun smoothParam(high: Int, what: String) = intParam("smooth", 1, 1, high, "candles averaged (1 = $what)")

object Funding : Indicator(
    "funding", "Funding Rate", "Perpetual futures funding rate in percent per settlement (positive: longs pay shorts)", Category.Market,
    listOf(smoothParam(100, "the raw rate")), listOf("value"), overlay = false, levels = listOf(-0.05, 0.0, 0.05),
    marketData = listOf("funding_rate"),
) {
    override fun calculate(o: Ohlc, p: Params) =
        mapOf("value" to smoothed(o.data("funding_rate").let { r -> DoubleArray(r.size) { r[it] * 100.0 } }, p.int("smooth")))
}

object OpenInterest : Indicator(
    "open_interest", "Open Interest", "Open interest of the perpetual futures, in the quote currency", Category.Market,
    listOf(smoothParam(100, "the raw value")), listOf("value"), overlay = false, marketData = listOf("open_interest"),
) {
    override fun calculate(o: Ohlc, p: Params) = mapOf("value" to smoothed(o.data("open_interest"), p.int("smooth")))
}

object OpenInterestChange : Indicator(
    "oi_change", "OI Change", "Change of the open interest over a number of candles, in percent", Category.Market,
    listOf(intParam("period", 24, 1, 500, "candles the change is measured over")), listOf("value"), overlay = false,
    levels = listOf(-10.0, 0.0, 10.0), marketData = listOf("open_interest"),
) {
    override fun calculate(o: Ohlc, p: Params): Map<String, DoubleArray> {
        val oi = o.data("open_interest")
        val before = shift(oi, p.int("period"))
        return mapOf("value" to DoubleArray(oi.size) { (oi[it] / before[it] - 1.0) * 100.0 })
    }
}

object FearGreed : Indicator(
    "fear_greed", "Fear & Greed", "Crypto Fear & Greed index (alternative.me), 0 = extreme fear, 100 = extreme greed", Category.Market,
    listOf(smoothParam(60, "the daily value")), listOf("value"), overlay = false, levels = listOf(25.0, 75.0),
    marketData = listOf("fear_greed"),
) {
    override fun calculate(o: Ohlc, p: Params) = mapOf("value" to smoothed(o.data("fear_greed"), p.int("smooth")))
}

object Mvrv : Indicator(
    "mvrv", "MVRV", "Market value to realized value of the coin (Coin Metrics): above 3.5 is historically hot, below 1 cheap",
    Category.Market, listOf(smoothParam(60, "the daily value")), listOf("value"), overlay = false, levels = listOf(1.0, 3.5),
    marketData = listOf("mvrv"),
) {
    override fun calculate(o: Ohlc, p: Params) = mapOf("value" to smoothed(o.data("mvrv"), p.int("smooth")))
}

object ActiveAddresses : Indicator(
    "active_addresses", "Active Addresses", "Addresses active on the coin's chain per day (Coin Metrics)", Category.Market,
    listOf(smoothParam(60, "the daily value")), listOf("value"), overlay = false, marketData = listOf("active_addresses"),
) {
    override fun calculate(o: Ohlc, p: Params) = mapOf("value" to smoothed(o.data("active_addresses"), p.int("smooth")))
}

object NewsSentiment : Indicator(
    "news_sentiment", "News Sentiment", "Tone of the symbol's news headlines per hour, -1 (negative) to +1 (positive); any symbol",
    Category.Market, listOf(smoothParam(200, "the hourly value")), listOf("value"), overlay = false,
    levels = listOf(-0.15, 0.0, 0.15), marketData = listOf("news_sentiment"),
) {
    override fun calculate(o: Ohlc, p: Params) = mapOf("value" to smoothed(o.data("news_sentiment"), p.int("smooth")))
}

object ExchangeNetFlow : Indicator(
    "exchange_netflow", "Exchange Net Flow",
    "Coins moved onto exchanges minus moved off them per day, in USD (Coin Metrics): above 0 is selling pressure, below 0 coins leaving for cold storage",
    Category.Market, listOf(smoothParam(60, "the daily value")), listOf("value"), overlay = false, levels = listOf(0.0),
    marketData = listOf("exchange_netflow"),
) {
    override fun calculate(o: Ohlc, p: Params) = mapOf("value" to smoothed(o.data("exchange_netflow"), p.int("smooth")))
}
