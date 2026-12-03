// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalTime::class)

package io.github.damarxrider.tradebot.news

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

class NewsRepositoryTest {
    private val now = Instant.parse("2026-11-28T12:00:00Z")

    private fun rss(vararg items: Triple<String, String, String>) = buildString {
        append("<rss><channel>")
        for ((title, link, date) in items) append("<item><title>$title</title><link>$link</link><pubDate>$date</pubDate></item>")
        append("</channel></rss>")
    }

    private val general = NewsSource("desk", "Crypto Desk", SourceScope.Crypto, "https://feeds.test/desk")
    private val perSymbol = NewsSource("yahoo_rss", "Yahoo Finance", SourceScope.Any, "https://feeds.test/q?s={q}", perSymbol = true)
    private val broken = NewsSource("broken", "Broken Feed", SourceScope.Any, "https://feeds.test/broken")
    private val down = NewsSource("down", "Down Feed", SourceScope.Any, "https://feeds.test/down")

    private val lock = Mutex()

    private fun repository(sources: List<NewsSource>, requested: MutableList<String> = mutableListOf()): NewsRepository {
        val engine = MockEngine { request ->
            val url = request.url.toString()
            lock.withLock { requested += url } // feeds are fetched at the same time
            when {
                url == "https://feeds.test/desk" -> respond(
                    rss(
                        Triple("Bitcoin tops record as SOL lags", "https://desk.test/a?ref=rss", "Sat, 28 Nov 2026 11:00:00 GMT"),
                        Triple("Quiet day for altcoins", "https://desk.test/b", "Sat, 28 Nov 2026 09:00:00 GMT"),
                    ),
                )
                url.startsWith("https://feeds.test/q?s=BTC-USD") -> respond(
                    rss(
                        // same story as the desk's, other tracking parameter: merged, not listed twice
                        Triple("Bitcoin tops record as SOL lags", "https://desk.test/a?ref=yahoo", "Sat, 28 Nov 2026 11:00:00 GMT"),
                        Triple("ETF flows turn positive", "https://yahoo.test/etf", "Sat, 28 Nov 2026 10:00:00 GMT"),
                    ),
                )
                url.startsWith("https://feeds.test/q?s=NVDA") -> respond(
                    rss(Triple("Chip stocks climb", "https://yahoo.test/chips", "Sat, 28 Nov 2026 08:00:00 GMT")),
                )
                url == "https://feeds.test/broken" -> respond("<rss><channel><item><title>cut off")
                else -> respondError(HttpStatusCode.ServiceUnavailable)
            }
        }
        return NewsRepository(HttpClient(engine), sources, clock = { now })
    }

    @Test
    fun perSymbolFeedsAreAskedPerSymbolAndGeneralFeedsAreTagged() = runTest {
        val requested = mutableListOf<String>()
        val report = repository(listOf(general, perSymbol), requested).fetch(listOf("BTC/USDT", "SOL/USDT", "NVDA"))

        assertTrue(requested.contains("https://feeds.test/q?s=BTC-USD"), requested.toString())
        assertTrue(requested.contains("https://feeds.test/q?s=NVDA"), requested.toString())
        assertEquals(1, requested.count { it == "https://feeds.test/desk" }, "a general feed is fetched once")

        val titles = report.items.map { it.title }
        assertEquals(listOf("Bitcoin tops record as SOL lags", "ETF flows turn positive", "Quiet day for altcoins", "Chip stocks climb"), titles)
        assertEquals(listOf("BTC/USDT", "SOL/USDT"), report.items[0].symbols)
        assertEquals(listOf("BTC/USDT"), report.items[1].symbols, "a per-symbol feed tags its symbol")
        assertEquals(emptyList(), report.items[2].symbols)
        assertEquals(listOf("NVDA"), report.items[3].symbols)
    }

    @Test
    fun aFailingSourceIsReportedAndTheOthersStillCount() = runTest {
        val report = repository(listOf(general, broken, down)).fetch(listOf("BTC/USDT"))
        assertEquals(2, report.items.size)
        assertEquals(setOf("Broken Feed", "Down Feed"), report.errors.keys)
        assertTrue(report.errors.getValue("Down Feed").contains("503"), report.errors.toString())
        assertTrue(report.errors.getValue("Broken Feed").contains("not an RSS or Atom feed"), report.errors.toString())
    }

    @Test
    fun scopedPerSymbolFeedsSkipSymbolsOutsideTheirScope() = runTest {
        val requested = mutableListOf<String>()
        val googleCrypto = NEWS_SOURCES.first { it.id == "google_crypto" }
        repository(listOf(googleCrypto), requested).fetch(listOf("NVDA", "ETH/USDT"))
        assertEquals(1, requested.size, requested.toString())
        assertTrue(requested[0].contains("q=ETH+ethereum+crypto"), requested[0])
    }

    @Test
    fun mergeKeepsNewestFirstAndJoinsSymbolsOfDuplicates() {
        val a = NewsItem("Fed holds rates - Reuters", "Reuters", "https://r.test/fed?x=1", now - 2.hours, symbols = listOf("SPY"))
        val b = NewsItem("Fed holds rates", "Yahoo", "https://y.test/fed", now - 1.hours, symbols = listOf("TLT"))
        val c = NewsItem("Other news", "Yahoo", "https://y.test/other", now, symbols = emptyList())
        val merged = mergeNews(listOf(a, b, c))
        assertEquals(listOf("Other news", "Fed holds rates"), merged.map { it.title })
        assertEquals(listOf("TLT", "SPY"), merged[1].symbols)
    }

    @Test
    fun filterByCategoryAndSymbol() {
        val btc = NewsItem("b", "p", "https://t/1", now, symbols = listOf("BTC/USDT"), scope = SourceScope.Any)
        val untaggedCrypto = NewsItem("c", "p", "https://t/2", now, scope = SourceScope.Crypto)
        val nvda = NewsItem("n", "p", "https://t/3", now, symbols = listOf("NVDA"), scope = SourceScope.Any)
        val other = NewsItem("o", "p", "https://t/4", now, symbols = listOf("TSLA"), scope = SourceScope.Stocks)
        val all = listOf(btc, untaggedCrypto, nvda, other)
        val watchlist = listOf("BTC/USDT", "NVDA")
        assertEquals(all, filterNews(all, NewsCategory.All, watchlist))
        assertEquals(listOf(btc, nvda), filterNews(all, NewsCategory.Watchlist, watchlist))
        assertEquals(listOf(btc, untaggedCrypto), filterNews(all, NewsCategory.Crypto, watchlist))
        assertEquals(listOf(nvda, other), filterNews(all, NewsCategory.Stocks, watchlist))
        assertEquals(listOf(nvda), filterNews(all, NewsCategory.All, watchlist, symbol = "NVDA"))
        assertEquals(emptyList(), filterNews(all, NewsCategory.Crypto, watchlist, symbol = "NVDA"))
    }

    @Test
    fun textAndPublisherFiltersWorkAsTheDesktops() {
        val fed = NewsItem("Fed holds rates", "Reuters", "https://t/1", now, summary = "Bond yields slip")
        val btc = NewsItem("Bitcoin rallies", "CoinDesk", "https://t/2", now, symbols = listOf("BTC/USDT"))
        val all = listOf(fed, btc)
        assertEquals(listOf(fed), filterNews(all, NewsCategory.All, emptyList(), query = "YIELDS"), "the summary counts, any case")
        assertEquals(listOf(btc), filterNews(all, NewsCategory.All, emptyList(), query = "btc/"), "and the symbols")
        assertEquals(listOf(btc), filterNews(all, NewsCategory.All, emptyList(), publisher = "CoinDesk"))
        assertEquals(emptyList(), filterNews(all, NewsCategory.All, emptyList(), query = "fed", publisher = "CoinDesk"))
    }

    @Test
    fun defaultSourcesAreTheDesktopDefaults() {
        assertEquals(
            listOf("yahoo_rss", "google_stocks", "google_crypto", "cnbc", "marketwatch", "coindesk", "cointelegraph", "decrypt", "theblock"),
            NEWS_SOURCES.filter { it.default }.map { it.id },
        )
    }
}
