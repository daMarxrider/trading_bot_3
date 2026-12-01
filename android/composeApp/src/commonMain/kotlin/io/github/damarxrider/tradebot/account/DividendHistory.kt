// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import androidx.compose.foundation.Canvas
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

/**
 * History (#270): per year, what the shares held on each ex-date were entitled to (outlined) next to what the broker
 * paid (filled), sold securities included; the securities without dividend data are named.
 */
@Composable
internal fun HistoryView(state: PortfolioState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val changes = state.historyChanges
    if (changes.isEmpty()) {
        Text(
            "The history rebuilds the shares you held on each ex-date from the dates of your transactions: share Scalable Capital's transaction export (web broker, Transactions, Export CSV) to tradebot, or use Import next to Scalable Capital on the Holdings tab.",
            Modifier.padding(16.dp), color = colors.muted, style = type.secondary,
        )
        return
    }
    val tickers = state.tickersOf(changes.map { it.isin }.distinct())
    val ents = entitlements(changes, tickers, state.historySnapshots, state.today())
    val rows = history(ents, state.distributions)
    SubHeader(
        "Dividends by year",
        tip = "Outlined: what the shares you held on each ex-date were entitled to. Filled: what the broker paid after tax. A gap means tax, or a payment that never arrived. Touch a bar for the amounts.",
    )
    YearBars(
        rows.takeLast(10).map { Triple(it.year.toString().takeLast(2).let { y -> "'$y" }, it.entitled, it.receivedNet) },
        outlineName = "Entitled", filledName = "Received, net",
    )
    Legend(listOf("Entitled" to colors.accent.copy(alpha = 0.5f), "Received, net" to colors.accent))
    rows.reversed().forEach { r ->
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(r.year.toString(), color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium))
                Text("entitled ${money(r.entitled)}", color = colors.muted, style = type.secondary)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(money(r.receivedNet), color = colors.text, style = type.listPrice)
                Text("received, tax ${money(r.receivedGross - r.receivedNet)}", color = colors.muted, style = type.label)
            }
        }
    }
    val missing = unresolved(changes, tickers, state.historySnapshots)
    Text(
        "Entitled: Yahoo's dividend per share times the shares held the day before each ex-date, gross, in the listing's currency, sold securities included. Received: what the broker booked." +
            if (missing.isEmpty()) "" else " No dividend data for ${missing.joinToString()}: counted by what was received only.",
        Modifier.padding(16.dp), color = colors.muted, style = type.label,
    )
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
