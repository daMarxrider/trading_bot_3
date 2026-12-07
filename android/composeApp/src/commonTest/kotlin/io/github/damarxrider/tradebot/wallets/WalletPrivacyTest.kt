// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.wallets

import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/*
 * The decoy queries (tests/test_wallets_privacy.py): every query for a wallet goes out with the same query for every
 * decoy of its chain, in random order, with one request shape, throttled; the decoy set is chosen once and only
 * grows; decoys are active, same-type, not contracts, not exchanges. Against local fakes.
 */
class WalletPrivacyTest {
    private val me = USER_ETH.lowercase()
    private val decoys = (1..5).map { "0x" + it.toString(16).padStart(40, '0') }

    private fun ethWorld(pages: Int = 1): Map<String, BsAccount> =
        (listOf(me) + decoys).mapIndexed { i, a ->
            a to BsAccount(((i + 1) * 1_000_000_000_000_000_000L).toString(), txs = (0 until pages).map { p -> listOf(bsTx("0x$i$p", NOW - p, decoys[0], me, "1000000000000000000")) })
        }.toMap()

    private fun shapeOf(hit: Hit): String {
        var path = hit.path.lowercase()
        for (a in listOf(me) + decoys) path = path.replace(a, "<a>")
        return "${hit.method}|$path|${hit.query.keys.sorted()}"
    }

    @Test
    fun everyQueryComesWithAllDecoyQueriesInRandomOrder() = runTest {
        val fake = FakeExplorer(blockscout(ethWorld()))
        val client = BlockscoutClient(Chain.ETH, BASE_URL)
        val result = runner(fake).batch(client, listOf(USER_ETH) + decoys, setOf(USER_ETH)) { c, a -> c.balances(a) }
        assertEquals(listOf(USER_ETH), result.keys.toList(), "the decoys' answers are dropped")
        assertEquals(1.0, result.getValue(USER_ETH)!![0].amount)
        // balances ask two endpoints per address: info, then token-balances; six addresses each round
        val rounds = listOf(fake.hits.subList(0, 6), fake.hits.subList(6, 12))
        for (hits in rounds) {
            assertEquals(1, hits.map { shapeOf(it) }.toSet().size, "one request shape")
            assertEquals((listOf(me) + decoys).sorted(), hits.map { it.part(1).lowercase() }.sorted())
        }
        val orders = rounds.map { hits -> hits.map { it.part(1).lowercase() } }
        assertNotEquals(orders[0], orders[1], "a fresh order every round")
    }

    @Test
    fun aDecoyWithFewerPagesRepeatsItsLastRequestSoShapesStayEqual() = runTest {
        val world = ethWorld().toMutableMap()
        world[me] = BsAccount("1", txs = (0 until 2).map { p -> listOf(bsTx("0x$p", NOW - p, decoys[0], me, "1")) })
        val fake = FakeExplorer(blockscout(world))
        runner(fake).batch(BlockscoutClient(Chain.ETH, BASE_URL), listOf(USER_ETH) + decoys, setOf(USER_ETH)) { c, a -> c.history(a) }
        val txHits = fake.hits.filter { it.path.endsWith("/transactions") }
        val perAddress = txHits.groupingBy { it.part(1).lowercase() }.eachCount()
        assertEquals(setOf(2), perAddress.values.toSet(), "decoys asked twice as well")
        assertEquals(setOf(emptyList(), listOf("page_no")), txHits.map { it.query.keys.sorted() }.toSet())
    }

    @Test
    fun aFailingDecoyNeverFailsTheWalletButAFailingWalletDoes() = runTest {
        val world = ethWorld().toMutableMap()
        world.remove(decoys[2]) // the fake answers this decoy with an error
        val fake = FakeExplorer(blockscout(world))
        val client = BlockscoutClient(Chain.ETH, BASE_URL)
        assertTrue(runner(fake).batch(client, listOf(USER_ETH) + decoys, setOf(USER_ETH)) { c, a -> c.balances(a) }.isNotEmpty())
        assertFailsWith<TransportException> {
            runner(fake).batch(client, listOf(decoys[2], decoys[0], decoys[1]), setOf(decoys[2])) { c, a -> c.balances(a) }
        }
    }

    @Test
    fun requestsToOneHostAreSpacedByTheIntervalPlusJitter() = runTest {
        val time = VirtualTime()
        val stamps = ArrayList<Long>()
        val fake = FakeExplorer { hit -> stamps += time.now; blockscout(ethWorld())(hit) }
        val client = BlockscoutClient(Chain.ETH, BASE_URL, interval = 2.0)
        Runner(Transport(fake.http, time.pacing(3, jitter = 0.5)), Random(1)).batch(client, listOf(USER_ETH) + decoys, setOf(USER_ETH)) { c, a -> c.balances(a) }
        val gaps = stamps.zipWithNext { a, b -> b - a }
        assertEquals(12, stamps.size)
        assertTrue(gaps.all { it in 2000..3000 }, "gaps $gaps")
        assertTrue(gaps.toSet().size > 3, "jittered, not a metronome")
    }

    @Test
    fun a429WaitsForRetryAfterAndTriesAgain() = runTest {
        var n = 0
        val fake = FakeExplorer { if (++n == 1) throw StatusError(429, mapOf("Retry-After" to "7")) else mapOf("ok" to true) }
        val time = VirtualTime()
        val answer = Transport(fake.http, time.pacing()).send(Request("GET", "$BASE_URL/x"), 0.0)
        assertEquals("true", answer.at("ok").text())
        assertTrue(7000L in time.slept)
    }

    @Test
    fun aSlowExplorerGetsTheWalletsTimeoutNotTheAppsShorterOne() = runTest {
        // the app's client gives up after 15 s; an explorer answering in 51 s must still get through (#339)
        fun app(delayMs: Long) = io.ktor.client.HttpClient(
            io.ktor.client.engine.mock.MockEngine(io.ktor.client.engine.mock.MockEngineConfig().apply {
                dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler) // virtual time
                addHandler {
                    kotlinx.coroutines.delay(delayMs)
                    respond("""{"ok":true}""", io.ktor.http.HttpStatusCode.OK)
                }
            }),
        ) { install(io.ktor.client.plugins.HttpTimeout) { requestTimeoutMillis = 15_000 } }
        val answer = Transport(app(51_000), VirtualTime().pacing()).send(Request("GET", "$BASE_URL/x"), 0.0)
        assertEquals("true", answer.at("ok").text())
        assertFailsWith<TransportException> { Transport(app(100_000), VirtualTime().pacing()).send(Request("GET", "$BASE_URL/x"), 0.0) }
    }

    // ---------------------------------------------------------------- choosing decoys

    private class Row(val address: String, val kind: String, val funded: Long, val count: Int, val age: Long)

    private fun btcWorld(rows: List<Row>): Triple<Map<String, BtcAddress>, String, Map<String, Pair<String, List<Any>>>> {
        val addresses = rows.associate { it.address to BtcAddress(it.funded, 0, it.count) }
        val txs = rows.map { btcTx("t" + it.address, NOW - it.age, listOf(it.address to it.funded), listOf("src" to it.funded), it.kind) }
        return Triple(addresses, "h1", mapOf("h1" to ("h0" to txs), "h0" to ("h" to emptyList())))
    }

    private fun picker(rows: List<Row>, seed: Int = 1): DecoyPicker {
        val (a, tip, blocks) = btcWorld(rows)
        val fake = FakeExplorer(esplora(a, tip, blocks))
        val ex = Explorers(listOf(EsploraClient(Chain.BTC, BASE_URL)), runner(fake, seed = seed))
        return DecoyPicker(Chain.BTC, ex, Random(seed)) { NOW }
    }

    @Test
    fun decoysAreActiveSameTypeAndNotExchangesOrBurnAddresses() = runTest {
        val t = "v0_p2wpkh"
        val rows = listOf(
            Row("bc1qgood1", t, 5000, 3, 3600), Row("bc1qgood2", t, 90000, 20, 86400),
            Row("bc1qempty", t, 0, 3, 60), // no balance
            Row("bc1qstale", t, 5000, 3, 40 * DAY), // last transaction too long ago
            Row("bc1qbusy", t, 5000, 9000, 60), // an exchange hot wallet has thousands
            Row("1BitcoinEaterAddressDontSendf59kuE", t, 5000, 3, 60), // burn
            Row("1legacy", "p2pkh", 5000, 3, 60), // other address type
            Row("bc1quser", t, 5000, 3, 60), // the user's own address
        )
        val got = picker(rows).pick(t, 2, setOf("bc1quser"))
        assertEquals(setOf("bc1qgood1", "bc1qgood2"), got.map { it.address }.toSet())
        assertEquals(setOf(t), got.map { it.kind }.toSet())
        val e = assertFailsWith<WalletException> { picker(rows).pick(t, 3, setOf("bc1quser")) }
        assertTrue("found only 2 of 3" in e.message!!)
    }

    @Test
    fun decoysPreferABalanceNearTheUsers() = runTest {
        val t = "v0_p2wpkh"
        val rows = (0 until 6).map { Row("bc1qd$it", t, Math.pow(10.0, it + 2.0).toLong(), 3, 60) }
        val got = picker(rows).pick(t, 2, emptySet(), balanceHint = 3e-6)
        assertEquals(setOf("bc1qd0", "bc1qd1"), got.map { it.address }.toSet())
    }

    @Test
    fun eligibilityRules() {
        val cand = Candidate("a", "eoa", NOW - 10)
        val good = Probe(1.0, 5)
        assertTrue(isEligible(Chain.ETH, cand, good, NOW))
        assertFalse(isEligible(Chain.ETH, cand, Probe(1.0, 5, isContract = true), NOW))
        assertFalse(isEligible(Chain.ETH, cand, Probe(1.0, 5, tagged = true), NOW))
        assertFalse(isEligible(Chain.ETH, cand, Probe(0.0, 5), NOW))
        assertFalse(isEligible(Chain.ETH, Candidate("a", "eoa", NOW - 31 * DAY), good, NOW))
    }

    // ---------------------------------------------------------------- the store and the service

    private class Setup(val svc: WalletService, val store: WalletStore, val fake: FakeExplorer, val mem: MapStore)

    private fun setup(seed: Int = 1): Setup {
        val t = "v0_p2wpkh"
        val rows = (0 until 40).map { Row("bc1qdecoy" + it.toString().padStart(2, '0'), t, 10000L + it, 4, 3600) }
        val (a, tip, blocks) = btcWorld(rows)
        val addresses = a.toMutableMap()
        for (w in listOf(USER_BTC, USER2_BTC)) addresses[w] = BtcAddress(200_000, 50_000, 2)
        val fake = FakeExplorer(esplora(addresses, tip, blocks))
        val mem = MapStore()
        val transport = Transport(fake.http, VirtualTime().pacing(seed))
        val store = WalletStore(mem, mem)
        val endpoints = mapOf("mempool" to BASE_URL, "blockstream" to BASE_URL)
        val svc = WalletService(store, Runner(transport, Random(seed)), TokenLists(transport, mem) { NOW }, endpoints, Random(seed)) { NOW }
        return Setup(svc, store, fake, mem)
    }

    @Test
    fun decoysAreOffByDefaultAndTheCountsArePerChainAndClamped() {
        val store = WalletStore(MapStore(), MapStore())
        assertFalse(store.decoyOn(Chain.BTC))
        assertEquals(10, store.decoyCount(Chain.TRX))
        store.setDecoys(Chain.TRX, true, 500)
        store.setDecoys(Chain.BTC, true, 1)
        assertEquals(100, store.decoyCount(Chain.TRX))
        assertEquals(5, store.decoyCount(Chain.BTC))
        assertEquals(10, store.decoyCount(Chain.ETH), "untouched chains keep the default")
    }

    @Test
    fun optionalChainsAreOffUntilEnabled() {
        val store = WalletStore(MapStore(), MapStore())
        assertEquals(listOf(Chain.BSC, Chain.POL, Chain.ARB, Chain.BASE, Chain.OP).toSet(), Chain.entries.filter { !store.enabled(it) }.toSet())
        store.setEnabled(Chain.BASE, true)
        assertTrue(store.enabled(Chain.BASE) && store.enabled(Chain.BTC) && !store.enabled(Chain.OP))
    }

    @Test
    fun walletsWithoutDecoysAreQueriedAlone() = runTest {
        val s = setup()
        s.svc.addWallet(Chain.BTC, USER_BTC)
        s.fake.hits.clear()
        val got = s.svc.balances(Chain.BTC)
        assertEquals(listOf("/address/$USER_BTC"), s.fake.paths())
        assertEquals(0.0015, got[0].shown[0].amount, 1e-12)
    }

    @Test
    fun theDecoySetIsChosenOncePersistedAndOnlyGrows() = runTest {
        val s = setup()
        s.store.setDecoys(Chain.BTC, true, 5)
        s.svc.addWallet(Chain.BTC, USER_BTC, "first")
        val first = s.store.decoys(Chain.BTC).map { it.address }.toSet()
        assertEquals(5, first.size)
        s.svc.addWallet(Chain.BTC, USER2_BTC, "second") // the same number of new decoys, at once
        val both = WalletStore(s.mem, s.mem).decoys(Chain.BTC).map { it.address }.toSet() // reloaded from the private store
        assertEquals(10, both.size)
        assertTrue(both.containsAll(first), "the first five are unchanged")
        s.store.setDecoys(Chain.BTC, true, 5)
        assertEquals(0, s.svc.ensureDecoys(Chain.BTC), "nothing to add, nothing re-rolled")
        s.store.setDecoys(Chain.BTC, true, 7) // raising the count adds two per wallet
        assertEquals(4, s.svc.ensureDecoys(Chain.BTC))
        s.store.setDecoys(Chain.BTC, true, 5)
        s.store.removeWallet(Chain.BTC, USER2_BTC)
        assertEquals(14, s.store.decoys(Chain.BTC).size, "lowering or removing never drops a decoy")
    }

    @Test
    fun aNewWalletsDecoysAreWrittenTogetherWithTheWallet() = runTest {
        val s = setup()
        s.store.setDecoys(Chain.BTC, true, 5)
        var writes = 0
        val counting = object : io.github.damarxrider.tradebot.KeyValueStore by s.mem {
            override fun put(key: String, value: String) {
                if (key == WalletStore.KEY) writes++
                s.mem.put(key, value)
            }
        }
        val store = WalletStore(counting, s.mem)
        store.setDecoys(Chain.BTC, true, 5)
        writes = 0
        val svc = WalletService(store, Runner(Transport(s.fake.http, VirtualTime().pacing()), Random(1)), TokenLists(Transport(s.fake.http, VirtualTime().pacing()), s.mem) { NOW }, mapOf("mempool" to BASE_URL, "blockstream" to BASE_URL), Random(1)) { NOW }
        svc.addWallet(Chain.BTC, USER_BTC)
        assertEquals(1, writes, "wallet and decoys in one write")
        assertEquals(5, store.decoys(Chain.BTC).size)
    }

    @Test
    fun aRefreshWithDecoysQueriesEveryWalletAndDecoyOncePerEndpoint() = runTest {
        val s = setup()
        s.store.setDecoys(Chain.BTC, true, 5)
        s.svc.addWallet(Chain.BTC, USER_BTC)
        s.fake.hits.clear()
        val got = s.svc.balances(Chain.BTC)
        val asked = s.fake.hits.map { it.part(1) }
        val decoys = s.store.decoys(Chain.BTC).map { it.address }
        assertContentEquals((listOf(USER_BTC) + decoys).sorted(), asked.sorted())
        assertEquals(listOf(USER_BTC), got.map { it.address }, "the decoys' answers are not reported")
    }

    @Test
    fun aFailedDecoySearchAddsNoWallet() = runTest {
        val s = setup()
        s.store.setDecoys(Chain.BTC, true, 100) // the fake block has only 40 candidates
        val e = assertFailsWith<WalletException> { s.svc.addWallet(Chain.BTC, USER_BTC) }
        assertTrue("found only" in e.message!!)
        assertTrue(s.store.wallets(Chain.BTC).isEmpty() && s.store.decoys(Chain.BTC).isEmpty())
    }

    @Test
    fun keysLiveInTheSecretStoreNotInTheWalletData() {
        val data = MapStore()
        val secrets = MapStore()
        val store = WalletStore(data, secrets)
        store.setKey("etherscan", " abc ")
        assertEquals("abc", store.key("etherscan"))
        assertEquals(mapOf("etherscan" to "abc"), store.keys())
        assertTrue(data.map.values.none { "abc" in it })
    }

    @Test
    fun theAddressChecksAcceptThePublicTestAddressesAndRejectTypos() {
        for ((c, a) in listOf(Chain.BTC to USER_BTC, Chain.ETH to USER_ETH, Chain.SOL to USER_SOL, Chain.TRX to USER_TRX, Chain.ADA to USER_ADA)) {
            assertEquals(a.lowercase(), validate(c, a).lowercase())
        }
        assertFailsWith<WalletException> { validate(Chain.BTC, USER_BTC.dropLast(1) + "p") }
        assertFailsWith<WalletException> { validate(Chain.TRX, USER_TRX.dropLast(1) + "u") }
        assertFailsWith<WalletException> { validate(Chain.ETH, "0x12") }
        assertEquals("p2pkh", addressKind(Chain.BTC, "1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa"))
        assertEquals("v0_p2wpkh", addressKind(Chain.BTC, USER_BTC))
    }
}
