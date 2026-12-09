// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.data.Candle
import io.github.damarxrider.tradebot.data.Timeframe

/** What the parameter form edits: a new study of [indicatorId], or the study [editing] on the chart. */
data class FormTarget(
    val indicatorId: String,
    val params: Map<String, Double> = emptyMap(),
    val color: Int? = null,
    val editing: Long? = null,
    val width: Float = DEFAULT_WIDTH,
    val dash: String? = null,
)

/**
 * The studies of the chart on screen and which studies screen is open: the search sheet (mockup A), the parameter
 * form (B) or the active list (C). Every change to the chart's studies or the loadouts is saved at once.
 */
class StudiesState(store: KeyValueStore) {
    private val studyStore = StudyStore(store)

    /** The symbol on the chart; the studies stay when it changes (#284). */
    var chart by mutableStateOf<String?>(null)
        private set
    var active by mutableStateOf(studyStore.loadChart() ?: ChartStudies())
        private set
    private var loaded = studyStore.loadChart() != null

    /** The chart's signal: a strategy whose buy and sell points are marked (desktop: Signal), or none. */
    var signal by mutableStateOf(studyStore.signal())
        private set

    /** Reads the layouts again (a sync wrote them, #345). */
    fun reloadLayouts() {
        layouts = studyStore.layouts()
    }

    /** Saved layouts of indicators, signal and line style, by name (desktop: Loadouts). */
    var layouts by mutableStateOf(studyStore.layouts())
        private set
    var loadouts by mutableStateOf(studyStore.loadouts())
        private set

    /** The chart's candles and timeframe, for the form's preview. */
    var candles by mutableStateOf<List<Candle>>(emptyList())
    var timeframe by mutableStateOf(Timeframe.H1)

    /** Why a study couldn't be drawn, by key; the active list shows it. */
    var errors by mutableStateOf<Map<Long, String>>(emptyMap())

    var sheetOpen by mutableStateOf(false)
    var listOpen by mutableStateOf(false)
    var form by mutableStateOf<FormTarget?>(null)
        private set

    /**
     * Called whenever the chart's symbol changes. The studies stay; on the first start after the change to chart-wide
     * studies, the symbol on screen gives them (its old per-symbol set).
     */
    fun show(chart: String) {
        this.chart = chart
        if (!loaded) {
            loaded = true
            active = studyStore.legacy(chart)
            studyStore.saveChart(active)
        }
    }

    fun edit(change: (ChartStudies) -> ChartStudies) {
        val next = change(active)
        if (next == active) return
        active = next
        loaded = true
        studyStore.saveChart(next)
    }

    fun chooseSignal(spec: SignalSpec?) {
        signal = validSignal(spec)
        studyStore.saveSignal(signal)
    }

    /** Saves the chart's setup as [name], replacing a layout of that name in place. */
    fun saveLayout(name: String, line: Boolean) {
        val layout = captureLayout(active, signal, line)
        val at = layouts.indexOfFirst { it.first == name }
        layouts = if (at < 0) layouts + (name to layout) else layouts.toMutableList().apply { set(at, name to layout) }
        studyStore.saveLayouts(layouts)
    }

    fun deleteLayout(name: String) {
        layouts = layouts.filterNot { it.first == name }
        studyStore.saveLayouts(layouts)
    }

    /**
     * Replaces the indicators and the signal with layout [name]'s; returns its line style and the names this version
     * doesn't have (skipped), or null when there is no such layout.
     */
    fun applyLayout(name: String): Pair<Boolean, List<String>>? {
        val layout = layouts.firstOrNull { it.first == name }?.second ?: return null
        val (studies, skipped) = studiesOf(layout)
        edit { studies }
        val sig = validSignal(layout.signal)
        chooseSignal(sig)
        return layout.line to (skipped + listOfNotNull(layout.signal?.strategyId?.takeIf { sig == null }))
    }

    fun openForm(target: FormTarget) {
        sheetOpen = false
        form = target
    }

    fun closeForm() {
        form = null
    }

    /** Applies the form: adds the study, or changes the one being edited. */
    fun apply(target: FormTarget, params: Map<String, Double>, color: Int, width: Float = DEFAULT_WIDTH, dash: String? = null) {
        val editing = target.editing
        edit {
            if (editing != null) it.update(editing, params, color).restyle(editing, width, dash)
            else it.add(target.indicatorId, params, color).let { s -> s.restyle(s.studies.last().key, width, dash) }
        }
        form = null
    }

    fun saveLoadout(loadout: Loadout) {
        loadouts = withLoadout(loadouts, loadout)
        studyStore.saveLoadouts(loadouts)
    }

    fun deleteLoadout(name: String) {
        loadouts = loadouts.filterNot { it.name == name }
        studyStore.saveLoadouts(loadouts)
    }
}
