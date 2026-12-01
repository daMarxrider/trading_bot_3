// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import kotlin.math.abs
import kotlin.math.pow

/**
 * Lines over the same candles (NaN = gap), dashed horizontal [bands], and the range's bounds as labels on the right.
 * [fixed] pins the value range (the chance chart is always 0–100).
 */
@Composable
fun LineChart(
    series: List<Pair<DoubleArray, Color>>,
    modifier: Modifier,
    bands: List<Pair<Double, Color>> = emptyList(),
    fixed: Pair<Double, Double>? = null,
    description: String,
    labelWidth: Dp = 44.dp,
    /** Indices into [series] drawn dashed (a baseline next to the main line). */
    dashed: Set<Int> = emptySet(),
    /**
     * A logarithmic value axis (desktop Backtest and Evolve: Log, #76): equal ratios take equal heights. Only when every
     * value is above 0; otherwise the axis stays linear.
     */
    log: Boolean = false,
) {
    val colors = LocalTradebotColors.current
    val measurer = rememberTextMeasurer()
    val labelStyle = LocalTradebotType.current.label.copy(color = colors.muted)
    Canvas(modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { contentDescription = description }) {
        val raw = series.flatMap { (s, _) -> s.filter { it.isFinite() } } + bands.map { it.first }
        if (raw.isEmpty()) return@Canvas
        val logScale = log && fixed == null && raw.all { it > 0 }
        fun t(v: Double) = if (logScale) kotlin.math.log10(v) else v
        val values = raw.map { t(it) }
        var (lo, hi) = fixed ?: (values.min() to values.max())
        if (hi - lo < 1e-12) { lo -= 1; hi += 1 }
        val pad = if (fixed == null) (hi - lo) * 0.06 else 0.0
        // padding never pushes a range of positive values below zero (equity can't be negative)
        lo = if (!logScale && lo >= 0 && lo - pad < 0) 0.0 else lo - pad
        hi += pad
        val w = size.width - labelWidth.toPx()
        val h = size.height
        fun y(v: Double) = (h * (1 - (t(v) - lo) / (hi - lo))).toFloat()
        drawLine(colors.grid, Offset(0f, 0f), Offset(w, 0f))
        drawLine(colors.grid, Offset(0f, h), Offset(w, h))
        val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))
        bands.forEach { (v, c) -> drawLine(c.copy(alpha = 0.8f), Offset(0f, y(v)), Offset(w, y(v)), strokeWidth = 1.5f, pathEffect = dash) }
        series.forEachIndexed { index, (s, c) ->
            if (s.isEmpty()) return@forEachIndexed
            val step = if (s.size > 1) w / (s.size - 1) else 0f
            val path = Path()
            var pen = false
            s.forEachIndexed { i, v ->
                if (!v.isFinite()) {
                    pen = false
                    return@forEachIndexed
                }
                val p = Offset(i * step, y(v))
                if (pen) path.lineTo(p.x, p.y) else path.moveTo(p.x, p.y)
                pen = true
            }
            drawPath(
                path, c,
                style = Stroke(width = 2.dp.toPx(), pathEffect = if (index in dashed) PathEffect.dashPathEffect(floatArrayOf(10f, 8f)) else null),
            )
        }
        fun label(v: Double, top: Boolean) {
            val text = measurer.measure(formatAxis(if (logScale) 10.0.pow(v) else v), labelStyle as TextStyle)
            val ty = if (top) 0f else h - text.size.height
            drawText(text, topLeft = Offset(w + 6.dp.toPx(), ty))
        }
        label(hi, true)
        label(lo, false)
    }
}

private fun formatAxis(v: Double): String = when {
    abs(v) >= 1000 -> formatFixed(v, 0)
    abs(v) >= 10 -> formatFixed(v, 0)
    else -> formatFixed(v, 1)
}
