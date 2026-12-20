// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalLayoutApi::class)

package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.theme.panel
import io.github.damarxrider.tradebot.ui.DialogTitle
import io.github.damarxrider.tradebot.ui.rememberAppScope
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.Button
import androidx.compose.material3.CircularProgressIndicator
import io.github.damarxrider.tradebot.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import io.github.damarxrider.tradebot.ui.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.studies.ScreenBar
import io.github.damarxrider.tradebot.studies.paramLabel
import io.github.damarxrider.tradebot.studies.rangeText
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.SearchTarget
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.ChangeText
import io.github.damarxrider.tradebot.ui.FilterChip
import io.github.damarxrider.tradebot.ui.FixedTabs
import io.github.damarxrider.tradebot.ui.LineChart
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlinx.coroutines.launch
import io.github.damarxrider.tradebot.ui.ScrollWithActions
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton
import io.github.damarxrider.tradebot.glossary.Glossary

/** The Backtest page: mockup A's setup form, then B's report (with C's Monte Carlo as a tab). */
@Composable
fun BacktestPage(state: BacktestState, markets: MarketsState, modifier: Modifier = Modifier, onShowChart: () -> Unit = {}) {
    if (state.optimizeOpen) {
        OptimizeView(state, modifier, markets)
        return
    }
    val report = state.report
    if (state.reportOpen && report != null) {
        ReportView(state, report, modifier, onShowChart = {
            markets.showTrades(report)
            onShowChart()
        })
        return
    }
    SetupForm(state, markets, modifier)
}

@Composable
private fun SetupForm(state: BacktestState, markets: MarketsState, modifier: Modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val scope = rememberAppScope()
    val (errors, params) = state.checked()
    val costs = state.costs()
    val (tradeErrors, trade) = state.tradeChecked()
    Column(modifier) {
        ScrollWithActions(Modifier.weight(1f), Modifier.imePadding(), content = {
            val choices = state.strategyChoices
            Field("Strategy", state.strategy.displayName, choices.map { id -> if (id == "combo") "Combo (your rules)" else Strategies[id].displayName }, tip = Glossary.explain("algorithm")) {
                state.chooseStrategyId(choices[it])
            }
            Text(state.strategy.description.replace("`", ""), Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
            if (state.strategy.id == "combo") ComboRules(state)
            (state.strategy as? Combo)?.takeIf { it.id != "combo" }?.let { SavedComboRow(state, it) }
            if (state.strategy is PoolEnsemble) PoolMembers(state)
            Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Tip("The market to test on, such as BTC/USDT or AAPL. Tap to search.", Modifier.weight(1f), "Symbol") {
                    OutlinedButton(
                        onClick = { markets.openSearch(SearchTarget.Pick("Backtest on symbol") { state.chooseSymbol(it.symbol) }) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(state.symbol, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis); Icon(TbIcons.Search, null, Modifier.size(18.dp)) }
                }
            }
            ChipRow(
                Timeframe.entries.map { it.label }, Timeframe.entries.indexOf(state.timeframe),
                tips = Timeframe.entries.map { "${it.tip} Shorter candles mean more trades and more fees." },
            ) { state.chooseTimeframe(Timeframe.entries[it]) }
            ChipRow(
                Range.entries.map { it.label }, state.range.ordinal,
                tips = Range.entries.map { r ->
                    if (r.days == null) "All the history the source has. More history gives more trades and a more trustworthy result."
                    else "Only the last ${r.label.replace("Y", " years").replace("M", " months").replace("1 years", "1 year")} of candles."
                },
            ) { state.range = Range.entries[it] }
            if (state.visibleParams.isNotEmpty()) SubHeader("Parameters", tip = Glossary.explain("parameters"))
            state.visibleParams.chunked(2).forEach { pair ->
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pair.forEach { spec ->
                        OutlinedTextField(
                            value = state.texts[spec.name].orEmpty(),
                            onValueChange = { state.texts = state.texts + (spec.name to it.take(14)) },
                            label = { Text(paramLabel(spec)) },
                            singleLine = true,
                            isError = spec.name in errors,
                            supportingText = { Text(errors[spec.name] ?: rangeText(spec), maxLines = 1) },
                            keyboardOptions = KeyboardOptions(keyboardType = if (spec.integer) KeyboardType.Number else KeyboardType.Decimal),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
            SubHeader(
                "Costs per side",
                tip = "Charged on every buy and every sell, so a round trip pays twice. Fee: the broker's commission, 0.1 is 0.1 %. " +
                    "Slippage: how much worse than the close an order fills, from the spread and the price moving.",
            )
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Fee %" to state.feeText, "Slippage %" to state.slippageText).forEachIndexed { i, (label, text) ->
                    OutlinedTextField(
                        value = text,
                        onValueChange = { if (i == 0) state.feeText = it.take(8) else state.slippageText = it.take(8) },
                        label = { Text(label) },
                        singleLine = true,
                        isError = costs == null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            TradingSection(state, tradeErrors)
            Text(
                "Filled at each candle's close, as the desktop backtester. Shorts and leverage hold fixed units and can be " +
                    "liquidated. Starting capital 10,000.",
                Modifier.padding(16.dp),
                color = colors.muted,
                style = type.label,
            )
            state.error?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = colors.warn, style = type.secondary) }
        }) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.report != null) {
                Tip("Opens the last backtest's report again.") {
                    OutlinedButton(onClick = { state.reportOpen = true }, modifier = Modifier.height(48.dp)) { Text("Report") }
                }
            }
            if (state.strategy.searchable) {
                Tip(Glossary.explain("optimize"), title = "Optimize") {
                    OutlinedButton(onClick = { state.optimizeOpen = true }, enabled = costs != null && trade != null, modifier = Modifier.height(48.dp)) { Text("Optimize") }
                }
            }
            Tip("${Glossary.explain("backtest")} Opens a report with the return, drawdown, trades and a comparison with buy & hold.", Modifier.weight(1f), "Run backtest") {
                Button(
                    onClick = { scope.launch { state.run() } },
                    enabled = params != null && costs != null && trade != null && !state.running,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) {
                    if (state.running) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Icon(TbIcons.Play, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Run backtest", style = type.tab)
                }
            }
        }
        }
    }
}

@Composable
internal fun Field(label: String, value: String, options: List<String>, tip: String? = null, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Tip(tip, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), label) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Column(Modifier.weight(1f)) {
                Text(label, style = LocalTradebotType.current.label, color = LocalTradebotColors.current.muted)
                Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(TbIcons.ChevronDown, null, Modifier.size(20.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEachIndexed { i, o -> DropdownMenuItem(text = { Text(o) }, onClick = { onPick(i); open = false }) }
        }
    }
}

@Composable
internal fun ChipRow(labels: List<String>, selected: Int, tips: List<String?> = emptyList(), onSelect: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        labels.forEachIndexed { i, l -> FilterChip(l, i == selected, onClick = { onSelect(i) }, tip = tips.getOrNull(i)) }
    }
}

/** The glossary's explanation of the chosen option, under its chips (the desktop shows it as a tooltip). */
@Composable
internal fun GlossaryNote(key: String) {
    io.github.damarxrider.tradebot.glossary.Glossary.explain(key)?.let {
        Text(it, Modifier.padding(horizontal = 16.dp, vertical = 2.dp), color = LocalTradebotColors.current.muted, style = LocalTradebotType.current.label)
    }
}

/** "+84.2 %" style KPI with the triangle and colour of [ChangeText]. */
@Composable
private fun Kpi(label: String, modifier: Modifier, tip: String?, content: @Composable () -> Unit) {
    val colors = LocalTradebotColors.current
    // a tile whose label the glossary knows explains itself when tapped (the desktop shows it as a tooltip)
    val help = io.github.damarxrider.tradebot.glossary.Glossary.explainLabel(label)
    var open by remember { mutableStateOf(false) }
    if (open && help != null) {
        io.github.damarxrider.tradebot.ui.AlertDialog(
            onDismissRequest = { open = false },
            title = { DialogTitle(label) },
            text = { Text(help) },
            confirmButton = { androidx.compose.material3.TextButton(onClick = { open = false }) { Text("OK") } },
        )
    }
    Tip(tip ?: Glossary.explainLabel(label), modifier, label) { Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).panel(12.dp).border(1.dp, colors.border, RoundedCornerShape(12.dp))
            .let { if (help != null) it.clickable(onClickLabel = "Explain $label") { open = true } else it }.padding(12.dp),
    ) {
        Text(label, color = colors.muted, style = LocalTradebotType.current.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        content()
    } }
}

@Composable
internal fun KpiGrid(items: List<Pair<String, @Composable () -> Unit>>, tips: Map<String, String> = emptyMap()) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { (label, content) -> Kpi(label, Modifier.weight(1f), tips[label], content) }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun Big(text: String) =
    Text(text, color = LocalTradebotColors.current.text, style = LocalTradebotType.current.title.copy(fontWeight = FontWeight.SemiBold), maxLines = 1)

@Composable
internal fun BigChange(fraction: Double) = ChangeText(fraction * 100, decimals = 1, style = LocalTradebotType.current.title.copy(fontWeight = FontWeight.SemiBold))

/** Mockup B: KPIs, equity against both baselines, then Trades / Monte Carlo / Monthly. */
@Composable
private fun ReportView(state: BacktestState, r: BacktestReport, modifier: Modifier, onShowChart: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    PlatformBackHandler(enabled = true) { state.reportOpen = false }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val m = r.result.metrics
    Column(modifier) {
        ScreenBar(
            "${r.strategy.displayName} · ${r.symbol}",
            lead = { TipIconButton(TbIcons.Back, "Back to the setup", "Back to the strategy settings. The report stays under Report.", { state.reportOpen = false }) },
            actions = {},
        )
        // one scroll for the whole report: switching tabs below the chart keeps the place
        run {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                KpiGrid(
                    listOf<Pair<String, @Composable () -> Unit>>(
                        "Return" to { BigChange(m.totalReturn) },
                        "Max drawdown" to { BigChange(-m.maxDrawdown) },
                        "vs buy & hold (XIRR)" to { if (r.vsBuyHold.isNaN()) Big("—") else BigChange(r.vsBuyHold) },
                        "Sharpe" to { Big(formatFixed(m.sharpe, 2)) },
                        "Trades" to { Big(m.trades.toString()) },
                        "Win rate" to { Big(formatFixed(m.winRate * 100, 0) + " %") },
                    ) + listOfNotNull<Pair<String, @Composable () -> Unit>>(
                        r.result.liquidations?.let { liq -> "Liquidations" to { Big(liq.count { it }.toString()) } },
                    ),
                )
                state.note?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.warn, style = LocalTradebotType.current.secondary) }
                Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tip(Glossary.explain("equity"), Modifier.weight(1f), "Equity") { Legend(listOf("Strategy" to colors.series[3], "Buy & hold" to colors.series[0], "Monthly investing" to colors.muted)) }
                    Tip("Logarithmic scale: equal percent moves take equal height, so early and late years compare fairly.", title = "Log") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Log", color = colors.muted, style = LocalTradebotType.current.label)
                            androidx.compose.material3.Switch(checked = state.logScale, onCheckedChange = { state.chooseLog(it) }, modifier = Modifier.padding(start = 6.dp))
                        }
                    }
                }
                LineChart(
                    listOf(r.result.equity to colors.series[3], r.buyHold.equity to colors.series[0], r.monthly.equity to colors.muted),
                    Modifier.fillMaxWidth().height(200.dp),
                    dashed = setOf(2),
                    description = "Equity of the strategy, buy and hold, and monthly investing",
                    labelWidth = 56.dp,
                    log = state.logScale,
                    names = listOf("Strategy", "Buy & hold", "Monthly"),
                    xLabel = { i -> r.candles.getOrNull(i)?.let { formatTime(it.time, TimeStyle.Date) } ?: "" },
                    valueText = { formatFixed(it, 0) },
                )
                Text(
                    "${formatTime(r.candles.first().time, TimeStyle.Date)} – ${formatTime(r.candles.last().time, TimeStyle.Date)} · " +
                        "${r.candles.size} ${r.timeframe.label} candles · vs monthly investing ${signedPct(r.vsMonthly)} a year",
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    color = colors.muted,
                    style = type.label,
                )
                FixedTabs(
                    listOf("Trades", "Monte Carlo", "Monthly", "More"), tab, onSelect = { tab = it },
                    tips = listOf(
                        "Every trade with its entry, exit and result, plus averages such as win rate and profit factor.",
                        Glossary.explain("monte_carlo"),
                        Glossary.explain("monthly_heatmap"),
                        "More figures (CAGR, Sortino, drawdown time), results by market regime, and sharing the trades or a report.",
                    ),
                )
                when (tab) {
                    0 -> TradesTab(r)
                    1 -> MonteCarloTab(r)
                    2 -> MonthlyTab(r)
                    else -> MoreTab(r, onShowChart)
                }
                Text("Past results do not predict future returns.", Modifier.padding(16.dp), color = colors.muted, style = type.label)
            }
        }
    }
}

internal fun signedPct(v: Double) = if (v.isNaN()) "—" else (if (v >= 0) "+" else "−") + formatFixed(kotlin.math.abs(v) * 100, 1) + " %"

@Composable
internal fun Legend(items: List<Pair<String, androidx.compose.ui.graphics.Color>>) {
    FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        items.forEach { (label, color) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(width = 12.dp, height = 3.dp).background(color))
                Text(label, Modifier.padding(start = 6.dp), color = LocalTradebotColors.current.muted, style = LocalTradebotType.current.label)
            }
        }
    }
}

@Composable
private fun TradesTab(r: BacktestReport) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val trades = r.result.trades
    if (trades.isEmpty()) {
        Text("No trades: the strategy never entered with these settings.", Modifier.padding(16.dp), color = colors.muted, style = type.secondary)
        return
    }
    val style = if (r.timeframe.intraday) TimeStyle.DayClock else TimeStyle.Date
    // newest first; a long list stays light by showing the latest 200
    trades.asReversed().take(200).forEach { t ->
        Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Long", Modifier.clip(RoundedCornerShape(4.dp)).background(colors.surfaceTop).padding(horizontal = 6.dp, vertical = 2.dp), color = colors.text, style = type.label)
            Text(
                "${formatTime(r.candles[t.entry].time, style)} → ${formatTime(r.candles[t.exit].time, style)}",
                Modifier.weight(1f).padding(horizontal = 12.dp),
                color = colors.text,
                style = type.body,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ChangeText(t.ret * 100, decimals = 1)
        }
    }
    if (trades.size > 200) Text("Latest 200 of ${trades.size} trades.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.label)
}

/** Mockup C: resampled equity as a fan with the actual curve, and how bad it can get. */
@Composable
private fun MonteCarloTab(r: BacktestReport) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var method by rememberSaveable { mutableStateOf(McMethod.Bootstrap) }
    var runs by rememberSaveable { mutableIntStateOf(500) }
    val trades = r.result.trades.map { it.ret }.toDoubleArray()
    if (trades.size < 2) {
        Text("Monte Carlo needs at least two trades.", Modifier.padding(16.dp), color = colors.muted, style = type.secondary)
        return
    }
    val mc = remember(r, method, runs) { monteCarlo(trades, runs, method, capital = BacktestState.CAPITAL) }
    FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(200, 500, 1000).forEach { n -> FilterChip("$n runs", runs == n, onClick = { runs = n }, tip = "Simulates $n alternative histories. More runs give steadier percentiles.") }
        FilterChip(
            "Shuffle trades", method == McMethod.Shuffle, onClick = { method = McMethod.Shuffle },
            tip = "Every run uses the same trades in a random order. The end result stays the same; the drawdowns show how bad the order could have been.",
        )
        FilterChip(
            "Bootstrap", method == McMethod.Bootstrap, onClick = { method = McMethod.Bootstrap },
            tip = "Every run draws trades at random from the backtest's trades, some twice, some not at all. Shows how much luck was in the result.",
        )
        FilterChip(
            "Blocks", method == McMethod.Block, onClick = { method = McMethod.Block },
            tip = "Like Bootstrap, but draws runs of consecutive trades, so winning and losing streaks stay together.",
        )
    }
    Legend(listOf("5th–95th percentile" to colors.series[3].copy(alpha = 0.5f), "Median" to colors.series[3], "Backtest" to colors.text))
    val (lo, mid, hi) = mc.fan
    LineChart(
        listOf(lo to colors.series[3].copy(alpha = 0.5f), hi to colors.series[3].copy(alpha = 0.5f), mid to colors.series[3], mc.actualCurve to colors.text),
        Modifier.fillMaxWidth().height(220.dp),
        dashed = setOf(0, 1),
        description = "Monte Carlo fan of equity over the trades",
        labelWidth = 56.dp,
        names = listOf("5th pct", "95th pct", "Median", "Backtest"),
        xLabel = { "After trade $it" },
        valueText = { formatFixed(it, 0) },
    )
    val ret = mc.band(mc.finalReturn)
    val dd = mc.band(mc.maxDrawdown)
    KpiGrid(
        listOf(
            "5th pct return" to { BigChange(ret.first) },
            "Median return" to { BigChange(ret.second) },
            "95th pct drawdown" to { BigChange(-dd.third) },
            "P(drawdown > 20 %)" to { Big(formatFixed(mc.probDrawdown * 100, 0) + " %") },
            "P(loss)" to { Big(formatFixed(mc.probLoss * 100, 0) + " %") },
        ),
    )
    Text(
        when (method) {
            McMethod.Shuffle -> "The same ${mc.items} trades in random order: the end result never changes, only how deep the dips get."
            McMethod.Bootstrap -> "${mc.items} trades drawn with replacement, $runs times: some runs get the lucky trades twice, some never."
            McMethod.Block -> "Runs of consecutive trades drawn together, so winning and losing streaks stay intact."
        },
        Modifier.padding(horizontal = 16.dp),
        color = colors.muted,
        style = type.label,
    )
}

/** Wide enough for "▼ −13%" and "▲ +9.9%" at large font sizes. */
private val CELL = 66.dp

/** Return per calendar month, a row per year (the desktop report's monthly table). */
@Composable
private fun MonthlyTab(r: BacktestReport) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val time = DoubleArray(r.candles.size) { r.candles[it].time / 1000.0 }
    val months = remember(r) { monthlyReturns(time, r.result.returns) }
    val byYear = months.groupBy { it.first }
    val names = listOf("J", "F", "M", "A", "M", "J", "J", "A", "S", "O", "N", "D")
    Column(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row {
            Text("", Modifier.width(44.dp))
            names.forEach { Text(it, Modifier.width(CELL), color = colors.muted, style = type.label, textAlign = TextAlign.End) }
        }
        byYear.forEach { (year, rows) ->
            Row(Modifier.height(32.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(year.toString(), Modifier.width(44.dp), color = colors.text, style = type.label)
                (1..12).forEach { month ->
                    val v = rows.firstOrNull { it.second == month }?.third
                    Box(Modifier.width(CELL), contentAlignment = Alignment.CenterEnd) {
                        if (v != null) {
                            // rounded first, so a month out of the market reads a plain 0% without a triangle
                            val decimals = if (kotlin.math.abs(v) >= 0.1) 0 else 1
                            val shown = kotlin.math.round(v * 100 * (if (decimals == 0) 1.0 else 10.0)) / (if (decimals == 0) 1.0 else 10.0)
                            if (shown == 0.0) Text("0%", color = colors.muted, style = type.label) else ChangeText(shown, decimals = decimals, style = type.label)
                        }
                    }
                }
            }
        }
    }
}

/**
 * The desktop's Optimize: a genetic or particle-swarm search of the strategy's parameters on the first 70 % of the
 * candles, then the winner on the remaining 30 % it never saw. A running search goes on when another tab is opened (#331); Back stops it.
 */
@Composable
private fun OptimizeView(state: BacktestState, modifier: Modifier, markets: MarketsState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val scope = rememberAppScope()
    PlatformBackHandler(enabled = true) { state.optimizeJob?.cancel(); state.optimizeOpen = false }
    Column(modifier) {
        ScreenBar(
            "Optimize ${state.strategy.displayName}",
            lead = { TipIconButton(TbIcons.Back, "Back to the setup", "Back to the strategy settings. A running search stops.", { state.optimizeJob?.cancel(); state.optimizeOpen = false }) },
            actions = {},
        )
        ScrollWithActions(Modifier.weight(1f), content = {
            Text(
                "${state.symbol} · ${state.timeframe.label} · ${state.range.label}. Searched on the first 70 % of the candles, " +
                    "tested on the last 30 % it never saw.",
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                color = colors.muted,
                style = type.secondary,
            )
            SubHeader("Method", tip = Glossary.explain("method"))
            ChipRow(SearchMethod.entries.map { it.label }, state.method.ordinal, tips = SearchMethod.entries.map { Glossary.explain(it.key) }) { state.method = SearchMethod.entries[it] }
            GlossaryNote(state.method.key)
            SubHeader("Score", tip = Glossary.explain("objective"))
            ChipRow(Objective.entries.map { it.label }, state.objective.ordinal, tips = Objective.entries.map { Glossary.explain(it.key) }) { state.objective = Objective.entries[it] }
            GlossaryNote(state.objective.key)
            SubHeader("Effort", tip = "${Glossary.explain("population")} ${Glossary.explain("generations")}")
            ChipRow(
                Effort.entries.map { "${it.label} · ${it.population}×${it.generations}" }, state.effort.ordinal,
                tips = Effort.entries.map { "${it.population} parameter sets per round, ${it.generations} rounds." },
            ) { state.effort = Effort.entries[it] }
            MoreSearchOptions(state, markets)
            state.phase?.let { Text(it, Modifier.padding(start = 16.dp, top = 12.dp), color = colors.text, style = type.label) }
            state.progress?.let { (gen, best, history) ->
                val total = state.effort.generations
                Text(
                    if (state.optimizing) "Generation $gen of $total · best ${state.objective.label} ${formatFixed(best, 3)}" else "Best ${state.objective.label} per generation",
                    Modifier.padding(start = 16.dp, top = 12.dp),
                    color = colors.muted,
                    style = type.label,
                )
                if (state.optimizing) {
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { gen.toFloat() / total },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
                if (history.size > 1) {
                    LineChart(
                        listOf(history.toDoubleArray() to colors.accent), Modifier.fillMaxWidth().height(120.dp), description = "Best score per generation",
                        names = listOf("Best ${state.objective.label}"), xLabel = { "Generation ${it + 1}" },
                    )
                }
            }
            state.optimizeError?.let { Text(it, Modifier.padding(16.dp), color = colors.warn, style = type.secondary) }
            state.optimization?.let { r -> OptimizationCard(state, r) }
            state.multiResult?.let { MultiCard(it, state.objective) }
            state.walkResult?.let { WalkForwardCard(state, it) }
            state.metaResult?.let { MetaCard(state, it) }
        }) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.optimizing) {
                Tip("Stops the search.", Modifier.weight(1f)) {
                    OutlinedButton(onClick = { state.optimizeJob?.cancel() }, modifier = Modifier.fillMaxWidth().height(48.dp)) { Text("Stop") }
                }
            } else if (state.optimization == null && state.walkResult == null && state.metaResult == null) {
                Tip(Glossary.explain("optimize"), Modifier.weight(1f), "Search") {
                    Button(onClick = { state.optimizeJob = scope.launch { state.optimize() } }, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                        Icon(TbIcons.Play, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Search", style = type.tab)
                    }
                }
            } else {
                // the result's "Use these parameters" is the main action now
                Tip("Runs the search again with the settings above. The search is random, so the result can differ.", Modifier.weight(1f)) {
                    OutlinedButton(onClick = { state.optimizeJob = scope.launch { state.optimize() } }, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                        Text("Search again", style = type.tab)
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun OptimizationCard(state: BacktestState, r: OptimizationResult) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    SubHeader("Found", tip = "The best parameters the search found, scored on the 70 % it searched (in-sample) and on the 30 % it never saw (out-of-sample). A much worse out-of-sample score means the settings only fit the past.")
    Text(
        state.strategy.params.joinToString(" · ") { "${paramLabel(it)} ${io.github.damarxrider.tradebot.studies.paramText(it, r.params[it.name] ?: it.default)}" },
        Modifier.padding(horizontal = 16.dp),
        color = colors.text,
        style = type.title,
    )
    val inSample = objectiveValue(r.train.metrics, r.objective)
    val outSample = r.test?.let { objectiveValue(it.metrics, r.objective) }
    KpiGrid(
        listOf(
            "${r.objective.label} in-sample" to { Big(formatFixed(inSample, 2)) },
            "${r.objective.label} out-of-sample" to { Big(outSample?.let { formatFixed(it, 2) } ?: "—") },
            "Return out-of-sample" to { r.test?.let { BigChange(it.metrics.totalReturn) } ?: Big("—") },
            "Buy & hold out-of-sample" to { r.testBuyHold?.let { BigChange(it.metrics.totalReturn) } ?: Big("—") },
        ),
    )
    Text(
        when {
            outSample == null -> "Too few candles left to test out-of-sample."
            outSample < inSample / 2 -> "Much worse on the candles it never saw: likely fitted to noise. Try fewer generations or a longer range."
            else -> "Held up on the candles it never saw. That is evidence, not a guarantee."
        } + " ${r.evaluations} parameter sets tried.",
        Modifier.padding(horizontal = 16.dp),
        color = colors.muted,
        style = type.label,
    )
    Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Tip("Fills these values into the strategy's parameters, so the next backtest uses them.") {
            Button(onClick = { state.useOptimized() }) { Text("Use these parameters") }
        }
    }
}

/**
 * How the strategy is traded (the desktop form's direction, sizing, leverage, borrow, funding, earnings and event
 * rows): chips for the choices, number fields for the rest, each with its range or error under it.
 */
@Composable
private fun TradingSection(state: BacktestState, errors: Map<String, String>) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    SubHeader(
        "Trading",
        tip = "Leverage: how many times its margin a position is worth; at 10× a move of about 9.5 % against it gets it liquidated. " +
            "Maintenance: the share of the position's value the margin must stay above. " +
            "Borrow: the yearly fee for shorting stocks. " +
            "Funding: what perpetual futures pay every 8 hours; 0.01 % is about 11 % a year. " +
            "Earnings days: no new entry this many days before a company reports. " +
            "Release hours: stay out of the market this many hours around high-impact economic releases.",
    )
    ChipRow(
        Direction.entries.map { it.label }, Direction.entries.indexOf(state.direction),
        tips = listOf(
            "Buys on the strategy's buy signal and profits when the price rises.",
            "Sells borrowed units on the strategy's sell signal and profits when the price falls. A short is liquidated if the price runs away.",
            "Long on the buy signal, short on the sell signal: always in the market once it starts.",
        ),
    ) { state.chooseDirection(Direction.entries[it]) }
    Text(state.direction.description, Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
    val models = listOf<SizingModel?>(null) + SizingModel.entries
    ChipRow(
        models.map { it?.label ?: "Full size" }, models.indexOf(state.sizing),
        tips = models.map { m -> Glossary.explain("sizing_" + (m?.key ?: "none")) ?: m?.description },
    ) { state.chooseSizing(models[it]) }
    Text(state.sizing?.description ?: "The strategy's whole target, no sizing.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
    state.sizing?.params?.chunked(2)?.forEach { pair ->
        Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            pair.forEach { spec ->
                NumberField(
                    paramLabel(spec), state.sizingTexts[spec.name].orEmpty(), errors["size.${spec.name}"] ?: rangeText(spec),
                    "size.${spec.name}" in errors, Modifier.weight(1f), integer = spec.integer,
                ) { state.sizingTexts = state.sizingTexts + (spec.name to it) }
            }
            if (pair.size == 1) Spacer(Modifier.weight(1f))
        }
    }
    Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NumberField("Leverage ×", state.leverageText, errors["leverage"] ?: "1 to 125", "leverage" in errors, Modifier.weight(1f)) { state.leverageText = it }
        NumberField("Maintenance %", state.maintenanceText, errors["maintenance"] ?: "liquidation level", "maintenance" in errors, Modifier.weight(1f)) { state.maintenanceText = it }
    }
    Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NumberField("Borrow % a year", state.borrowText, errors["borrow"] ?: "shorts, stocks", "borrow" in errors, Modifier.weight(1f)) { state.borrowText = it }
        NumberField("Funding % / 8 h", state.fundingText, errors["funding"] ?: "perpetuals", "funding" in errors, Modifier.weight(1f)) { state.fundingText = it }
    }
    Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NumberField("Earnings days", state.earningsDaysText, errors["earnings"] ?: "no entry before; 0 off", "earnings" in errors, Modifier.weight(1f), integer = true) { state.earningsDaysText = it }
        NumberField("Release hours", state.flatHoursText, errors["flat"] ?: "flat around; 0 off", "flat" in errors, Modifier.weight(1f)) { state.flatHoursText = it }
    }
}

@Composable
private fun NumberField(
    label: String,
    value: String,
    supporting: String,
    error: Boolean,
    modifier: Modifier,
    integer: Boolean = false,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.take(10)) },
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        singleLine = true,
        isError = error,
        supportingText = { Text(supporting, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        keyboardOptions = KeyboardOptions(keyboardType = if (integer) KeyboardType.Number else KeyboardType.Decimal),
        modifier = modifier,
    )
}

/**
 * The desktop report's other parts: the underwater curve, the statistics the KPIs lack, the per-regime table
 * (#168), and the exports (the trade list as CSV, the self-contained HTML report) through Android's share sheet.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun MoreTab(r: BacktestReport, onShowChart: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val share = io.github.damarxrider.tradebot.news.rememberShareText()
    val o = remember(r) { io.github.damarxrider.tradebot.studies.toOhlc(r.candles) }
    val dd = remember(r) { drawdownSeries(r.result.equity) }
    val stats = remember(r) { reportStats(r.result.equity, o.time!!, r.result.trades) }
    val regimes = remember(r) { regimeTable(o, r.result) }
    Column(Modifier.fillMaxWidth()) {
        // wraps on a narrow phone instead of squeezing the last button
        androidx.compose.foundation.layout.FlowRow(
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Tip("Opens the symbol on the chart with this backtest's buys and sells marked.") { OutlinedButton(onClick = onShowChart) { Text("Show on chart") } }
            Tip("Shares the list of trades (entry, exit, side, return, days held) as a CSV file for a spreadsheet.") {
                OutlinedButton(onClick = { share(tradesCsv(r.result, o.time!!)) }) { Text("Share trades CSV") }
            }
            Tip("Shares one HTML page with the metrics, equity curve, underwater plot, monthly returns and trades. Open it in a browser or print it to PDF.") {
                OutlinedButton(onClick = { share(htmlReport(r.result, o, "${r.strategy.displayName} · ${r.symbol}", regimes)) }) { Text("Share HTML report") }
            }
        }
        Text("Underwater: worst ${formatFixed((dd.minOrNull() ?: 0.0) * 100, 1)} %", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.label)
        LineChart(
            listOf(dd to colors.down), Modifier.fillMaxWidth().height(120.dp), description = "Drawdown from the running peak", labelWidth = 56.dp,
            names = listOf("Below peak"),
            xLabel = { i -> r.candles.getOrNull(i)?.let { formatTime(it.time, TimeStyle.Date) } ?: "" },
            valueText = { formatFixed(it * 100, 1) + " %" },
        )
        stats.rows.forEach { (k, v) ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Text(k.replaceFirstChar { it.uppercase() }, Modifier.weight(1f), color = colors.muted, style = type.body)
                Text(v, color = colors.text, style = type.figure)
            }
        }
        SubHeader("By market regime", tip = Glossary.explain("regime_table"))
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            listOf("Regime" to 1.6f, "Bars" to 0.8f, "Return" to 1f, "Sharpe" to 0.9f, "Win" to 0.8f).forEach { (h, w) ->
                Text(h, Modifier.weight(w), color = colors.muted, style = type.label)
            }
        }
        regimes.forEach { row ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(row.regime, Modifier.weight(1.6f), color = colors.text, style = type.label)
                Text(row.bars.toString(), Modifier.weight(0.8f), color = colors.text, style = type.label)
                Box(Modifier.weight(1f)) { ChangeText(row.ret * 100, decimals = 1, style = type.label) }
                Text(formatFixed(row.sharpe, 2), Modifier.weight(0.9f), color = colors.text, style = type.label)
                Text(formatFixed(row.winRate * 100, 0) + " %", Modifier.weight(0.8f), color = colors.text, style = type.label)
            }
        }
        Text(
            "A bar counts in the regime known when its position was taken. Trades count where they were opened.",
            Modifier.padding(16.dp),
            color = colors.muted,
            style = type.label,
        )
    }
}

/** Several symbols (#84), walk-forward (#89) and the meta-search (#90), as the desktop lab offers them. */
@Composable
private fun MoreSearchOptions(state: BacktestState, markets: MarketsState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val lists = markets.watchlists.lists
    SubHeader("Symbols", tip = "Search on one symbol, or find one parameter set that works on a whole watchlist. Settings that hold up on many symbols are less likely to be luck.")
    val names = listOf<String?>(null) + lists.map { it.name }
    ChipRow(
        names.map { it?.let { n -> "List: $n" } ?: state.symbol }, names.indexOf(state.optimizeList).coerceAtLeast(0),
        tips = names.map { n -> n?.let { "Tunes on every symbol of $it at once." } ?: "Tunes on ${state.symbol} only." },
    ) { i ->
        state.optimizeList = names[i]
        state.listSymbols = lists.firstOrNull { it.name == names[i] }?.symbols.orEmpty()
    }
    if (state.optimizeList != null) {
        Text("One parameter set for all ${state.listSymbols.size} symbols, scored by:", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
        ChipRow(Aggregate.entries.map { it.label }, state.aggregate.ordinal, tips = Aggregate.entries.map { Glossary.explain(it.key) }) { state.aggregate = Aggregate.entries[it] }
        GlossaryNote(state.aggregate.key)
        val most = minOf(state.listSymbols.size, 5)
        ChipRow(
            (0..most).map { if (it == 0) "Any may lose to buy & hold" else "≥ $it beat buy & hold" }, state.minBeating.coerceAtMost(most),
            tips = (0..most).map { Glossary.explain("min_symbols_beating") },
        ) { state.minBeating = it }
        ChipRow(
            listOf("Each symbol's own range", "Common date range only"), if (state.alignDates) 1 else 0,
            tips = listOf("Every symbol is tested on all the history it has, so they may cover different years.", Glossary.explain("align")),
        ) { state.alignDates = it == 1 }
    }
    SubHeader("Walk-forward", tip = Glossary.explain("walk_forward"))
    ChipRow(
        listOf("Off", "3 folds", "5 folds", "8 folds"), listOf(0, 3, 5, 8).indexOf(state.folds).coerceAtLeast(0),
        tips = listOf("One split: search on the first 70 %, test on the last 30 %.") + listOf(3, 5, 8).map { "Tunes and tests $it times, each time on the next stretch of history. More folds take longer." },
    ) { state.folds = listOf(0, 3, 5, 8)[it] }
    if (state.folds > 0 || state.metaTries > 0) {
        ChipRow(
            listOf("Rolling windows", "From first candle"), if (state.anchored) 1 else 0,
            tips = listOf("Each fold tunes on a stretch of the same length that moves forward.", Glossary.explain("anchored")),
        ) { state.anchored = it == 1 }
        ChipRow(
            listOf("No holdout", "Holdout 10 %", "Holdout 20 %"), listOf(0.0, 0.1, 0.2).indexOf(state.holdoutShare).coerceAtLeast(0),
            tips = listOf("Every candle goes into the folds.", Glossary.explain("holdout"), Glossary.explain("holdout")),
        ) {
            state.holdoutShare = listOf(0.0, 0.1, 0.2)[it]
        }
    }
    SubHeader("Meta-search", tip = Glossary.explain("meta_search"))
    ChipRow(
        listOf("Off", "4 tries", "8 tries", "16 tries"), listOf(0, 4, 8, 16).indexOf(state.metaTries).coerceAtLeast(0),
        tips = listOf("Uses the optimizer settings above as they are.") + listOf(4, 8, 16).map { "Tries $it combinations of optimizer settings, each a full walk-forward." },
    ) { state.metaTries = listOf(0, 4, 8, 16)[it] }
    if (state.metaTries > 0) {
        Text(
            "Tunes population, generations" + (if (state.optimizeList != null) " and how many symbols must beat buy & hold" else "") +
                ", ranked by walk-forward, then scores the winner once on the holdout. Slow: each try is a whole walk-forward.",
            Modifier.padding(horizontal = 16.dp),
            color = colors.muted,
            style = type.secondary,
        )
    }
}

@Composable
private fun ScoreRow(label: String, inSample: Double?, outSample: Double?, vs: Double?) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1.3f), color = colors.text, style = type.label)
        Text(inSample?.let { formatFixed(it, 2) } ?: "—", Modifier.weight(1f), color = colors.muted, style = type.label)
        Text(outSample?.let { formatFixed(it, 2) } ?: "—", Modifier.weight(1f), color = colors.text, style = type.label)
        Box(Modifier.weight(1.2f)) { if (vs != null && vs.isFinite()) ChangeText(vs * 100, decimals = 1, style = type.label) else Text("—", style = type.label, color = colors.muted) }
    }
}

@Composable
private fun ScoreHeader(objective: Objective) {
    val colors = LocalTradebotColors.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        listOf("" to 1.3f, "In" to 1f, "Out" to 1f, "vs B&H" to 1.2f).forEach { (h, w) -> Text(h, Modifier.weight(w), color = colors.muted, style = LocalTradebotType.current.label) }
    }
}

/** Per symbol: the shared parameters' in- and out-of-sample score and the lead over buy & hold. */
@Composable
private fun MultiCard(r: MultiSymbolResult, objective: Objective) {
    SubHeader(
        "Per symbol (${r.aggregate.label.lowercase()} of ${r.perSymbol.size})",
        tip = "How the one parameter set did on each symbol. Settings that only shine on one or two symbols are probably luck.",
    )
    ScoreHeader(objective)
    r.perSymbol.forEach { (s, x) ->
        ScoreRow(s, objectiveValue(x.train.metrics, objective), x.test?.let { objectiveValue(it.metrics, objective) }, x.test?.let { t -> x.testBuyHold?.let { t.xirr - it.xirr } })
    }
    if (r.skipped.isNotEmpty()) {
        Text("Left out: " + r.skipped.entries.joinToString { "${it.key} (${it.value})" }, Modifier.padding(16.dp), color = LocalTradebotColors.current.muted, style = LocalTradebotType.current.label)
    }
}

/** Every fold, the summary, the parameters' movement and the warnings (desktop walk-forward report). */
@Composable
private fun WalkForwardCard(state: BacktestState, r: WalkForwardResult) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    SubHeader(
        "Walk-forward · ${r.folds.size} folds, ${if (r.anchored) "anchored" else "rolling"}",
        tip = "One row per fold: how the settings it tuned did on the stretch it never saw. Scores that swing a lot between folds, or settings that change every fold, are likely luck.",
    )
    ScoreHeader(r.objective)
    r.folds.forEach { f -> ScoreRow("Fold ${f.index + 1}", f.inSample, f.outOfSample, f.vsBuyHold) }
    r.holdout?.let { h -> ScoreRow("Holdout", h.inSample, h.outOfSample, h.vsBuyHold) }
    Text(
        "Out of sample: mean ${r.mean?.let { formatFixed(it, 3) } ?: "—"} ± ${r.std?.let { formatFixed(it, 3) } ?: "—"}, median ${r.median?.let { formatFixed(it, 3) } ?: "—"}; " +
            "beat buy & hold in ${r.beatsBuyHold} of ${r.folds.size} folds.",
        Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        color = colors.text,
        style = type.secondary,
    )
    r.warnings().forEach { Text("Warning: $it", Modifier.padding(horizontal = 16.dp, vertical = 2.dp), color = colors.warn, style = type.secondary) }
    Tip("Fills in the parameters the last fold tuned, the ones closest to today's market.", Modifier.padding(16.dp)) {
        OutlinedButton(onClick = { state.useOptimized() }) { Text("Use the latest fold's parameters") }
    }
}

/** The tried combinations, ranked; the winner's holdout is the result (desktop meta-search report). */
@Composable
private fun MetaCard(state: BacktestState, r: MetaResult) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    SubHeader(
        "Meta-search · ${r.trials.size} combinations",
        tip = "Every tried combination of optimizer settings, best first, by its average out-of-sample score over the folds. After enough tries one looks good by luck, so trust only the winner's holdout score, which is tested once.",
    )
    r.trials.sortedByDescending { it.score ?: Double.NEGATIVE_INFINITY }.forEach { t ->
        val s = t.settings
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp)) {
            Text("${s.population}×${s.generations}" + if (state.optimizeList != null) " · ≥${s.minBeating}" else "", Modifier.weight(1f), color = if (t == r.winner) colors.accent else colors.text, style = type.label)
            Text(t.score?.let { formatFixed(it, 3) } ?: (t.error ?: "—"), Modifier.weight(1f), color = colors.text, style = type.label, maxLines = 1)
        }
    }
    r.winner?.let { w ->
        Text(
            "Winner ${w.settings.population}×${w.settings.generations}: holdout ${r.holdoutScore?.let { formatFixed(it, 3) } ?: "—"} " +
                "(walk-forward ${w.score?.let { formatFixed(it, 3) }}, ${r.lead?.let { formatFixed(it, 3) } ?: "—"} ahead of the median combination; some of that is luck).",
            Modifier.padding(16.dp),
            color = colors.text,
            style = type.secondary,
        )
        Tip("Sets the effort and the beat-buy-&-hold rule to the winner's, and fills in its parameters.", Modifier.padding(horizontal = 16.dp)) {
            OutlinedButton(onClick = {
                state.effort = Effort.entries.minBy { kotlin.math.abs(it.population - w.settings.population) + kotlin.math.abs(it.generations - w.settings.generations) }
                state.minBeating = w.settings.minBeating
                state.useOptimized()
            }) { Text("Use the winning settings") }
        }
    }
}
