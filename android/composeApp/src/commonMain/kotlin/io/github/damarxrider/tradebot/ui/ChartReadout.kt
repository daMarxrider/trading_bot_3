// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import io.github.damarxrider.tradebot.theme.solid
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.theme.TradebotColors
import kotlin.math.roundToInt

/**
 * The index of the point or bar under a finger or mouse on a chart of [count] items (#300): a press or drag picks it
 * and it stays after the finger lifts, so the value can be read; a quick tap (shorter than a long-press, without
 * moving) hides it again. A mouse shows it while hovering. Touches aren't
 * consumed, so a chart inside a scrolling page still scrolls it. With [slots] the width is split into [count] equal
 * bars; otherwise the items are points from x = 0 to [plotWidth] (the width left of a value-label column).
 */
fun Modifier.chartReadout(
    count: Int,
    slots: Boolean,
    plotWidth: (Float) -> Float = { it },
    onIndex: (Int?) -> Unit,
): Modifier = if (count <= 0) this else pointerInput(count, slots) {
    fun index(x: Float): Int {
        val w = plotWidth(size.width.toFloat()).coerceAtLeast(1f)
        val i = if (slots) (x / w * count).toInt() else if (count == 1) 0 else (x / w * (count - 1)).roundToInt()
        return i.coerceIn(0, count - 1)
    }
    awaitPointerEventScope {
        var downAt = 0L
        var downPos = Offset.Zero
        var moved = false
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull() ?: continue
            val mouse = change.type == PointerType.Mouse
            when (event.type) {
                PointerEventType.Press -> {
                    downAt = change.uptimeMillis
                    downPos = change.position
                    moved = false
                    onIndex(index(change.position.x))
                }
                PointerEventType.Move -> {
                    if (change.pressed && (change.position - downPos).getDistance() > viewConfiguration.touchSlop) moved = true
                    if (change.pressed || mouse) onIndex(index(change.position.x))
                }
                // a quick tap without moving clears the readout; holding or dragging keeps it
                PointerEventType.Release ->
                    if (!moved && change.uptimeMillis - downAt < viewConfiguration.longPressTimeoutMillis) onIndex(null)
                PointerEventType.Exit -> if (mouse) onIndex(null)
                else -> Unit
            }
        }
    }
}

/**
 * The readout at [x]: a dashed marker down the chart and a box with [lines] (text, and a colour dot when the colour is
 * set) beside it, flipped to the left near the right edge.
 */
fun DrawScope.drawReadout(x: Float, lines: List<Pair<String, Color?>>, measurer: TextMeasurer, style: TextStyle, colors: TradebotColors) {
    if (lines.isEmpty()) return
    drawLine(colors.muted, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f)))
    val texts = lines.map { (t, _) -> measurer.measure(t, style.copy(color = colors.text)) }
    val dot = 8.dp.toPx()
    val gap = 6.dp.toPx()
    val pad = 6.dp.toPx()
    val dotted = lines.any { it.second != null }
    val boxW = texts.maxOf { it.size.width } + 2 * pad + if (dotted) dot + gap else 0f
    val boxH = texts.sumOf { it.size.height } + 2 * pad
    val left = if (x + 8.dp.toPx() + boxW <= size.width) x + 8.dp.toPx() else (x - 8.dp.toPx() - boxW).coerceAtLeast(0f)
    val radius = CornerRadius(6.dp.toPx())
    drawRoundRect(colors.solid(colors.surfaceTop), Offset(left, 0f), Size(boxW, boxH), radius)
    drawRoundRect(colors.outline, Offset(left, 0f), Size(boxW, boxH), radius, style = Stroke(1.dp.toPx()))
    var y = pad
    texts.forEachIndexed { i, t ->
        var tx = left + pad
        lines[i].second?.let { c -> drawCircle(c, dot / 2, Offset(tx + dot / 2, y + t.size.height / 2f)) }
        if (dotted) tx += dot + gap
        drawText(t, topLeft = Offset(tx, y))
        y += t.size.height
    }
}
