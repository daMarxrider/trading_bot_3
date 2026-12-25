// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.wallets

import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.OrderBook
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A token whose balance could not be read is never silently missing (#404, tests/test_wallets_unread.py). */
class WalletUnreadTest {
    private val wbtc = "0x2260fac5e5542a773aa44fbcfedf7c193bc2c599"
    private val usdc = "0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48"
    private val vettedList = mapOf(
        "tokens" to listOf(
            mapOf("chainId" to 1, "address" to wbtc, "symbol" to "WBTC", "decimals" to 8),
            mapOf("chainId" to 1, "address" to usdc, "symbol" to "USDC", "decimals" to 6),
        ),
    )

    private fun token(contract: String, symbol: String, decimals: Any?, value: Any?) =
        mapOf("token" to mapOf("address_hash" to contract, "symbol" to symbol, "decimals" to decimals, "type" to "ERC-20"), "value" to value)

    /** The two `balanceOf` answers (WBTC, USDC) as Multicall3 encodes them; null is a failed call. */
    private fun results(vararg values: Long?): String {
        fun w(v: Long) = v.toString(16).padStart(64, '0')
        val items = values.map { if (it != null) w(1) + w(64) + w(32) + w(it) else w(0) + w(64) + w(0) }
        var at = values.size * 32L
        val offsets = items.map { item -> at.also { at += item.length / 2 } }
        return "0x" + w(32) + w(values.size.toLong()) + offsets.joinToString("") { w(it) } + items.joinToString("")
    }

    /** Every explorer of Ethereum behind one fake; [broken] maps a service to the answer (or [StatusError]) it gives instead. */
    private inner class World {
        val asked: List<String> get() = fake.hits.map { it.part(0) }
        val broken = HashMap<String, Any>()
        var tokens: Any = listOf(token(wbtc, "WBTC", "8", "150000000"))
        var call: Any? = results(150_000_000, 0)
        private val mem = MapStore()
        private val fake = FakeExplorer { hit ->
            val service = hit.part(0)
            broken[service]?.let { if (it is StatusError) throw it else return@FakeExplorer it }
            when (service) {
                "blockscout" -> if (hit.path.endsWith("/token-balances")) tokens else mapOf("coin_balance" to "1000000000000000000")
                "routescan" -> mapOf("status" to "1", "message" to "OK", "result" to "1000000000000000000")
                "rpc" -> mapOf("jsonrpc" to "2.0", "id" to 1, "result" to if (hit.body.at("method").text() == "eth_call") call else "0xde0b6b3a7640000")
                else -> vettedList
            }
        }
        private val transport = Transport(fake.http, VirtualTime().pacing(retries = 0))
        val store = WalletStore(mem, mem).also { it.addWallet(Chain.ETH, USER_ETH, "main", emptyList()) }
        private val urls = mapOf("eth-blockscout" to "$BASE_URL/blockscout", "routescan" to "$BASE_URL/routescan", "eth-rpc" to "$BASE_URL/rpc")
        val service = WalletService(store, Runner(transport), TokenLists(transport, mem, mapOf("uniswap" to "$BASE_URL/list")) { 1000 }, urls, clock = { NOW })

        /** The state behind the Wallets tab, with the vetted list already in its cache. */
        suspend fun state(market: MarketData = FlatMarket): WalletsState {
            read()
            return WalletsState(market, mem, mem, fake.http, now = { 1_000_000 }, endpoints = urls, pacing = VirtualTime().pacing(retries = 0))
        }

        suspend fun read() = service.balances(Chain.ETH).single()
    }

    private fun amounts(b: WalletBalance) = b.shown.associate { it.symbol to it.amount }

    @Test
    fun tokensAreFoundWhenBlockscoutFails() = runTest {
        val all = mapOf("ETH" to 1.0, "WBTC" to 1.5)
        assertEquals(all, amounts(World().read()))
        for (failure in listOf(StatusError(403), StatusError(429), StatusError(500), "<html>a text answer</html>", mapOf("message" to "not the usual shape"))) {
            val w = World()
            w.broken["blockscout"] = failure
            assertEquals(all, amounts(w.read()), "$failure")
        }
    }

    @Test
    fun theReasonIsReportedWhenNoExplorerCanReadTheTokens() = runTest {
        val w = World()
        w.broken["blockscout"] = StatusError(403)
        w.broken["rpc"] = StatusError(502)
        w.store.setKey("etherscan", "k") // it has no token balances: not the reason to show
        assertTrue("HTTP 502" in assertFailsWith<TransportException> { w.read() }.message!!)
    }

    @Test
    fun aFailedTokenCallIsReportedAsNotRead() = runTest {
        val w = World()
        w.broken["blockscout"] = StatusError(403)
        assertNull(w.read().note, "USDC is not held, which is not a failure")
        w.call = results(null, 5_000_000)
        val got = w.read()
        assertEquals(mapOf("ETH" to 1.0, "USDC" to 5.0), amounts(got))
        assertEquals(listOf("WBTC"), got.unread)
        assertEquals("Ethereum: could not read WBTC of main", got.note)
    }

    @Test
    fun aHealthyScanReportsNothingAndAsksNoFallback() = runTest {
        val w = World()
        val got = w.read()
        assertEquals(emptyList(), got.unread)
        assertNull(got.note)
        assertTrue(w.asked.none { it == "rpc" || it == "routescan" }, "${w.asked}")
    }

    @Test
    fun aRealZeroBalanceIsNotReportedAsUnread() = runTest {
        val w = World()
        w.tokens = listOf(token(wbtc, "WBTC", "8", "0"))
        assertNull(w.read().note, "zero from Blockscout")
        w.broken["blockscout"] = StatusError(403)
        w.call = results(0, 0)
        val got = w.read()
        assertNull(got.note, "zero from the RPC node")
        assertEquals(mapOf("ETH" to 1.0), amounts(got))
    }

    @Test
    fun anUnvettedTokenWithoutAValueIsNotReported() = runTest {
        val w = World()
        w.tokens = listOf(token("0x1111111111111111111111111111111111111111", "FREE", "18", null))
        val got = w.read()
        assertEquals(emptyList(), got.unread)
        assertTrue(got.hidden.isEmpty())
    }

    @Test
    fun aFailedHistoryNamesTheFailureAndNotTheMissingNodeRealKey() = runTest {
        val w = World()
        w.broken["blockscout"] = StatusError(403)
        w.broken["routescan"] = StatusError(502)
        assertTrue("HTTP 502" in assertFailsWith<TransportException> { w.service.history(Chain.ETH) }.message!!)
    }

    @Test
    fun theWalletsTabNotesAnUnreadToken() = runTest {
        val w = World()
        val state = w.state()
        w.tokens = listOf(token(wbtc, "WBTC", "8", null))
        state.refresh()
        assertEquals(listOf("Ethereum: could not read WBTC of main"), state.notes)
        assertEquals(listOf("ETH"), state.positions.map { it.symbol })
    }

    @Test
    fun theWalletsTabNotesNothingAfterAHealthyScan() = runTest {
        val state = World().state()
        state.refresh()
        assertEquals(emptyList(), state.notes)
        assertEquals(setOf("ETH", "WBTC"), state.positions.map { it.symbol }.toSet())
    }

    @Test
    fun aTokenChunkWithoutAnAnswerIsAnError() = runTest {
        for (answer in listOf<Any?>("0x", null)) {
            val w = World()
            w.broken["blockscout"] = StatusError(403)
            w.call = answer
            assertFailsWith<UnavailableException>("$answer") { w.read() }
        }
    }

    @Test
    fun blockscoutRowsWithoutAValueOrDecimalsAreNotDropped() = runTest {
        val w = World()
        w.tokens = listOf(token(wbtc, "WBTC", "8", null), token(usdc, "USDC", null, "5000000"))
        val got = w.read()
        assertEquals(listOf("WBTC"), got.unread)
        assertEquals(mapOf("ETH" to 1.0, "USDC" to 5.0), amounts(got), "the decimals come from the vetted list")
    }

    @Test
    fun aMissingOrEmptyTokenListIsAnErrorAndIsNotCached() = runTest {
        for (answer in listOf(StatusError(503), mapOf("tokens" to emptyList<Any>()), "<html></html>")) {
            val w = World()
            w.broken["list"] = answer
            assertFailsWith<TransportException>("$answer") { w.read() }
            w.broken.remove("list")
            assertTrue("WBTC" in amounts(w.read()))
        }
    }

    @Test
    fun aCoinWithoutAPriceIsNamedAsLeftOutOfTheTotal() = runTest {
        val s = World().state(NoPrices)
        s.refresh()
        assertEquals(listOf("No price for ETH: left out of the total."), s.notes)
        assertEquals(0.0, s.total)
    }

    @Test
    fun nothingIsSaidWhenEveryCoinHasAPrice() = runTest {
        val s = World().state()
        s.refresh()
        assertEquals(emptyList(), s.notes)
        assertTrue(s.total > 0)
    }
}

/** Every pair costs 1. */
private object FlatMarket : MarketData {
    override suspend fun candles(symbol: String, timeframe: Timeframe) = listOf(Candle(0, 1.0, 1.0, 1.0, 1.0, 1.0))
    override suspend fun quotes(symbols: List<String>): Map<String, Quote> = emptyMap()
    override suspend fun orderBook(symbol: String, levels: Int): OrderBook = error("not used")
    override suspend fun search(query: String): List<SymbolInfo> = emptyList()
}

/** No coin has a price. */
private object NoPrices : MarketData by FlatMarket {
    override suspend fun candles(symbol: String, timeframe: Timeframe): List<Candle> = emptyList()
    override suspend fun history(symbol: String, timeframe: Timeframe, bars: Int): List<Candle> = emptyList()
}
