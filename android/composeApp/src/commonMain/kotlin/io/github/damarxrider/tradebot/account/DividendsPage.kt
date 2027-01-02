// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.widthIn
import io.github.damarxrider.tradebot.ui.SymbolName
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.backtest.Big
import io.github.damarxrider.tradebot.backtest.ChipRow
import io.github.damarxrider.tradebot.backtest.KpiGrid
import io.github.damarxrider.tradebot.backtest.Legend
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.FundamentalsParser
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.ChangeText
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.formatFixed
import io.github.damarxrider.tradebot.ui.chartReadout
import io.github.damarxrider.tradebot.ui.drawReadout
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import io.github.damarxrider.tradebot.ui.Tip

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
private val SIGNS = mapOf("EUR" to "€", "USD" to "$", "GBP" to "£")

/** "€75.44", "$12.75", or "75.44 CHF". */
internal fun moneyIn(v: Double, currency: String): String = SIGNS[currency]?.let { it + money(v) } ?: "${money(v)} $currency".trimEnd()

private fun pct(v: Double?): String = v?.let { formatFixed(it * 100, 2) + " %" } ?: "—"

/**
 * The Dividends tab (#270, mockup A): income KPIs, the dividends received this year against last (by month or year),
 * the ex-dates of the next 90 days with the expected payments, and income and received per holding. [onOpenAt] opens a
 * symbol's chart at a date.
 */
@Composable
internal fun DividendsView(state: PortfolioState, onOpenSymbol: (String) -> Unit, onOpenAt: (String, Day) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val s = state.summary
    val today = state.today()
    val stocks = s?.holdings.orEmpty().filter { it.assetClass == AssetClass.Stock }
    val nexts = state.money.upcoming(upcoming(stocks.map { it.symbol to it.quantity }, state.snapshots, today, days = 366)).associateBy { it.symbol }
    var view by rememberSaveable { mutableIntStateOf(0) }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        // Overview | History | Growth (#270, the user's pick)
        ChipRow(
            listOf("Overview", "History", "Growth"), view,
            tips = listOf(
                "Yearly income, yields, what came in by month, and the next ex-dividend dates.",
                "Your dividends by month and by holding: what each stock and ETF paid, and what is still expected this year.",
                "How fast each holding's dividend grew over 5, 10 and 15 years, and a projection of your income.",
            ),
        ) { view = it }
        when (view) {
            1 -> HistoryView(state)
            2 -> GrowthView(state)
            else -> Overview(state, stocks, nexts, today, onOpenSymbol, onOpenAt)
        }
    }
}

@Composable
private fun Overview(
    state: PortfolioState,
    stocks: List<Holding>,
    nexts: Map<String, Upcoming>,
    today: Day,
    onOpenSymbol: (String) -> Unit,
    onOpenAt: (String, Day) -> Unit,
) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val s = state.summary
    Column {
        if (s != null) {
            KpiGrid(
                listOf<Pair<String, @Composable () -> Unit>>(
                    "Income per year (${state.currency})" to { Big(money(s.annualIncome)) },
                    "Current yield" to { Big(pct(s.currentYield)) },
                    "Trailing yield" to { Big(pct(s.annualYield)) },
                    "Yield on cost" to { Big(pct(s.yieldOnCost)) },
                ),
                tips = mapOf(
                    "Income per year (${state.currency})" to "What your current holdings pay in a year at their latest dividend rate, before tax.",
                    "Current yield" to "Income per year as a percent of the holdings' value today.",
                    "Trailing yield" to "The dividends paid over the last 12 months as a percent of today's value.",
                    "Yield on cost" to "Income per year as a percent of what you paid for the shares. It grows as dividends rise.",
                ),
            )
        }
        Received(state.shownDistributions, today)
        SubHeader("Upcoming", tip = "Ex-dividend dates in the next 90 days: own the shares before that day to get the payment. A dashed date is estimated from past payments.")
        val soon = nexts.values.filter { it.next.exDay.epochDay - today.epochDay <= 90 }.sortedBy { it.next.exDay }
        if (soon.isEmpty()) Text("No ex-dividend dates in the next 90 days.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
        soon.forEach { u -> UpcomingRow(u) { onOpenAt(u.symbol, u.next.exDay) } }
        if (stocks.isNotEmpty()) {
            SubHeader("Income per holding", tip = "What each stock pays you in a year at its latest rate, its yield, and its next ex-date. Tap one to chart it.")
            stocks.sortedByDescending { it.annualIncome }.forEach { h ->
                val n = nexts[h.symbol]?.next
                val next = n?.let { " · next ${it.exDay.day} ${MONTHS[it.exDay.month - 1]}" + if (it.estimated) "~" else "" }.orEmpty()
                Row(
                    Modifier.fillMaxWidth().clickable { onOpenSymbol(h.symbol) }.heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // ticker over name (#310); the yield and the next date go under the income at the right
                    SymbolName(h.symbol, Modifier.weight(1f))
                    Column(horizontalAlignment = Alignment.End, modifier = Modifier.padding(start = 8.dp).widthIn(max = 170.dp)) {
                        Text(money(h.annualIncome), color = colors.text, style = type.listPrice)
                        Text("${pct(h.currentYield)} yield$next", color = colors.muted, style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        val byHolding = receivedBy(state.shownDistributions, "holding")
        if (byHolding.isNotEmpty()) {
            SubHeader("Received per holding", tip = "Every dividend paid into your account by holding, after tax, from the broker's transaction export.")
            byHolding.forEach { r ->
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(r.key, color = colors.text, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${r.count} payment${if (r.count == 1) "" else "s"} · tax ${moneyIn(r.tax, r.currency)}", color = colors.muted, style = type.secondary)
                    }
                    Text(moneyIn(r.net, r.currency), color = colors.text, style = type.listPrice)
                }
            }
        }
    }
}

/** Received: net this year with its change against the same days of last year, and the bars by month or year. */
@Composable
private fun Received(dists: List<Distribution>, today: Day) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var by by rememberSaveable { mutableIntStateOf(0) }
    SubHeader("Received", tip = "Dividends paid into your account after tax. Touch a bar to read its amount.")
    if (dists.isEmpty()) {
        Text(
            "The dividends received come from Scalable Capital's transaction export: in the web broker, Transactions, Export CSV, then share it to tradebot, or use Import next to Scalable Capital on the Holdings tab.",
            Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary,
        )
        return
    }
    val (now, before) = receivedSoFar(dists, today)
    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("${money(now)} net in ${today.year}", color = colors.text, style = type.figure)
        if (before > 0) {
            Text("  ", style = type.figure)
            ChangeText((now / before - 1) * 100, decimals = 1, style = type.figure)
            Text(" vs ${today.year - 1}", color = colors.muted, style = type.figure)
        }
    }
    ChipRow(
        listOf("Month", "Year"), by,
        tips = listOf("This year by month, next to the same month last year.", "Every year since the first payment."),
    ) { by = it }
    val bars: List<Triple<String, Double, Double?>> = if (by == 0) {
        val months = receivedBy(dists, "month").groupBy { it.key }.mapValues { (_, rs) -> rs.sumOf { it.net } }
        (1..12).map { m ->
            val key = { y: Int -> "$y-${m.toString().padStart(2, '0')}" }
            Triple(MONTHS[m - 1].take(1), months[key(today.year)] ?: 0.0, months[key(today.year - 1)] ?: 0.0)
        }
    } else receivedBy(dists, "year").groupBy { it.key }.map { (y, rs) -> Triple(y, rs.sumOf { it.net }, null) }
    val top = bars.maxOf { maxOf(it.second, it.third ?: 0.0) }.takeIf { it > 0 } ?: 1.0
    val measurer = rememberTextMeasurer()
    var picked by remember(by, bars.size) { mutableStateOf<Int?>(null) }
    Canvas(
        Modifier.fillMaxWidth().height(130.dp).padding(horizontal = 16.dp, vertical = 6.dp)
            .chartReadout(bars.size, slots = true) { picked = it },
    ) {
        val gw = size.width / bars.size
        drawLine(colors.grid, Offset(0f, size.height), Offset(size.width, size.height))
        bars.forEachIndexed { i, (_, net, last) ->
            val two = last != null
            val bw = if (two) gw * 0.32f else gw * 0.56f
            val x0 = i * gw + (gw - if (two) bw * 2 + 2.dp.toPx() else bw) / 2
            fun bar(x: Float, v: Double, c: androidx.compose.ui.graphics.Color) {
                val h = (v / top * size.height * 0.95).toFloat()
                drawRoundRect(c, Offset(x, size.height - h), Size(bw, h), CornerRadius(2.dp.toPx()))
            }
            if (last != null) bar(x0, last, colors.outline)
            bar(if (two) x0 + bw + 2.dp.toPx() else x0, net, colors.accent)
        }
        picked?.let { i ->
            val (label, net, last) = bars[i]
            val lines = if (by == 0) {
                listOf(MONTHS[i] to null, "${today.year - 1}: ${money(last ?: 0.0)}" to colors.outline, "${today.year}: ${money(net)} net" to colors.accent)
            } else {
                listOf(label to null, "${money(net)} net" to colors.accent)
            }
            drawReadout((i + 0.5f) * gw, lines, measurer, type.label, colors)
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        bars.forEach { (label, _, _) -> Text(label, Modifier.weight(1f), color = colors.muted, style = type.label, textAlign = TextAlign.Center) }
    }
    Legend(if (by == 0) listOf("${today.year - 1}" to colors.outline, "${today.year}, net" to colors.accent) else listOf("Net" to colors.accent))
}

/** An upcoming dividend: a date tile (dashed when estimated), what, and the expected payment. */
@Composable
private fun UpcomingRow(u: Upcoming, onClick: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val n = u.next
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val shape = RoundedCornerShape(10.dp)
        Box(
            Modifier.width(48.dp).let {
                if (n.estimated) it.drawBehind {
                    drawRoundRect(colors.outline, style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))), cornerRadius = CornerRadius(10.dp.toPx()))
                } else it.border(1.dp, colors.border, shape)
            }.padding(vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(n.exDay.day.toString(), color = colors.text, style = type.title.copy(fontWeight = FontWeight.SemiBold))
                Text(MONTHS[n.exDay.month - 1] + if (n.estimated) "~" else "", color = colors.muted, style = type.label)
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            SymbolName(u.symbol)
            val per = n.perShare?.let { "${FundamentalsParser.formatG(it, 4)} ${u.currency} × ${FundamentalsParser.formatG(u.shares)}" } ?: "amount unknown"
            val pay = n.payDay?.let { "paid ${it.day} ${MONTHS[it.month - 1]}" } ?: if (n.estimated) "estimated" else "pay date not announced"
            Text("ex-dividend · $per · $pay", color = colors.muted, style = type.label, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(u.amount?.let { moneyIn(it, u.currency) } ?: "—", color = colors.text, style = type.listPrice)
            Text(if (n.estimated) "estimated" else "expected", color = colors.muted, style = type.label)
        }
    }
}
