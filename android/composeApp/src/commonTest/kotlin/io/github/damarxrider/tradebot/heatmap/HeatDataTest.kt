// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.heatmap

import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Heat map's rules, texts and fields (#452) against the desktop's (`resources/data/heatmap.json`). */
class HeatDataTest {
    private val golden = Json.parseToJsonElement(readTestResource("data/heatmap.json")).jsonObject

    private fun obj(key: String) = golden.getValue(key).jsonObject
    private fun rows(key: String) = golden.getValue(key).jsonArray
    private fun strings(e: JsonElement) = e.jsonArray.map { it.jsonPrimitive.content }
    private fun texts(o: JsonObject) = o.mapValues { it.value.jsonPrimitive.content }
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private val JsonElement.number get() = jsonPrimitive.doubleOrNull

    private fun near(wanted: Double?, got: Double?, what: String) =
        assertTrue(if (wanted == null || got == null) wanted == got else abs(wanted - got) <= 1e-9 * maxOf(1.0, abs(wanted)), "$what: $got instead of $wanted")

    private fun sameTile(wanted: JsonObject, got: HeatTile) {
        assertEquals(listOf("symbol", "name", "label", "group", "country").map { wanted.text(it) }, listOf(got.symbol, got.name, got.label, got.group, got.country))
        near(wanted.getValue("cap").number, got.cap, "${got.symbol} cap")
        near(wanted.getValue("volume").number, got.volume, "${got.symbol} volume")
        near(wanted.getValue("money").number, got.money, "${got.symbol} money")
        val figures = wanted.getValue("figures").jsonObject
        assertEquals(figures.keys, got.figures.keys)
        figures.forEach { (k, v) -> near(v.number, got.figures[k], "${got.symbol} $k") }
    }

    private val rates = obj("rates").mapValues { it.value.number!! }
    private val shares = obj("shares").mapValues { it.value.number }
    private val found = rows("found").map { it.jsonObject }.associate { (it.text("country") to it.text("sector")) to it.getValue("rows").jsonArray.map { r -> r.jsonObject } }

    @Test
    fun countriesSectorsAndKindsAreTheDesktops() {
        assertEquals(texts(obj("countries")).toList(), COUNTRIES.toList())
        assertEquals(obj("exchanges").mapValues { strings(it.value) }, EXCHANGES.mapValues { it.value.split(' ') })
        assertEquals(texts(obj("sectors")).toList(), SECTORS.toList())
        assertEquals(texts(obj("etf_kinds")).toList(), ETF_KINDS.toList())
        assertEquals(obj("etf_categories").mapValues { strings(it.value) }, ETF_CATEGORIES)
        assertEquals(strings(golden.getValue("etf_bets")) to strings(golden.getValue("etf_exchanges")), ETF_BETS to ETF_EXCHANGES)
        assertEquals(texts(obj("labels")), LABELS)
        assertEquals(strings(golden.getValue("currencies")), CURRENCIES)
        assertEquals(strings(golden.getValue("stablecoins")).toSet(), STABLECOINS)
        assertEquals(strings(golden.getValue("periods")) to strings(golden.getValue("colours")), PERIODS to COLOURS.keys.toList())
        assertEquals(obj("full").mapValues { it.value.jsonPrimitive.int }, FULL)
        assertEquals(strings(golden.getValue("shows")), SHOWS.keys.toList())
        assertEquals(SECTORS.keys, WORTH.keys)
    }

    @Test
    fun companiesAreReadAsOnTheDesktop() = rows("picked").map { it.jsonObject }.forEach { case ->
        val (tiles, learnt) = oneEach(listings(found, rates, shares), texts(case.getValue("homes").jsonObject))
        val wanted = case.getValue("tiles").jsonArray.map { it.jsonObject }
        assertEquals(wanted.map { it.text("symbol") }, tiles.map { it.symbol })
        wanted.zip(tiles).forEach { (w, t) -> sameTile(w, t) }
        assertEquals(texts(case.getValue("learnt").jsonObject), learnt)
    }

    @Test
    fun onlyCompaniesWorthAskingAreAskedForTheirShares() {
        assertEquals(strings(golden.getValue("asked")), withoutValue(found, rates, emptySet()))
        assertEquals(emptyList(), withoutValue(found, rates, setOf("HLMA.L")))
    }

    @Test
    fun aFundIsAsLargeAsItsAssets() = rows("funds").map { it.jsonObject }.forEach { case ->
        val got = tile(case.getValue("row").jsonObject, "stocks", "us", mapOf("USD" to 1.0), etf = true)
        if (case.getValue("tile") is JsonNull) assertNull(got) else sameTile(case.getValue("tile").jsonObject, got!!)
    }

    @Test
    fun longerChangesAreTheDesktops() = rows("sparks").map { it.jsonObject }.forEach { case ->
        val raw = case.getValue("raw").jsonObject
        val got = HeatClient.sparkChanges(raw)!!
        val wanted = case.getValue("changes").jsonObject
        assertEquals(wanted.keys, got.keys)
        wanted.forEach { (p, v) -> near(v.number, got[p], "${raw.text("symbol")} $p") }
    }

    @Test
    fun theWorldsSectorsAreTheDesktops() {
        val heat = Heat(oneEach(listings(found, rates, shares), emptyMap()).first, 0)
        val got = sectorsOf(heat)
        rows("world").map { it.jsonObject }.zip(got).forEach { (w, s) ->
            assertEquals(w.text("key") to w.text("label"), s.key to s.label)
            near(w.getValue("cap").number, s.cap, s.key)
            near(w.getValue("change").number, s.change, s.key)
        }
        assertEquals(rows("world").size, got.size)
    }

    @Test
    fun fieldsLieWhereTheDesktopsLie() = rows("fields").map { it.jsonObject }.forEach { case ->
        val (w, h) = case.getValue("size").jsonArray.map { it.number!! }
        val got = squarify(case.getValue("values").jsonArray.map { it.number!! }, w, h)
        val wanted = case.getValue("boxes").jsonArray.map { b -> b.jsonArray.map { it.number!!.toFloat() } }
        assertEquals(wanted.size, got.size)
        wanted.zip(got).forEach { (b, f) -> listOf(f.x, f.y, f.w, f.h).zip(b).forEach { (a, e) -> assertEquals(e, a, 0.01f) } }
    }

    @Test
    fun figuresReadAsOnTheDesktop() {
        rows("money").map { it.jsonArray }.forEach { (value, text) -> assertEquals(text.jsonPrimitive.content, moneyText(value.number)) }
        rows("figures").map { it.jsonArray }.forEach { (value, colour, text, way) ->
            val c = colour.jsonPrimitive.content
            assertEquals(text.jsonPrimitive.content to way.jsonPrimitive.int, figureText(value.number, c).replace(",", "") to direction(value.number, c)) // thousands are grouped as everywhere in the app
        }
    }

    @Test
    fun aScreenReaderHearsTheDirection() {
        assertEquals("up 1.2%", spoken(0.0123, "1d"))
        assertEquals("down 1.2%", spoken(-0.0123, "1d"))
        assertEquals("unchanged, 0.0%", spoken(0.0, "1d"))
        assertEquals("1.3 times the usual volume", spoken(1.26, RATIO))
        assertEquals("no figure", spoken(null, "1d"))
    }

    @Test
    fun everyBundledHomeIsACountryOfThePage() {
        assertTrue(COUNTRIES.keys.containsAll(HOMES.keys) && KNOWN_HOMES.size > 1000)
        assertTrue(SECTORS.keys.containsAll(UNVALUED.keys))
    }
}
