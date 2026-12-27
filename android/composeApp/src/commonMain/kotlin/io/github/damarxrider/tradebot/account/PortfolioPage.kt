// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.ui.rememberAppScope
import io.github.damarxrider.tradebot.ui.backgroundRunning
import io.github.damarxrider.tradebot.ui.BackgroundLoad
import androidx.compose.foundation.Canvas
import io.github.damarxrider.tradebot.symbols.rememberSymbolNames
import io.github.damarxrider.tradebot.ui.symbolChipTip
import io.github.damarxrider.tradebot.ui.SymbolName
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import io.github.damarxrider.tradebot.ui.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.backtest.BigChange
import io.github.damarxrider.tradebot.backtest.Big
import io.github.damarxrider.tradebot.backtest.ChipRow
import io.github.damarxrider.tradebot.backtest.KpiGrid
import io.github.damarxrider.tradebot.backtest.Legend
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.rememberOpenTextFile
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.SearchTarget
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.caps
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.ChangeText
import io.github.damarxrider.tradebot.ui.ScrollTabs
import io.github.damarxrider.tradebot.ui.LineChart
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.SymbolAvatar
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.formatAmount
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlinx.coroutines.launch
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

/** "+7,298" / "−1,204": a part of the total return, whole units, always signed. */
internal fun signed0(v: Double): String = (if (v < 0) "−" else "+") + money(kotlin.math.round(kotlin.math.abs(v))).substringBefore('.')

/** Money as the page shows it: "48,213.70". */
fun money(v: Double): String {
    val neg = v < 0
    val cents = kotlin.math.round(kotlin.math.abs(v) * 100).toLong()
    val whole = (cents / 100).toString().reversed().chunked(3).joinToString(",").reversed()
    return (if (neg) "−" else "") + whole + "." + (cents % 100).toString().padStart(2, '0')
}

/** The Portfolio page: holdings (mockup A), allocation (B), performance against a benchmark (C), dividends (#270). */
@Composable
fun PortfolioPage(
    state: PortfolioState,
    orders: OrderState,
    markets: MarketsState,
    onOpenSymbol: (String) -> Unit,
    modifier: Modifier = Modifier,
    onOpenAt: (String, Day) -> Unit = { symbol, _ -> onOpenSymbol(symbol) },
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val scope = rememberAppScope()
    // loaded in the app's scope (#331); wallets added or removed on the Wallets tab: the holdings and the performance follow
    val walletRevision = state.wallets?.revision ?: 0
    BackgroundLoad("portfolio", state, walletRevision) { if (state.summary == null || walletRevision > 0) state.load() }
    Column(modifier) {
        ScrollTabs(
            listOf("Holdings", "Allocation", "X-ray", "Performance", "Dividends", "Wallets"), tab, onSelect = { tab = it },
            tips = listOf(
                "What you own at every broker, with today's value, gains and the brokers' sync status.",
                "How your money is split, by holding or by asset class.",
                "The companies inside your funds, and how much the funds have in common.",
                "How the portfolio did against a benchmark over a period, its risk shares, and a rebalancing plan.",
                "Dividends received, coming up and expected, their history and growth.",
                "Crypto wallets you watch by their public address: balances in euro, the optional decoy queries and explorer keys.",
            ),
        )
        when (tab) {
            0 -> Holdings(state, orders, onOpenSymbol) { scope.launch { state.load(refreshWallets = true) } }
            1 -> Allocation(state)
            2 -> XRayPage(state, onOpenSymbol)
            3 -> PerformanceView(state, markets)
            4 -> DividendsView(state, onOpenSymbol, onOpenAt)
            else -> state.wallets?.let { io.github.damarxrider.tradebot.wallets.WalletsView(it, currency = state.currency, perEuro = state.eurToBase) }
        }
    }
}

@Composable
private fun Holdings(state: PortfolioState, orders: OrderState, onOpenSymbol: (String) -> Unit, reload: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val s = state.summary
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 12.dp), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                val brokers = s?.holdings?.map { it.broker }?.distinct()?.size ?: 0
                Text("Total (${state.currency}) · $brokers broker${if (brokers == 1) "" else "s"}", color = colors.muted, style = type.label)
                val shown = state.shown
                Text(money(shown.sumOf { it.value } + state.shownCash), color = colors.text, style = type.appBarTitle.copy(fontFamily = type.sans, fontWeight = FontWeight.SemiBold))
                val day = PortfolioSummary(shown).dayChange
                val total = shown.sumOf { it.value }
                if (total > 0 && day != 0.0) {
                    Tip("How much the holdings' value changed today, from the quotes' change since the previous close.", title = "Today") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ChangeText(day / (total - day) * 100, decimals = 2, style = type.secondary)
                            Text("  today · ${money(day)}", color = colors.muted, style = type.label)
                        }
                    }
                }
                // as Scalable's "since purchase" counts it (#282); for all brokers, as the export covers them
                val tr = state.totalReturn
                if (tr != null && state.brokerFilter == null) {
                    Tip(
                        "Total return since you bought: open gains, plus gains already taken by selling, plus dividends after tax. Counted as Scalable Capital counts it.",
                        title = "Since purchase",
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Since purchase  ", color = colors.muted, style = type.label)
                            ChangeText(tr.total, decimals = 2, suffix = "", style = type.secondary)
                        }
                    }
                    Text(
                        "${signed0(tr.unrealised)} open · ${signed0(tr.realised)} sold · ${signed0(tr.dividends)} dividends",
                        color = colors.muted, style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (state.loading) CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 2.dp)
            else TipIconButton(TbIcons.Refresh, "Refresh", "Loads the balances from every broker again and updates the prices.", reload)
        }
        val brokerIds = s?.holdings?.map { it.broker }?.distinct().orEmpty()
        if (brokerIds.size > 1) {
            val labels = listOf<String?>(null) + brokerIds
            ChipRow(
                labels.map { b -> b?.let { brokerTitle(it) } ?: "All" }, labels.indexOf(state.brokerFilter).coerceAtLeast(0),
                tips = labels.map { b -> b?.let { "Only the holdings at ${brokerTitle(it)}." } ?: "Holdings at every broker together." },
            ) { state.brokerFilter = labels[it] }
        }
        if (s != null && s.holdings.isEmpty() && !state.loading) {
            Text(
                "No holdings yet. Add an exchange's API keys in Settings, or import a holdings file for Scalable Capital or Trade Republic below.",
                Modifier.padding(16.dp), color = colors.muted, style = type.secondary,
            )
        }
        rememberSymbolNames(state.shown.map { PortfolioState.holdingSymbol(it) })
        state.shown.forEach { h ->
            Row(
                Modifier.fillMaxWidth().clickable { onOpenSymbol(PortfolioState.holdingSymbol(h)) }.heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SymbolAvatar(h.symbol)
                // ticker over the product's name (#310); the amount follows the ticker, cut first; the broker is the chip row's filter
                val ticker = androidx.compose.ui.text.buildAnnotatedString {
                    append(h.symbol)
                    withStyle(androidx.compose.ui.text.SpanStyle(color = colors.muted, fontWeight = FontWeight.Normal, fontSize = 12.sp)) {
                        append("  ${formatAmount(h.quantity)}")
                    }
                }
                SymbolName(PortfolioState.holdingSymbol(h), Modifier.weight(1f).padding(horizontal = 12.dp), ticker = ticker)
                // where the price came from (#273): in the tooltip, so the row stays as dense as it was
                val origin = if (h.source.isEmpty()) "" else "Price from ${h.source}." + (h.disagree?.let { " Sources disagree: $it." } ?: "")
                Tip(origin.ifEmpty { "The holding's value at the last price." }) {
                    Column(horizontalAlignment = Alignment.End) {
                        Text(money(h.value), color = if (h.disagree != null) colors.warn else colors.text, style = type.listPrice)
                        if (h.changePercent != null) ChangeText(h.changePercent, decimals = 2, style = type.secondary) else Text("–", color = colors.muted, style = type.secondary)
                    }
                }
            }
        }
        val disagree = state.shown.filter { it.disagree != null }
        if (disagree.isNotEmpty()) {
            Text(
                "Prices disagree for ${disagree.joinToString { "${it.symbol} (${it.disagree})" }}. The value uses the first.",
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.warn, style = type.label,
            )
        }
        if (state.shownCash > 0) {
            // money from sold securities waiting on the account (#309): a line like a holding, with no chart to open
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                SymbolAvatar(CASH)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(CASH, color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("On the account · ${brokerTitle(ManualBroker.Scalable.id)}", color = colors.muted, style = type.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(money(state.shownCash), color = colors.text, style = type.listPrice)
                    Text("–", color = colors.muted, style = type.secondary)
                }
            }
        }
        if (state.missing.isNotEmpty()) {
            Text("No price for ${state.missing.keys.joinToString()}: left out of the total.", Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.warn, style = type.label)
        }
        if (state.keys.connected.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.End) {
                Tip("Buy or sell on a connected exchange. Every order asks for your fingerprint, face or screen lock first.") {
                    OutlinedButton(onClick = { orders.start() }) { Text("New order") }
                }
            }
        }
        BrokersSection(state, reload)
    }
}

internal fun brokerTitle(id: String): String =
    if (id == io.github.damarxrider.tradebot.wallets.WALLETS_BROKER) "Wallets" else io.github.damarxrider.tradebot.brokers.BrokerKind.entries.firstOrNull { it.id == id }?.title ?: ManualBroker.entries.firstOrNull { it.id == id }?.title ?: id.ifEmpty { "Other" }

@Composable
private fun BrokersSection(state: PortfolioState, reload: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    SubHeader("Brokers", tip = "Where the holdings come from: exchanges through their API keys (Settings), brokers without an API through a holdings file you import.")
    state.sync.forEach { b ->
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
            Text(b.title, color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium))
            Text(b.text, color = if (b.failed) colors.warn else colors.muted, style = type.secondary)
        }
    }
    if (state.keys.connected.isEmpty()) {
        Text("Exchanges (Binance, KuCoin, Pionex): add their API keys in Settings.", Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.muted, style = type.secondary)
    }
    ManualBroker.entries.forEach { b ->
        var message by remember { mutableStateOf<String?>(null) }
        val open = rememberOpenTextFile { text ->
            if (text != null) {
                val route = state.onCsv
                if (route != null) route(text, b) // the import screen recognises holdings files and Scalable's export
                else {
                    message = state.importHoldings(b, text)
                    if (message == null) reload()
                }
            }
        }
        val has = state.holdingsText(b) != null
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(b.title, color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium))
                Text(if (has) "Holdings file imported" else "No trading API: import a holdings file", color = colors.muted, style = type.secondary)
            }
            if (has) Tip("Forgets the imported ${b.title} holdings.") { TextButton(onClick = { state.removeHoldings(b); reload() }) { Text("Remove", color = colors.down) } }
            Tip(
                "Pick a CSV file from ${b.title}: a holdings export, a trades file (date, symbol, quantity) that dates the shares for the dividend history, or Scalable Capital's transaction export, which also fills the journal and dividends." +
                    if (has) " Replaces the file imported before." else "",
            ) { TextButton(onClick = open) { Text(if (has) "Replace" else "Import") } }
        }
        message?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = colors.warn, style = type.label) }
    }
    Text(
        "A holdings file is a CSV with the columns symbol, quantity and optionally avg_cost (comma or semicolon), as on the desktop. Orders for these brokers are placed in their own apps.",
        Modifier.padding(16.dp), color = colors.muted, style = type.label,
    )
}

/** Mockup B: one donut at a time, by holding or by asset class, the legend doubling as the list. */
@Composable
private fun Allocation(state: PortfolioState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val s = state.summary ?: return
    Column(Modifier.verticalScroll(rememberScrollState())) {
        ChipRow(
            listOf("By holding", "By asset class"), if (state.byClass) 1 else 0,
            tips = listOf("Each holding's share of the total. The five largest get a slice each; the rest share one.", "Shares by kind: stocks, ETFs, crypto, cash and so on."),
        ) { state.byClass = it == 1 }
        val all = s.allocation(state.byClass)
        // the five largest get a colour each, the rest share one slice
        val top = all.take(5)
        val rest = all.drop(5).sumOf { it.second }
        val slices = top.mapIndexed { i, (k, w) -> Triple(if (state.byClass) KINDS[k] ?: k.replaceFirstChar { it.uppercase() } else k, w, colors.series[i % colors.series.size]) } +
            (if (rest > 0) listOf(Triple("Other", rest, colors.border)) else emptyList())
        Box(Modifier.fillMaxWidth().height(240.dp).padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(220.dp)) {
                var start = -90f
                val stroke = 34.dp.toPx()
                slices.forEach { (_, w, c) ->
                    val sweep = (w * 360).toFloat()
                    drawArc(c, start, maxOf(0f, sweep - 1.5f), false, topLeft = Offset(stroke / 2, stroke / 2), size = Size(size.width - stroke, size.height - stroke), style = Stroke(stroke))
                    start += sweep
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Total", color = colors.muted, style = type.label)
                Text(money(s.totalValue), color = colors.text, style = type.title.copy(fontWeight = FontWeight.Medium))
            }
        }
        rememberSymbolNames(if (state.byClass) emptyList() else top.map { it.first })
        slices.forEach { (label, w, c) ->
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).clip(RoundedCornerShape(3.dp)).background(c))
                // holdings are symbols: ticker over name (#310); asset classes and "Other" are plain labels
                if (state.byClass || label == "Other") Text(label, Modifier.weight(1f).padding(start = 12.dp), color = colors.text, style = type.body)
                else SymbolName(label, Modifier.weight(1f).padding(start = 12.dp))
                Text(formatFixed(w * 100, 1) + " %", color = colors.text, style = type.figure)
            }
        }
    }
}

/**
 * The performance chart's legend (#310): the portfolio's own line, then the benchmark as a symbol row, ticker over name.
 * [benchmarkLabel] replaces the ticker line when the line is not the benchmark itself ("Same money in IWDA.AS").
 */
@Composable
private fun PerformanceLegend(own: String, ownColor: androidx.compose.ui.graphics.Color, benchmark: String, benchmarkColor: androidx.compose.ui.graphics.Color, benchmarkLabel: String? = null) {
    val colors = LocalTradebotColors.current
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(width = 12.dp, height = 3.dp).background(ownColor))
            Text(own, Modifier.padding(start = 8.dp), color = colors.muted, style = LocalTradebotType.current.label)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(width = 12.dp, height = 3.dp).background(benchmarkColor))
            SymbolName(benchmark, Modifier.padding(start = 8.dp), ticker = benchmarkLabel?.let { androidx.compose.ui.text.AnnotatedString(it) })
        }
    }
}

/** A UTC [day] since 1970 as a date; from its noon, so that it is the same date in the phone's time zone. */
internal fun dateText(day: Long): String = formatTime(day * 86_400_000L + 12 * 3_600_000L, TimeStyle.Date)

/** Mockup C: value against a benchmark over a period, the gap in numbers, then risk shares and rebalancing. */
@Composable
private fun PerformanceView(state: PortfolioState, markets: MarketsState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val scope = rememberAppScope()
    BackgroundLoad("portfolio.analysis", state.benchmark, state.summary) { state.analyse() }
    val busy = backgroundRunning("portfolio.analysis")
    rememberSymbolNames(listOf(state.benchmark) + (state.risk?.map { it.symbol }.orEmpty()))
    Column(Modifier.verticalScroll(rememberScrollState())) {
        val labels = Period.entries.map { it.label } + "vs ${state.benchmark}"
        ChipRow(
            labels, state.period.ordinal,
            tips = Period.entries.map {
                when (it) {
                    Period.M1 -> "The last month."
                    Period.M3 -> "The last three months."
                    Period.Ytd -> "Since 1 January."
                    Period.Y1 -> "The last 12 months."
                    Period.All -> "Since your first trade."
                }
            } + listOfNotNull(symbolChipTip(state.benchmark), "Pick the benchmark to compare with, such as an index ETF. Now ${state.benchmark}.").joinToString("\n\n"),
        ) { i ->
            if (i < Period.entries.size) state.period = Period.entries[i]
            else markets.openSearch(SearchTarget.Pick("Benchmark") { state.chooseBenchmark(it.symbol) })
        }
        if (busy) CircularProgressIndicator(Modifier.padding(16.dp).size(24.dp), strokeWidth = 2.dp)
        val p = state.perf
        state.perfError?.let { Text(it, Modifier.padding(16.dp), color = colors.muted, style = type.secondary) }
        if (p != null) {
            val days = p.history.days
            val last = days.last()
            val from = periodStart(state.period.key, last) ?: days.first()
            val i0 = days.indexOfFirst { it >= from }.coerceAtLeast(0)
            val base = 1 + p.twr[i0]
            val mine = DoubleArray(days.size - i0) { ((1 + p.twr[i0 + it]) / base - 1) * 100 }
            val benchMap = p.bench.toMap()
            val bBase = benchMap.filterKeys { it <= days[i0] }.values.lastOrNull() ?: p.bench.firstOrNull()?.second
            var lastB = Double.NaN
            val theirs = DoubleArray(days.size - i0) { k -> benchMap[days[i0 + k]]?.let { lastB = it }; if (bBase == null || lastB.isNaN()) Double.NaN else ((1 + lastB) / (1 + bBase) - 1) * 100 }
            // #276: Value compares the money with every deposit invested in the benchmark on its day
            var valueView by remember { mutableStateOf(false) }
            // computed off the main thread (#359); the last period's figures stay until the new ones are ready
            var restartedNow by remember { mutableStateOf<Performance?>(null) }
            LaunchedEffect(p, state.period) { restartedNow = state.performanceFor(state.period) }
            val restarted = restartedNow
            ChipRow(
                listOf("Return", "Value"), if (valueView) 1 else 0,
                tips = listOf(
                    "Time-weighted return in percent, so deposits and withdrawals don't count as gains. Compares your picks with the benchmark.",
                    "The portfolio's value in money against what the same deposits, each invested in ${state.benchmark} on its day, would be worth now.",
                ),
            ) { valueView = it == 1 }
            if (valueView && restarted != null && restarted.shadow.isNotEmpty()) {
                PerformanceLegend("Portfolio", colors.series[3], state.benchmark, colors.muted, "Same money in ${state.benchmark}")
                LineChart(
                    listOf(restarted.history.total to colors.series[3], restarted.shadow to colors.muted),
                    Modifier.fillMaxWidth().height(190.dp), description = "Portfolio value against the same money in ${state.benchmark}", dashed = setOf(1),
                    names = listOf("Portfolio", state.benchmark),
                    xLabel = { k -> restarted.history.days.getOrNull(k)?.let(::dateText) ?: "" }, valueText = ::money,
                )
            } else {
                PerformanceLegend("Portfolio (time-weighted)", colors.series[3], state.benchmark, colors.muted)
                LineChart(
                    listOf(mine to colors.series[3], theirs to colors.muted), Modifier.fillMaxWidth().height(190.dp),
                    description = "Portfolio return against ${state.benchmark}", dashed = setOf(1),
                    names = listOf("Portfolio", state.benchmark),
                    xLabel = { k -> days.getOrNull(i0 + k)?.let(::dateText) ?: "" },
                    valueText = { (if (it >= 0) "+" else "−") + formatFixed(kotlin.math.abs(it), 1) + " %" },
                )
            }
            val pr = mine.last() / 100
            val br = theirs.lastOrNull { !it.isNaN() }?.div(100)
            KpiGrid(
                listOf<Pair<String, @Composable () -> Unit>>(
                    "Portfolio ${state.period.label}" to { BigChange(pr) },
                    "Benchmark ${state.period.label}" to { if (br != null) BigChange(br) else Big("—") },
                    "Difference" to { if (br != null) ChangeText((pr - br) * 100, decimals = 1, suffix = " pp", style = type.title.copy(fontWeight = FontWeight.SemiBold)) else Big("—") },
                    "Money-weighted, a year" to { p.summary.mwrAnnual?.let { BigChange(it) } ?: Big("—") },
                    "Invested" to { Big(money(p.summary.invested)) },
                ) + (p.summary.cash?.let { c -> listOf<Pair<String, @Composable () -> Unit>>("Cash" to { Big(money(c)) }) } ?: emptyList()) + listOf<Pair<String, @Composable () -> Unit>>(
                    "Profit" to { ChangeText(p.summary.profit, decimals = 2, suffix = "", style = type.title.copy(fontWeight = FontWeight.SemiBold)) },
                ) + restarted?.summary?.shadow.let { shadow ->
                    val s = restarted?.summary
                    if (shadow == null || s == null) emptyList() else listOf<Pair<String, @Composable () -> Unit>>(
                        "Same money in ${state.benchmark}" to { Big(money(shadow)) },
                        "Ahead of it" to { ChangeText(s.ahead ?: 0.0, decimals = 2, suffix = "", style = type.title.copy(fontWeight = FontWeight.SemiBold)) },
                        "Ahead, a year" to { s.aheadPp?.let { ChangeText(it * 100, decimals = 1, suffix = " pp", style = type.title.copy(fontWeight = FontWeight.SemiBold)) } ?: Big("—") },
                    )
                },
                tips = mapOf(
                    "Portfolio ${state.period.label}" to "The portfolio's time-weighted return over the period: deposits and withdrawals don't count.",
                    "Benchmark ${state.period.label}" to "What ${state.benchmark} returned over the same period.",
                    "Difference" to "Your return minus the benchmark's, in percentage points (pp).",
                    "Money-weighted, a year" to "Your yearly return on the money while it was invested (XIRR). Unlike time-weighted, it rewards buying before rises.",
                    "Invested" to "The money put in, minus the money taken out. With a transaction export that is the deposits less the withdrawals: buying and selling inside the account doesn't count.",
                    "Cash" to "Money on the account that isn't in a security, such as the proceeds of a sale. It is part of the value.",
                    "Profit" to "Today's value minus the money invested.",
                    "Same money in ${state.benchmark}" to "What your deposits would be worth now had each gone into ${state.benchmark} on its day.",
                    "Ahead of it" to "Your value minus that of the same money in ${state.benchmark}.",
                    "Ahead, a year" to "How much more per year your money earned than it would have in ${state.benchmark}, in percentage points.",
                ),
            )
            Text(
                (if (p.summary.cash != null) "Rebuilt from the transaction export: the quantity held each day at that day's close, plus the cash on the account, so selling into cash leaves the value unchanged. Only deposits and withdrawals are money going in or out. "
                else "Rebuilt from the journal's fills: the quantity held each day at that day's close. ") + "Time-weighted return leaves out when money went in; money-weighted rewards good timing. " +
                    "The same money in ${state.benchmark}: every buy invested in it on its day, every sale taken out of it; a period starts with the value then as the first deposit.",
                Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.label,
            )
            // how prices were made and what is doubtful (#309): quiet, so a data problem is seen without shouting
            val notes = state.priceNotes
            if (notes.isNotEmpty()) {
                Tip("Positions without a usable close are valued at their last trade price; products priced by their coin and prices that look off are listed too.", title = "Prices") {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        (notes.take(5) + if (notes.size > 5) listOf("and ${notes.size - 5} more") else emptyList()).forEach {
                            Text(it, color = colors.muted, style = type.label)
                        }
                    }
                }
            }
        }
        state.risk?.let { risk ->
            SubHeader("Risk share")
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                val tips = mapOf(
                    "Weight" to "The holding's share of the portfolio's value.",
                    "Volatility" to "How much the holding's price swings, as a yearly standard deviation of its daily returns.",
                    "Risk" to "The holding's share of the portfolio's swings. Shown in warning colour when it is more than 1.5 times its weight.",
                )
                listOf("" to 1.4f, "Weight" to 1f, "Volatility" to 1f, "Risk" to 1f).forEach { (h, w) ->
                    Tip(tips[h], Modifier.weight(w), h) { Text(h, color = colors.muted, style = type.label) }
                }
            }
            risk.sortedByDescending { it.weight }.forEach { r ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    SymbolName(r.symbol, Modifier.weight(1.4f).padding(end = 8.dp))
                    Text(formatFixed(r.weight * 100, 1) + " %", Modifier.weight(1f), color = colors.text, style = type.figure)
                    Text(formatFixed(r.volatility * 100, 0) + " %", Modifier.weight(1f), color = colors.text, style = type.figure)
                    Text(formatFixed(r.riskShare * 100, 1) + " %", Modifier.weight(1f), color = if (r.riskShare > r.weight * 1.5) colors.warn else colors.text, style = type.figure)
                }
            }
            Text("The part of the portfolio's swings each holding causes; a risk share far above its weight marks a volatile or highly correlated holding.", Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.muted, style = type.label)
        }
        SubHeader("Rebalance to targets", tip = "Type the share you want of each holding; the plan lists what to buy and sell to get there.")
        var text by remember(state.targets) { mutableStateOf(state.targets) }
        var err by remember { mutableStateOf<String?>(null) }
        OutlinedTextField(
            text, { text = it; err = null }, label = { Text("Targets") }, placeholder = { Text("BTC/USDT=40, AAPL=30, VWCE=30") },
            isError = err != null, supportingText = { Text(err ?: "Symbol=percent; any scale, they're made to add up to 100 %.") },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.End) {
            Tip("Works out the trades that bring the holdings to the targets. Nothing is ordered.") {
                TextButton(onClick = { err = state.setTargets(text) }) { Text("Plan") }
            }
        }
        state.rebalancePlan(0.01)?.forEach { r ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    SymbolName(r.symbol)
                    Text("${formatFixed(r.weight * 100, 1)} % → ${formatFixed(r.target * 100, 1)} %", color = colors.muted, style = type.label)
                }
                Text(
                    when (r.action) { "hold" -> "Hold"; "buy" -> "Buy ${money(r.tradeValue)}"; else -> "Sell ${money(-r.tradeValue)}" } +
                        if (r.action != "hold" && r.quantity.isFinite()) " (${formatAmount(kotlin.math.abs(r.quantity))})" else "",
                    color = colors.text, style = type.figure,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
