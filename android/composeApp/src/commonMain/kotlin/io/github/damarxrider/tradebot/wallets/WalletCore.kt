// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.wallets

import io.github.damarxrider.tradebot.sha256
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.RestrictsSuspension
import kotlin.coroutines.createCoroutine
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.resume
import kotlin.math.pow

/*
 * Watch-only crypto wallets (#312), the Kotlin side of src/tradebot/wallets/core.py: the same chains, the same plans
 * (what a client asks an explorer, as a coroutine that is driven one request at a time so the runner can send every
 * wallet's request together with the decoys'), the same address checks. The chain, endpoint and interval tables in
 * WalletClients.kt mirror the Python ones; a test on the Python side compares them.
 */

enum class Chain(val value: String, val title: String, val native: String, val optional: Boolean = false) {
    BTC("btc", "Bitcoin", "BTC"),
    ETH("eth", "Ethereum", "ETH"),
    BSC("bsc", "BNB Smart Chain", "BNB", optional = true),
    POL("pol", "Polygon", "POL", optional = true),
    ARB("arb", "Arbitrum One", "ETH", optional = true),
    BASE("base", "Base", "ETH", optional = true),
    OP("op", "OP Mainnet", "ETH", optional = true),
    SOL("sol", "Solana", "SOL"),
    TRX("trx", "Tron", "TRX"),
    ADA("ada", "Cardano", "ADA");

    val isEvm: Boolean get() = this in EVM

    /** The coin whose market price values the native balance (ETH on the rollups). */
    val priceSymbol: String get() = if (this == ARB || this == BASE || this == OP) "ETH" else native

    companion object {
        fun of(value: String): Chain = entries.first { it.value == value }
    }
}

const val DECOY_MIN = 5
const val DECOY_DEFAULT = 10
const val DECOY_MAX = 100
const val MULTICALL3 = "0xcA11bde05977b3631167028862bE2a173976CA11"

/** Anything the user should read: a bad address, an explorer that does not answer. */
open class WalletException(message: String) : Exception(message)

/** This client (or this setup, e.g. no API key) cannot do that; the next fallback may. */
open class UnavailableException(message: String) : WalletException(message)

/** This client has no such call at all (a fact about it, not a failure of the explorer). */
class UnsupportedException(message: String) : UnavailableException(message)

/** The explorer did not answer (network, HTTP error, a rate limit that did not clear). */
class TransportException(message: String) : WalletException(message)

/** One HTTP request. [route] is the path template: requests of the same shape share method, route, parameter names and body structure. */
data class Request(
    val method: String,
    val url: String,
    val route: String = "",
    val params: List<Pair<String, String>> = emptyList(),
    val json: JsonElement? = null,
    val headers: List<Pair<String, String>> = emptyList(),
) {
    val shape: String get() = "$method|${route.ifEmpty { url }}|${params.joinToString(",") { it.first }}|${structure(json)}"
}

private fun structure(v: JsonElement?): String = when (v) {
    null, JsonNull -> "null"
    is JsonObject -> v.entries.sortedBy { it.key }.joinToString(",", "{", "}") { "${it.key}:${structure(it.value)}" }
    is JsonArray -> "[" + v.size + ":" + v.joinToString(",") { structure(it) } + "]"
    is JsonPrimitive -> if (v.isString) "str" else if (v.content == "true" || v.content == "false") "bool" else if ('.' in v.content) "float" else "int"
}

/** Yielded by a plan after a variable-length phase: wait here until the wallets' phase is over. */
val SYNC = Request("SYNC", "")

/**
 * What a plan may do: ask for a request's answer. A plan is a suspend block run by [Plan]; it suspends at every
 * [ask], so the runner decides when the request is sent (Python: a generator that yields requests).
 */
@RestrictsSuspension
class PlanScope internal constructor() {
    internal var pending: Request? = null
    internal var cont: Continuation<JsonElement>? = null

    suspend fun ask(request: Request): JsonElement = suspendCoroutineUninterceptedOrReturn { c ->
        pending = request
        cont = c
        COROUTINE_SUSPENDED
    }

    /** The end of a variable-length phase (pages, one call per transaction). */
    suspend fun sync() {
        ask(SYNC)
    }
}

/** A plan, stepped by hand: [start] runs to the first request, [advance] answers it and runs to the next. */
class Plan<T>(private val block: suspend PlanScope.() -> T) {
    private val scope = PlanScope()
    var done = false
        private set
    var result: T? = null
        private set
    var request: Request? = null
        private set
    private var failure: Throwable? = null

    fun start(): Plan<T> {
        block.createCoroutine(
            scope,
            object : Continuation<T> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(r: Result<T>) {
                    done = true
                    r.onSuccess { result = it }.onFailure { failure = it }
                }
            },
        ).resume(Unit)
        return settle()
    }

    fun advance(answer: JsonElement): Plan<T> {
        val c = checkNotNull(scope.cont) { "no request is waiting" }
        scope.cont = null
        c.resume(answer)
        return settle()
    }

    /** Leaves the barrier the plan stopped at. */
    fun release(): Plan<T> = advance(JsonNull)

    private fun settle(): Plan<T> {
        failure?.let { failure = null; throw it }
        request = if (done) null else scope.pending
        return this
    }
}

class Holding(
    val symbol: String,
    /** In the smallest unit. */
    val raw: Double,
    /** Null: the token list tells (Tron, Cardano). */
    val decimals: Int?,
    /** Null for the chain's coin. */
    val contract: String? = null,
    /** The explorer could not tell the balance: [raw] means nothing. */
    val unread: Boolean = false,
) {
    val amount: Double get() = raw / 10.0.pow(decimals ?: 0)
    fun copy(symbol: String = this.symbol, decimals: Int? = this.decimals) = Holding(symbol, raw, decimals, contract, unread)
}

/** A change of one asset at the address ([delta]: + in, - out, whole units) at a unix time (seconds). */
data class Transfer(val time: Long, val symbol: String, val delta: Double, val txid: String = "", val contract: String? = null)

data class Candidate(val address: String, val kind: String, val lastSeen: Long)

data class Probe(val balance: Double, val txCount: Int, val isContract: Boolean = false, val tagged: Boolean = false)

/** The interface of an explorer client. Subclasses implement the plans they can, the others are unavailable. [interval]: minimum seconds between two requests. */
open class ChainClient(val chain: Chain, val base: String = "", val key: String = "", val interval: Double = 1.0, val name: String = "explorer") {
    open fun balances(address: String): Plan<List<Holding>> = Plan { throw UnsupportedException("$name cannot read balances") }
    open fun history(address: String): Plan<List<Transfer>> = Plan { throw UnsupportedException("$name has no transaction history") }
    open fun candidates(depth: Int): Plan<List<Candidate>> = Plan { throw UnsupportedException("$name cannot list recent transactions") }
    open fun probe(address: String): Plan<Probe> = Plan { throw UnsupportedException("$name cannot check an address") }
    open fun resolveStake(address: String): Plan<String> = Plan { throw UnsupportedException("$name cannot resolve a stake address") }
}

// ---------------------------------------------------------------- JSON reading

internal fun JsonElement?.at(key: String): JsonElement? = (this as? JsonObject)?.get(key)?.takeIf { it !is JsonNull }
internal fun JsonElement?.at(i: Int): JsonElement? = (this as? JsonArray)?.getOrNull(i)
internal fun JsonElement?.items(): List<JsonElement> = (this as? JsonArray)?.toList() ?: emptyList()
internal fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
internal fun JsonElement?.truthy(): Boolean = when (this) {
    null, JsonNull -> false
    is JsonPrimitive -> if (isString) content.isNotEmpty() else content != "false" && content != "0"
    is JsonArray -> isNotEmpty()
    is JsonObject -> isNotEmpty()
}

/** A number as the explorers send it: a JSON number, a decimal string or a 0x hex string; 0 when missing. */
internal fun JsonElement?.amt(): Double = text()?.let { parseAmount(it) } ?: 0.0

internal fun parseAmount(s: String): Double = when {
    s.isEmpty() -> 0.0
    s.startsWith("0x") -> hexToDouble(s.substring(2))
    else -> s.toDouble()
}

internal fun hexToDouble(hex: String): Double {
    var v = 0.0
    for (c in hex) v = v * 16 + c.digitToInt(16)
    return v
}

internal fun rpcBody(method: String, params: JsonArray): JsonObject =
    JsonObject(mapOf("jsonrpc" to JsonPrimitive("2.0"), "id" to JsonPrimitive(1), "method" to JsonPrimitive(method), "params" to params))

internal fun jsonArrayOf(vararg v: JsonElement) = JsonArray(v.toList())
internal fun jsonObjectOf(vararg v: Pair<String, JsonElement>) = JsonObject(mapOf(*v))
internal fun s(v: String) = JsonPrimitive(v)
internal fun n(v: Number) = JsonPrimitive(v)

// ---------------------------------------------------------------- addresses

private const val ALPHABET58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
private const val BECH32 = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"

fun b58decode(text: String): ByteArray {
    val bytes = ArrayList<Int>() // little endian
    for (ch in text) {
        var carry = ALPHABET58.indexOf(ch)
        require(carry >= 0) { "not base58" }
        for (j in bytes.indices) {
            carry += bytes[j] * 58
            bytes[j] = carry and 0xff
            carry = carry shr 8
        }
        while (carry > 0) {
            bytes.add(carry and 0xff)
            carry = carry shr 8
        }
    }
    val zeros = text.length - text.trimStart('1').length
    return ByteArray(zeros) + ByteArray(bytes.size) { bytes[bytes.size - 1 - it].toByte() }
}

fun b58encode(data: ByteArray): String {
    val zeros = data.indexOfFirst { it.toInt() != 0 }.let { if (it < 0) data.size else it }
    val digits = ArrayList<Int>() // little endian base 58
    for (b in data) {
        var carry = b.toInt() and 0xff
        for (j in digits.indices) {
            carry += digits[j] shl 8
            digits[j] = carry % 58
            carry /= 58
        }
        while (carry > 0) {
            digits.add(carry % 58)
            carry /= 58
        }
    }
    return "1".repeat(zeros) + digits.reversed().joinToString("") { ALPHABET58[it].toString() }.let { if (zeros == data.size) "" else it }
}

private fun checksum(payload: ByteArray) = sha256(sha256(payload)).copyOfRange(0, 4)

fun b58check(text: String): ByteArray {
    val raw = b58decode(text)
    require(raw.size >= 5) { "bad checksum" }
    val payload = raw.copyOfRange(0, raw.size - 4)
    require(checksum(payload).contentEquals(raw.copyOfRange(raw.size - 4, raw.size))) { "bad checksum" }
    return payload
}

fun b58checkEncode(payload: ByteArray): String = b58encode(payload + checksum(payload))

private fun polymod(values: List<Int>): Int {
    val gen = intArrayOf(0x3B6A57B2, 0x26508E6D, 0x1EA119FA, 0x3D4233DD, 0x2A1462B3)
    var chk = 1
    for (v in values) {
        val top = chk ushr 25
        chk = ((chk and 0x1FFFFFF) shl 5) xor v
        for (i in 0 until 5) if ((top shr i) and 1 == 1) chk = chk xor gen[i]
    }
    return chk
}

/** The human-readable part of a valid bech32 / bech32m string (case and checksum checked). */
fun bech32Hrp(input: String, maxLen: Int = 90): String {
    require(input == input.lowercase() || input == input.uppercase()) { "mixed case" }
    val text = input.lowercase()
    val pos = text.lastIndexOf('1')
    val body = text.substring(pos + 1)
    require(pos >= 1 && body.length >= 6 && text.length <= maxLen && body.all { it in BECH32 }) { "not bech32" }
    val hrp = text.substring(0, pos)
    val data = body.map { BECH32.indexOf(it) }
    val expanded = hrp.map { it.code shr 5 } + 0 + hrp.map { it.code and 31 }
    require(polymod(expanded + data) in setOf(1, 0x2BC830A3)) { "bad checksum" }
    return hrp
}

private fun checkBtc(a: String): String {
    if (a.take(1) in listOf("1", "3")) {
        require(b58check(a).first().toInt() in listOf(0x00, 0x05)) { "not a Bitcoin address" }
        return a
    }
    require(bech32Hrp(a) == "bc") { "not a Bitcoin address" }
    return a.lowercase()
}

private fun checkEvm(a: String): String {
    require(Regex("0x[0-9a-fA-F]{40}").matches(a)) { "expected 0x and 40 hex digits" }
    return a
}

private fun checkSol(a: String): String {
    require(b58decode(a).size == 32) { "expected a 32 byte base58 key" }
    return a
}

private fun checkTrx(a: String): String {
    val payload = b58check(a)
    require(payload.size == 21 && payload[0].toInt() == 0x41) { "not a Tron address" }
    return a
}

private fun checkAda(a: String): String {
    require(bech32Hrp(a, 200) in listOf("addr", "stake")) { "expected addr1... or stake1..." }
    return a.lowercase()
}

/** The canonical text of [address], or a [WalletException] that says what is wrong. */
fun validate(chain: Chain, address: String): String {
    val check = when (chain) {
        Chain.BTC -> ::checkBtc
        Chain.SOL -> ::checkSol
        Chain.TRX -> ::checkTrx
        Chain.ADA -> ::checkAda
        else -> ::checkEvm
    }
    return try {
        check(address.trim())
    } catch (e: IllegalArgumentException) {
        throw WalletException("not a valid ${chain.title} address: ${e.message}")
    } catch (e: IndexOutOfBoundsException) {
        throw WalletException("not a valid ${chain.title} address: too short")
    } catch (e: NoSuchElementException) {
        throw WalletException("not a valid ${chain.title} address: too short")
    }
}

/** The address type decoys must share with the user's address. */
fun addressKind(chain: Chain, a: String): String = when (chain) {
    Chain.BTC -> when {
        a[0] == '1' -> "p2pkh"
        a[0] == '3' -> "p2sh"
        a.startsWith("bc1p") -> "v1_p2tr"
        a.length == 42 -> "v0_p2wpkh"
        else -> "v0_p2wsh"
    }
    Chain.ADA -> if (a.startsWith("stake")) "stake" else "base"
    Chain.SOL -> "system"
    Chain.TRX -> "account"
    else -> "eoa"
}

/** Addresses that are never decoys: burn, genesis and well-known sink addresses. */
val BURN: Set<String> = setOf(
    "1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa", "1BitcoinEaterAddressDontSendf59kuE",
    "0x0000000000000000000000000000000000000000", "0x000000000000000000000000000000000000dEaD",
    "0x00000000219ab540356cBB839Cbe05303d7705Fa", "T9yD14Nj9j7xAB4dbGeiX9h8unkKHxuWwb",
    "11111111111111111111111111111111", "1nc1nerator11111111111111111111111111111111",
).map { it.lowercase() }.toSet()
