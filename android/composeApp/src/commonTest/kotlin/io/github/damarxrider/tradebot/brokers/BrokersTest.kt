// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.brokers

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.SecretStore
import io.github.damarxrider.tradebot.hmacSha256
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BrokersTest {
    private class MapStore : KeyValueStore, SecretStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun keys() = map.keys.toSet()
        override fun remove(key: String) { map.remove(key) }
    }

    @Test
    fun hmacMatchesRfc4231() {
        assertEquals("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843", hmacSha256("Jefe".encodeToByteArray(), "what do ya want for nothing?".encodeToByteArray()).hex())
    }

    @Test
    fun signaturesMatchTheExchangesDocsAndPython() {
        // the example in Binance's API docs (SIGNED endpoint security)
        assertEquals(
            "c8db56825ae71d6d79447849e617115f4a920fa2acdcab2b053c4b2838bd6b71",
            binanceSignature(
                "NhqPtmdSJYdKjVHjA7PZj4Mge3R5YNiP1e3UZjInClVN65XAbvqqM6A7H5fATj0j",
                "symbol=LTCBTC&side=BUY&type=LIMIT&timeInForce=GTC&quantity=1&price=0.1&recvWindow=5000&timestamp=1499827319559",
            ),
        )
        // python: base64(hmac(secret, ts + method + path)) and hex(hmac(secret, METHOD + path + "?" + sorted query))
        assertEquals("q6W+oTJej2eKilhgW1F0xX2wazk8Y09gSSmNcZQw0mQ=", kucoinSignature("secret-k", 1_700_000_000_000, "GET", "/api/v1/accounts"))
        assertEquals("Jr0ooeIUF7YhWWDF0akl4+oRxBiBTWk2Vd3xgiOuZ1o=", kucoinPassphrase("secret-k", "my pass"))
        assertEquals(
            "a5c324d26e35120f16ddd5b83ceeff253ef4f2422d807b367ea6207bf30514e4",
            pionexSignature("secret-k", "GET", "/api/v1/account/balances", mapOf("timestamp" to "1700000000000", "a" to "1")),
        )
    }

    @Test
    fun keysAreSavedAsSecretsAndRemovedCompletely() {
        val secrets = MapStore()
        val store = MapStore()
        val keys = BrokerKeys(secrets, store)
        assertFailsWith<IllegalArgumentException> { keys.save(BrokerKind.KuCoin, mapOf("api_key" to "k", "secret" to "s"), false, 1) }
        keys.save(BrokerKind.Binance, mapOf("api_key" to " vmPU123456789Xq2A ", "secret" to "sss"), testnet = true, now = 42)
        assertTrue(store.map.values.none { "sss" in it || "vmPU" in it }, "no key in the plain settings")
        val c = keys.credentials(BrokerKind.Binance)!!
        assertEquals("vmPU123456789Xq2A", c["api_key"])
        assertTrue(c.testnet)
        assertEquals(42, c.added)
        assertEquals(listOf(BrokerKind.Binance), keys.connected)
        keys.setPermission(BrokerKind.Binance, Permission.Trade)
        assertEquals(Permission.Trade, keys.permission(BrokerKind.Binance))
        keys.remove(BrokerKind.Binance)
        assertNull(keys.credentials(BrokerKind.Binance))
        assertTrue(secrets.map.isEmpty() && store.map.isEmpty())
        assertEquals("vmPU•••••••••Xq2A", maskKey("vmPU123456789Xq2A"))
    }

    private fun client(kind: BrokerKind, body: String, status: HttpStatusCode = HttpStatusCode.OK, seen: MutableList<io.ktor.client.request.HttpRequestData>): BrokerClient {
        val engine = MockEngine { req ->
            seen += req
            respond(body, status, headersOf("Content-Type", "application/json"))
        }
        val values = kind.fields.associate { it.key to "${it.key}-v" }
        return BrokerClient(HttpClient(engine), Credentials(kind, values, testnet = kind == BrokerKind.Binance, added = 0), clock = { 1_700_000_000_000 })
    }

    @Test
    fun binanceAccountIsSignedAndParsed() = runTest {
        val seen = mutableListOf<io.ktor.client.request.HttpRequestData>()
        val a = client(BrokerKind.Binance, """{"canTrade":true,"balances":[{"asset":"BTC","free":"0.5","locked":"0.1"},{"asset":"ETH","free":"0","locked":"0"}]}""", seen = seen).account()
        assertEquals(listOf(Balance("BTC", 0.5, 0.1)), a.balances)
        assertEquals(Permission.Trade, a.permission)
        val url = seen.single().url.toString()
        assertTrue(url.startsWith("https://testnet.binance.vision/api/v3/account?recvWindow=5000&timestamp=1700000000000&signature="), url)
        assertEquals(binanceSignature("secret-v", "recvWindow=5000&timestamp=1700000000000"), url.substringAfter("signature="))
        assertEquals("api_key-v", seen.single().headers["X-MBX-APIKEY"])
    }

    @Test
    fun kucoinAndPionexAccountsAreSignedAndParsed() = runTest {
        val seen = mutableListOf<io.ktor.client.request.HttpRequestData>()
        val k = client(
            BrokerKind.KuCoin,
            """{"code":"200000","data":[{"currency":"USDT","type":"trade","available":"10","holds":"2"},{"currency":"USDT","type":"main","available":"5","holds":"0"}]}""",
            seen = seen,
        ).account()
        assertEquals(listOf(Balance("USDT", 15.0, 2.0)), k.balances)
        val h = seen.single().headers
        assertEquals(kucoinSignature("secret-v", 1_700_000_000_000, "GET", "/api/v1/accounts"), h["KC-API-SIGN"])
        assertEquals(kucoinPassphrase("secret-v", "password-v"), h["KC-API-PASSPHRASE"])
        assertEquals("2", h["KC-API-KEY-VERSION"])
        seen.clear()
        val p = client(BrokerKind.Pionex, """{"result":true,"data":{"balances":[{"coin":"BTC","free":"1","frozen":"0.5"}]}}""", seen = seen).account()
        assertEquals(listOf(Balance("BTC", 1.0, 0.5)), p.balances)
        assertEquals(pionexSignature("secret-v", "GET", "/api/v1/account/balances", mapOf("timestamp" to "1700000000000")), seen.single().headers["PIONEX-SIGNATURE"])
    }

    @Test
    fun exchangeErrorsCarryTheirMessage() = runTest {
        val seen = mutableListOf<io.ktor.client.request.HttpRequestData>()
        val e = assertFailsWith<BrokerException> {
            client(BrokerKind.Binance, """{"code":-2015,"msg":"Invalid API-key, IP, or permissions for action."}""", HttpStatusCode.Unauthorized, seen).account()
        }
        assertEquals("Binance: Invalid API-key, IP, or permissions for action.", e.message)
        val k = assertFailsWith<BrokerException> { client(BrokerKind.KuCoin, """{"code":"400003","msg":"KC-API-KEY not exists"}""", seen = seen).account() }
        assertEquals("KuCoin: KC-API-KEY not exists", k.message)
    }
}
