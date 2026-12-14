// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import io.github.damarxrider.tradebot.chart.ChartPane
import io.github.damarxrider.tradebot.chart.OverlaySeries
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.indicators.Indicator
import io.github.damarxrider.tradebot.indicators.Ohlc
import io.github.damarxrider.tradebot.theme.TradebotColors

/** Candles as the indicator library takes them: time in Unix seconds. */
fun toOhlc(candles: List<Candle>, extra: Map<String, DoubleArray> = emptyMap()): Ohlc = Ohlc(
    open = DoubleArray(candles.size) { candles[it].open },
    high = DoubleArray(candles.size) { candles[it].high },
    low = DoubleArray(candles.size) { candles[it].low },
    close = DoubleArray(candles.size) { candles[it].close },
    time = DoubleArray(candles.size) { candles[it].time / 1000.0 },
    volume = DoubleArray(candles.size) { candles[it].volume },
    extra = extra,
)

/**
 * A text marker of an indicator (desktop `labels`: candle or chart patterns, Elliott wave numbers) at candle
 * [index] and [price]: [above] the price or below it; [chip] draws it on a filled chip outlined in [color].
 */
data class ChartLabel(val index: Int, val price: Double, val text: String, val color: Color, val above: Boolean, val chip: Boolean)

/**
 * One run of a level drawn as a band (desktop `zones`): candles [first]..[last] at [level], [half] the band's half
 * height in price; [tag] (the letter) sits at the right end of the latest band of its output.
 */
data class ZoneBand(val first: Int, val last: Int, val level: Double, val half: Double, val color: Color, val tag: String?)

/** Candles [first]..[last] shaded behind the price in [color] (desktop `shades`, e.g. the market regime). */
data class ShadeRun(val first: Int, val last: Int, val color: Color)

/** Runs of equal values of [values] that have a colour in [colors] (value → colour). */
fun shadeRuns(values: DoubleArray, colors: Map<Int, Color>): List<ShadeRun> {
    val out = mutableListOf<ShadeRun>()
    var start = -1
    var current: Color? = null
    for (i in 0..values.size) {
        val c = if (i < values.size && !values[i].isNaN()) colors[values[i].toInt()] else null
        if (c != current) {
            if (current != null) out += ShadeRun(start, i - 1, current)
            start = i
            current = c
        }
    }
    return out
}

/** Labels of one side closer than this many candles are thinned out (pattern labels), as on desktop. */
const val LABEL_GAP = 8

/** The labels of [indicator]'s [output] codes, placed and thinned as the desktop's `_draw_labels`. */
fun placeLabels(indicator: Indicator, output: String, out: Map<String, DoubleArray>, close: DoubleArray, colors: TradebotColors): List<ChartLabel> {
    val texts = indicator.labels[output] ?: return emptyList()
    val codes = out.getValue(output)
    val anchor = indicator.labelAnchor?.let { out[it] } ?: close
    val lastOn = mutableMapOf(true to Int.MIN_VALUE / 2, false to Int.MIN_VALUE / 2)
    val labels = mutableListOf<ChartLabel>()
    for (i in codes.indices) {
        val code = codes[i]
        if (code.isNaN()) continue
        // above swing highs (a local maximum of the anchor line), below swing lows
        val neighbours = (maxOf(i - 1, 0)..minOf(i + 1, anchor.lastIndex)).map { anchor[it] }.filter { !it.isNaN() }
        var high = neighbours.isNotEmpty() && anchor[i] >= neighbours.max()
        var color = colors.text
        if (indicator.labelSigns) {
            high = code < 0 || (code >= 10 && high) // bullish patterns sit under the candle, bearish ones over it
            if (i - lastOn.getValue(high) < LABEL_GAP) continue // too close to the previous one on this side
            lastOn[high] = i
            color = if (code < 0) colors.down else if (code < 10) colors.up else colors.muted
        }
        labels += ChartLabel(i, anchor[i], texts[code.toInt()] ?: "?", color, high, indicator.labelSigns)
    }
    return labels
}

/**
 * The runs of [values] as bands (desktop `zone_segments`): NaN ends a run; runs shorter than 4 candles are dropped
 * except the latest, and [latestOnly] keeps only the latest. [relHeight] is the band height relative to the level.
 */
fun zoneBands(values: DoubleArray, relHeight: Double, color: Color, tag: String, latestOnly: Boolean): List<ZoneBand> {
    val runs = mutableListOf<Pair<Int, Int>>()
    var start = -1
    for (i in 0..values.size) {
        val cur = if (i < values.size) values[i] else Double.NaN
        if (start >= 0 && !(cur.isFinite() && cur == values[start])) {
            runs += start to i - 1
            start = -1
        }
        if (start < 0 && cur.isFinite()) start = i
    }
    var kept = runs.filterIndexed { k, (a, b) -> k == runs.lastIndex || b - a + 1 >= 4 }
    if (latestOnly) kept = kept.takeLast(1)
    return kept.mapIndexed { k, (a, b) ->
        ZoneBand(a, b, values[a], values[a] * relHeight / 2, color, if (k == kept.lastIndex) tag else null)
    }
}

/** What the chart draws for its studies; [errors] by study key for studies that couldn't be computed. */
class StudyLayers(
    val overlays: List<OverlaySeries>,
    val panes: List<ChartPane>,
    val errors: Map<Long, String> = emptyMap(),
    val labels: List<ChartLabel> = emptyList(),
    val zones: List<ZoneBand> = emptyList(),
    /** Market data columns the visible studies read (the chart fetches them for crypto pairs). */
    val marketData: Set<String> = emptySet(),
    val shades: List<ShadeRun> = emptyList(),
) {
    companion object {
        val Empty = StudyLayers(emptyList(), emptyList())
    }
}

/**
 * The visible [studies] computed on [candles]: overlay indicators as lines on the price pane, the others as one
 * pane each, in list order. A study's first line takes its colour and its legend entry; further lines (Bollinger
 * bands, MACD signal) take the next series colours and stay out of the legend.
 */
fun renderStudies(
    studies: List<Study>,
    candles: List<Candle>,
    colors: TradebotColors,
    market: Map<String, DoubleArray> = emptyMap(),
    /** Why a market data column is missing, by column; null: still loading. Shown in the study's title. */
    marketErrors: Map<String, String>? = emptyMap(),
): StudyLayers {
    if (candles.isEmpty() || studies.none { it.visible }) return StudyLayers.Empty
    val palette = colors.series
    val ohlc = toOhlc(candles, market)
    val labels = mutableListOf<ChartLabel>()
    val zones = mutableListOf<ZoneBand>()
    val shades = mutableListOf<ShadeRun>()
    val wanted = mutableSetOf<String>()
    val overlays = mutableListOf<OverlaySeries>()
    val panes = mutableListOf<ChartPane>()
    val errors = mutableMapOf<Long, String>()
    for (study in studies) {
        if (!study.visible) continue
        val indicator = study.indicator
        wanted += indicator.marketData
        val note = marketNote(study, market, marketErrors)
        val out = try {
            indicator.compute(ohlc, study.params)
        } catch (e: IllegalArgumentException) {
            errors[study.key] = e.message ?: "can't be computed"
            // its pane stays, empty, as [studySkeleton] laid it out: the price pane doesn't change size
            if (!indicator.overlay) panes += ChartPane(study.caption + note, studyLines(study, palette) { DoubleArray(0) }, indicator.levels)
            continue
        }
        val lines = studyLines(study, palette) { out.getValue(it) }
        if (indicator.overlay) overlays += lines else panes += ChartPane(study.title + note, lines, indicator.levels)
        if (indicator.overlay) {
            for (output in indicator.labels.keys) labels += placeLabels(indicator, output, out, ohlc.close, colors)
            val height = study.params["zone"] ?: indicator.params.firstOrNull { it.name == "zone" }?.default ?: 0.006
            for ((output, style) in indicator.zones) {
                val color = when (style.color) {
                    "up" -> colors.up
                    "down" -> colors.down
                    else -> colors.muted
                }
                zones += zoneBands(out.getValue(output), height, color, style.tag, style.latestOnly)
            }
            for ((output, byValue) in indicator.shades) {
                val tint = byValue.mapValues { (_, key) ->
                    when (key) {
                        "up" -> colors.up.copy(alpha = 0.13f)
                        "down" -> colors.down.copy(alpha = 0.13f)
                        else -> colors.warn.copy(alpha = 0.10f)
                    }
                }
                shades += shadeRuns(out.getValue(output), tint)
            }
        }
    }
    return StudyLayers(overlays, panes, errors, labels, zones, wanted, shades)
}

/**
 * The panes and overlay lines [renderStudies] will draw for [studies], with their captions and legend names but no
 * values yet (#359): the chart lays them out at once and fills them in when the render lands, so nothing moves and the
 * previous symbol's lines are never drawn over new candles. Labels, zones, shades and errors come with the render.
 */
fun studySkeleton(
    studies: List<Study>,
    colors: TradebotColors,
    market: Map<String, DoubleArray> = emptyMap(),
    marketErrors: Map<String, String>? = emptyMap(),
): StudyLayers {
    val overlays = mutableListOf<OverlaySeries>()
    val panes = mutableListOf<ChartPane>()
    for (study in studies) {
        if (!study.visible) continue
        val lines = studyLines(study, colors.series) { DoubleArray(0) }
        if (study.indicator.overlay) overlays += lines
        else panes += ChartPane(study.caption + marketNote(study, market, marketErrors), lines, study.indicator.levels)
    }
    return StudyLayers(overlays, panes, marketData = studies.filter { it.visible }.flatMap { it.indicator.marketData }.toSet())
}

/** A study's lines: the first takes its colour and its legend entry, further ones the next colours, unnamed. */
private fun studyLines(study: Study, palette: List<Color>, values: (String) -> DoubleArray): List<OverlaySeries> =
    study.indicator.plotOutputs.mapIndexed { j, name ->
        OverlaySeries(if (j == 0) study.caption else "", palette[(study.color + j).mod(palette.size)], values(name), study.width.dp, study.dash)
    }

/** The study's title, or the indicator's name when its parameters can't be used (its error says why). */
private val Study.caption: String get() = runCatching { title }.getOrDefault(indicator.displayName)

/** A market data study without its data says why (as the desktop's legend does), else it would sit empty. */
private fun marketNote(study: Study, market: Map<String, DoubleArray>, marketErrors: Map<String, String>?): String {
    val gone = study.indicator.marketData.filter { it !in market }
    return when {
        gone.isEmpty() -> ""
        marketErrors == null -> " · loading market data…"
        else -> marketErrors[gone.first()]?.let { " · no data: ${it.take(70)}" } ?: " · loading market data…"
    }
}
