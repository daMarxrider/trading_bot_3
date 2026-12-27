// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.heatmap

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.FundamentalsClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class MapStore : KeyValueStore {
    val map = mutableMapOf<String, String>()
    private val lock = Any()
    override fun get(key: String) = synchronized(lock) { map[key] }
    override fun put(key: String, value: String) = synchronized(lock) { map[key] = value }
    override fun remove(key: String) { synchronized(lock) { map.remove(key) } }
}

/** One company of a sector on an exchange; [cap] is in the listing's currency, null when Yahoo leaves it out. */
internal class Firm(
    val symbol: String, val sector: String, val cap: Double?, val exchange: String = "NMS", val currency: String = "USD", val board: String = "b-$symbol",
    val usual: Double = 1e6, val change: Double = 1.0, val price: Double = 100.0,
)

/** Yahoo's screener, histories and exchange rates, CoinGecko and Binance, offline. */
internal class FakeSources {
    val store = MapStore()
    var clock = 1_798_150_000_000L // 2026-12-24
    var firms = listOf<Firm>()
    var funds = mapOf<String, List<Pair<String, Double>>>() // category -> symbol and size
    var shares = mapOf<String, Double>()
    var coins = listOf<String>()
    var stable = listOf<String>()
    var traded = mapOf<String, Double>()
    var yahooCoins = mapOf<String, Double>()

    /** A request whose address or question contains one of these fails; those in [once] only the first time. */
    var broken = setOf<String>()
    var once = setOf<String>()

    /** Holds the screener's answers back until completed. */
    var hold: CompletableDeferred<Unit>? = null
    val asked = mutableListOf<String>()
    private val lock = Mutex()

    private val http = HttpClient(MockEngine { answer(it) })
    val client = HeatClient(http, FundamentalsClient(http, store, { clock }), store) { clock }

    fun questions(part: String) = asked.filter { part in it }
    fun state() = HeatState(client, store) { clock }

    private suspend fun MockRequestHandleScope.answer(request: HttpRequestData): HttpResponseData {
        val what = request.url.toString() + ((request.body as? TextContent)?.text ?: "")
        val fails = lock.withLock {
            asked += what
            (broken + once).any { it in what }.also { once = once.filter { o -> o !in what }.toSet() }
        }
        if ("fc.yahoo.com" in what) return respond("", headers = headersOf(HttpHeaders.SetCookie, "A3=x; path=/"))
        if (fails) return respond("", HttpStatusCode.InternalServerError)
        if ("getcrumb" in what) return respond("crumb")
        val p = request.url.parameters
        return respond(when {
            "finance/screener" in what -> { hold?.await(); screener(what.substringAfter("{").let { "{$it" }) }
            "timeseries" in what -> p["symbol"]!!.let { s -> """{"timeseries":{"result":[{"annualOrdinarySharesNumber":[null,${shares[s]?.let { """{"reportedValue":{"raw":$it}}""" }}]}]}}""" }
            "spark" in what -> spark(p["symbols"]!!.split(","), p["range"]!!)
            "coingecko" in what -> if (p["category"] != null) stable.joinToString(",", "[", "]") { """{"id":"$it"}""" } else coins.joinToString(",", "[", "]")
            "ticker/price" in what -> traded.entries.joinToString(",", "[", "]") { """{"symbol":"${it.key}","price":"${it.value}"}""" }
            else -> error("unexpected request: $what")
        })
    }

    private fun screener(question: String): String {
        val size = Regex("\"size\":(\\d+)").find(question)!!.groupValues[1].toInt()
        val offset = Regex("\"offset\":(\\d+)").find(question)!!.groupValues[1].toInt()
        val rows = if ("\"ETF\"" in question) {
            val known = funds.filterKeys { "\"$it\"" in question }.ifEmpty { if ("categoryname" in question) emptyMap() else funds }
            known.values.flatten().sortedByDescending { it.second }.map { (s, v) -> """{"symbol":"$s","longName":"$s Fund","currency":"USD","netAssets":$v,"regularMarketPrice":10,"regularMarketVolume":5,"regularMarketChangePercent":1}""" }
        } else {
            firms.filter { f ->
                val name = f.sector.split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
                "\"$name\"" in question && ("\"${f.symbol}\"" in question || "\"${f.exchange}\"" in question && (f.cap != null || "intradaymarketcap\",\"" !in question.replace(" ", "")))
            }.sortedByDescending { it.cap ?: 0.0 }.map { f ->
                """{"symbol":"${f.symbol}","longName":"${f.symbol} Works","messageBoardId":"${f.board}","exchange":"${f.exchange}","currency":"${f.currency}",${f.cap?.let { "\"marketCap\":$it," } ?: ""}
                    "regularMarketPrice":${f.price},"regularMarketVolume":${f.usual},"averageDailyVolume3Month":${f.usual},"regularMarketTime":1798150000,"regularMarketChangePercent":${f.change}}"""
            }
        }
        return """{"finance":{"result":[{"total":${rows.size},"quotes":${rows.drop(offset).take(size).joinToString(",", "[", "]")}}]}}"""
    }

    /** A currency is worth half a dollar; a share rose from 50 to 100 a week ago, and from 25 more than two months ago. */
    private fun spark(symbols: List<String>, range: String): String {
        check(symbols.size <= 20) { "more is refused" }
        return symbols.filter { it != "UNKNOWN" }.joinToString(",", """{"spark":{"result":[""", "]}}") { s ->
            val price = if (s.endsWith("=X")) 2.0 else yahooCoins[s] ?: if (s.endsWith("-USD")) null else 100.0
            val day = 86_400L
            val now = clock / 1000
            val closes = listOfNotNull(if (range in listOf("3mo", "6mo", "1y")) now - 70 * day to 25.0 else null, now - 8 * day to 50.0, now to 100.0)
            if (price == null) """{"symbol":"$s"}""" else
                """{"symbol":"$s","response":[{"timestamp":${closes.map { it.first }},"meta":{"regularMarketPrice":$price,"gmtoffset":0},"indicators":{"quote":[{"close":${closes.map { it.second }}}]}}]}"""
        }
    }
}
