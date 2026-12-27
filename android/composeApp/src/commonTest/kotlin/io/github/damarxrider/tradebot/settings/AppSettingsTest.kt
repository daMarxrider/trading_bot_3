// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.settings

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.news.NEWS_SOURCES
import io.github.damarxrider.tradebot.theme.ThemeChoice
import io.github.damarxrider.tradebot.shell.Page
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppSettingsTest {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun keys() = map.keys.toSet()
        override fun remove(key: String) { map.remove(key) }
    }

    @Test
    fun themeAndMaterialYouSurviveARestart() {
        val store = MapStore()
        AppSettings(store).apply { chooseTheme(ThemeChoice.Paper); chooseMaterialYou(true) }
        val again = AppSettings(store)
        assertEquals(ThemeChoice.Paper, again.theme)
        assertTrue(again.materialYou)
        assertEquals(ThemeChoice.System, AppSettings(MapStore()).theme)
    }

    @Test
    fun theFirstPageIsStartUntilAnotherIsChosen() {
        val store = MapStore()
        val s = AppSettings(store)
        s.left(Page.News)
        assertEquals(Page.Start, s.openingPage())
        s.chooseFirstPage(FirstPage.Chart)
        assertEquals(Page.Chart, AppSettings(store).openingPage())
        s.chooseFirstPage(FirstPage.Last)
        assertEquals(Page.News, AppSettings(store).openingPage())
    }

    @Test
    fun anUnknownFirstOrLastPageOpensStart() {
        val store = MapStore()
        store.put(AppSettings.KEY_FIRST_PAGE, "Gone")
        assertEquals(FirstPage.Start, AppSettings(store).firstPage)
        AppSettings(store).chooseFirstPage(FirstPage.Last)
        assertEquals(Page.Start, AppSettings(store).openingPage()) // no page was kept yet
        store.put(AppSettings.KEY_LAST_PAGE, "Gone")
        assertEquals(Page.Start, AppSettings(store).openingPage())
    }

    @Test
    fun newsSourcesStartAsTheDesktopDefaultsAndCustomFeedsAreKept() {
        val store = MapStore()
        val s = AppSettings(store)
        assertEquals(NEWS_SOURCES.filter { it.default }.map { it.id }, s.newsSources.map { it.id })
        s.setEnabled("cnbc", false)
        s.addCustom("Fed press", "https://www.federalreserve.gov/feeds/press_all.xml")
        s.addCustom("Fed (again)", "https://www.federalreserve.gov/feeds/press_all.xml") // same address replaces it
        val again = AppSettings(store)
        assertFalse(again.newsSources.any { it.id == "cnbc" })
        val custom = again.customFeeds.single()
        assertEquals("Fed (again)", custom.name)
        assertEquals("custom:https://www.federalreserve.gov/feeds/press_all.xml", custom.id)
        assertTrue(custom in again.newsSources)
        again.removeCustom(custom.id)
        assertTrue(AppSettings(store).customFeeds.isEmpty())
        assertFalse(AppSettings(store).newsSources.any { it.id == custom.id })
    }

    @Test
    fun clearingTheCacheKeepsEverythingElse() {
        val store = MapStore()
        store.map += mapOf("fund.AAPL" to "x".repeat(100), "econ.events" to "[]", "econ.fetched" to "1", "hist.VGWL.F" to "1,2", "name.VGWL.F" to "1|x", "start.overview" to "{}", "heat.rates" to "{}", "heatmap.view" to "Coins|world|1d|Cap", "alerts" to "[...]", "chart.symbol" to "BTC/USDT")
        val s = AppSettings(store)
        assertEquals(listOf(1 to 200L, 2 to 6L, 1 to 4L, 1 to 4L, 2 to 12L), s.cacheUsage().map { it.second to it.third })
        s.clearCache()
        assertEquals(setOf("alerts", "chart.symbol", "heatmap.view"), store.map.keys)
    }

    @Test
    fun theRiskNoticeIsAcceptedOnceAndCanBeWithdrawn() {
        val store = MapStore()
        AppSettings(store).acceptRisk(1_700_000_000_000)
        assertEquals(1_700_000_000_000, AppSettings(store).riskAccepted)
        AppSettings(store).revokeRisk()
        assertNull(AppSettings(store).riskAccepted)
    }

    @Test
    fun sizesUseBinaryUnits() {
        assertEquals(listOf("512 B", "40 KB", "1.5 MB"), listOf(formatBytes(512), formatBytes(40_960), formatBytes(1_572_864)))
    }
}
