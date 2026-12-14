// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import io.github.damarxrider.tradebot.theme.solid
import io.github.damarxrider.tradebot.theme.solidSurface
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.theme.TradebotColors
import io.github.damarxrider.tradebot.ui.formatFixed
import io.github.damarxrider.tradebot.ui.formatPriceCompact

/** "#rrggbb" as a colour; [fallback] for anything else. */
fun parseHex(hex: String, fallback: Color): Color {
    val h = hex.removePrefix("#")
    if (h.length != 6) return fallback
    val v = h.toLongOrNull(16) ?: return fallback
    return Color(0xFF000000 or v)
}

/** A colour as "#rrggbb". */
fun Color.toHex(): String {
    fun c(f: Float) = (f * 255 + 0.5f).toInt().coerceIn(0, 255).toString(16).padStart(2, '0')
    return "#" + c(red) + c(green) + c(blue)
}

/** The note box: text with 4 dp padding, its bottom-left at the note's point. */
fun noteBoxSize(note: Drawing.Note, measurer: TextMeasurer, style: TextStyle, pad: Float): Offset {
    val m = measurer.measure(note.text, style)
    return Offset(m.size.width + 2 * pad, m.size.height + 2 * pad)
}

/**
 * Draws [items] (and the [draft] being made) over the price pane between [top] and [bottom], [plotW] wide: lines
 * 2 dp, Fibonacci levels and the measure's legs dashed, a level's price as a tag on the axis, handles on the
 * [selected] drawing.
 */
internal fun DrawScope.drawDrawings(
    items: List<Drawing>,
    draft: Drawing?,
    selected: Int?,
    proj: Projection,
    plotW: Float,
    top: Float,
    bottom: Float,
    colors: TradebotColors,
    measurer: TextMeasurer,
    labelStyle: TextStyle,
    tagStyle: TextStyle,
) {
    val stroke = 2.dp.toPx()
    val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))
    val pad = 4.dp.toPx()
    val all = items.withIndex().map { it.value to (it.index == selected) } + listOfNotNull(draft?.let { it to true })
    clipRect(0f, top, plotW, bottom) {
        for ((d, isSelected) in all) {
            val color = parseHex(d.color, colors.accent)
            val label = labelStyle.copy(color = color)
            when (d) {
                is Drawing.Trend -> drawLine(color, proj.toPx(d.a), proj.toPx(d.b), stroke)
                is Drawing.Level -> {
                    val y = proj.priceY(d.price)
                    drawLine(color, Offset(0f, y), Offset(plotW, y), stroke)
                }
                is Drawing.TimeLine -> {
                    val x = proj.timeX(d.time)
                    drawLine(color, Offset(x, top), Offset(x, bottom), stroke)
                }
                is Drawing.Zone -> {
                    val a = proj.toPx(d.a)
                    val b = proj.toPx(d.b)
                    val tl = Offset(minOf(a.x, b.x), minOf(a.y, b.y))
                    val size = Size(kotlin.math.abs(a.x - b.x), kotlin.math.abs(a.y - b.y))
                    drawRect(color.copy(alpha = 0.12f), tl, size)
                    drawRect(color, tl, size, style = Stroke(stroke))
                }
                is Drawing.Fib -> {
                    val a = proj.toPx(d.a)
                    val b = proj.toPx(d.b)
                    val x0 = minOf(a.x, b.x)
                    val x1 = maxOf(a.x, b.x)
                    drawLine(color, a, b, stroke)
                    for ((r, price) in d.levels) {
                        val y = proj.priceY(price)
                        drawLine(color, Offset(x0, y), Offset(x1, y), 1.dp.toPx(), pathEffect = dash)
                        val text = measurer.measure("${formatRatio(r)}  ${formatPriceCompact(price)}", label)
                        // right of the levels, or inside them when that would run past the price axis
                        val outside = x1 + pad + text.size.width <= plotW
                        val left = if (outside) x1 + pad else maxOf(x0, x1 - pad - text.size.width)
                        drawText(text, topLeft = Offset(left, if (outside) y - text.size.height / 2f else y - text.size.height - 1.dp.toPx()))
                    }
                }
                is Drawing.Measure -> {
                    val a = proj.toPx(d.a)
                    val b = proj.toPx(d.b)
                    val corner = Offset(b.x, a.y)
                    drawLine(color, a, corner, 1.dp.toPx(), pathEffect = dash)
                    drawLine(color, corner, b, 1.dp.toPx(), pathEffect = dash)
                    drawLine(color, a, b, stroke)
                    val text = measurer.measure(measureLabel(d, ::formatPriceCompact), label)
                    val left = (b.x + pad).coerceAtMost(plotW - text.size.width - pad).coerceAtLeast(0f)
                    val boxTop = if (b.y < a.y) b.y - text.size.height - pad else b.y + pad
                    drawRoundRect(colors.solid(colors.surfaceTop).copy(alpha = 0.92f), Offset(left - pad, boxTop - pad / 2), Size(text.size.width + 2 * pad, text.size.height + pad), CornerRadius(4.dp.toPx()))
                    drawText(text, topLeft = Offset(left, boxTop))
                }
                is Drawing.Note -> {
                    val at = proj.toPx(d.at)
                    val text = measurer.measure(d.text, label)
                    val size = Size(text.size.width + 2 * pad, text.size.height + 2 * pad)
                    val tl = Offset(at.x, at.y - size.height)
                    drawRoundRect(colors.solid(colors.surfaceTop).copy(alpha = 0.88f), tl, size, CornerRadius(4.dp.toPx()))
                    drawRoundRect(color, tl, size, CornerRadius(4.dp.toPx()), style = Stroke(1.dp.toPx()))
                    drawText(text, topLeft = Offset(at.x + pad, at.y - size.height + pad))
                }
            }
            if (isSelected) {
                for (i in d.handles.indices) {
                    val p = proj.handle(d, i)
                    drawCircle(colors.solidSurface, 7.dp.toPx(), p)
                    drawCircle(color, 7.dp.toPx(), p, style = Stroke(2.dp.toPx()))
                }
            }
        }
    }
    // a level's price on the axis, like the last-price tag
    for ((d, _) in all) {
        if (d !is Drawing.Level) continue
        val y = proj.priceY(d.price)
        if (y < top || y > bottom) continue
        val color = parseHex(d.color, colors.accent)
        val text = measurer.measure(formatPriceCompact(d.price), tagStyle)
        val w = maxOf(size.width - plotW - 2.dp.toPx(), text.size.width + 10.dp.toPx())
        val h = 18.dp.toPx()
        drawRoundRect(color, Offset(size.width - w, y - h / 2), Size(w, h), CornerRadius(3.dp.toPx()))
        drawText(text, topLeft = Offset(size.width - w + 5.dp.toPx(), y - text.size.height / 2f))
    }
}

/**
 * Where handle [i] of [d] is drawn. A level has no time and a time line no price on desktop, so theirs sit in the
 * middle of the plot when unknown or off screen.
 */
internal fun handlePx(
    d: Drawing,
    @Suppress("UNUSED_PARAMETER") i: Int,
    h: DPoint,
    toPx: (DPoint) -> Offset,
    timeX: (Long) -> Float,
    priceY: (Double) -> Float,
    plotW: Float,
    top: Float,
    bottom: Float,
): Offset = when (d) {
    is Drawing.Level -> Offset(timeX(h.time).takeIf { it in 0f..plotW } ?: (plotW / 2), priceY(d.price))
    is Drawing.TimeLine -> Offset(timeX(d.time), priceY(h.price).takeIf { it in top..bottom } ?: ((top + bottom) / 2))
    else -> toPx(h)
}

private fun formatRatio(r: Double): String = formatFixed(r, 3).trimEnd('0').trimEnd('.').ifEmpty { "0" }
