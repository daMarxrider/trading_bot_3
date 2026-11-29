// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.evolve

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.alerts.AlertDelivery
import io.github.damarxrider.tradebot.backtest.Objective
import io.github.damarxrider.tradebot.backtest.objectiveValue
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.SearchTarget
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.ChangeText
import io.github.damarxrider.tradebot.ui.FilterChip
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** The Evolve page: setup, the running search with its best rule so far, then the result. */
@Composable
fun EvolvePage(state: EvolveState, markets: MarketsState, delivery: AlertDelivery, modifier: Modifier = Modifier) {
    val r = state.result
    when {
        state.running -> Running(state, modifier)
        r != null -> Result(state, r, modifier)
        else -> Setup(state, markets, delivery, modifier)
    }
}

@Composable
private fun Chips(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { i, l -> FilterChip(l, i == selected, onClick = { onSelect(i) }) }
    }
}

@Composable
private fun Setup(state: EvolveState, markets: MarketsState, delivery: AlertDelivery, modifier: Modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Column(modifier) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Text(
                "Evolve invents whole strategies: entry and exit rules grown from indicators (or from raw candles and maths) by " +
                    "genetic programming, chosen on unseen validation data and scored once on a test part nothing has seen.",
                Modifier.padding(16.dp),
                color = colors.muted,
                style = type.secondary,
            )
            SubHeader("Symbols")
            val lists = markets.watchlists.lists
            val names = listOf<String?>(null) + lists.map { it.name }
            Chips(names.map { it?.let { n -> "List: $n" } ?: state.symbol }, names.indexOf(state.list).coerceAtLeast(0)) { i ->
                state.list = names[i]
                state.listSymbols = lists.firstOrNull { it.name == names[i] }?.symbols.orEmpty()
            }
            if (state.list == null) {
                TextButton(onClick = { markets.openSearch(SearchTarget.Pick("Evolve on symbol") { state.symbol = it.symbol }) }, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Text("Change symbol", color = colors.accent)
                }
            }
            Chips(Timeframe.entries.map { it.label }, Timeframe.entries.indexOf(state.timeframe)) { state.timeframe = Timeframe.entries[it] }
            SubHeader("Building blocks")
            Chips(listOf("Indicators", "From scratch"), if (state.fromScratch) 1 else 0) { state.fromScratch = it == 1 }
            Text(
                if (state.fromScratch) "Only candles and low-level maths (differences, sums, smoothing, unit-checked + − × ÷): it can rebuild RSI or Bollinger, and find what has no name yet. Bigger search, more checks."
                else "The 42 indicators (their outputs that never change in hindsight), prices, comparisons and logic.",
                Modifier.padding(horizontal = 16.dp),
                color = colors.muted,
                style = type.secondary,
            )
            SubHeader("Effort")
            Chips(EvolveEffort.entries.map { it.label }, state.effort.ordinal) { state.effort = EvolveEffort.entries[it] }
            val s = state.settings(2000, 1)
            Text("${s.population} rules × ${s.generations} generations" + if (state.effort != EvolveEffort.Fast) " · the desktop's \"best result\" preset" else "", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
            SubHeader("Score")
            Chips(Objective.entries.map { it.label }, state.objective.ordinal) { state.objective = Objective.entries[it] }
            io.github.damarxrider.tradebot.backtest.GlossaryNote(state.objective.key)
            Chips(listOf("No luck check", "Also on shuffled prices"), if (state.shuffled) 1 else 0) { state.shuffled = it == 1 }
            state.error?.let { Text(it, Modifier.padding(16.dp), color = colors.warn, style = type.secondary) }
            Text("Runs on the phone; Best can take a long time. You get a notification when it's done.", Modifier.padding(16.dp), color = colors.muted, style = type.label)
        }
        Button(
            onClick = {
                if (!delivery.allowed) delivery.requestPermission { }
                state.start { title, text -> delivery.notifyText("evolve", title, text) }
            },
            modifier = Modifier.fillMaxWidth().padding(16.dp).height(48.dp),
        ) {
            Icon(TbIcons.Dna, null, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text("Evolve", style = type.tab)
        }
    }
}

@Composable
private fun Running(state: EvolveState, modifier: Modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Column(modifier.padding(16.dp)) {
        Text(state.phase ?: "Evolving", color = colors.text, style = type.title)
        if (state.generations > 0) {
            Text("Generation ${state.generation} of ${state.generations}" + if (state.bestFitness.isFinite()) " · best ${state.objective.label} ${formatFixed(state.bestFitness, 3)} (training)" else "", color = colors.muted, style = type.secondary)
            LinearProgressIndicator(progress = { state.generation.toFloat() / state.generations }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
        }
        state.bestRule?.let { Text(it, color = colors.text, style = type.label.copy(fontFamily = FontFamily.Monospace)) }
        Spacer(Modifier.weight(1f))
        OutlinedButton(onClick = { state.stop() }, modifier = Modifier.fillMaxWidth().height(48.dp)) { Text("Stop: keep the best so far") }
    }
}

@Composable
private fun Result(state: EvolveState, r: EvolutionResult, modifier: Modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var saving by remember { mutableStateOf(false) }
    Column(modifier) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            SubHeader("The rule")
            Text("Entry: ${r.program.entry}", Modifier.padding(horizontal = 16.dp), color = colors.text, style = type.body.copy(fontFamily = FontFamily.Monospace))
            Text("Exit: ${r.program.exit}", Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.text, style = type.body.copy(fontFamily = FontFamily.Monospace))
            Text("Found in generation ${r.generation + 1} after ${r.evaluations} rules were scored.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.label)
            SubHeader("Scores (${r.objective.label})")
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                listOf("" to 1.3f, "Train" to 1f, "Valid." to 1f, "Test" to 1f, "vs B&H" to 1.2f).forEach { (h, w) -> Text(h, Modifier.weight(w), color = colors.muted, style = type.label) }
            }
            r.reports.forEach { rep ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(rep.symbol, Modifier.weight(1.3f), color = colors.text, style = type.label)
                    listOf(rep.train, rep.validation, rep.test).forEach { res ->
                        Text(res?.let { formatFixed(objectiveValue(it.metrics, r.objective), 2) } ?: "—", Modifier.weight(1f), color = colors.text, style = type.label)
                    }
                    Box(Modifier.weight(1.2f)) {
                        val vs = rep.test?.let { t -> rep.testBuyHold?.let { t.xirr - it.xirr } }
                        if (vs != null && vs.isFinite()) ChangeText(vs * 100, decimals = 1, style = type.label) else Text("—", color = colors.muted, style = type.label)
                    }
                }
            }
            r.permutation?.let { p ->
                Text("Shuffled prices: ${p.shuffled.size} runs, p = ${formatFixed(p.p, 2)} (small is good: the rule found more than noise does).", Modifier.padding(16.dp), color = colors.text, style = type.secondary)
            }
            r.warnings().forEach { Text("Warning: $it", Modifier.padding(horizontal = 16.dp, vertical = 2.dp), color = colors.warn, style = type.secondary) }
            Text("Past results do not predict future returns.", Modifier.padding(16.dp), color = colors.muted, style = type.label)
        }
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { state.newRun() }, modifier = Modifier.weight(1f).height(48.dp)) { Text("New run") }
            Button(onClick = { saving = true }, modifier = Modifier.weight(1f).height(48.dp)) { Text("Save as strategy") }
        }
    }
    if (saving) {
        var name by remember { mutableStateOf("") }
        var err by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { saving = false },
            title = { Text("Save as strategy") },
            text = {
                OutlinedTextField(
                    value = name, onValueChange = { name = it.take(40); err = null }, label = { Text("Name") }, singleLine = true,
                    isError = err != null, supportingText = { Text(err ?: "lower-case letters, digits and _; then pick it in Backtest") },
                )
            },
            confirmButton = { TextButton(onClick = { err = state.save(name, ""); if (err == null) saving = false }, enabled = name.isNotBlank()) { Text("Save") } },
            dismissButton = { TextButton(onClick = { saving = false }) { Text("Cancel") } },
        )
    }
}
