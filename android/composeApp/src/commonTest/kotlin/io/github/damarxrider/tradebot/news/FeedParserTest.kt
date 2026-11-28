// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalTime::class)

package io.github.damarxrider.tradebot.news

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

class FeedParserTest {
    private val now = Instant.parse("2026-11-28T12:00:00Z")

    @Test
    fun rssItemsKeepTitleLinkDateAndCleanedSummary() {
        val items = parseFeed(RSS_FIXTURE, "CoinDesk", now)
        assertEquals(3, items.size, "items without a link or with a script link are skipped")
        val btc = items[0]
        assertEquals("Bitcoin ETF inflows hit two-week high as price retakes \$64K", btc.title)
        assertEquals("https://example.com/btc-etf?utm_source=rss", btc.url)
        assertEquals("CoinDesk", btc.publisher)
        assertEquals(Instant.parse("2026-11-28T10:15:00Z"), btc.published)
        assertEquals("Spot bitcoin funds took in more money…", btc.summary)
    }

    @Test
    fun rssSourceElementNamesThePublisherAndDcDateIsRead() {
        val sol = parseFeed(RSS_FIXTURE, "Google News", now)[1]
        assertEquals("Solana validator update ships with lower fees & faster blocks", sol.title)
        assertEquals("The Block", sol.publisher)
        assertEquals(Instant.parse("2026-11-28T08:00:00Z"), sol.published)
        assertEquals("Validators upgraded overnight.", sol.summary)
    }

    @Test
    fun unreadableDateFallsBackToNow() {
        assertEquals(now, parseFeed(RSS_FIXTURE, "x", now)[2].published)
    }

    @Test
    fun atomEntriesUseTheAlternateLinkAndPublishedDate() {
        val items = parseFeed(ATOM_FIXTURE, "Example", now)
        assertEquals(2, items.size)
        val nvda = items[0]
        assertEquals("https://example.org/nvda", nvda.url)
        assertEquals(Instant.parse("2026-11-28T08:30:00Z"), nvda.published)
        assertEquals("Chip suppliers rose as \$NVDA and AVGO gained.", nvda.summary)
        assertEquals("https://example.org/fed", items[1].url)
        assertEquals(Instant.parse("2026-11-27T22:00:00Z"), items[1].published)
    }

    @Test
    fun malformedXmlThrowsFeedException() {
        listOf(
            "",
            "not xml at all",
            "<rss><channel><item><title>x</title></channel></rss>",
            "<rss><channel>",
            "<rss></rss><rss></rss>",
            "<rss attr=unquoted></rss>",
            "<rss><![CDATA[never closed</rss>",
            "<rss><!-- never closed </rss>",
        ).forEach { bad ->
            assertFailsWith<FeedException>("input: $bad") { parseFeed(bad, "x", now) }
        }
    }

    @Test
    fun entityDeclarationsAreRefused() {
        val bomb = """<?xml version="1.0"?><!DOCTYPE lolz [<!ENTITY lol "lol"><!ENTITY lol2 "&lol;&lol;">]><rss>&lol2;</rss>"""
        assertFailsWith<FeedException> { parseFeed(bomb, "x", now) }
    }

    @Test
    fun everyTruncatedFeedEitherParsesOrThrowsFeedException() {
        for (feed in listOf(RSS_FIXTURE, ATOM_FIXTURE)) {
            for (end in feed.indices step 3) {
                try {
                    parseFeed(feed.substring(0, end), "x", now)
                } catch (_: FeedException) {
                    // expected for most cuts
                } catch (e: Throwable) {
                    fail("cut at $end threw ${e::class.simpleName}: ${e.message}")
                }
            }
        }
    }

    @Test
    fun deepNestingIsRefusedInsteadOfOverflowing() {
        val deep = "<a>".repeat(10_000) + "</a>".repeat(10_000)
        assertFailsWith<FeedException> { parseFeed(deep, "x", now) }
    }

    @Test
    fun feedWithoutItemsIsEmpty() {
        assertTrue(parseFeed("<rss><channel><title>t</title></channel></rss>", "x", now).isEmpty())
    }

    @Test
    fun rfc822DatesWithNamedZonesAndTwoDigitYears() {
        assertEquals(Instant.parse("2026-11-28T15:00:00Z"), parseFeedDate("Sat, 28 Nov 2026 10:00:00 EST"))
        assertEquals(Instant.parse("2026-11-28T10:00:00Z"), parseFeedDate("28 Nov 26 10:00 GMT"))
        assertEquals(Instant.parse("2026-11-28T08:30:00Z"), parseFeedDate("Sat, 28 Nov 2026 10:00:00 +0130"))
        assertEquals(Instant.parse("2026-02-01T00:00:00Z"), parseFeedDate("Sun, 1 Feb 2026 00:00:00"))
    }

    @Test
    fun isoDatesWithOffsetsAndFractions() {
        assertEquals(Instant.parse("2026-11-28T14:00:00Z"), parseFeedDate("2026-11-28T09:00:00.123-05:00"))
        assertEquals(Instant.parse("2026-11-28T00:00:00Z"), parseFeedDate("2026-11-28"))
        assertEquals(Instant.parse("1999-12-31T23:59:59Z"), parseFeedDate("1999-12-31T23:59:59Z"))
    }

    @Test
    fun unreadableDatesAreNull() {
        listOf("", "yesterday", "Sat, 28 Foo 2026 10:00:00 GMT", "2026-13-01T00:00:00Z", "28 Nov 2026 10:00 XYZ").forEach {
            assertNull(parseFeedDate(it), it)
        }
    }

    @Test
    fun cleanTextStripsTagsDecodesEntitiesAndShortens() {
        assertEquals("a & b — c", cleanText("<b>a</b> &amp; b &mdash; c", 100))
        assertEquals("abcd…", cleanText("abcdefgh", 5))
        assertEquals("café 🚀", cleanText("caf&#233; &#x1F680;", 100))
        assertEquals("&bogus; stays", cleanText("&bogus; stays", 100))
    }
}
