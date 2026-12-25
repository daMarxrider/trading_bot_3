// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.alerts

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.OrderBook
import io.github.damarxrider.tradebot.data.Quote
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.scanner.FilterOp
import io.github.damarxrider.tradebot.scanner.ScanFilter
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AlertsTest {
    private val hour = Timeframe.H1.millis

    private fun candles(vararg closes: Double) = closes.mapIndexed { i, c -> Candle(i * hour, c, c, c, c, 1.0) }

    private val price = Alert("p", AlertKind.Price, "BTC/USDT", op = PriceOp.AtOrAbove, value = 100.0)

    @Test
    fun aOnceAlertFiresAndSwitchesItselfOff() {
        val (next, fired) = evaluate(price, candles(90.0, 101.0), now = 5_000)
        assertNotNull(fired)
        assertFalse(next.enabled)
        assertEquals(5_000, next.lastFired)
        assertEquals(null, evaluate(price, candles(90.0, 99.0), now = 5_000).second)
    }

    @Test
    fun aRepeatAlertWaitsUntilTheConditionWasFalseAgain() {
        val repeat = price.copy(repeat = true)
        val (afterFire, f1) = evaluate(repeat, candles(101.0), 1)
        assertNotNull(f1)
        assertTrue(afterFire.enabled)
        assertFalse(afterFire.armed)
        val (still, f2) = evaluate(afterFire, candles(102.0), 2)
        assertNull(f2, "still above: no second notification")
        val (rearmed, f3) = evaluate(still, candles(95.0), 3)
        assertNull(f3)
        assertTrue(rearmed.armed)
        assertNotNull(evaluate(rearmed, candles(100.0), 4).second)
    }

    @Test
    fun dueByMinutesOrByCandleClose() {
        val every15 = price.copy(every = 15, lastRun = 0)
        assertTrue(isDue(every15, 15 * 60_000L))
        assertFalse(isDue(every15.copy(lastRun = 60_000), 15 * 60_000L))
        val atClose = price.copy(every = null, lastRun = hour + 10)
        assertFalse(isDue(atClose, 2 * hour - 1))
        assertTrue(isDue(atClose, 2 * hour))
        assertFalse(isDue(price.copy(enabled = false), Long.MAX_VALUE))
    }

    @Test
    fun indicatorAlertsUseTheLastClosedCandle() {
        // SMA 3 crosses: flat 10, then 20 on the closed candle; the live candle drops back
        val c = candles(10.0, 10.0, 10.0, 10.0, 20.0, 5.0)
        val now = c.last().time + hour / 2
        val cross = Alert("i", AlertKind.Indicator, "X", indicatorId = "sma", params = mapOf("period" to 3.0), signal = "cross_up")
        assertNotNull(evaluate(cross, c, now).second)
        val above = cross.copy(signal = null, filter = ScanFilter(0, 0, "value", FilterOp.Above, 13.0))
        assertNotNull(evaluate(above, c, now).second, "SMA 3 at the closed candle is 13.33")
        assertNull(evaluate(above.copy(filter = ScanFilter(0, 0, "value", FilterOp.Above, 14.0)), c, now).second)
    }

    @Test
    fun aScanReportsOnlySymbolsNewSinceTheLastRun() {
        // SMA 3 above 13 at the closed candle: X and Y meet it, Z stays flat, GONE has no data
        val up = candles(10.0, 10.0, 10.0, 10.0, 20.0, 5.0)
        val flat = candles(10.0, 10.0, 10.0, 10.0, 10.0, 10.0)
        val now = up.last().time + hour / 2
        val scan = Alert(
            "s", AlertKind.Scan, "", indicatorId = "sma", params = mapOf("period" to 3.0),
            filter = ScanFilter(0, 0, "value", FilterOp.Above, 13.0), symbols = listOf("X", "Y", "Z", "GONE"), lastMatches = listOf("Y"),
        )
        val (next, fired) = evaluateScan(scan, mapOf("X" to up, "Y" to up, "Z" to flat), now)
        assertEquals(listOf("X", "Y"), next.lastMatches, "remembered for the next run")
        assertEquals("X", fired!!.text, "Y matched last time already")
        assertTrue(fired.title.endsWith("1 new"))
        assertTrue(next.enabled, "a scan keeps running")
        assertNull(evaluateScan(next, mapOf("X" to up, "Y" to up, "Z" to flat), now).second, "nothing new")
        assertFailsWith<IllegalArgumentException> { evaluateScan(scan, emptyMap(), now) }
        assertEquals("Pick the symbols to scan", problem(scan.copy(symbols = emptyList())))
        assertNull(problem(scan), "a scan has no single symbol")
        assertEquals(listOf(scan), alertsFromJson(alertsToJson(listOf(scan))))
    }

    @Test
    fun problemsAreNamed() {
        assertEquals("Enter a price", problem(price.copy(value = Double.NaN)))
        assertEquals("Add a condition", problem(Alert("x", AlertKind.Indicator, "X", indicatorId = "rsi")))
        assertNull(problem(price))
    }

    @Test
    fun jsonRoundTripsAndSkipsBrokenEntries() {
        val ind = Alert(
            "i", AlertKind.Indicator, "AAPL", Timeframe.D1, indicatorId = "rsi", params = mapOf("period" to 7.0),
            filter = ScanFilter(0, 0, "value", FilterOp.Outside, 30.0, 70.0), every = null, repeat = true, lastRun = 9, error = "boom",
        )
        assertEquals(listOf(price, ind), alertsFromJson(alertsToJson(listOf(price, ind))))
        assertEquals(listOf(price), alertsFromJson(alertsToJson(listOf(price)).replace("]", ",{\"kind\":\"Nope\"}]")))
        assertEquals(emptyList(), alertsFromJson("not json"))
    }

    private class MapStore : KeyValueStore {
        val map = mutableMapOf<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
    }

    private inner class FakeMarket : MarketData {
        override suspend fun candles(symbol: String, timeframe: Timeframe): List<Candle> =
            if (symbol == "GONE") throw MarketDataException("no data for GONE") else candles(90.0, 105.0)
        override suspend fun quotes(symbols: List<String>) = emptyMap<String, Quote>()
        override suspend fun orderBook(symbol: String, levels: Int) = OrderBook(symbol, emptyList(), emptyList())
        override suspend fun search(query: String) = emptyList<SymbolInfo>()
    }

    @Test
    fun aPassFiresDueAlertsStoresErrorsAndSkipsTheRest() = runTest {
        val store = AlertStore(MapStore())
        store.save(listOf(price, price.copy(id = "gone", symbol = "GONE"), price.copy(id = "later", lastRun = 600_000)))
        val fired = store.runDue(FakeMarket(), now = 960_000)
        assertEquals(listOf("p"), fired.map { it.alert.id })
        val after = store.load().associateBy { it.id }
        assertFalse(after.getValue("p").enabled)
        assertEquals("no data for GONE", after.getValue("gone").error)
        assertEquals(600_000, after.getValue("later").lastRun, "not due yet")
    }

    private class FakeDelivery(override val allowed: Boolean) : AlertDelivery {
        val shown = mutableListOf<Fired>()
        override fun notify(fired: Fired) {
            shown += fired
        }
        override fun schedule(anyEnabled: Boolean) {}
        override fun requestPermission(onResult: (Boolean) -> Unit) = onResult(allowed)
    }

    @Test
    fun withNotificationsBlockedAlertsWaitInsteadOfFiringUnseen() = runTest {
        val store = MapStore()
        AlertStore(store).save(listOf(price))
        val state = AlertsState(store, FakeMarket())
        val blocked = FakeDelivery(allowed = false)
        state.tick(blocked)
        assertTrue(state.list.single().enabled, "still waiting to fire")
        val allowed = FakeDelivery(allowed = true)
        state.tick(allowed)
        assertEquals(listOf("p"), allowed.shown.map { it.alert.id })
        assertFalse(state.list.single().enabled)
    }

    @Test
    fun switchingAnAlertOnChecksItAtTheNextTick() {
        val store = MapStore()
        AlertStore(store).save(listOf(price.copy(enabled = false, lastRun = 123)))
        val state = AlertsState(store, FakeMarket())
        state.toggle(state.list.single(), FakeDelivery(true))
        assertEquals(0, state.list.single().lastRun)
        assertEquals(1, state.changes)
    }

    // Weekly alerts at each close (#419): candles run from Monday, the epoch's first day was a Thursday.

    /** [hourOfDay] UTC on a day of December 2026; the 14th and 21st are Mondays. */
    private fun december(day: Int, hourOfDay: Int = 0) = Day(2026, 12, day).epochDay * 24 * hour + hourOfDay * hour

    private val weekly = price.copy(timeframe = Timeframe.W1, every = null, lastRun = december(16))

    @Test
    fun aWeeklyAlertIsDueOnMonday() = assertTrue(isDue(weekly, december(21)))

    @Test
    fun aWeeklyAlertIsNotDueOnThursday() = assertFalse(isDue(weekly, december(17)))

    @Test
    fun aWeeklyAlertIsNotDueBeforeTheWeekEnds() = assertFalse(isDue(weekly, december(21) - 1))

    @Test
    fun aDailyAlertIsStillDueAtMidnight() = assertTrue(isDue(weekly.copy(timeframe = Timeframe.D1), december(17)))

    /** Whether "close above 15" holds on Monday the 21st, just after midnight, for weeks that closed at 10, [last] and (so far) [forming]. */
    private fun holdsOnMonday(last: Double, forming: Double, mondayStamp: Long): Boolean {
        val week = Timeframe.W1.millis
        val bars = listOf(10.0, last, forming).mapIndexed { i, c -> Candle(mondayStamp + (i - 2) * week, c, c, c, c, 1.0) }
        val above = Alert("w", AlertKind.Indicator, "X", Timeframe.W1, indicatorId = "sma", params = mapOf("period" to 1.0),
            filter = ScanFilter(0, 0, "value", FilterOp.Above, 15.0), every = null)
        return evaluate(above, bars, december(21) + 60_000).second != null
    }

    @Test
    fun theWeekThatJustEndedCountsInNewYork() = assertTrue(holdsOnMonday(last = 20.0, forming = 5.0, mondayStamp = december(21, 5)))

    @Test
    fun theWeekThatJustEndedCountsInFrankfurt() = assertTrue(holdsOnMonday(last = 20.0, forming = 5.0, mondayStamp = december(20, 23)))

    @Test
    fun theWeekThatJustEndedCountsForCrypto() = assertTrue(holdsOnMonday(last = 20.0, forming = 5.0, mondayStamp = december(21)))

    @Test
    fun theNewWeekDoesNotCountYet() = assertFalse(holdsOnMonday(last = 5.0, forming = 20.0, mondayStamp = december(20, 23)))

    // Daily alerts: a day is stamped with its exchange's opening time or midnight, and the check runs just after midnight UTC.

    /** Whether "close above 15" holds on the 17th, just after midnight, when the day stamped [stamp] closed (or stands) at 20 and the one before at 10. */
    private fun holdsAfterMidnight(stamp: Long): Boolean {
        val bars = listOf(10.0, 20.0).mapIndexed { i, c -> Candle(stamp + (i - 1) * 24 * hour, c, c, c, c, 1.0) }
        val above = Alert("d", AlertKind.Indicator, "X", Timeframe.D1, indicatorId = "sma", params = mapOf("period" to 1.0),
            filter = ScanFilter(0, 0, "value", FilterOp.Above, 15.0), every = null)
        return evaluate(above, bars, december(17) + 60_000).second != null
    }

    @Test
    fun theDayThatJustEndedCountsInNewYork() = assertTrue(holdsAfterMidnight(december(16, 14) + hour / 2))

    @Test
    fun theDayThatJustEndedCountsInFrankfurt() = assertTrue(holdsAfterMidnight(december(16, 8)))

    @Test
    fun theDayThatJustEndedCountsForCrypto() = assertTrue(holdsAfterMidnight(december(16)))

    @Test
    fun theDayThatJustEndedCountsFromLocalMidnight() = assertTrue(holdsAfterMidnight(december(16, 5)))

    @Test
    fun aNewDayDoesNotCountForCrypto() = assertFalse(holdsAfterMidnight(december(17)))

    @Test
    fun aNewDayDoesNotCountInTokyo() = assertFalse(holdsAfterMidnight(december(16, 15)))

    @Test
    fun aNewDayDoesNotCountInSydney() = assertFalse(holdsAfterMidnight(december(16, 23)))
}
