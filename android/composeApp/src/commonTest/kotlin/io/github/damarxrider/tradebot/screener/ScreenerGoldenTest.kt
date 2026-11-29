// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.screener

import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.indicators.assertSeries
import io.github.damarxrider.tradebot.indicators.doubles
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlin.test.Test
import kotlin.test.assertEquals

/** Rows and filter results against the desktop screener (`android/tools/screener_goldens.py`). */
class ScreenerGoldenTest {
    private val golden = parseJson(readTestResource("screener/golden.json")).obj()

    private val candles: Map<String, List<Candle>> = golden["candles"].obj().mapValues { (_, v) ->
        val c = v.obj()
        val time = c["time"].doubles()
        val (o, h, l, cl, vol) = listOf("open", "high", "low", "close", "volume").map { c[it].doubles() }
        time.indices.map { Candle(time[it].toLong(), o[it], h[it], l[it], cl[it], vol[it]) }
    }

    private val rows = candles.map { (symbol, c) -> screenRow(symbol, c) }

    @Test
    fun everyColumnMatchesTheDesktop() {
        val expected = golden["rows"].obj()
        for (row in rows) {
            val want = expected[row.symbol].obj()
            assertEquals(ScreenColumn.entries.map { it.key }.toSet(), want.keys, "${row.symbol}: columns")
            val columns = ScreenColumn.entries
            assertSeries(
                columns.map { (want[it.key] as Double?) ?: Double.NaN }.toDoubleArray(),
                columns.map { row[it] }.toDoubleArray(),
                "${row.symbol} ${columns.map { it.key }}",
            )
        }
    }

    @Test
    fun presetsMatchTheSameSymbols() {
        val desktop = golden["presets"].list().map { it.obj() }
        assertEquals(desktop.map { it["name"] }, Presets.map { it.name }, "the phone's presets are the desktop's")
        for ((preset, want) in Presets.zip(desktop)) {
            assertEquals(want["filters"], preset.filters)
            assertEquals(want["matches"], screen(rows, preset.conditions, Logic.All).map { it.symbol }, preset.name)
        }
    }

    @Test
    fun filterTextMatchesTheSameSymbols() {
        for (case in golden["filters"].list().map { it.obj() }) {
            val filters = case["filters"] as String
            assertEquals(case["matches"], screen(rows, parseFilters(filters), Logic.All).map { it.symbol }, filters)
        }
    }
}
