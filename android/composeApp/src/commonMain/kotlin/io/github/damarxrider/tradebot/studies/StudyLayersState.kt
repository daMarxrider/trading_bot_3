// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.data.Candle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One study render at a time, app-wide: a script's indicator runs its own interpreter, which two renders (the chart
 * and the study preview, or a render a newer one replaced) must not run at once. A render waiting here is dropped when
 * a newer one replaces it, so the latest inputs win.
 */
private val renderLock = Mutex()

/**
 * The layers [render] draws for [candles] of [series] (the symbol and timeframe charted), computed on
 * [Dispatchers.Default] instead of during composition (#359): every visible indicator over a long history takes tens
 * of milliseconds. [render] runs again when [series], [candles] or one of [keys] changes; [keys] must hold everything
 * [skeleton] depends on. Until the new layers are ready the chart draws [shownLayers]' choice: the last render if it
 * still fits, else the [skeleton] (the panes and legend, empty), so the panes never move and no other symbol's lines
 * are drawn over these candles.
 */
@Composable
fun rememberStudyLayers(series: Any?, candles: List<Candle>, vararg keys: Any?, skeleton: () -> StudyLayers, render: () -> StudyLayers): StudyLayers {
    var done by remember { mutableStateOf<Rendered?>(null) }
    val inputs = keys.toList()
    LaunchedEffect(series, candles, *keys) {
        val layers = renderLock.withLock {
            ensureActive() // replaced while it waited
            withContext(Dispatchers.Default) { render() }
        }
        done = Rendered(series, candles, inputs, layers)
    }
    val fallback = remember(series, *keys) { skeleton() }
    return shownLayers(done, series, candles, inputs, fallback)
}

/** What a render produced, and for which series, candles and other inputs. */
internal class Rendered(val series: Any?, val candles: List<Candle>, val inputs: List<Any?>, val layers: StudyLayers)

/**
 * What the chart draws now: the last render when it was made for the same [series] and [inputs] and still lines up
 * with [candles] (a Live candle appended keeps the lines up), else [skeleton] until the new render lands.
 */
internal fun shownLayers(last: Rendered?, series: Any?, candles: List<Candle>, inputs: List<Any?>, skeleton: StudyLayers): StudyLayers =
    if (last != null && last.series == series && last.inputs == inputs && lineUp(last.candles, candles)) last.layers else skeleton

/** Whether layers computed for [old] can be drawn over [now]: the same first candle, and no more candles than [now]. */
internal fun lineUp(old: List<Candle>, now: List<Candle>): Boolean =
    old === now || (old.isNotEmpty() && old.size <= now.size && old.first().time == now.first().time)
