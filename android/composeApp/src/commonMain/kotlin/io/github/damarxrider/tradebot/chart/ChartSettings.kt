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
    }
}
