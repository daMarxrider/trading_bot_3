// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.indicators.Category
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StudiesTest {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
    }

    @Test
    fun addKeepsOnlyNonDefaultParamsAndTakesTheNextFreeColour() {
        val studies = ChartStudies().add("sma").add("rsi", mapOf("period" to 21.0)).add("bbands", mapOf("period" to 20.0))
        assertEquals(listOf(emptyMap(), mapOf("period" to 21.0), emptyMap()), studies.studies.map { it.params })
        assertEquals(listOf(0, 1, 2), studies.studies.map { it.color })
        assertEquals(listOf(1L, 2L, 3L), studies.studies.map { it.key })
        assertEquals(1, studies.remove(2).freeColor())
    }

    @Test
    fun titlesReadLikeTheMockupLegend() {
        val studies = ChartStudies().add("sma", mapOf("period" to 10.0)).add("bbands").add("halving")
        assertEquals(listOf("SMA 10", "Bollinger Bands 20, 2", "Halving Cycle"), studies.studies.map { it.title })
    }

    @Test
    fun moveToggleUpdateAndRemoveActOnTheRightStudy() {
        val s = ChartStudies().add("sma").add("rsi").add("macd")
        assertEquals(listOf("macd", "sma", "rsi"), s.move(2, 0).studies.map { it.indicatorId })
        assertEquals(s, s.move(0, 5))
        assertEquals(listOf(true, false, true), s.toggle(2).studies.map { it.visible })
        val updated = s.update(2, mapOf("period" to 7.0), 4).studies[1]
        assertEquals(mapOf("period" to 7.0), updated.params)
        assertEquals(4, updated.color)
        assertEquals(listOf("sma", "macd"), s.remove(2).studies.map { it.indicatorId })
    }

    @Test
    fun studiesBelongToTheChartAndStayWhenSwitchingSymbol() {
        val store = MapStore()
        val a = StudiesState(store)
        a.show("BTC/USDT")
        a.edit { it.add("rsi", mapOf("period" to 9.0)) }
        a.show("AAPL") // the desktop keeps the chart's indicators on a new symbol (#284, #286)
        assertEquals(listOf("rsi"), a.active.studies.map { it.indicatorId })
        a.edit { it.add("sma").toggle(1) }

        val b = StudiesState(store) // a restart
        b.show("MSFT")
        assertEquals(listOf("rsi" to false, "sma" to true), b.active.studies.map { it.indicatorId to it.visible })
    }

    @Test
    fun theFirstStartMigratesTheSymbolOnScreensOldSet() {
        val store = MapStore()
        store.put(StudyStore.chartKey("AAPL"), ChartStudies().add("ema", mapOf("period" to 50.0)).toJson())
        store.put(StudyStore.chartKey("BTC/USDT"), ChartStudies().add("rsi").toJson())
        val s = StudiesState(store)
        s.show("AAPL")
        assertEquals(listOf("ema"), s.active.studies.map { it.indicatorId })
        s.show("BTC/USDT") // later switches keep it, the other old set is not swapped in
        assertEquals(listOf("ema"), s.active.studies.map { it.indicatorId })
        assertEquals(listOf("ema"), StudiesState(store).active.studies.map { it.indicatorId }, "saved as the chart's")
    }

    @Test
    fun jsonRoundTripKeepsOrderKeysColoursAndVisibility() {
        val s = ChartStudies().add("ema", mapOf("period" to 50.0)).add("macd", color = 5).toggle(1).move(1, 0)
        assertEquals(s, ChartStudies.fromJson(s.toJson()))
    }

    @Test
    fun unreadableOrOutdatedEntriesAreDroppedNotFatal() {
        assertEquals(ChartStudies(), ChartStudies.fromJson("not json"))
        assertEquals(ChartStudies(), ChartStudies.fromJson("""{"a":1}"""))
        val text = """[
            {"key":1,"id":"rsi","params":{"period":21}},
            {"key":2,"id":"gone_indicator"},
            {"key":3,"id":"sma","params":{"period":0}},
            {"key":4,"id":"sma","params":{"length":5}},
            {"key":1,"id":"ema"},
            {"key":5,"id":"candles"},
            {"id":"ema"}
        ]"""
        val read = ChartStudies.fromJson(text).studies
        // candlestick patterns are drawn as labels now, so a saved one stays
        assertEquals(listOf(1L, 5L), read.map { it.key })
        assertEquals(mapOf("period" to 21.0), read.first().params)
    }

    @Test
    fun loadoutsReplaceByNameAndSurviveARestart() {
        val store = MapStore()
        val a = StudiesState(store)
        a.saveLoadout(Loadout("Fast RSI", "rsi", mapOf("period" to 7.0), 2))
        a.saveLoadout(Loadout("Slow", "sma", mapOf("period" to 200.0), 0))
        a.saveLoadout(Loadout("Fast RSI", "rsi", mapOf("period" to 5.0), 3))
        val b = StudiesState(store)
        assertEquals(listOf("Fast RSI" to 5.0, "Slow" to 200.0), b.loadouts.map { it.name to it.params.getValue("period") })
        b.deleteLoadout("Slow")
        assertEquals(listOf("Fast RSI"), StudiesState(store).loadouts.map { it.name })
    }

    @Test
    fun applyAddsANewStudyOrUpdatesTheEditedOne() {
        val s = StudiesState(MapStore())
        s.show("ETH/USDT")
        s.openForm(FormTarget("rsi"))
        s.apply(FormTarget("rsi"), mapOf("period" to 10.0), 3)
        assertNull(s.form)
        val key = s.active.studies.single().key
        s.apply(FormTarget("rsi", editing = key), mapOf("period" to 14.0), 1)
        val only = s.active.studies.single()
        assertEquals(emptyMap(), only.params)
        assertEquals(1, only.color)
    }

    @Test
    fun theSheetOffersEveryIndicatorAndFiltersBySearchAndCategory() {
        // the chart draws pattern labels, bands and shades now, so nothing is left out of the sheet
        assertEquals(io.github.damarxrider.tradebot.indicators.Indicators.all.map { it.id }.sorted(), chartIndicators.map { it.id }.sorted())
        assertTrue("support_resistance" in filterIndicators("Support", StudyFilter.All).map { it.id })
        assertEquals(listOf("rsi"), filterIndicators("relative strength", StudyFilter.All).map { it.id })
        val oscillators = filterIndicators("", StudyFilter.In(Category.Oscillator))
        assertTrue(oscillators.isNotEmpty() && oscillators.all { it.category == Category.Oscillator })
        assertEquals(oscillators.map { it.displayName.lowercase() }.sorted(), oscillators.map { it.displayName.lowercase() })
    }

    @Test
    fun activeListNamesPanesAfterThePricePane() {
        val s = ChartStudies().add("sma").add("rsi").add("macd").toggle(2)
        val list = s.studies
        assertEquals(listOf("Overlay", "Hidden", "Pane 2"), list.map { studySubtitle(list, it, null) })
        assertEquals("Can't draw: boom", studySubtitle(list, list[0], "boom"))
    }

    @Test
    fun lineWidthAndDashAreKeptAndSaved() {
        val s = ChartStudies().add("sma").let { it.restyle(it.studies.last().key, 2.2f, "dash") }
        val read = ChartStudies.fromJson(s.toJson()).studies.single()
        assertEquals(2.2f to "dash", read.width to read.dash)
        val clamped = s.restyle(1, 20f, "wiggly").studies.single()
        assertEquals(8f to null, clamped.width to clamped.dash, "the desktop's 0.5..8 range; unknown dashes are solid")
        assertEquals(DEFAULT_WIDTH, ChartStudies.fromJson("""[{"key":1,"id":"sma"}]""").studies.single().width, "older saves draw as before")
    }

    @Test
    fun theFormAppliesTheStyle() {
        val s = StudiesState(MapStore())
        s.show("ETH/USDT")
        s.apply(FormTarget("rsi"), emptyMap(), 2, 3.2f, "dot")
        val added = s.active.studies.single()
        assertEquals(3.2f to "dot", added.width to added.dash)
        s.apply(FormTarget("rsi", editing = added.key), emptyMap(), 2)
        assertEquals(DEFAULT_WIDTH to null, s.active.studies.single().let { it.width to it.dash })
    }
}
