// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.symbols

import io.github.damarxrider.tradebot.theme.solidSurface
import io.github.damarxrider.tradebot.ui.DialogTitle
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.AlertDialog
import io.github.damarxrider.tradebot.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.damarxrider.tradebot.data.SymbolInfo
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.SymbolRow
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.rememberPriceFlash
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

private val ROW_HEIGHT = 64.dp
private const val REMOVE_SHARE = 0.4f

/**
 * Mockup "symbols" B inside the info sheet: one tab per watchlist (+ to add one, long-press a tab to delete it),
 * rows with last price and 24 h change that update in place. Swipe a row left to remove it, long-press and drag to
 * reorder, tap to chart it.
 */
@Composable
fun WatchlistPanel(state: MarketsState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val lists = state.watchlists.lists
    val current = state.currentList.coerceIn(0, lists.lastIndex)
    Column(Modifier.fillMaxSize()) {
        ListTabs(state, current)
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp)) {
            Tip(
                "Tap a row to chart it. Long-press and drag to reorder; drag it left to remove it. Long-press a list's tab to rename or delete the list.",
                Modifier.weight(1f), "Symbol",
            ) { Text("Symbol", color = colors.muted, style = type.label) }
            Tip("The last price and its change: over the last 24 hours for crypto, since the previous close for stocks.", title = "Last · 24h") {
                Text("Last · 24h", color = colors.muted, style = type.label)
            }
        }
        state.quoteError?.let {
            Text("Prices not updated: $it", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.label, maxLines = 2)
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            ReorderableRows(state, current, lists[current].entries)
            if (lists[current].entries.isEmpty()) {
                Text(
                    "No symbols in ${lists[current].name} yet.",
                    Modifier.padding(16.dp),
                    color = colors.muted,
                    style = type.secondary,
                )
            }
            Tip("Search crypto, stocks, ETFs, forex and more, and add the symbol to ${lists[current].name}.", Modifier.padding(horizontal = 4.dp, vertical = 4.dp)) {
                TextButton(onClick = { state.openSearch(SearchTarget.Watchlist(current)) }) {
                    Icon(TbIcons.Plus, contentDescription = null, tint = colors.accent)
                    Spacer(Modifier.size(8.dp))
                    Text("Add symbol", color = colors.accent, style = type.tab)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ListTabs(state: MarketsState, current: Int) {
    val colors = LocalTradebotColors.current
    var creating by remember { mutableStateOf(false) }
    var menuFor by remember { mutableStateOf<Int?>(null) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(start = 8.dp)) {
            state.watchlists.lists.forEachIndexed { i, list ->
                val on = i == current
                Box {
                    Box(
                        Modifier.height(44.dp)
                            .combinedClickable(onClick = { state.currentList = i }, onLongClick = { menuFor = i })
                            .drawBehind {
                                if (on) {
                                    val h = 3.dp.toPx()
                                    drawRect(colors.tabRule, Offset(0f, size.height - h), Size(size.width, h))
                                }
                            }
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(list.name, color = if (on) colors.accent else colors.muted, style = LocalTradebotType.current.tab, maxLines = 1)
                    }
                    DropdownMenu(expanded = menuFor == i, onDismissRequest = { menuFor = null }) {
                        DropdownMenuItem(
                            text = { Text(if (state.watchlists.lists.size > 1) "Delete “${list.name}”" else "The last list can't be deleted") },
                            enabled = state.watchlists.lists.size > 1,
                            onClick = {
                                menuFor = null
                                state.editWatchlists { it.removeList(i) }
                            },
                        )
                    }
                }
            }
        }
        TipIconButton(TbIcons.Plus, "New watchlist", "Creates a new, empty watchlist.", { creating = true }, tint = colors.muted)
    }
    if (creating) NewListDialog(onDismiss = { creating = false }, onCreate = { name ->
        state.editWatchlists { it.addList(name) }
        state.currentList = state.watchlists.lists.lastIndex
        creating = false
    }, taken = state.watchlists.lists.map { it.name.lowercase() })
}

@Composable
private fun NewListDialog(onDismiss: () -> Unit, onCreate: (String) -> Unit, taken: List<String>) {
    var name by remember { mutableStateOf("") }
    val clean = name.trim()
    val problem = when {
        clean.isEmpty() -> null
        clean.lowercase() in taken -> "A list with this name exists"
        else -> null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { DialogTitle("New watchlist") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(30) },
                singleLine = true,
                label = { Text("Name") },
                isError = problem != null,
                supportingText = problem?.let { { Text(it) } },
            )
        },
        confirmButton = { TextButton(onClick = { onCreate(clean) }, enabled = clean.isNotEmpty() && problem == null) { Text("Create") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Rows that reorder under a long-press drag; the order is saved when the finger lifts. */
@Composable
private fun ReorderableRows(state: MarketsState, list: Int, entries: List<SymbolInfo>) {
    val rowPx = with(LocalDensity.current) { ROW_HEIGHT.toPx() }
    var order by remember(list, entries) { mutableStateOf(entries) }
    var dragged by remember(list) { mutableStateOf<String?>(null) }
    var dragStart by remember(list) { mutableIntStateOf(0) }
    var dragOffset by remember(list) { mutableFloatStateOf(0f) }

    fun finishDrag() {
        val symbol = dragged ?: return
        val to = order.indexOfFirst { it.symbol == symbol }
        dragged = null
        dragOffset = 0f
        if (to >= 0 && to != dragStart) state.editWatchlists { it.move(list, dragStart, to) }
    }

    order.forEachIndexed { index, info ->
        key(info.symbol) {
            val lifted = dragged == info.symbol
            WatchRow(
                info = info,
                state = state,
                onRemove = { state.editWatchlists { it.remove(list, info.symbol) } },
                onMove = { by ->
                    val to = (index + by).coerceIn(0, order.lastIndex)
                    if (to != index) state.editWatchlists { it.move(list, index, to) }
                },
                modifier = Modifier
                    .zIndex(if (lifted) 1f else 0f)
                    .graphicsLayer { translationY = if (lifted) dragOffset else 0f }
                    .then(if (lifted) Modifier.shadow(6.dp) else Modifier)
                    .pointerInput(list, info.symbol) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = {
                                dragged = info.symbol
                                dragStart = order.indexOfFirst { it.symbol == info.symbol }
                                dragOffset = 0f
                            },
                            onDrag = { change, amount ->
                                change.consume()
                                dragOffset += amount.y
                                val from = order.indexOfFirst { it.symbol == info.symbol }
                                val steps = (dragOffset / rowPx).roundToInt()
                                val to = (from + steps).coerceIn(0, order.lastIndex)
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

/**
 * One watchlist row. Dragging it left uncovers "Remove"; let go past 40 % of the width to remove it, earlier and it
 * slides back. Screen readers get Remove / Move up / Move down as actions instead of the gestures.
 */
@Composable
private fun WatchRow(
    info: SymbolInfo,
    state: MarketsState,
    onRemove: () -> Unit,
    onMove: (Int) -> Unit,
    modifier: Modifier,
) {
    val colors = LocalTradebotColors.current
    val scope = rememberCoroutineScope()
    val swipe = remember { Animatable(0f) }
    val quote = state.quotes[info.symbol]
    val flash = rememberPriceFlash(quote?.price)
    BoxWithConstraints(
        modifier.fillMaxWidth().height(ROW_HEIGHT).background(colors.surface).semantics {
            customActions = listOf(
                CustomAccessibilityAction("Remove") { onRemove(); true },
                CustomAccessibilityAction("Move up") { onMove(-1); true },
                CustomAccessibilityAction("Move down") { onMove(1); true },
            )
        },
    ) {
        val width = constraints.maxWidth.toFloat()
        if (swipe.value < 0f) {
            Row(
                Modifier.matchParentSize().background(colors.down).padding(end = 24.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(TbIcons.Trash, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
                Spacer(Modifier.size(8.dp))
                Text("Remove", color = Color.White, style = LocalTradebotType.current.tab)
            }
        }
        SymbolRow(
            info,
            quote,
            onClick = { state.chart(info) },
            flash = flash,
            modifier = Modifier
                .fillMaxSize()
                .offset { IntOffset(swipe.value.roundToInt(), 0) }
                // opaque only while it slides, over the red Remove; at rest the row below shows (Liquid's glass tint)
                .background(if (swipe.value < 0f) colors.solidSurface else Color.Transparent)
                .draggable(
                    rememberDraggableState { delta -> scope.launch { swipe.snapTo((swipe.value + delta).coerceIn(-width, 0f)) } },
                    Orientation.Horizontal,
                    onDragStopped = {
                        if (-swipe.value > width * REMOVE_SHARE) {
                            swipe.animateTo(-width)
                            onRemove()
                        } else {
                            swipe.animateTo(0f)
                        }
                    },
                ),
        )
    }
}
