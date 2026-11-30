// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.backtest.ChipRow
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.shell.READABLE_WIDTH
import io.github.damarxrider.tradebot.studies.ScreenBar
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.formatAmount
import io.github.damarxrider.tradebot.ui.formatPrice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** A CSV to import (#269): shared to the app from another one (Scalable's export) or picked in Portfolio. */
class ImportState(private val store: KeyValueStore, private val market: MarketData, private val portfolio: PortfolioState, private val journal: JournalState) {
    var text by mutableStateOf<String?>(null)
        private set
    var kind by mutableStateOf(CsvKind.Unknown)
        private set
    var columns by mutableStateOf<List<String>>(emptyList())
        private set
    var scalable by mutableStateOf<ScalableImport?>(null)
        private set
    var broker by mutableStateOf(ManualBroker.Scalable)
    /** Ticker per ISIN: found, remembered from an earlier import, or typed. */
    val tickers = mutableStateMapOf<String, String>()
    var resolving by mutableStateOf(false)
        private set
    var addToJournal by mutableStateOf(true)
    var error by mutableStateOf<String?>(null)
    var done by mutableStateOf<String?>(null)
        private set

    fun open(csv: String, preselect: ManualBroker? = null) {
        text = csv
        error = null
        done = null
        scalable = null
        tickers.clear()
        preselect?.let { broker = it }
        val (k, cols) = detectCsv(csv)
        kind = k
        columns = cols
        if (k == CsvKind.ScalableTransactions) {
            broker = ManualBroker.Scalable
            try {
                scalable = ScalableImport(parseScalable(csv))
            } catch (e: IllegalArgumentException) {
                error = e.message
            }
        }
    }

    fun close() {
        text = null
    }

    /** Looks up a ticker for every rebuilt holding: a remembered choice, a crypto code, else Yahoo by ISIN (euro listing first). */
    suspend fun resolve() {
        val s = scalable ?: return
        resolving = true
        try {
            for (h in s.holdings) {
                if (h.isin in tickers) continue
                val ticker = store.get("isin.${h.isin}") ?: cryptoTicker(h.isin) ?: try {
                    pickListing(market.search(h.isin))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: MarketDataException) {
                    null
                }
                tickers[h.isin] = ticker.orEmpty()
            }
        } finally {
            resolving = false
        }
    }

    /** Imports the file as its kind says; the message of what happened. */
    suspend fun import() {
        error = null
        val csv = text ?: return
        when (kind) {
            CsvKind.ScalableTransactions -> {
                val s = scalable ?: return
                val mapped = s.holdings.filter { tickers[it.isin].orEmpty().isNotBlank() }
                if (mapped.isEmpty() && s.holdings.isNotEmpty()) { error = "Enter a ticker for at least one position."; return }
                mapped.forEach { store.put("isin.${it.isin}", tickers.getValue(it.isin).trim()) } // remembered for the next import
                if (s.holdings.isNotEmpty()) portfolio.importHoldings(ManualBroker.Scalable, holdingsFile(s.holdings, tickers))?.let { error = it; return }
                var added = 0
                var trades = 0
                var noTicker = 0
                if (addToJournal) {
                    val fills = s.trades.mapNotNull { r ->
                        val ticker = (tickers[r.isin] ?: store.get("isin.${r.isin}"))?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                        val shares = r.shares ?: return@mapNotNull null
                        val price = r.price ?: r.amount?.let { kotlin.math.abs(it) / shares } ?: return@mapNotNull null
                        Fill(0, r.time, "live", "scalable", "", ticker, if (effectOf(r) == Effect.Sell) "sell" else "buy", shares, price, r.fee?.let { kotlin.math.abs(it) } ?: 0.0,
                            orderId = r.reference, status = r.status.lowercase(), note = r.description, tags = "scalable import")
                    }
                    trades = fills.size
                    noTicker = s.trades.size - fills.size
                    added = journal.journal.addFills(fills)
                    journal.changed()
                }
                val skipped = s.holdings.size - mapped.size
                done = "Imported ${mapped.size} position${if (mapped.size == 1) "" else "s"} into Scalable Capital" +
                    (if (skipped > 0) " ($skipped without a ticker left out)" else "") +
                    (if (!addToJournal) "." else {
                        val notes = listOfNotNull(
                            (trades - added).takeIf { it > 0 }?.let { "$it already there" },
                            noTicker.takeIf { it > 0 }?.let { "$it of positions without a ticker, such as sold ones" },
                        )
                        ", and added $added of the ${s.trades.size} trades to the Journal" + (if (notes.isEmpty()) "." else " (${notes.joinToString("; ")}).")
                    })
            }
            CsvKind.Holdings -> {
                portfolio.importHoldings(broker, csv)?.let { error = it; return }
                done = "Imported the holdings into ${broker.title}."
            }
            CsvKind.JournalTrades -> try {
                val (added, skipped) = journal.journal.importTrades(csv)
                journal.changed()
                done = "Added $added fill${if (added == 1) "" else "s"} to the Journal" + if (skipped > 0) "; $skipped were already there." else "."
            } catch (e: IllegalArgumentException) {
                error = e.message
            }
            CsvKind.Unknown -> error = "This CSV isn't one tradebot can read."
        }
        if (done != null) runCatching { portfolio.load() }
    }
}

/** The import screen: what the file is, what it will do, then Import. */
@Composable
fun ImportScreen(state: ImportState) {
    if (state.text == null) return
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val scope = rememberCoroutineScope()
    var busy by androidx.compose.runtime.remember { mutableStateOf(false) }
    PlatformBackHandler(enabled = true) { state.close() }
    LaunchedEffect(state.text) { state.resolve() }
    Box(Modifier.fillMaxSize().background(colors.bg).windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
        Column(Modifier.align(Alignment.TopCenter).widthIn(max = READABLE_WIDTH).fillMaxSize()) {
            ScreenBar("Import CSV", lead = { IconButton(onClick = { state.close() }) { Icon(TbIcons.Close, "Close", tint = colors.text) } }, actions = {})
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                Text(state.kind.label, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = colors.text, style = type.title)
                state.done?.let {
                    Text(it, Modifier.padding(16.dp), color = colors.text, style = type.body)
                    return@Column
                }
                when (state.kind) {
                    CsvKind.ScalableTransactions -> ScalablePart(state)
                    CsvKind.Holdings -> {
                        Text("Positions with symbol, quantity and the average buy price. They replace the chosen broker's holdings.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
                        SubHeader("Broker")
                        ChipRow(ManualBroker.entries.map { it.title }, state.broker.ordinal) { state.broker = ManualBroker.entries[it] }
                    }
                    CsvKind.JournalTrades -> Text("Trades exported from tradebot's Journal. Fills that are already here are skipped.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
                    CsvKind.Unknown -> Text(
                        "tradebot reads Scalable Capital's transaction export, holdings files (symbol, quantity, avg_cost) and its own journal export. This file has the columns " +
                            state.columns.filter { it.isNotEmpty() }.joinToString().ifEmpty { "none" } + ".",
                        Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary,
                    )
                }
                state.error?.let { Text(it, Modifier.padding(16.dp), color = colors.warn, style = type.secondary) }
            }
            Button(
                enabled = !busy && !state.resolving && state.kind != CsvKind.Unknown,
                onClick = {
                    if (state.done != null) { state.close(); return@Button }
                    busy = true
                    scope.launch { try { state.import() } finally { busy = false } }
                },
                modifier = Modifier.fillMaxWidth().padding(16.dp).height(48.dp),
            ) {
                Text(
                    when {
                        state.done != null -> "Done"
                        busy -> "Importing…"
                        state.kind == CsvKind.ScalableTransactions -> "Import into Scalable Capital"
                        state.kind == CsvKind.Holdings -> "Import into ${state.broker.title}"
                        else -> "Import into the Journal"
                    },
                )
            }
        }
    }
}

@Composable
private fun ScalablePart(state: ImportState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val s = state.scalable ?: return
    val span = if (s.firstTime != null && s.lastTime != null) " from ${formatTime(s.firstTime, TimeStyle.Date)} to ${formatTime(s.lastTime, TimeStyle.Date)}" else ""
    Text(
        "${s.executed.size} executed bookings$span, ${s.trades.size} of them buys and sells." +
            if (s.notExecuted > 0) " ${s.notExecuted} not executed (pending, cancelled, expired) change nothing." else "",
        Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary,
    )
    if (s.unknown.isNotEmpty()) {
        Text(
            "Left out, check these positions: " + s.unknown.groupBy { it.type }.entries.joinToString("; ") { (t, rs) ->
                "${rs.size} × $t (line ${rs.take(3).joinToString(", ") { "${it.line}" }}${if (rs.size > 3) ", …" else ""})"
            } + ". tradebot doesn't know what they do to a position yet.",
            Modifier.padding(16.dp), color = colors.warn, style = type.secondary,
        )
    }
    SubHeader("Positions now")
    if (s.holdings.isEmpty()) Text("No open positions after these bookings.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
    s.holdings.forEach { h ->
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text(h.name.ifEmpty { h.isin }, color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    "${h.isin} · ${formatAmount(h.quantity)}" + (h.avgCost?.let { " · avg ${formatPrice(it)} ${h.currency}" } ?: " · avg cost unknown"),
                    color = colors.muted, style = type.label,
                )
            }
            val t = state.tickers[h.isin]
            if (t == null && state.resolving) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else OutlinedTextField(
                t.orEmpty(), { state.tickers[h.isin] = it.trim().uppercase() }, singleLine = true,
                placeholder = { Text("ticker") }, isError = t.isNullOrBlank(),
                modifier = Modifier.width(132.dp),
            )
        }
    }
    if (s.holdings.any { state.tickers[it.isin].isNullOrBlank() } && !state.resolving) {
        Text("No listing was found for the empty ones: type the Yahoo ticker (e.g. VWCE.DE), or leave them empty to skip them.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.label)
    }
    Text("Tickers are euro listings where Yahoo has one (Xetra first); the choice is remembered for the next import.", Modifier.padding(16.dp), color = colors.muted, style = type.label)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Also add the ${s.trades.size} trades to the Journal", color = colors.text, style = type.body)
            Text("With their fees; trades already there are skipped.", color = colors.muted, style = type.secondary)
        }
        Switch(state.addToJournal, { state.addToJournal = it })
    }
    Text("The positions replace the Scalable Capital holdings in Portfolio.", Modifier.padding(16.dp), color = colors.muted, style = type.label)
}
