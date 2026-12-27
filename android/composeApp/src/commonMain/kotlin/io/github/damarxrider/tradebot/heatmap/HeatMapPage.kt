// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.heatmap

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.chart.awaitForeground
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.theme.TradebotColors
import io.github.damarxrider.tradebot.theme.solidSurface
import io.github.damarxrider.tradebot.ui.BackgroundLoad
import io.github.damarxrider.tradebot.ui.DropdownMenu
import io.github.damarxrider.tradebot.ui.FilterChip
import io.github.damarxrider.tradebot.ui.ModalBottomSheet
import io.github.damarxrider.tradebot.ui.OutlinedButton
import io.github.damarxrider.tradebot.ui.PullSheet
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.Triangle
import io.github.damarxrider.tradebot.ui.keepSheetInPlace
import kotlin.math.abs
import kotlin.math.ln
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.delay

private val GAP = 2.dp
private const val LARGEST = 24f // a field's name, in sp
private const val SMALLEST = 11f

/** The colour of a field (desktop `Palette.fill`): opaque, the stronger the larger the change. */
internal fun fillOf(value: Double?, view: HeatView, colors: TradebotColors): Color {
    val way = direction(value, view.colour)
    val (top, share) = when {
        value == null -> colors.muted to 0.05
        view.colour == RATIO -> colors.accent to 0.22 + 0.22 * (ln(maxOf(value, 0.01)) / ln(3.0)).coerceIn(-1.0, 1.0) // the usual is 1
        way == 0 -> colors.muted to 0.12
        else -> (if (way > 0) colors.up else colors.down) to 0.10 + 0.40 * minOf(abs(value) * 100 / view.full, 1.0)
    }
    return top.copy(alpha = share.toFloat()).compositeOver(colors.solidSurface)
}

/** "up 0.7%": a figure for a screen reader. */
internal fun spoken(value: Double?, colour: String): String = when {
    value == null -> "no figure"
    colour == RATIO -> figureText(value, colour).removeSuffix("×") + " times the usual volume"
    else -> when (direction(value, colour)) { 1 -> "up "; -1 -> "down "; else -> "unchanged, " } + figureText(value, colour).trimStart('+', '−')
}

/** A figure with its triangle; the colour is only on the triangle, so the text reads on every field. */
@Composable
private fun Figure(value: Double?, colour: String, style: TextStyle, modifier: Modifier = Modifier, ink: Color = LocalTradebotColors.current.text) {
    val colors = LocalTradebotColors.current
    val way = direction(value, colour)
    Row(modifier.clearAndSetSemantics { contentDescription = spoken(value, colour) }, horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
        if (way != 0) Triangle(way > 0, if (way > 0) colors.up else colors.down)
        Text(if (value == null) "–" else figureText(value, colour), color = ink, style = style, maxLines = 1, softWrap = false)
    }
}

/**
 * The Heat map page (#452, the picked "Sectors first"): a large field for each sector with its change and the company that
 * moved it most. A tap opens one: the map of its companies over a sheet with the same ones ranked; Back returns. Coins
 * have no sectors and are one map.
 */
@Composable
fun HeatMapPage(state: HeatState, onOpenChart: (String) -> Unit, onOpenCompany: (String) -> Unit, onScreen: (String, List<String>) -> Unit, modifier: Modifier = Modifier) {
    val view = state.view
    var turn by remember { mutableIntStateOf(0) }
    var retry by remember { mutableStateOf(false) }
    BackgroundLoad("heatmap", view.kind, view.show, turn) { state.refresh(retry).also { retry = false } }
    LaunchedEffect(state) {
        while (true) {
            delay(1.minutes)
            awaitForeground()
            if (!state.loading) turn++ // new figures once the shown ones are old
        }
    }
    LaunchedEffect(view, state.open, state.loading, state.heat?.stamp) { if (!state.loading) state.loadChanges() }
    PlatformBackHandler(state.open != null) { state.openGroup(null) }
    Column(modifier) {
        Choices(state)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                state.tiles().isEmpty() -> Nothing(state) { retry = true; turn++ }
                state.overview -> Overview(state)
                else -> Opened(state, onOpenChart, onOpenCompany, onScreen)
            }
        }
    }
}

// -- choices --------------------------------------------------------------------------------------------------------
@Composable
private fun Choices(state: HeatState) {
    val view = state.view
    var picking by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Choice(view.kind.label, "Stocks, ETFs or coins.", HeatKind.entries.map { it.label }, view.kind.ordinal, selected = true) { state.choose(kind = HeatKind.entries[it]) }
        if (view.kind == HeatKind.Stocks) {
            FilterChip(view.showLabel, false, { picking = true }, trailing = TbIcons.ChevronDown, tip = "The whole world, an index or a country.")
        }
        val colours = colours(view.kind)
        Choice(colours.getValue(view.colour), "What the colour says: the change on the day or over a longer time, or the volume against the usual.",
            colours.values.toList(), colours.keys.indexOf(view.colour)) { state.choose(colour = colours.keys.elementAt(it)) }
        Choice(view.sizeLabel, "What makes a field large.",
            HeatSize.entries.map { view.copy(size = it).sizeLabel }, view.size.ordinal) { state.choose(size = HeatSize.entries[it]) }
    }
    if (picking) ShowSheet(view.show, { picking = false }) { state.choose(show = it); picking = false }
}

/** A chip that says what is chosen and opens the menu to change it. */
@Composable
private fun Choice(label: String, tip: String, options: List<String>, chosen: Int, selected: Boolean = false, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(label, selected, { open = true }, trailing = TbIcons.ChevronDown, tip = tip)
        DropdownMenu(open, { open = false }) {
            options.forEachIndexed { i, option ->
                DropdownMenuItem({ Text(option, style = LocalTradebotType.current.body) }, { open = false; onPick(i) }, Modifier.semantics { this.selected = i == chosen },
                    trailingIcon = if (i == chosen) ({ Icon(TbIcons.Check, contentDescription = null, tint = LocalTradebotColors.current.accent) }) else null)
            }
        }
    }
}

@androidx.compose.material3.ExperimentalMaterial3Api
@Composable
private fun sheetState() = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ShowSheet(chosen: String, onDismiss: () -> Unit, onPick: (String) -> Unit) = ModalBottomSheet(onDismiss, sheetState = sheetState()) {
    val colors = LocalTradebotColors.current
    LazyColumn(Modifier.keepSheetInPlace()) {
        fun rows(keys: Collection<String>) = items(keys.toList()) { key ->
            Row(
                Modifier.fillMaxWidth().selectable(key == chosen, role = Role.RadioButton) { onPick(key) }.heightIn(min = 48.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(SHOWS.getValue(key), Modifier.weight(1f), color = colors.text, style = LocalTradebotType.current.body)
                if (key == chosen) Icon(TbIcons.Check, contentDescription = null, tint = colors.accent)
            }
        }
        rows(listOf("world"))
        item { SubHeader("Indices", muted = true) }
        rows(INDICES.keys)
        item { SubHeader("Countries", muted = true) }
        rows(COUNTRIES.keys.map { "country:$it" })
    }
}

/** Loading, no answer, or an empty choice. */
@Composable
private fun Nothing(state: HeatState, onRetry: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val name = state.open?.let { groups(state.view.kind)[it] ?: "Other" }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
        when {
            state.heat != null && !state.loading && name != null -> {
                Text("${state.view.showLabel} has nothing in $name.", color = colors.muted, style = type.body, textAlign = TextAlign.Center)
                OutlinedButton({ state.openGroup(null) }) { Text(allOf(state.view.kind)) }
            }
            state.error.isNotEmpty() && !state.loading -> {
                Text("The figures can't be loaded. Check the connection and try again.", color = colors.muted, style = type.body, textAlign = TextAlign.Center)
                OutlinedButton(onRetry) { Text("Try again") }
            }
            else -> {
                CircularProgressIndicator()
                Text("Loading the figures", color = colors.muted, style = type.body, textAlign = TextAlign.Center)
            }
        }
    }
}

private fun allOf(kind: HeatKind) = if (kind == HeatKind.Etfs) "All kinds" else "All sectors"

// -- the sectors ----------------------------------------------------------------------------------------------------
@Composable
private fun Overview(state: HeatState) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val scale = LocalDensity.current.fontScale
    val room = maxHeight - 40.dp * scale // the note's first lines show under the map; the page scrolls to the rest
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        GroupMap(state.groupsShown(), state.view, room, tall = 68.dp) { state.openGroup(it) }
        Note(state)
    }
}

/** A field for each of [groups], each with room for its words, at least [height] high. Also the Start page's sectors, without [HeatGroup.most]. */
@Composable
internal fun GroupMap(groups: List<HeatGroup>, view: HeatView, height: Dp, tall: Dp, modifier: Modifier = Modifier, onOpen: (String) -> Unit) = BoxWithConstraints(modifier.fillMaxWidth()) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val scale = LocalDensity.current.fontScale
    val width = maxWidth
    val (fields, total) = remember(groups.map { it.size }, width, height, tall, scale) {
        roomyFields(groups.map { it.size }, (width + GAP).value, (height + GAP).value, 100 * scale + GAP.value, maxOf(tall.value * scale, 48f) + GAP.value)
    }
    Box(Modifier.fillMaxWidth().height((total.dp - GAP).coerceAtLeast(0.dp))) {
        groups.zip(fields).forEach { (g, f) ->
            val words = "${g.label}, ${spoken(g.change, view.colour)}" + if (g.most != null) ", most: ${g.most.name}" else ""
            Column(
                Modifier.at(f).background(fillOf(g.change, view, colors)).clickable(onClickLabel = "Show what is in it", role = Role.Button) { onOpen(g.key) }.clipToBounds().padding(horizontal = 4.dp)
                    .semantics(mergeDescendants = true) { contentDescription = words },
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
            ) {
                val quiet = Modifier.clearAndSetSemantics { }
                val size = nameSize(g.label, f.w / scale, f.h / scale).coerceAtLeast(12f)
                Text(g.label, quiet, color = colors.text, style = type.body.copy(fontWeight = FontWeight.SemiBold, fontSize = size.sp, lineHeight = (size * 1.25f).sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Box(quiet) { Figure(g.change, view.colour, type.figure) }
                if (g.most != null) Text("most: ${g.most.label}", quiet, color = colors.text.copy(alpha = 0.8f), style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private fun Modifier.at(f: Field): Modifier = offset(f.x.dp, f.y.dp).size((f.w.dp - GAP).coerceAtLeast(0.5.dp), (f.h.dp - GAP).coerceAtLeast(0.5.dp))

/** The size of a name in sp in a field of [w] x [h] sp. */
private fun nameSize(name: String, w: Float, h: Float): Float = minOf(LARGEST, w / (name.length * 0.66f + 1), h / 3)

@Composable
private fun Note(state: HeatState) = Text(
    state.note { formatTime(it, TimeStyle.DayClock) }, Modifier.fillMaxWidth().padding(vertical = 8.dp), color = LocalTradebotColors.current.muted, style = LocalTradebotType.current.label,
)

// -- one sector, or all coins ---------------------------------------------------------------------------------------
@Composable
private fun Opened(state: HeatState, onOpenChart: (String) -> Unit, onOpenCompany: (String) -> Unit, onScreen: (String, List<String>) -> Unit) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val scale = LocalDensity.current.fontScale
    val listWidth = minOf(340.dp * scale, maxWidth * 0.48f)
    val list = @Composable { RankedList(state, onScreen) }
    val head = @Composable { ListHead(state, onOpenChart, onOpenCompany) }
    if (maxWidth > maxHeight) { // on its side, or a tablet: the list beside the map
        Row(Modifier.fillMaxSize()) {
            CompanyMap(state, Modifier.weight(1f).fillMaxHeight().padding(start = 16.dp, end = 12.dp, bottom = 12.dp))
            VerticalDivider(color = LocalTradebotColors.current.border)
            Column(Modifier.width(listWidth).fillMaxHeight()) {
                Heading(state)
                head()
                list()
            }
        }
    } else {
        val rest = maxOf(maxHeight * 0.38f, minOf(150.dp * scale, maxHeight * 0.6f))
        Column(Modifier.fillMaxSize().padding(bottom = (rest + 12.dp).coerceAtMost(maxHeight))) {
            Heading(state)
            CompanyMap(state, Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp))
        }
        val stops = with(LocalDensity.current) { listOf(rest.toPx(), (maxHeight * 0.92f).toPx()) }
        PullSheet(stops, Modifier.align(Alignment.BottomCenter), head = { _, _ -> head() }) { list() }
    }
}

@Composable
private fun Heading(state: HeatState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val open = state.open
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        // with large text the change goes below the name, so that neither the name nor the way back is cut off
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Text(
                if (open == null) state.view.kind.label else groups(state.view.kind)[open] ?: "Other", Modifier.semantics { heading() },
                color = colors.titleInk, style = type.title.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Figure(mean(state.tiles(), state::figure), state.view.colour, type.figure, ink = colors.muted)
        }
        if (open != null) TextButton({ state.openGroup(null) }) {
            Text(allOf(state.view.kind), color = colors.accent, style = type.tab, maxLines = 1)
            Icon(TbIcons.ChevronRight, contentDescription = null, Modifier.size(18.dp), tint = colors.accent)
        }
    }
}

/** The companies, each as large as it is worth. Those too small for a name are in the list below, and a screen reader says them. */
@Composable
private fun CompanyMap(state: HeatState, modifier: Modifier) = BoxWithConstraints(modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val scale = LocalDensity.current.fontScale
    val view = state.view
    val tiles = state.tiles()
    val sized = remember(tiles, view) { tiles.filter { view.measure(it) > 0 }.sortedByDescending { view.measure(it) } }
    val fields = remember(sized, maxWidth, maxHeight) { squarify(sized.map { view.measure(it) }, (maxWidth + GAP).value.toDouble(), (maxHeight + GAP).value.toDouble()) }
    sized.zip(fields).forEach { (t, f) ->
        val value = state.figure(t)
        val on = t.symbol == state.marked
        Column(
            Modifier.at(f).background(fillOf(value, view, colors)).then(if (on) Modifier.border(2.dp, colors.accent) else Modifier)
                .selectable(on, role = Role.Button) { state.mark(t.symbol) }.clipToBounds()
                .semantics(mergeDescendants = true) { contentDescription = "${t.name}, ${spoken(value, view.colour)}" },
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
        ) {
            val w = f.w / scale // in sp, so that a larger system font gets larger words and fewer of them
            val h = f.h / scale
            val size = nameSize(t.label, w, h).coerceAtLeast(SMALLEST)
            if (t.label.length * size * 0.62f + 6 <= w && size * 1.3f + 2 <= h) {
                val quiet = Modifier.clearAndSetSemantics { }
                Text(t.label, quiet, color = colors.text, style = type.body.copy(fontWeight = FontWeight.SemiBold, fontSize = size.sp, lineHeight = (size * 1.25f).sp), maxLines = 1, softWrap = false)
                if (size * 1.25f + 20 <= h && w >= 62) Box(quiet) { Figure(value, view.colour, type.figure) }
            }
        }
    }
}

/** How many rose and fell, the order, and for a marked company the ways to its pages. */
@Composable
private fun ListHead(state: HeatState, onOpenChart: (String) -> Unit, onOpenCompany: (String) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(state.counts(), Modifier.weight(1f), color = colors.text, style = type.body.copy(fontWeight = FontWeight.SemiBold))
            Tip("Ranks the list by change or by size.") {
                TextButton({ state.order(!state.bySize) }) { Text(if (state.bySize) "By size" else "By change", color = colors.accent, style = type.tab, maxLines = 1) }
            }
        }
        val marked = state.tiles().firstOrNull { it.symbol == state.marked } ?: return@Column
        Column(Modifier.fillMaxWidth().background(colors.accentContainer).padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(marked.name, Modifier.weight(1f), color = colors.onAccentContainer, style = type.body.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Figure(state.figure(marked), state.view.colour, type.figure, ink = colors.onAccentContainer)
            }
            // the default ink and line are made for the page's ground, and are too faint on this one
            val ink = ButtonDefaults.outlinedButtonColors(contentColor = colors.onAccentContainer)
            val line = BorderStroke(1.dp, colors.onAccentContainer.copy(alpha = 0.6f))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ onOpenChart(marked.symbol) }, Modifier.weight(1f).heightIn(min = 48.dp), colors = ink, border = line) { Text("Chart", maxLines = 1) }
                OutlinedButton({ onOpenCompany(marked.symbol) }, Modifier.weight(1f).heightIn(min = 48.dp), colors = ink, border = line) { Text("Company page", maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
    }
}

@Composable
private fun RankedList(state: HeatState, onScreen: (String, List<String>) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val view = state.view
    val ranked = state.ranked()
    LazyColumn(Modifier.fillMaxSize()) {
        items(ranked, key = { it.symbol }) { t ->
            val on = t.symbol == state.marked
            Row(
                Modifier.fillMaxWidth().background(if (on) colors.accentContainer else Color.Transparent).selectable(on, role = Role.Button) { state.mark(t.symbol) }
                    .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(t.label, color = colors.text, style = type.body.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (t.name != t.label) Text(t.name, Modifier.weight(1f), color = colors.muted, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(moneyText(t.cap), color = colors.muted, style = type.figure, maxLines = 1)
                Figure(state.figure(t), view.colour, type.figure, Modifier.widthIn(min = 66.dp))
            }
            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.border)
        }
        item(key = "note") {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                if (ranked.isNotEmpty()) Tip("Takes these symbols to the Screener, where you choose the conditions.") {
                    TextButton({ onScreen(state.title(), ranked.map { it.symbol }) }) { Text("Open in Screener", color = colors.accent, style = type.tab) }
                }
                Note(state)
            }
        }
    }
}

// -- on the Start page ----------------------------------------------------------------------------------------------
/** The world's sectors as last loaded by the Heat map page; a tap opens one there. Nothing before that page was used. */
@Composable
fun WorldSectors(sectors: List<HeatSector>, at: Long, onOpen: (String?) -> Unit) {
    if (sectors.isEmpty()) return
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    SubHeader("World sectors", muted = true) { TextButton({ onOpen(null) }) { Text("Heat map", color = colors.accent, style = type.tab) } }
    GroupMap(sectors.map { HeatGroup(it.key, it.label, it.cap, it.change, null) }, HeatView(), 240.dp, tall = 48.dp, Modifier.padding(horizontal = 16.dp)) { onOpen(it) }
    Text("As of ${formatTime(at, TimeStyle.DayClock)}, from the Heat map page", Modifier.padding(horizontal = 16.dp, vertical = 6.dp), color = colors.muted, style = type.label)
}
