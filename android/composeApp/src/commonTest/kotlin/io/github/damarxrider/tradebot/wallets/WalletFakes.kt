// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.wallets

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.SecretStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random

/*
 * Local fake explorers for the wallet tests (tests/wallets_fakes.py on the Python side): an in-process Ktor MockEngine
 * per chain that answers the real request shapes with fixed data. No network, no real wallets. The addresses are
 * public documentation or well-known addresses.
 */

const val NOW = 1_800_000_000L
const val DAY = 86_400L
const val USER_BTC = "bc1qar0srrr7xfkvy5l643lydnw9re59gtzzwf5mdq" // BIP173 documentation address
const val USER2_BTC = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4" // BIP173 documentation address
const val USER_ETH = "0xde0B295669a9FD93d5F28D9Ec85E40f4cb697BAe" // a public, well-known address
const val USER_SOL = "Stake11111111111111111111111111111111111111" // the Stake program: a public address
const val USER_TRX = "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t" // the USDT contract, a public address
const val USER_ADA = "stake1uyehkck0lajq8gr28t9uxnuvgcqrc6070x3k9r8048z8y5gh6ffgw" // from the Koios spec
const val BASE_URL = "http://fake.test"

/** A plain Kotlin value as JSON: maps, lists, strings, numbers, booleans, null. */
fun js(v: Any?): JsonElement = when (v) {
    null -> JsonNull
    is JsonElement -> v
    is Map<*, *> -> JsonObject(v.entries.associate { it.key.toString() to js(it.value) })
    is List<*> -> JsonArray(v.map { js(it) })
    is String -> JsonPrimitive(v)
    is Boolean -> JsonPrimitive(v)
    is Number -> JsonPrimitive(v)
    else -> error("not JSON: $v")
}

class StatusError(val code: Int, val headers: Map<String, String> = emptyMap()) : Exception()

class Hit(val method: String, val path: String, val query: Map<String, String>, val body: JsonElement?) {
    /** A path segment, e.g. the address of `/address/<addr>`. */
    fun part(i: Int) = path.trim('/').split('/')[i]
}

/** A fake service: [route] returns the JSON (a [JsonElement], Kotlin value or a String for text) or throws [StatusError]. Requests are kept in [hits]. */
class FakeExplorer(private val route: (Hit) -> Any?) {
    val hits = ArrayList<Hit>()
    val http = HttpClient(
        MockEngine { req ->
            val hit = Hit(req.method.value, req.url.encodedPath, req.url.parameters.entries().associate { it.key to it.value.first() }, bodyOf(req))
            hits += hit
            try {
                val data = route(hit)
                respond(if (data is String) data else js(data).toString(), HttpStatusCode.OK)
            } catch (e: StatusError) {
                respond("{\"error\":${e.code}}", HttpStatusCode.fromValue(e.code), headersOf(*e.headers.map { it.key to listOf(it.value) }.toTypedArray()))
            }
        },
    )

    private fun bodyOf(req: HttpRequestData): JsonElement? = (req.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString()?.let { Json.parseToJsonElement(it) }

    fun paths() = hits.map { it.path }
}

class MapStore : KeyValueStore, SecretStore {
    val map = HashMap<String, String>()
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String) {
        map[key] = value
    }
    override fun keys() = map.keys.toSet()
    override fun remove(key: String) {
        map.remove(key)
    }
}

/** Time that only moves when something sleeps; [slept] lists the sleeps. */
class VirtualTime {
    var now = 0L
    val slept = ArrayList<Long>()
    fun pacing(seed: Int = 1, jitter: Double = 0.3, retries: Int = 2) =
        Pacing(sleep = { slept += it; now += it }, clock = { now }, rng = Random(seed), jitter = jitter, retries = retries)
}

fun runner(fake: FakeExplorer, time: VirtualTime = VirtualTime(), seed: Int = 1) = Runner(Transport(fake.http, time.pacing(seed)), Random(seed))

// ---------------------------------------------------------------- Bitcoin (Esplora)

fun btcTx(txid: String, time: Long, outs: List<Pair<String, Long>>, ins: List<Pair<String, Long>> = emptyList(), kind: String = "v0_p2wpkh") = mapOf(
    "txid" to txid,
    "vin" to if (ins.isEmpty()) listOf(mapOf("is_coinbase" to true)) else ins.map { mapOf("prevout" to mapOf("scriptpubkey_address" to it.first, "value" to it.second)) },
    "vout" to outs.map { mapOf("scriptpubkey_address" to it.first, "value" to it.second, "scriptpubkey_type" to kind) },
    "status" to mapOf("confirmed" to true, "block_time" to time),
)

class BtcAddress(val funded: Long, val spent: Long, val txCount: Int, val txs: List<Any> = emptyList())

fun esplora(addresses: Map<String, BtcAddress>, tip: String, blocks: Map<String, Pair<String, List<Any>>>) = { hit: Hit ->
    val parts = hit.path.trim('/').split('/')
    when {
        hit.path == "/blocks/tip/hash" -> tip
        parts[0] == "block" && parts.size == 2 -> mapOf("previousblockhash" to blocks.getValue(parts[1]).first)
        parts[0] == "block" -> blocks.getValue(parts[1]).second
        parts.size == 3 -> addresses.getValue(parts[1]).txs
        else -> {
            val a = addresses.getValue(parts[1])
            mapOf(
                "address" to parts[1], "mempool_stats" to mapOf("funded_txo_sum" to 0, "spent_txo_sum" to 0),
                "chain_stats" to mapOf("funded_txo_sum" to a.funded, "spent_txo_sum" to a.spent, "tx_count" to a.txCount),
            )
        }
    }
}

// ---------------------------------------------------------------- Blockscout

fun iso(time: Long): String = kotlin.time.Instant.fromEpochSeconds(time).toString().let { if ('.' in it) it else it.removeSuffix("Z") + ".000000Z" }

class BsAccount(val balance: String, val tokens: List<Any> = emptyList(), val txs: List<List<Any>> = listOf(emptyList()), val transfers: List<List<Any>> = listOf(emptyList()), val count: Int = 1, val contract: Boolean = false, val tagged: List<String> = emptyList())

fun blockscout(accounts: Map<String, BsAccount>, recent: List<Any> = emptyList()) = { hit: Hit ->
    fun pages(items: List<List<Any>>): Any {
        val n = hit.query["page_no"]?.toInt() ?: 0
        return mapOf("items" to items[n]) + if (n + 1 < items.size) mapOf("next_page_params" to mapOf("page_no" to n + 1)) else emptyMap()
    }
    val parts = hit.path.trim('/').split('/')
    if (parts[0] == "transactions") mapOf("items" to recent) else {
        val acct = accounts[parts[1].lowercase()] ?: throw StatusError(404)
        when (parts.getOrNull(2).orEmpty()) {
            "" -> mapOf("coin_balance" to acct.balance, "is_contract" to acct.contract, "public_tags" to acct.tagged)
            "token-balances" -> acct.tokens
            "counters" -> mapOf("transactions_count" to acct.count.toString())
            "transactions" -> pages(acct.txs)
            else -> pages(acct.transfers)
        }
    }
}

fun bsTx(txid: String, time: Long, from: String, to: String, value: String, fee: String = "0", ok: Boolean = true) = mapOf(
    "hash" to txid, "timestamp" to iso(time), "from" to mapOf("hash" to from, "is_contract" to false), "to" to mapOf("hash" to to),
    "value" to value, "status" to if (ok) "ok" else "error", "fee" to mapOf("value" to fee),
)

fun bsToken(contract: String, symbol: String, decimals: Int = 18) = mapOf("address_hash" to contract, "symbol" to symbol, "decimals" to decimals.toString(), "type" to "ERC-20")

fun bsTransfer(txid: String, time: Long, from: String, to: String, value: String, token: Map<String, Any>) = mapOf(
    "transaction_hash" to txid, "timestamp" to iso(time), "from" to mapOf("hash" to from), "to" to mapOf("hash" to to), "token" to token,
    "total" to mapOf("value" to value, "decimals" to token["decimals"]),
)
