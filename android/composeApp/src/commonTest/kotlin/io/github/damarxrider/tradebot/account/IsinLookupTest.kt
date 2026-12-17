// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.data.OpenFigiClient
import io.github.damarxrider.tradebot.data.WikidataClient
import io.github.damarxrider.tradebot.data.pickFor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The ISIN lookup beyond OpenFIGI's euro lines (#314), on made-up ISINs and fake sources: the same cases as the desktop's tests/test_isin_lookup.py. */
class IsinLookupTest {
    private val header = "date;time;status;reference;description;assetType;type;isin;shares;price;amount;fee;tax;currency\n"
    private val a = "XX0000000001"
    private val b = "XX0000000002"
    private val c = "XX0000000003"

    private fun line(day: String, name: String, kind: String, isin: String, shares: String) =
        "$day;01:00:00;Executed;\"R$day$isin\";\"$name\";Security;$kind;$isin;$shares;10,00;;0,00;0,00;EUR"

    private fun export(vararg lines: String) = parseScalable(header + lines.joinToString("\n") + "\n")

    private fun d(y: Int, m: Int, day: Int) = io.github.damarxrider.tradebot.data.Day(y, m, day).epochDay.toLong()

    @Test
    fun anExchangeOnOneDayWithEqualSharesLinksTheTwoIsins() {
        val rows = export(
            line("2025-01-02", "Acme Pref", "Buy", a, "2"),
            line("2025-03-03", "Acme Pref", "Corporate action", a, "-2"),
            line("2025-03-03", "Acme Common", "Corporate action", b, "2"),
        )
        assertEquals(mapOf(a to listOf(b), b to listOf(a)), isinRelations(rows))
    }

    @Test
    fun aSplitIsNoRelationButANewLineWithTheSameNameIs() {
        val split = export(line("2025-03-03", "Acme", "Corporate action", a, "-2"), line("2025-03-03", "Acme", "Corporate action", b, "20"))
        assertEquals(emptyMap(), isinRelations(split), "other numbers of shares")
        // a new ISIN line: the new ISIN comes in, the old one is written out by the broker a day later
        val newLine = export(
            line("2025-01-02", "Acme AG", "Buy", a, "3"), line("2025-03-03", "ACME AG", "Corporate action", b, "3"),
            line("2025-03-04", "Acme AG", "Corporate action", a, "-3"),
        )
        assertEquals(mapOf(b to listOf(a), a to listOf(b)), isinRelations(newLine))
        val legal = export(
            line("2025-01-02", "Acme", "Buy", a, "3"), line("2025-03-03", "ACME AG", "Corporate action", b, "3"),
            line("2025-03-05", "Acme", "Corporate action", a, "-3"),
        )
        assertEquals(mapOf(b to listOf(a), a to listOf(b)), isinRelations(legal), "the legal form is not part of the name")
        val other = export(
            line("2025-01-02", "Beta AG", "Buy", a, "3"), line("2025-03-03", "ACME AG", "Corporate action", b, "3"),
            line("2025-03-04", "Beta AG", "Corporate action", a, "-3"),
        )
        assertEquals(emptyMap(), isinRelations(other), "another name")
    }

    @Test
    fun aNewLineNeedsTheOldIsinWrittenOutSoonWithNothingTradedBetween() {
        val late = export(
            line("2025-01-02", "Acme", "Buy", a, "3"), line("2025-03-03", "ACME AG", "Corporate action", b, "3"),
            line("2025-04-03", "Acme", "Corporate action", a, "-3"),
        )
        assertEquals(emptyMap(), isinRelations(late), "written out a month later: another event")
        val traded = export(
            line("2025-01-02", "Acme", "Buy", a, "3"), line("2025-03-03", "ACME AG", "Corporate action", b, "3"),
            line("2025-03-04", "Acme", "Buy", a, "1"), line("2025-03-05", "Acme", "Corporate action", a, "-4"),
        )
        assertEquals(emptyMap(), isinRelations(traded), "bought in between: the old line was still trading")
    }

    @Test
    fun subscriptionRightsAreNotANewLineOfTheSharesTheyCameWith() {
        // a rights issue (#387): the rights come in alone under the company's name, as many as the shares held, and are sold for
        // a few cents; the shares are not written out. Not the same security: the rights' sale is no fill of the shares
        val tradedOn = export(
            line("2025-01-02", "Acme", "Buy", a, "3"),
            line("2025-03-03", "ACME AG", "Corporate action", b, "3"),
            line("2025-03-10", "ACME AG", "Sell", b, "3"),
            line("2025-05-02", "Acme", "Sell", a, "3"),
        )
        assertEquals(emptyMap(), isinRelations(tradedOn))
        val held = export(
            line("2025-01-02", "Acme", "Buy", a, "3"),
            line("2025-03-03", "ACME AG", "Corporate action", b, "3"),
            line("2025-03-10", "ACME AG", "Sell", b, "3"),
        )
        assertEquals(emptyMap(), isinRelations(held), "the shares kept and never traded again")
    }

    @Test
    fun rightsAreNotLinkedWhenTheSharesChangeIsinWithinDays() {
        // the shares are exchanged 1:1 for a new ISIN three days after the rights came in: that write-out is an exchange of its
        // own (an ISIN comes in the same day), not the rights' other half
        val rows = export(
            line("2025-01-02", "Acme", "Buy", a, "3"),
            line("2025-03-03", "ACME AG", "Corporate action", b, "3"),
            line("2025-03-04", "ACME AG", "Sell", b, "3"),
            line("2025-03-06", "Acme", "Corporate action", a, "-3"),
            line("2025-03-06", "Acme Holding", "Corporate action", c, "3"),
        )
        assertEquals(mapOf(a to listOf(c), c to listOf(a)), isinRelations(rows))
    }

    /** Shares bought, rights booked in alone under the company's name and sold for cents (#387). */
    private fun rightsIssue() = export(
        line("2025-01-02", "Acme", "Buy", a, "3"),
        line("2025-03-03", "ACME AG", "Corporate action", b, "3"),
        line("2025-03-10", "ACME AG", "Sell", b, "3"),
    )

    @Test
    fun theIsinsTheOldRuleTookForANewLineAreKnownByTheirBookings() {
        val rights = rightsIssue()
        assertEquals(setOf(b), formerlyBorrowed(rights, isinRelations(rights)), "the rights, not the shares")
        val newLine = export(
            line("2025-01-02", "Acme AG", "Buy", a, "3"), line("2025-03-03", "ACME AG", "Corporate action", b, "3"),
            line("2025-03-04", "Acme AG", "Corporate action", a, "-3"),
        )
        assertEquals(emptySet(), formerlyBorrowed(newLine, isinRelations(newLine)), "still one security by the current rules")
        val exchange = export(
            line("2025-01-02", "Acme Pref", "Buy", a, "2"), line("2025-03-03", "Acme Pref", "Corporate action", a, "-2"),
            line("2025-03-03", "Acme Common", "Corporate action", b, "2"),
        )
        assertEquals(emptySet(), formerlyBorrowed(exchange, isinRelations(exchange)))
    }

    @Test
    fun theRightsLoseTheirOldPickWhateverTickerTheSharesCarry() {
        // #387: decided by the bookings, not by comparing tickers: the shares on another venue (SHR.F), found again as something
        // else in the same import, or typed over by the user change nothing
        val rights = rightsIssue()
        val borrowed = formerlyBorrowed(rights, isinRelations(rights))
        for (shares in listOf("SHR.F", "SHR.DE", "OTHER.DE", "")) {
            val stored = mapOf(a to shares, b to "SHR.DE").filterValues { it.isNotEmpty() }
            assertEquals(null, rememberedCandidate(b, stored, borrowed), "not offered again, shares as '$shares'")
            assertEquals(KeptTicker("", false), keptTicker(b, "", stored, borrowed), "forgotten, shares as '$shares'")
        }
        assertEquals(KeptTicker("RGT.DE", true), keptTicker(b, "RGT.DE", mapOf(b to "SHR.DE"), borrowed), "a listing of their own is kept")
    }

    @Test
    fun aFailedLookupKeepsTheRememberedPick() {
        // after the update every remembered pick is looked up again; a lookup that finds nothing (offline, a source failing) must
        // not cost a pick: it stays, unsettled, and is looked up again next import
        val rights = rightsIssue()
        val borrowed = formerlyBorrowed(rights, isinRelations(rights))
        val stored = mapOf(a to "SHR.DE", b to "SHR.DE", c to "MINE")
        assertEquals(KeptTicker("SHR.DE", false), keptTicker(a, "", stored, borrowed), "the shares offline: kept")
        assertEquals(KeptTicker("MINE", false), keptTicker(c, "", stored, borrowed), "a typed pick survives a failure")
        assertEquals("MINE", rememberedCandidate(c, stored, borrowed))
        assertEquals(KeptTicker("NEW.DE", true), keptTicker(c, "NEW.DE", stored, borrowed), "found: settled")
        assertEquals(KeptTicker("", false), keptTicker("XX0000000009", "", stored, borrowed), "nothing at all")
    }

    @Test
    fun aDelistedIsinTakesItsSuccessorsListingAndHistory() = kotlinx.coroutines.test.runTest {
        val listings = mapOf(a to listOf("GY" to "OLDP"), b to listOf("GY" to "NEWC"))
        val spans = mapOf("OLDP.DE" to (d(2020, 1, 2) to d(2025, 3, 3)), "NEWC.DE" to (d(2010, 1, 4) to d(2025, 12, 1)))
        val got = pickFor(relatedGroup(a, mapOf(a to listOf(b), b to listOf(a))), listings, d(2021, 5, 3), null, { spans[it] }, { emptyList() }, { emptyList() })
        assertEquals("NEWC.DE", got.pick)
    }

    @Test
    fun theWiderSourcesAreAskedOnlyWhenNoEuroLineReachesBack() = kotlinx.coroutines.test.runTest {
        val now = d(2025, 12, 1)
        val figi = mapOf(a to listOf("GY" to "ACME", "US" to "ACME", "LN" to "ACME"), b to listOf("GY" to "FULL"), c to listOf("XX" to "UNUSED"))
        val spans = mapOf(
            "ACME.DE" to (d(2025, 6, 1) to now), "ACME" to (d(2019, 1, 2) to now), "FULL.DE" to (d(2019, 1, 2) to now), "WIKI" to (d(2018, 1, 2) to now),
        )
        val asked = mutableListOf<String>()
        suspend fun pick(isin: String) = pickFor(
            listOf(isin), figi, d(2020, 1, 3), null, { spans[it] },
            { asked += "search $it"; emptyList() }, { asked += "wiki $it"; if (it == c) listOf("WIKI") else emptyList() },
        ).pick
        assertEquals("ACME", pick(a))
        assertEquals("FULL.DE", pick(b))
        assertEquals("WIKI", pick(c))
        assertTrue("search $b" !in asked, "a covering euro line ends the search")
    }

    @Test
    fun tickersAreSpelledAsYahooDoesAndWikidataAnswersParse() {
        assertEquals(listOf("BRK-B.DE"), OpenFigiClient.euroCandidates(listOf("GY" to "BRK/B")))
        assertEquals(listOf("WOLF", "WOLF.L", "WOLF.MX"), OpenFigiClient.homeCandidates(listOf("MM" to "WOLF*", "GY" to "X", "US" to "WOLF", "LN" to "WOLF")))
        fun row(qid: String, t: String) = """{"ex":{"value":"http://www.wikidata.org/entity/$qid"},"t":{"value":"$t"}}"""
        val text = """{"results":{"bindings":[${listOf(row("Q82059", "WOLF"), row("Q13677", "WOLF"), row("Q171240", "VOD"), row("Q1", "NOPE")).joinToString(",")}]}}"""
        assertEquals(listOf("WOLF", "VOD.L"), WikidataClient.parse(text))
        assertEquals(emptyList(), WikidataClient.parse("{}"))
    }
}
