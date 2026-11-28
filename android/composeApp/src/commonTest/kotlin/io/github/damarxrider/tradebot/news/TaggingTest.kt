// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalTime::class)

package io.github.damarxrider.tradebot.news

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

class TaggingTest {
    private fun item(title: String, summary: String = "") =
        NewsItem(title, "x", "https://e.com", Instant.parse("2026-11-28T00:00:00Z"), summary)

    @Test
    fun cryptoSymbolsAreRecognisedByPairOrYahooSuffix() {
        assertTrue(isCrypto("BTC/USDT"))
        assertTrue(isCrypto("eth-usd"))
        assertFalse(isCrypto("NVDA"))
        assertFalse(isCrypto("SAP.DE"))
        assertFalse(isCrypto("BRK-B"))
    }

    @Test
    fun baseTickerDropsTheQuote() {
        assertEquals("BTC", baseTicker("btc/usdt"))
        assertEquals("BRK", baseTicker("BRK-B"))
        assertEquals("SAP.DE", baseTicker("SAP.DE"))
    }

    @Test
    fun stockTickerMatchesOnlyAsAWholeCapitalisedWord() {
        val symbols = listOf("NVDA")
        assertEquals(listOf("NVDA"), matchSymbols(item("NVDA rallies"), symbols))
        assertEquals(listOf("NVDA"), matchSymbols(item("Buy \$NVDA now"), symbols))
        assertEquals(listOf("NVDA"), matchSymbols(item("Chips", "suppliers of NVDA rose"), symbols))
        assertEquals(emptyList(), matchSymbols(item("nvda rallies"), symbols))
        assertEquals(emptyList(), matchSymbols(item("NVDAX fund launches"), symbols))
    }

    @Test
    fun cryptoMatchesTickerOrCoinNameInAnyCase() {
        val symbols = listOf("BTC/USDT", "XRP/USDT")
        assertEquals(listOf("BTC/USDT"), matchSymbols(item("Bitcoin tops \$64K"), symbols))
        assertEquals(listOf("BTC/USDT"), matchSymbols(item("btc miners sell"), symbols))
        assertEquals(listOf("XRP/USDT"), matchSymbols(item("Ripple wins appeal"), symbols))
    }

    @Test
    fun everyMentionedSymbolIsTaggedInWatchlistOrder() {
        val symbols = listOf("AVGO", "NVDA", "SPY")
        assertEquals(listOf("AVGO", "NVDA"), matchSymbols(item("NVIDIA and NVDA suppliers like AVGO gain"), symbols))
    }

    @Test
    fun yahooSymbolMapsStablecoinQuotesToUsd() {
        assertEquals("BTC-USD", yahooSymbol("BTC/USDT"))
        assertEquals("ETH-EUR", yahooSymbol("ETH/EUR"))
        assertEquals("NVDA", yahooSymbol("NVDA"))
    }

    @Test
    fun feedQueriesFollowTheDesktop() {
        val byId = NEWS_SOURCES.associateBy { it.id }
        assertEquals("\"NVDA\" stock", feedQuery(byId.getValue("google_stocks"), "NVDA"))
        assertEquals("SOL solana crypto", feedQuery(byId.getValue("google_crypto"), "SOL/USDT"))
        assertEquals("XRP ripple crypto", feedQuery(byId.getValue("google_crypto"), "XRP/USDT"))
        assertEquals("PEPE crypto crypto", feedQuery(byId.getValue("google_crypto"), "PEPE/USDT"))
        assertEquals("BTC-USD", feedQuery(byId.getValue("yahoo_rss"), "BTC/USDT"))
    }

    @Test
    fun ageReadsLikeTheMockup() {
        val now = Instant.parse("2026-11-28T12:00:00Z")
        assertEquals("now", formatAge(now - 30.seconds, now))
        assertEquals("now", formatAge(now + 5.minutes, now))
        assertEquals("12 min", formatAge(now - 12.minutes, now))
        assertEquals("1 h", formatAge(now - 61.minutes, now))
        assertEquals("23 h", formatAge(now - 23.hours - 59.minutes, now))
        assertEquals("6 d", formatAge(now - 6.days, now))
        assertEquals("Nov 3", formatAge(Instant.parse("2026-11-03T09:00:00Z"), now))
        assertEquals("Feb 29", formatAge(Instant.parse("2024-02-29T09:00:00Z"), now))
    }

    @Test
    fun readerAgeSaysAgo() {
        val now = Instant.parse("2026-11-28T12:00:00Z")
        assertEquals("1 h ago", readerAge(now - 1.hours, now))
        assertEquals("just now", readerAge(now, now))
        assertEquals("Nov 3", readerAge(Instant.parse("2026-11-03T09:00:00Z"), now))
    }
}
