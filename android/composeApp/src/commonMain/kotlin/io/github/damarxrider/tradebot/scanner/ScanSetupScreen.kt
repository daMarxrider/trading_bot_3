// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalLayoutApi::class)

package io.github.damarxrider.tradebot.scanner

import io.github.damarxrider.tradebot.theme.screenBackground
import io.github.damarxrider.tradebot.ui.DialogTitle
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.AlertDialog
import io.github.damarxrider.tradebot.ui.Button
import io.github.damarxrider.tradebot.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import io.github.damarxrider.tradebot.ui.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.studies.ScreenBar
import io.github.damarxrider.tradebot.studies.checkForm
import io.github.damarxrider.tradebot.studies.paramLabel
import io.github.damarxrider.tradebot.studies.paramText
import io.github.damarxrider.tradebot.studies.rangeText
import io.github.damarxrider.tradebot.symbols.Watchlists
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.FilterChip
import io.github.damarxrider.tradebot.ui.SearchField
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.ScrollWithActions
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

/**
 * Mockup "Scanner" C: sources (the watchlists, switched on or off), indicator columns as chips, filters with a
 * switch each, the candle timeframe and the poll interval, then Start scanning. Edits are saved as they are made.
 */
@Composable
fun ScanSetupScreen(state: ScannerState, watchlists: Watchlists) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val setup = state.setup
    var editColumn by remember { mutableStateOf<ScanColumn?>(null) }
    var addingColumn by remember { mutableStateOf(false) }
    var editFilter by remember { mutableStateOf<ScanFilter?>(null) }
    var addingFilter by remember { mutableStateOf(false) }
    PlatformBackHandler(enabled = true) { state.setupOpen = false }

    Column(Modifier.fillMaxSize().screenBackground().windowInsetsPadding(WindowInsets.safeDrawing)) {
        ScreenBar(
            "Scan setup",
            lead = { TipIconButton(TbIcons.Back, "Back", "Back to the scan. Changes are kept.", { state.setupOpen = false }) },
            actions = {},
        )
        ScrollWithActions(Modifier.weight(1f), content = {
            SubHeader("Sources", tip = "The watchlists and indices to scan. All symbols of the switched-on ones are checked, each once.")
            var indexTab by remember { mutableStateOf(setup.activeIndices.isNotEmpty() && setup.activeLists(watchlists).isEmpty()) }
            io.github.damarxrider.tradebot.ui.FixedTabs(
                listOf("Watchlists", "Indices"), if (indexTab) 1 else 0, onSelect = { indexTab = it == 1 },
                tips = listOf("Your own watchlists.", "The largest members of market indices such as the S&P 500 or the DAX."),
            )
            val rows: List<Triple<String, String, String>> = if (indexTab) {
                io.github.damarxrider.tradebot.screener.IndexUniverses.map { u ->
                    Triple("$INDEX_PREFIX${u.id}", u.title, "${u.symbols.size} symbols" + if (u.note.isNotEmpty()) " · ${u.note}" else "")
                }
            } else {
                watchlists.lists.map { list -> Triple(list.name, list.name, if (list.entries.isEmpty()) "Empty watchlist" else "${list.entries.size} symbols") }
            }
            rows.forEach { (key, title, sub) ->
                val on = key in setup.sources
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .selectable(selected = on, role = Role.Switch, onClick = { state.changeSetup(setup.toggleSource(key)) })
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(title, color = colors.text, style = type.title)
                        Text(sub, color = colors.muted, style = type.secondary)
                    }
                    Switch(checked = on, onCheckedChange = null)
                }
            }

            SubHeader("Columns", tip = "Indicators computed for every symbol, one column each in the table. Their crosses and threshold alerts become signals.")
            FlowRow(
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                setup.columns.forEach { col ->
                    FilterChip(col.title, selected = true, onClick = { editColumn = col }, trailing = TbIcons.Close, tip = "${col.indicator.description}. Tap to change its inputs or remove it.")
                }
                FilterChip("Add", selected = false, onClick = { addingColumn = true }, trailing = TbIcons.Plus, tip = "Adds an indicator as a column.")
            }
            Text(
                "Tap a column to change its inputs or remove it. Crosses and other alerts of a column become signals.",
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                color = colors.muted,
                style = type.label,
            )

            SubHeader("Filters", tip = "Only symbols that pass every switched-on filter show in the table and the signals, such as RSI 14 below 30. Tap one to edit it.")
            setup.filters.forEach { f ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .selectable(selected = false, role = Role.Button, onClick = { editFilter = f })
                        .padding(start = 16.dp, end = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(TbIcons.Filter, contentDescription = null, tint = colors.muted)
                    Text(
                        f.title(setup.columns),
                        Modifier.weight(1f).padding(start = 14.dp),
                        color = colors.text,
                        style = type.body,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Tip(if (f.enabled) "On: symbols must pass this filter. Off keeps it for later." else "Off: the filter is kept but not applied.") {
                        Switch(checked = f.enabled, onCheckedChange = { state.changeSetup(setup.toggleFilter(f.key)) })
                    }
                }
            }
            Tip(
                if (setup.columns.isEmpty()) "Add a column first: filters compare a column's value." else "Adds a filter on a column: above, below, between or outside values.",
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                OutlinedButton(onClick = { addingFilter = true }, enabled = setup.columns.isNotEmpty()) {
                    Icon(TbIcons.Plus, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Add filter", style = type.tab)
                }
            }

            SubHeader("Candles", tip = "The candle size the indicators are computed on. Signals fire when a candle of this size closes.")
            FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Timeframe.entries.forEach { tf ->
                    FilterChip(tf.label, tf == setup.timeframe, onClick = { state.changeSetup(setup.copy(timeframe = tf)) }, tip = tf.tip)
                }
            }
            SubHeader("Interval", tip = "How often the scan checks all symbols again. Shorter catches signals sooner and uses more data.")
            FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SCAN_INTERVALS.forEach { m ->
                    FilterChip(
                        if (m == 1) "1 minute" else "$m minutes",
                        m == setup.intervalMinutes,
                        onClick = { state.changeSetup(setup.copy(intervalMinutes = m)) },
                        tip = "Checks every symbol again every ${if (m == 1) "minute" else "$m minutes"}.",
                    )
                }
            }
            Text(
                "The scan runs while the Scanner is on screen and the app is open. Signals fire on closed candles.",
                Modifier.padding(16.dp),
                color = colors.muted,
                style = type.label,
            )
        }) {
        val problem = setup.problem(watchlists)
        if (problem != null) {
            Text(problem, Modifier.padding(horizontal = 16.dp), color = colors.warn, style = type.secondary)
        }
        Button(
            onClick = {
                state.running = true
                state.setupOpen = false
            },
            enabled = problem == null,
            modifier = Modifier.fillMaxWidth().padding(16.dp).height(48.dp),
        ) {
            Icon(TbIcons.Scanner, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(if (state.running) "Back to the scan" else "Start scanning", style = type.tab)
        }
        }
    }

    if (addingColumn) {
        IndicatorPicker(
            onDismiss = { addingColumn = false },
            onPick = { id ->
                state.changeSetup(setup.addColumn(id))
                addingColumn = false
            },
        )
    }
    editColumn?.let { col ->
        ColumnDialog(
            col,
            onDismiss = { editColumn = null },
            onSave = { params, output ->
                state.changeSetup(setup.updateColumn(col.key, params, output))
                editColumn = null
            },
            onRemove = {
                state.changeSetup(setup.removeColumn(col.key))
                editColumn = null
            },
        )
    }
    if (addingFilter || editFilter != null) {
        FilterDialog(
            setup.columns,
            initial = editFilter,
            onDismiss = { addingFilter = false; editFilter = null },
            onSave = {
                state.changeSetup(setup.putFilter(it))
                addingFilter = false
                editFilter = null
            },
            onRemove = editFilter?.let { f ->
                {
                    state.changeSetup(setup.removeFilter(f.key))
                    editFilter = null
                }
            },
        )
    }
}

/** The scanner's indicators with a search box, name and description per row. */
@Composable
private fun IndicatorPicker(onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var query by remember { mutableStateOf("") }
    val shown = scanIndicators.filter {
        query.isBlank() || it.displayName.contains(query, ignoreCase = true) || it.id.contains(query, ignoreCase = true)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { DialogTitle("Add column") },
        text = {
            Column {
                SearchField(query, { query = it }, "Search indicators")
                LazyColumn(Modifier.heightIn(max = 360.dp).padding(top = 8.dp)) {
                    items(shown, key = { it.id }) { ind ->
                        Column(
                            Modifier.fillMaxWidth().selectable(selected = false, role = Role.Button, onClick = { onPick(ind.id) })
                                .padding(vertical = 8.dp),
                        ) {
                            Text(ind.displayName, color = colors.text, style = type.title)
                            if (ind.description.isNotBlank()) {
                                Text(ind.description, color = colors.muted, style = type.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** A column's inputs (checked as in the study form) and which output the table shows. */
@Composable
private fun ColumnDialog(
    column: ScanColumn,
    onDismiss: () -> Unit,
    onSave: (Map<String, Double>, String?) -> Unit,
    onRemove: () -> Unit,
) {
    val indicator = column.indicator
    val start = remember(column) { indicator.resolve(column.params) }
    var texts by remember(column) { mutableStateOf(indicator.params.associate { it.name to paramText(it, start[it.name]) }) }
    var output by remember(column) { mutableStateOf(column.shownOutput) }
    val form = checkForm(indicator, texts)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { DialogTitle(indicator.displayName) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                indicator.params.forEach { spec ->
                    val error = form.errors[spec.name]
                    OutlinedTextField(
                        value = texts[spec.name].orEmpty(),
                        onValueChange = { texts = texts + (spec.name to it.take(12)) },
                        label = { Text(paramLabel(spec)) },
                        singleLine = true,
                        isError = error != null,
                        supportingText = { Text(error ?: rangeText(spec), maxLines = 2) },
                        keyboardOptions = KeyboardOptions(keyboardType = if (spec.integer) KeyboardType.Number else KeyboardType.Decimal),
                    )
                }
                if (indicator.plotOutputs.size > 1) {
                    Text("Shown in the table", style = LocalTradebotType.current.label, color = LocalTradebotColors.current.muted)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        indicator.plotOutputs.forEach { o -> FilterChip(o, o == output, onClick = { output = o }, tip = "Show the indicator's $o line in the table and use it in filters.") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { form.params?.let { onSave(it, output) } }, enabled = form.params != null) { Text("Save") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onRemove) { Text("Remove", color = LocalTradebotColors.current.down) }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

/** Column, output, comparison and bounds of one filter. */
@Composable
private fun FilterDialog(
    columns: List<ScanColumn>,
    initial: ScanFilter?,
    onDismiss: () -> Unit,
    onSave: (ScanFilter) -> Unit,
    onRemove: (() -> Unit)?,
) {
    var column by remember { mutableStateOf(columns.firstOrNull { it.key == initial?.column } ?: columns.first()) }
    var output by remember { mutableStateOf(initial?.output ?: column.shownOutput) }
    var op by remember { mutableStateOf(initial?.op ?: FilterOp.Outside) }
    var lowText by remember { mutableStateOf(initial?.low?.let(::formatBound) ?: "30") }
    var highText by remember { mutableStateOf(initial?.high?.let(::formatBound) ?: "70") }
    fun number(text: String) = text.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }
    val low = number(lowText)
    val high = if (op.twoBounds) number(highText) else low
    val ordered = low != null && high != null && (!op.twoBounds || low < high)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { DialogTitle(if (initial == null) "Add filter" else "Edit filter") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Menu(column.title, columns.map { it.title }) {
                    column = columns[it]
                    output = column.shownOutput
                }
                // only the plotted outputs: the hidden ones are 0/1 alert series, which signals already cover
                val outputs = column.indicator.plotOutputs
                if (outputs.size > 1) Menu(output, outputs) { output = outputs[it] }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterOp.entries.forEach { o ->
                        FilterChip(o.label, o == op, onClick = { op = o }, tip = o.tip)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        lowText, { lowText = it.take(14) },
                        label = { Text(if (op.twoBounds) "Low" else "Value") },
                        singleLine = true,
                        isError = low == null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                    if (op.twoBounds) {
                        OutlinedTextField(
                            highText, { highText = it.take(14) },
                            label = { Text("High") },
                            singleLine = true,
                            isError = high == null || (low != null && high <= low),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (low != null && high != null && op.twoBounds && low >= high) {
                    Text("Low must be below high", color = LocalTradebotColors.current.down, style = LocalTradebotType.current.secondary)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (ordered) onSave(ScanFilter(initial?.key ?: -1, column.key, output, op, low!!, high!!, initial?.enabled ?: true))
                },
                enabled = ordered,
            ) { Text(if (initial == null) "Add" else "Save") }
        },
        dismissButton = {
            Row {
                if (onRemove != null) TextButton(onClick = onRemove) { Text("Remove", color = LocalTradebotColors.current.down) }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

@Composable
private fun Menu(value: String, options: List<String>, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text(value, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(TbIcons.ChevronDown, contentDescription = null, modifier = Modifier.size(18.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEachIndexed { i, o -> DropdownMenuItem(text = { Text(o) }, onClick = { onPick(i); open = false }) }
        }
    }
}
