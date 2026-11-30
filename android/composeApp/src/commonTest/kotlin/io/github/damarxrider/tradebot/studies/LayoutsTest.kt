// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.backtest.Strategies
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The chart's signal and layouts as on the desktop (#284, #286); goldens from android/tools/layout_goldens.py. */
class LayoutsTest {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
        override fun remove(key: String) {
            map.remove(key)
        }
    }

    private val golden = parseJson(readTestResource("studies/layouts.json")).obj()

    @Test
    fun aLayoutTheDesktopSavedReadsTheSame() {
        val saved = Json.parseToJsonElement(readTestResource("studies/layouts.json")).jsonObject.getValue("layout")
        val layout = readLayout(saved)!!
        assertEquals(listOf("sma" to mapOf("period" to 20.0), "rsi" to mapOf("period" to 14.0)), layout.indicators)
        assertEquals(SignalSpec("sma_cross", mapOf("fast" to 10.0, "slow" to 50.0)), layout.signal)
        assertEquals(true, layout.line)
        // and what the phone writes reads back the same (the desktop's shape)
        assertEquals(layout, readLayout(layoutJson(layout)))
    }

    @Test
    fun theSignalMarksTheCandlesTheDesktopMarks() {
        val close = golden["close"].list().map { it as Double }.toDoubleArray()
        val o = Ohlc(close, close.map { it * 1.01 }.toDoubleArray(), close.map { it * 0.99 }.toDoubleArray(), close)
        val pos = Strategies["sma_cross"].positions(o, mapOf("fast" to 10.0, "slow" to 50.0))
        assertEquals(golden["positions"].list().map { it as Double }, pos.toList())
        val changes = signalChanges(pos)
        assertEquals(golden["buys"].list().map { (it as Double).toInt() }, changes.filter { it.second }.map { it.first })
        assertEquals(golden["sells"].list().map { (it as Double).toInt() }, changes.filterNot { it.second }.map { it.first })
        val buy = changes.first { it.second }.first
        assertEquals("buy", signalState(pos, buy))
        val held = (buy + 1 until pos.size).first { pos[it] == pos[buy] && pos[it - 1] == pos[buy] }
        assertEquals("long", signalState(pos, held))
        assertEquals("sell", signalState(pos, changes.first { !it.second }.first))
        assertEquals("flat", signalState(DoubleArray(3), 1))
        assertEquals("", signalState(pos, -1))
    }

    @Test
    fun layoutsSaveApplyAndDeleteAndKeepTheSignal() {
        val store = MapStore()
        val s = StudiesState(store)
        s.show("AAPL")
        s.edit { it.add("sma", mapOf("period" to 20.0)).add("rsi") }
        s.chooseSignal(SignalSpec("sma_cross", mapOf("fast" to 10.0)))
        s.saveLayout("Trend", line = true)
        s.edit { ChartStudies() }
        s.chooseSignal(null)
        val b = StudiesState(store) // a restart: the layout and no signal
        assertNull(b.signal)
        val (line, skipped) = b.applyLayout("Trend")!!
        assertEquals(true, line)
        assertEquals(emptyList(), skipped)
        assertEquals(listOf("sma", "rsi"), b.active.studies.map { it.indicatorId })
        assertEquals(listOf(0, 1), b.active.studies.map { it.color }, "palette colours in order, as the desktop restores")
        assertEquals("sma_cross", b.signal?.strategyId)
        assertEquals("sma_cross", StudiesState(store).signal?.strategyId, "the signal is saved")
        b.deleteLayout("Trend")
        assertEquals(emptyList(), StudiesState(store).layouts)
    }

    @Test
    fun unknownNamesAreSkippedNotFatal() {
        val store = MapStore()
        store.put(StudyStore.KEY_LAYOUTS, """{"Old":{"indicators":[{"name":"gone_one","params":{}},{"name":"ema","params":{"period":50}}],"signal":{"name":"gone_strategy","params":{}},"line":false}}""")
        val s = StudiesState(store)
        val (_, skipped) = s.applyLayout("Old")!!
        assertEquals(listOf("gone_one", "gone_strategy"), skipped)
        assertEquals(listOf("ema"), s.active.studies.map { it.indicatorId })
        assertNull(s.signal)
        assertEquals(emptyList(), readLayouts("not json"))
        assertNull(readSignalText("{"))
    }
}
