// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.studies

import io.github.damarxrider.tradebot.theme.solid
import io.github.damarxrider.tradebot.ui.DialogTitle
import io.github.damarxrider.tradebot.theme.solidSurface
import io.github.damarxrider.tradebot.theme.screenBackground
import io.github.damarxrider.tradebot.chart.ClearDrawingsDialog
import io.github.damarxrider.tradebot.chart.DrawingsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.AlertDialog
import io.github.damarxrider.tradebot.ui.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import io.github.damarxrider.tradebot.ui.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.chart.CandleChart
import io.github.damarxrider.tradebot.indicators.Category
import io.github.damarxrider.tradebot.indicators.Indicator
import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.caps
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.FilterChip
import io.github.damarxrider.tradebot.ui.SearchField
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.keepSheetInPlace
import kotlin.math.roundToInt
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

/** The sheet's chips: All, the registry's categories, and the saved loadouts ("Mine"). */
sealed interface StudyFilter {
    data object All : StudyFilter
    data class In(val category: Category) : StudyFilter
    data object Mine : StudyFilter
}

/** Indicators matching [query] (name, id or description) in [filter]'s category, by name. */
fun filterIndicators(query: String, filter: StudyFilter, from: List<Indicator> = chartIndicators): List<Indicator> {
    val q = query.trim()
    return from.filter { ind ->
        (filter !is StudyFilter.In || ind.category == filter.category) &&
            (q.isEmpty() || listOf(ind.displayName, ind.id, ind.description).any { it.contains(q, ignoreCase = true) })
    }.sortedBy { it.displayName.lowercase() }
}

private val ROW_HEIGHT = 64.dp

/**
 * Mockup "Indicators & signals" A: a tall bottom sheet with search and category chips. Tapping a row adds the
 * indicator with its defaults (the sheet stays open to add more); the gear opens the parameter form first.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StudySheet(state: StudiesState) {
    val colors = LocalTradebotColors.current
    var query by rememberSaveable { mutableStateOf("") }
    var filter by remember { mutableStateOf<StudyFilter>(StudyFilter.All) }
    val onChart = state.active.studies.map { it.indicatorId }.toSet()
    ModalBottomSheet(
        onDismissRequest = { state.sheetOpen = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.solidSurface,
        scrimColor = colors.scrim,
        dragHandle = {
            Spacer(Modifier.padding(top = 16.dp, bottom = 10.dp).size(32.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(colors.outline))
        },
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.92f).imePadding()) {
            SearchField(query, { query = it }, placeholder = "Search indicators", modifier = Modifier.padding(horizontal = 16.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip("All", selected = filter == StudyFilter.All, onClick = { filter = StudyFilter.All }, tip = "Every indicator, A to Z.")
                Category.entries.filter { c -> chartIndicators.any { it.category == c } }.forEach { c ->
                    FilterChip(c.label, selected = filter == StudyFilter.In(c), onClick = { filter = StudyFilter.In(c) }, tip = c.tip)
                }
                FilterChip(
                    "Mine", selected = filter == StudyFilter.Mine, onClick = { filter = StudyFilter.Mine },
                    tip = "Your saved loadouts: an indicator with the settings and colour you saved from its form.",
                )
            }
            LazyColumn(Modifier.weight(1f).keepSheetInPlace()) {
                if (filter == StudyFilter.Mine) {
                    val mine = state.loadouts.filter { query.isBlank() || it.name.contains(query.trim(), ignoreCase = true) }
                    if (mine.isEmpty()) {
                        item { SheetNote("No saved loadouts yet. Open an indicator's settings and tap Save to keep one here.") }
                    }
                    items(mine, key = { "loadout:" + it.name }) { l ->
                        val ind = Indicators[l.indicatorId]
                        StudyRow(
                            title = l.name,
                            subtitle = studyTitle(ind, l.params),
                            added = false,
                            onAdd = { state.edit { it.add(l.indicatorId, l.params, l.color) } },
                            trailing = {
                                TipIconButton(
                                    TbIcons.Trash, "Delete loadout ${l.name}", "Deletes this saved loadout. Charts that use it keep their indicator.",
                                    { state.deleteLoadout(l.name) }, tint = colors.muted,
                                )
                            },
                        )
                    }
                } else {
                    val shown = filterIndicators(query, filter)
                    if (shown.isEmpty()) item { SheetNote("No indicator matches “${query.trim()}”.") }
                    items(shown, key = { it.id }) { ind ->
                        StudyRow(
                            title = ind.displayName,
                            subtitle = "${ind.description} · ${if (ind.overlay) "on the price" else "own pane"}",
                            added = ind.id in onChart,
                            onAdd = { state.edit { it.add(ind.id) } },
                            trailing = {
                                TipIconButton(
                                    TbIcons.Settings, "${ind.displayName} settings",
                                    "Set the inputs, colour and line style before adding it, with a live preview. Tapping the row adds it with the defaults.",
                                    { state.openForm(FormTarget(ind.id, color = state.active.freeColor())) }, tint = colors.muted,
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

/** Mockup `.li`: plus (or a check once it is on the chart), title and subtitle, the action on the right. */
@Composable
private fun StudyRow(title: String, subtitle: String, added: Boolean, onAdd: () -> Unit, trailing: @Composable () -> Unit) = Tip(
    "$subtitle. Tap to add it to the chart.", Modifier.fillMaxWidth(), title,
) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = ROW_HEIGHT)
            .selectable(selected = added, role = Role.Button, onClick = onAdd)
            .semantics { contentDescription = if (added) "$title, on the chart. Tap to add another" else "Add $title" }
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(if (added) TbIcons.Check else TbIcons.Plus, contentDescription = null, tint = if (added) colors.accent else colors.muted, modifier = Modifier.size(24.dp))
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(title, color = colors.text, style = type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = colors.muted, style = type.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

@Composable
private fun SheetNote(text: String) {
    Text(
        text,
        Modifier.fillMaxWidth().padding(24.dp),
        color = LocalTradebotColors.current.muted,
        style = LocalTradebotType.current.secondary,
        textAlign = TextAlign.Center,
    )
}

/** Mockup `.tab.small`: 64 dp bar with a leading icon button, the title, and actions on the right. */
@Composable
internal fun ScreenBar(title: String, lead: @Composable () -> Unit, actions: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        lead()
        Text(
            LocalTradebotColors.current.caps(title),
            Modifier.weight(1f).padding(start = 4.dp),
            color = LocalTradebotColors.current.titleInk,
            style = LocalTradebotType.current.appBarTitle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        actions()
    }
}

/**
 * Mockup "Indicators & signals" B: full-screen form for one study. The mini chart previews the values as they are
 * typed (the last valid set while a field is wrong); each field shows its range and why a value is refused. Save
 * names a loadout for other charts; the button at the bottom puts the study on this chart.
 */
@Composable
fun StudyFormScreen(state: StudiesState, target: FormTarget) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val indicator = Indicators[target.indicatorId]
    val start = remember(target) { indicator.resolve(target.params) }
    var texts by remember(target) { mutableStateOf(indicator.params.associate { it.name to paramText(it, start[it.name]) }) }
    var color by remember(target) { mutableIntStateOf(target.color ?: state.active.freeColor()) }
    var width by remember(target) { mutableStateOf(target.width) }
    var dash by remember(target) { mutableStateOf(target.dash) }
    var naming by remember(target) { mutableStateOf(false) }
    val form = checkForm(indicator, texts)
    var lastValid by remember(target) { mutableStateOf(start.asMap()) }
    SideEffect { form.params?.let { lastValid = it } }
    PlatformBackHandler(enabled = true) { state.closeForm() }

    Column(Modifier.fillMaxSize().screenBackground().windowInsetsPadding(WindowInsets.safeDrawing)) {
        ScreenBar(
            indicator.displayName,
            lead = { TipIconButton(TbIcons.Close, "Close", "Closes the form without changing the chart.", { state.closeForm() }) },
            actions = {
                Tip("Saves these settings as a loadout under a name. It shows up under Mine in the indicator list, for any chart.") {
                    TextButton(onClick = { naming = true }, enabled = form.params != null) {
                        Text("Save", color = if (form.params != null) colors.accent else colors.muted, style = type.tab)
                    }
                }
            },
        )
        val inputs = @Composable { m: Modifier ->
            Column(m.verticalScroll(rememberScrollState()).imePadding()) {
                Text(indicator.description, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = colors.muted, style = type.secondary)
                SubHeader("Inputs", tip = "The indicator's settings, such as how many candles an average covers. The preview above follows as you type.")
                if (indicator.params.isEmpty()) {
                    Text("This indicator has no inputs.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
                }
                indicator.params.forEach { spec ->
                    val error = form.errors[spec.name]
                    OutlinedTextField(
                        value = texts[spec.name].orEmpty(),
                        onValueChange = { texts = texts + (spec.name to it.take(12)) },
                        label = { Text(paramLabel(spec)) },
                        singleLine = true,
                        isError = error != null,
                        supportingText = {
                            Text(error ?: listOf(rangeText(spec), spec.description).filter { it.isNotBlank() }.joinToString(" · "), maxLines = 2)
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = if (spec.integer) KeyboardType.Number else KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                    )
                }
                SubHeader("Style", tip = "Colour, line width and dash of the indicator's lines. Changes only the look, not the values.")
                ColourPicker(color, onPick = { color = it })
                // the desktop's style dialog (#52): width and dash; here for all of the study's lines
                val widths = listOf(1.0f to "Thin", DEFAULT_WIDTH to "Normal", 2.2f to "Thick", 3.2f to "Heavy")
                io.github.damarxrider.tradebot.backtest.ChipRow(widths.map { it.second }, widths.indexOfFirst { it.first == width }.let { if (it < 0) 1 else it }) { width = widths[it].first }
                val dashes = listOf<String?>(null, "dash", "dot")
                io.github.damarxrider.tradebot.backtest.ChipRow(listOf("Solid", "Dashed", "Dotted"), dashes.indexOf(dash).coerceAtLeast(0)) { dash = dashes[it] }
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(TbIcons.Layers, contentDescription = null, tint = colors.muted)
                    Column(Modifier.padding(start = 14.dp)) {
                        Text("Pane", color = colors.text, style = type.title)
                        Text(if (indicator.overlay) "On the price pane" else "Own pane below the chart", color = colors.muted, style = type.secondary)
                    }
                }
                Button(
                    onClick = { form.params?.let { state.apply(target, it, color, width, dash) } },
                    enabled = form.params != null,
                    modifier = Modifier.fillMaxWidth().padding(16.dp).height(48.dp),
                ) {
                    Text(if (target.editing != null) "Update chart" else "Add to chart", style = type.tab)
                }
            }
        }
        // on its side (#287) the preview and the inputs sit next to each other, else the preview takes the height
        if (io.github.damarxrider.tradebot.shell.windowIsCompactHeight()) {
            Row(Modifier.weight(1f).fillMaxWidth()) {
                StudyPreview(state, indicator.id, form.params ?: lastValid, color, width, dash, Modifier.weight(1f).fillMaxHeight())
                inputs(Modifier.weight(1f).fillMaxHeight())
            }
        } else {
            StudyPreview(state, indicator.id, form.params ?: lastValid, color, width, dash, Modifier.fillMaxWidth().height(201.dp))
            inputs(Modifier.weight(1f).fillMaxWidth())
        }
    }
    if (naming) {
        val params = form.params
        if (params == null) {
            naming = false
        } else {
            SaveLoadoutDialog(
                suggested = studyTitle(indicator, params),
                taken = state.loadouts.map { it.name },
                onDismiss = { naming = false },
                onSave = { name ->
                    state.saveLoadout(Loadout(name, indicator.id, nonDefault(indicator, params), color))
                    naming = false
                },
            )
        }
    }
}

/** The chart's candles with just this study, so a change shows before it is applied. */
@Composable
private fun StudyPreview(state: StudiesState, indicatorId: String, params: Map<String, Double>, color: Int, width: Float, dash: String?, modifier: Modifier) {
    val colors = LocalTradebotColors.current
    val candles = state.candles
    val study = Study(0, indicatorId, params, color, width = width, dash = dash)
    val layers = rememberStudyLayers(state.chart to state.timeframe, candles, study, colors, skeleton = { studySkeleton(listOf(study), colors) }) {
        renderStudies(listOf(study), candles, colors)
    }
    // one child for the caller's layout: a Row would otherwise give the full-width divider all the room
    Column(modifier) {
    Box(Modifier.weight(1f).fillMaxWidth().background(colors.surface), contentAlignment = Alignment.Center) {
        if (candles.isEmpty()) {
            Text("The preview appears once the chart has loaded.", color = colors.muted, style = LocalTradebotType.current.secondary)
        } else {
            CandleChart(
                candles = candles,
                timeframe = state.timeframe,
                resetKey = indicatorId,
                onCrosshair = {},
                modifier = Modifier.fillMaxSize(),
                overlays = layers.overlays,
                panes = layers.panes,
                paneShare = 0.45f,
            )
        }
    }
    Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
    }
}

/** The six series colours as 40 dp swatches; the chosen one has a ring. */
@Composable
private fun ColourPicker(selected: Int, onPick: (Int) -> Unit) {
    val colors = LocalTradebotColors.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        colors.series.forEachIndexed { i, c ->
            val on = i == selected
            Box(
                Modifier.size(48.dp).clip(CircleShape)
                    .selectable(selected = on, role = Role.RadioButton, onClick = { onPick(i) })
                    .semantics { contentDescription = "Line colour ${i + 1}" },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(32.dp)
                        .then(if (on) Modifier.border(2.dp, colors.text, CircleShape) else Modifier)
                        .padding(if (on) 4.dp else 0.dp)
                        .clip(CircleShape)
                        .background(c),
                )
            }
        }
    }
}

@Composable
private fun SaveLoadoutDialog(suggested: String, taken: List<String>, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var name by remember { mutableStateOf(suggested) }
    val clean = name.trim()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { DialogTitle("Save loadout") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(40) },
                singleLine = true,
                label = { Text("Name") },
                supportingText = { Text(if (clean in taken) "Replaces the loadout of this name" else "Find it under Mine when adding indicators") },
            )
        },
        confirmButton = { TextButton(onClick = { onSave(clean) }, enabled = clean.isNotEmpty()) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** "Overlay", "Pane 2" (the price is pane 1), "Hidden", or why it can't be drawn. */
fun studySubtitle(studies: List<Study>, study: Study, error: String?): String = when {
    error != null -> "Can't draw: $error"
    !study.visible -> "Hidden"
    study.indicator.overlay -> "Overlay"
    else -> "Pane ${1 + studies.filter { it.visible && !it.indicator.overlay }.indexOfFirst { it.key == study.key } + 1}"
}

/**
 * Mockup "Indicators & signals" C: the studies on this chart. Long-press and drag to reorder (overlays draw in
 * this order, panes stack in it), the eye hides one without losing its settings, tapping opens its form.
 */
@Composable
fun ActiveStudiesScreen(state: StudiesState, drawings: DrawingsState? = null, chart: io.github.damarxrider.tradebot.chart.ChartSettings? = null) {
    val colors = LocalTradebotColors.current
    var message by remember { mutableStateOf<String?>(null) }
    PlatformBackHandler(enabled = true) { state.listOpen = false }
    Column(Modifier.fillMaxSize().screenBackground().windowInsetsPadding(WindowInsets.safeDrawing)) {
        ScreenBar(
            "On this chart",
            lead = { TipIconButton(TbIcons.Back, "Back", "Back to the chart.", { state.listOpen = false }) },
            actions = {
                TipIconButton(TbIcons.Plus, "Add indicator", "Opens the indicator list to add another one.", { state.sheetOpen = true })
            },
        )
        val studies = state.active.studies
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            if (studies.isEmpty()) {
                SheetNote("No indicators on the chart. Tap + to add one; they stay when you switch symbol.")
            } else {
                SubHeader("Indicators", tip = "What this chart shows. Tap one to change its settings. Long-press and drag to reorder: overlays draw in this order and panes stack in it. The eye hides one and keeps its settings.")
                ReorderableStudies(state, studies)
            }
            SignalSection(state)
            LayoutsSection(state, chart) { message = it }
            if (drawings != null && drawings.items.isNotEmpty()) DrawingsRow(drawings)
        }
        message?.let { text ->
            androidx.compose.runtime.LaunchedEffect(text) { kotlinx.coroutines.delay(4000); message = null }
            Text(text, Modifier.fillMaxWidth().background(colors.solid(colors.surfaceTop)).padding(16.dp), color = colors.text, style = LocalTradebotType.current.secondary)
        }
    }
}

@Composable
private fun ReorderableStudies(state: StudiesState, studies: List<Study>) {
    val rowPx = with(LocalDensity.current) { ROW_HEIGHT.toPx() }
    var order by remember(studies) { mutableStateOf(studies) }
    var dragged by remember { mutableStateOf<Long?>(null) }
    var dragStart by remember { mutableIntStateOf(0) }
    var dragOffset by remember { mutableFloatStateOf(0f) }

    fun finishDrag() {
        val key = dragged ?: return
        val to = order.indexOfFirst { it.key == key }
        dragged = null
        dragOffset = 0f
        if (to >= 0 && to != dragStart) state.edit { it.move(dragStart, to) }
    }

    order.forEachIndexed { index, study ->
        key(study.key) {
            val lifted = dragged == study.key
            ActiveStudyRow(
                study = study,
                subtitle = studySubtitle(order, study, state.errors[study.key]),
                onOpen = { state.openForm(FormTarget(study.indicatorId, study.params, study.color, editing = study.key, width = study.width, dash = study.dash)) },
                onToggle = { state.edit { it.toggle(study.key) } },
                onRemove = { state.edit { it.remove(study.key) } },
                onMove = { by ->
                    val to = (index + by).coerceIn(0, order.lastIndex)
                    if (to != index) state.edit { it.move(index, to) }
                },
                modifier = Modifier
                    .zIndex(if (lifted) 1f else 0f)
                    .graphicsLayer { translationY = if (lifted) dragOffset else 0f }
                    .then(if (lifted) Modifier.shadow(6.dp) else Modifier)
                    // the row's own fill: Liquid's backdrop shows through at rest, a lifted row hides the rows it passes
                    .background(if (lifted || !LocalTradebotColors.current.liquid) LocalTradebotColors.current.solid(LocalTradebotColors.current.bg) else Color.Transparent)
                    .pointerInput(study.key) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = {
                                dragged = study.key
                                dragStart = order.indexOfFirst { it.key == study.key }
                                dragOffset = 0f
                            },
                            onDrag = { change, amount ->
                                change.consume()
                                dragOffset += amount.y
                                val from = order.indexOfFirst { it.key == study.key }
                                val to = (from + (dragOffset / rowPx).roundToInt()).coerceIn(0, order.lastIndex)
                                if (from >= 0 && to != from) {
                                    order = order.toMutableList().apply { add(to, removeAt(from)) }
                                    dragOffset -= (to - from) * rowPx
                                }
                            },
                            onDragEnd = { finishDrag() },
                            onDragCancel = { finishDrag() },
                        )
                    },
            )
        }
    }
}

@Composable
private fun ActiveStudyRow(
    study: Study,
    subtitle: String,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
    onRemove: () -> Unit,
    onMove: (Int) -> Unit,
    modifier: Modifier,
) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val title = study.title
    Row(
        modifier.fillMaxWidth().height(ROW_HEIGHT)
            .selectable(selected = false, role = Role.Button, onClick = onOpen)
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction("Move up") { onMove(-1); true },
                    CustomAccessibilityAction("Move down") { onMove(1); true },
                )
            }
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Swatch(colors.series[study.color.mod(colors.series.size)], 4.dp)
        Column(Modifier.weight(1f)) {
            Text(title, color = if (study.visible) colors.text else colors.muted, style = type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = colors.muted, style = type.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        // no tooltips in this row: long-press drags it (reorder)
        IconButton(onClick = onToggle) {
            Icon(
                if (study.visible) TbIcons.Eye else TbIcons.EyeOff,
                contentDescription = if (study.visible) "Hide $title" else "Show $title",
                tint = colors.muted,
            )
        }
        IconButton(onClick = onRemove) { Icon(TbIcons.Trash, contentDescription = "Remove $title", tint = colors.muted) }
    }
}

@Composable
private fun Swatch(color: Color, width: Dp) {
    Box(Modifier.width(width).height(28.dp).clip(RoundedCornerShape(2.dp)).background(color))
}

/** Mockup "Active studies" C: the drawings of this symbol in one row, with Clear. */
@Composable
private fun DrawingsRow(drawings: DrawingsState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var confirm by remember { mutableStateOf(false) }
    SubHeader("Drawings", tip = "Lines, zones and notes drawn on this symbol. They show on every timeframe.")
    Row(
        Modifier.fillMaxWidth().heightIn(min = ROW_HEIGHT).padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(TbIcons.Trend, contentDescription = null, tint = colors.muted, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(drawings.summary(), color = colors.text, style = type.title)
            Text("Saved with this symbol", color = colors.muted, style = type.secondary)
        }
        Tip("Deletes every drawing of this symbol, on all timeframes. Asks first.") {
            TextButton(onClick = { confirm = true }) { Text("Clear", color = colors.accent, style = type.tab) }
        }
    }
    if (confirm) {
        ClearDrawingsDialog(drawings.key, drawings.items.size, onConfirm = { drawings.clear(); confirm = false }, onDismiss = { confirm = false })
    }
}
