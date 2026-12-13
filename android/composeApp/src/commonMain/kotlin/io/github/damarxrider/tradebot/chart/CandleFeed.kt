// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.data.isCrypto
import io.github.damarxrider.tradebot.data.mergeLatest
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

/**
 * How long the chart waits before it asks for the newest candles again (#360). Live mode: 3 s for crypto (Binance
 * answers with three candles), 15 s for the rest. Otherwise at the pace the bars can change: 20 s for intraday bars,
 * 2 min for a daily chart, 5 min for a weekly one; the quotes above the chart refresh on their own.
 */
internal fun candleRefreshMs(symbol: String, timeframe: Timeframe, live: Boolean): Long = when {
    live -> if (isCrypto(symbol)) 3_000L else 15_000L
    timeframe.intraday -> 20_000L
    timeframe == Timeframe.D1 -> 2 * 60_000L
    else -> 5 * 60_000L
}

/**
 * Keeps the chart's candles current until cancelled (#360): the whole history once, or [initial] when the chart
 * already shows it, then only the newest bars ([MarketData.latest]) merged in, so a long history isn't downloaded
 * again on every refresh. A ratio chart ([divisor]) keeps both legs and merges each one's newest bars. [show] gets the
 * candles only when they changed; [fail] gets the error of a refresh, or null after one that worked. [beforeEach]
 * runs before every fetch (the chart waits for a frame there, so nothing is fetched in the background).
 */
internal suspend fun followCandles(
    market: MarketData,
    symbol: String,
    timeframe: Timeframe,
    divisor: String?,
    bars: Int?,
    live: Boolean,
    initial: List<Candle>,
    show: (List<Candle>) -> Unit,
    fail: (String?) -> Unit,
    beforeEach: suspend () -> Unit = {},
) {
    suspend fun full(s: String) = if (bars == null) market.candles(s, timeframe) else market.history(s, timeframe, bars)
    suspend fun fresh(s: String, held: List<Candle>) = if (held.isEmpty()) full(s) else mergeLatest(held, market.latest(s, timeframe))
    var leg = if (divisor == null) initial else emptyList()
    var other = emptyList<Candle>()
    var shown = initial
    val pause = candleRefreshMs(symbol, timeframe, live && divisor == null)
    while (true) {
        beforeEach()
        try {
            val next = if (divisor == null) {
                fresh(symbol, leg).also { leg = it }
            } else {
                val (a, b) = coroutineScope { listOf(async { fresh(symbol, leg) }, async { fresh(divisor, other) }).awaitAll() }
                val ratio = ratioCandles(a, b)
                if (ratio.isEmpty()) {
                    leg = emptyList()
                    other = emptyList()
                    throw MarketDataException("$symbol and $divisor have no candle times in common")
                }
                leg = a
                other = b
                ratio
            }
            if (next != shown) {
                shown = next
                show(next)
            }
            fail(null)
        } catch (e: MarketDataException) {
            fail(e.message ?: "Couldn't load $symbol")
        }
        delay(pause)
    }
}

/**
 * Keeps a Compare chart's other symbols current until cancelled, the same way as [followCandles]: each one's whole
 * history once, then only its newest bars. [show] gets the loaded series by symbol (a symbol whose refresh failed
 * keeps what it had) and the symbols that failed, when either changed or something failed.
 */
internal suspend fun followCompared(
    market: MarketData,
    symbols: List<String>,
    timeframe: Timeframe,
    initial: Map<String, List<Candle>>,
    beforeEach: suspend () -> Unit = {},
    show: (Map<String, List<Candle>>, List<String>) -> Unit,
) {
    var held = initial.filterKeys { it in symbols }
    var lastFailed = emptyList<String>()
    if (held != initial) show(held, lastFailed)
    if (symbols.isEmpty()) return
    val pause = candleRefreshMs(symbols.first(), timeframe, live = false)
    while (true) {
        beforeEach()
        val loaded = coroutineScope {
            symbols.map { s ->
                async {
                    val had = held[s].orEmpty()
                    s to try {
                        if (had.isEmpty()) market.candles(s, timeframe) else mergeLatest(had, market.latest(s, timeframe))
                    } catch (e: MarketDataException) {
                        null
                    }
                }
            }.awaitAll()
        }
        val next = loaded.mapNotNull { (s, c) -> (c ?: held[s])?.let { s to it } }.toMap()
        val failed = loaded.filter { it.second == null }.map { it.first }
        // a failure is reported again each round, as the main series' next success clears the chart's error
        if (next != held || failed != lastFailed || failed.isNotEmpty()) {
            held = next
            lastFailed = failed
            show(next, failed)
        }
        delay(pause)
    }
}
