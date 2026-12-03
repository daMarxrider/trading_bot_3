// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MarketExtrasTest {
    private val hour = 3_600_000L
    private val day = 24 * hour

    @Test
    fun alignNeverLooksAhead() {
        val times = longArrayOf(0, hour, 2 * hour, 3 * hour)
        // a value stamped at 1h is known at the 1h candle's open; one stamped 1h30 only from 2h
        assertEquals(listOf(Double.NaN, 1.0, 2.0, 2.0), align(listOf(hour to 1.0, hour + hour / 2 to 2.0), times, 0, null).toList())
    }

    @Test
    fun alignHonoursTheLagAndTheMaximumAge() {
        val times = LongArray(6) { it * day }
        val daily = listOf(0L to 10.0) // a daily value known one day later, stale after 2 days
        assertEquals(listOf(Double.NaN, 10.0, 10.0, 10.0, Double.NaN, Double.NaN), align(daily, times, day, 2 * day).toList())
    }

    @Test
    fun theOpenInterestBucketIsTheLongestNotLongerThanACandle() {
        assertEquals("1h", MarketExtras.oiBucket(hour).first)
        assertEquals("4h", MarketExtras.oiBucket(5 * hour).first)
        assertEquals("5m", MarketExtras.oiBucket(60_000).first)
        assertEquals("1d", MarketExtras.oiBucket(7 * day).first)
    }

    private fun candles(n: Int, step: Long, start: Long = 1_700_000_000_000 - 1_700_000_000_000 % day) =
        List(n) { Candle(start + it * step, 1.0, 1.0, 1.0, 1.0, 1.0) }

    @Test
    fun fundingAndOnChainDataAreFetchedAndLinedUp() = runTest {
        val cs = candles(5, day)
        val t0 = cs[0].time
        val urls = mutableListOf<String>()
        val engine = MockEngine { request ->
            urls += request.url.toString()
            val body = when {
                "fundingRate" in request.url.encodedPath -> """[{"fundingTime":${t0 - 8 * hour},"fundingRate":"0.0001"},{"fundingTime":${t0 + day},"fundingRate":"-0.0002"}]"""
                "coinmetrics" in request.url.host -> """{"data":[{"asset":"btc","time":"${Day.ofMillis(t0 - day)}T00:00:00.000000000Z","FlowInExUSD":"500","FlowOutExUSD":"200"}]}"""
                else -> error("unexpected ${request.url}")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val extras = MarketExtras(HttpClient(engine), news = null)
        val (got, errors) = extras.attach("BTC/USDT", cs, setOf("funding_rate", "exchange_netflow"))
        assertEquals(emptyMap(), errors)
        // older than 2 days is stale; exactly 2 days still counts, as the desktop's `age > max_age`
        assertEquals(listOf(0.0001, -0.0002, -0.0002, -0.0002, Double.NaN), got.getValue("funding_rate").toList())
        // the day before t0 is known from t0 (lag 1 day); inflow minus outflow
        assertEquals(300.0, got.getValue("exchange_netflow")[0])
        assertTrue(urls.any { "symbol=BTCUSDT" in it })
        assertTrue(urls.any { "metrics=FlowInExUSD%2CFlowOutExUSD" in it || "metrics=FlowInExUSD,FlowOutExUSD" in it })
    }

    @Test
    fun stocksAndOtherQuotesSayWhyTheyHaveNoCryptoData() = runTest {
        val extras = MarketExtras(HttpClient(MockEngine { error("no request expected") }), news = null)
        val (_, stock) = extras.attach("AAPL", candles(5, day), setOf("funding_rate"))
        assertEquals("AAPL is not a crypto pair", stock["funding_rate"])
        val (_, eur) = extras.attach("BTC/EUR", candles(5, day), setOf("funding_rate"))
        assertTrue(eur.getValue("funding_rate").contains("no USDT perpetual"))
    }

    @Test
    fun fearAndGreedIsOneSeriesForEverySymbol() = runTest {
        var calls = 0
        val cs = candles(3, day)
        val engine = MockEngine {
            calls++
            respond("""{"data":[{"value":"40","timestamp":"${cs[1].time / 1000}"},{"value":"60","timestamp":"${cs[2].time / 1000}"}]}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val extras = MarketExtras(HttpClient(engine), news = null, clock = { 0L })
        val (a, _) = extras.attach("BTC/USDT", cs, setOf("fear_greed"))
        val (b, _) = extras.attach("ETH/USDT", cs, setOf("fear_greed"))
        assertEquals(listOf(Double.NaN, 40.0, 60.0), a.getValue("fear_greed").toList())
        assertEquals(a.getValue("fear_greed").toList(), b.getValue("fear_greed").toList())
        assertEquals(1, calls) // cached for five minutes
    }

    @Test
    fun aKeptSeriesIsToppedUpFromItsLastValueAndNotAskedAgainWithinTheHour() = runTest {
        val store = object : io.github.damarxrider.tradebot.KeyValueStore {
            val map = mutableMapOf<String, String>()
            override fun get(key: String) = map[key]
            override fun put(key: String, value: String) { map[key] = value }
        }
        val cs = candles(3, day)
        val t0 = cs[0].time
        val starts = mutableListOf<Long>()
        val engine = MockEngine { request ->
            starts += request.url.parameters["startTime"]!!.toLong()
            respond("""[{"fundingTime":${t0 + starts.size * hour},"fundingRate":"0.000${starts.size}"}]""", headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        var now = t0 + 3 * day
        fun extras() = MarketExtras(HttpClient(engine), news = null, store = store, wallClock = { now }) // a new start of the app
        extras().attach("BTC/USDT", cs, setOf("funding_rate"))
        extras().attach("BTC/USDT", cs, setOf("funding_rate"))
        assertEquals(1, starts.size, "kept and fresh: no request")
        now += MarketExtras.KEPT_FRESH_MS
        extras().attach("BTC/USDT", cs, setOf("funding_rate"))
        assertEquals(t0 + hour, starts.last(), "only from the last kept value on")
        assertEquals(2, store.map.getValue("extra.funding_rate|BTC/USDT|").split(';').size - 2)
    }
}
