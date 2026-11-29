// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.news

import io.github.damarxrider.tradebot.indicators.list
import io.github.damarxrider.tradebot.indicators.obj
import io.github.damarxrider.tradebot.indicators.parseJson
import io.github.damarxrider.tradebot.indicators.readTestResource
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Headline scores against the desktop's `tradebot.sentiment` (resources/news/sentiment.json). */
class SentimentTest {
    private val golden = parseJson(readTestResource("news/sentiment.json")).obj()

    @Test
    fun headlinesScoreAsOnTheDesktop() {
        for (row in golden.getValue("texts").list()) {
            val (text, score) = row.list()
            assertTrue(abs(score as Double - Sentiment.scoreText(text as String)) < 1e-12, "\"$text\": expected $score, got ${Sentiment.scoreText(text)}")
        }
    }

    @Test
    fun aSummaryAddsAQuarter() {
        for (row in golden.getValue("items").list()) {
            val (title, summary, score) = row.list()
            assertTrue(abs(score as Double - Sentiment.scoreItem(title as String, summary as String)) < 1e-12, "$title / $summary")
        }
    }

    @Test
    fun labelsAndArrowsPairTheToneWithAShape() {
        assertEquals("positive" to "▲", Sentiment.label(0.2) to Sentiment.arrow(0.2))
        assertEquals("negative" to "▼", Sentiment.label(-0.2) to Sentiment.arrow(-0.2))
        assertEquals("neutral" to "–", Sentiment.label(0.15) to Sentiment.arrow(0.15))
    }

    @Test
    fun hourlyMeansGroupByTheHourStart() {
        val h = 3_600_000L
        assertEquals(listOf(0L to 0.5, h to -1.0), Sentiment.hourly(listOf(h + 5 to -1.0, 10L to 0.0, h - 1 to 1.0)))
    }
}
