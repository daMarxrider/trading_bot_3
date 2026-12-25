// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.symbols

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.persistedNames
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe

/** Where the full search screen (mockup "symbols" A) sends the picked symbol. */
sealed interface SearchTarget {
    /** Open it on the chart. */
    data object Chart : SearchTarget

    /** Add it to watchlist [list]. */
    data class Watchlist(val list: Int) : SearchTarget

    /** Hand it to another page, e.g. a leg of a pair; [title] is the search field's placeholder. */
    class Pick(val title: String, val onPick: (SymbolInfo) -> Unit) : SearchTarget
}

/**
 * State shared by the Markets pages: the charted symbol and timeframe, the watchlists, live quotes, and which symbol
 * picker is open. Edits to the watchlists and the chart choice are written to [store] at once.
 */
class MarketsState(val market: MarketData, private val store: KeyValueStore) {
    /** The product names under the tickers (#310), looked up through the market data's search. */
    val names = SymbolNames(
        persistedNames(store, { kotlin.time.Clock.System.now().toEpochMilliseconds() }, nameLookup({ market.search(it) }, { market.name(it) })),
    )

    var watchlists by mutableStateOf(store.get(KEY_WATCHLISTS)?.let(Watchlists::fromJson) ?: Watchlists.Default)
        private set
    var currentList by mutableIntStateOf(0)
    var symbol by mutableStateOf(
        store.get(KEY_SYMBOL)?.let { saved -> watchlists.recent.firstOrNull { it.symbol == saved } ?: SymbolInfo(saved) }
            ?: watchlists.lists.first().entries.firstOrNull() ?: SymbolInfo("BTC/USDT", "Bitcoin", "Binance"),
    )
        private set
    var timeframe by mutableStateOf(Timeframe.entries.firstOrNull { it.name == store.get(KEY_TIMEFRAME) } ?: Timeframe.D1) // the desktop's default (#286)
        private set

    /** Latest quote per symbol; rows read it, so a new price redraws only the rows showing that symbol. */
    val quotes = mutableStateMapOf<String, Quote>()
    var quoteError by mutableStateOf<String?>(null)
        private set

    /**
     * A backtest's trades shown on the chart (the desktop's "Show on chart"): the symbol and timeframe they belong
     * to, and per trade its entry and exit time (epoch ms), side and return.
     */
    var backtestTrades by mutableStateOf<BacktestMarks?>(null)

    /** Charts [report]'s symbol and timeframe with its trades marked. */
    fun showTrades(report: io.github.damarxrider.tradebot.backtest.BacktestReport) {
        val c = report.candles
        backtestTrades = BacktestMarks(
            report.symbol, report.timeframe, report.strategy.displayName,
            report.result.trades.map { t -> TradeMark(c[t.entry].time, c[t.exit].time, t.long, t.ret) },
        )
        chart(infoFor(report.symbol))
        chooseTimeframe(report.timeframe)
    }

    /** The portfolio's holdings, for the search; the app sets it. */
    var held: () -> List<SymbolInfo> = { emptyList() }

    /** The user's own symbols, held ones first, with the names known so far: a search offers them before anything else. */
    fun own(): List<SymbolInfo> = (held() + suggestions(watchlists)).map { if (it.name.isEmpty()) it.copy(name = names.name(it.symbol)) else it }

    /** The compact picker sheet (variant C) is open. */
    var pickerOpen by mutableStateOf(false)

    /** The full search screen (variant A) is open with this target and starting query. */
    var search by mutableStateOf<Pair<SearchTarget, String>?>(null)
        private set

    fun chart(info: SymbolInfo) {
        symbol = info
        focusTime = null
        store.put(KEY_SYMBOL, info.symbol)
        editWatchlists { it.opened(info) }
    }

    /** A time the chart should open at instead of the newest candles (a dividend in the Calendar, #270); null = newest. */
    var focusTime by mutableStateOf<Long?>(null)
        private set

    /** The daily chart of [info] around [day]. */
    fun chartAt(info: SymbolInfo, day: io.github.damarxrider.tradebot.data.Day) {
        chart(info)
        chooseTimeframe(Timeframe.D1)
        focusTime = day.epochDay * 86_400_000L
    }

    /** The charted symbol around the release at [time] (#266): hourly candles while it is recent enough for them. */
    fun chartRelease(time: Long, now: Long) {
        if (now - time < 30 * 86_400_000L) chooseTimeframe(Timeframe.H1)
        focusTime = time
    }

    fun chooseTimeframe(tf: Timeframe) {
        timeframe = tf
        store.put(KEY_TIMEFRAME, tf.name)
    }

    fun openSearch(target: SearchTarget, query: String = "") {
        pickerOpen = false
        search = target to query
    }

    fun closeSearch() {
        search = null
    }

    /** What the full search screen does with a pick. */
    fun pick(target: SearchTarget, info: SymbolInfo) {
        when (target) {
            SearchTarget.Chart -> chart(info)
            is SearchTarget.Watchlist -> editWatchlists { it.add(target.list, info) }
            is SearchTarget.Pick -> target.onPick(info)
        }
        closeSearch()
    }

    /** Reads the watchlists again (a sync wrote them, #345). */
    fun reloadWatchlists() {
        watchlists = store.get(KEY_WATCHLISTS)?.let(Watchlists::fromJson) ?: Watchlists.Default
        currentList = currentList.coerceIn(0, watchlists.lists.lastIndex)
    }

    fun editWatchlists(change: (Watchlists) -> Watchlists) {
        val next = change(watchlists)
        if (next == watchlists) return
        watchlists = next
        currentList = currentList.coerceIn(0, next.lists.lastIndex)
        store.put(KEY_WATCHLISTS, next.toJson())
    }

    /** Fetches quotes for [symbols] into [quotes]; a failure is kept in [quoteError] for the UI, old prices stay. */
    suspend fun refreshQuotes(symbols: Collection<String>) {
        if (symbols.isEmpty()) return
        try {
            quotes.putAll(market.quotes(symbols.toList()))
            quoteError = null
        } catch (e: MarketDataException) {
            quoteError = e.message
        }
    }

    companion object {
        const val KEY_WATCHLISTS = "markets.watchlists"
        const val KEY_SYMBOL = "chart.symbol"
        const val KEY_TIMEFRAME = "chart.timeframe"
    }
}

/** One backtest trade on the chart. */
data class TradeMark(val entry: Long, val exit: Long, val long: Boolean, val ret: Double)

/** A backtest's trades for the chart of [symbol] on [timeframe], from [strategy]. */
data class BacktestMarks(val symbol: String, val timeframe: Timeframe, val strategy: String, val trades: List<TradeMark>)
