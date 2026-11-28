// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every ported indicator against the values the desktop code computes (golden.json). */
class IndicatorGoldenTest {
    private val fixture = golden["fixture"].obj()
    private val full = Ohlc(
        fixture["open"].doubles(), fixture["high"].doubles(), fixture["low"].doubles(), fixture["close"].doubles(),
        time = fixture["time"].doubles(), volume = fixture["volume"].doubles(),
    )
    private val bare = Ohlc(fixture["open"].doubles(), fixture["high"].doubles(), fixture["low"].doubles(), fixture["close"].doubles())
    private val indicators = golden["indicators"].obj()

    @Test
    fun registryHoldsExactlyTheIndicatorsWithGoldens() {
        assertEquals(indicators.keys.sorted(), Indicators.all.map { it.id }.sorted())
    }

    @Test
    fun metadataMatchesTheDesktop() {
        for (ind in Indicators.all) {
            val meta = indicators[ind.id].obj()["meta"].obj()
            val id = ind.id
            assertEquals(meta["description"], ind.description, "$id description")
            assertEquals(meta["category"], ind.category.key, "$id category")
            assertEquals(meta["overlay"], ind.overlay, "$id overlay")
            assertEquals(meta["outputs"], ind.outputs, "$id outputs")
            assertEquals(meta["levels"], ind.levels, "$id levels")
            assertEquals(meta["alerts"], ind.alerts.keys.toList(), "$id alerts")
            assertEquals(meta["hidden"], ind.hidden, "$id hidden")
            assertEquals(meta["uses_volume"], ind.usesVolume, "$id uses_volume")
            val params = meta["params"].list().map { it.obj() }
            assertEquals(params.map { it["name"] }, ind.params.map { it.name }, "$id params")
            for ((spec, p) in ind.params.zip(params)) {
                assertEquals(p["default"], spec.default, "$id.${spec.name} default")
                assertEquals(p["low"], spec.low, "$id.${spec.name} low")
                assertEquals(p["high"], spec.high, "$id.${spec.name} high")
                assertEquals(p["integer"], spec.integer, "$id.${spec.name} integer")
                assertEquals(p["share"], spec.share, "$id.${spec.name} share")
            }
        }
    }

    @Test
    fun valuesMatchTheDesktopWithEveryParameterSet() {
        var checked = 0
        for (ind in Indicators.all) {
            for (case in indicators[ind.id].obj()["cases"].list().map { it.obj() }) {
                val params = case["params"].obj().mapValues { it.value as Double }
                val out = ind.compute(full, params)
                for ((name, expected) in case["outputs"].obj()) {
                    assertSeries(expected.doubles(), out.getValue(name), "${ind.label(params)}.$name")
                    checked++
                }
            }
        }
        assertTrue(checked > 150, "only $checked outputs checked")
    }

    @Test
    fun withoutTimestampsOrVolumeTheyMatchTooMostlyNaN() {
        for (ind in Indicators.all) {
            val case = indicators[ind.id].obj()["bare"].obj()
            val out = ind.compute(bare)
            for ((name, expected) in case["outputs"].obj()) assertSeries(expected.doubles(), out.getValue(name), "${ind.id} bare.$name")
        }
    }

    @Test
    fun theDesktopIndicatorsNotPortedAreTheKnownOnes() {
        // market data (needs a data feed), Elliott waves and the swing-point patterns: see the README
        assertEquals(
            listOf(
                "active_addresses", "chart_patterns", "elliott", "exchange_netflow", "fear_greed", "funding", "mvrv",
                "news_sentiment", "oi_change", "open_interest", "support_resistance", "volume_levels",
            ),
            golden["skipped"],
        )
    }
}
