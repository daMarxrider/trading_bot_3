// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.data.OpenFigiClient
import io.github.damarxrider.tradebot.data.TradegateClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IsinSourcesTest {
    @Test
    fun tradegateQuotesReadBothNumberForms() {
        // as Tradegate answers: numbers and German strings mixed, "./." where nothing trades
        val q = TradegateClient.parse("DE0007236101", """{"bid": "1 237,07", "ask": "1 243,93", "delta": 1.04, "last": "1 239,11"}""")!!
        assertEquals(1239.11 to 1.04, q.price to q.changePercent)
        assertEquals(0.5309, TradegateClient.parse("XS00TEST0031", """{"bid": "0,5262", "ask": "0,531", "delta": -1.62, "last": "0,5309"}""")!!.price)
        assertEquals(8.30, TradegateClient.parse("US5949181045", """{"bid": 403.81, "ask": 403.99, "delta": "+8,30", "last": 404.04}""")!!.changePercent)
        assertEquals((10.0 + 10.2) / 2, TradegateClient.parse("X", """{"bid": "10,00", "ask": "10,20", "last": "./."}""")!!.price, 1e-12)
        assertNull(TradegateClient.parse("DE00TEST0013", """{"bid": "0,00", "ask": "0,00", "last": "./.", "delta": 0.0}"""), "no longer trades")
    }

    @Test
    fun openFigiListingsBecomeEuroTickersXetraFirst() {
        val json = """[{"data":[{"exchCode":"US","ticker":"MSFT"},{"exchCode":"GF","ticker":"MSF"},{"exchCode":"GY","ticker":"MSF"}]},{"warning":"No identifier found."},
            {"data":[{"exchCode":"HK","ticker":"9999"},{"exchCode":"GF","ticker":"X9Y"},{"exchCode":"GS","ticker":"X9Y"}]}]"""
        val m = OpenFigiClient.parse(listOf("US5949181045", "DE00TEST0013", "XS00TEST0031"), json)
        assertEquals(listOf("MSF.DE", "MSF.F"), OpenFigiClient.euroCandidates(m.getValue("US5949181045")))
        assertEquals(emptyList(), OpenFigiClient.euroCandidates(m.getValue("DE00TEST0013")))
        assertEquals(listOf("X9Y.F", "X9Y.SG"), OpenFigiClient.euroCandidates(m.getValue("XS00TEST0031")), "no Xetra: Frankfurt, then Stuttgart")
    }
}
