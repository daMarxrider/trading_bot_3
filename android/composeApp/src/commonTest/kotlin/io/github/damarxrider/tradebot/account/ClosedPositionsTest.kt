// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.Day
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ClosedPositionsTest {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
        override fun keys() = map.keys.toSet()
    }

    private val today = Day(2026, 12, 2)
    private val changes = listOf(
        ShareChange(Day(2025, 1, 10), "US0001", "Sold Inc", 10.0),
        ShareChange(Day(2025, 12, 1), "US0001", "Sold Inc", -10.0),
        ShareChange(Day(2025, 3, 1), "US0002", "Held Inc", 5.0),
        ShareChange(Day(2026, 11, 20), "US0003", "Just Sold", 1.0),
        ShareChange(Day(2026, 11, 25), "US0003", "Just Sold", -1.0),
    )

    @Test
    fun onlyAPositionSoldOutAWhileAgoCounts() {
        assertEquals(setOf("US0001"), ClosedPositions.closed(changes, today))
    }

    @Test
    fun keptEntitlementsComeBackAndAnyNewChangeMakesThemStale() {
        val store = MapStore()
        val ents = listOf(Entitlement(Day(2025, 6, 1), "US0001", "SLD", "Sold Inc", 10.0, 0.5, "USD"))
        ClosedPositions.write(store, changes, "US0001", "SLD", ents)
        assertEquals(ents, ClosedPositions.read(store, changes, "US0001", "SLD"))
        val bought = changes + ShareChange(Day(2026, 1, 5), "US0001", "Sold Inc", 3.0)
        assertNull(ClosedPositions.read(store, bought, "US0001", "SLD"), "a later purchase: compute again")
        assertNull(ClosedPositions.read(store, changes, "US0001", "SLD2"), "a corrected ticker: compute again")
        assertNull(ClosedPositions.read(store, changes, "US0002", "HLD"))
    }

    @Test
    fun noEntitlementsAreNotKeptBecauseNoDataIsNotNoDividends() {
        val store = MapStore()
        ClosedPositions.write(store, changes, "US0001", "SLD", emptyList())
        assertNull(store.get("ents.US0001"))
    }
}
