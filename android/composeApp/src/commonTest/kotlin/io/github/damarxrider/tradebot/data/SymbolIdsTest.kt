// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Search by ISIN and WKN, and ETF share classes (#263): the desktop's tests/test_symbols.py cases. */
class SymbolIdsTest {
    @Test
    fun isinsPassTheCheckDigitAndWknsAreSixCharactersWithADigit() {
        assertTrue(isIsin("US0378331005") && isIsin("de0007164600") && isIsin(" IE00B3RBWM25 "))
        assertFalse(isIsin("US0378331006"), "bad check digit: plain text")
        assertFalse(isIsin("APPLEINC1234") || isIsin("US03783310"))
        assertTrue(isWkn("865985") && isWkn("a0rpwh") && isWkn("716460"))
        assertFalse(isWkn("NVIDIA") || isWkn("A0RPWHX") || isWkn("A0RPWO"), "no O or I")
    }

    private fun etf(symbol: String, name: String, via: String = "") = SymbolInfo(symbol, name, "", SymbolCategory.Etfs, via)

    @Test
    fun shareClassComesFromTheNameForEtfsOnly() {
        assertEquals("Acc", shareClass(etf("X", "Vanguard FTSE All-World UCITS ETF USD Acc")))
        assertEquals("Acc", shareClass(etf("X", "iShares Core MSCI World UCITS ETF USD (Acc)")))
        assertEquals("Dist", shareClass(etf("X", "iShares MSCI World UCITS ETF USD (Dist)")))
        assertEquals("", shareClass(etf("X", "Xtrackers MSCI World UCITS ETF 1D")))
        assertEquals("", shareClass(etf("X", "Vanguard FTSE All-World UCITS ETF")), "the name doesn't say")
        assertEquals("", shareClass(SymbolInfo("ACC", "Accenture Acc", "", SymbolCategory.Stocks)), "stocks have no class")
        assertEquals("Dist", shareClass(etf("X", "Vanguard FTSE All-World UCITS ETF").copy(share = "Dist")), "by its payouts")
    }

    private val sapFigi = Json.parseToJsonElement(
        """{"data": [
            {"exchCode": "SW", "ticker": "SAP", "name": "SAP SE", "securityType": "Common Stock"},
            {"exchCode": "GF", "ticker": "SAP", "name": "SAP SE", "securityType": "Common Stock"},
            {"exchCode": "GY", "ticker": "SAP", "name": "SAP SE", "securityType": "Common Stock"},
            {"exchCode": "US", "ticker": "SAP", "name": "SAP SE", "securityType": "ADR"},
            {"exchCode": "GS", "ticker": "SAP", "name": "SAP SE", "securityType": "Common Stock"}
        ]}""",
    )

    @Test
    fun openFigiListingsPutXetraFirstThenEuroVenuesThenTheUsLine() {
        val got = figiMatches(sapFigi, "WKN 716460")
        assertEquals(listOf("SAP.DE" to "XETRA", "SAP.F" to "Frankfurt", "SAP.SG" to "Stuttgart"), got.map { it.symbol to it.exchange }, "at most three")
        assertEquals(setOf("WKN 716460"), got.map { it.via }.toSet())
        assertEquals("SAP SE", got[0].name)
        assertEquals("Apple Inc", figiName("APPLE INC"))
        assertEquals(emptyList(), figiMatches(Json.parseToJsonElement("""{"warning": "No identifier found."}"""), "WKN 000000"))
    }

    @Test
    fun aWknOffersTheSecurityAheadOfATickerWithTheSameDigits() {
        val taiwan = SymbolInfo("716460.TWO", "", "Taipei Exchange", SymbolCategory.Stocks)
        val got = mergeSearch("716460", emptyList(), listOf(taiwan), figiMatches(sapFigi, "WKN 716460"))
        assertEquals(listOf("SAP.DE", "SAP.F", "SAP.SG", "716460.TWO"), got.map { it.symbol })
    }

    @Test
    fun anIsinKeepsWhatTheSourcesFoundLabelledWithYahoosName() {
        val via = "ISIN DE0007164600"
        val figi = listOf(SymbolInfo("SAP.DE", "SAP SE", "XETRA", SymbolCategory.Stocks, via))
        val got = mergeSearch("DE0007164600", listOf(SymbolInfo("BTC/USDT")), listOf(SymbolInfo("SAP", "SAP SE (ADR)", "NYSE")), figi)
        assertEquals(listOf("SAP.DE" to via, "SAP" to via), got.map { it.symbol to it.via }, "no crypto pairs")
        assertEquals("SAP SE (ADR)", got[0].name, "Yahoo's name")
        assertEquals(emptyList(), mergeSearch("DE0007164601", emptyList(), listOf(SymbolInfo("SAP"))), "invalid: plain text")
    }

    @Test
    fun aNameSearchShowsEachShareClassBeforeASecondListingOfOne() {
        val acc = "Vanguard FTSE All-World UCITS ETF USD Acc"
        val yahoo = listOf(
            etf("VWCE.DE", acc), etf("VWRA.L", acc), etf("VWCE.MI", acc),
            etf("VWRL.AS", "Vanguard FTSE All-World UCITS ETF (Dist)"),
            etf("VEU", "Vanguard FTSE All-World ex-US Index Fund"),
        )
        val got = mergeSearch("vanguard", emptyList(), yahoo)
        assertEquals(listOf("VWCE.DE", "VWRL.AS", "VEU", "VWRA.L", "VWCE.MI"), got.map { it.symbol })
    }
}
