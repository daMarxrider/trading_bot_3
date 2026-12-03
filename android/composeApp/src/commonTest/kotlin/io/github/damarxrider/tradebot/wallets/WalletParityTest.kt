// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.wallets

import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Kotlin clients make the same of an explorer's answers as the desktop's (#312): `resources/wallets/golden.json` holds
 * canned answers per request route and what the Python clients made of them (`android/tools/wallet_goldens.py`).
 */
class WalletParityTest {
    private val cases = Json.parseToJsonElement(readTestResource("wallets/golden.json")).items()
    private val usdc = "0xa0b86991c6218b36c1d19d4a2e9eb0ce3606eb48"

    private fun client(kind: String): ChainClient = when (kind) {
        "EsploraClient" -> EsploraClient(Chain.BTC, "http://x")
        "BlockscoutClient" -> BlockscoutClient(Chain.ETH, "http://x")
        "EtherscanClient" -> EtherscanClient(Chain.ETH, "http://x", key = "k", chainId = 1)
        "TronGridClient" -> TronGridClient(Chain.TRX, "http://x", "k", 1.0, node = "http://n")
        "KoiosClient" -> KoiosClient(Chain.ADA, "http://x")
        "SolanaClient" -> SolanaClient(Chain.SOL, "http://x")
        "EvmRpcClient" -> EvmRpcClient(Chain.BSC, "http://x", listOf(Triple(usdc, "USDC", 6)))
        else -> error(kind)
    }

    private fun <T> drive(plan: Plan<T>, answers: JsonElement?): T {
        val queue = (answers as kotlinx.serialization.json.JsonObject).mapValues { it.value.items().toMutableList() }
        var p = plan.start()
        while (!p.done) {
            val req = p.request!!
            p = p.advance(if (req === SYNC) kotlinx.serialization.json.JsonNull else queue.getValue(req.route).removeAt(0))
        }
        @Suppress("UNCHECKED_CAST")
        return p.result as T
    }

    @Test
    fun everyGoldenCaseGivesTheDesktopsResult() {
        assertTrue(cases.size >= 9)
        for (c in cases) {
            val name = c.at("name").text()!!
            val cl = client(c.at("client").text()!!)
            val address = c.at("address").text()!!
            val answers = c.at("answers")
            val expected = c.at("expected").items()
            val actual: List<List<Any?>> = when (c.at("op").text()) {
                "balances" -> drive(cl.balances(address), answers).map { listOf(it.symbol, it.amount, it.contract) }
                "history" -> drive(cl.history(address), answers).map { listOf(it.symbol, it.delta, it.time, it.txid, it.contract) }
                else -> error("op")
            }
            assertEquals(expected.size, actual.size, "$name: rows")
            for ((e, a) in expected.zip(actual)) {
                val row = e.items()
                assertEquals(row.size, a.size, name)
                row.forEachIndexed { i, cell ->
                    val got = a[i]
                    when (got) {
                        is Double -> assertTrue(abs(cell.amt() - got) <= 1e-9 * maxOf(1.0, abs(got)), "$name: column $i expected ${cell.amt()} got $got")
                        is Long -> assertEquals(cell.amt().toLong(), got, "$name: column $i")
                        else -> assertEquals(cell.text(), got as String?, "$name: column $i")
                    }
                }
            }
        }
    }
}
