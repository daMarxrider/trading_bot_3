// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlin.test.Test
import kotlin.test.assertEquals

/** The calendar details against `resources/data/econ.json` (desktop values, `android/tools/econ_goldens.py`). */
class EconDetailTest {
    private val golden = parseJson(readTestResource("data/econ.json")).obj()
    private val now = (golden.getValue("now") as Double).toLong()
    private val values: EconValues = golden.getValue("values").obj().mapValues { (_, r) -> r.obj().mapValues { it.value as Double } }
    private val stored = golden.getValue("stored").list().map { event(it.obj()) }

    private fun event(o: Map<String, Any?>) =
        EconEvent((o.getValue("time") as Double).toLong(), o["title"] as String, o["country"] as String, forecast = o["forecast"] as String)

    @Test
    fun filtersAndExplanationsAreTheDesktops() {
        golden.getValue("topics").obj().forEach { (title, topic) -> assertEquals(topic, EconDetail.topic(title), title) }
        golden.getValue("about").list().map { it.list() }.forEach { (title, country, what, markets) ->
            assertEquals(what to markets, EconDetail.about(title as String, country as String), "$title $country")
        }
    }

    @Test
    fun actualsAndSurprisesAreTheDesktops() {
        golden.getValue("figures").list().map { it.obj() }.forEach { row ->
            val e = event(row)
            val unit = EconDetail.seriesFor(e)?.unit.orEmpty()
            val value = EconDetail.actual(e, values, now)
            assertEquals(row["actual"], EconDetail.text(value, unit), e.title)
            assertEquals(row["surprise"], EconDetail.surpriseText(EconDetail.surprise(value, e.forecast, unit), unit), e.title)
        }
    }

    @Test
    fun theLastReleasesAreTheDesktops() {
        golden.getValue("history").list().map { it.obj() }.forEach { h ->
            val got = EconDetail.history(event(h), stored, values, now)
                .map { listOf(it.month, it.time ?: 0L, it.actual, it.forecast, EconDetail.surpriseText(it.diff, "K")) }
            val want = h.getValue("rows").list().map { r -> r.list().let { listOf(it[0], (it[1] as Double).toLong(), it[2], it[3], it[4]) } }
            assertEquals(want, got, h["title"] as String)
        }
    }

    @Test
    fun movesAndCountdownsAreTheDesktops() {
        val candles = golden.getValue("candles").list().map { it.list() }
            .map { (t, o, c) -> Candle((t as Double).toLong(), o as Double, o, o, c as Double, 0.0) }
        val times = golden.getValue("times").list().map { (it as Double).toLong() }
        val want = golden.getValue("moves").list().map { it.list() }
        val got = EconDetail.moves(times, candles)
        assertEquals(want.size, got.size)
        want.zip(got).forEach { (w, g) ->
            assertEquals((w[0] as Double).toLong(), g.time)
            assertEquals(w[1] as Double?, g.hour)
            assertEquals(w[2] as Double?, g.day)
        }
        golden.getValue("countdown").list().map { it.list() }.forEach { (minutes, text) ->
            assertEquals(text, EconDetail.countdown(now + (minutes as Double).toLong() * 60_000L, now))
        }
    }
}
