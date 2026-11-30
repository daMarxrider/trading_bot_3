// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.brokers.BrokerKeys
import io.github.damarxrider.tradebot.SecretStore
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.OrderBook
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Scalable's transaction export (#269), in its format: semicolons, comma decimals, dot thousands, newest first. Synthetic rows. */
private val EXPORT = """
date;time;status;reference;description;assetType;type;isin;shares;price;amount;fee;tax;currency
2025-09-25;02:00:00;Executed;WWEK 51597383;iShares Core FTSE 100 (Dist);Cash;Distribution;IE0005042456;;;56,78;0,00;0,00;EUR
2025-09-08;02:00:00;Executed;6ZIYZYKQ;Scalable Capital Broker Auszahlung;Cash;Withdrawal;;;;-5.743,51;0,00;;EUR
2025-08-20;10:00:00;Pending;SCALPEND;iShares Core S&P 500;Security;Buy;IE00B5BMR087;1;500,00;-500,00;0,99;;EUR
2025-08-15;09:30:00;Executed;SCALSELL1;iShares Core S&P 500;Security;Sell;IE00B5BMR087;2;520,00;1.040,00;0,99;12,50;EUR
2025-08-01;14:11:01;Executed;SCALT68r1eJqD4Q;iShares BIC 50 (Dist);Security;Savings plan;IE00B1W57M07;3,505;21,395;-74,989475;0,00;0,00;EUR
2025-07-31;02:00:00;Executed;7BBVUKMM;Scalable Capital Broker 7x Sparplan;Cash;Deposit;;;;550,00;0,00;;EUR
2025-07-01;09:00:00;Executed;SCALBUY2;iShares Core S&P 500;Security;Buy;IE00B5BMR087;3;480,00;-1.440,00;0,99;;EUR
2025-06-01;09:00:00;Executed;SCALBUY1;iShares Core S&P 500;Security;Buy;IE00B5BMR087;2;450,00;-900,00;0,99;;EUR
2025-05-01;09:00:00;Executed;CORP1;Some Corp;Security;Corporate action;US0000000001;10;;;;;EUR
2025-04-15;09:00:00;Executed;SCALSOLD2;Old Fund;Security;Sell;LU0000000002;5;11,00;55,00;0,00;;EUR
2025-04-01;09:00:00;Executed;SCALSOLD;Old Fund;Security;Buy;LU0000000002;5;10,00;-50,00;0,00;;EUR
""".trimIndent()

class CsvImportTest {
    @Test
    fun theKindOfAFileComesFromItsHeader() {
        assertEquals(CsvKind.ScalableTransactions, detectCsv(EXPORT).first)
        assertEquals(CsvKind.Holdings, detectCsv("﻿Symbol;Quantity;Avg_Cost\nAAPL;1;2\n").first)
        assertEquals(CsvKind.JournalTrades, detectCsv("id,time,mode,broker,bot,symbol,side,amount,price,fee\n").first)
        val (kind, cols) = detectCsv("name,size\nx,1\n")
        assertEquals(CsvKind.Unknown, kind)
        assertEquals(listOf("name", "size"), cols)
    }

    @Test
    fun numbersReadAsScalableWritesThem() {
        assertEquals(listOf(-5743.51, -74.989475, 3.505, 74.98, 1040.0), listOf("-5.743,51", "-74,989475", "3,505", "74.98", "1.040,00").map { europeanNumber(it) })
        assertNull(europeanNumber(" "))
    }

    @Test
    fun holdingsAreRebuiltFromTheExecutedTrades() {
        val s = ScalableImport(parseScalable(EXPORT))
        assertEquals(10, s.executed.size)
        assertEquals(1, s.notExecuted)
        assertEquals(listOf("Corporate action"), s.unknown.map { it.type })
        assertEquals(listOf("SCALSOLD", "SCALSOLD2", "SCALBUY1", "SCALBUY2", "SCALT68r1eJqD4Q", "SCALSELL1"), s.trades.map { it.reference }, "oldest first")
        val h = s.holdings.associateBy { it.isin }
        assertEquals(setOf("IE00B5BMR087", "IE00B1W57M07"), h.keys, "the sold-out fund and the corporate action are not positions")
        // S&P: 2 + 3 bought (cost with fees 900.99 + 1440.99), 2 sold at the moving average
        assertEquals(3.0, h.getValue("IE00B5BMR087").quantity, 1e-12)
        assertEquals((900.99 + 1440.99) / 5, h.getValue("IE00B5BMR087").avgCost!!, 1e-9)
        assertEquals(3.505, h.getValue("IE00B1W57M07").quantity, 1e-12)
        assertEquals(21.395, h.getValue("IE00B1W57M07").avgCost!!, 1e-9)
        val file = holdingsFile(s.holdings, mapOf("IE00B5BMR087" to "SXR8.DE"))
        assertEquals("symbol;quantity;avg_cost\nSXR8.DE;3;468.396\n", file, "an ISIN without a ticker is left out")
        assertEquals(1, parseHoldings(file).size)
    }

    @Test
    fun aRowThatCantBeReadNamesItsLine() {
        val bad = EXPORT.replace("3,505", "three")
        val e = kotlin.runCatching { parseScalable(bad) }.exceptionOrNull()!!
        assertEquals("Line 6: shares 'three' is not a number.", e.message)
    }

    @Test
    fun anIsinSearchKeepsYahoosMatches() {
        // a listing's symbol and name never contain the ISIN; Yahoo matched it, so the ranking must not drop it
        val yahoo = listOf(SymbolInfo("CSSPX.MI", "iShares Core S&P 500"), SymbolInfo("SXR8.DE", "iShares Core S&P 500"))
        assertEquals(listOf("CSSPX.MI", "SXR8.DE"), io.github.damarxrider.tradebot.data.mergeSearch("IE00B5BMR087", listOf(SymbolInfo("BTC/USDT")), yahoo).map { it.symbol })
        assertTrue(io.github.damarxrider.tradebot.data.isIsin("us0378331005"))
        assertTrue(!io.github.damarxrider.tradebot.data.isIsin("AAPL"))
        assertEquals(emptyList(), io.github.damarxrider.tradebot.data.mergeSearch("sp500x", emptyList(), yahoo).map { it.symbol }, "plain text still ranks")
    }

    @Test
    fun theListingIsAEuroOneWhereYahooHasIt() {
        assertEquals("VWCE.DE", pickListing(listOf(SymbolInfo("VWRA.L"), SymbolInfo("VWCE.MI"), SymbolInfo("VWCE.DE"))))
        assertEquals("CSSPX.MI", pickListing(listOf(SymbolInfo("CSSPX.MI"))))
        assertEquals("AAPL", pickListing(listOf(SymbolInfo("AAPL"))))
        assertNull(pickListing(emptyList()))
        assertEquals("BTC/EUR", cryptoTicker("XF000BTC0017"))
        assertNull(cryptoTicker("IE00B5BMR087"))
    }

    private class MapStore : KeyValueStore, SecretStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun keys() = map.keys.toSet()
        override fun remove(key: String) { map.remove(key) }
    }

    private class Market : MarketData {
        val searched = mutableListOf<String>()
        override suspend fun candles(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        override suspend fun quotes(symbols: List<String>) = symbols.associateWith { Quote(it, 100.0, 0.0) }
        override suspend fun orderBook(symbol: String, levels: Int) = OrderBook(symbol, emptyList(), emptyList())
        override suspend fun search(query: String): List<SymbolInfo> {
            searched += query
            return if (query == "IE00B5BMR087") listOf(SymbolInfo("CSPX.L"), SymbolInfo("SXR8.DE")) else emptyList()
        }
    }

    @Test
    fun importingTwiceKeepsOneCopyAndRemembersTheTickers() = runTest {
        val store = MapStore()
        val market = Market()
        val journal = JournalState(Journal(store))
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val portfolio = PortfolioState(market, store, BrokerKeys(store, store), http, journal.journal) { 0L }
        val importer = ImportState(store, market, portfolio, journal)
        importer.open(EXPORT)
        importer.resolve()
        assertEquals("SXR8.DE", importer.tickers["IE00B5BMR087"], "Xetra before London")
        assertEquals("", importer.tickers["IE00B1W57M07"], "nothing found: left for the user")
        importer.tickers["IE00B1W57M07"] = "BIC.DE"
        importer.import()
        assertEquals("Imported 2 positions into Scalable Capital, and added 4 of the 6 trades to the Journal (2 of positions without a ticker, such as sold ones).", importer.done)
        assertEquals(listOf("SXR8.DE", "BIC.DE"), parseHoldings(portfolio.holdingsText(ManualBroker.Scalable)!!).map { it.symbol }.sorted().reversed())
        assertEquals(4, journal.journal.fills.size, "the sold-out fund has no ticker, so its two trades are left out")

        // again: the remembered tickers are used without searching, and no trade is added twice
        market.searched.clear()
        importer.open(EXPORT)
        importer.resolve()
        assertTrue(market.searched.isEmpty())
        importer.import()
        assertEquals("Imported 2 positions into Scalable Capital, and added 0 of the 6 trades to the Journal (4 already there; 2 of positions without a ticker, such as sold ones).", importer.done)
        assertEquals(4, journal.journal.fills.size)
        val sell = journal.journal.fills.single { it.side == "sell" }
        assertEquals(Triple("SXR8.DE", 2.0, 520.0), Triple(sell.symbol, sell.amount, sell.price))
        assertEquals(0.99, sell.fee, 1e-12)
    }

    @Test
    fun aHoldingsFileGoesToTheChosenBroker() = runTest {
        val store = MapStore()
        val market = Market()
        val journal = JournalState(Journal(store))
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val portfolio = PortfolioState(market, store, BrokerKeys(store, store), http, journal.journal) { 0L }
        val importer = ImportState(store, market, portfolio, journal)
        importer.open("symbol;quantity\nAAPL;3\n", ManualBroker.TradeRepublic)
        assertEquals(CsvKind.Holdings, importer.kind)
        importer.import()
        assertEquals("Imported the holdings into Trade Republic.", importer.done)
        assertEquals("symbol;quantity\nAAPL;3\n", portfolio.holdingsText(ManualBroker.TradeRepublic))
    }
}
