// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import androidx.compose.ui.graphics.Color
import io.github.damarxrider.tradebot.chart.ChartPane
import io.github.damarxrider.tradebot.chart.OverlaySeries
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.indicators.Ohlc

/** Candles as the indicator library takes them: time in Unix seconds. */
fun toOhlc(candles: List<Candle>): Ohlc = Ohlc(
    open = DoubleArray(candles.size) { candles[it].open },
    high = DoubleArray(candles.size) { candles[it].high },
    low = DoubleArray(candles.size) { candles[it].low },
    close = DoubleArray(candles.size) { candles[it].close },
    time = DoubleArray(candles.size) { candles[it].time / 1000.0 },
    volume = DoubleArray(candles.size) { candles[it].volume },
)

/** What the chart draws for its studies; [errors] by study key for studies that couldn't be computed. */
class StudyLayers(val overlays: List<OverlaySeries>, val panes: List<ChartPane>, val errors: Map<Long, String> = emptyMap()) {
    companion object {
        val Empty = StudyLayers(emptyList(), emptyList())
    }
}

/**
 * The visible [studies] computed on [candles]: overlay indicators as lines on the price pane, the others as one
 * pane each, in list order. A study's first line takes its colour and its legend entry; further lines (Bollinger
 * bands, MACD signal) take the next series colours and stay out of the legend.
 */
fun renderStudies(studies: List<Study>, candles: List<Candle>, palette: List<Color>): StudyLayers {
    if (candles.isEmpty() || studies.none { it.visible }) return StudyLayers.Empty
    val ohlc = toOhlc(candles)
    val overlays = mutableListOf<OverlaySeries>()
    val panes = mutableListOf<ChartPane>()
    val errors = mutableMapOf<Long, String>()
    for (study in studies) {
        if (!study.visible) continue
        val indicator = study.indicator
        val out = try {
            indicator.compute(ohlc, study.params)
        } catch (e: IllegalArgumentException) {
            errors[study.key] = e.message ?: "can't be computed"
            continue
        }
        val lines = indicator.plotOutputs.mapIndexed { j, name ->
            OverlaySeries(if (j == 0) study.title else "", palette[(study.color + j).mod(palette.size)], out.getValue(name))
        }
        if (indicator.overlay) overlays += lines else panes += ChartPane(study.title, lines, indicator.levels)
    }
    return StudyLayers(overlays, panes, errors)
}
