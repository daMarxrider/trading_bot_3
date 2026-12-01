// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.chart

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.KeyValueStore

/**
 * How the chart draws the price, kept across restarts like the desktop's `chart.*` settings: the [type], the log
 * scale, auto-fit of the price axis, and the symbols to compare with or divide by ([versus], for Compare / Ratio).
 */
class ChartSettings(private val store: KeyValueStore) {
    var type by mutableStateOf(ChartType.of(store.get(KEY_TYPE)))
        private set
    var log by mutableStateOf(store.get(KEY_LOG) == "1")
        private set
    var autoFit by mutableStateOf(store.get(KEY_AUTOFIT) != "0")
        private set
    var versus by mutableStateOf(store.get(KEY_VERSUS)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty())
        private set

    /** E / S / D marks under the candles and R / C / J / ! economic events above them. */
    var events by mutableStateOf(store.get(KEY_EVENTS) == "1")
        private set

    /** The last candle follows the market (polled every few seconds). */
    var live by mutableStateOf(store.get(KEY_LIVE) == "1")
        private set

    /** Candles to load: null for the source's recent range, else a longer history (desktop's bar count). */
    var bars by mutableStateOf(store.get(KEY_BARS)?.toIntOrNull()?.takeIf { it in BAR_CHOICES })
        private set

    /** Volume bars along the bottom of the price pane (desktop setting #116, off by default); the Volume indicator is the pane. */
    var volumeOverlay by mutableStateOf(store.get(KEY_VOLUME_OVERLAY) == "1")
        private set

    fun chooseVolumeOverlay(on: Boolean) {
        volumeOverlay = on
        store.put(KEY_VOLUME_OVERLAY, if (on) "1" else "0")
    }

    fun chooseEvents(on: Boolean) {
        events = on
        store.put(KEY_EVENTS, if (on) "1" else "0")
    }

    fun chooseLive(on: Boolean) {
        live = on
        store.put(KEY_LIVE, if (on) "1" else "0")
    }

    fun chooseBars(value: Int?) {
        bars = value
        store.put(KEY_BARS, value?.toString() ?: "")
    }

    /** The options sheet is open. */
    var sheetOpen by mutableStateOf(false)

    fun chooseType(value: ChartType) {
        type = value
        store.put(KEY_TYPE, value.key)
    }

    fun chooseLog(on: Boolean) {
        log = on
        store.put(KEY_LOG, if (on) "1" else "0")
    }

    fun chooseAutoFit(on: Boolean) {
        autoFit = on
        store.put(KEY_AUTOFIT, if (on) "1" else "0")
    }

    /** Adds [symbol] to [versus] (Ratio uses only the first one), ignoring repeats and the charted symbol. */
    fun addVersus(symbol: String, charted: String) {
        val s = symbol.trim()
        if (s.isEmpty() || s == charted || s in versus) return
        saveVersus(versus + s)
    }

    fun removeVersus(symbol: String) = saveVersus(versus - symbol)

    private fun saveVersus(list: List<String>) {
        versus = list
        store.put(KEY_VERSUS, list.joinToString(","))
    }

    companion object {
        const val KEY_TYPE = "chart.type"
        const val KEY_LOG = "chart.log"
        const val KEY_AUTOFIT = "chart.autofit"
        const val KEY_VERSUS = "chart.versus"
        const val KEY_EVENTS = "chart.events"
        const val KEY_LIVE = "chart.live"
        const val KEY_BARS = "chart.bars"
        const val KEY_VOLUME_OVERLAY = "chart.volume_overlay"

        /** History lengths on offer besides the recent range (the desktop offers 200 to 5,000). */
        val BAR_CHOICES = listOf(2_000, 5_000, 10_000)
    }
}
