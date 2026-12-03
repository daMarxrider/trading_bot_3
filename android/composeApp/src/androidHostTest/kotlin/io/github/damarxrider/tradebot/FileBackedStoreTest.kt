// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileBackedStoreTest {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun keys() = map.keys.toSet()
        override fun remove(key: String) { map.remove(key) }
    }

    private val dir: File = Files.createTempDirectory("store").toFile()

    @Test
    fun largeValuesLiveInFilesAndSettingsStayInPreferences() {
        val base = MapStore()
        val store = FileBackedStore(base, dir)
        store.put("hist.BTC/USDT", "1,2")
        store.put("settings.theme", "Paper")
        assertEquals(setOf("settings.theme"), base.map.keys)
        assertEquals("1,2", store.get("hist.BTC/USDT"))
        assertEquals(setOf("settings.theme", "hist.BTC/USDT"), store.keys())
        store.remove("hist.BTC/USDT")
        assertNull(store.get("hist.BTC/USDT"))
    }

    @Test
    fun aValueFromAnEarlierVersionMovesIntoAFile() {
        val base = MapStore().apply { map["fund.AAPL"] = "snapshot" }
        assertEquals("snapshot", FileBackedStore(base, dir).get("fund.AAPL"))
        assertTrue(base.map.isEmpty())
        assertEquals("snapshot", FileBackedStore(base, dir).get("fund.AAPL"))
    }

    @Test
    fun aFileNobodyWroteForTwoMonthsIsDropped() {
        FileBackedStore(MapStore(), dir).run { put("hist.OLD", "a"); put("hist.NEW", "b") }
        File(dir, "hist.OLD").setLastModified(System.currentTimeMillis() - FileBackedStore.UNUSED_MS - 60_000)
        assertEquals(setOf("hist.NEW"), FileBackedStore(MapStore(), dir).keys())
    }
}
