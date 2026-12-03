// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.wallets

import io.github.damarxrider.tradebot.account.Fill
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The token reputation filter, the cache of the lists and the history as fills (tests/test_wallets_tokens.py). */
class WalletTokensTest {
    private val usdc = "0xA0b86991c6218b36c1d19d4a2e9Eb0cE3606eB48"
    private val spam = "0x1111111111111111111111111111111111111111"
    private val uniswap = mapOf(
        "tokens" to listOf(
            mapOf("chainId" to 1, "address" to usdc, "symbol" to "USDC", "decimals" to 6, "name" to "USD Coin"),
            mapOf("chainId" to 56, "address" to "0x55d398326f99059fF775485246999027B3197955", "symbol" to "USDT", "decimals" to 18),
            mapOf("chainId" to 999999, "address" to "0x3333333333333333333333333333333333333333", "symbol" to "ELSE", "decimals" to 18),
        ),
    )
    private val tron = mapOf("tokens" to listOf(mapOf("address" to USER_TRX, "symbol" to "USDT", "decimals" to 6, "name" to "Tether")))
    private val urls = mapOf("uniswap" to "$BASE_URL/uniswap", "coingecko-tron" to "$BASE_URL/tron", "minswap" to "$BASE_URL/{unit}.yaml")

    private class Env(val fake: FakeExplorer, val down: BooleanArray, val now: LongArray, val mem: MapStore)

    private fun env(): Env {
        val down = booleanArrayOf(false)
        val fake = FakeExplorer { hit ->
            if (down[0]) throw StatusError(500)
            when {
                hit.path.endsWith(".yaml") -> if ("verified" in hit.path) "ticker: MIN\nname: Minswap\ndecimals: 6\nverified: true\n" else throw StatusError(404)
                hit.path == "/uniswap" -> uniswap
                else -> tron
            }
        }
        return Env(fake, down, longArrayOf(1000), MapStore())
    }

    private fun Env.lists(cache: MapStore = mem) = TokenLists(Transport(fake.http, VirtualTime().pacing(retries = 0)), cache, urls) { now[0] }

    @Test
    fun onlyVettedTokensAreShownAndTheRestIsHidden() = runTest {
        val held = listOf(Holding("ETH", 1e18, 18), Holding("usdc", 5_000_000.0, 6, usdc.lowercase()), Holding("FREE", 1.0, 18, spam))
        val (shown, hidden) = splitHoldings(Chain.ETH, held, env().lists())
        assertEquals(listOf("ETH", "USDC"), shown.map { it.symbol }, "the list's symbol wins")
        assertEquals(listOf("FREE"), hidden.map { it.symbol })
    }

    @Test
    fun aListIsPerChainAndDecimalsComeFromItWhereTheExplorerHasNone() = runTest {
        val l = env().lists()
        assertEquals(setOf(usdc.lowercase()), l.vetted(Chain.ETH).keys)
        assertEquals(listOf("USDT"), l.rpcTokens(Chain.BSC).map { it.second })
        val (shown, _) = splitHoldings(Chain.TRX, listOf(Holding(USER_TRX, 2_500_000.0, null, USER_TRX)), l)
        assertEquals("USDT" to 2.5, shown[0].symbol to shown[0].amount, "base58 case is kept")
    }

    @Test
    fun cardanoAssetsNeedAVerifiedMinswapEntry() = runTest {
        val (shown, hidden) = splitHoldings(Chain.ADA, listOf(Holding("a", 7.0, 0, "verified00"), Holding("b", 1.0, 0, "unknownpolicy")), env().lists())
        assertEquals(listOf("MIN" to 0), shown.map { it.symbol to it.decimals })
        assertEquals(listOf("unknownpolicy"), hidden.map { it.contract })
    }

    @Test
    fun aListIsCachedForADayAndAStaleOneBeatsNone() = runTest {
        val e = env()
        e.lists().vetted(Chain.ETH)
        e.lists().vetted(Chain.ETH)
        assertEquals(1, e.fake.hits.size, "read from the cache")
        assertTrue(e.mem.map.keys.any { it.startsWith("wallets.tokens.") }, "kept on the device, in the app's own store")
        assertTrue("ELSE" !in e.mem.map.getValue("wallets.tokens.uniswap"), "rows of other chains are not kept")
        e.now[0] += 25 * 3600
        e.down[0] = true
        assertTrue(usdc.lowercase() in e.lists().vetted(Chain.ETH), "refresh failed, the old list is used")
        assertFailsWith<TransportException> { e.lists(MapStore()).vetted(Chain.ETH) }
    }

    @Test
    fun tokensWithoutAMarketPriceCountAsUnlisted() = runTest {
        val e = env()
        val mem = MapStore()
        val svc = WalletService(WalletStore(mem, mem), Runner(Transport(e.fake.http, VirtualTime().pacing())), e.lists(), clock = { NOW })
        val bal = WalletBalance(Chain.ETH, USER_ETH, "main", listOf(Holding("ETH", 2e18, 18), Holding("USDC", 5_000_000.0, 6, usdc)), listOf(Holding("FREE", 1.0, 18, spam)))
        val prices = mapOf("ETH" to 2000.0)
        assertEquals(listOf("ETH" to 4000.0), svc.positions(listOf(bal), { prices[it] }).map { it.symbol to it.value })
        val all = svc.positions(listOf(bal), { prices[it] }, showHidden = true)
        assertEquals(listOf(Triple("ETH", true, 4000.0), Triple("USDC", false, null), Triple("FREE", false, null)), all.map { Triple(it.symbol, it.listed, it.value) })
    }

    @Test
    fun rollupsArePricedAsEthAndPolygonAsPol() {
        assertEquals(listOf("ETH", "ETH", "ETH", "POL", "BNB"), listOf(Chain.ARB, Chain.BASE, Chain.OP, Chain.POL, Chain.BSC).map { it.priceSymbol })
    }

    @Test
    fun historyBecomesCashLikeFillsEndingOnTodaysBalance() {
        val day = 86400L
        val moves = listOf(Transfer(10 * day, "BTC", 0.5), Transfer(20 * day, "BTC", -0.2), Transfer(30 * day, "SPAM", 9.0))
        val fills = walletFills(moves, mapOf("BTC" to 0.6)) { _, t -> 100.0 + t / day }
        assertEquals(listOf("buy", "buy", "sell"), fills.map { it.side })
        assertEquals(List(3) { "wallet:BTC" }, fills.map { it.symbol })
        assertEquals(listOf(0.3, 0.5, 0.2), fills.map { Math.round(it.amount * 1e6) / 1e6 }, "the opening balance before the read history: 0.6 - 0.3")
        assertEquals(110.0, fills[1].price)
        assertTrue(fills.all { it.fee == 0.0 })
        assertEquals(0.6, fills.sumOf { (if (it.side == "buy") 1 else -1) * it.amount }, 1e-9)
    }

    @Test
    fun withAnAccountLedgerEveryWalletFillIsAnExternalFlowWithoutMovingTheCash() {
        val h = WalletsState.History(
            listOf(
                Fill(0, 1000, "wallet", "wallets", "", "wallet:BTC", "buy", 2.0, 10.0, 0.0),
                Fill(0, 2000, "wallet", "wallets", "", "wallet:BTC", "sell", 1.0, 12.0, 0.0),
            ),
            emptyMap(), emptyList(),
        )
        val e = h.cashEntries()
        assertEquals(0.0, e.sumOf { it.amount }, 1e-9, "cash balance unchanged")
        assertEquals(listOf(20.0, -12.0), e.filter { it.external }.map { it.amount })
    }
}
