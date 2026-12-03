// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.calendar

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.EconCalendar
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals

/** The Calendar's one-line summary and its Filters count (#328). */
class CalendarFiltersTest {
    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) { map[key] = value }
    }

    private fun state() = CalendarState(EconCalendar(HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) }), MapStore()) { 0L }) { 0L }

    @Test
    fun theStartingFiltersReadAsPeriodAndImpactWithNothingCounted() {
        val s = state()
        assertEquals("Next 14 days · High impact", s.summary())
        assertEquals(0, s.changedFilters())
    }

    @Test
    fun everyChangeIsNamedAndCountedAndResetPutsItBack() {
        val s = state()
        s.ahead = 30; s.back = 7; s.impact = "low"; s.topic = "jobs"; s.country = "USD"; s.earnings = true
        assertEquals("Next 30 days and the past week · All impacts · Jobs · USD · Economic, Dividends, Earnings", s.summary())
        assertEquals(6, s.changedFilters())
        s.resetFilters()
        assertEquals(0, s.changedFilters())
    }

    @Test
    fun theReleasesOwnFiltersStaySilentWhileReleasesAreHidden() {
        val s = state()
        s.economic = false; s.topic = "jobs"; s.country = "USD"
        assertEquals("Next 14 days · Dividends", s.summary())
        assertEquals(1, s.changedFilters())
    }
}
