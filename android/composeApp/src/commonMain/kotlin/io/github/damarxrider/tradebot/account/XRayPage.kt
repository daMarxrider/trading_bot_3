// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.theme.TradebotColors
import io.github.damarxrider.tradebot.ui.BackgroundLoad
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlin.math.max
import kotlin.math.min

private const val MAX_FUNDS = 8
private val CELL = RoundedCornerShape(4.dp)

/** One decimal: the shares are minimums, so more would claim too much. */
private fun share(f: Double): String = formatFixed(f * 100, 1) + "%"

private fun contrast(a: Color, b: Color): Float {
    val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
    return (hi + 0.05f) / (lo + 0.05f)
}

/** The fill of an overlap cell, stronger the more is shared, and a readable ink on it (desktop `cell_colours`). */
internal fun overlapColours(c: TradebotColors, share: Double): Pair<Color, Color> {
    val base = c.surface.compositeOver(c.bg.copy(alpha = 1f))
    val fill = if (share > 0) lerp(base, c.accent.copy(alpha = 1f), 0.12f + 0.68f * min(1.0, share / 0.6).toFloat()) else base
    val inks = listOf(c.text, c.onAccent, Color.Black, Color.White)
    return fill to (inks.firstOrNull { contrast(it, fill) >= 4.5f } ?: inks.maxBy { contrast(it, fill) })
}

/** The X-ray tab (#421): a switch between the money flow and the overlap grid, as on the desktop. */
@Composable
internal fun XRayPage(state: PortfolioState, onOpenSymbol: (String) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val s = state.summary
    BackgroundLoad("xray", state, s, state.snapshots) { state.loadXRay() }
    val x = state.xray
    fun Modifier.message() = padding(16.dp)
    when {
        s == null -> return Text("Loading your holdings …", Modifier.message(), color = colors.muted, style = type.secondary)
        s.holdings.none { it.kind == "etf" } ->
            return Text("No funds in this portfolio. The X-ray looks inside ETFs.", Modifier.message(), color = colors.muted, style = type.secondary)
        x == null -> return Text("Looking inside your funds …", Modifier.message(), color = colors.muted, style = type.secondary)
    }
    x!!
    var view by rememberSaveable { mutableIntStateOf(0) }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            listOf("Money flow", "Overlap").forEachIndexed { i, label ->
                SegmentedButton(
                    selected = view == i, onClick = { view = i }, shape = SegmentedButtonDefaults.itemShape(i, 2), icon = {},
                    colors = SegmentedButtonDefaults.colors(
                        activeContainerColor = colors.accentContainer, activeContentColor = colors.onAccentContainer, inactiveContentColor = colors.text,
                    ),
                ) { Text(label) }
            }
        }
        Text("Looks inside ${share(x.seen)} of your stocks and funds.", Modifier.padding(horizontal = 16.dp), color = colors.text, style = type.secondary)
        Text(
            "Only each fund's largest holdings are known, so every share is a minimum.",
            Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp), color = colors.muted, style = type.label,
        )
        val failed = x.sources.filter { it.failed }
        if (failed.isNotEmpty()) {
            Text(
                "Not loaded: ${failed.joinToString { it.name }}. Open the tab again to retry.",
                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp), color = colors.warn, style = type.label,
            )
        }
        if (view == 0) MoneyFlow(x, onOpenSymbol) else Overlap(x, onOpenSymbol)
    }
}

/** Ribbons from the holdings to the companies. A tap traces a holding or a company and lists it below. */
@Composable
private fun MoneyFlow(x: XRay, onOpenSymbol: (String) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    // what is traced: a holding (left) or a company (right), by its place
    var from by remember(x) { mutableStateOf<Int?>(null) }
    var to by remember(x) { mutableStateOf<Int?>(null) }
    val name = type.label.copy(color = colors.text)
    val line = remember(name, density) { measurer.measure("Ag", name).size.height.toFloat() }
    val gap = with(density) { 6.dp.toPx() }
    val plan = remember(x, line, gap) { flowPlan(x, with(density) { 440.dp.toPx() }, 2 * line, max(line, with(density) { 24.dp.toPx() }), gap) }
    val top = x.companies.take(5).joinToString { "${it.name} ${share(it.value / x.total)}" }
    Canvas(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).height(with(density) { plan.height.toDp() })
            .semantics { contentDescription = "Money flow from your holdings into companies. Largest: $top." }
            .pointerInput(plan) {
                detectTapGestures { at ->
                    fun hit(nodes: List<FlowNode>) = nodes.indexOfFirst { at.y >= it.top - gap / 2 && at.y < it.top + it.row + gap / 2 }.takeIf { it >= 0 }
                    val leftHit = if (at.x < size.width * 0.4f) hit(plan.left) else null
                    val rightHit = if (at.x > size.width * 0.6f) hit(plan.right) else null
                    val again = (leftHit != null && leftHit == from) || (rightHit != null && rightHit == to)
                    from = leftHit.takeUnless { again }
                    to = rightHit.takeUnless { again }
                }
            },
    ) {
        val label = size.width * 0.29f
        val bar = 5.dp.toPx()
        val x1 = label + bar
        val x2 = size.width - label - bar
        val mid = (x1 + x2) / 2
        val idle = from == null && to == null
        fun colourOf(i: Int) = if (plan.left[i].sources.size == 1) colors.series[i % colors.series.size] else colors.muted
        for (r in plan.ribbons) {
            val on = (from == null || r.from == from) && (to == null || r.to == to)
            val alpha = if (plan.right[r.to].faint) (if (idle) 0.14f else if (on) 0.3f else 0.05f) else (if (idle) 0.5f else if (on) 0.85f else 0.1f)
            drawPath(
                Path().apply {
                    moveTo(x1, r.fromY)
                    cubicTo(mid, r.fromY, mid, r.toY, x2, r.toY)
                    lineTo(x2, r.toY + r.thickness)
                    cubicTo(mid, r.toY + r.thickness, mid, r.fromY + r.thickness, x1, r.fromY + r.thickness)
                    close()
                },
                colourOf(r.from).copy(alpha = alpha),
            )
        }
        fun text(value: String, style: TextStyle, left: Float, y: Float, width: Float) {
            if (width > 1) drawText(measurer.measure(value, style, TextOverflow.Ellipsis, softWrap = false, maxLines = 1, constraints = Constraints(maxWidth = width.toInt())), topLeft = Offset(left, y))
        }
        plan.left.forEachIndexed { i, n ->
            drawRect(colourOf(i), Offset(label, n.top), Size(bar, max(n.bar, 1f)))
            val lit = idle || from == i || plan.ribbons.any { it.from == i && it.to == to }
            text(n.name, name.copy(color = if (lit) colors.text else colors.muted), 0f, n.top, label - 6.dp.toPx())
            text(share(n.value / x.total), name.copy(color = colors.muted), 0f, n.top + line, label - 6.dp.toPx())
        }
        plan.right.forEachIndexed { j, n ->
            drawRect(if (n.faint) colors.muted else colors.text, Offset(x2, n.top), Size(bar, max(n.bar, 1f)))
            val lit = !n.faint && (idle || to == j || plan.ribbons.any { it.to == j && it.from == from })
            val style = name.copy(color = if (lit) colors.text else colors.muted)
            val value = measurer.measure(share(n.value / x.total), style)
            val y = n.top + (n.row - line) / 2
            val left = x2 + bar + 6.dp.toPx()
            drawText(value, topLeft = Offset(size.width - value.size.width, y))
            text(n.name, style, left, y, size.width - value.size.width - 4.dp.toPx() - left)
        }
    }
    val company = to?.let { plan.right.getOrNull(it) }
    val source = from?.let { plan.left.getOrNull(it) }
    when {
        company?.company != null -> CompanyDetail(x, company.company, onOpenSymbol)
        company != null -> Detail(if (company.faint) "The part of the funds whose holdings are not known." else "Companies too small for a row of their own.")
        source != null -> Detail(source.sources.joinToString("\n") { "${it.name}: ${money(it.value)}" })
        else -> Detail("Tap a holding or a company to trace its money.")
    }
}

@Composable
private fun Detail(text: String) =
    Text(text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = LocalTradebotColors.current.muted, style = LocalTradebotType.current.secondary)

/** A name with its figure at the end of the row. */
@Composable
private fun FigureRow(name: String, figure: String, modifier: Modifier = Modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f).padding(end = 12.dp), color = colors.text, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(figure, color = colors.text, style = type.figure)
    }
}

@Composable
private fun Heading(text: String) =
    Text(text, Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp), color = LocalTradebotColors.current.text, style = LocalTradebotType.current.title)

/** The money in a traced company, by the holding it comes through. */
@Composable
private fun CompanyDetail(x: XRay, c: XRayCompany, onOpenSymbol: (String) -> Unit) {
    Heading("${c.name}: at least ${money(c.value)}")
    x.sources.filter { it.symbol in c.parts }.forEach {
        FigureRow(if (it.fund) "Through ${it.name}" else "Held directly", money(c.parts.getValue(it.symbol)))
    }
    if (c.symbol.isNotEmpty()) TextButton(onClick = { onOpenSymbol(c.symbol) }, Modifier.padding(horizontal = 4.dp)) { Text("Open chart") }
}

/** How much every two funds share; a tapped pair lists its companies. The diagonal has each fund's part of the money. */
@Composable
private fun Overlap(x: XRay, onOpenSymbol: (String) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val funds = x.funds.take(MAX_FUNDS)
    if (funds.size < 2) return Detail("The overlap compares funds, and this portfolio has only one.")
    var pair by remember(x) { mutableStateOf(x.closestPair(funds)!!) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // as wide as the page allows; more funds than fit scroll sideways
        val left = Modifier.width(76.dp)
        val cell = Modifier.width(((maxWidth - 32.dp - 76.dp) / funds.size).coerceIn(56.dp, 96.dp))
        Column(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(left)
                funds.forEach { Text(it.symbol, cell.padding(2.dp), color = colors.muted, style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
            funds.forEach { a ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(a.symbol, left.padding(end = 8.dp), color = colors.text, style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    funds.forEach { b ->
                        if (a === b) {
                            Box(cell.height(48.dp).padding(1.dp).border(1.dp, colors.border, CELL), contentAlignment = Alignment.Center) {
                                Text(share(a.value / x.total), color = colors.muted, style = type.label, maxLines = 1)
                            }
                        } else {
                            val common = x.overlap(a.symbol, b.symbol)
                            val (fill, ink) = overlapColours(colors, common)
                            val on = pair == (a.symbol to b.symbol) || pair == (b.symbol to a.symbol)
                            Box(
                                cell.height(48.dp).padding(1.dp).background(fill, CELL)
                                    .border(if (on) 2.dp else 1.dp, if (on) colors.text else colors.border, CELL)
                                    .clickable { pair = a.symbol to b.symbol }
                                    .semantics(mergeDescendants = true) {
                                        selected = on
                                        contentDescription = "${a.name} and ${b.name}: at least ${share(common)} in common"
                                    },
                                contentAlignment = Alignment.Center,
                            ) { Text(if (common > 0) share(common) else "none", color = ink, style = type.label.copy(fontWeight = FontWeight.Medium), maxLines = 1) }
                        }
                    }
                }
            }
        }
    }
    Detail(
        "Each cell is the least two funds have in common. The muted diagonal is each fund's share of your money." +
            if (x.funds.size > MAX_FUNDS) " Your $MAX_FUNDS largest funds are shown." else "",
    )
    val (a, b) = pair
    val shared = x.shared(a, b)
    Heading("$a and $b")
    if (shared.isEmpty()) return Detail("Their largest holdings have no company in common.")
    FigureRow("Company", "$a / $b")
    shared.forEach { s ->
        val open = if (s.company.symbol.isEmpty()) Modifier else Modifier.clickable { onOpenSymbol(s.company.symbol) }
        FigureRow(s.company.name, "${share(s.a)} / ${share(s.b)}", open)
    }
}
