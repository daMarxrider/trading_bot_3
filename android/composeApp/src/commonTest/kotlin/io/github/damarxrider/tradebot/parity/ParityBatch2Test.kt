// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.parity

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.chart.ChartSettings
import io.github.damarxrider.tradebot.chart.DrawingStore
import io.github.damarxrider.tradebot.chart.DrawingsState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Settings the desktop remembers, remembered on the phone too (#286): the magnet, the volume overlay. */
class ParityBatch2Test {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
    }

    @Test
    fun theMagnetIsRememberedAcrossRestarts() {
        val store = MapStore()
        val a = DrawingsState(DrawingStore(store))
        assertFalse(a.magnet)
        a.chooseMagnet(true)
        assertTrue(DrawingsState(DrawingStore(store)).magnet)
        assertEquals("1", store.map["chart.magnet"], "the desktop's key")
    }

    @Test
    fun theVolumeOverlayIsOffByDefaultAsOnTheDesktopAndRemembered() {
        val store = MapStore()
        assertFalse(ChartSettings(store).volumeOverlay)
        ChartSettings(store).chooseVolumeOverlay(true)
        assertTrue(ChartSettings(store).volumeOverlay)
        assertEquals("1", store.map["chart.volume_overlay"])
    }
}
