// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.company

import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The flow and the questions of the Company page (#435) against the desktop's (`resources/data/company.json`). */
class CompanyTest {
    private val golden = Json.parseToJsonElement(readTestResource("data/company.json")).jsonObject
    private val today = Day.parse(golden.getValue("today").jsonPrimitive.content)!!
    private val cases = golden.getValue("cases").jsonArray.map { it.jsonObject }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.list(key: String) = getValue(key).jsonArray
    private fun JsonArray.texts() = map { it.jsonPrimitive.content }
    private fun load(case: JsonObject) = parseCompany(case.text("symbol"), case.getValue("raw").jsonObject).withMore(case.getValue("more").jsonObject)
    private fun company(symbol: String) = load(cases.first { it.text("symbol") == symbol })

    private fun assertClose(expected: Double, actual: Double, what: String) =
        assertTrue(abs(expected - actual) <= max(abs(expected), 1.0) * 1e-6, "$what: expected $expected, got $actual")

    @Test
    fun theOlderYearsAreTheDesktops() {
        val sec = golden.getValue("sec").jsonObject
        fun figures(key: String) = sec.getValue(key).jsonObject.entries.associate { (end, row) -> Day.parse(end)!! to row.jsonObject.mapValues { it.value.jsonPrimitive.double } }
        val splits = sec.list("splits").map { Day.parse(it.jsonArray[0].jsonPrimitive.content)!! to it.jsonArray[1].jsonPrimitive.double }
        val found = olderYears(figures("years"), sec.list("facts").map { secYearly(it, "USD") }, splits)
        val wanted = figures("older")
        assertEquals(wanted.keys, found.keys)
        wanted.forEach { (end, row) ->
            assertEquals(row.keys, found.getValue(end).keys, "$end")
            row.forEach { (key, v) -> assertClose(v, found.getValue(end).getValue(key), "$end $key") }
        }
        val tickers = secTickers(sec.getValue("tickers"))
        sec.list("numbers").map { it.jsonArray }.forEach { (symbol, name, numbers) ->
            assertEquals(numbers.jsonArray.map { it.jsonPrimitive.int }, secNumbers(symbol.jsonPrimitive.content, name.jsonPrimitive.content, tickers), "$symbol")
        }
    }

    @Test
    fun narrowBarsLeaveOutTheSameWordsAsTheDesktops() = golden.list("spoken").map { it.jsonArray }.forEach { (texts, labels, step, wanted) ->
        fun widths(a: kotlinx.serialization.json.JsonElement) = a.jsonArray.map { it.jsonPrimitive.double.toFloat() }
        val found = spokenBars(widths(texts), widths(labels), step.jsonPrimitive.double.toFloat(), 6f)
        assertEquals(wanted.jsonArray.map { r -> r.jsonArray.map { it.jsonPrimitive.int } }, found.map { (i, near) -> listOf(i, near.first, near.last) })
    }

    @Test
    fun theFlowIsTheDesktops() = cases.forEach { case ->
        val c = load(case)
        val e = case.getValue("expected").jsonObject
        assertEquals(e.text("name") to e.text("kind"), c.name to c.kind?.word)
        val flow = flowOf(c, c.years.lastOrNull())
        val wanted = e.getValue("flow")
        if (wanted is JsonNull) return@forEach assertNull(flow, c.symbol)
        val nodes = wanted.jsonObject.list("nodes").map { it.jsonArray }
        assertEquals(nodes.map { n -> listOf(n[0], n[1], n[3], n[4]).map { it.jsonPrimitive.content } }, flow!!.nodes.map { listOf(it.id, it.label, it.kind.name.lowercase(), it.column.toString()) }, c.symbol)
        nodes.zip(flow.nodes).forEach { (a, b) -> assertClose(a[2].jsonPrimitive.double, b.value, "${c.symbol} ${b.id}") }
        val links = wanted.jsonObject.list("links").map { it.jsonArray }
        assertEquals(links.map { it.texts().take(2) }, flow.links.map { listOf(it.first, it.second) }, c.symbol)
        links.zip(flow.links).forEach { (a, b) -> assertClose(a[2].jsonPrimitive.double, b.third, "${c.symbol} ${b.first} to ${b.second}") }
    }

    @Test
    fun theQuestionsAndAnswersAreTheDesktops() = cases.forEach { case ->
        val c = load(case)
        val wanted = case.getValue("expected").jsonObject.list("questions").map { it.jsonObject }
        val found = questions(c, today)
        assertEquals(wanted.map { it.text("id") }, found.map { it.id }, c.symbol)
        wanted.zip(found).forEach { (w, q) ->
            val at = "${c.symbol} ${q.id}"
            assertEquals(listOf("group", "question", "answer", "text").map { w.text(it) }, listOf(q.group, q.question, q.answer, q.text), at)
            assertEquals(w.list("details").map { it.jsonArray.texts() }, q.details.map { listOf(it.first, it.second) }, at)
            assertEquals(w.getValue("trend").jsonPrimitive.int, q.trend, at)
        }
    }

    @Test
    fun theChartsAndHistoriesAreTheDesktops() = cases.forEach { case ->
        val c = load(case)
        val wanted = case.getValue("expected").jsonObject.list("questions").map { it.jsonObject }
        wanted.zip(questions(c, today)).forEach { (w, q) ->
            val at = "${c.symbol} ${q.id}"
            val chart = w.getValue("chart")
            if (chart is JsonNull) assertNull(q.chart, at)
            else chart.jsonObject.let { e ->
                assertEquals(e.text("kind"), q.chart?.kind?.name?.lowercase(), at)
                assertEquals(e.list("labels").texts() to e.list("texts").texts(), q.chart!!.labels to q.chart.texts, at)
                assertEquals(e.getValue("stress").jsonPrimitive.boolean, q.chart.stress, at)
                assertEquals(e.list("values").size, q.chart.values.size, at)
                e.list("values").zip(q.chart.values).forEach { (a, b) -> assertClose(a.jsonPrimitive.double, b, at) }
            }
            assertEquals(
                w.list("history").map { it.jsonObject }.map { h -> listOf("name", "unit", "text", "weekly", "count", "last").map { h.text(it) } },
                q.history.map { h -> listOf(h.name, h.unit.name, h.text, h.weekly.toString(), h.points.size.toString(), h.say(h.points.last().second)) }, at,
            )
        }
    }

    @Test
    fun anAxisHasRoundValuesAroundTheLine() = golden.list("marks").map { it.jsonArray }.forEach { (lo, hi, marks) ->
        val found = roundMarks(lo.jsonPrimitive.double, hi.jsonPrimitive.double)
        assertEquals(marks.jsonArray.size, found.size)
        marks.jsonArray.zip(found).forEach { (a, b) -> assertClose(a.jsonPrimitive.double, b, "mark") }
    }

    @Test
    fun ofANoteOnlyWhatIsKnownIsShownButACompanyKeepsItsSixQuestions() {
        assertTrue(shownQuestions(company("NOTE.DE"), today).none { it.answer == "Not known" })
        assertEquals(6, shownQuestions(company("BANK.L"), today).size)
        assertTrue(shownQuestions(company("BANK.L"), today).any { it.answer.startsWith("Not") })
    }

    @Test
    fun everyBarOfTheStaircaseLiesInTheOneItComesFrom() {
        val flow = flowOf(company("EX.DE"), company("EX.DE").years.last())!!
        val rows = stairs(flow, costsFirst = true)
        assertEquals(flow.nodes.map { it.id }.toSet(), rows.map { it.node.id }.toSet())
        assertEquals(listOf("sales", "cost", "after", "selling", "research", "operating"), rows.take(6).map { it.node.id })
        val at = rows.associateBy { it.node.id }
        for ((from, to, _) in flow.links) {
            val outer = at.getValue(from)
            val inner = at.getValue(to)
            assertTrue(inner.start >= outer.start - 1 && inner.start + inner.node.value <= outer.start + outer.node.value + 1, "$to in $from")
        }
    }

    @Test
    fun aLossRunsPastTheSalesItDidNotCover() {
        val rows = stairs(flowOf(company("LOSS"), company("LOSS").years.last())!!, costsFirst = true)
        val loss = rows.first { it.node.id == "loss" }
        assertEquals(rows[0].node.value, loss.start) // begins where the sales end
        assertEquals(loss.start + loss.node.value, rows.maxOf { it.start + it.node.value }, 1.0)
    }

    @Test
    fun aFundGoesFromTheLargestPartToTheSmallest() {
        val rows = stairs(fundFlow(company("FUND"))!!, costsFirst = false)
        assertEquals(listOf("fund", "stockPosition", "technology", "energy", "stockPosition-rest", "cashPosition"), rows.map { it.node.id })
    }

    @Test
    fun aStretchOfTheHistory() {
        val weeks = List(300) { Day(2021, 1, 4).plusDays(7 * it) to it.toDouble() }
        assertEquals(listOf(53, 262, 300), listOf(1, 5, 0).map { span(weeks, it).size })
    }

    @Test
    fun symbolsWithAPageAndWithout() {
        listOf("SAP.DE", "SPY", "BTC/USDT", "BRK-B").forEach { assertTrue(companySupported(it), it) }
        listOf("", "KO:PEP", "^GSPC", "GC=F", "EURUSD=X", "BTC/USDT:ETH/USDT").forEach { assertFalse(companySupported(it), it) }
    }

    @Test
    fun aCheapCoinKeepsTheFiguresOfItsPrice() {
        assertEquals("$0.000003950", perShare(0.00000395, "USD", priceDigits(0.00000395)))
        assertEquals("$1.50", perShare(1.5, "USD", priceDigits(1.5)))
    }
}
