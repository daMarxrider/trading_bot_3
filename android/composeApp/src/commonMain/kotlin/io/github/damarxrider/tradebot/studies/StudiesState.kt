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
)

/**
 * The studies of the chart on screen and which studies screen is open: the search sheet (mockup A), the parameter
 * form (B) or the active list (C). Every change to the chart's studies or the loadouts is saved at once.
 */
class StudiesState(store: KeyValueStore) {
    private val studyStore = StudyStore(store)

    /** The chart whose studies [active] holds (its symbol). */
    var chart by mutableStateOf<String?>(null)
        private set
    var active by mutableStateOf(ChartStudies())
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

    /** Shows [chart]'s saved studies; called whenever the chart's symbol changes. */
    fun show(chart: String) {
        if (chart == this.chart) return
        this.chart = chart
        active = studyStore.load(chart)
    }

    fun edit(change: (ChartStudies) -> ChartStudies) {
        val chart = chart ?: return
        val next = change(active)
        if (next == active) return
        active = next
        studyStore.save(chart, next)
    }

    fun openForm(target: FormTarget) {
        sheetOpen = false
        form = target
    }

    fun closeForm() {
        form = null
    }

    /** Applies the form: adds the study, or changes the one being edited. */
    fun apply(target: FormTarget, params: Map<String, Double>, color: Int) {
        val editing = target.editing
        edit { if (editing != null) it.update(editing, params, color) else it.add(target.indicatorId, params, color) }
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
