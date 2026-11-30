// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JournalTest {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
    }

    private val golden = parseJson(readTestResource("account/journal.json")).obj()

    private fun loaded(): Journal {
        val j = Journal(MapStore())
        golden["fills"].list().map { it.obj() }.forEach { f ->
            j.record(
                f["symbol"] as String, f["side"] as String, f["amount"] as Double, f["price"] as Double, parseIsoTime(f["time"] as String),
                fee = f["fee"] as Double, mode = f["mode"] as String, broker = f["broker"] as String, note = f["note"] as String, tags = f["tags"] as String,
            )
        }
        return j
    }

    @Test
    fun theExportsAreTheDesktopsByteForByte() {
        val j = loaded()
        assertEquals(golden["trades_csv"], j.exportTrades())
        assertEquals(golden["lots_csv"], j.exportLots())
        assertEquals(golden["lots_live_2025_csv"], j.exportLots("live", 2025))
    }

    @Test
    fun summariesMatchTheDesktop() {
        val j = loaded()
        val prices = mapOf("BTC/USDT" to 65000.0, "AAPL" to 200.0)
        for ((key, mode) in listOf("summary" to null, "summary_live" to "live")) {
            val e = golden[key].obj()
            val s = j.summary(mode, prices)
            assertEquals((e["fills"] as Double).toInt(), s.fills)
            assertEquals((e["lots"] as Double).toInt(), s.lots)
            assertEquals(e["realised"] as Double, s.realised, 1e-6)
            assertEquals(e["fees"] as Double, s.fees, 1e-9)
            assertEquals(e["win_rate"] as Double, s.winRate!!, 1e-12)
            assertEquals(e["unrealised"] as Double, s.unrealised, 1e-6)
            assertEquals((e["open"] as Double).toInt(), s.open)
        }
        val (lots, opens) = fifoLots(j.fills())
        assertEquals((golden["opens"] as Double).toInt(), opens.size)
        assertEquals(golden["unrealised"].obj().mapValues { it.value as Double }.toSortedMap().keys, unrealised(opens, prices).toSortedMap().keys)
        golden["unrealised"].obj().forEach { (k, v) -> assertEquals(v as Double, unrealised(opens, prices).getValue(k), 1e-6) }
        val years = yearlySummary(lots)
        golden["yearly"].list().map { it.obj() }.zip(years).forEach { (e, y) ->
            assertEquals((e["year"] as Double).toInt(), y.year)
            assertEquals((e["lots"] as Double).toInt(), y.lots)
            listOf("proceeds" to y.proceeds, "cost" to y.cost, "fees" to y.fees, "gains" to y.gains, "losses" to y.losses, "net" to y.net, "short_term" to y.shortTerm, "long_term" to y.longTerm)
                .forEach { (k, v) -> assertEquals(e[k] as Double, v, 1e-6, "${y.year} $k") }
        }
        assertEquals(golden["yearly"].list().size, years.size)
    }

    @Test
    fun aDesktopExportImportsOnceAndNotesAndTagsAreKept() {
        val j = Journal(MapStore())
        assertEquals(60 to 0, j.importTrades(golden["trades_csv"] as String))
        assertEquals(0 to 60, j.importTrades(golden["trades_csv"] as String))
        assertEquals(golden["trades_csv"], j.exportTrades())
        assertTrue(j.annotate(1, note = "too early", tags = " bot ,manual,"))
        assertEquals("bot, manual", j.fills().first().tags)
        assertEquals(listOf(1), j.fills(tag = "manual").map { it.id })
        assertTrue(!j.annotate(999, note = "x"))
        val e = assertFailsWith<IllegalArgumentException> { j.importTrades("time,symbol,side\n2024-01-01,BTC,buy\n") }
        assertEquals("Not a trades export: missing the columns amount, price.", e.message)
        val bad = assertFailsWith<IllegalArgumentException> { j.importTrades("time,symbol,side,amount,price\n2024-01-01T00:00:00,BTC,buy,x,1\n") }
        assertEquals("Line 2: amount 'x' is not a number.", bad.message)
    }

    @Test
    fun aSellWithoutHoldingsOpensAShortAndFeesAreSplit() {
        val j = Journal(MapStore())
        j.record("X", "sell", 2.0, 100.0, 0, fee = 2.0)
        j.record("X", "buy", 1.0, 90.0, 86_400_000, fee = 1.0)
        val lot = j.lots().single()
        assertEquals("short", lot.direction)
        assertEquals(10.0 - 1.0 - 1.0, lot.pnl, 1e-12) // 1 unit, 10 gained, half the opening fee and the closing fee
        assertNull(j.trades().first().second)
        assertEquals(8.0, j.trades().last().second!!, 1e-12)
    }

    @Test
    fun numbersAndTimesAreWrittenAsPythonDoes() {
        assertEquals(listOf("0.1", "1.0", "1e-05", "12345678.9", "1e+16", "-2.5", "0.0001", "123.0"), listOf(0.1, 1.0, 1e-5, 12345678.9, 1e16, -2.5, 1e-4, 123.0).map { pyFloat(it) })
        assertEquals("2024-03-01T09:30:00+00:00", isoTime(parseIsoTime("2024-03-01T09:30:00+00:00")))
        assertEquals(parseIsoTime("2024-03-01T10:30:00+01:00"), parseIsoTime("2024-03-01 09:30:00"))
    }
}
