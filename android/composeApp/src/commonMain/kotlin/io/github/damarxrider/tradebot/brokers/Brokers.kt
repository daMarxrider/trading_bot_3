// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.brokers

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.SecretStore
import io.github.damarxrider.tradebot.data.arr
import io.github.damarxrider.tradebot.data.num
import io.github.damarxrider.tradebot.data.obj
import io.github.damarxrider.tradebot.data.str
import io.github.damarxrider.tradebot.hmacSha256
import io.ktor.client.HttpClient
import io.ktor.client.request.headers
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.math.pow
import kotlin.io.encoding.ExperimentalEncodingApi

/*
 * The crypto exchanges the desktop trades through ccxt (src/tradebot/brokers/crypto.py): Binance, KuCoin and Pionex,
 * spoken to directly with their signed REST APIs. Keys live in the [SecretStore] (Android Keystore); nothing else
 * ever sees them, and they are sent only to their own exchange.
 */

/** A credential the broker needs; [secret] ones are never shown again after saving. */
data class CredentialField(val key: String, val label: String, val secret: Boolean)

enum class BrokerKind(val id: String, val title: String, val fields: List<CredentialField>, val hasTestnet: Boolean) {
    Binance("binance", "Binance", listOf(CredentialField("api_key", "API key", false), CredentialField("secret", "Secret", true)), true),
    KuCoin(
        "kucoin", "KuCoin",
        listOf(CredentialField("api_key", "API key", false), CredentialField("secret", "Secret", true), CredentialField("password", "API passphrase", true)),
        false,
    ),
    Pionex("pionex", "Pionex", listOf(CredentialField("api_key", "API key", false), CredentialField("secret", "Secret", true)), false),
}

class Credentials(val kind: BrokerKind, val values: Map<String, String>, val testnet: Boolean, val added: Long) {
    operator fun get(key: String): String = values[key].orEmpty()
}

/** What the broker said about the account at the last check. */
enum class Permission(val label: String) { Unknown("Not checked"), Read("Read only"), Trade("Read + trade") }

/** Saved broker keys: the values in the [SecretStore], the rest (when added, testnet, last check) in [store]. */
class BrokerKeys(private val secrets: SecretStore, private val store: KeyValueStore) {
    private fun meta(kind: BrokerKind): JsonObject? = store.get("broker.${kind.id}")?.let { runCatching { Json.parseToJsonElement(it) as JsonObject }.getOrNull() }

    fun credentials(kind: BrokerKind): Credentials? {
        val m = meta(kind) ?: return null
        val values = kind.fields.associate { it.key to (secrets.get("broker.${kind.id}.${it.key}") ?: return null) }
        return Credentials(kind, values, m["testnet"]?.jsonPrimitive?.booleanOrNull == true, m["added"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0)
    }

    fun permission(kind: BrokerKind): Permission =
        meta(kind)?.get("permission")?.jsonPrimitive?.content?.let { p -> Permission.entries.firstOrNull { it.name == p } } ?: Permission.Unknown

    fun save(kind: BrokerKind, values: Map<String, String>, testnet: Boolean, now: Long) {
        val missing = kind.fields.filter { values[it.key].isNullOrBlank() }
        require(missing.isEmpty()) { "Enter the ${missing.joinToString(" and ") { it.label.lowercase() }}." }
        kind.fields.forEach { secrets.put("broker.${kind.id}.${it.key}", values.getValue(it.key).trim()) }
        store.put("broker.${kind.id}", JsonObject(mapOf("testnet" to JsonPrimitive(testnet), "added" to JsonPrimitive(now.toString()))).toString())
    }

    fun setPermission(kind: BrokerKind, p: Permission) {
        val m = meta(kind) ?: return
        store.put("broker.${kind.id}", JsonObject(m + ("permission" to JsonPrimitive(p.name))).toString())
    }

    /** The last check of the keys with the exchange: true worked, false failed, null not checked since saving. */
    fun checked(kind: BrokerKind): Boolean? = meta(kind)?.get("check")?.jsonPrimitive?.booleanOrNull

    fun setChecked(kind: BrokerKind, ok: Boolean) {
        val m = meta(kind) ?: return
        store.put("broker.${kind.id}", JsonObject(m + ("check" to JsonPrimitive(ok))).toString())
    }

    fun remove(kind: BrokerKind) {
        kind.fields.forEach { secrets.remove("broker.${kind.id}.${it.key}") }
        store.remove("broker.${kind.id}")
    }

    val connected: List<BrokerKind> get() = BrokerKind.entries.filter { credentials(it) != null }
}

/** "vmPU••••Xq2A": enough to recognise a key, not to use it. */
fun maskKey(key: String): String = if (key.length <= 8) "•".repeat(key.length) else key.take(4) + "•".repeat(minOf(18, key.length - 8)) + key.takeLast(4)

/** [unsure]: the request may have reached the exchange all the same (no or no readable answer). [code]: the exchange's error code. */
class BrokerException(message: String, cause: Throwable? = null, val unsure: Boolean = false, val code: String? = null) : Exception(message, cause)

/** Binance's "execution status unknown". */
private val UNSURE_CODES = setOf("-1006", "-1007")

/** Binance's and Pionex's "no such order". */
private val NO_ORDER_CODES = setOf("-2013", "TRADE_ORDER_NOT_FOUND")

data class Balance(val asset: String, val free: Double, val used: Double) {
    val total: Double get() = free + used
}

class BrokerAccount(val kind: BrokerKind, val balances: List<Balance>, val permission: Permission)

/** "BTC/USDT" -> ("BTC", "USDT"). */
fun splitSymbol(symbol: String): Pair<String, String> {
    val parts = symbol.uppercase().split('/')
    require(parts.size == 2 && parts.all { it.isNotBlank() }) { "Orders need a pair like BTC/USDT" }
    return parts[0] to parts[1]
}

/** Pionex buys at market for an amount of the quote currency, which is worked out from the last price. */
fun BrokerKind.spendsQuote(side: String, type: String): Boolean = this == BrokerKind.Pionex && side == "buy" && type == "market"

fun BrokerKind.needsPrice(symbol: String): String =
    "$title needs the current price of $symbol for a market buy, and it couldn't be loaded. Open the ticket again, or use a limit order."

/** An exchange's rules for one market: the lot [step], smallest amount, price [tick] and smallest order value. */
data class MarketRules(val symbol: String, val base: String, val quote: String, val step: Double, val minAmount: Double, val tick: Double, val minNotional: Double) {
    fun roundDown(v: Double, inc: Double): Double = if (inc <= 0) v else kotlin.math.floor(v / inc + 1e-9) * inc
    fun roundAmount(v: Double): Double = roundDown(v, step)
    fun roundPrice(v: Double): Double = if (tick <= 0) v else kotlin.math.round(v / tick) * tick

    /** Why an order of [amount] at [price] would be refused, or null. */
    fun check(amount: Double, price: Double): String? = when {
        amount <= 0 -> "The amount rounds to 0 at this market's lot size (${plainDecimal(step, step)} $base)."
        amount < minAmount -> "The smallest amount here is ${plainDecimal(minAmount, step)} $base."
        price > 0 && amount * price < minNotional -> "The smallest order here is worth ${plainDecimal(minNotional, 0.01)} $quote."
        else -> null
    }
}

/** What the exchange said right after the order was placed. */
data class PlacedOrder(val id: String, val status: String, val amount: Double, val filled: Double, val averagePrice: Double?, val fee: Double)

/** [v] with as many decimals as [increment] has (never in exponent notation), as the exchanges want numbers. */
fun plainDecimal(v: Double, increment: Double): String {
    var decimals = 0
    var inc = increment
    while (decimals < 12 && inc > 0 && kotlin.math.abs(inc - kotlin.math.round(inc)) > 1e-9 * maxOf(1.0, inc)) {
        inc *= 10
        decimals++
    }
    val scaled = kotlin.math.round(kotlin.math.abs(v) * 10.0.pow(decimals)).toLong().toString().padStart(decimals + 1, '0')
    val text = if (decimals == 0) scaled else scaled.dropLast(decimals) + "." + scaled.takeLast(decimals)
    return (if (v < 0) "-" else "") + text
}

fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

/** Binance: hex HMAC-SHA256 of the query string. */
fun binanceSignature(secret: String, query: String): String = hmacSha256(secret.encodeToByteArray(), query.encodeToByteArray()).hex()

/** KuCoin (key version 2): base64 HMAC of timestamp + method + path (+ body), and of the passphrase. */
@OptIn(ExperimentalEncodingApi::class)
fun kucoinSignature(secret: String, timestamp: Long, method: String, pathAndQuery: String, body: String = ""): String =
    Base64.encode(hmacSha256(secret.encodeToByteArray(), "$timestamp$method$pathAndQuery$body".encodeToByteArray()))

@OptIn(ExperimentalEncodingApi::class)
fun kucoinPassphrase(secret: String, passphrase: String): String = Base64.encode(hmacSha256(secret.encodeToByteArray(), passphrase.encodeToByteArray()))

/** Pionex: hex HMAC of METHOD + path + "?" + the query sorted by key (+ body). */
fun pionexSignature(secret: String, method: String, path: String, query: Map<String, String>, body: String = ""): String {
    val q = query.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
    return hmacSha256(secret.encodeToByteArray(), "$method$path?$q$body".encodeToByteArray()).hex()
}

/** One exchange account, signed with its saved keys. */
class BrokerClient(private val http: HttpClient, val credentials: Credentials, private val clock: () -> Long) {
    val kind: BrokerKind get() = credentials.kind

    private suspend fun call(method: HttpMethod, url: String, headers: Map<String, String>, body: String? = null): JsonElement {
        val response = try {
            http.request(url) {
                this.method = method
                headers { headers.forEach { (k, v) -> append(k, v) } }
                if (body != null) {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw BrokerException("${kind.title}: ${e.message ?: e::class.simpleName}", e, unsure = true)
        }
        val text = response.bodyAsText()
        val json = try {
            Json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw BrokerException("${kind.title}: HTTP ${response.status.value}, unreadable response", e, unsure = true)
        }
        val o = json.obj
        val failed = response.status.value >= 400 ||
            (kind == BrokerKind.KuCoin && o?.str("code") != "200000") ||
            (kind == BrokerKind.Pionex && (o?.get("result") as? JsonPrimitive)?.booleanOrNull == false)
        if (failed) {
            val msg = o?.str("msg") ?: o?.str("message") ?: "HTTP ${response.status.value}"
            val code = (o?.get("code") as? JsonPrimitive)?.content
            throw BrokerException("${kind.title}: $msg", unsure = response.status.value >= 500 || code in UNSURE_CODES, code = code)
        }
        return json
    }

    /** A request with the exchange's signature; [params] go into the query, [body] is JSON. */
    internal suspend fun signed(method: HttpMethod, path: String, params: Map<String, String> = emptyMap(), body: String? = null): JsonElement {
        val now = clock()
        return when (kind) {
            BrokerKind.Binance -> {
                val base = if (credentials.testnet) "https://testnet.binance.vision" else "https://api.binance.com"
                val query = (params + mapOf("recvWindow" to "5000", "timestamp" to "$now")).entries.joinToString("&") { "${it.key}=${it.value}" }
                call(method, "$base$path?$query&signature=${binanceSignature(credentials["secret"], query)}", mapOf("X-MBX-APIKEY" to credentials["api_key"]))
            }
            BrokerKind.KuCoin -> {
                val pq = if (params.isEmpty()) path else path + "?" + params.entries.joinToString("&") { "${it.key}=${it.value}" }
                val sign = kucoinSignature(credentials["secret"], now, method.value, pq, body.orEmpty())
                call(
                    method, "https://api.kucoin.com$pq",
                    mapOf(
                        "KC-API-KEY" to credentials["api_key"], "KC-API-SIGN" to sign, "KC-API-TIMESTAMP" to "$now",
                        "KC-API-PASSPHRASE" to kucoinPassphrase(credentials["secret"], credentials["password"]), "KC-API-KEY-VERSION" to "2",
                    ),
                    body,
                )
            }
            BrokerKind.Pionex -> {
                val q = params + ("timestamp" to "$now")
                val sig = pionexSignature(credentials["secret"], method.value, path, q, body.orEmpty())
                val query = q.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
                call(method, "https://api.pionex.com$path?$query", mapOf("PIONEX-KEY" to credentials["api_key"], "PIONEX-SIGNATURE" to sig), body)
            }
        }
    }

    private suspend fun public(url: String): JsonElement = call(HttpMethod.Get, url, emptyMap())

    /** The exchange's lot and price rules for [symbol] ("BTC/USDT"). */
    suspend fun rules(symbol: String): MarketRules {
        val (base, quote) = splitSymbol(symbol)
        return when (kind) {
            BrokerKind.Binance -> {
                val host = if (credentials.testnet) "https://testnet.binance.vision" else "https://api.binance.com"
                val s = public("$host/api/v3/exchangeInfo?symbol=$base$quote").obj?.get("symbols")?.arr?.firstOrNull()?.obj
                    ?: throw BrokerException("Binance has no market $symbol")
                val filters = s["filters"]?.arr.orEmpty().mapNotNull { it.obj }.associateBy { it.str("filterType").orEmpty() }
                MarketRules(
                    symbol, base, quote,
                    step = filters["LOT_SIZE"]?.get("stepSize").num() ?: 0.0, minAmount = filters["LOT_SIZE"]?.get("minQty").num() ?: 0.0,
                    tick = filters["PRICE_FILTER"]?.get("tickSize").num() ?: 0.0,
                    minNotional = (filters["NOTIONAL"] ?: filters["MIN_NOTIONAL"])?.get("minNotional").num() ?: 0.0,
                )
            }
            BrokerKind.KuCoin -> {
                val d = public("https://api.kucoin.com/api/v2/symbols/$base-$quote").obj?.get("data")?.obj ?: throw BrokerException("KuCoin has no market $symbol")
                MarketRules(symbol, base, quote, d["baseIncrement"].num() ?: 0.0, d["baseMinSize"].num() ?: 0.0, d["priceIncrement"].num() ?: 0.0, d["minFunds"].num() ?: 0.0)
            }
            BrokerKind.Pionex -> {
                val d = public("https://api.pionex.com/api/v1/common/symbols?symbols=${base}_$quote").obj?.get("data")?.obj?.get("symbols")?.arr?.firstOrNull()?.obj
                    ?: throw BrokerException("Pionex has no market $symbol")
                val bp = d["basePrecision"].num()?.toInt() ?: 8
                val qp = d["quotePrecision"].num()?.toInt() ?: 8
                MarketRules(symbol, base, quote, 10.0.pow(-bp), d["minSizeLimit"].num() ?: 0.0, 10.0.pow(-qp), d["minAmount"].num() ?: 0.0)
            }
        }
    }

    /**
     * Places an order (desktop `CcxtBroker.place_order`): [amount] in the base asset, rounded down to the lot step,
     * [price] (limit orders) to the tick. Returns what the exchange reports right after placing it.
     */
    suspend fun placeOrder(rules: MarketRules, side: String, type: String, amount: Double, price: Double?, lastPrice: Double, clientId: String): PlacedOrder {
        require(side == "buy" || side == "sell") { "side must be buy or sell" }
        require(type == "market" || type == "limit") { "type must be market or limit" }
        require(type == "market" || price != null) { "limit orders need a price" }
        val qty = rules.roundAmount(amount)
        val px = price?.let { rules.roundPrice(it) }
        rules.check(qty, px ?: lastPrice)?.let { throw BrokerException(it) }
        if (kind.spendsQuote(side, type) && !(lastPrice > 0 && lastPrice.isFinite())) throw BrokerException(kind.needsPrice(rules.symbol))
        val qtyText = plainDecimal(qty, rules.step)
        val pxText = px?.let { plainDecimal(it, rules.tick) }
        return when (kind) {
            BrokerKind.Binance -> {
                val params = linkedMapOf("symbol" to rules.base + rules.quote, "side" to side.uppercase(), "type" to type.uppercase(), "quantity" to qtyText)
                if (type == "limit") { params["timeInForce"] = "GTC"; params["price"] = pxText!! }
                params["newClientOrderId"] = clientId
                params["newOrderRespType"] = "FULL"
                val o = signed(HttpMethod.Post, "/api/v3/order", params).obj ?: throw BrokerException("Binance: unexpected order answer", unsure = true)
                val fills = o["fills"]?.arr.orEmpty().mapNotNull { it.obj }
                val filled = o["executedQty"].num() ?: 0.0
                val quoteQty = o["cummulativeQuoteQty"].num() ?: 0.0
                val fee = binanceFee(fills, rules)
                PlacedOrder(o["orderId"]?.let { (it as? JsonPrimitive)?.content }.orEmpty(), o.str("status").orEmpty().lowercase(), qty, filled, if (filled > 0) quoteQty / filled else px, fee)
            }
            BrokerKind.KuCoin -> {
                val body = buildString {
                    append("{\"clientOid\":\"$clientId\",\"side\":\"$side\",\"symbol\":\"${rules.base}-${rules.quote}\",\"type\":\"$type\",\"size\":\"$qtyText\"")
                    if (pxText != null) append(",\"price\":\"$pxText\"")
                    append("}")
                }
                val id = signed(HttpMethod.Post, "/api/v1/orders", body = body).obj?.get("data")?.obj?.str("orderId") ?: throw BrokerException("KuCoin: no order id in the answer", unsure = true)
                val d = runCatching { signed(HttpMethod.Get, "/api/v1/orders/$id").obj?.get("data")?.obj }.getOrNull()
                val filled = d?.get("dealSize").num() ?: 0.0
                val funds = d?.get("dealFunds").num() ?: 0.0
                val fee = quoteFee(d?.get("fee").num(), d?.str("feeCurrency"), rules, funds / filled)
                val active = (d?.get("isActive") as? JsonPrimitive)?.booleanOrNull
                PlacedOrder(id, if (active == false) "filled" else "open", qty, filled, if (filled > 0) funds / filled else px, fee)
            }
            BrokerKind.Pionex -> {
                val body = buildString {
                    append("{\"symbol\":\"${rules.base}_${rules.quote}\",\"side\":\"${side.uppercase()}\",\"type\":\"${type.uppercase()}\",\"clientOrderId\":\"$clientId\"")
                    if (type == "market" && side == "buy") {
                        // Pionex buys at market for an amount of the quote currency
                        append(",\"amount\":\"${plainDecimal(rules.roundDown(qty * lastPrice, rules.tick), rules.tick)}\"")
                    } else {
                        append(",\"size\":\"$qtyText\"")
                    }
                    if (pxText != null) append(",\"price\":\"$pxText\"")
                    append("}")
                }
                val id = signed(HttpMethod.Post, "/api/v1/trade/order", body = body).obj?.get("data")?.obj?.let { (it["orderId"] as? JsonPrimitive)?.content }
                    ?: throw BrokerException("Pionex: no order id in the answer", unsure = true)
                val d = runCatching { signed(HttpMethod.Get, "/api/v1/trade/order", mapOf("orderId" to id, "symbol" to "${rules.base}_${rules.quote}")).obj?.get("data")?.obj }.getOrNull()
                val filled = d?.get("filledSize").num() ?: 0.0
                val funds = d?.get("filledAmount").num() ?: 0.0
                val fee = quoteFee(d?.get("fee").num(), d?.str("feeCoin"), rules, funds / filled)
                PlacedOrder(id, d?.str("status")?.lowercase() ?: "open", qty, filled, if (filled > 0) funds / filled else px, fee)
            }
        }
    }

    /** An order looked up says nothing about its fees: its trades do. Empty when they can't be read, so the order is still booked. */
    private suspend fun binanceTrades(rules: MarketRules, orderId: String): List<JsonObject> = try {
        signed(HttpMethod.Get, "/api/v3/myTrades", mapOf("symbol" to rules.base + rules.quote, "orderId" to orderId)).arr.orEmpty().mapNotNull { it.obj }
    } catch (_: BrokerException) {
        emptyList()
    }

    private fun binanceFee(fills: List<JsonObject>, rules: MarketRules): Double =
        fills.sumOf { quoteFee(it["commission"].num(), it.str("commissionAsset"), rules, it["price"].num() ?: 0.0) }

    /** [fee] in the quote currency: exchanges often take a buy's fee in the coin bought. A third coin (BNB, KCS) has no price here and counts as 0. */
    private fun quoteFee(fee: Double?, currency: String?, rules: MarketRules, price: Double): Double = when {
        fee == null -> 0.0
        currency == rules.quote -> fee
        currency == rules.base && price.isFinite() -> fee * price
        else -> 0.0
    }

    /**
     * The order placed with [clientId] at [sentAt], or null when the exchange has none (#425). KuCoin's own lookup by client id
     * also says "not found" for finished orders, so its order lists are searched instead.
     */
    suspend fun findOrder(rules: MarketRules, clientId: String, sentAt: Long, amount: Double, price: Double?): PlacedOrder? {
        fun placed(id: String?, status: String, filled: Double, funds: Double, fee: Double) =
            PlacedOrder(id.orEmpty(), status, amount, filled, if (filled > 0 && funds > 0) funds / filled else price, fee)
        fun JsonObject.id(key: String) = (this[key] as? JsonPrimitive)?.content
        fun JsonObject.filled(key: String) = this[key].num() ?: throw BrokerException("${kind.title}: the answer doesn't say how much filled", unsure = true)
        return try {
            when (kind) {
                BrokerKind.Binance -> {
                    val o = signed(HttpMethod.Get, "/api/v3/order", mapOf("symbol" to rules.base + rules.quote, "origClientOrderId" to clientId)).obj
                        ?: throw BrokerException("Binance: unexpected order answer", unsure = true)
                    val filled = o.filled("executedQty")
                    val trades = if (filled > 0) binanceTrades(rules, o.id("orderId").orEmpty()) else emptyList()
                    placed(o.id("orderId"), o.str("status").orEmpty().lowercase(), filled, o["cummulativeQuoteQty"].num() ?: 0.0, binanceFee(trades, rules))
                }
                BrokerKind.KuCoin -> {
                    val o = listOf("active", "done").firstNotNullOfOrNull { status ->
                        val params = mapOf("symbol" to "${rules.base}-${rules.quote}", "status" to status, "startAt" to "${sentAt - 60_000}")
                        val items = signed(HttpMethod.Get, "/api/v1/orders", params).obj?.get("data")?.obj?.get("items")?.arr
                            ?: throw BrokerException("KuCoin: unexpected order list", unsure = true)
                        items.mapNotNull { it.obj }.firstOrNull { it.str("clientOid") == clientId }
                    }
                    o?.let {
                        val active = (it["isActive"] as? JsonPrimitive)?.booleanOrNull
                        val filled = it.filled("dealSize")
                        val funds = it["dealFunds"].num() ?: 0.0
                        val fee = quoteFee(it["fee"].num(), it.str("feeCurrency"), rules, funds / filled)
                        placed(it.str("id"), if (active != false) "open" else if (filled > 0) "filled" else "canceled", filled, funds, fee)
                    }
                }
                BrokerKind.Pionex -> {
                    val o = signed(HttpMethod.Get, "/api/v1/trade/orderByClientOrderId", mapOf("clientOrderId" to clientId)).obj?.get("data")?.obj
                        ?: throw BrokerException("Pionex: unexpected order answer", unsure = true)
                    val filled = o.filled("filledSize")
                    val funds = o["filledAmount"].num() ?: 0.0
                    val fee = quoteFee(o["fee"].num(), o.str("feeCoin"), rules, funds / filled)
                    placed(o.id("orderId"), o.str("status")?.lowercase() ?: "open", filled, funds, fee)
                }
            }
        } catch (e: BrokerException) {
            if (e.code in NO_ORDER_CODES) null else throw e
        }
    }

    /** Non-zero balances, and whether the keys may trade (where the exchange says so). */
    suspend fun account(): BrokerAccount = when (kind) {
        BrokerKind.Binance -> {
            val o = signed(HttpMethod.Get, "/api/v3/account").obj ?: throw BrokerException("Binance: unexpected account data")
            val balances = o["balances"]?.arr.orEmpty().mapNotNull { b -> b.obj?.let { Balance(it.str("asset") ?: return@mapNotNull null, it["free"].num() ?: 0.0, it["locked"].num() ?: 0.0) } }
            val canTrade = (o["canTrade"] as? JsonPrimitive)?.booleanOrNull
            BrokerAccount(kind, balances.filter { it.total > 0 }, if (canTrade == true) Permission.Trade else if (canTrade == false) Permission.Read else Permission.Unknown)
        }
        BrokerKind.KuCoin -> {
            val rows = signed(HttpMethod.Get, "/api/v1/accounts").obj?.get("data")?.arr.orEmpty()
            val by = LinkedHashMap<String, Balance>()
            rows.forEach { r ->
                val o = r.obj ?: return@forEach
                val c = o.str("currency") ?: return@forEach
                val avail = o["available"].num() ?: 0.0
                val holds = o["holds"].num() ?: 0.0
                by[c] = by[c]?.let { Balance(c, it.free + avail, it.used + holds) } ?: Balance(c, avail, holds)
            }
            BrokerAccount(kind, by.values.filter { it.total > 0 }, Permission.Unknown)
        }
        BrokerKind.Pionex -> {
            val rows = signed(HttpMethod.Get, "/api/v1/account/balances").obj?.get("data")?.obj?.get("balances")?.arr.orEmpty()
            val balances = rows.mapNotNull { r -> r.obj?.let { Balance(it.str("coin") ?: return@mapNotNull null, it["free"].num() ?: 0.0, it["frozen"].num() ?: 0.0) } }
            BrokerAccount(kind, balances.filter { it.total > 0 }, Permission.Unknown)
        }
    }
}
