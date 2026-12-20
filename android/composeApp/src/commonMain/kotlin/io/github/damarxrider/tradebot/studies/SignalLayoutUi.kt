// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import androidx.compose.foundation.clickable
import io.github.damarxrider.tradebot.ui.DialogTitle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.backtest.Strategies
import io.github.damarxrider.tradebot.backtest.Strategy
import io.github.damarxrider.tradebot.chart.ChartSettings
import io.github.damarxrider.tradebot.chart.ChartType
import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

/*
 * The "On this chart" screen's Signal and Layouts sections (#284, #286), the desktop chart's Signal choice and its
 * Loadouts menu: a strategy whose buys and sells the chart marks, and named sets of indicators, signal and line style.
 */

@Composable
private fun Row2(title: String, subtitle: String, onClick: () -> Unit, tip: String? = null, trailing: @Composable () -> Unit = {}) = Tip(tip, Modifier.fillMaxWidth(), title) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = colors.muted, style = type.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

/** The chart's signal: what it is, tap to choose another, ✕ to remove. */
@Composable
internal fun SignalSection(state: StudiesState) {
    val colors = LocalTradebotColors.current
    var choosing by remember { mutableStateOf(false) }
    SubHeader(
        "Signal",
        tip = "A strategy whose buys (▲) and sells (▼) are marked on the chart, like the desktop's signal. One per chart; the legend shows what it says at the crosshair.",
    )
    val signal = state.signal
    Row2(
        signal?.title ?: "None",
        if (signal == null) "Choose a strategy: the chart marks its buys ▲ and sells ▼" else "Marks the strategy's buys ▲ and sells ▼ · tap to change",
        onClick = { choosing = true },
    ) {
        if (signal != null) TipIconButton(TbIcons.Close, "Remove the signal", "Takes the buy and sell marks off the chart.", { state.chooseSignal(null) }, tint = colors.muted)
    }
    if (choosing) SignalDialog(signal, onDismiss = { choosing = false }) { state.chooseSignal(it); choosing = false }
}

/** Pick a strategy, then its parameters (checked as the indicator form checks them). */
@Composable
private fun SignalDialog(current: SignalSpec?, onDismiss: () -> Unit, onChoose: (SignalSpec) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var strategy by remember { mutableStateOf(current?.strategy) }
    var texts by remember(strategy) {
        val s = strategy
        val values = if (s == null) emptyMap() else runCatching { s.resolve(if (s.id == current?.strategyId) current.params else emptyMap()) }.getOrDefault(emptyMap())
        mutableStateOf(s?.params?.associate { it.name to paramText(it, values[it.name] ?: it.default) }.orEmpty())
    }
    val s = strategy
    val checks = s?.params?.associate { it.name to checkParam(it, texts[it.name].orEmpty()) }.orEmpty()
    val ok = s != null && checks.values.all { it is ParamCheck.Valid }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { DialogTitle(s?.displayName ?: "Signal") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (s == null) {
                    signalStrategies().forEach { st ->
                        Row2(st.displayName, st.description.ifEmpty { st.id }, onClick = { strategy = st }, tip = io.github.damarxrider.tradebot.glossary.Glossary.explain(st.id))
                    }
                } else {
                    s.params.forEach { spec ->
                        val check = checks[spec.name]
                        OutlinedTextField(
                            value = texts[spec.name].orEmpty(),
                            onValueChange = { texts = texts + (spec.name to it) },
                            label = { Text(paramLabel(spec)) },
                            supportingText = { Text((check as? ParamCheck.Invalid)?.message ?: rangeText(spec)) },
                            isError = check is ParamCheck.Invalid,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (s.params.isEmpty()) Text("No parameters.", color = colors.muted, style = type.secondary)
                    TextButton(onClick = { strategy = null }) { Text("Another strategy", color = colors.accent) }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = ok, onClick = {
                val st = s ?: return@TextButton
                val values = checks.mapValues { (it.value as ParamCheck.Valid).value }
                val defaults = st.params.associate { it.name to it.default }
                onChoose(SignalSpec(st.id, values.filter { (k, v) -> defaults[k] != v }))
            }) { Text("Show") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** The strategies a signal can be: the built-in ones, the pool and saved combos, as the desktop's Signal menu. */
internal fun signalStrategies(): List<Strategy> = Strategies.all

/** Saved layouts (tap to apply, trash to delete) and Save current. */
@Composable
internal fun LayoutsSection(state: StudiesState, chart: ChartSettings?, onMessage: (String) -> Unit) {
    val colors = LocalTradebotColors.current
    var naming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<String?>(null) }
    SubHeader(
        "Layouts",
        tip = "Saved sets of indicators, signal and line style. Tap one to put it on this chart; they stay when you switch symbols.",
        action = {
            Tip("Saves this chart's indicators, signal and line style under a name.") {
                TextButton(onClick = { naming = true }) { Text("Save current", color = colors.accent) }
            }
        },
    )
    if (state.layouts.isEmpty()) {
        Text(
            "Save the indicators, the signal and the line style as a layout to put them on the chart again in one tap.",
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.muted, style = LocalTradebotType.current.secondary,
        )
    }
    state.layouts.forEach { (name, layout) ->
        Row2(name, describeLayout(layout), onClick = {
            val (line, skipped) = state.applyLayout(name) ?: return@Row2
            if (chart != null) {
                if (line && chart.type != ChartType.Line) chart.chooseType(ChartType.Line)
                if (!line && chart.type == ChartType.Line) chart.chooseType(ChartType.Candles)
            }
            onMessage("Layout “$name” applied" + if (skipped.isEmpty()) "" else " (skipped, not in this version: ${skipped.joinToString()})")
        }) {
            TipIconButton(TbIcons.Trash, "Delete $name", "Deletes this layout. Asks first; the chart keeps what it shows now.", { deleting = name }, tint = colors.muted)
        }
    }
    if (naming) {
        val suggestion = (1..state.layouts.size + 1).map { "Layout $it" }.first { n -> state.layouts.none { it.first == n } }
        var name by remember { mutableStateOf(suggestion) }
        val replacing = state.layouts.any { it.first == name.trim() }
        AlertDialog(
            onDismissRequest = { naming = false },
            title = { DialogTitle("Save layout") },
            text = {
                OutlinedTextField(
                    name, { name = it }, singleLine = true, label = { Text("Name") },
                    supportingText = { if (replacing) Text("Replaces the layout of this name") },
                )
            },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = {
                    state.saveLayout(name.trim(), chart?.type == ChartType.Line)
                    onMessage("Layout “${name.trim()}” saved")
                    naming = false
                }) { Text(if (replacing) "Replace" else "Save") }
            },
            dismissButton = { TextButton(onClick = { naming = false }) { Text("Cancel") } },
        )
    }
    deleting?.let { name ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { DialogTitle("Delete layout") },
            text = { Text("Delete the layout “$name”?") },
            confirmButton = { TextButton(onClick = { state.deleteLayout(name); deleting = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

/** What a layout holds (desktop `_describe`): "SMA 20, RSI 14, signal: sma_cross". */
fun describeLayout(layout: Layout): String {
    val parts = layout.indicators.map { (id, params) ->
        Indicators.find(id)?.let { runCatching { studyTitle(it, params) }.getOrNull() } ?: id
    } + listOfNotNull(layout.signal?.let { "signal: ${it.strategyId}" }) + listOfNotNull("line".takeIf { layout.line })
    return parts.joinToString(", ").ifEmpty { "no indicators" }
}
