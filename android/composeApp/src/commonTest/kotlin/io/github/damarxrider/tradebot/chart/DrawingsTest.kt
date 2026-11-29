// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import androidx.compose.ui.geometry.Offset
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.Candle
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DrawingsTest {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
    }

    private val hour = 3_600_000L

    /** Price p at y = 1000 - p, candle time t (hours) at x = 10 t: easy numbers to check by hand. */
    private val proj = Projection(
        toPx = { p -> Offset(p.time / hour * 10f, 1000f - p.price.toFloat()) },
        toPoint = { o -> DPoint((o.x / 10f).toLong() * hour, 1000.0 - o.y) },
        priceY = { p -> 1000f - p.toFloat() },
        timeX = { t -> t / hour * 10f },
    )

    @Test
    fun drawingsReadTheDesktopsStoredFormat() {
        // as gui/drawings.py to_spec writes them: times in epoch seconds, prices as prices
        val desktop = """{"BTC/USDT": [
            {"kind": "trend", "color": "#ff0000", "points": [[1700000000.0, 35000.5], [1700086400.0, 37000.0]]},
            {"kind": "hline", "color": "#00ff00", "price": 36000.0},
            {"kind": "vline", "color": "#0000ff", "x": 1700050000.0},
            {"kind": "rect", "color": "#123456", "x0": 1700000000.0, "x1": 1700003600.0, "p0": 1.0, "p1": 2.0},
            {"kind": "fib", "color": "#abcdef", "points": [[1700000000.0, 100.0], [1700003600.0, 200.0]]},
            {"kind": "measure", "color": "#abcdef", "points": [[1700000000.0, 100.0], [1700003600.0, 110.0]]},
            {"kind": "text", "color": "#ffffff", "x": 1700000000.0, "price": 5.5, "text": "breakout"},
            {"kind": "unknown"}, {"kind": "trend", "points": "broken"}
        ]}"""
        val store = MapStore().apply { map[DrawingStore.KEY] = desktop }
        val loaded = DrawingStore(store).load("BTC/USDT", "#999999")
        assertEquals(
            listOf(
                Drawing.Trend(DPoint(1_700_000_000_000, 35000.5), DPoint(1_700_086_400_000, 37000.0), "#ff0000"),
                Drawing.Level(36000.0, "#00ff00"),
                Drawing.TimeLine(1_700_050_000_000, "#0000ff"),
                Drawing.Zone(DPoint(1_700_000_000_000, 1.0), DPoint(1_700_003_600_000, 2.0), "#123456"),
                Drawing.Fib(DPoint(1_700_000_000_000, 100.0), DPoint(1_700_003_600_000, 200.0), "#abcdef"),
                Drawing.Measure(DPoint(1_700_000_000_000, 100.0), DPoint(1_700_003_600_000, 110.0), "#abcdef"),
                Drawing.Note(DPoint(1_700_000_000_000, 5.5), "breakout", "#ffffff"),
            ),
            loaded,
        )
    }

    @Test
    fun savedDrawingsRoundTripAndKeepOtherSymbols() {
        val store = MapStore().apply { map[DrawingStore.KEY] = """{"ETH/USDT": [{"kind": "hline", "color": "#00ff00", "price": 2.0}]}""" }
        val drawings = listOf(
            Drawing.Trend(DPoint(1_000, 1.0), DPoint(2_000, 2.0), "#ff0000"),
            Drawing.Note(DPoint(3_000, 4.0), "hi \"there\"", "#00ff00"),
        )
        DrawingStore(store).save("BTC/USDT", drawings)
        assertEquals(drawings, DrawingStore(store).load("BTC/USDT", "#000000"))
        assertEquals(1, DrawingStore(store).load("ETH/USDT", "#000000").size)
        val trend = Json.parseToJsonElement(store.map.getValue(DrawingStore.KEY)).jsonObject.getValue("BTC/USDT").jsonArray[0].jsonObject
        assertEquals("[[1.0,1.0],[2.0,2.0]]", trend.getValue("points").toString()) // seconds, as the desktop stores them
    }

    @Test
    fun savingNoDrawingsRemovesTheSymbol() {
        val store = MapStore()
        DrawingStore(store).save("BTC/USDT", listOf(Drawing.Level(1.0, "#ffffff")))
        DrawingStore(store).save("BTC/USDT", emptyList())
        assertEquals("{}", store.map[DrawingStore.KEY])
    }

    @Test
    fun timeAxisPutsCandleTimesAtTheirCentresAndRunsOnPastTheEnds() {
        val axis = TimeAxis(longArrayOf(0, hour, 2 * hour, 5 * hour), hour)
        assertEquals(0.5f, axis.position(0))
        assertEquals(1.0f, axis.position(hour / 2))
        assertEquals(3.5f, axis.position(5 * hour))
        assertEquals(2.5f + 1f / 3, axis.position(3 * hour), 1e-5f) // between unevenly spaced candles
        assertEquals(5.5f, axis.position(7 * hour)) // after the last: one step per candle
        assertEquals(-0.5f, axis.position(-hour))
        // positions are Floats (the viewport's units), so a round trip is good to about a second, not a millisecond
        for (t in listOf(-hour, 0L, hour / 2, 3 * hour, 7 * hour)) {
            assertTrue(kotlin.math.abs(t - axis.time(axis.position(t))) <= 1000, "time of $t")
        }
    }

    @Test
    fun tapsHitTheDrawingUnderTheFinger() {
        val none: (Drawing.Note) -> Offset = { Offset(40f, 20f) }
        val trend = Drawing.Trend(DPoint(0, 900.0), DPoint(10 * hour, 800.0), "#fff") // (0,100) to (100,200)
        assertTrue(hits(trend, Offset(50f, 150f), 5f, proj, none))
        assertFalse(hits(trend, Offset(50f, 170f), 5f, proj, none))
        assertTrue(hits(Drawing.Level(500.0, "#fff"), Offset(999f, 503f), 5f, proj, none))
        assertTrue(hits(Drawing.TimeLine(3 * hour, "#fff"), Offset(32f, 0f), 5f, proj, none))
        val fib = Drawing.Fib(DPoint(0, 900.0), DPoint(10 * hour, 800.0), "#fff")
        assertTrue(hits(fib, Offset(80f, 1000f - 861.8f), 3f, proj, none)) // on the 0.382 level
        assertTrue(hits(Drawing.Note(DPoint(0, 500.0), "n", "#fff"), Offset(30f, 490f), 2f, proj, none)) // inside the box
        assertFalse(hits(Drawing.Note(DPoint(0, 500.0), "n", "#fff"), Offset(30f, 510f), 2f, proj, none)) // below it
    }

    @Test
    fun magnetSnapsToTheNearestPriceOfTheNearestCandle() {
        val candles = listOf(Candle(0, 10.0, 15.0, 5.0, 12.0, 1.0), Candle(hour, 12.0, 20.0, 11.0, 19.0, 1.0))
        val snap = { at: Offset -> snapToCandle(at, candles, { x -> (x / 10f).toInt().coerceIn(0, 1) }, { i -> i * 10f + 5f }, { p -> 100f - p.toFloat() }, 6f) }
        assertEquals(1 to 20.0, snap(Offset(16f, 79f))) // near candle 1's high (y 80)
        assertEquals(0 to 12.0, snap(Offset(5f, 87f))) // between open 10 (y 90) and close 12 (y 88): the close
        assertNull(snap(Offset(5f, 50f))) // nothing within 6 px
    }

    @Test
    fun aDragWithATwoPointToolMakesOneDrawingAndPutsTheToolAway() {
        val store = MapStore()
        val state = DrawingsState(DrawingStore(store)).apply { show("BTC/USDT"); defaultColor = "#112233" }
        state.chooseTool(DrawTool.Trend)
        assertTrue(state.claims(Offset(10f, 10f), proj, 20f))
        state.press(Offset(10f, 100f), DPoint(hour, 900.0), proj, 20f)
        state.drag(DPoint(5 * hour, 950.0))
        state.release(proj, minPixels = 20f)
        assertEquals(listOf<Drawing>(Drawing.Trend(DPoint(hour, 900.0), DPoint(5 * hour, 950.0), "#112233")), state.items)
        assertNull(state.tool)
        assertEquals(0, state.selected)
        assertEquals(state.items, DrawingStore(store).load("BTC/USDT", "#000000")) // saved at once
    }

    @Test
    fun aTapWithATwoPointToolMakesNothing() {
        val state = DrawingsState(DrawingStore(MapStore())).apply { show("X") }
        state.chooseTool(DrawTool.Fib)
        state.press(Offset(10f, 100f), DPoint(hour, 900.0), proj, 20f)
        state.release(proj, minPixels = 20f)
        assertTrue(state.items.isEmpty())
    }

    @Test
    fun withoutAToolATapSelectsAndAHandleDragMovesThePoint() {
        val store = MapStore()
        val state = DrawingsState(DrawingStore(store)).apply { show("X") }
        val trend = Drawing.Trend(DPoint(0, 900.0), DPoint(10 * hour, 800.0), "#fff")
        DrawingStore(store).save("X", listOf(trend))
        val reloaded = DrawingsState(DrawingStore(store)).apply { show("X") }
        assertFalse(reloaded.claims(Offset(100f, 200f), proj, 20f)) // nothing selected: the chart pans
        reloaded.tap(Offset(50f, 150f), proj, 10f) { Offset.Zero }
        assertEquals(0, reloaded.selected)
        assertTrue(reloaded.claims(Offset(100f, 200f), proj, 20f)) // on the selected drawing's second handle
        reloaded.press(Offset(100f, 200f), DPoint(10 * hour, 800.0), proj, 20f)
        reloaded.drag(DPoint(12 * hour, 700.0))
        reloaded.release(proj, 20f)
        assertEquals(trend.copy(b = DPoint(12 * hour, 700.0)), DrawingStore(store).load("X", "#fff").single())
        reloaded.tap(Offset(500f, 500f), proj, 10f) { Offset.Zero }
        assertNull(reloaded.selected)
        assertTrue(state.items.isEmpty()) // the first state was shown before the save
    }

    @Test
    fun recolourDeleteAndNotesAreSaved() {
        val store = MapStore()
        val state = DrawingsState(DrawingStore(store)).apply { show("X"); defaultColor = "#000000" }
        state.chooseTool(DrawTool.Note)
        state.press(Offset(0f, 0f), DPoint(hour, 1.0), proj, 20f)
        assertEquals(DPoint(hour, 1.0), state.notePending)
        state.finishNote("  buy zone  ")
        assertEquals(Drawing.Note(DPoint(hour, 1.0), "buy zone", "#000000"), state.items.single())
        state.recolor("#ff0000")
        state.editNote()
        state.finishNote("sell zone")
        assertEquals(Drawing.Note(DPoint(hour, 1.0), "sell zone", "#ff0000"), DrawingStore(store).load("X", "#fff").single())
        state.delete()
        assertTrue(DrawingStore(store).load("X", "#fff").isEmpty())
    }

    @Test
    fun aCancelledNoteAddsNothing() {
        val state = DrawingsState(DrawingStore(MapStore())).apply { show("X") }
        state.chooseTool(DrawTool.Note)
        state.press(Offset.Zero, DPoint(0, 1.0), proj, 20f)
        state.finishNote(null)
        assertTrue(state.items.isEmpty())
        assertNull(state.notePending)
    }

    @Test
    fun summaryCountsEachKind() {
        val store = MapStore()
        DrawingStore(store).save(
            "X",
            listOf(
                Drawing.Trend(DPoint(0, 1.0), DPoint(1, 2.0), "#fff"),
                Drawing.Trend(DPoint(0, 1.0), DPoint(1, 2.0), "#fff"),
                Drawing.Fib(DPoint(0, 1.0), DPoint(1, 2.0), "#fff"),
            ),
        )
        assertEquals("2 trend lines, 1 Fibonacci", DrawingsState(DrawingStore(store)).apply { show("X") }.summary())
    }

    @Test
    fun measureLabelReadsLikeTheDesktops() {
        val m = Drawing.Measure(DPoint(0, 100.0), DPoint(3 * 86_400_000L + 4 * hour, 102.1), "#fff")
        assertEquals("+2.1 (+2.10%) · 3d 4h", measureLabel(m) { formatPlain(it) })
        val down = Drawing.Measure(DPoint(0, 100.0), DPoint(90 * 60_000L, 95.0), "#fff")
        assertEquals("−5 (−5.00%) · 1h 30m", measureLabel(down) { formatPlain(it) })
    }

    private fun formatPlain(v: Double): String = (kotlin.math.round(v * 10) / 10).let { if (it % 1.0 == 0.0) it.toLong().toString() else it.toString() }
}
