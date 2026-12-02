// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.symbols

import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.ui.SymbolText
import io.github.damarxrider.tradebot.ui.symbolTip
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The product name under the ticker (#310): the same rules as the desktop's tests/test_names.py. Names are made up. */
class SymbolNamesTest {
    private fun names(table: Map<String, String>, asked: MutableList<String> = mutableListOf()) =
        SymbolNames { symbol -> asked += symbol; table[symbol] }

    @Test
    fun anUnknownNameIsEmptySoTheRowShowsTheTickerAlone() = runTest {
        val n = names(emptyMap())
        assertEquals("", n.name("TMP.DE"))
        n.fetch(listOf("TMP.DE"))
        assertEquals("", n.name("TMP.DE"))
    }

    @Test
    fun fetchFillsNamesAndAsksOncePerSymbol() = runTest {
        val asked = mutableListOf<String>()
        val n = names(mapOf("SAP.DE" to "SAP SE"), asked)
        assertTrue(n.fetch(listOf("SAP.DE", "TMP.DE")))
        assertFalse(n.fetch(listOf("SAP.DE", "TMP.DE")), "nothing new: no second lookup")
        assertEquals(listOf("SAP.DE", "TMP.DE"), asked)
        assertEquals("SAP SE", n.name("SAP.DE"))
    }

    @Test
    fun aRememberedDescriptionWinsOverTheLookupAndIsNotAskedFor() = runTest {
        val asked = mutableListOf<String>()
        val n = names(mapOf("UU2.DE" to "Lookup Inc."), asked)
        n.remember("UU2.DE", "  Example   Holdings Inc. ")
        n.fetch(listOf("UU2.DE"))
        assertEquals("Example Holdings Inc.", n.name("UU2.DE"))
        assertTrue(asked.isEmpty())
    }

    @Test
    fun learnedNamesDoNotReplaceWhatIsKnown() {
        val n = SymbolNames()
        n.remember("AAA.DE", "Alpha Example ETF")
        n.learn("AAA.DE", "Something else")
        n.learn(listOf(SymbolInfo("BBB.DE", "Beta Example AG"), SymbolInfo("CCC.DE", "")))
        assertEquals("Alpha Example ETF", n.name("AAA.DE"))
        assertEquals("Beta Example AG", n.name("BBB.DE"))
        assertEquals("", n.name("CCC.DE"))
    }

    @Test
    fun aFailingLookupLeavesABareTickerAndIsNotRetried() = runTest {
        var calls = 0
        val n = SymbolNames { calls++; throw MarketDataException("offline") }
        assertFalse(n.fetch(listOf("SAP.DE")))
        n.fetch(listOf("SAP.DE"))
        assertEquals("", n.name("SAP.DE"))
        assertEquals(1, calls)
    }

    @Test
    fun aRatioShowsBothLegsOnOneLineAndItsTickerWithADivisionSign() = runTest {
        val n = names(mapOf("AAA.DE" to "Alpha ETF", "BBB.DE" to "Beta AG"))
        n.fetch(listOf("AAA.DE:BBB.DE")) // the legs are looked up, not the pair
        assertEquals("Alpha ETF ÷ Beta AG", n.name("AAA.DE:BBB.DE"))
        assertEquals("AAA.DE ÷ BBB.DE", SymbolNames.tickerText("AAA.DE:BBB.DE"))
    }

    @Test
    fun aRatioWithOneUnknownLegShowsThatLegsTickerAndNoneGivesNothing() = runTest {
        val n = names(mapOf("AAA.DE" to "Alpha ETF"))
        n.fetch(listOf("AAA.DE:TMP.DE", "TMP.DE:ZZZ.DE"))
        assertEquals("Alpha ETF ÷ TMP.DE", n.name("AAA.DE:TMP.DE"))
        assertEquals("", n.name("TMP.DE:ZZZ.DE"))
    }

    @Test
    fun aPerpetualContractIsOneSymbolNotARatio() {
        assertNull(SymbolNames.splitPair("BTC/USDT:USDT"))
        assertEquals("BTC/USDT:USDT", SymbolNames.tickerText("BTC/USDT:USDT"))
        assertEquals(listOf("BTC/USDT", "ETH/USDT"), SymbolNames.splitPair("BTC/USDT:ETH/USDT"))
    }

    @Test
    fun theLookupTakesTheExactMatchAndNamesCryptoPairsLikeTheDesktop() = runTest {
        val search: suspend (String) -> List<SymbolInfo> = { q ->
            when (q) {
                "SAP.DE" -> listOf(SymbolInfo("SAP.DE.X", "Not it"), SymbolInfo("SAP.DE", "SAP SE"))
                "BTC-USD" -> listOf(SymbolInfo("BTC/USD", "Bitcoin USD"))
                "SOL-USD" -> listOf(SymbolInfo("SOL/USD", "Solana USD"))
                else -> emptyList()
            }
        }
        val lookup = nameLookup(search)
        assertEquals("SAP SE", lookup("SAP.DE"))
        assertNull(lookup("NOPE.DE"))
        assertEquals("Bitcoin / TetherUS", lookup("BTC/USDT"))
        assertEquals("Solana / Bitcoin", lookup("SOL/BTC"))
        assertNull(lookup("XXX/USDT"), "an unknown coin has no name")
    }

    @Test
    fun aTickerTheSearchLacksIsNamedByItsChart() = runTest {
        val lookup = nameLookup({ emptyList() }, { if (it == "XNAS.F") "Example Nasdaq 100 UCITS ETF" else null })
        assertEquals("Example Nasdaq 100 UCITS ETF", lookup("XNAS.F"))
        assertNull(lookup("NOPE.F"))
        assertNull(lookup("BTC/USDT"), "a pair is never asked of the chart")
    }

    // -- the row model --------------------------------------------------------------------------------------------
    @Test
    fun theRowTextPutsTheNameUnderTheTickerAndDegradesToTheTickerAlone() {
        val n = SymbolNames()
        n.remember("XNAS.F", "Example Nasdaq 100 UCITS ETF 1C")
        assertEquals(SymbolText("XNAS.F", "Example Nasdaq 100 UCITS ETF 1C"), SymbolText.of("XNAS.F", n))
        assertEquals(SymbolText("TMP.DE", ""), SymbolText.of("TMP.DE", n), "unknown: no placeholder")
        assertNull(symbolTip(SymbolText.of("TMP.DE", n)), "no name, no tip")
    }

    @Test
    fun theDetailFollowsTheNameAndStandsAloneWithout() {
        val n = SymbolNames()
        n.remember("XNAS.F", "Example ETF")
        assertEquals("Example ETF · Xetra", SymbolText.of("XNAS.F", n, detail = "Xetra").name)
        assertEquals("Xetra", SymbolText.of("TMP.DE", n, detail = "Xetra").name)
        assertEquals("Own name", SymbolText.of("XNAS.F", n, name = "Own name").name, "an explicit name overrides")
    }

    @Test
    fun aRatioRowHasBothTickersAndBothNamesOnOneLineAndTheTipHasTheWholeText() {
        val n = SymbolNames()
        n.remember("AAA.DE", "Alpha ETF")
        n.remember("BBB.DE", "Beta AG")
        val text = SymbolText.of("AAA.DE:BBB.DE", n)
        assertEquals("AAA.DE ÷ BBB.DE", text.ticker)
        assertEquals("Alpha ETF ÷ Beta AG", text.name)
        assertEquals("AAA.DE ÷ BBB.DE\nAlpha ETF ÷ Beta AG", symbolTip(text))
    }
}
