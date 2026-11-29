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

class BrokerException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class Balance(val asset: String, val free: Double, val used: Double) {
    val total: Double get() = free + used
}

class BrokerAccount(val kind: BrokerKind, val balances: List<Balance>, val permission: Permission)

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
            throw BrokerException("${kind.title}: ${e.message ?: e::class.simpleName}", e)
        }
        val text = response.bodyAsText()
        val json = try {
            Json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw BrokerException("${kind.title}: HTTP ${response.status.value}, unreadable response", e)
        }
        val o = json.obj
        val failed = response.status.value >= 400 ||
            (kind == BrokerKind.KuCoin && o?.str("code") != "200000") ||
            (kind == BrokerKind.Pionex && (o?.get("result") as? JsonPrimitive)?.booleanOrNull == false)
        if (failed) {
            val msg = o?.str("msg") ?: o?.str("message") ?: "HTTP ${response.status.value}"
            throw BrokerException("${kind.title}: $msg")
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
