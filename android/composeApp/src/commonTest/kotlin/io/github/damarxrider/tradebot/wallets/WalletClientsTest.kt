// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.wallets

import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The explorer clients parse the real answer shapes (served by local fakes) into balances, transfers and decoy candidates. No network. */
class WalletClientsTest {
    private val usdc = "0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48"
    private val spam = "0x1111111111111111111111111111111111111111"
    private val other = "0x2222222222222222222222222222222222222222"
    private val me = USER_ETH.lowercase()

    private suspend fun <T> run(fake: FakeExplorer, client: ChainClient, plan: Plan<T>): T = runner(fake).one(client, plan)

    private fun near(expected: Double, actual: Double) = assertTrue(abs(expected - actual) < 1e-9 * maxOf(1.0, abs(expected)), "$expected != $actual")

    @Test
    fun bitcoinBalanceHistoryAndCandidates() = runTest {
        val txs = listOf(
            btcTx("t2", NOW - 5 * DAY, listOf("bc1qother" to 50_000L, USER_BTC to 100_000L), listOf(USER_BTC to 150_000L)),
            btcTx("t1", NOW - 10 * DAY, listOf(USER_BTC to 150_000L)),
        )
        val blocks = mapOf(
            "h1" to ("h0" to listOf(btcTx("c", NOW, listOf("miner" to 1L)), btcTx("x", NOW, listOf("bc1qnew" to 9L), listOf("src" to 10L)))),
            "h0" to ("h-1" to listOf(btcTx("y", NOW - 600, listOf("bc1qold" to 7L), listOf("src" to 8L)))),
        )
        val fake = FakeExplorer(esplora(mapOf(USER_BTC to BtcAddress(250_000, 150_000, 2, txs)), "h1", blocks))
        val client = EsploraClient(Chain.BTC, BASE_URL)
        val held = run(fake, client, client.balances(USER_BTC))
        assertEquals(listOf("BTC"), held.map { it.symbol })
        near(0.001, held[0].amount)
        val moves = run(fake, client, client.history(USER_BTC))
        assertEquals(listOf("t2", "t1"), moves.map { it.txid })
        near(-0.0005, moves[0].delta)
        near(0.0015, moves[1].delta)
        assertEquals(listOf("bc1qnew"), run(fake, client, client.candidates(0)).map { it.address }, "coinbase skipped")
        assertEquals(listOf("bc1qold" to "v0_p2wpkh"), run(fake, client, client.candidates(1)).map { it.address to it.kind })
        val probe = run(fake, client, client.probe(USER_BTC))
        assertEquals(2, probe.txCount)
    }

    @Test
    fun blockscoutBalancesHistoryProbeAndCandidates() = runTest {
        val tokenUsdc = bsToken(usdc, "USDC", 6)
        val acct = BsAccount(
            "2000000000000000000", tokens = listOf(mapOf("token" to tokenUsdc, "value" to "5000000"), mapOf("token" to bsToken(spam, "FREE"), "value" to "1")), count = 7,
            txs = listOf(
                listOf(bsTx("0x1", NOW - DAY, other, me, "3000000000000000000")),
                listOf(bsTx("0x2", NOW - 2 * DAY, me, other, "1000000000000000000", fee = "1000000000000000")),
            ),
            transfers = listOf(listOf(bsTransfer("0x3", NOW, other, me, "2000000", tokenUsdc))),
        )
        val fake = FakeExplorer(blockscout(mapOf(me to acct), listOf(bsTx("0xa", NOW, other, me, "1"))))
        val client = BlockscoutClient(Chain.ETH, BASE_URL)
        val held = run(fake, client, client.balances(USER_ETH))
        assertEquals(listOf("ETH", "USDC", "FREE"), held.map { it.symbol })
        assertEquals(listOf(null, usdc, spam), held.map { it.contract })
        near(2.0, held[0].amount)
        near(5.0, held[1].amount)
        val moves = run(fake, client, client.history(USER_ETH))
        assertEquals(listOf("ETH", "ETH", "USDC"), moves.map { it.symbol })
        near(3.0, moves[0].delta)
        near(-1.001, moves[1].delta) // followed next_page_params, fee counted
        near(2.0, moves[2].delta)
        assertEquals(7, run(fake, client, client.probe(USER_ETH)).txCount)
        assertEquals(listOf(other), run(fake, client, client.candidates(0)).map { it.address })
    }

    @Test
    fun etherscanStyleHistoryCountsFailedTransactionsAsFeeOnly() = runTest {
        val row = mapOf("timeStamp" to NOW.toString(), "hash" to "0x1", "from" to me, "to" to other, "value" to "10", "isError" to "1", "gasUsed" to "21000", "gasPrice" to "1000000000")
        val tok = mapOf("timeStamp" to NOW.toString(), "hash" to "0x2", "from" to other, "to" to me, "value" to "2500000", "tokenDecimal" to "6", "tokenSymbol" to "USDC", "contractAddress" to usdc)
        val data = mapOf("balance" to "5", "txlist" to listOf(row), "tokentx" to listOf(tok))
        val fake = FakeExplorer { hit -> mapOf("status" to "1", "message" to "OK", "result" to data.getValue(hit.query.getValue("action"))) }
        val client = EtherscanClient(Chain.ETH, BASE_URL, key = "k", chainId = 1)
        val moves = run(fake, client, client.history(USER_ETH))
        assertEquals(listOf("ETH", "USDC"), moves.map { it.symbol })
        near(-21000e9 / 1e18, moves[0].delta)
        near(2.5, moves[1].delta)
        assertEquals("k", fake.hits[0].query["apikey"])
        assertEquals("1", fake.hits[0].query["chainid"])
        assertFailsWith<UnavailableException> { run(fake, client, client.probe(USER_ETH)) }
    }

    @Test
    fun multicallAbiRoundTripWithAnAnswerAsAContractSendsIt() {
        val calls = listOf(Triple(usdc, "USDC", 6), Triple(spam, "X", 18))
        val data = encodeBalanceCalls(calls, USER_ETH)
        assertTrue(data.startsWith("0x82ad56cb"))
        assertTrue(usdc.removePrefix("0x") in data && spam.removePrefix("0x") in data && me.removePrefix("0x") in data)
        assertEquals(listOf(5.0, null, 0.0), decodeBalances(encodeResults(listOf(5L, null, 0L))))
    }

    private fun encodeResults(values: List<Long?>): String {
        fun w(v: Long) = v.toString(16).padStart(64, '0')
        val items = values.map { v -> if (v != null) w(1) + w(64) + w(32) + w(v) else w(0) + w(64) + w(0) }
        var at = values.size * 32L
        val offsets = items.map { it2 -> at.also { at += it2.length / 2 } }
        return "0x" + w(32) + w(values.size.toLong()) + offsets.joinToString("") { w(it) } + items.joinToString("")
    }

    @Test
    fun evmRpcBalancesCandidatesProbeAndKeyedHistory() = runTest {
        val transfer = mapOf("category" to "external", "from" to other, "to" to me, "value" to "0x" + 3_000_000_000_000_000_000L.toString(16), "hash" to "0x9", "blockTimeStamp" to "0x" + NOW.toString(16))
        val fake = FakeExplorer { hit ->
            val params = hit.body.at("params").items()
            val key = params.getOrNull(0).text()?.lowercase().orEmpty()
            val result: Any? = when (hit.body.at("method").text()) {
                "eth_getBalance" -> "0x" + (if (key == me) 1_000_000_000_000_000_000L else 0L).toString(16)
                "eth_call" -> encodeResults(listOf(7_000_000L, null))
                "eth_blockNumber" -> "0x64"
                "eth_getBlockByNumber" -> mapOf("timestamp" to "0x" + NOW.toString(16), "transactions" to listOf(mapOf("from" to other)))
                "eth_getCode" -> if (key == other) "0x6080" else "0x"
                "eth_getTransactionCount" -> "0xc"
                "nr_getAssetTransfers" -> if ("toAddress" in params[0].toString()) mapOf("transfers" to listOf(transfer)) else mapOf("transfers" to emptyList<Any>())
                else -> error("unexpected")
            }
            mapOf("jsonrpc" to "2.0", "id" to 1, "result" to result)
        }
        val tokens = listOf(Triple(usdc, "USDC", 6), Triple(spam, "X", 18))
        val client = EvmRpcClient(Chain.BSC, BASE_URL, tokens)
        val held = run(fake, client, client.balances(USER_ETH))
        assertEquals(listOf("BNB" to false, "USDC" to false, "X" to true), held.map { it.symbol to it.unread }, "the failed call is unread, not zero")
        near(1.0, held[0].amount)
        near(7.0, held[1].amount)
        assertEquals(listOf(other to "eoa"), run(fake, client, client.candidates(2)).map { it.address to it.kind })
        assertTrue(run(fake, client, client.probe(other)).isContract)
        val probe = run(fake, client, client.probe(USER_ETH))
        assertEquals(12 to false, probe.txCount to probe.isContract)
        val e = assertFailsWith<UnavailableException> { run(fake, client, client.history(USER_ETH)) }
        assertTrue("NodeReal" in e.message!!)
        val keyed = EvmRpcClient(Chain.BSC, BASE_URL, historyBase = BASE_URL)
        val moves = run(fake, keyed, keyed.history(USER_ETH))
        assertEquals(listOf("BNB"), moves.map { it.symbol })
        near(3.0, moves[0].delta)
    }

    @Test
    fun solanaBalancesHistoryCandidatesAndProbe() = runTest {
        val me = USER_SOL
        val tokenProgram = "TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA"
        val info = mapOf("mint" to "MintA", "tokenAmount" to mapOf("amount" to "2500000", "decimals" to 6))
        val tx = mapOf(
            "blockTime" to NOW,
            "meta" to mapOf(
                "err" to null, "preBalances" to listOf(5_000_000_000L, 0), "postBalances" to listOf(3_000_000_000L, 1), "preTokenBalances" to emptyList<Any>(),
                "postTokenBalances" to listOf(mapOf("owner" to me, "mint" to "MintA", "uiTokenAmount" to mapOf("amount" to "2500000", "decimals" to 6))),
            ),
            "transaction" to mapOf("message" to mapOf("accountKeys" to listOf(mapOf("pubkey" to me, "signer" to true), mapOf("pubkey" to "Other")))),
        )
        val block = mapOf(
            "blockTime" to NOW,
            "transactions" to listOf(
                mapOf("meta" to mapOf("err" to null), "transaction" to mapOf("accountKeys" to listOf(mapOf("pubkey" to "Payer1")))),
                mapOf("meta" to mapOf("err" to mapOf("x" to 1)), "transaction" to mapOf("accountKeys" to listOf(mapOf("pubkey" to "Payer2")))),
            ),
        )
        val fake = FakeExplorer { hit ->
            val p = hit.body.at("params").items()
            val who = p.getOrNull(0).text().orEmpty()
            val result: Any? = when (hit.body.at("method").text()) {
                "getBalance" -> mapOf("value" to if (who == me) 2_000_000_000L else 0L)
                "getTokenAccountsByOwner" -> mapOf("value" to if (p[1].at("programId").text() == tokenProgram) listOf(mapOf("account" to mapOf("data" to mapOf("parsed" to mapOf("info" to info))))) else emptyList())
                "getSignaturesForAddress" -> if (who == me) listOf(mapOf("signature" to "S1")) else emptyList<Any>()
                "getTransaction" -> { assertEquals("1", p[1].at("maxSupportedTransactionVersion").text()); tx }
                "getSlot" -> 50
                "getBlock" -> { assertEquals("1", p[1].at("maxSupportedTransactionVersion").text()); block }
                "getAccountInfo" -> mapOf("value" to mapOf("owner" to if (who == "Prog") "BPFLoader" else "11111111111111111111111111111111"))
                else -> error("unexpected")
            }
            mapOf("jsonrpc" to "2.0", "id" to 1, "result" to result)
        }
        val client = SolanaClient(Chain.SOL, BASE_URL)
        val held = run(fake, client, client.balances(me))
        assertEquals(listOf("SOL", "MintA"), held.map { it.symbol })
        near(2.0, held[0].amount)
        near(2.5, held[1].amount)
        val moves = run(fake, client, client.history(me))
        assertEquals(listOf("SOL", "MintA"), moves.map { it.symbol })
        near(-2.0, moves[0].delta)
        near(2.5, moves[1].delta)
        assertEquals(listOf("Payer1"), run(fake, client, client.candidates(0)).map { it.address }, "failed tx skipped")
        assertTrue(run(fake, client, client.probe("Prog")).isContract)
        assertFalse(run(fake, client, client.probe(me)).isContract)
    }

    @Test
    fun tronBalancesHistoryProbeAndNodeCandidates() = runTest {
        val me = USER_TRX
        val hexMe = b58check(me).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        val otherHex = "41" + "22".repeat(20)
        val ret = listOf(mapOf("contractRet" to "SUCCESS", "fee" to 0))
        val tx = mapOf(
            "txID" to "tx1", "block_timestamp" to NOW * 1000, "ret" to ret,
            "raw_data" to mapOf("contract" to listOf(mapOf("type" to "TransferContract", "parameter" to mapOf("value" to mapOf("owner_address" to otherHex, "to_address" to hexMe, "amount" to 2_000_000))))),
        )
        val trc20 = mapOf("transaction_id" to "tx2", "block_timestamp" to NOW * 1000, "from" to me, "to" to "Tx", "value" to "1500000", "token_info" to mapOf("symbol" to "USDT", "decimals" to 6, "address" to "TC"))
        val block = mapOf(
            "block_header" to mapOf("raw_data" to mapOf("timestamp" to NOW * 1000, "number" to 9)),
            "transactions" to listOf(mapOf("ret" to listOf(mapOf("contractRet" to "SUCCESS")), "raw_data" to mapOf("contract" to listOf(mapOf("type" to "TransferContract", "parameter" to mapOf("value" to mapOf("owner_address" to otherHex))))))),
        )
        val fake = FakeExplorer { hit ->
            val parts = hit.path.trim('/').split('/')
            when {
                hit.path.startsWith("/wallet/") -> block
                parts.size == 3 -> mapOf("data" to listOf(mapOf("balance" to 5_000_000, "trc20" to listOf(mapOf("TC" to "9000000"), mapOf("TZ" to "0")))))
                parts.last() == "trc20" -> {
                    val n = hit.query["fingerprint"]?.toInt() ?: 0
                    mapOf("data" to if (n == 0) emptyList<Any>() else listOf(trc20), "meta" to if (n == 0) mapOf("fingerprint" to "1") else emptyMap<String, Any>())
                }
                else -> mapOf("data" to listOf(tx), "meta" to emptyMap<String, Any>())
            }
        }
        val client = TronGridClient(Chain.TRX, BASE_URL, "key1", 1.0, node = BASE_URL)
        val held = run(fake, client, client.balances(me))
        assertEquals(listOf("TRX", "TC"), held.map { it.symbol })
        assertEquals(listOf(6, null), held.map { it.decimals })
        near(5.0, held[0].amount)
        val moves = run(fake, client, client.history(me))
        assertEquals(listOf("TRX", "USDT"), moves.map { it.symbol })
        near(2.0, moves[0].delta)
        near(-1.5, moves[1].delta)
        near(5.0, run(fake, client, client.probe(me)).balance)
        assertEquals(listOf(b58checkEncode(ByteArray(21) { otherHex.substring(it * 2, it * 2 + 2).toInt(16).toByte() })), run(fake, client, client.candidates(0)).map { it.address }, "the node answers hex")
    }

    @Test
    fun cardanoBalancesHistoryCandidatesAndProbe() = runTest {
        val me = USER_ADA
        val policy = "ab".repeat(28)
        val nameHex = "MIN".encodeToByteArray().joinToString("") { (it.toInt() and 0xff).toString(16) }
        val asset = mapOf("policy_id" to policy, "asset_name" to nameHex, "fingerprint" to "asset1x", "decimals" to 6, "quantity" to "2500000")
        val tx = mapOf(
            "tx_hash" to "h1", "tx_timestamp" to NOW, "inputs" to listOf(mapOf("stake_addr" to "other", "value" to "9")),
            "outputs" to listOf(mapOf("stake_addr" to me, "value" to "7000000", "asset_list" to listOf(asset)), mapOf("stake_addr" to "stake1new", "value" to "1")),
        )
        val fake = FakeExplorer { hit ->
            when (hit.path.substringAfterLast('/')) {
                "account_info" -> listOf(mapOf("total_balance" to "7000000"))
                "account_assets" -> listOf(mapOf("stake_address" to me, "asset_list" to listOf(asset)))
                "account_txs" -> listOf(mapOf("tx_hash" to "h1"))
                "tx_info" -> hit.body.at("_tx_hashes").items().map { tx }
                "blocks" -> listOf(mapOf("hash" to "b1", "block_time" to NOW))
                "block_txs" -> listOf(mapOf("tx_hash" to "h1"))
                "address_info" -> listOf(mapOf("stake_address" to me))
                else -> error("unexpected ${hit.path}")
            }
        }
        val client = KoiosClient(Chain.ADA, BASE_URL)
        val held = run(fake, client, client.balances(me))
        assertEquals(listOf("ADA", "MIN"), held.map { it.symbol })
        assertEquals(listOf(null, policy + nameHex), held.map { it.contract })
        near(7.0, held[0].amount)
        near(2.5, held[1].amount)
        val moves = run(fake, client, client.history(me))
        assertEquals(listOf("ADA", "MIN"), moves.map { it.symbol })
        near(7.0, moves[0].delta)
        assertEquals(setOf(me, "stake1new"), run(fake, client, client.candidates(0)).map { it.address }.toSet())
        assertEquals(1, run(fake, client, client.probe(me)).txCount)
        assertEquals(me, run(fake, client, client.resolveStake("addr1xyz")))
        val sizes = fake.hits.filter { it.path.endsWith("/tx_info") }.map { it.body.at("_tx_hashes").items().size }
        assertTrue(sizes.all { it == 8 }, "every tx_info body has one size: $sizes")
    }

    @Test
    fun theClientsAreTriedInTheDocumentedOrderKeylessFirst() {
        fun names(c: Chain, keys: Map<String, String> = emptyMap()) = buildClients(c, keys).map { it.name }
        assertEquals(listOf("Blockscout", "Routescan", "public RPC"), names(Chain.ETH))
        assertEquals(listOf("Blockscout", "Routescan", "public RPC", "Etherscan API"), names(Chain.ETH, mapOf("etherscan" to "k")))
        assertEquals(listOf("public RPC"), names(Chain.BASE))
        assertEquals(listOf("Blockscout", "public RPC"), names(Chain.OP))
        assertEquals(listOf("mempool.space", "blockstream.info"), names(Chain.BTC))
        assertEquals(listOf("Solana RPC", "PublicNode"), names(Chain.SOL))
        assertEquals(listOf("Koios"), names(Chain.ADA))
        assertEquals(2.7, buildClients(Chain.TRX)[0].interval)
        assertEquals(0.6, buildClients(Chain.TRX, mapOf("trongrid" to "k"))[0].interval)
    }

    @Test
    fun theFirstExplorerThatAnswersWinsAndTheNextTakesOverOnFailure() = runTest {
        val hosts = ArrayList<String>()
        val fake = FakeExplorer { hit ->
            hosts += hit.path
            if (hit.path.startsWith("/a")) throw StatusError(500)
            mapOf("chain_stats" to mapOf("funded_txo_sum" to 100_000_000, "spent_txo_sum" to 0, "tx_count" to 0), "mempool_stats" to mapOf("funded_txo_sum" to 0, "spent_txo_sum" to 0))
        }
        val clients = listOf(EsploraClient(Chain.BTC, "$BASE_URL/a"), EsploraClient(Chain.BTC, "$BASE_URL/b"))
        val ex = Explorers(clients, Runner(Transport(fake.http, VirtualTime().pacing(retries = 0))))
        val got = ex.batch(listOf(USER_BTC), setOf(USER_BTC)) { c, a -> c.balances(a) }
        assertEquals(1.0, got.getValue(USER_BTC)!![0].amount)
        assertEquals(listOf("/a/address/$USER_BTC", "/b/address/$USER_BTC"), hosts)
    }
}
