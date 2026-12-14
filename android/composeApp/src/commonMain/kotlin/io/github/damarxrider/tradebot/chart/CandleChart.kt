// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import io.github.damarxrider.tradebot.theme.solid
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.damarxrider.tradebot.TimeStyle
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.platform.LocalViewConfiguration
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.studies.ChartLabel
import io.github.damarxrider.tradebot.studies.ZoneBand
import io.github.damarxrider.tradebot.studies.ShadeRun
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.theme.TradebotColors
import io.github.damarxrider.tradebot.ui.formatFixed
import io.github.damarxrider.tradebot.ui.formatPriceCompact
import io.github.damarxrider.tradebot.ui.formatChange
import io.github.damarxrider.tradebot.ui.niceStep
import io.github.damarxrider.tradebot.ui.niceTicks
import io.github.damarxrider.tradebot.ui.stepDecimals
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max

/**
 * A line drawn over the candles: the hook for the indicator library. `values[i]` belongs to `candles[i]`; NaN leaves
 * a gap (e.g. the first 9 bars of an SMA 10). Overlays widen the price scale like candles do and get a legend entry.
 */
class OverlaySeries(val name: String, val color: Color, val values: DoubleArray, val width: Dp = 1.4.dp, val dash: String? = null)

/**
 * What the price pane draws: [Candles], a [Line] of the closes, or [Percent] lines (Compare: every symbol as percent
 * change, the first line is the charted symbol). Overlays are drawn over candles and lines only.
 */
sealed interface PriceStyle {
    data object Candles : PriceStyle
    data object Line : PriceStyle
    class Percent(val lines: List<OverlaySeries>) : PriceStyle
}

private val AXIS_WIDTH = 56.dp
private val TICK_SPACING = 40.dp
private val TIME_AXIS_HEIGHT = 16.dp
private const val VOLUME_SHARE = 0.16f
private const val PRICE_PADDING = 0.06
private val PANE_GAP = 6.dp

/**
 * Candlestick chart with volume, price axis, time labels and last-price tag (mockup "chart" A). Pinch zooms around
 * the fingers, a drag pans, a long-press shows a crosshair and reports the candle under it through [onCrosshair]
 * (null when released). Gestures and the viewport live in snapshot state read only while drawing, so panning
 * redraws without recomposing. [resetKey] (symbol + timeframe) jumps back to the newest candles when it changes, or to
 * [focusTime] when that is set.
 */
@Composable
fun CandleChart(
    candles: List<Candle>,
    timeframe: Timeframe,
    resetKey: Any,
    onCrosshair: (Int?) -> Unit,
    modifier: Modifier = Modifier,
    overlays: List<OverlaySeries> = emptyList(),
    panes: List<ChartPane> = emptyList(),
    paneShare: Float = 0.22f,
    style: PriceStyle = PriceStyle.Candles,
    log: Boolean = false,
    autoFit: Boolean = true,
    onManualScale: () -> Unit = {},
    drawings: DrawingsState? = null,
    markers: List<ChartMarker> = emptyList(),
    labels: List<ChartLabel> = emptyList(),
    zones: List<ZoneBand> = emptyList(),
    shades: List<ShadeRun> = emptyList(),
    focusTime: Long? = null,
    /** Volume bars along the bottom of the price pane (the chart's Volume setting). */
    volume: Boolean = true,
) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val density = LocalDensity.current
    val limits = with(density) { ChartViewport.Limits(2.dp.toPx(), 40.dp.toPx()) }
    val startWidth = with(density) { 7.dp.toPx() }
    val axisPx = with(density) { AXIS_WIDTH.toPx() }

    var viewport by remember(resetKey) { mutableStateOf<ChartViewport?>(null) }
    var shownCount by remember(resetKey) { mutableIntStateOf(0) }
    var cross by remember(resetKey) { mutableStateOf<Offset?>(null) }
    val data by rememberUpdatedState(candles)
    val report by rememberUpdatedState(onCrosshair)
    val fitting by rememberUpdatedState(autoFit)
    val manualScale by rememberUpdatedState(onManualScale)
    // the price range the user set by dragging (auto-fit off); starts from the last auto-fitted one
    var manual by remember(resetKey, log, style::class) { mutableStateOf<PriceScale?>(null) }
    val drawn = remember { arrayOfNulls<PriceScale>(1) } // the scale of the last frame, not state: read by gestures only
    val axis = remember(candles, timeframe) { TimeAxis.of(candles, timeframe.millis) }
    val touchRadius = with(density) { 24.dp.toPx() } // the desktop's finger snap radius
    val viewConfig = LocalViewConfiguration.current
    LaunchedEffect(autoFit) { if (autoFit) manual = null }

    LaunchedEffect(resetKey, candles.size) {
        viewport = viewport?.follow(shownCount, candles.size) ?: when {
            candles.isEmpty() -> null
            // open at [focusTime]: that candle about a third from the right edge
            focusTime != null -> ChartViewport(startWidth, minOf(candles.size + 2f, candles.indexOfLast { it.time <= focusTime }.coerceAtLeast(0) + 20f))
            else -> ChartViewport.latest(candles.size, startWidth)
        }
        shownCount = candles.size
    }

    val measurer = rememberTextMeasurer(cacheSize = 96)
    val axisStyle = TextStyle(fontFamily = type.sans, fontSize = 10.sp, color = colors.muted, fontFeatureSettings = "tnum")
    val tagStyle = axisStyle.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, color = colors.bg)
    val crossStyle = axisStyle.copy(color = colors.text)
    val noteStyle = axisStyle.copy(fontSize = 12.sp)
    val notePad = with(density) { 4.dp.toPx() }
    val noteSize: (Drawing.Note) -> Offset = { n -> noteBoxSize(n, measurer, noteStyle, notePad) }

    /** The projection of the last frame, for gestures; null before the first frame. */
    fun projection(width: Float): Projection? {
        val vp = viewport ?: return null
        val scale = drawn[0] ?: return null
        return chartProjection(vp, scale, axis, width - axisPx)
    }

    Canvas(
        modifier
            .semantics { contentDescription = "Candle chart. Pinch to zoom, drag to pan, long-press for values." }
            .pointerInput(resetKey) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    if (cross != null) return@detectTransformGestures // the crosshair owns the finger
                    val vp = viewport ?: return@detectTransformGestures
                    val plotW = size.width - axisPx
                    viewport = vp.zoomBy(zoom, centroid.x, plotW, data.size, limits).panBy(pan.x, plotW, data.size, limits)
                    if (!fitting) (manual ?: drawn[0])?.let { manual = it.panned(pan.y) }
                }
            }
            .pointerInput(resetKey, drawings) {
                // drawings: with a tool a drag (or tap) draws; without, a tap selects and a drag on a handle moves it
                val d = drawings ?: return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val plotW = size.width - axisPx
                    if (down.position.x >= plotW) return@awaitEachGesture
                    val proj = projection(size.width.toFloat()) ?: return@awaitEachGesture
                    fun point(at: Offset): DPoint {
                        val raw = proj.toPoint(at)
                        if (!d.magnet) return raw
                        val vp = viewport ?: return raw
                        val hit = snapToCandle(
                            at, data, { x -> vp.candleAt(x, plotW, data.size) }, { i -> vp.xOf(i + 0.5f, plotW) },
                            proj.priceY, touchRadius,
                        ) ?: return raw
                        return DPoint(data[hit.first].time, hit.second)
                    }
                    if (d.claims(down.position, proj, touchRadius)) {
                        down.consume()
                        d.press(down.position, point(down.position), proj, touchRadius)
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.changes.size > 1) { // a second finger: zoom instead
                                d.cancel()
                                break
                            }
                            val change = event.changes.first()
                            if (!change.pressed) {
                                d.release(proj, touchRadius)
                                break
                            }
                            if (change.positionChange() != Offset.Zero) {
                                change.consume()
                                d.drag(point(change.position))
                            }
                        }
                    } else {
                        val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                        val moved = (up.position - down.position).getDistance() > viewConfig.touchSlop
                        if (!moved && up.uptimeMillis - down.uptimeMillis < viewConfig.longPressTimeoutMillis) {
                            d.tap(up.position, proj, touchRadius, noteSize)
                        }
                    }
                }
            }
            .pointerInput(resetKey) {
                // a vertical drag on the price axis stretches the price range (and turns auto-fit off), as on desktop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (down.position.x < size.width - axisPx) return@awaitEachGesture
                    var scale = manual ?: drawn[0] ?: return@awaitEachGesture
                    var pointer = down.id
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == pointer } ?: break
                        if (!change.pressed) break
                        val dy = change.positionChange().y
                        if (dy != 0f) {
                            change.consume()
                            if (fitting) manualScale()
                            scale = scale.zoomed(exp(-dy / 200f)) // up stretches, down compresses, as on TradingView
                            manual = scale
                        }
                        pointer = change.id
                    }
                }
            }
            .pointerInput(resetKey) {
                fun update(at: Offset) {
                    cross = at
                    val vp = viewport ?: return
                    if (data.isNotEmpty()) report(vp.candleAt(at.x, size.width - axisPx, data.size))
                }
                detectDragGesturesAfterLongPress(
                    onDragStart = { update(it) },
                    onDrag = { change, _ -> change.consume(); update(change.position) },
                    onDragEnd = { cross = null; report(null) },
                    onDragCancel = { cross = null; report(null) },
                )
            },
    ) {
        val vp = viewport ?: return@Canvas
        if (candles.isEmpty()) return@Canvas
        drawn[0] = drawChart(
            candles, timeframe, vp, overlays, panes, paneShare, cross, colors, measurer, axisStyle, tagStyle, crossStyle,
            style, log, if (autoFit) null else manual, markers, labels, zones, shades, volume,
        )
        val scale = drawn[0]
        if (drawings != null && scale != null && style !is PriceStyle.Percent) {
            val proj = chartProjection(vp, scale, axis, size.width - axisPx)
            drawDrawings(
                drawings.items, drawings.draft, drawings.selected, proj, size.width - axisPx, scale.top, scale.bottom,
                colors, measurer, noteStyle, tagStyle,
            )
        }
    }
}

private fun DrawScope.drawChart(
    candles: List<Candle>,
    timeframe: Timeframe,
    vp: ChartViewport,
    overlays: List<OverlaySeries>,
    panes: List<ChartPane>,
    paneShare: Float,
    cross: Offset?,
    colors: TradebotColors,
    measurer: TextMeasurer,
    axisStyle: TextStyle,
    tagStyle: TextStyle,
    crossStyle: TextStyle,
    style: PriceStyle,
    log: Boolean,
    manual: PriceScale?,
    markers: List<ChartMarker>,
    labels: List<ChartLabel>,
    zones: List<ZoneBand>,
    shades: List<ShadeRun>,
    volume: Boolean,
): PriceScale? {
    val plotW = size.width - AXIS_WIDTH.toPx()
    val timeAxis = size.height - TIME_AXIS_HEIGHT.toPx()
    val layout = paneLayout(timeAxis, panes.size, PANE_GAP.toPx(), paneShare)
    val bottom = layout[0].bottom
    // Renko bricks and ratios have no volume: the price gets that room
    val volumeH = if (volume && candles.any { it.volume > 0 }) bottom * VOLUME_SHARE else 0f
    val top = 8.dp.toPx()
    val priceBottom = bottom - volumeH - 4.dp.toPx()
    if (plotW <= 0f || priceBottom <= top) return null
    val n = candles.size
    val range = vp.visible(plotW, n)
    val percent = style as? PriceStyle.Percent
    val shownOverlays = if (percent != null) emptyList() else overlays
    val fitted = when {
        manual != null -> null
        percent != null -> seriesRange(percent.lines.map { it.values }, range)
        style == PriceStyle.Line -> priceRange({ candles[it].close }, { candles[it].close }, range, shownOverlays.map { it.values })
        else -> priceRange({ candles[it].low }, { candles[it].high }, range, shownOverlays.map { it.values })
    }
    val scale = manual?.between(top, priceBottom)
        ?: fitted?.let { (lo, hi) -> PriceScale.of(lo, hi, log && percent == null, top, priceBottom, PRICE_PADDING) }
        ?: return null
    val y = scale::y
    val labelX = plotW + 6.dp.toPx()

    // grid and price labels
    val ticks = scale.ticks(TICK_SPACING.toPx())
    val label = tickLabeller(ticks, scale.log, percent != null)
    for (v in ticks) {
        val gy = y(v)
        if (gy.isNaN() || gy < top - 1 || gy > priceBottom + 1) continue
        drawLine(colors.grid, Offset(0f, gy), Offset(plotW, gy), 1f)
        val text = measurer.measure(label(v), axisStyle)
        drawText(text, topLeft = Offset(labelX, gy - text.size.height / 2f))
    }

    val cw = vp.candleWidth
    val body = max(1f, cw * 0.68f)
    clipRect(0f, 0f, plotW, size.height) {
        var maxVolume = 0.0
        for (i in range) maxVolume = maxOf(maxVolume, candles[i].volume)
        clipRect(0f, top, plotW, priceBottom) {
            for (r in shades) {
                if (r.last < range.first || r.first > range.last) continue
                val x0 = vp.xOf(r.first.toFloat(), plotW)
                drawRect(r.color, Offset(x0, top), Size(vp.xOf(r.last + 1f, plotW) - x0, priceBottom - top))
            }
            if (percent == null) drawZones(zones, range, { i -> vp.xOf(i.toFloat(), plotW) }, y, cw, measurer, axisStyle)
            when {
                percent != null -> drawOverlays(percent.lines, vp, range, plotW, y)
                style == PriceStyle.Line -> drawOverlays(
                    listOf(OverlaySeries("", colors.accent, DoubleArray(n) { candles[it].close }, 2.dp)), vp, range, plotW, y,
                )
                else -> for (i in range) {
                    val c = candles[i]
                    val x = vp.xOf(i + 0.5f, plotW)
                    val color = if (c.close >= c.open) colors.up else colors.down
                    drawLine(color, Offset(x, y(c.high)), Offset(x, y(c.low)), 1.dp.toPx().coerceAtMost(max(1f, cw / 3)))
                    val y1 = y(maxOf(c.open, c.close))
                    val y2 = y(minOf(c.open, c.close))
                    drawRect(color, Offset(x - body / 2, y1), Size(body, max(1f, y2 - y1)))
                }
            }
            drawOverlays(shownOverlays, vp, range, plotW, y)
            if (percent == null) {
                drawLabels(labels, range, { i -> vp.xOf(i + 0.5f, plotW) }, y, colors, measurer, axisStyle)
                drawMarkers(markers, candles, range, { i -> vp.xOf(i + 0.5f, plotW) }, y, colors, measurer, axisStyle.copy(fontWeight = FontWeight.SemiBold))
            }
        }
        if (maxVolume > 0) for (i in range) {
            val c = candles[i]
            val x = vp.xOf(i + 0.5f, plotW)
            val color = if (c.close >= c.open) colors.up else colors.down
            val h = (c.volume / maxVolume * volumeH).toFloat()
            drawRect(color.copy(alpha = 0.3f), Offset(x - body / 2, bottom - h), Size(body, h))
        }
    }

    panes.forEachIndexed { k, pane -> drawPane(pane, layout[k + 1], vp, range, plotW, colors, measurer, axisStyle) }
    drawTimeLabels(candles, timeframe, vp, range, plotW, timeAxis, measurer, axisStyle)

    // last price: dashed line across the plot and a tag on the axis (Compare: the charted symbol's last change)
    val last = candles.last()
    val main = percent?.lines?.firstOrNull()
    val lastValue = main?.values?.lastOrNull { it.isFinite() } ?: last.close
    val lastColor = main?.color ?: if (last.close >= last.open) colors.up else colors.down
    val ly = y(lastValue)
    if (ly in top..priceBottom) {
        drawLine(
            lastColor.copy(alpha = 0.7f), Offset(0f, ly), Offset(plotW, ly), 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 3.dp.toPx())),
        )
        drawTag(if (main != null) formatChange(lastValue, 2).text else formatPriceCompact(lastValue), ly, plotW, lastColor, measurer, tagStyle)
    }

    if (cross != null) {
        val value: (Int) -> Double = { i -> main?.values?.getOrNull(i) ?: candles[i].close }
        drawCrosshair(candles, timeframe, vp, cross, plotW, top, priceBottom, timeAxis, scale, value, main != null, colors, measurer, crossStyle)
    }
    return scale
}

/**
 * Axis labels for [ticks]: percent with a sign in Compare; on the log scale, as many decimals as each round value
 * needs (0.002, 0.5, 20, 60,500); on the linear scale the decimals of the tick step, like before.
 */
private fun tickLabeller(ticks: List<Double>, log: Boolean, percent: Boolean): (Double) -> String {
    val gap = ticks.zipWithNext { a, b -> b - a }.filter { it > 0 }.minOrNull() ?: 1.0
    val stepDigits = stepDecimals(niceStep(gap, 1))
    return when {
        percent -> { v -> formatChange(v, stepDigits).text }
        log -> { v -> formatFixed(v, maxOf(stepDigits, stepDecimals(v))).let { s -> if ('.' in s) s.trimEnd('0').trimEnd('.') else s } }
        else -> { v -> formatFixed(v, stepDigits) }
    }
}

private fun DrawScope.drawOverlays(
    overlays: List<OverlaySeries>,
    vp: ChartViewport,
    range: IntRange,
    plotW: Float,
    y: (Double) -> Float,
) {
    for (o in overlays) {
        val path = Path()
        var open = false
        for (i in range) {
            val v = o.values.getOrNull(i)
            val py = if (v == null || !v.isFinite()) Float.NaN else y(v) // NaN: no value, or none the scale can show
            if (py.isNaN()) {
                open = false
                continue
            }
            val x = vp.xOf(i + 0.5f, plotW)
            if (open) path.lineTo(x, py) else path.moveTo(x, py)
            open = true
        }
        val effect = when (o.dash) {
            "dash" -> PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))
            "dot" -> PathEffect.dashPathEffect(floatArrayOf(o.width.toPx(), 3.dp.toPx()))
            else -> null
        }
        drawPath(path, o.color, style = Stroke(width = o.width.toPx(), pathEffect = effect, cap = if (o.dash == "dot") StrokeCap.Round else StrokeCap.Butt))
    }
}

/**
 * One indicator pane: a hairline on top, its own value scale (three labels on the axis), the reference levels as
 * dashed lines, the lines, and the title in the top-left corner.
 */
private fun DrawScope.drawPane(
    pane: ChartPane,
    bounds: PaneBounds,
    vp: ChartViewport,
    range: IntRange,
    plotW: Float,
    colors: TradebotColors,
    measurer: TextMeasurer,
    axisStyle: TextStyle,
) {
    drawLine(colors.border, Offset(0f, bounds.top - PANE_GAP.toPx() / 2), Offset(size.width, bounds.top - PANE_GAP.toPx() / 2), 1f)
    val inset = 4.dp.toPx()
    val top = bounds.top + inset
    val bottom = bounds.bottom - inset
    if (bottom - top < 8.dp.toPx()) return
    val (lo, hi) = seriesRange(pane.lines.map { it.values }, range, pane.levels) ?: (0.0 to 1.0)
    fun y(v: Double): Float = (top + (hi - v) / (hi - lo) * (bottom - top)).toFloat()
    val labelX = plotW + 6.dp.toPx()
    val decimals = stepDecimals(niceStep(hi - lo, 3))
    val dash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))
    val labels = pane.levels.ifEmpty { niceTicks(lo, hi, 3) }
    for (v in labels) {
        val gy = y(v)
        if (gy < top - 1 || gy > bottom + 1) continue
        drawLine(colors.outline.copy(alpha = 0.6f), Offset(0f, gy), Offset(plotW, gy), 1f, pathEffect = if (pane.levels.isEmpty()) null else dash)
        val label = measurer.measure(formatFixed(v, decimals), axisStyle)
        drawText(label, topLeft = Offset(labelX, (gy - label.size.height / 2f).coerceIn(bounds.top, bounds.bottom - label.size.height)))
    }
    clipRect(0f, bounds.top, plotW, bounds.bottom) {
        drawOverlays(pane.lines, vp, range, plotW, ::y)
    }
    val title = measurer.measure(pane.title, axisStyle)
    drawText(title, topLeft = Offset(8.dp.toPx(), bounds.top + 2.dp.toPx()))
}

/** Labels every k-th candle (k from the zoom, ≥ 88 dp apart), on indices divisible by k so they don't jitter. */
private fun DrawScope.drawTimeLabels(
    candles: List<Candle>,
    timeframe: Timeframe,
    vp: ChartViewport,
    range: IntRange,
    plotW: Float,
    bottom: Float,
    measurer: TextMeasurer,
    style: TextStyle,
) {
    val every = ceil(88.dp.toPx() / vp.candleWidth).toInt().coerceAtLeast(1)
    val labelStyle = when {
        timeframe.intraday && every * timeframe.millis < Timeframe.D1.millis -> TimeStyle.Clock
        timeframe.intraday -> TimeStyle.DayClock
        every * timeframe.millis < 200 * Timeframe.D1.millis -> TimeStyle.Day
        else -> TimeStyle.Month
    }
    var i = range.first - range.first % every
    while (i <= range.last) {
        if (i >= range.first) {
            val x = vp.xOf(i + 0.5f, plotW)
            val label = measurer.measure(formatTime(candles[i].time, labelStyle), style)
            val left = x - label.size.width / 2f
            if (left >= 0 && left + label.size.width <= plotW) drawText(label, topLeft = Offset(left, bottom + 2.dp.toPx()))
        }
        i += every
    }
}

private fun DrawScope.drawTag(text: String, y: Float, plotW: Float, color: Color, measurer: TextMeasurer, style: TextStyle) {
    val label = measurer.measure(text, style)
    val w = maxOf(size.width - plotW - 2.dp.toPx(), label.size.width + 10.dp.toPx())
    val h = 18.dp.toPx()
    val left = size.width - w
    drawRoundRect(color, Offset(left, y - h / 2), Size(w, h), CornerRadius(3.dp.toPx()))
    drawText(label, topLeft = Offset(left + 5.dp.toPx(), y - label.size.height / 2f))
}

private fun DrawScope.drawCrosshair(
    candles: List<Candle>,
    timeframe: Timeframe,
    vp: ChartViewport,
    at: Offset,
    plotW: Float,
    top: Float,
    priceBottom: Float,
    bottom: Float,
    scale: PriceScale,
    value: (Int) -> Double,
    percent: Boolean,
    colors: TradebotColors,
    measurer: TextMeasurer,
    style: TextStyle,
) {
    val i = vp.candleAt(at.x, plotW, candles.size)
    val x = vp.xOf(i + 0.5f, plotW)
    val cy = at.y.coerceIn(top, priceBottom)
    val dash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))
    drawLine(colors.muted, Offset(x, 0f), Offset(x, bottom), 1.dp.toPx(), pathEffect = dash)
    drawLine(colors.muted, Offset(0f, cy), Offset(plotW, cy), 1.dp.toPx(), pathEffect = dash)
    val closeY = scale.y(value(i))
    if (closeY in top..priceBottom) drawCircle(colors.text, 3.5.dp.toPx(), Offset(x, closeY))

    // price under the finger on the axis, the candle's time below the plot
    val price = scale.price(cy)
    val text = if (percent) formatChange(price, 2).text else formatPriceCompact(price)
    val priceLabel = measurer.measure(text, style)
    val pad = 4.dp.toPx()
    val boxW = maxOf(size.width - plotW - 2.dp.toPx(), priceLabel.size.width + 2 * pad)
    drawRoundRect(colors.solid(colors.surfaceTop), Offset(size.width - boxW, cy - priceLabel.size.height / 2f - 2), Size(boxW, priceLabel.size.height + 4f), CornerRadius(3.dp.toPx()))
    drawText(priceLabel, topLeft = Offset(size.width - boxW + pad, cy - priceLabel.size.height / 2f))

    val timeLabel = measurer.measure(formatTime(candles[i].time, if (timeframe.intraday) TimeStyle.DayClock else TimeStyle.Date), style)
    val tw = timeLabel.size.width + 2 * pad
    val left = (x - tw / 2).coerceIn(0f, maxOf(0f, plotW - tw))
    drawRoundRect(colors.solid(colors.surfaceTop), Offset(left, bottom), Size(tw, size.height - bottom), CornerRadius(3.dp.toPx()))
    drawText(timeLabel, topLeft = Offset(left + pad, bottom + 1.dp.toPx()))
}

/** Pixels of a drawing point for the frame drawn with [vp] and [scale] ([axis] maps times to candle positions). */
private fun chartProjection(vp: ChartViewport, scale: PriceScale, axis: TimeAxis, plotW: Float): Projection {
    val timeX: (Long) -> Float = { t -> vp.xOf(axis.position(t), plotW) }
    val toPx: (DPoint) -> Offset = { p -> Offset(timeX(p.time), scale.y(p.price)) }
    return Projection(
        toPx = toPx,
        toPoint = { o -> DPoint(axis.time(vp.rightIndex - (plotW - o.x) / vp.candleWidth), scale.price(o.y)) },
        priceY = scale::y,
        timeX = timeX,
        handle = { d, i -> handlePx(d, i, d.handles[i], toPx, timeX, scale::y, plotW, scale.top, scale.bottom) },
    )
}
