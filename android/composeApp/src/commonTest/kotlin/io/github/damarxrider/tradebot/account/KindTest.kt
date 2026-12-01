// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Stocks, ETFs and crypto against the desktop's `security_kind` (android/tools/kind_goldens.py), #285. */
class KindTest {
    private val golden = parseJson(readTestResource("account/kinds.json")).obj()

    @Test
    fun theKindMatchesTheDesktop() {
        assertEquals(golden["labels"].obj(), KINDS)
        golden["cases"].list().map { it.list() }.forEach { (cls, quoteType, name, kind) ->
            val assetClass = AssetClass.entries.first { it.key == cls }
            assertEquals(kind, securityKind(assetClass, quoteType as String, name as String), "$cls '$quoteType' '$name'")
        }
    }

    @Test
    fun theAllocationByClassTellsEtfsFromStocks() = runTest {
        val described = mapOf("VWRL.AS" to ("ETF" to "Vanguard FTSE All-World UCITS ETF"), "SAP.DE" to ("EQUITY" to "SAP SE"))
        val prices = mapOf("VWRL.AS" to 100.0, "SAP.DE" to 200.0, "BTC/USDT" to 50000.0)
        val (s, _) = buildPortfolio(
            listOf(Position("VWRL.AS", 10.0, 90.0, AssetClass.Stock), Position("SAP.DE", 5.0, 150.0, AssetClass.Stock), Position("BTC", 0.01, null, AssetClass.Crypto)),
            price = { prices.getValue(it) to null },
            describe = { described.getValue(it) },
        )
        assertEquals(mapOf("VWRL.AS" to "etf", "SAP.DE" to "stock", "BTC" to "crypto"), s.holdings.associate { it.symbol to it.kind })
        assertEquals(mapOf("etf" to 0.4, "stock" to 0.4, "crypto" to 0.2), s.allocation(byClass = true).toMap().mapValues { kotlin.math.round(it.value * 1e9) / 1e9 })
        val (plain, _) = buildPortfolio(listOf(Position("VWRL.AS", 1.0, null, AssetClass.Stock)), price = { 100.0 to null })
        assertEquals("stock", plain.holdings.single().kind, "without a description a stock holding stays a stock")
    }
}
