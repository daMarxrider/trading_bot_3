// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.brokers.BrokerKeys
import io.github.damarxrider.tradebot.SecretStore
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.Day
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
2023-09-25;02:00:00;Executed;WWEK 51597383;iShares Core FTSE 100 (Dist);Cash;Distribution;IE0005042456;;;56,78;0,00;0,00;EUR
2023-09-08;02:00:00;Executed;6ZIYZYKQ;Scalable Capital Broker Auszahlung;Cash;Withdrawal;;;;-5.743,51;0,00;;EUR
2023-08-20;10:00:00;Pending;SCALPEND;iShares Core S&P 500;Security;Buy;IE00B5BMR087;1;500,00;-500,00;0,99;;EUR
2023-08-15;09:30:00;Executed;SCALSELL1;iShares Core S&P 500;Security;Sell;IE00B5BMR087;2;520,00;1.040,00;0,99;12,50;EUR
2023-08-01;14:11:01;Executed;SCALT68r1eJqD4Q;iShares BIC 50 (Dist);Security;Savings plan;IE00B1W57M07;3,505;21,395;-74,989475;0,00;0,00;EUR
2023-07-31;02:00:00;Executed;7BBVUKMM;Scalable Capital Broker 7x Sparplan;Cash;Deposit;;;;550,00;0,00;;EUR
2023-07-01;09:00:00;Executed;SCALBUY2;iShares Core S&P 500;Security;Buy;IE00B5BMR087;3;480,00;-1.440,00;0,99;;EUR
2023-06-01;09:00:00;Executed;SCALBUY1;iShares Core S&P 500;Security;Buy;IE00B5BMR087;2;450,00;-900,00;0,99;;EUR
2023-05-01;09:00:00;Executed;CORP1;Some Corp;Security;Corporate action;US0000000001;10;;;;;EUR
2023-04-15;09:00:00;Executed;SCALSOLD2;Old Fund;Security;Sell;LU0000000002;5;11,00;55,00;0,00;;EUR
2023-04-01;09:00:00;Executed;SCALSOLD;Old Fund;Security;Buy;LU0000000002;5;10,00;-50,00;0,00;;EUR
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
        assertTrue(s.unknown.isEmpty(), "corporate actions are booked now")
        assertEquals(listOf("SCALSOLD", "SCALSOLD2", "SCALBUY1", "SCALBUY2", "SCALT68r1eJqD4Q", "SCALSELL1"), s.trades.map { it.reference }, "oldest first")
        val h = s.holdings.associateBy { it.isin }
        assertEquals(setOf("IE00B5BMR087", "IE00B1W57M07", "US0000000001"), h.keys, "the sold-out fund is gone; the incoming corporate action is a position")
        assertEquals(10.0 to 0.0, h.getValue("US0000000001").let { it.quantity to it.avgCost }, "a spin-off comes in at its booked cost (none)")
        // S&P: 2 + 3 bought (cost with fees 900.99 + 1440.99), 2 sold at the moving average
        assertEquals(3.0, h.getValue("IE00B5BMR087").quantity, 1e-12)
        assertEquals((900.99 + 1440.99) / 5, h.getValue("IE00B5BMR087").avgCost!!, 1e-9)
        assertEquals(3.505, h.getValue("IE00B1W57M07").quantity, 1e-12)
        assertEquals(21.395, h.getValue("IE00B1W57M07").avgCost!!, 1e-9)
        val file = holdingsFile(s.holdings.filter { it.isin != "US0000000001" }, mapOf("IE00B5BMR087" to "SXR8.DE"))
        assertEquals("symbol;quantity;avg_cost;isin\nIE00B1W57M07;3.505;21.395;IE00B1W57M07\nSXR8.DE;3;468.396;IE00B5BMR087\n", file, "no ticker: the ISIN is the symbol")
        assertEquals(listOf("IE00B1W57M07", "IE00B5BMR087"), parseHoldings(file).map { it.isin })
    }

    /**
     * The patterns a real export showed, with made-up securities and numbers: signed transfers out and back in (a
     * custody move), a share-class conversion, a new ISIN after a reorganisation, German thousands, reinvestments.
     */
    private val PATTERNS = """
date;time;status;reference;description;assetType;type;isin;shares;price;amount;fee;tax;currency
2023-11-14;10:00:00;Executed;S1;Example Ord.;Security;Sell;DE00TEST0021;1,543210;50,27;77,5772;0,99;0,00;EUR
2023-10-20;02:00:00;Executed;R2;Example Bank;Security;Reinvestment_Distribution;XS00TEST0031;12,5;0,8123;-10,15375;0,00;0,00;EUR
2023-09-04;02:00:00;Executed;C1;Example Pref.;Security;Corporate action;DE00TEST0013;-1,543210;0,00;0,00;;;EUR
2023-09-04;02:00:00;Executed;C2;Example Ord.;Security;Corporate action;DE00TEST0021;1,543210;0,00;0,00;;;EUR
2023-07-12;02:00:00;Executed;R1;Example Pref.;Security;Reinvestment_Distribution;DE00TEST0013;0,543210;61,73;-33,5324;0,00;0,00;EUR
2023-05-04;02:00:00;Executed;T2;Example Bank;Security;Security transfer;XS00TEST0031;3.150;0,6033;1.900,395;;;EUR
2023-05-04;02:00:00;Executed;T4;Example Pref.;Security;Security transfer;DE00TEST0013;1;65,13;65,13;;;EUR
2023-05-03;02:00:00;Executed;T1;Example Bank;Security;Security transfer;XS00TEST0031;-3.150;0,5911;-1.861,965;;;EUR
2023-05-03;02:00:00;Executed;T3;Example Pref.;Security;Security transfer;DE00TEST0013;-1;64,21;-64,21;;;EUR
2023-03-21;10:00:00;Executed;B3;Example Pref.;Security;Buy;DE00TEST0013;1;55,37;-55,37;0,99;;EUR
2023-02-08;10:00:00;Executed;B2;Example Bank;Security;Buy;XS00TEST0031;1.150;0,4031;-463,565;0,99;;EUR
2023-01-17;10:00:00;Executed;B1;Example Bank;Security;Buy;XS00TEST0031;2.000;0,5017;-1.003,40;0,99;;EUR
2022-11-29;02:00:00;Executed;X1;Old Holding Co;Security;Corporate action;US00TEST0012;-4;503,77;-2.015,08;;;EUR
2022-11-29;02:00:00;Executed;X2;New Holding Co;Security;Corporate action;US00TEST0020;4;503,77;2.015,08;;;EUR
2022-10-11;10:00:00;Executed;B0;Old Holding Co;Security;Buy;US00TEST0012;4;481,13;-1.924,52;0,99;;EUR
""".trimIndent()

    @Test
    fun transfersConversionsExchangesAndThousandsBookCorrectly() {
        val h = ScalableImport(parseScalable(PATTERNS)).holdings.associateBy { it.isin }
        // "2.000" and "1.150" are thousands: 3150 bought, out and back in on the custody move, + 12.5 reinvested
        val bank = h.getValue("XS00TEST0031")
        assertEquals(3150 + 12.5, bank.quantity, 1e-9)
        // the transfer keeps the original cost (1003.40 + 0.99 + 463.565 + 0.99), not the transfer's market value
        assertEquals((1003.40 + 0.99 + 463.565 + 0.99 + 10.15375) / (3150 + 12.5), bank.avgCost!!, 1e-12)
        // bought, moved out and back, reinvested, converted into the other class (cost moves along), then sold: gone
        assertTrue("DE00TEST0013" !in h && "DE00TEST0021" !in h, "both classes are gone: ${h.keys}")
        // a new ISIN after a reorganisation: the old one is gone, the new one has the shares at the old cost
        assertTrue("US00TEST0012" !in h)
        assertEquals(4.0, h.getValue("US00TEST0020").quantity, 1e-12)
        assertEquals((1924.52 + 0.99) / 4, h.getValue("US00TEST0020").avgCost!!, 1e-12)
        assertEquals(listOf("B0", "B1", "B2", "B3", "R1", "R2", "S1"), ScalableImport(parseScalable(PATTERNS)).trades.map { it.reference }, "reinvestments are trades too")
    }

    @Test
    fun numbersFollowTheFilesLocale() {
        assertEquals(3150.0, scalableNumber("3.150", german = true))
        assertEquals(-1.54321, scalableNumber("-1,54321", german = true))
        assertEquals(3.15, scalableNumber("3.150", german = false))
        assertEquals(1890.5, scalableNumber("1,890.5", german = false))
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
        val importer = ImportState(store, market, portfolio, journal, http)
        importer.open(EXPORT)
        importer.resolve()
        assertEquals("SXR8.DE", importer.tickers["IE00B5BMR087"], "Xetra before London")
        assertEquals("", importer.tickers["IE00B1W57M07"], "nothing found: priced by ISIN unless the user types one")
        importer.tickers["IE00B1W57M07"] = "BIC.DE"
        importer.import()
        assertEquals("Imported 3 positions into Scalable Capital (1 without a ticker, priced by ISIN), with 1 dividend received, and added 6 of the 6 trades to the Journal.", importer.done)
        assertEquals(listOf(56.78), portfolio.distributions.map { it.net }, "the FTSE 100 distribution, kept for the Dividends tab (#270)")
        assertEquals(listOf("BIC.DE", "SXR8.DE", "US0000000001"), parseHoldings(portfolio.holdingsText(ManualBroker.Scalable)!!).map { it.symbol }.sorted())
        assertEquals(6, journal.journal.fills.size, "trades without a ticker are kept under their ISIN")

        // again: the remembered tickers are used without searching, and no trade is added twice
        market.searched.clear()
        importer.open(EXPORT)
        importer.resolve()
        assertEquals(listOf("US0000000001"), market.searched, "remembered tickers aren't searched again; the one without a ticker is")
        importer.import()
        assertEquals("Imported 3 positions into Scalable Capital (1 without a ticker, priced by ISIN), with 1 dividend received, and added 0 of the 6 trades to the Journal (6 already there).", importer.done)
        assertEquals(1, portfolio.distributions.size, "a second import replaces the dividends, not doubles them")
        assertTrue("LU0000000002" in portfolio.shareChanges.map { it.isin }, "the sold Old Fund stays in the history's timeline")
        assertEquals(0.0, sharesOn(portfolio.shareChanges, "LU0000000002", Day(2024, 1, 1)), "bought and sold by then")
        assertEquals(6, journal.journal.fills.size)
        val sell = journal.journal.fills.single { it.orderId == "SCALSELL1" }
        assertEquals(Triple("SXR8.DE", 2.0, 520.0), Triple(sell.symbol, sell.amount, sell.price))
        assertEquals(0.99, sell.fee, 1e-12)
    }

    @Test
    fun aRebuiltExportFromASyncLeavesTheHoldingsThatAreHere() = runTest {
        val lines = EXPORT.lines()
        val rebuilt = (listOf(lines.first() + ";rebuilt") + lines.drop(1).map { "$it;1" }).joinToString("\n", postfix = "\n")
        val own = "symbol;quantity;avg_cost\nSXR8.DE;3;470\n"
        suspend fun synced(holdings: String?, text: String): PortfolioState {
            val store = MapStore()
            val market = Market()
            val journal = JournalState(Journal(store))
            val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
            val portfolio = PortfolioState(market, store, BrokerKeys(store, store), http, journal.journal) { 0L }
            holdings?.let { portfolio.importHoldings(ManualBroker.Scalable, it) }
            assertNull(importSynced(ImportState(store, market, portfolio, journal, http), "scalable", "transactions", text))
            assertTrue(portfolio.ledger.isNotEmpty() && portfolio.distributions.isNotEmpty(), "the history is imported")
            return portfolio
        }
        assertEquals(own, synced(own, rebuilt).holdingsText(ManualBroker.Scalable))
        assertEquals(3, parseHoldings(synced(null, rebuilt).holdingsText(ManualBroker.Scalable)!!).size, "none here: the file's")
        assertEquals(3, parseHoldings(synced(own, EXPORT).holdingsText(ManualBroker.Scalable)!!).size, "a real export replaces them")
    }

    @Test
    fun aHoldingsFileGoesToTheChosenBroker() = runTest {
        val store = MapStore()
        val market = Market()
        val journal = JournalState(Journal(store))
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val portfolio = PortfolioState(market, store, BrokerKeys(store, store), http, journal.journal) { 0L }
        val importer = ImportState(store, market, portfolio, journal, http)
        importer.open("symbol;quantity\nAAPL;3\n", ManualBroker.TradeRepublic)
        assertEquals(CsvKind.Holdings, importer.kind)
        importer.import()
        assertEquals("Imported the holdings into Trade Republic.", importer.done)
        assertEquals("symbol;quantity\nAAPL;3\n", portfolio.holdingsText(ManualBroker.TradeRepublic))
    }

    @Test
    fun aTradesFileIsReadOldestFirstWithSalesNegative() {
        val text = "\uFEFFdate;symbol;quantity;price\n2024-06-01;ACME;-15;31.5\n;;;\n2024-01-05;ACME;10;30\n2024-03-01;ACME;5;29\n"
        assertEquals(CsvKind.Trades, detectCsv(text).first, "a date column makes it trades, not holdings")
        assertEquals(
            listOf(Triple(Day(2024, 1, 5), "ACME", 10.0), Triple(Day(2024, 3, 1), "ACME", 5.0), Triple(Day(2024, 6, 1), "ACME", -15.0)),
            parseTrades(text).map { Triple(it.day, it.isin, it.shares) },
        )
        val bad = runCatching { parseTrades("date,symbol,quantity\n2024-01-05,ACME,10\n10.01.2024,ACME,5\n") }.exceptionOrNull()
        assertEquals("Line 3: the date '10.01.2024' isn't a date like 2024-01-10.", bad?.message)
        assertTrue(runCatching { parseTrades("date,symbol,quantity\n2024-01-05,ACME,ten\n") }.exceptionOrNull()?.message!!.startsWith("Line 2: the quantity 'ten'"))
    }

    @Test
    fun aTradesFileDatesTheHistoryOfTheChosenBroker() = runTest {
        val store = MapStore()
        val market = Market()
        val journal = JournalState(Journal(store))
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val portfolio = PortfolioState(market, store, BrokerKeys(store, store), http, journal.journal) { 0L }
        val importer = ImportState(store, market, portfolio, journal, http)
        importer.open("date,symbol,quantity\n2023-01-05,OLD,3\n2023-09-01,OLD,-3\n2024-01-05,ACME,10\n", ManualBroker.TradeRepublic)
        assertEquals(CsvKind.Trades, importer.kind)
        importer.import()
        assertEquals("Imported 3 trades of 2 securities into Trade Republic's dividend history.", importer.done)
        assertEquals(listOf("OLD", "OLD", "ACME"), portfolio.historyChanges.map { it.isin })
        assertEquals(mapOf("ACME" to "ACME", "OLD" to "OLD"), portfolio.tickersOf(listOf("ACME", "OLD")), "a symbol is its own ticker")
        assertEquals(null, portfolio.holdingsText(ManualBroker.TradeRepublic), "holdings stay as they are")

        // a second file replaces the first; it survives a restart
        importer.open("date,symbol,quantity\n2024-02-01,ACME,4\n", ManualBroker.TradeRepublic)
        importer.import()
        val again = PortfolioState(market, store, BrokerKeys(store, store), http, journal.journal) { 0L }
        assertEquals(listOf(4.0), again.historyChanges.map { it.shares })
    }
}
