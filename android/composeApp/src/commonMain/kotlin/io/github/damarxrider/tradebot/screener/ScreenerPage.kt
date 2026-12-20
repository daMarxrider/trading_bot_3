// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalTime::class)

package io.github.damarxrider.tradebot.screener

import io.github.damarxrider.tradebot.theme.panel
import io.github.damarxrider.tradebot.ui.DialogTitle
import io.github.damarxrider.tradebot.theme.screenBackground
import io.github.damarxrider.tradebot.ui.BackgroundLoad
import androidx.compose.foundation.background
import io.github.damarxrider.tradebot.theme.caps
import io.github.damarxrider.tradebot.ui.headerColor
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.AlertDialog
import io.github.damarxrider.tradebot.ui.Button
import io.github.damarxrider.tradebot.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import io.github.damarxrider.tradebot.ui.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.news.formatAge
import io.github.damarxrider.tradebot.news.rememberNow
import io.github.damarxrider.tradebot.studies.ScreenBar
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.ChangeText
import io.github.damarxrider.tradebot.ui.FilterChip
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.SymbolAvatar
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.formatPrice
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import io.github.damarxrider.tradebot.ui.ScrollWithActions
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

/**
 * The Screener page. Before the first run it shows the builder (mockup C) in place; after a run, the results as
 * mockup A's list with filter chips, or B's table (toggle in the chip row). The tune chip opens the builder as a full
 * screen ([ScreenBuilderScreen], drawn by the app over the shell). [universes] are the index lists plus the user's
 * watchlists; tapping a result opens it on the chart.
 */
@Composable
fun ScreenerPage(state: ScreenerState, universes: List<Universe>, onOpenSymbol: (String) -> Unit, modifier: Modifier = Modifier) {
    // The run goes on when the page is left (#331); Stop, which bumps stopRequest, replaces and so cancels it.
    BackgroundLoad("screener", state.runRequest, state.stopRequest) { state.runPending() }

    if (state.applied == null) {
        Box(modifier) {
            BuilderForm(state, universes, Modifier.fillMaxSize())
        }
        return
    }
    Box(modifier) {
        Column(Modifier.fillMaxSize()) {
            ResultChips(state)
            ResultStatus(state)
            if (state.view == ResultsView.Table) ResultTable(state, onOpenSymbol) else ResultList(state, onOpenSymbol)
        }
        RunButton(state, Modifier.align(Alignment.BottomEnd).padding(16.dp))
    }
}

/** Mockup C as a full screen over the results (the tune chip); close keeps the results as they were. */
@Composable
fun ScreenBuilderScreen(state: ScreenerState, universes: List<Universe>) {
    val colors = LocalTradebotColors.current
    PlatformBackHandler(enabled = true) { state.builderOpen = false }
    Column(Modifier.fillMaxSize().screenBackground().windowInsetsPadding(WindowInsets.safeDrawing)) {
        ScreenBar(
            "Edit screen",
            lead = {
                TipIconButton(TbIcons.Close, "Close", "Closes the editor. The results stay as they were until you run the screen again.", { state.builderOpen = false })
            },
            actions = {},
        )
        BuilderForm(state, universes, Modifier.weight(1f))
    }
}

/** Universe, preset, condition cards, logic, then Run pinned at the bottom. */
@Composable
private fun BuilderForm(state: ScreenerState, universes: List<Universe>, modifier: Modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val draft = state.draft
    var editing by remember { mutableStateOf<Int?>(null) } // index of the condition in the dialog; size = a new one
    Column(modifier) {
        ScrollWithActions(Modifier.weight(1f), content = {
            PickerField(
                label = "Universe",
                value = "${draft.universe.title} · ${draft.universe.symbols.size} " +
                    (if (draft.universe.note == "largest members") "largest members" else "symbols"),
                options = universes.map { u -> "${u.title} · ${u.symbols.size}" + if (u.note.isNotEmpty()) " (${u.note})" else "" },
                onPick = { state.draft = draft.copy(universe = universes[it]) },
                tip = "The symbols to screen: the largest members of a market index, or one of your watchlists.",
            )
            PickerField(
                label = "Preset",
                value = draft.preset ?: "Custom",
                options = Presets.map { it.name },
                onPick = { state.draft = draft.withPreset(Presets[it]) },
                tip = "Ready-made sets of conditions, such as oversold (RSI below 30) or an uptrend (close above SMA 50 above SMA 200). Picking one replaces the conditions below.",
            )
            SubHeader("Conditions", tip = "Each condition compares a column with a number or with another column, such as RSI 14 < 30 or Close > SMA 50. Tap one to edit it.")
            if (draft.conditions.isEmpty()) {
                Text(
                    "No conditions: every symbol in the universe is listed.",
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    color = colors.muted,
                    style = type.secondary,
                )
            }
            draft.conditions.forEachIndexed { i, condition ->
                ConditionCard(
                    badge = if (i == 0) "IF" else if (draft.logic == Logic.All) "AND" else "OR",
                    condition = condition,
                    onEdit = { editing = i },
                    onRemove = { state.draft = draft.edit(draft.conditions.filterIndexed { j, _ -> j != i }) },
                )
            }
            Tip("Adds a condition: pick a column, a comparison, and a number or another column.", Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { OutlinedButton(
                onClick = { editing = draft.conditions.size },
            ) {
                Icon(TbIcons.Plus, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Add condition", style = type.tab)
            } }
            SubHeader("Logic", tip = "Whether a symbol has to pass every condition or only one of them.")
            Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Logic.entries.forEach { logic ->
                    FilterChip(
                        logic.label, draft.logic == logic, onClick = { state.draft = draft.copy(logic = logic) },
                        tip = if (logic == Logic.All) "A symbol is listed only if it passes every condition (AND)." else "A symbol is listed if it passes at least one condition (OR).",
                    )
                }
            }
            Text(
                "Daily candles. Market cap and fundamentals filters are desktop only.",
                Modifier.padding(16.dp),
                color = colors.muted,
                style = type.secondary,
            )
        }) {
        Tip(RUN_TIP, Modifier.fillMaxWidth().padding(16.dp)) { Button(
            onClick = { state.requestRun() },
            enabled = draft.universe.symbols.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().height(48.dp),
        ) {
            Icon(TbIcons.Play, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text("Run screen", style = type.tab)
        } }
        }
    }
    editing?.let { index ->
        ConditionDialog(
            initial = draft.conditions.getOrNull(index),
            onDismiss = { editing = null },
            onSave = { c ->
                val list = draft.conditions.toMutableList()
                if (index < list.size) list[index] = c else list += c
                state.draft = draft.edit(list)
                editing = null
            },
        )
    }
}

/** Mockup `fld`: label over the value with a chevron; tapping opens a menu of [options]. */
@Composable
private fun PickerField(label: String, value: String, options: List<String>, onPick: (Int) -> Unit, tip: String? = null) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var open by remember { mutableStateOf(false) }
    Tip(tip, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), label) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(4.dp))
                .border(1.dp, colors.outline, RoundedCornerShape(4.dp))
                .selectable(selected = false, role = Role.DropdownList, onClick = { open = true })
                .padding(start = 16.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(label, color = colors.muted, style = type.label)
                Text(value, color = colors.text, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(TbIcons.ChevronDown, contentDescription = null, tint = colors.muted, modifier = Modifier.size(20.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEachIndexed { i, option ->
                DropdownMenuItem(text = { Text(option, style = type.body) }, onClick = { onPick(i); open = false })
            }
        }
    }
}

@Composable
private fun ConditionCard(badge: String, condition: Condition, onEdit: () -> Unit, onRemove: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.padding(horizontal = 16.dp, vertical = 4.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .panel(12.dp).border(1.dp, colors.border, RoundedCornerShape(12.dp))
            .selectable(selected = false, role = Role.Button, onClick = onEdit)
            .padding(start = 14.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            badge,
            Modifier.clip(RoundedCornerShape(4.dp)).background(if (badge == "IF") colors.surfaceTop else colors.accentContainer)
                .padding(horizontal = 6.dp, vertical = 2.dp),
            color = if (badge == "IF") colors.text else colors.onAccentContainer,
            style = type.label.copy(fontWeight = FontWeight.SemiBold),
        )
        Text(condition.label(), Modifier.weight(1f), color = colors.text, style = type.body)
        Box {
            TipIconButton(TbIcons.More, "Options for ${condition.label()}", "Edit or remove this condition.", { menu = true }, tint = colors.muted)
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Edit", style = type.body) }, onClick = { menu = false; onEdit() })
                DropdownMenuItem(text = { Text("Remove", style = type.body) }, onClick = { menu = false; onRemove() })
            }
        }
    }
}

/** Column, operator, then a number (in the column's unit) or another column. */
@Composable
private fun ConditionDialog(initial: Condition?, onDismiss: () -> Unit, onSave: (Condition) -> Unit) {
    val type = LocalTradebotType.current
    var column by remember { mutableStateOf(initial?.column ?: ScreenColumn.Rsi14) }
    var op by remember { mutableStateOf(initial?.op ?: Op.Gt) }
    var against by remember { mutableStateOf((initial?.operand as? Operand.Column)?.column) }
    var text by remember {
        mutableStateOf((initial?.operand as? Operand.Number)?.let { numberText(column.toInput(it.value)) } ?: "")
    }
    val number = text.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }
    val result = when {
        against != null -> Condition(column, op, Operand.Column(against!!))
        number != null -> Condition(column, op, Operand.Number(column.fromInput(number)))
        else -> null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { DialogTitle(if (initial == null) "Add condition" else "Edit condition") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Tip(column.tip, Modifier.fillMaxWidth(), column.title) {
                    MenuButton(column.title, ScreenColumn.entries.map { it.title }) { column = ScreenColumn.entries[it] }
                }
                MenuButton(op.shown, Op.entries.map { it.shown }) { op = Op.entries[it] }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip("Number", against == null, onClick = { against = null }, tip = "Compare with a fixed number, such as RSI 14 < 30.")
                    FilterChip("Column", against != null, onClick = { against = ScreenColumn.entries.first { it != column } }, tip = "Compare with another column of the same symbol, such as Close > SMA 200.")
                }
                if (against == null) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it.take(16) },
                        label = { Text("Value" + if (column.unit.isNotEmpty()) " (${column.unit})" else "") },
                        singleLine = true,
                        isError = text.isNotEmpty() && number == null,
                        supportingText = { if (text.isNotEmpty() && number == null) Text("Not a number") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    )
                } else {
                    MenuButton(against!!.title, ScreenColumn.entries.map { it.title }) { against = ScreenColumn.entries[it] }
                }
                result?.let { Text(it.label(), style = type.secondary) }
            }
        },
        confirmButton = {
            TextButton(onClick = { result?.let(onSave) }, enabled = result != null) { Text(if (initial == null) "Add" else "Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun MenuButton(value: String, options: List<String>, onPick: (Int) -> Unit) {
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

/** Mockup A's chip row: tune (opens the builder), the applied conditions (close removes one), the universe, view, sort. */
@Composable
private fun ResultChips(state: ScreenerState) {
    val spec = state.applied ?: return
    val type = LocalTradebotType.current
    var sortMenu by remember { mutableStateOf(false) }
    // The filter chips scroll; view and sort stay pinned on the right so they are always in reach.
    Row(Modifier.fillMaxWidth().padding(end = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    Row(
        Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(start = 16.dp, end = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Tip("Opens the screen editor: universe, preset, conditions and logic.", title = "Edit screen") {
            IconChip(TbIcons.Tune, "Edit screen") { state.editScreen() }
        }
        spec.conditions.forEach { c ->
            FilterChip(
                c.label(),
                selected = true,
                onClick = { state.removeCondition(c) },
                trailing = TbIcons.Close,
                modifier = Modifier.semantics { contentDescription = "${c.label()}. Tap to remove this filter." },
                tip = "A condition of this screen. Tap to remove it; the list updates without a new run.",
            )
        }
        FilterChip(
            spec.universe.title, selected = false, onClick = { state.editScreen() }, trailing = TbIcons.ChevronDown,
            tip = "The symbols screened: ${spec.universe.symbols.size}. Tap to pick another index or watchlist.",
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Tip(
            if (state.view == ResultsView.List) "Shows every column side by side in a table; tap a header to sort." else "Shows the results as a list with the main figures.",
            title = if (state.view == ResultsView.List) "Table" else "List",
        ) {
            IconChip(
                if (state.view == ResultsView.List) TbIcons.Grid else TbIcons.Menu,
                if (state.view == ResultsView.List) "Show as table" else "Show as list",
            ) { state.view = if (state.view == ResultsView.List) ResultsView.Table else ResultsView.List }
        }
        Box {
            Tip("Sorted by ${state.sortedBy.title}, ${if (state.descending) "highest" else "lowest"} first. Tap to pick another column; picking the same one flips the order.", title = "Sort") {
                IconChip(TbIcons.Sort, "Sort by ${state.sortedBy.title}") { sortMenu = true }
            }
            DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                ScreenColumn.entries.forEach { col ->
                    val arrow = if (col == state.sortedBy) (if (state.descending) "  ▾" else "  ▴") else ""
                    DropdownMenuItem(
                        text = { Text(col.title + arrow, style = type.body) },
                        onClick = { state.sortBy(col); sortMenu = false },
                    )
                }
            }
        }
    }
    }
}

@Composable
private fun IconChip(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, onClick: () -> Unit) {
    val colors = LocalTradebotColors.current
    Box(
        Modifier.size(width = 40.dp, height = 32.dp).clip(RoundedCornerShape(8.dp))
            .border(1.dp, colors.outline, RoundedCornerShape(8.dp))
            .selectable(selected = false, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = colors.text, modifier = Modifier.size(18.dp))
    }
}

/** "9 of 101 match · updated 3 min", the progress while running, and how many symbols had no data. */
@Composable
private fun ResultStatus(state: ScreenerState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val now by rememberNow()
    val progress = state.progress
    val total = state.applied?.universe?.symbols?.distinct()?.size ?: 0
    val parts = buildList {
        add("${state.results.size} of $total match")
        when {
            state.running && progress != null -> add("screening ${progress.done} of ${progress.total}")
            state.cancelled -> add("stopped early")
            else -> state.updatedAt?.let { add("updated " + formatAge(Instant.fromEpochMilliseconds(it), now)) }
        }
        if (progress != null && progress.failed > 0) add("${progress.failed} without data")
    }
    Text(parts.joinToString(" · "), Modifier.padding(horizontal = 16.dp, vertical = 6.dp), color = colors.muted, style = type.label)
    if (state.running && progress != null) {
        LinearProgressIndicator(progress = { progress.fraction }, modifier = Modifier.fillMaxWidth())
    }
}

/** The columns a result row shows under the symbol: those the screen filters on, else RSI and relative volume. */
internal fun detailColumns(spec: ScreenSpec): List<ScreenColumn> {
    val used = (spec.conditions.map { it.column } + spec.conditions.mapNotNull { (it.operand as? Operand.Column)?.column })
        .filter { it != ScreenColumn.Close && it != ScreenColumn.Change1d }
        .distinct()
    return used.ifEmpty { listOf(ScreenColumn.Rsi14, ScreenColumn.VolumeRatio) }.take(2)
}

@Composable
private fun EmptyResults(state: ScreenerState) {
    if (state.running) return
    Text(
        if (state.rows.isEmpty()) "No data for any symbol. Check the connection and run again." else "Nothing matches. Remove a filter or edit the screen.",
        Modifier.fillMaxWidth().padding(24.dp),
        color = LocalTradebotColors.current.muted,
        style = LocalTradebotType.current.secondary,
        textAlign = TextAlign.Center,
    )
}

/** Mockup A: avatar, symbol, the filtered columns; last price over the day's change on the right. */
@Composable
private fun ResultList(state: ScreenerState, onOpenSymbol: (String) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val results = state.results
    if (results.isEmpty()) return EmptyResults(state)
    val details = detailColumns(state.applied ?: return)
    LazyColumn(Modifier.fillMaxSize()) {
        items(results, key = { it.symbol }) { row ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 64.dp)
                    .selectable(selected = false, role = Role.Button, onClick = { onOpenSymbol(row.symbol) })
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                SymbolAvatar(row.symbol)
                Column(Modifier.weight(1f)) {
                    Text(row.symbol, color = colors.text, style = type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        details.joinToString(" · ") { "${it.label} ${it.format(row[it])}" },
                        color = colors.muted,
                        style = type.secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(formatPrice(row[ScreenColumn.Close]), color = colors.text, style = type.listPrice, maxLines = 1)
                    ChangeText(row[ScreenColumn.Change1d] * 100)
                }
            }
        }
        item { Spacer(Modifier.height(88.dp)) } // room for the Run button
    }
}

private val SYMBOL_WIDTH = 104.dp
private val CELL_WIDTH = 84.dp

/** Mockup B: the desktop columns; the symbol column stays put while the others scroll sideways together. */
@Composable
private fun ResultTable(state: ScreenerState, onOpenSymbol: (String) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val results = state.results
    if (results.isEmpty()) return EmptyResults(state)
    val columns = ScreenColumn.entries
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().background(colors.surface)) {
            HeaderCell("Symbol", null, state, SYMBOL_WIDTH, TextAlign.Start)
            Row(Modifier.horizontalScroll(scroll)) { columns.forEach { HeaderCell(it.label, it, state, CELL_WIDTH, TextAlign.End) } }
        }
        LazyColumn(Modifier.weight(1f)) {
            items(results, key = { it.symbol }) { row ->
                Row(
                    Modifier.fillMaxWidth().height(44.dp)
                        .selectable(selected = false, role = Role.Button, onClick = { onOpenSymbol(row.symbol) }),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        row.symbol,
                        Modifier.width(SYMBOL_WIDTH).padding(start = 16.dp, end = 4.dp),
                        color = colors.text,
                        style = type.body.copy(fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(Modifier.horizontalScroll(scroll)) {
                        columns.forEach { col ->
                            Box(Modifier.width(CELL_WIDTH).padding(end = 12.dp), contentAlignment = Alignment.CenterEnd) {
                                if (col.signed) {
                                    ChangeText(row[col] * 100, decimals = 1)
                                } else {
                                    Text(col.format(row[col]), color = colors.text, style = type.figure, maxLines = 1)
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.grid))
            }
            item {
                Text(
                    "Swipe the table sideways for more columns. Tap a header to sort.",
                    Modifier.padding(16.dp),
                    color = colors.muted,
                    style = type.label,
                )
            }
            item { Spacer(Modifier.height(72.dp)) }
        }
    }
}

@Composable
private fun HeaderCell(text: String, column: ScreenColumn?, state: ScreenerState, width: androidx.compose.ui.unit.Dp, align: TextAlign) {
    val colors = LocalTradebotColors.current
    val on = column != null && column == state.sortedBy
    val arrow = if (on) (if (state.descending) " ▾" else " ▴") else ""
    Tip(column?.let { "${it.tip} Tap to sort by it; again to flip the order." } ?: "Tap a row to chart the symbol.", title = column?.title ?: text) { Text(
        colors.caps(text) + arrow,
        Modifier.width(width).height(40.dp)
            .then(colors.headerFill?.let { Modifier.background(it) } ?: Modifier)
            .then(if (column != null) Modifier.selectable(selected = on, role = Role.Button, onClick = { state.sortBy(column) }) else Modifier)
            .padding(start = if (align == TextAlign.Start) 16.dp else 4.dp, end = 12.dp, top = 12.dp),
        color = headerColor(colors, on),
        style = LocalTradebotType.current.label.let { if (colors.edge != null) it.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold) else it },
        textAlign = align,
        maxLines = 1,
    ) }
}


private const val RUN_TIP = "Loads the daily candles of every symbol in the universe and lists those that pass. Large universes take a minute."

/** Run again with the same screen, or Stop while it runs. */
@Composable
private fun RunButton(state: ScreenerState, modifier: Modifier) {
    if (state.running) {
        Tip("Stops loading candles. The symbols checked so far stay in the list.", modifier) {
            ExtendedFloatingActionButton(
                onClick = { state.stop() },
                icon = { Icon(TbIcons.Stop, contentDescription = null) },
                text = { Text("Stop") },
            )
        }
    } else {
        Tip(RUN_TIP, modifier) {
            ExtendedFloatingActionButton(
                onClick = {
                    state.applied?.let { state.draft = it }
                    state.requestRun()
                },
                icon = { Icon(TbIcons.Play, contentDescription = null) },
                text = { Text("Run screen") },
            )
        }
    }
}
