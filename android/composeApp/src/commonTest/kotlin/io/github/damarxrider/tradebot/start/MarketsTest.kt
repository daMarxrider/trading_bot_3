// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.start

import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.data.CorporateEvent
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.EconEvent
import io.github.damarxrider.tradebot.data.Snapshot
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Start page's figures and sentences (#440) against the desktop's (`resources/data/start.json`), and the phone's own parts. */
class MarketsTest {
    private val golden = Json.parseToJsonElement(readTestResource("data/start.json")).jsonObject
    private val now = (golden.getValue("now").jsonPrimitive.double * 1000).toLong()

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.doubleOrNull
    private fun millis(o: JsonObject, key: String) = (o.number(key)!! * 1000).toLong()
    private fun utc(at: Long) = (at / 60_000).let { "${(it / 60 % 24).toString().padStart(2, '0')}:${(it % 60).toString().padStart(2, '0')}" }

    @Test
    fun theMarketsFundsAndMapAreTheDesktops() {
        assertEquals(golden.getValue("places").jsonArray.map { p -> p.jsonArray.map { it.jsonPrimitive.content }.let { Place(it[0], it[1], it[2], it[3].toDouble(), it[4].toDouble()) } }, PLACES)
        assertEquals(golden.getValue("funds").jsonObject.mapValues { it.value.jsonPrimitive.content }, FUNDS)
        assertEquals(golden.getValue("land").jsonPrimitive.int, LAND_DOTS.size)
        assertEquals(golden.getValue("land_sum").jsonArray.map { it.jsonPrimitive.double }, listOf(LAND_DOTS.sumOf { it.first }, LAND_DOTS.sumOf { it.second }))
    }

    @Test
    fun quotesAreReadAsOnTheDesktop() = golden.getValue("answers").jsonArray.map { it.jsonObject }.forEach { case ->
        val raw = case.getValue("raw").jsonObject
        val symbol = raw.text("symbol")
        val q = parseQuote(raw, if (symbol == "^GDAXI") "DAX" else "")
        val wanted = case.getValue("expected")
        if (wanted is JsonNull) return@forEach assertNull(q, symbol)
        val e = wanted.jsonObject
        assertNotNull(q, symbol)
        assertEquals(e.text("name") to e.number("price"), q.name to q.price, symbol)
        val change = e.number("change")
        if (change == null) assertNull(q.change, symbol) else assertTrue(abs(change - q.change!!) < 1e-12, symbol)
        assertEquals(millis(e, "opens") to millis(e, "closes"), q.opens to q.closes, symbol)
        assertEquals(e.getValue("points").jsonArray.map { it.jsonPrimitive.double }, q.points, symbol)
    }

    @Test
    fun theSentencesAreTheDesktops() = golden.getValue("worlds").jsonArray.map { it.jsonObject }.forEach { w ->
        val changes = w.getValue("changes").jsonArray.map { it.jsonPrimitive.doubleOrNull }
        val o = Overview(PLACES.zip(changes).associate { (p, c) -> p.symbol to MarketQuote(p.symbol, p.name, 1.0, c, millis(w, "opens"), millis(w, "closes")) })
        assertEquals(w.text("headline") to w.text("hours"), headline(o) to hours(o, now, ::utc))
    }

    @Test
    fun pricesAndChangesReadAsOnTheDesktop() = golden.getValue("texts").jsonArray.map { it.jsonObject }.forEach { t ->
        val q = MarketQuote(t.text("symbol"), "", t.number("price")!!, t.number("change"))
        val (direction, text) = changeText(q)
        assertEquals(t.text("change_text"), text.replace('−', '-'), q.symbol)
        assertEquals(if (text.startsWith("+")) 1 else if (text.startsWith("−")) -1 else 0, direction, text)
        // the desktop doesn't round the last decimals of a tiny price to nine places
        if (q.price > 0.001) assertEquals(t.text("price_text"), priceText(q), q.symbol)
    }

    @Test
    fun aTinyPriceStillHasFigures() = assertEquals("0.000003960", priceText(MarketQuote("PEPE/USDT", "PEPE", 0.00000396)))

    @Test
    fun whatMovedMostIsTheDesktops() {
        val m = golden.getValue("movers").jsonObject
        val quotes = m.getValue("changes").jsonArray.mapIndexed { i, c -> MarketQuote("$i", "", 1.0, c.jsonPrimitive.doubleOrNull) }
        assertEquals(m.getValue("expected").jsonArray.map { it.jsonPrimitive.double }, pickMovers(quotes).map { it.change })
    }

    @Test
    fun thePortfoliosDay() {
        // 110 was 100 and 80 was 100: 10 lost on 200, with 100 in cash on 300
        assertEquals(-10.0 / 300 * 100, dayPercent(listOf(110.0 to 10.0, 80.0 to -20.0), 290.0)!!, 1e-9)
    }

    @Test
    fun thePortfoliosDayIsNotGuessed() {
        assertNull(dayPercent(listOf(100.0 to 10.0, 50.0 to null), 150.0)) // a third of it unknown
        assertNull(dayPercent(listOf(100.0 to Double.NaN), 100.0))
        assertNull(dayPercent(emptyList(), 100.0)) // cash only
        assertNull(dayPercent(listOf(100.0 to -100.0), 100.0))
    }

    @Test
    fun labelsInOnePlaceArePushedApartAndStayOnTheMap() {
        val out = spread(List(5) { Box(50f, 50f, 40f, 20f) }, 300f, 200f, 4f)
        out.forEachIndexed { i, a ->
            assertTrue(a.x >= 0 && a.y >= 0 && a.x + a.width <= 300 && a.y + a.height <= 200, "$a")
            out.drop(i + 1).forEach { b -> assertTrue(a.x + a.width <= b.x || b.x + b.width <= a.x || a.y + a.height <= b.y || b.y + b.height <= a.y, "$a $b") }
        }
    }

    @Test
    fun labelsThatDontTouchStayWhereTheyAre() {
        val apart = listOf(Box(0f, 0f, 40f, 20f), Box(100f, 0f, 40f, 20f))
        assertEquals(apart, spread(apart, 300f, 200f, 4f))
    }

    @Test
    fun aLabelWiderThanTheMapDoesNotCrash() = assertEquals(0f, spread(listOf(Box(10f, 10f, 400f, 20f)), 300f, 200f, 4f).single().x)

    private val hour = 3_600_000L
    private val write = { at: Long, style: TimeStyle -> if (style == TimeStyle.Clock) utc(at) else Day.ofMillis(at).toString() }
    private fun results(symbol: String, day: Day) = symbol to Snapshot(symbol, events = listOf(CorporateEvent(day, "earnings", "")))

    @Test
    fun datesComeInOrder() {
        val noon = Day(2026, 12, 21).epochDay * 24 * hour + 12 * hour
        val events = listOf(EconEvent(noon + 5 * 24 * hour, "Later"), EconEvent(noon + 2 * hour, "Rate decision", "USD"))
        val found = comingUp(events, mapOf(results("A", Day(2026, 12, 23))), noon, write)
        assertEquals(listOf("Rate decision (USD), 14:00", "A: results", "Later, 12:00"), found.map { it.text })
        assertEquals("2026-12-23", found[1].day)
    }

    @Test
    fun whatIsOverOrFarAwayIsNotListed() {
        val noon = Day(2026, 12, 21).epochDay * 24 * hour + 12 * hour
        assertEquals(emptyList(), comingUp(listOf(EconEvent(noon - 1, "Past")), mapOf(results("A", Day(2027, 2, 1)), results("B", Day(2026, 12, 1))), noon, write))
    }

    @Test
    fun uprightEveryMarketIsOnItsTabsMapAndTheMapFitsTheWidth() {
        assertEquals(PLACES.map { it.symbol }.toSet(), AMERICA.labels!! + EUROPE_ASIA.labels!!)
        for (region in listOf(AMERICA, EUROPE_ASIA)) {
            for (p in PLACES.filter { it.symbol in region.labels!! }) {
                assertTrue(p.lon in region.west..region.east && p.lat in region.south..region.north, p.name)
            }
            val (scale, left, height) = region.fit(330.0)
            assertTrue(left >= 0 && left + (region.east - region.west) * scale <= 330.001)
            assertTrue(height <= 200)
        }
    }
}
