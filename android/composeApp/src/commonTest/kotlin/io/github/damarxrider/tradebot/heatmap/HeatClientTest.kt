// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.heatmap

import io.github.damarxrider.tradebot.data.MarketDataException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Where the Heat map's figures come from and how they are kept (#452), offline. */
class HeatClientTest {
    private val web = FakeSources()
    private val client = web.client
    private suspend fun world() = client.load(HeatKind.Stocks, "world")
    private fun Heat.symbols() = tiles.map { it.symbol }

    private val apple = Firm("AAPL", "technology", 5e12, board = "apple", usual = 5e7)
    private val sap = Firm("SAP.DE", "technology", 4e11, "GER", "EUR")
    private val shell = Firm("SHEL.L", "energy", 2e11, "LSE", "GBp", price = 4000.0)

    @Test
    fun theWorldTakesOneQuestionForEachSector() = runTest {
        web.firms = listOf(apple, sap, shell)
        val heat = world()
        assertEquals(listOf("AAPL", "SAP.DE", "SHEL.L"), heat.symbols())
        assertEquals(listOf("us" to 5e12, "de" to 2e11, "gb" to 1e11), heat.tiles.map { it.country to it.cap }) // half a dollar each
        assertEquals("", heat.note)
        assertEquals(SECTORS.size, web.questions("finance/screener").size)
        assertEquals(SECTORS.size + 1 + 2, web.asked.size) // and the exchange rates, a cookie and a crumb
    }

    @Test
    fun theLimitIsInEachCurrencyAndCompaniesWithoutAValueAreNamed() = runTest {
        web.firms = listOf(apple)
        world()
        val question = web.questions("\"Technology\"").single()
        assertTrue("[\"intradaymarketcap\",75000000000]" in question && "[\"intradaymarketcap\",150000000000]" in question, question)
        assertTrue("[\"ticker\",\"TCS.NS\"]" in question)
    }

    @Test
    fun moreThanOnePageIsAskedForTheRest() = runTest {
        web.firms = (0 until 300).map { Firm("T$it", "technology", 1e12 - it) }
        assertEquals(PER_SECTOR, world().tiles.size)
        assertEquals(listOf(true, false), web.questions("\"Technology\"").map { "\"offset\":0" in it })
    }

    @Test
    fun aCompanyCountsOnceWhereItIsAtHome() = runTest {
        web.firms = listOf(apple, Firm("APC.DE", "technology", 4e12, "GER", "EUR", "apple", usual = 2e4), Firm("TSM", "technology", 2e12, "NYQ", board = "tsmc", usual = 1e7),
            Firm("2330.TW", "technology", 4e12, "TAI", "TWD", "tsmc", usual = 5e6))
        assertEquals(listOf("AAPL", "2330.TW"), world().symbols())
        assertEquals(listOf("AAPL"), client.load(HeatKind.Stocks, "country:us").symbols()) // Taiwan's shares in New York are no American company
    }

    @Test
    fun aForeignLineAloneIsKnownToBeForeign() = runTest {
        val board = KNOWN_HOMES.entries.first { it.value == "us" }.key
        web.firms = listOf(sap, Firm("XYZ.DE", "technology", 3e11, "GER", "EUR", board))
        assertEquals(listOf("SAP.DE"), world().symbols())
        assertEquals(listOf("SAP.DE"), client.load(HeatKind.Stocks, "country:de").symbols())
    }

    @Test
    fun aMissingValueComesFromTheNumberOfSharesOnceAWeek() = runTest {
        web.firms = listOf(Firm("TCS.NS", "technology", null, "NSI", "INR"), apple)
        web.shares = mapOf("TCS.NS" to 4e9)
        assertEquals(2e11, world().tiles.single { it.symbol == "TCS.NS" }.cap) // 4 billion at 100 rupees
        world()
        assertEquals(1, web.questions("timeseries").size)
        web.clock += 8 * 86_400_000L
        world()
        assertEquals(2, web.questions("timeseries").size)
    }

    @Test
    fun anIndexAsksForItsMembersOnlyAndSaysHowManyThePhoneKnows() = runTest {
        web.firms = listOf(apple, Firm("OTHER", "technology", 9e11))
        val heat = client.load(HeatKind.Stocks, "index:sp500")
        assertEquals(listOf("AAPL"), heat.symbols())
        assertTrue("The phone knows only" in heat.note && "Without figures: MSFT" in heat.note, heat.note)
    }

    @Test
    fun oneFailedAnswerIsAskedForAgain() = runTest {
        web.firms = listOf(apple)
        web.once = setOf("\"Technology\"")
        assertEquals("" to listOf("AAPL"), world().let { it.note to it.symbols() })
    }

    @Test
    fun aSectorThatDoesNotAnswerIsNamedAndKeepsItsOlderFigures() = runTest {
        web.firms = listOf(apple, shell)
        world()
        web.broken = setOf("\"Energy\"")
        val heat = world()
        assertEquals(listOf("AAPL", "SHEL.L"), heat.symbols())
        assertTrue("did not answer for Energy: those figures are older" in heat.note, heat.note)
    }

    @Test
    fun withoutExchangeRatesTheOlderOnesCount() = runTest {
        web.firms = listOf(apple, sap)
        web.broken = setOf("spark")
        val first = world()
        assertEquals(listOf("AAPL"), first.symbols())
        assertTrue("no exchange rate" in first.note)
        web.broken = emptySet()
        world()
        web.broken = setOf("spark")
        val later = world()
        assertEquals(listOf("AAPL", "SAP.DE"), later.symbols())
        assertTrue("older exchange rate" in later.note)
    }

    @Test
    fun offlineItThrowsAndTheKeptMapStays() = runTest {
        web.firms = listOf(apple, shell)
        val before = world()
        web.broken = setOf("finance")
        assertFailsWith<MarketDataException> { world() }
        assertEquals(before, client.kept(HeatKind.Stocks, "world"))
        assertNull(client.kept(HeatKind.Stocks, "country:de"))
    }

    @Test
    fun aRefusedSessionIsAskedForOnceNotByEverySector() = runTest {
        web.firms = listOf(apple)
        web.broken = setOf("getcrumb")
        assertFailsWith<MarketDataException> { world() }
        assertEquals(1, web.questions("getcrumb").size)
        web.broken = emptySet()
        web.clock += 5_000
        assertEquals(listOf("AAPL"), world().symbols())
    }

    @Test
    fun partsAreWholeSectors() = runTest {
        web.firms = listOf(apple, sap, shell)
        val parts = mutableListOf<Heat>()
        val heat = client.load(HeatKind.Stocks, "world", parts::add)
        assertTrue(parts.isNotEmpty() && parts.size < SECTORS.size)
        for (p in parts) assertEquals(heat.tiles.filter { it.group in p.tiles.map { t -> t.group } }, p.tiles)
    }

    @Test
    fun anUnreadableKeptMapIsNone() = runTest {
        for (text in listOf("", "[]", "{}", "not json", """{"v":2,"t":1,"note":"","caption":"","tiles":[]}""", """{"v":1,"t":1,"note":"","caption":"","tiles":[["A"]]}""")) {
            web.store.put(HeatClient.key(HeatKind.Coins, "world"), text)
            assertNull(client.kept(HeatKind.Coins, "world"), text)
        }
    }

    @Test
    fun etfsComeByKindWithoutLeveragedOnes() = runTest {
        web.funds = mapOf("Large Blend" to listOf("VTI" to 1.7e12), "Ultrashort Bond" to listOf("SGOV" to 9e10), "Trading--Leveraged Equity" to listOf("TQQQ" to 3e10), "A new one" to listOf("JEPI" to 4e10))
        assertEquals(listOf("VTI" to "stocks", "SGOV" to "bonds", "JEPI" to ""), client.load(HeatKind.Etfs, "world").tiles.map { it.symbol to it.group })
        web.broken = setOf("Ultrashort Bond")
        val heat = client.load(HeatKind.Etfs, "world")
        assertEquals("bonds", heat.tiles.single { it.symbol == "SGOV" }.group)
        assertTrue("Bonds" in heat.note && "older" in heat.note)
    }

    private fun coin(id: String, ticker: String, cap: Double, price: Double = 10.0) =
        """{"id":"$id","symbol":"$ticker","name":"${id.replaceFirstChar(Char::uppercase)}","market_cap":$cap,"current_price":$price,"total_volume":1000000,"price_change_percentage_24h_in_currency":5,"price_change_percentage_7d_in_currency":-5,"price_change_percentage_1y_in_currency":null}"""

    private fun someCoins() {
        web.coins = listOf(coin("bitcoin", "btc", 1e12), coin("tether", "usdt", 1e11, 1.0), coin("leo", "leo", 7e9), coin("monero", "xmr", 6e9, 400.0), coin("new-dollar", "nusd", 5e9, 1.0),
            coin("dog-two", "btc", 1e9), coin("nowhere", "nwh", 1e8))
        web.stable = listOf("new-dollar")
        web.traded = mapOf("BTCUSDT" to 10.1, "XMRUSDT" to 118.0)
        web.yahooCoins = mapOf("LEO-USD" to 10.0, "XMR-USD" to 401.0, "NWH-USD" to 0.0001)
    }

    @Test
    fun coinsAreThoseWithAChartAndNotStable() = runTest {
        someCoins()
        val heat = client.load(HeatKind.Coins, "world")
        // Monero left Binance: its last price there is an old one. NWH is another coin's ticker on Yahoo
        assertEquals(listOf("BTC/USDT" to "BTC", "LEO-USD" to "LEO", "XMR-USD" to "XMR"), heat.tiles.map { it.symbol to it.label })
        assertEquals(mapOf("1d" to 0.05, "1w" to -0.05, "1m" to null, "1y" to null), heat.tiles.first().figures)
        assertEquals("", heat.note)
        client.load(HeatKind.Coins, "world")
        assertEquals(2, web.questions("category=").size) // the lists are kept for a week
    }

    @Test
    fun coinsWithoutTheListsOrAnExchangeSaySo() = runTest {
        someCoins()
        web.broken = setOf("category=", "binance")
        val heat = client.load(HeatKind.Coins, "world")
        assertTrue("stablecoins" in heat.note && "Binance" in heat.note, heat.note)
        assertEquals(1, web.questions("category=").size) // no further after a refusal
    }

    @Test
    fun aPeriodTakesTheShortestHistoryAndIsKeptForTheDay() = runTest {
        val symbols = (1..25).map { "S$it" } + "UNKNOWN"
        val week = client.changes(symbols, "1w")
        assertEquals(mapOf("1w" to 1.0), week["S1"])
        assertNull(week["UNKNOWN"])
        assertEquals(listOf(true, true), web.asked.map { "range=1mo" in it })
        client.changes(symbols - "UNKNOWN", "1w")
        assertEquals(2, web.asked.size)
        val month = client.changes(listOf("S1"), "1m")
        assertEquals(1.0 to 3.0, assertNotNull(month["S1"]).let { it["1w"] to it["1m"] })
        web.clock += 86_400_000L
        client.changes(listOf("S1"), "1w")
        assertEquals(4, web.asked.size)
    }

    @Test
    fun periodsThatCanNotBeLoadedThrowOnlyWhenThereAreNone() = runTest {
        web.broken = setOf("S21")
        assertEquals(20, client.changes((1..25).map { "S$it" }, "1w").size)
        web.broken = setOf("spark")
        assertFailsWith<MarketDataException> { client.changes(listOf("X"), "1w") }
    }
}
