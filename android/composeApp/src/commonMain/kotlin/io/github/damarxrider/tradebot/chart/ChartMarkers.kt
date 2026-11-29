// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.CorporateEvent
import io.github.damarxrider.tradebot.data.EconEvent
import io.github.damarxrider.tradebot.data.Economic
import io.github.damarxrider.tradebot.data.FundamentalsParser
import io.github.damarxrider.tradebot.theme.TradebotColors

/**
 * One event mark on candle [index] (desktop #165 / #167): a letter in a circle under the candle for a stock's
 * earnings, split or ex-dividend date ([above] false), in a square above it for an economic release. [details]
 * are every event of that candle, for the readout.
 */
data class ChartMarker(val index: Int, val letter: String, val color: Color, val above: Boolean, val details: List<String>)

/** The candle nearest [time], or null when it lies more than a candle's step outside [candles] (desktop `nearest_bar`). */
fun nearestCandle(candles: List<Candle>, time: Long): Int? {
    if (candles.size < 2) return null
    val step = candles.zipWithNext { a, b -> b.time - a.time }.sorted()[(candles.size - 1) / 2]
    if (time < candles.first().time - step || time > candles.last().time + step) return null
    var lo = 0
    var hi = candles.lastIndex
    while (hi - lo > 1) {
        val mid = (lo + hi) / 2
        if (candles[mid].time <= time) lo = mid else hi = mid
    }
    return if (kotlin.math.abs(candles[hi].time - time) < kotlin.math.abs(time - candles[lo].time)) hi else lo
}

/**
 * The marks for [corporate] and [economic] events on [candles], one per candle and side: the most important kind
 * gives the letter (earnings, split, dividend; rates, CPI, jobs, other), the readout lists them all.
 */
fun chartMarkers(candles: List<Candle>, corporate: List<CorporateEvent>, economic: List<EconEvent>, colors: TradebotColors): List<ChartMarker> {
    val below = corporate.mapNotNull { e -> nearestCandle(candles, e.day.epochDay * 86_400_000L)?.let { it to e } }.groupBy({ it.first }, { it.second })
        .map { (i, events) ->
            val top = events.minBy { FundamentalsParser.KINDS.indexOf(it.kind) }
            val color = when (top.kind) {
                "earnings" -> colors.accent
                "split" -> colors.text
                else -> colors.muted
            }
            ChartMarker(i, FundamentalsParser.LETTERS.getValue(top.kind), color, above = false, details = events.map { it.label })
        }
    val above = economic.mapNotNull { e -> nearestCandle(candles, e.time)?.let { it to e } }.groupBy({ it.first }, { it.second })
        .map { (i, events) ->
            val top = events.minBy { Economic.KINDS.indexOf(it.kind) }
            ChartMarker(i, Economic.LETTERS.getValue(top.kind), if (top.kind == "rates") colors.down else colors.accent, above = true, details = events.map { it.describe() })
        }
    return below + above
}

/** Draws [markers] under the lows / over the highs of their candles; [y] maps a price, [x] a candle's centre. */
internal fun DrawScope.drawMarkers(
    markers: List<ChartMarker>,
    candles: List<Candle>,
    range: IntRange,
    x: (Int) -> Float,
    y: (Double) -> Float,
    colors: TradebotColors,
    measurer: TextMeasurer,
    style: TextStyle,
) {
    val r = 8.dp.toPx()
    val gap = 4.dp.toPx()
    for (m in markers) {
        if (m.index !in range) continue
        val c = candles[m.index]
        val cx = x(m.index)
        val cy = if (m.above) y(c.high) - gap - r else y(c.low) + gap + r
        if (cy.isNaN()) continue
        if (m.above) {
            drawRoundRect(colors.surface, Offset(cx - r, cy - r), Size(2 * r, 2 * r), CornerRadius(2.dp.toPx()))
            drawRoundRect(m.color, Offset(cx - r, cy - r), Size(2 * r, 2 * r), CornerRadius(2.dp.toPx()), style = Stroke(1.6.dp.toPx()))
        } else {
            drawCircle(colors.surface, r, Offset(cx, cy))
            drawCircle(m.color, r, Offset(cx, cy), style = Stroke(1.6.dp.toPx()))
        }
        val text = measurer.measure(m.letter, style.copy(color = m.color))
        drawText(text, topLeft = Offset(cx - text.size.width / 2f, cy - text.size.height / 2f))
    }
}
