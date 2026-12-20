// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.theme.screenBackground
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.heightIn
import io.github.damarxrider.tradebot.ui.SymbolName
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import io.github.damarxrider.tradebot.ui.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.backtest.Big
import io.github.damarxrider.tradebot.backtest.ChipRow
import io.github.damarxrider.tradebot.backtest.KpiGrid
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.news.rememberShareText
import io.github.damarxrider.tradebot.rememberOpenTextFile
import io.github.damarxrider.tradebot.studies.ScreenBar
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.ChangeText
import io.github.damarxrider.tradebot.ui.FixedTabs
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.formatAmount
import io.github.damarxrider.tradebot.ui.formatFixed
import io.github.damarxrider.tradebot.ui.formatPrice
import io.github.damarxrider.tradebot.ui.chartReadout
import io.github.damarxrider.tradebot.ui.drawReadout
import androidx.compose.ui.text.rememberTextMeasurer
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

/** The Journal page state: which fills are shown and which one is open. */
class JournalState(val journal: Journal) {
    var revision by mutableIntStateOf(0)
    var mode by mutableStateOf<String?>(null)
    var tag by mutableStateOf<String?>(null)
    var year by mutableStateOf<Int?>(null)
    var openFill by mutableStateOf<Int?>(null)

    fun changed() {
        revision++
    }
}

@Composable
private fun Money(v: Double, style: androidx.compose.ui.text.TextStyle = LocalTradebotType.current.secondary) = ChangeText(v, decimals = 2, suffix = "", style = style)

@Composable
private fun Badge(text: String) {
    val colors = LocalTradebotColors.current
    Text(text, Modifier.clip(RoundedCornerShape(6.dp)).background(colors.surfaceHi).padding(horizontal = 6.dp, vertical = 1.dp), color = colors.text, style = LocalTradebotType.current.label)
}

private val MODES = listOf<String?>(null, "live", "paper", "dry")

/** Trades by day (mockup A) and the summary with the exports (C); a trade opens its detail (B). */
@Composable
fun JournalPage(state: JournalState, modifier: Modifier = Modifier) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    state.revision.let { _ ->
        Column(modifier) {
            FixedTabs(
                listOf("Trades", "Summary"), tab, onSelect = { tab = it },
                tips = listOf(
                    "Every fill by day, newest first. Tap one for its result, the lots it closed, its note and tags.",
                    "Totals, daily profit and loss, results by tag, the tax-year summary, and exports.",
                ),
            )
            ChipRow(
                MODES.map { it?.replaceFirstChar { c -> c.uppercase() } ?: "All modes" }, MODES.indexOf(state.mode),
                tips = MODES.map {
                    when (it) {
                        null -> "Fills of every mode."
                        "live" -> "Only real orders with real money."
                        "paper" -> "Only orders on an exchange's test account (testnet)."
                        else -> "Only dry runs: orders a bot simulated without sending them."
                    }
                },
            ) { state.mode = MODES[it] }
            if (tab == 0) Trades(state) else Summary(state)
        }
    }
}

@Composable
private fun Trades(state: JournalState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val trades = state.journal.trades(state.mode, tag = state.tag).reversed()
    val tags = state.journal.fills.flatMap { it.tagList }.distinct().sorted()
    if (tags.isNotEmpty()) {
        val labels = listOf<String?>(null) + tags
        ChipRow(
            labels.map { it ?: "All tags" }, labels.indexOf(state.tag).coerceAtLeast(0),
            tips = labels.map { t -> t?.let { "Only fills tagged \"$it\"." } ?: "Fills with any tag or none." },
        ) { state.tag = labels[it] }
    }
    if (trades.isEmpty()) {
        Text(
            "No trades yet. Orders you place from Portfolio land here; the desktop's journal can be imported under Summary.",
            Modifier.padding(16.dp), color = colors.muted, style = type.secondary,
        )
        return
    }
    val byDay = trades.groupBy { Day.ofMillis(it.first.time) }
    LazyColumn {
        byDay.forEach { (day, rows) ->
            item(key = "d$day") {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(formatTime(rows.first().first.time, TimeStyle.Date), Modifier.weight(1f), color = colors.accent, style = type.tab)
                    val pnl = rows.mapNotNull { it.second }
                    if (pnl.isNotEmpty()) Money(pnl.sum())
                }
            }
            items(rows, key = { it.first.id }) { (f, pnl) ->
                Row(Modifier.fillMaxWidth().clickable { state.openFill = f.id }.heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        // ticker over name (#310); what and how much goes right, the tags stay under the name
                        SymbolName(f.symbol, detail = listOf(f.bot, if (f.mode != "live") f.mode else "").filter { it.isNotEmpty() }.joinToString(" · "))
                        if (f.tagList.isNotEmpty()) Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) { f.tagList.forEach { Badge(it) } }
                    }
                    Column(horizontalAlignment = Alignment.End, modifier = Modifier.padding(start = 8.dp)) {
                        Text("${f.side.replaceFirstChar { it.uppercase() }} ${formatAmount(f.amount)} × ${formatPrice(f.price)}", color = colors.muted, style = type.secondary, maxLines = 1)
                        if (pnl != null) Money(pnl) else Text("open", color = colors.muted, style = type.label)
                    }
                }
            }
        }
    }
}

/** Mockup B: the fill, the lots it closed (result, held, fees), its note and tags. */
@Composable
fun TradeDetail(state: JournalState) {
    val id = state.openFill ?: return
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val f = state.journal.fills.firstOrNull { it.id == id } ?: return
    val close = { state.openFill = null }
    PlatformBackHandler(enabled = true) { close() }
    val lots = state.journal.lots().filter { it.closeId == id }
    Box(Modifier.fillMaxSize().screenBackground().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
        Column(Modifier.align(androidx.compose.ui.Alignment.TopCenter).widthIn(max = io.github.damarxrider.tradebot.shell.READABLE_WIDTH).fillMaxSize()) {
            ScreenBar(f.symbol, lead = { TipIconButton(TbIcons.Back, "Back", "Back to the journal without saving the note and tags.", close) }, actions = {
                TipIconButton(
                    TbIcons.Trash, "Delete this fill", "Removes this fill from the journal right away; the results of the lots it closed go with it.",
                    { state.journal.delete(id); state.changed(); close() }, tint = colors.muted,
                )
            })
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                if (lots.isNotEmpty()) {
                    val held = lots.maxOf { it.days }
                    KpiGrid(
                        listOf<Pair<String, @Composable () -> Unit>>(
                            "Result" to { Money(lots.sumOf { it.pnl }, type.title.copy(fontWeight = FontWeight.SemiBold)) },
                            "Held" to { Big(if (held >= 1) "${held.toInt()} d ${((held % 1) * 24).toInt()} h" else "${(held * 24).toInt()} h ${((held * 1440) % 60).toInt()} min") },
                            "Fees" to { Big(formatPrice(lots.sumOf { it.fees })) },
                            "Term" to { Big(if (lots.any { it.term == "long" }) "Long" else "Short") },
                        ),
                        tips = mapOf(
                            "Result" to "Profit or loss of the lots this sale closed, fees included, matched first in, first out (FIFO).",
                            "Held" to "How long the longest of those lots was held.",
                            "Fees" to "The fees of the buys and of this sale.",
                            "Term" to "Long when a lot was held over a year, which some countries tax differently; else short.",
                        ),
                    )
                }
                SubHeader("Fills", tip = "The buys this sale closed (first in, first out), then the sale itself.")
                val opened = lots.map { it.openTime to it.openPrice }.distinct()
                opened.forEach { (t, p) ->
                    FillRow(if (f.side == "sell") "Buy" else "Sell", f.side == "sell", "${formatAmount(lots.filter { it.openTime == t }.sumOf { it.amount })} at ${formatPrice(p)}", formatTime(t, TimeStyle.DayClock))
                }
                FillRow(f.side.replaceFirstChar { it.uppercase() }, f.side == "buy", "${formatAmount(f.amount)} at ${formatPrice(f.price)}", "${formatTime(f.time, TimeStyle.DayClock)} · ${brokerTitle(f.broker)}" + (if (f.status.isNotEmpty()) " · ${f.status}" else "") + (if (f.fee > 0) " · fee ${formatPrice(f.fee)}" else ""))
                SubHeader("Note and tags", tip = "Your own note, and tags to group fills by, such as a strategy name. Filter by tag on the Trades tab.")
                var note by remember(id) { mutableStateOf(f.note) }
                var tags by remember(id) { mutableStateOf(f.tags) }
                OutlinedTextField(note, { note = it }, label = { Text("Note") }, minLines = 3, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp))
                OutlinedTextField(tags, { tags = it }, label = { Text("Tags") }, supportingText = { Text("Separated by commas, e.g. bot, stopped") }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp))
                Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.End) {
                    Tip("Saves the note and tags.") { Button(onClick = { state.journal.annotate(id, note, tags); state.changed(); close() }) { Text("Save") } }
                }
            }
        }
    }
}

@Composable
private fun FillRow(side: String, up: Boolean, title: String, sub: String) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.clip(RoundedCornerShape(6.dp)).background(colors.surfaceHi).padding(horizontal = 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            io.github.damarxrider.tradebot.ui.Triangle(up, if (up) colors.up else colors.down)
            Text(" $side", color = if (up) colors.up else colors.down, style = type.label)
        }
        Column(Modifier.padding(start = 12.dp)) {
            Text(title, color = colors.text, style = type.body)
            Text(sub, color = colors.muted, style = type.secondary)
        }
    }
}

/** Mockup C: totals, daily P/L, by tag, the tax-year summary, and the exports. */
@Composable
private fun Summary(state: JournalState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val share = rememberShareText()
    var importMessage by remember { mutableStateOf<String?>(null) }
    val import = rememberOpenTextFile { text ->
        if (text != null) {
            importMessage = try {
                val (added, skipped) = state.journal.importTrades(text)
                state.changed()
                "Imported $added fill${if (added == 1) "" else "s"}" + if (skipped > 0) "; $skipped were already here." else "."
            } catch (e: IllegalArgumentException) {
                e.message
            }
        }
    }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        val years = state.journal.lots(state.mode).map { it.year }.distinct().sorted()
        val yearLabels = listOf<Int?>(null) + years
        if (years.isNotEmpty()) {
            ChipRow(
                yearLabels.map { it?.toString() ?: "All years" }, yearLabels.indexOf(state.year).coerceAtLeast(0),
                tips = yearLabels.map { y -> y?.let { "Only lots closed in $it." } ?: "Lots closed in any year." },
            ) { state.year = yearLabels[it] }
        }
        val lots = state.journal.lots(state.mode, state.year)
        val fills = state.journal.fills(state.mode).filter { state.year == null || Day.ofMillis(it.time).year == state.year }
        KpiGrid(
            listOf<Pair<String, @Composable () -> Unit>>(
                "Realised" to { Money(lots.sumOf { it.pnl }, type.title.copy(fontWeight = FontWeight.SemiBold)) },
                "Closed lots" to { Big("${lots.size}") },
                "Win rate" to { Big(if (lots.isEmpty()) "—" else formatFixed(lots.count { it.pnl > 0 } * 100.0 / lots.size, 0) + " %") },
                "Per lot" to { if (lots.isEmpty()) Big("—") else Money(lots.sumOf { it.pnl } / lots.size, type.title.copy(fontWeight = FontWeight.SemiBold)) },
                "Fees" to { Big(formatPrice(fills.sumOf { it.fee })) },
                "Best" to { lots.maxOfOrNull { it.pnl }?.let { Money(it, type.title.copy(fontWeight = FontWeight.SemiBold)) } ?: Big("—") },
            ),
            tips = mapOf(
                "Realised" to "Profit or loss of every closed lot, fees included. Open positions don't count until sold.",
                "Closed lots" to "How many buy lots were closed by a sale. A sale that closes two buys counts twice.",
                "Win rate" to "The share of closed lots that made money.",
                "Per lot" to "The average result of a closed lot.",
                "Fees" to "Every fee paid on buys and sales.",
                "Best" to "The best result of a single closed lot.",
            ),
        )
        val days = lots.groupBy { Day.ofMillis(it.closeTime) }.toSortedMap().entries.toList().takeLast(40)
        val daily = days.map { (_, ls) -> ls.sumOf { it.pnl } }
        if (daily.isNotEmpty()) {
            SubHeader("Daily P/L", tip = "The realised profit or loss of the lots closed on each of the last ${daily.size} trading days. Touch a bar for its day and amount.")
            val maxAbs = daily.maxOf { kotlin.math.abs(it) }.takeIf { it > 0 } ?: 1.0
            val measurer = rememberTextMeasurer()
            var picked by remember(daily) { mutableStateOf<Int?>(null) }
            Canvas(Modifier.fillMaxWidth().height(90.dp).padding(horizontal = 16.dp).chartReadout(daily.size, slots = true) { picked = it }) {
                val w = size.width / daily.size
                val mid = size.height / 2
                daily.forEachIndexed { i, v ->
                    val h = (kotlin.math.abs(v) / maxAbs * (mid - 2)).toFloat()
                    drawRect(if (v >= 0) colors.up else colors.down, Offset(i * w + w * 0.15f, if (v >= 0) mid - h else mid), Size(w * 0.7f, h))
                }
                drawLine(colors.border, Offset(0f, mid), Offset(size.width, mid))
                picked?.let { i ->
                    val v = daily[i]
                    val sign = if (v >= 0) "▲ +" else "▼ −"
                    drawReadout(
                        (i + 0.5f) * w,
                        listOf(days[i].key.toString() to null, sign + formatPrice(kotlin.math.abs(v)) to if (v >= 0) colors.up else colors.down),
                        measurer, type.label, colors,
                    )
                }
            }
        }
        val byTag = state.journal.trades(state.mode).filter { state.year == null || Day.ofMillis(it.first.time).year == state.year }
            .flatMap { (f, pnl) -> f.tagList.ifEmpty { listOf("untagged") }.map { it to pnl } }.groupBy({ it.first }, { it.second })
        if (byTag.isNotEmpty()) {
            SubHeader("By tag", tip = "Fills and realised results per tag. Untagged fills are grouped together.")
            byTag.entries.sortedByDescending { it.value.size }.forEach { (t, ps) ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Badge(t)
                    Text("${ps.size} fill${if (ps.size == 1) "" else "s"}", Modifier.weight(1f).padding(start = 12.dp), color = colors.muted, style = type.secondary)
                    val realised = ps.filterNotNull()
                    if (realised.isNotEmpty()) Money(realised.sum()) else Text("open", color = colors.muted, style = type.label)
                }
            }
        }
        val yearly = yearlySummary(state.journal.lots(state.mode))
        if (yearly.isNotEmpty()) {
            SubHeader("Tax years (FIFO)", tip = "Gains and losses per calendar year, each sale matched with the oldest buys first (first in, first out), split into lots held up to a year and longer.")
            yearly.forEach { y ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${y.year} · ${y.lots} lots", color = colors.text, style = type.secondary)
                        Text("short ${formatPrice(y.shortTerm)} · long ${formatPrice(y.longTerm)} · fees ${formatPrice(y.fees)}", color = colors.muted, style = type.label)
                    }
                    Money(y.net)
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Tip("Shares every fill as a CSV file, the same format as the desktop's journal export.", Modifier.fillMaxWidth()) {
                FilledTonalButton(onClick = { share(state.journal.exportTrades(state.mode)) }, modifier = Modifier.fillMaxWidth(), enabled = state.journal.fills.isNotEmpty()) { Text("Export trades (CSV)") }
            }
            Tip("Shares the closed lots, matched first in, first out, with buy and sell dates, cost, proceeds and result: what a tax return asks for.", Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { share(state.journal.exportLots(state.mode, state.year)) }, modifier = Modifier.fillMaxWidth(), enabled = lots.isNotEmpty()) { Text("Export FIFO tax lots (CSV)") }
            }
            Tip("Pick the desktop journal's trades CSV. Fills that are already here are skipped.", Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = import, modifier = Modifier.fillMaxWidth()) { Text("Import the desktop's trades (CSV)") }
            }
            importMessage?.let { Text(it, color = colors.text, style = type.secondary) }
            Text("The same files as the desktop's journal export; importing skips fills that are already here.", color = colors.muted, style = type.label)
        }
        Spacer(Modifier.height(8.dp))
    }
}
