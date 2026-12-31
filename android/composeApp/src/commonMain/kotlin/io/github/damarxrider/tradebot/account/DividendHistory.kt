// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.key
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import io.github.damarxrider.tradebot.ui.SymbolName
import io.github.damarxrider.tradebot.ui.formatFixed
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.backtest.ChipRow
import io.github.damarxrider.tradebot.backtest.Legend
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.FundamentalsParser
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.ChangeText
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.chartReadout
import io.github.damarxrider.tradebot.ui.drawReadout
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import io.github.damarxrider.tradebot.ui.Tip

/** Year bars: each (label, outlined value or null, filled value), labels under every [every]th bar. */
@Composable
private fun YearBars(
    bars: List<Triple<String, Double?, Double>>,
    every: Int = 1,
    /** The readout's names of the outlined and the filled value. */
    outlineName: String = "",
    filledName: String,
) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    if (bars.isEmpty()) return
    val top = bars.maxOf { maxOf(it.second ?: 0.0, it.third) }.takeIf { it > 0 } ?: 1.0
    val measurer = rememberTextMeasurer()
    var picked by remember(bars) { mutableStateOf<Int?>(null) }
    Canvas(
        Modifier.fillMaxWidth().height(140.dp).padding(horizontal = 16.dp, vertical = 6.dp)
            .chartReadout(bars.size, slots = true) { picked = it },
    ) {
        val gw = size.width / bars.size
        drawLine(colors.grid, Offset(0f, size.height), Offset(size.width, size.height))
        bars.forEachIndexed { i, (_, outline, filled) ->
            val two = outline != null
            val bw = if (two) gw * 0.32f else gw * 0.56f
            val x0 = i * gw + (gw - if (two) bw * 2 + 2.dp.toPx() else bw) / 2
            fun h(v: Double) = (v / top * size.height * 0.95).toFloat()
            if (outline != null) {
                val stroke = 1.5.dp.toPx()
                drawRoundRect(colors.accent, Offset(x0 + stroke / 2, size.height - h(outline) + stroke / 2), Size(bw - stroke, h(outline) - stroke), CornerRadius(2.dp.toPx()), style = Stroke(stroke))
            }
            val xf = if (two) x0 + bw + 2.dp.toPx() else x0
            drawRoundRect(colors.accent, Offset(xf, size.height - h(filled)), Size(bw, h(filled)), CornerRadius(2.dp.toPx()))
        }
        picked?.let { i ->
            val (label, outline, filled) = bars[i]
            val year = if (label.startsWith("'")) "20" + label.drop(1) else label
            val lines = listOfNotNull(
                year to null,
                outline?.let { "$outlineName: ${money(it)}" to colors.accent.copy(alpha = 0.5f) },
                "$filledName: ${money(filled)}" to colors.accent,
            )
            drawReadout((i + 0.5f) * gw, lines, measurer, type.label, colors)
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        bars.forEachIndexed { i, (label, _, _) ->
            Text(if (i % every == 0) label else "", Modifier.weight(1f), color = colors.muted, style = type.label, textAlign = TextAlign.Center, maxLines = 1)
        }
    }
}

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
private const val OTHERS = "Others"

/** The hatching of a payment still to come, in its holding's colour. */
private fun DrawScope.hatched(color: Color, at: Offset, size: Size) {
    val w = 1.dp.toPx()
    clipRect(at.x, at.y, at.x + size.width, at.y + size.height) {
        var x = at.x - size.height
        while (x < at.x + size.width) {
            drawLine(color, Offset(x, at.y + size.height), Offset(x + size.height, at.y), w)
            x += 5.dp.toPx()
        }
    }
    if (size.height > w && size.width > w) drawRect(color, Offset(at.x + w / 2, at.y + w / 2), Size(size.width - w, size.height - w), style = Stroke(w))
}

/**
 * A bar per month (per year without [year]) stacked by holding: paid filled, expected hatched, a line at the same month of the year
 * before. Holding a finger on it reads a bar out, a tap goes to [onPick].
 */
@Composable
private fun PaymentBars(
    parts: List<Pair<Int, Map<String, Pair<Double, Double>>>>,
    before: List<Double>,
    colours: Map<String, Color>,
    year: Int?,
    slot: Int?,
    onPick: (Int) -> Unit,
) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    if (parts.isEmpty()) return
    val top = maxOf(parts.maxOf { (_, p) -> p.values.sumOf { it.first + it.second } }, before.maxOrNull() ?: 0.0).takeIf { it > 0 } ?: 1.0
    val measurer = rememberTextMeasurer()
    var picked by remember(parts) { mutableStateOf<Int?>(null) }
    val name = { s: Int -> if (year != null) "${MONTHS[s - 1]} $year" else s.toString() }
    // the bars in one order everywhere: the holdings with a colour of their own, then the rest together
    fun stack(p: Map<String, Pair<Double, Double>>, due: Boolean): List<Pair<String, Double>> {
        fun v(x: Pair<Double, Double>) = if (due) x.second else x.first
        return (colours.keys.filter { it in p }.map { it to v(p.getValue(it)) } + (OTHERS to p.filterKeys { it !in colours }.values.sumOf(::v))).filter { it.second > 0 }
    }
    Canvas(
        Modifier.fillMaxWidth().height(200.dp).padding(horizontal = 16.dp, vertical = 6.dp)
            .semantics { contentDescription = parts.joinToString { (s, p) -> "${name(s)} ${money(p.values.sumOf { it.first + it.second })}" } }
            .chartReadout(parts.size, slots = true) { picked = it }
            // a tap picks a bar; holding or dragging only reads it out, and scrolling the page over it does neither
            .pointerInput(parts) { detectTapGestures { at -> onPick(parts[(at.x / size.width * parts.size).toInt().coerceIn(0, parts.size - 1)].first) } },
    ) {
        val gw = size.width / parts.size
        val bw = gw * 0.62f
        fun h(v: Double) = (v / top * size.height * 0.96).toFloat()
        drawLine(colors.grid, Offset(0f, size.height), Offset(size.width, size.height))
        parts.forEachIndexed { i, (s, p) ->
            if (s == slot) drawRect(colors.accent.copy(alpha = 0.14f), Offset(i * gw, 0f), Size(gw, size.height))
            val x = i * gw + (gw - bw) / 2
            var y = size.height
            for (due in listOf(false, true)) for ((key, v) in stack(p, due)) {
                val c = colours[key] ?: colors.muted
                y -= h(v)
                if (due) hatched(c, Offset(x, y), Size(bw, h(v)))
                else drawRect(c, Offset(x, y), Size(bw, maxOf(h(v) - 1.dp.toPx(), 1f))) // a hairline between two holdings
            }
            before.getOrNull(i)?.takeIf { it > 0 }?.let { v ->
                drawLine(colors.text, Offset(x - gw * 0.1f, size.height - h(v)), Offset(x + bw + gw * 0.1f, size.height - h(v)), 2.dp.toPx())
            }
        }
        picked?.let { i ->
            val (s, p) = parts[i]
            val rows = (stack(p, false).map { (k, v) -> "$k: ${money(v)}" to (colours[k] ?: colors.muted) } +
                stack(p, true).map { (k, v) -> "$k: ${money(v)} expected" to (colours[k] ?: colors.muted) })
            val total = "${name(s)}: ${money(p.values.sumOf { it.first + it.second })}" to null
            val last = before.getOrNull(i)?.takeIf { it > 0 }?.let { "${name(s).dropLast(4)}${year!! - 1}: ${money(it)}" to colors.text }
            drawReadout((i + 0.5f) * gw, listOfNotNull(total, *rows.take(8).toTypedArray(), last), measurer, type.label, colors)
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        val every = (parts.size + 11) / 12
        parts.forEachIndexed { i, (s, _) ->
            val label = if (year != null) MONTHS[s - 1].take(1) else if (parts.size > 6) "'" + s.toString().takeLast(2) else s.toString()
            Text(if (i % every == 0) label else "", Modifier.weight(1f), color = if (s == slot) colors.text else colors.muted, style = type.label, textAlign = TextAlign.Center, maxLines = 1)
        }
    }
}

/**
 * History: the dividends by month and by holding (#462). The bars of a year, then what each holding brought; a tapped month or
 * holding shows its single payments. Net and gross are what the broker booked, entitled what the shares held on each ex-date
 * were due, sold securities included (#270).
 */
@Composable
internal fun HistoryView(state: PortfolioState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val today = state.today()
    val changes = state.historyChanges
    val dists = state.shownDistributions
    val held = state.summary?.holdings.orEmpty().filter { it.assetClass == AssetClass.Stock }.map { it.symbol to it.quantity }
    // built again only when an input changed: every touch of the bars recomposes this page
    val (received, entitled) = remember(changes, state.distributions, state.money, state.snapshots, state.historySnapshots, held, today) {
        val ents = state.money.entitlements(state.historyEntitlements())
        val paid = receivedPayments(dists, state.tickersOf(dists.map { it.isin }.distinct()), ents)
        (paid + state.money.payments(expectedPayments(held, state.snapshots, paid, today), today)) to
            (entitledPayments(ents) + state.money.payments(expectedPayments(held, state.snapshots, emptyList(), today, byExDate = true), today))
    }
    val booked = received.any { !it.expected }
    val dated = entitled.any { !it.expected }
    if (!booked && !dated) {
        Text(
            "The history rebuilds the shares you held on each ex-date from the dates of your transactions: share Scalable Capital's transaction export (web broker, Transactions, Export CSV) to tradebot, or import it or a trades file (date, symbol, quantity) next to the broker on the Holdings tab.",
            Modifier.padding(16.dp), color = colors.muted, style = type.secondary,
        )
        return
    }
    var kind by rememberSaveable { mutableIntStateOf(0) } // net, gross, entitled
    var yearPicked by rememberSaveable { mutableStateOf(today.year.toString()) } // "" for all years
    var slot by rememberSaveable { mutableStateOf<Int?>(null) }
    var only by rememberSaveable { mutableStateOf<String?>(null) }
    val kinds = listOfNotNull(0.takeIf { booked }, 1.takeIf { booked }, 2.takeIf { dated })
    val shownKind = if (kind in kinds) kind else kinds.first()
    val gross = shownKind != 0
    val all = if (shownKind == 2) entitled else received
    val base = state.currency
    // the portfolio's currency, or the one most payments have when no rate is known at all
    val currency = if (all.any { it.currency == base }) base else all.groupingBy { it.currency }.eachCount().maxBy { it.value }.key
    val summed = all.filter { it.currency == currency }
    val years = (summed.map { it.day.year } + today.year).distinct().sortedDescending()
    val year = yearPicked.toIntOrNull()?.takeIf { it in years }
    val ps = summed.filter { only == null || it.key == only }
    // a holding keeps its colour in every year: by what it paid over all of them
    val ranked = payers(summed, null, today, true).map { it.key }
    val colours = ranked.zip(colors.series).toMap().let { m -> only?.takeIf { it !in m }?.let { m + (it to colors.accent) } ?: m }
    val parts = barParts(ps, year, gross)
    val before = if (year == null) emptyList() else barParts(ps, year - 1, gross).map { (_, p) -> p.values.sumOf { it.first } }
    val inYear = ps.filter { year == null || it.day.year == year }
    val paid = inYear.filter { !it.expected }.sumOf { it.amount(gross) }
    val due = inYear.filter { it.expected }.sumOf { it.amount(gross) }

    ChipRow(years.map { it.toString() } + "All", if (year == null) years.size else years.indexOf(year), tips = List(years.size) { null } + "Every year side by side.") {
        yearPicked = years.getOrNull(it)?.toString().orEmpty(); slot = null
    }
    ChipRow(
        kinds.map { listOf("Net", "Gross", "Entitled")[it] }, kinds.indexOf(shownKind),
        tips = kinds.map {
            listOf(
                "What reached your account, after tax.", "The same payments before tax.",
                "Before tax, by the shares you held on each ex-date, on that date: also what no broker's file has.",
            )[it]
        },
    ) { kind = kinds[it] }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(moneyIn(paid, currency), color = colors.text, style = type.title)
        val whenText = if (year == null) "in all years" else if (year == today.year) "so far in $year" else "in $year"
        val average = if (year == null) "" else " · ${money(paid / if (year == today.year) today.month else 12)} a month"
        Text("${if (shownKind == 2) "entitled" else "paid"} $whenText, ${if (gross) "before" else "after"} tax$average", color = colors.muted, style = type.secondary)
        val was = if (year == null) 0.0 else paidBefore(ps, year, today, gross)
        if (was > 0) Row(verticalAlignment = Alignment.CenterVertically) {
            ChangeText((paid / was - 1) * 100, decimals = 1, style = type.figure)
            Text(" against ${year!! - 1}" + if (year == today.year) " up to this day" else "", color = colors.muted, style = type.secondary)
        }
    }
    key(year, parts) { PaymentBars(parts, before, colours, year, slot) { slot = if (slot == it) null else it } }
    Legend(
        listOfNotNull(
            ("Hatched: expected, ${money(due)}" to colors.muted).takeIf { due > 0 },
            ("Line: ${(year ?: 0) - 1}" to colors.text).takeIf { before.any { it > 0 } },
            (OTHERS to colors.muted).takeIf { parts.any { (_, p) -> p.keys.any { it !in colours } } },
        ),
    )
    val scope = year?.toString() ?: "all years"
    if (only != null || slot != null) {
        val mine = inYear.filter { p -> slot == null || (if (year == null) p.day.year else p.day.month) == slot }.sortedByDescending { it.day }
        val at = slot?.let { if (year != null) "${MONTHS[it - 1]} $year" else it.toString() } ?: scope
        SubHeader(only?.let { "$it, $at" } ?: "Payments in $at") {
            Tip("Back to what every holding paid.") { TextButton(onClick = { slot = null; only = null }) { Text("All holdings", color = colors.accent) } }
        }
        if (mine.isEmpty()) Text("No dividends in $at.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
        mine.forEach { p -> PaymentRow(p, gross, currency, colours[p.key] ?: colors.muted) }
    } else {
        SubHeader("Who paid in $scope", tip = "What each stock and ETF brought, and its share of the total. Tap one for its single payments.")
        val rows = payers(ps, year, today, gross)
        val whole = rows.sumOf { (if (gross) it.gross else it.net) + it.expected }.takeIf { it > 0 } ?: 1.0
        rows.forEach { h -> PayerRow(h, gross, whole, currency, year != null, colours[h.key] ?: colors.muted) { only = h.key } }
    }
    val missing = if (shownKind == 2) state.historyUnresolved() else emptyList()
    val other = all.filter { it.currency != currency }.map { "${it.key} (${it.currency})" }.distinct().sorted()
    Text(
        listOfNotNull(
            if (shownKind == 2) "Entitled: Yahoo's dividend per share times the shares held the day before each ex-date, before tax and on the ex-date, sold securities included."
            else "What the broker booked, on the day it paid.",
            "No dividend data for ${missing.joinToString()}: not counted here.".takeIf { missing.isNotEmpty() },
            ("Expected: announced, or estimated from the usual gap" + if (gross) "." else ", after the tax rate of the holding's last payment.").takeIf { ps.any { it.expected } },
            "Without an exchange rate, not added in: ${other.joinToString()}.".takeIf { other.isNotEmpty() },
        ).joinToString(" "),
        Modifier.padding(16.dp), color = colors.muted, style = type.label,
    )
}

/** What a holding brought: its colour, how often it paid, its share as a bar, the amount and the change against the year before. */
@Composable
private fun PayerRow(h: Payer, gross: Boolean, whole: Double, currency: String, compare: Boolean, colour: Color, onClick: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val paid = if (gross) h.gross else h.net
    val share = (paid + h.expected) / whole
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.padding(end = 12.dp).size(10.dp).background(colour))
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            SymbolName(h.key, name = h.name.takeIf { it != h.key })
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).height(4.dp).background(colors.grid)) { Box(Modifier.fillMaxWidth(share.toFloat().coerceIn(0f, 1f)).height(4.dp).background(colour)) }
                Text("${formatFixed(share * 100, 0)} %", Modifier.padding(start = 8.dp), color = colors.muted, style = type.label)
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(moneyIn(paid, currency), color = colors.text, style = type.listPrice)
            if (compare && h.before > 0 && h.count > 0) ChangeText((paid / h.before - 1) * 100, decimals = 0, style = type.label)
            Text(
                "${h.count} payment${if (h.count == 1) "" else "s"}" + if (h.expected > 0) "\n${money(h.expected)} expected" else "",
                color = colors.muted, style = type.label, textAlign = TextAlign.End,
            )
        }
    }
}

/** One payment: the day, the shares and the dividend per share, the amount and its tax. */
@Composable
private fun PaymentRow(p: Payment, gross: Boolean, currency: String, colour: Color) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.padding(end = 12.dp).size(10.dp).background(colour))
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            SymbolName(p.key, name = p.name.takeIf { it != p.key })
            val per = if (p.shares != null && p.perShare != null) " · ${FundamentalsParser.formatG(p.shares)} × ${FundamentalsParser.formatG(p.perShare, 4)}" else ""
            Text("${p.day.day} ${MONTHS[p.day.month - 1]} ${p.day.year}$per", color = colors.muted, style = type.label)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(moneyIn(p.amount(gross), currency), color = colors.text, style = type.listPrice)
            val tax = if (p.tax > 0.005) "tax ${money(p.tax)}" else ""
            Text(listOf(if (p.expected) "expected" else "", tax).filter { it.isNotEmpty() }.joinToString(" · "), color = colors.muted, style = type.label)
        }
    }
}

/** A growth rate with its triangle and colour, or a dash. */
@Composable
private fun Rate(label: String, v: Double?) = Tip(
    "Average yearly growth of the dividend over the last ${label.removeSuffix("y")} years (CAGR). – when the history is shorter.",
    title = label,
) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Column(Modifier.width(66.dp), horizontalAlignment = Alignment.End) {
        Text(label, color = colors.muted, style = type.label)
        if (v == null) Text("–", color = colors.muted, style = type.figure) else ChangeText(v * 100, decimals = 1, style = type.figure)
    }
}

/**
 * Growth (#270): each holding's dividend per share since its first payment with the average yearly growth over 5, 10
 * and 15 years, the portfolio's income-weighted average, then the projection at those rates.
 */
@Composable
internal fun GrowthView(state: PortfolioState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val today = state.today()
    val stocks = state.summary?.holdings.orEmpty().filter { it.assetClass == AssetClass.Stock }
    val income = stocks.groupBy { it.symbol }.mapValues { (_, hs) -> hs.sumOf { it.annualIncome } }
    val growths = income.keys.mapNotNull { s -> state.snapshots[s]?.let { s to growth(it, today) } }.toMap()
    if (income.isEmpty()) {
        Text("Load the portfolio to see its dividend growth.", Modifier.padding(16.dp), color = colors.muted, style = type.secondary)
        return
    }
    SubHeader("Dividend growth", tip = "How fast each holding's dividend per share grew per year, from its payment history at Yahoo.")
    income.keys.sortedByDescending { income[it] }.forEach { s ->
        val g = growths[s]
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(s, color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
                val last = g?.dps?.keys?.maxOrNull()
                Text(
                    if (g == null || last == null) "no dividends" else "since ${g.dps.keys.min()}\n${FundamentalsParser.formatG(g.dps.getValue(last), 4)} in $last",
                    color = colors.muted, style = type.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            PERIODS.forEach { n -> Rate("${n}y", g?.rates?.get(n)) }
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Portfolio, by income", Modifier.weight(1f), color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium))
        PERIODS.forEach { n -> Rate("${n}y", averageGrowth(growths.values, income, n)) }
    }
    Projection(income, growths, today)
}

private val HORIZONS = listOf(5, 10, 20)

@Composable
private fun Projection(income: Map<String, Double>, growths: Map<String, Growth>, today: Day) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var period by rememberSaveable { mutableIntStateOf(1) } // 10 years
    var horizon by rememberSaveable { mutableIntStateOf(1) } // 10 years ahead
    SubHeader("Projection", tip = "Your yearly dividend income if every dividend keeps growing at its past average rate and you keep the shares you have. An estimate, not a forecast.")
    Text("Each dividend growing at its average of the last", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
    ChipRow(PERIODS.map { "$it years" }, period, tips = PERIODS.map { "Grow each dividend at its average rate of the last $it years." }) { period = it }
    ChipRow(HORIZONS.map { "$it years ahead" }, horizon, tips = HORIZONS.map { "Project $it years into the future." }) { horizon = it }
    val n = PERIODS[period]
    val (years, assumed) = projection(income, growths, n, HORIZONS[horizon], today)
    YearBars(years.map { Triple("'" + it.year.toString().takeLast(2), null, it.total) }, every = if (years.size > 10) 5 else 1, filledName = "Projected")
    val now = income.values.sum()
    val end = years.last()
    Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("${end.year}: ${money(end.total)} a year  ", color = colors.text, style = type.figure)
        if (now > 0) ChangeText((end.total / now - 1) * 100, decimals = 1, style = type.figure)
    }
    Text(
        (if (assumed.isEmpty()) "" else "Less than $n years of history, grown at the portfolio's average: ${assumed.joinToString()}. ") +
            "Arithmetic on past growth with today's holdings, not a forecast: companies cut dividends.",
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = colors.muted, style = type.label,
    )
}
