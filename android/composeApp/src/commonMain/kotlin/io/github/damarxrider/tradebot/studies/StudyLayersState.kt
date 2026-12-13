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
import kotlinx.coroutines.withContext

/**
 * The layers [render] draws for [candles], computed on [Dispatchers.Default] instead of during composition (#359):
 * every visible indicator over a long history takes tens of milliseconds. [render] runs again when [candles] or one
 * of [keys] changes. Until the new layers are ready the previous ones stay, as long as they still line up with
 * [candles] (the same series, no longer than it, so a Live candle appended doesn't make the studies blink); otherwise
 * nothing is drawn for that moment.
 */
@Composable
fun rememberStudyLayers(candles: List<Candle>, vararg keys: Any?, render: () -> StudyLayers): StudyLayers {
    var done by remember { mutableStateOf<Pair<List<Candle>, StudyLayers>?>(null) }
    LaunchedEffect(candles, *keys) {
        done = candles to withContext(Dispatchers.Default) { render() }
    }
    val (forCandles, layers) = done ?: return StudyLayers.Empty
    return if (lineUp(forCandles, candles)) layers else StudyLayers.Empty
}

/** Whether layers computed for [old] can be drawn over [now]: the same first candle, and no more candles than [now]. */
internal fun lineUp(old: List<Candle>, now: List<Candle>): Boolean =
    old === now || (old.isNotEmpty() && old.size <= now.size && old.first().time == now.first().time)
