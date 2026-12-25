// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import androidx.compose.runtime.snapshots.Snapshot
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.SecretStore
import io.github.damarxrider.tradebot.brokers.BrokerKeys
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.OrderBook
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.indicators.readTestResource
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A whole made-up account (scripts/fake_scalable_export.py), checked against the generator's own books; desktop tests/test_ledger.py. */
class FullAccountTest {
    private val text = readTestResource("account/full_account.csv")
    private val books = Json.parseToJsonElement(readTestResource("account/full_account.json")).jsonObject
    private fun number(key: String) = books.getValue(key).jsonPrimitive.double
    private fun count(key: String) = books.getValue(key).jsonPrimitive.int
    private val holdings = books.getValue("holdings").jsonObject.mapValues { (_, h) ->
        h.jsonObject.getValue("quantity").jsonPrimitive.double to h.jsonObject.getValue("avg_cost").jsonPrimitive.double
    }

    private fun near(expected: Double, actual: Double?, what: String) =
        assertTrue(actual != null && abs(expected - actual) < 1e-5, "$what: expected $expected, was $actual")

    private class MapStore : KeyValueStore, SecretStore {
        private val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun remove(key: String) { map.remove(key) }
        override fun keys(): Set<String> = map.keys.toSet()
    }

    private class Market : MarketData {
        override suspend fun candles(symbol: String, timeframe: Timeframe) = emptyList<Candle>()
        override suspend fun quotes(symbols: List<String>) = symbols.associateWith { Quote(it, 100.0, 0.0) }
        override suspend fun orderBook(symbol: String, levels: Int) = OrderBook(symbol, emptyList(), emptyList())
        override suspend fun search(query: String): List<SymbolInfo> = emptyList()
    }

    @Test
    fun theHoldingsAndTheirCostsAreTheSimulatedOnes() {
        val held = ScalableImport(parseScalable(text)).holdings.associateBy { it.isin }
        assertEquals(holdings.keys, held.keys)
        for ((isin, expected) in holdings) {
            near(expected.first, held.getValue(isin).quantity, "$isin quantity")
            near(expected.second, held.getValue(isin).avgCost, "$isin cost")
        }
    }

    @Test
    fun theGainsDividendsAndCashAreTheSimulatedOnes() {
        val rows = parseScalable(text)
        val sales = ScalableImport(rows).realisations
        assertEquals(count("sales"), sales.size)
        near(number("realised"), sales.sumOf { it.proceeds - it.cost }, "realised")
        assertEquals(count("distributions"), distributions(rows).size)
        near(number("received"), distributions(rows).sumOf { it.net }, "received")
        near(number("cash"), ledgerEvents(rows).sumOf { it.cash }, "cash")
    }

    @Test
    fun cancelledOrdersAreCountedAndChangeNothing() {
        val all = ScalableImport(parseScalable(text))
        assertEquals(count("rows") to count("not_executed"), all.rows.size to all.notExecuted)
        assertEquals(ScalableImport(all.executed).holdings, all.holdings)
        assertEquals(emptyList(), all.unknown)
    }

    @Test
    fun aMissingSaleIsNoticed() {
        val lines = text.lines()
        val without = lines.filterNot { ";Sell;" in it && "Coca-Cola" in it }
        assertEquals(lines.size - 1, without.size)
        val realised = ScalableImport(parseScalable(without.joinToString("\n"))).realisations.sumOf { it.proceeds - it.cost }
        assertTrue(abs(realised - number("realised")) > 1)
    }

    private class Phone {
        val store = MapStore()
        val journal = JournalState(Journal(store))
        val http = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val portfolio = PortfolioState(Market(), store, BrokerKeys(store, store), http, journal.journal) { 0L }
        val importer = ImportState(store, Market(), portfolio, journal, http)
    }

    /** Runs [act] on an import screen with the shared file open; whether the file still has to be kept, before and after. */
    private suspend fun TestScope.keptWhile(act: suspend (ImportState) -> Unit): Pair<Boolean, Boolean> {
        val importer = Phone().importer
        val waiting = launch { importer.openShared(text) }
        suspend fun kept(): Boolean { Snapshot.sendApplyNotifications(); testScheduler.advanceUntilIdle(); return waiting.isActive }
        val before = kept()
        act(importer)
        return (before to kept()).also { waiting.cancel() }
    }

    @Test
    fun aSharedFileIsKeptWhileItsImportIsOpen() = runTest {
        assertEquals(true to true, keptWhile { it.resolve() })
    }

    @Test
    fun aSharedFileIsLetGoWhenTheImportIsClosed() = runTest {
        assertEquals(true to false, keptWhile { it.close() })
    }

    @Test
    fun aSharedFileIsLetGoWhenItIsImported() = runTest {
        assertEquals(true to false, keptWhile { it.resolve(); it.import() })
    }

    @Test
    fun importingTheFileTwiceKeepsOneCopyOfEverything() = runTest {
        val phone = Phone()
        val (journal, portfolio, importer) = Triple(phone.journal, phone.portfolio, phone.importer)
        suspend fun import(): Triple<Int, Int, Int> {
            importer.open(text)
            importer.resolve()
            importer.import()
            return Triple(parseHoldings(portfolio.holdingsText(ManualBroker.Scalable)!!).size, portfolio.distributions.size, journal.journal.fills.size)
        }
        val trades = ScalableImport(parseScalable(text)).trades.size
        assertEquals(Triple(holdings.size, count("distributions"), trades), import())
        assertEquals(Triple(holdings.size, count("distributions"), trades), import())
    }
}
