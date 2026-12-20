// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import androidx.compose.foundation.layout.Arrangement
import io.github.damarxrider.tradebot.ui.DialogTitle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.AlertDialog
import io.github.damarxrider.tradebot.ui.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.FilterChip
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.glossary.Glossary

/**
 * The custom combo's rules (the desktop lab's entry / exit / fills fields): typed rules are checked as they are
 * typed; the builder writes them from picked parts; "Save as" makes them a named strategy.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ComboRules(state: BacktestState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var builder by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var entry by remember { mutableStateOf(state.comboEntry) }
    var exit by remember { mutableStateOf(state.comboExit) }
    SubHeader(
        "Rules",
        tip = "Entry: when to buy. Exit: when to sell; empty sells when the entry stops holding. Join strategies and indicator conditions with " +
            "& (and), | (or) and ! (not), or vote(a, b) >= 0.5; add risk exits such as stop_pct(5), take_profit(10), trail_pct(8) or max_hold(30).",
    )
    Column(Modifier.padding(horizontal = 16.dp)) {
        OutlinedTextField(
            value = entry,
            onValueChange = { entry = it; state.setComboRules(it, exit, state.comboFills) },
            label = { Text("Entry") },
            textStyle = type.body.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = exit,
            onValueChange = { exit = it; state.setComboRules(entry, it, state.comboFills) },
            label = { Text("Exit (empty: when the entry stops holding)") },
            textStyle = type.body.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        )
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip("Fill at the close", state.comboFills == "close", onClick = { state.setComboRules(entry, exit, "close") }, tip = Glossary.explain("fills_close"))
            FilterChip("Fill inside candles", state.comboFills == "intrabar", onClick = { state.setComboRules(entry, exit, "intrabar") }, tip = Glossary.explain("fills_intrabar"))
        }
        state.comboError?.let { Text(it, Modifier.padding(top = 6.dp), color = colors.warn, style = type.secondary) }
        Text(
            "e.g. rsi_threshold & close > sma(200) · vote(macd_cross, sma_cross) >= 0.5 · exit: rsi_threshold | stop_pct(5) | take_profit(10)",
            Modifier.padding(top = 6.dp),
            color = colors.muted,
            style = type.label,
        )
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Tip("Builds a rule by tapping: pick members, how they join, and risk exits.") { OutlinedButton(onClick = { builder = true }) { Text("Builder") } }
            Tip("Saves these rules as a strategy of its own, listed under Strategy here and in Basket.") {
                OutlinedButton(onClick = { saving = true }, enabled = state.comboError == null) { Text("Save as…") }
            }
        }
    }
    if (builder) {
        ComboBuilderDialog(
            onEntry = { entry = it; state.setComboRules(it, exit, state.comboFills) },
            onExit = { exit = it; state.setComboRules(entry, it, state.comboFills) },
            onDismiss = { builder = false },
        )
    }
    if (saving) {
        SaveComboDialog(onSave = { name, description -> state.saveCombo(name, description).also { if (it == null) saving = false } }, onDismiss = { saving = false })
    }
}

/** What a member does: the glossary's explanation, else the strategy's or the indicator's description. */
private fun memberTip(id: String): String? =
    Glossary.explain(id) ?: Strategies.find(id)?.description?.replace("`", "") ?: io.github.damarxrider.tradebot.indicators.Indicators.find(id)?.description

/** A saved combo's rules, read-only, with Delete. */
@Composable
internal fun SavedComboRow(state: BacktestState, combo: Combo) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var confirm by remember { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text("Entry: ${combo.entry}", color = colors.text, style = type.label.copy(fontFamily = FontFamily.Monospace))
        if (combo.exit.isNotEmpty()) Text("Exit: ${combo.exit}", color = colors.text, style = type.label.copy(fontFamily = FontFamily.Monospace))
        if (combo.fills != "close") Text("Fills inside candles", color = colors.muted, style = type.label)
        Tip("Deletes this saved combo strategy. Asks first.") { TextButton(onClick = { confirm = true }) { Text("Delete saved combo", color = colors.warn) } }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { DialogTitle("Delete ${combo.id}?") },
            text = { Text("Combos and pools that use it stop working until it is saved again.") },
            confirmButton = { TextButton(onClick = { state.deleteCombo(combo.id); confirm = false }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SaveComboDialog(onSave: (String, String) -> String?, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { DialogTitle("Save combo") },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(40); error = null },
                    label = { Text("Name") },
                    singleLine = true,
                    isError = error != null,
                    supportingText = { Text(error ?: "lower-case letters, digits and _") },
                )
                OutlinedTextField(value = description, onValueChange = { description = it.take(200) }, label = { Text("Description (optional)") })
            }
        },
        confirmButton = { TextButton(onClick = { error = onSave(name, description) }, enabled = name.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * The combo builder (desktop ComboBuilder): pick members (strategies, saved combos, indicator rules), how they join
 * (all, any, vote, weighted vote) and risk exits, then write the entry or the exit rule.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ComboBuilderDialog(onEntry: (String) -> Unit, onExit: (String) -> Unit, onDismiss: () -> Unit) {
    val type = LocalTradebotType.current
    val colors = LocalTradebotColors.current
    var picked by remember { mutableStateOf(listOf<String>()) }
    var logic by remember { mutableStateOf("and") }
    var threshold by remember { mutableStateOf("0.5") }
    val riskValues = remember { mutableStateOf(mapOf("stop_pct" to "5", "take_profit" to "10", "trail_pct" to "8", "max_hold" to "30")) }
    var risks by remember { mutableStateOf(setOf<String>()) }
    val members = Strategies.all.filter { it.id != "vote" && it.id != "range" && it.id != "pool" }.map { it.id } + RULES.keys.filter { Indicators.find(it) != null }
    fun rule(withRisk: Boolean): String = combineRule(
        picked, logic,
        if (withRisk) risks.map { "$it(${riskValues.value.getValue(it)})" } else emptyList(),
        threshold.replace(',', '.').toDoubleOrNull() ?: 0.5,
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { DialogTitle("Combo builder") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Members", style = type.title)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    members.forEach { m -> FilterChip(m, m in picked, onClick = { picked = if (m in picked) picked - m else picked + m }, tip = memberTip(m)) }
                }
                Text("Join", Modifier.padding(top = 10.dp), style = type.title)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("and" to "All", "or" to "Any", "vote" to "Vote", "weighted" to "Weighted").forEach { (k, label) ->
                        FilterChip(
                            label, logic == k, onClick = { logic = k },
                            tip = when (k) {
                                "and" -> "Holds when every member holds."
                                "or" -> "Holds when at least one member holds."
                                "vote" -> "Holds when at least the given share of the members holds, such as half of them."
                                else -> "Like Vote, but each member counts with its weight."
                            },
                        )
                    }
                }
                if (logic == "vote" || logic == "weighted") {
                    OutlinedTextField(
                        value = threshold,
                        onValueChange = { threshold = it.take(5) },
                        label = { Text("Share that must hold") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    )
                }
                Text("Risk exits (exit rule)", Modifier.padding(top = 10.dp), style = type.title)
                listOf("stop_pct" to "Stop %", "take_profit" to "Take profit %", "trail_pct" to "Trailing %", "max_hold" to "Max candles").forEach { (k, label) ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            label, k in risks, onClick = { risks = if (k in risks) risks - k else risks + k },
                            tip = when (k) {
                                "stop_pct" -> "Sells when the price falls this many percent below the entry."
                                "take_profit" -> "Sells when the price rises this many percent above the entry."
                                "trail_pct" -> "Sells when the price falls this many percent below its highest close since the entry."
                                else -> "Sells after this many candles, whatever the price."
                            },
                        )
                        if (k in risks) {
                            OutlinedTextField(
                                value = riskValues.value.getValue(k),
                                onValueChange = { v -> riskValues.value = riskValues.value + (k to v.take(6)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                Text(rule(true).ifEmpty { "Pick members or risk exits." }, Modifier.padding(top = 10.dp), color = colors.muted, style = type.label.copy(fontFamily = FontFamily.Monospace))
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = { onEntry(rule(false)); onDismiss() }, enabled = picked.isNotEmpty()) { Text("Set entry") }
                TextButton(onClick = { onExit(rule(true)); onDismiss() }, enabled = picked.isNotEmpty() || risks.isNotEmpty()) { Text("Set exit") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** The pool's members (desktop MemberPicker): which strategies and indicator filters the optimizer may switch on. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PoolMembers(state: BacktestState) {
    val type = LocalTradebotType.current
    val colors = LocalTradebotColors.current
    SubHeader("Pool", tip = Glossary.explain("pool"))
    Text(
        "Strategies vote, indicators filter entries. Optimize switches members on and off and tunes them; a plain backtest uses all.",
        Modifier.padding(horizontal = 16.dp),
        color = colors.muted,
        style = type.secondary,
    )
    val all = PoolEnsemble.defaultPool()
    FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        all.forEach { m ->
            val on = m in state.poolMembers
            FilterChip(m, on, tip = memberTip(m), onClick = {
                val next = if (on) state.poolMembers - m else all.filter { it in state.poolMembers || it == m }
                if (next.any { RULES[it] == null || Strategies.find(it) != null }) state.setPool(next)
            })
        }
    }
}
