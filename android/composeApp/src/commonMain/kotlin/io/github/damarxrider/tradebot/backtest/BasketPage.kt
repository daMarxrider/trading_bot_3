// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.backtest

import io.github.damarxrider.tradebot.ui.rememberAppScope
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import io.github.damarxrider.tradebot.ui.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.SearchTarget
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.ChangeText
import io.github.damarxrider.tradebot.ui.LineChart
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.SymbolAvatar
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.formatFixed
import kotlinx.coroutines.launch
import kotlin.math.abs
import io.github.damarxrider.tradebot.ui.ScrollWithActions
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton
import io.github.damarxrider.tradebot.glossary.Glossary

/** The Basket page: mockup A's symbol list and settings, then B's result with C's correlation check. */
@Composable
fun BasketPage(state: BasketState, markets: MarketsState, modifier: Modifier = Modifier) {
    val r = state.result
    if (r != null) {
        PlatformBackHandler(enabled = true) { state.back() }
        BasketResultView(state, r, modifier)
    } else {
        BasketSetup(state, markets, modifier)
    }
}

@Composable
private fun BasketSetup(state: BasketState, markets: MarketsState, modifier: Modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val scope = rememberAppScope()
    Column(modifier) {
        ScrollWithActions(Modifier.weight(1f), content = {
            val all = Strategies.all
            Field("Strategy", state.strategy.displayName, all.map { it.displayName }, tip = "The strategy every symbol trades. Saved combos are listed too.") { state.strategy = all[it] }
            val (_, fromBacktest) = state.params()
            Text(
                if (fromBacktest) "With the parameters typed in Backtest." else "With its default parameters (pick the same strategy in Backtest to use your own).",
                Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.label,
            )
            SubHeader("Symbols", tip = "The symbols in the basket, at least two. They share one account of 10,000.") {
                Text("${state.symbols.size}", Modifier.padding(end = 12.dp), color = colors.muted, style = type.label)
            }
            state.symbols.forEach { s ->
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    SymbolAvatar(s)
                    Text(s, Modifier.weight(1f).padding(start = 12.dp), color = colors.text, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TipIconButton(TbIcons.Close, "Remove $s", "Takes $s out of the basket.", { state.remove(s) }, tint = colors.muted)
                }
            }
            Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Tip("Search for a symbol to add to the basket.") {
                    OutlinedButton(onClick = { markets.openSearch(SearchTarget.Pick("Add to basket") { state.add(it.symbol) }) }) {
                        Icon(TbIcons.Plus, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Add symbol")
                    }
                }
            }
            val lists = markets.watchlists.lists.filter { it.symbols.size >= 2 }
            if (lists.isNotEmpty()) {
                Field(
                    "Fill from a watchlist", "Choose…", lists.map { "${it.name} (${it.symbols.size})" },
                    tip = "Adds every symbol of a watchlist to the basket. Symbols already in it stay.",
                ) { i -> lists[i].symbols.forEach { state.add(it) } }
            }
            SubHeader("Timeframe", tip = Glossary.explain("timeframe"))
            ChipRow(Timeframe.entries.map { it.label }, Timeframe.entries.indexOf(state.timeframe), tips = Timeframe.entries.map { it.tip }) { state.timeframe = Timeframe.entries[it] }
            SubHeader("Positions at a time", tip = "How many symbols can be held at once.")
            val counts = listOf<Int?>(null) + (1 until state.symbols.size).toList()
            ChipRow(
                counts.map { it?.toString() ?: "One per symbol" }, counts.indexOf(state.maxPositions).coerceAtLeast(0),
                tips = counts.map { n -> n?.let { "At most $it at once; the strongest new signals take the free slots." } ?: "Every symbol can be held at the same time." },
            ) { state.maxPositions = counts[it] }
            Text("With fewer slots than symbols, the strongest new signals take the free ones; empty slots stay in cash.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.label)
            SubHeader("Allocation", tip = "How the money is split between the positions held.")
            ChipRow(
                Allocation.entries.map { it.label }, state.allocation.ordinal,
                tips = Allocation.entries.map { it.description.replaceFirstChar { c -> c.uppercase() } + "." },
            ) { state.allocation = Allocation.entries[it] }
            Text(state.allocation.description.replaceFirstChar { it.uppercase() } + ".", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.label)
            SubHeader("Rebalancing", tip = "When the positions are set back to their target shares. More often keeps the split exact and costs more fees.")
            ChipRow(
                Rebalance.entries.map { it.label }, state.rebalance.ordinal,
                tips = Rebalance.entries.map { if (it == Rebalance.None) "Never rebalances: positions drift with their prices." else "Rebalances " + it.description + "." },
            ) { state.rebalance = Rebalance.entries[it] }
            Text(state.rebalance.description.replaceFirstChar { it.uppercase() } + ".", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.label)
            Text("Fees and slippage as set in Backtest. Fills at the close, no leverage.", Modifier.padding(16.dp), color = colors.muted, style = type.label)
            state.error?.let { Text(it, Modifier.padding(horizontal = 16.dp), color = colors.warn, style = type.secondary) }
        }) {
        Button(
            onClick = { scope.launch { state.run() } },
            enabled = !state.running && state.symbols.size >= 2,
            modifier = Modifier.fillMaxWidth().padding(16.dp).height(48.dp),
        ) {
            if (state.running) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Icon(TbIcons.Play, null, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(if (state.running) "Running…" else "Run", style = type.tab)
        }
        }
    }
}

@Composable
private fun BasketResultView(state: BasketState, r: BasketResult, modifier: Modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val m = r.run.metrics
    Column(modifier.verticalScroll(rememberScrollState())) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            TipIconButton(TbIcons.Back, "Back to the settings", "Back to the basket's settings.", { state.back() })
            Text("${state.strategy.displayName} on ${r.symbols.size} symbols", color = colors.text, style = type.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        KpiGrid(
            listOf<Pair<String, @Composable () -> Unit>>(
                "Return" to { BigChange(m.totalReturn) },
                "vs buy & hold basket" to { if (r.excess.isFinite()) BigChange(r.excess) else Big("—") },
                "Max drawdown" to { BigChange(-abs(m.maxDrawdown)) },
                "Sharpe" to { Big(formatFixed(m.sharpe, 2)) },
                "Trades" to { Big("${m.trades}") },
                "Positions on average" to { Big(formatFixed(r.run.avgPositions, 1)) },
            ),
            tips = mapOf(
                "vs buy & hold basket" to "The basket's return minus that of buying every symbol in equal parts at the start and holding.",
                "Positions on average" to "How many symbols were held at the same time, on average over the test.",
            ),
        )
        Legend(listOf("Basket" to colors.series[3], "Equal-weight buy & hold" to colors.series[0]))
        LineChart(
            listOf(r.run.equity to colors.series[3], r.benchmark.equity to colors.series[0]),
            Modifier.fillMaxWidth().height(180.dp),
            description = "Equity of the basket and of equal-weight buy and hold",
            dashed = setOf(1),
            names = listOf("Basket", "Buy & hold"),
            valueText = { formatFixed(it, 0) },
        )
        if (state.skipped.isNotEmpty()) {
            Text("Left out: " + state.skipped.entries.joinToString("; ") { "${it.key} (${it.value})" }, Modifier.padding(horizontal = 16.dp), color = colors.warn, style = type.label)
        }
        SubHeader("Contribution", tip = "What each symbol added to or took from the result, as a share of the starting capital, costs included.")
        val rows = r.perSymbol()
        val maxAbs = rows.maxOf { abs(it[1] as Double) }.takeIf { it > 0 } ?: 1.0
        rows.forEach { row ->
            val v = row[1] as Double
            val pct = v / 10_000.0 * 100
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.width(112.dp)) {
                    Text(row[0] as String, color = colors.text, style = type.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${row[4]} trades · ${formatFixed((row[2] as Double) * 100, 0)} %", color = colors.muted, style = type.label, maxLines = 1)
                }
                Canvas(Modifier.weight(1f).height(10.dp).padding(horizontal = 8.dp)) {
                    val mid = size.width / 2
                    val w = (abs(v) / maxAbs * mid).toFloat()
                    drawRect(if (v >= 0) colors.up else colors.down, topLeft = androidx.compose.ui.geometry.Offset(if (v >= 0) mid else mid - w, 0f), size = androidx.compose.ui.geometry.Size(w, size.height))
                    drawLine(colors.border, androidx.compose.ui.geometry.Offset(mid, -4f), androidx.compose.ui.geometry.Offset(mid, size.height + 4f))
                }
                Box(Modifier.width(76.dp), contentAlignment = Alignment.CenterEnd) { ChangeText(pct, decimals = 1, style = type.secondary) }
            }
        }
        Text("Under each symbol: its trades and the share of the time it was held. The figure is the part of the starting capital it made or lost, costs included.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.label)
        SubHeader(
            "Correlation · candle returns",
            tip = "How alike each pair of symbols moved, from −1 (opposite) to 1 (together). A basket of highly correlated symbols spreads less risk than it seems.",
        )
        CorrelationGrid(r.symbols, r.correlation())
        correlationWarning(r.symbols, r.correlation())?.let {
            Row(
                Modifier.fillMaxWidth().padding(16.dp).clip(RoundedCornerShape(8.dp)).background(colors.warn.copy(alpha = 0.12f)).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(TbIcons.Alert, null, Modifier.size(20.dp), tint = colors.warn)
                Text(it, Modifier.padding(start = 10.dp), color = colors.text, style = type.secondary)
            }
        }
        Text("Past results do not predict future returns.", Modifier.padding(16.dp), color = colors.muted, style = type.label)
    }
}

/** Mockup C: the legs' return correlation as a heat grid. */
@Composable
private fun CorrelationGrid(symbols: List<String>, c: Array<DoubleArray>) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val short = symbols.map { it.substringBefore('/').take(5) }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp).widthIn(max = (47 + 59 * symbols.size).dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Spacer(Modifier.width(44.dp))
            short.forEach { Text(it, Modifier.weight(1f), color = colors.muted, style = type.label, textAlign = TextAlign.Center, maxLines = 1) }
        }
        c.forEachIndexed { a, row ->
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(short[a], Modifier.width(44.dp), color = colors.muted, style = type.label, maxLines = 1)
                row.forEach { v ->
                    val t = if (v.isFinite()) v.coerceIn(0.0, 1.0).toFloat() else 0f
                    Box(
                        Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(4.dp)).background(lerp(colors.surface, colors.accent, t * 0.7f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(if (v.isFinite()) formatFixed(v, 2) else "—", color = if (t > 0.6f) colors.onAccent else colors.text, style = type.label, maxLines = 1)
                    }
                }
            }
        }
    }
}
