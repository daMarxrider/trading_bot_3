// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalTime::class)

package io.github.damarxrider.tradebot.symbols

import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.changeSince
import io.github.damarxrider.tradebot.news.PriceChangeSince
import io.github.damarxrider.tradebot.news.QuoteLookup
import io.github.damarxrider.tradebot.news.SymbolQuote
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

// The news code knows symbols only as strings and asks for prices through small interfaces; these answer them from
// the market data, so neither package depends on the other.

/** Every watched symbol, in list order: what the news page asks feeds about and filters by. */
val MarketsState.watchedSymbols: List<String>
    get() = watchlists.lists.flatMap { it.symbols }.distinct()

/** What the app knows about [symbol] (name, exchange) from the watchlists and recent symbols, else the bare symbol. */
fun MarketsState.infoFor(symbol: String): SymbolInfo =
    (watchlists.recent + watchlists.lists.flatMap { it.entries }).firstOrNull { it.symbol == symbol } ?: SymbolInfo(symbol)

/** Price and day change for the news reader: the live quote if the chart has one, else a fetch (kept for the rows). */
fun MarketsState.quoteLookup(): QuoteLookup = QuoteLookup { symbol ->
    val quote = quotes[symbol] ?: market.quotes(listOf(symbol))[symbol]?.also { quotes[symbol] = it }
    quote?.let { SymbolQuote(it.price, it.changePercent) }
}

/** Change since a headline was published, from candles fine enough for its age. */
fun MarketsState.priceChangeSince(): PriceChangeSince = PriceChangeSince { symbol, since ->
    market.changeSince(symbol, since.toEpochMilliseconds(), Clock.System.now().toEpochMilliseconds())
}
