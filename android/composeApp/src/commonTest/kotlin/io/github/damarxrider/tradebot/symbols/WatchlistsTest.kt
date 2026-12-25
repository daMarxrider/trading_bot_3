// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.symbols

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.OrderBook
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.SymbolCategory
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class WatchlistsTest {
    private val btc = SymbolInfo("BTC/USDT", "Bitcoin", "Binance")
    private val aapl = SymbolInfo("AAPL", "Apple", "Yahoo")
    private val eth = SymbolInfo("ETH/USDT")
    private val one = Watchlists(listOf(Watchlist("Main", listOf(btc, aapl, eth))))

    @Test
    fun addSkipsSymbolsAlreadyInTheList() {
        assertEquals(3, one.add(0, aapl).lists[0].entries.size)
        assertEquals("SOL/USDT", one.add(0, SymbolInfo("SOL/USDT")).lists[0].entries.last().symbol)
    }

    @Test
    fun removeAndMoveEditOnlyTheGivenList() {
        val two = one.addList("Swing").add(1, btc)
        assertEquals(listOf("AAPL", "ETH/USDT"), two.remove(0, "BTC/USDT").lists[0].symbols)
        assertEquals(listOf("BTC/USDT"), two.remove(0, "BTC/USDT").lists[1].symbols)
        assertEquals(listOf("AAPL", "ETH/USDT", "BTC/USDT"), one.move(0, 0, 2).lists[0].symbols)
        assertEquals(listOf("ETH/USDT", "BTC/USDT", "AAPL"), one.move(0, 2, -5).lists[0].symbols) // clamped
    }

    @Test
    fun listNamesMustBeNewAndNotBlank() {
        assertSame(one, one.addList("  "))
        assertSame(one, one.addList("main"))
        assertEquals("Swing", one.addList(" Swing ").lists[1].name)
    }

    @Test
    fun theLastListCannotBeDeleted() {
        assertSame(one, one.removeList(0))
        assertEquals(listOf("Swing"), one.addList("Swing").removeList(0).lists.map { it.name })
    }

    @Test
    fun openedSymbolsGoToTheFrontOfRecentWithoutDuplicates() {
        val r = one.opened(btc).opened(aapl).opened(btc)
        assertEquals(listOf("BTC/USDT", "AAPL"), r.recent.map { it.symbol })
        val many = (1..20).fold(one) { w, i -> w.opened(SymbolInfo("S$i")) }
        assertEquals(Watchlists.MAX_RECENT, many.recent.size)
        assertEquals("S20", many.recent.first().symbol)
    }

    @Test
    fun jsonRoundTripKeepsListsRecentAndCategories() {
        val w = Watchlists.Default.opened(SymbolInfo("SPY", "SPDR S&P 500", "NYSEArca", SymbolCategory.Etfs))
        assertEquals(w, Watchlists.fromJson(w.toJson()))
    }

    @Test
    fun unreadableJsonGivesNull() {
        assertNull(Watchlists.fromJson("not json"))
        assertNull(Watchlists.fromJson("""{"lists":[]}"""))
        assertNull(Watchlists.fromJson("""{"lists":"x"}"""))
        assertNull(Watchlists.fromJson("[1,2]"))
    }

    @Test
    fun suggestionsListRecentFirstThenWatchlistsOnce() {
        val w = one.opened(SymbolInfo("SOL/USDT")).opened(aapl)
        assertEquals(listOf("AAPL", "SOL/USDT", "BTC/USDT", "ETH/USDT"), suggestions(w).map { it.symbol })
    }

    @Test
    fun stocksChipAlsoShowsEtfs() {
        val all = listOf(btc, aapl, SymbolInfo("SPY", category = SymbolCategory.Etfs), SymbolInfo("^GSPC"))
        assertEquals(listOf("AAPL", "SPY"), filterCategory(all, SymbolCategory.Stocks).map { it.symbol })
        assertEquals(listOf("^GSPC"), filterCategory(all, SymbolCategory.Indices).map { it.symbol })
        assertEquals(4, filterCategory(all, null).size)
    }
}

class MarketsStateTest {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
    }

    private class FakeMarket(var fail: Boolean = false) : MarketData {
        override suspend fun candles(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        override suspend fun quotes(symbols: List<String>): Map<String, Quote> {
            if (fail) throw MarketDataException("Yahoo: HTTP 429")
            return symbols.associateWith { Quote(it, 2.0, 1.0) }
        }
        override suspend fun orderBook(symbol: String, levels: Int) = OrderBook(symbol, emptyList(), emptyList())
        override suspend fun search(query: String) = emptyList<SymbolInfo>()
    }

    @Test
    fun choicesSurviveARestart() {
        val store = MapStore()
        val first = MarketsState(FakeMarket(), store)
        first.chart(SymbolInfo("SOL/USDT", "Solana", "Binance"))
        first.chooseTimeframe(Timeframe.D1)
        first.editWatchlists { it.addList("Swing") }
        val again = MarketsState(FakeMarket(), store)
        assertEquals(SymbolInfo("SOL/USDT", "Solana", "Binance"), again.symbol)
        assertEquals(Timeframe.D1, again.timeframe)
        assertEquals(listOf("Main", "Swing"), again.watchlists.lists.map { it.name }, "the desktop's one first-run list, then the new one")
    }

    @Test
    fun pickAddsToTheTargetWatchlistAndClosesSearch() {
        val state = MarketsState(FakeMarket(), MapStore())
        state.editWatchlists { it.addList("Crypto") }
        state.openSearch(SearchTarget.Watchlist(1))
        state.pick(SearchTarget.Watchlist(1), SymbolInfo("DOGE/USDT"))
        assertEquals("DOGE/USDT", state.watchlists.lists[1].symbols.last())
        assertNull(state.search)
    }

    @Test
    fun deletingTheCurrentListKeepsTheSelectionInRange() {
        val state = MarketsState(FakeMarket(), MapStore())
        state.editWatchlists { it.addList("Crypto") }
        state.currentList = 1
        state.editWatchlists { it.removeList(1) }
        assertEquals(0, state.currentList)
    }

    @Test
    fun failedQuoteRefreshKeepsOldPricesAndReportsTheError() = runTest {
        val market = FakeMarket()
        val state = MarketsState(market, MapStore())
        state.refreshQuotes(listOf("AAPL"))
        market.fail = true
        state.refreshQuotes(listOf("AAPL"))
        assertEquals(2.0, state.quotes["AAPL"]?.price)
        assertEquals("Yahoo: HTTP 429", state.quoteError)
    }

    @Test
    fun aHeldFundIsOfferedForAPartOfItsTickerOrName() {
        val state = MarketsState(FakeMarket(), MapStore())
        state.held = { listOf(SymbolInfo("XNAS.F")) }
        state.names.remember("XNAS.F", "Example Nasdaq 100 UCITS ETF")
        for (query in listOf("XNAS.F", "xnas", "nasdaq")) {
            assertEquals("XNAS.F", io.github.damarxrider.tradebot.data.withOwn(query, state.own(), emptyList()).first().symbol, query)
        }
    }

    @Test
    fun withoutHoldingsOnlyTheWatchlistsAreOwn() {
        val state = MarketsState(FakeMarket(), MapStore())
        assertEquals(suggestions(state.watchlists).map { it.symbol }, state.own().map { it.symbol })
    }
}
