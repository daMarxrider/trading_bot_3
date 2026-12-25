// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.theme.screenBackground
import io.github.damarxrider.tradebot.sync.saveDocument
import io.github.damarxrider.tradebot.ui.rememberAppScope
import io.github.damarxrider.tradebot.ui.BackgroundLoad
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
import io.github.damarxrider.tradebot.ui.Button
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
import androidx.compose.runtime.snapshotFlow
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import io.github.damarxrider.tradebot.ui.ScrollWithActions
import io.github.damarxrider.tradebot.ui.TipIconButton

/** A CSV to import (#269): shared to the app from another one (Scalable's export) or picked in Portfolio. */
class ImportState(
    private val store: KeyValueStore,
    private val market: MarketData,
    private val portfolio: PortfolioState,
    private val journal: JournalState,
    private val http: io.ktor.client.HttpClient,
) {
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
    /** Leaves Scalable's holdings as they are when there are any: set for a rebuilt export from a sync, whose costs can differ (#407). */
    var keepHoldings = false
    var error by mutableStateOf<String?>(null)
    var done by mutableStateOf<String?>(null)
        private set

    fun open(csv: String, preselect: ManualBroker? = null) {
        text = csv
        error = null
        done = null
        scalable = null
        tickers.clear()
        unsettled.clear()
        forgotten.clear()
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
        trades = null
        if (k == CsvKind.Trades) {
            try {
                trades = parseTrades(csv)
            } catch (e: IllegalArgumentException) {
                error = e.message
            }
        }
    }

    /** The trades file's share changes (#277), read when it was opened. */
    var trades by mutableStateOf<List<ShareChange>?>(null)
        private set

    /** Opens a shared file and returns once it is imported or closed; until then a restarted screen has to open it again (#430). */
    suspend fun openShared(csv: String) {
        open(csv)
        snapshotFlow { text == null || done != null }.first { it }
    }

    fun close() {
        text = null
    }

    /**
     * A ticker for every rebuilt holding, by its ISIN only (never by name): a remembered choice; a crypto code; the
     * ISIN's euro listings from OpenFIGI (Xetra first), the first one Yahoo has a price for; else Yahoo's search by
     * ISIN (euro listing first). None found: the field stays empty and the position is priced by its ISIN.
     */
    suspend fun resolve() {
        val s = scalable ?: return
        resolving = true
        try {
            val related = isinRelations(s.rows)
            val got = lookUp(s.holdings.map { it.isin }.filter { it !in tickers }, s.firstTrades, related, formerlyBorrowed(s.rows, related))
            tickers.putAll(got.mapValues { it.value.ticker })
            got.forEach { (isin, k) ->
                if (k.settled) unsettled.remove(isin) else unsettled[isin] = k.ticker
                if (k.ticker.isBlank() && store.get("isin.$isin") != null) forgotten += isin
            }
        } finally {
            resolving = false
        }
    }

    /** First and last epoch day of [symbol]'s daily history; null without any (or when the source fails). */
    private suspend fun span(symbol: String): Pair<Long, Long>? = try {
        market.history(symbol, io.github.damarxrider.tradebot.data.Timeframe.D1, 4000).let { c ->
            if (c.isEmpty()) null else c.first().time.floorDiv(86_400_000L) to c.last().time.floorDiv(86_400_000L)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: MarketDataException) {
        null
    }

    /** Holdings whose ticker is a remembered pick kept because nothing was found (#387): not marked `isin.v5.` on import unless the
     *  field was changed, so they are looked up again next time. */
    private val unsettled = mutableMapOf<String, String>()

    /** Holdings whose remembered ticker the lookup let go ([keptTicker]: the rights' borrowed one, #387): forgotten on import while
     *  the field stays empty, or [AccountState.tickersOf] would keep using it. */
    private val forgotten = mutableSetOf<String>()

    /**
     * Tickers of [isins] as [resolve] finds them, as [keptTicker] decides ("" when nothing is found and nothing remembered). A
     * listing is chosen by its price history (#309, [pickByHistory]): thin listings have a quote but one day of chart. The euro lines of the ISIN and of the ISINs it is the same
     * security as by corporate actions ([isinRelations], #314) come first, then Yahoo's search, the home exchanges and Wikidata
     * ([pickFor]). A remembered pick made before these rules (no `isin.v5.` mark) is judged again, and kept when its history covers the first trade ([first], epoch millis per ISIN) and is current,
     * unless the old rules took the ISIN for another one's new line ([borrowed], [formerlyBorrowed], #387). When nothing is found (no
     * listing, or a source failed) the remembered pick stays, unsettled, and is looked up again next import.
     */
    private suspend fun lookUp(
        isins: List<String>, first: Map<String, Long> = emptyMap(), related: Map<String, List<String>> = emptyMap(), borrowed: Set<String> = emptySet(),
    ): Map<String, KeptTicker> {
        val remembered = isins.associateWith { store.get("isin.$it") ?: cryptoTicker(it) }
        val settled = remembered.filter { (isin, t) -> t != null && (cryptoTicker(isin) != null || store.get("isin.v5.$isin") != null) }
        val stored = remembered.mapNotNull { (isin, t) -> t?.let { isin to it } }.toMap()
        val open = isins.filter { it !in settled }
        val groups = open.associateWith { relatedGroup(it, related) }
        val wanted = groups.values.flatten().distinct()
        val figi = if (open.isEmpty()) emptyMap() else io.github.damarxrider.tradebot.data.OpenFigiClient(http).listings(wanted)
        val wikidata = io.github.damarxrider.tradebot.data.WikidataClient(http)
        val found = isins.filter { it !in settled }.associateWith { isin ->
            run {
                val firstDay = first[isin]?.floorDiv(86_400_000L) ?: (Long.MAX_VALUE / 4)
                val got = io.github.damarxrider.tradebot.data.pickFor(
                    groups.getValue(isin), figi, firstDay, rememberedCandidate(isin, stored, borrowed),
                    span = { span(it) },
                    search = { q -> try { market.search(q).map { it.symbol } } catch (e: CancellationException) { throw e } catch (e: MarketDataException) { emptyList() } },
                    wikidata = { wikidata.symbols(it, kotlin.time.Clock.System.now().toEpochMilliseconds()) },
                )
                got.pick?.let { return@run it }
                val priced = if (got.euro.isEmpty()) emptyMap() else try {
                    market.quotes(got.euro)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: MarketDataException) {
                    emptyMap()
                }
                got.euro.firstOrNull { priced[it]?.price?.let { p -> p > 0 } == true }
                    ?: got.searched.takeIf { it.isNotEmpty() }?.let { hits -> pickListing(hits.map { io.github.damarxrider.tradebot.data.SymbolInfo(it) }) }
            }.orEmpty()
        }
        return isins.associateWith { isin -> settled[isin]?.let { KeptTicker(it, true) } ?: keptTicker(isin, found.getValue(isin), stored, borrowed) }
    }

    /** Imports the file as its kind says; the message of what happened. */
    suspend fun import() {
        error = null
        val csv = text ?: return
        when (kind) {
            CsvKind.ScalableTransactions -> {
                val s = scalable ?: return
                val mapped = s.holdings.filter { tickers[it.isin].orEmpty().isNotBlank() }
                mapped.forEach { // remembered for the next import, marked as chosen by the history rule (#309) unless only kept (#387)
                    val t = tickers.getValue(it.isin).trim()
                    store.put("isin.${it.isin}", t)
                    if (unsettled[it.isin]?.trim() != t) store.put("isin.v5.${it.isin}", "1")
                }
                forgotten.filter { tickers[it].isNullOrBlank() }.forEach { store.remove("isin.$it") }
                val keep = keepHoldings && !portfolio.holdingsText(ManualBroker.Scalable).isNullOrBlank()
                if (s.holdings.isNotEmpty() && !keep) portfolio.importHoldings(ManualBroker.Scalable, holdingsFile(s.holdings, tickers))?.let { error = it; return }
                val received = distributions(s.rows)
                portfolio.saveDistributions(received) // the whole export: replaces the last import's
                // the dividend history needs every security ever held, sold ones too (#270): their tickers are looked up
                // and remembered like the holdings'; one remembered before the v5 rules is looked up again (#387), kept when
                // nothing is found, and forgotten for an ISIN the old rules took for another one's new line ([keptTicker])
                val changes = shareChanges(s.rows)
                val sold = changes.map { it.isin }.distinct().filter { it !in tickers && (store.get("isin.$it") == null || store.get("isin.v5.$it") == null) }
                val related = isinRelations(s.rows)
                lookUp(sold, s.firstTrades, related, formerlyBorrowed(s.rows, related)).forEach { (isin, k) ->
                    when {
                        k.settled -> { store.put("isin.$isin", k.ticker); store.put("isin.v5.$isin", "1") }
                        k.ticker.isBlank() -> store.remove("isin.$isin")
                    }
                }
                portfolio.saveLedger(ledgerEvents(s.rows)) // trades, transfers and the cash account: the performance page's source (#309)
                portfolio.saveShareChanges(changes)
                portfolio.saveRealisations(s.realisations)
                saveDocument(store, ManualBroker.Scalable.id, "transactions", csv) // packed, for a sync (#336)
                var added = 0
                var trades = 0
                var noTicker = 0
                if (addToJournal) {
                    val fills = s.trades.mapNotNull { r ->
                        // the journal's symbol: the ticker, else the ISIN (as the holding)
                        val ticker = ((tickers[r.isin] ?: store.get("isin.${r.isin}"))?.trim()?.takeIf { it.isNotEmpty() } ?: r.isin).takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                        val shares = r.shares ?: return@mapNotNull null
                        val price = r.price ?: r.amount?.let { kotlin.math.abs(it) / shares } ?: return@mapNotNull null
                        Fill(0, r.time, "live", "scalable", "", ticker, if (effectOf(r) == Effect.Sell) "sell" else "buy", shares, price, r.fee?.let { kotlin.math.abs(it) } ?: 0.0,
                            orderId = r.reference, status = r.status.lowercase(), note = r.description, tags = "scalable import")
                    }
                    trades = fills.size
                    noTicker = 0
                    added = journal.journal.addFills(fills)
                    journal.changed()
                }
                val byIsin = s.holdings.size - mapped.size
                done = "Imported ${s.holdings.size} position${if (s.holdings.size == 1) "" else "s"} into Scalable Capital" +
                    (if (byIsin > 0) " ($byIsin without a ticker, priced by ISIN)" else "") +
                    (if (received.isEmpty()) "" else ", with ${received.size} dividend${if (received.size == 1) "" else "s"} received") +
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
            CsvKind.Trades -> {
                val list = trades ?: return
                portfolio.saveTrades(broker, list) // replaces this broker's last trades file
                saveDocument(store, broker.id, "trades", csv)
                val n = list.map { it.isin }.distinct().size
                done = "Imported ${list.size} trade${if (list.size == 1) "" else "s"} of $n " +
                    "${if (n == 1) "security" else "securities"} into ${broker.title}'s dividend history."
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
    val scope = rememberAppScope()
    var busy by androidx.compose.runtime.remember { mutableStateOf(false) }
    PlatformBackHandler(enabled = true) { state.close() }
    BackgroundLoad("import", state.text) { state.resolve() }
    Box(Modifier.fillMaxSize().screenBackground().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
        Column(Modifier.align(Alignment.TopCenter).widthIn(max = READABLE_WIDTH).fillMaxSize()) {
            ScreenBar("Import CSV", lead = { TipIconButton(TbIcons.Close, "Close", "Closes without importing anything.", { state.close() }) }, actions = {})
            ScrollWithActions(Modifier.weight(1f), content = form@{
                Text(state.kind.label, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = colors.text, style = type.title)
                state.done?.let {
                    Text(it, Modifier.padding(16.dp), color = colors.text, style = type.body)
                    return@form
                }
                when (state.kind) {
                    CsvKind.ScalableTransactions -> ScalablePart(state)
                    CsvKind.Holdings -> {
                        Text("Positions with symbol, quantity and the average buy price. They replace the chosen broker's holdings.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
                        BrokerChoice(state, "The broker these positions are at. Its holdings in Portfolio are replaced by the file's.") { "Import as the holdings at $it." }
                    }
                    CsvKind.Trades -> {
                        val t = state.trades.orEmpty()
                        val noon = { d: io.github.damarxrider.tradebot.data.Day -> formatTime(d.epochDay * 86_400_000L + 12 * 3_600_000L, TimeStyle.Date) }
                        Text(
                            (if (t.isEmpty()) "" else "${t.size} trade${if (t.size == 1) "" else "s"} from ${noon(t.first().day)} to ${noon(t.last().day)}. ") +
                                "Buys and sales (a negative quantity) with their dates: the Dividends history counts the shares held on each ex-date from them. Holdings stay as they are.",
                            Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary,
                        )
                        BrokerChoice(state, "The broker these trades were made at. Its earlier trades file is replaced by this one.") { "Import as the trades at $it." }
                    }
                    CsvKind.JournalTrades -> Text("Trades exported from tradebot's Journal. Fills that are already here are skipped.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
                    CsvKind.Unknown -> Text(
                        "tradebot reads Scalable Capital's transaction export, holdings files (symbol, quantity, avg_cost), trades files (date, symbol, quantity) and its own journal export. This file has the columns " +
                            state.columns.filter { it.isNotEmpty() }.joinToString().ifEmpty { "none" } + ".",
                        Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary,
                    )
                }
                state.error?.let { Text(it, Modifier.padding(16.dp), color = colors.warn, style = type.secondary) }
            }) {
            Button(
                enabled = !busy && !state.resolving && state.kind != CsvKind.Unknown && !(state.kind == CsvKind.Trades && state.trades == null),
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
                        state.kind == CsvKind.Holdings || state.kind == CsvKind.Trades -> "Import into ${state.broker.title}"
                        else -> "Import into the Journal"
                    },
                )
            }
            }
        }
    }
}

/** Which manual broker the file goes to; [chipTip] says what importing as that broker's does. */
@Composable
private fun BrokerChoice(state: ImportState, tip: String, chipTip: (String) -> String) {
    SubHeader("Broker", tip = tip)
    ChipRow(
        ManualBroker.entries.map { it.title }, state.broker.ordinal,
        tips = ManualBroker.entries.map { chipTip(it.title) },
    ) { state.broker = ManualBroker.entries[it] }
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
            "Left out: ${s.unknown.size} booking${if (s.unknown.size == 1) "" else "s"} of a kind tradebot doesn't know yet. Check these positions:",
            Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp), color = colors.warn, style = type.secondary,
        )
        s.unknown.forEach { r ->
            Text(
                "Line ${r.line}, ${formatTime(r.time, TimeStyle.Date)}: ${r.type} · ${r.description} (${r.isin}) · shares ${r.shares?.let { formatAmount(it) } ?: "–"} · amount ${r.amount?.let { formatPrice(it) } ?: "–"}",
                Modifier.padding(horizontal = 16.dp, vertical = 2.dp), color = colors.warn, style = type.label,
            )
        }
    }
    SubHeader("Positions now", tip = "What you hold after every booking in the file, with the ticker used for its chart. Edit a ticker if the guess is wrong.")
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
                placeholder = { Text("by ISIN") },
                modifier = Modifier.width(132.dp),
            )
        }
    }
    if (s.holdings.any { state.tickers[it.isin].isNullOrBlank() } && !state.resolving) {
        Text("No ticker for the empty ones: they're priced by their ISIN (Tradegate, in euros) and have no chart. Type a Yahoo ticker (e.g. VWCE.DE) to chart them.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.label)
    }
    Text("Prices come by ISIN first (Tradegate, in euros). Tickers, for charts, are the ISIN's euro listings (Xetra first); the choice is remembered for the next import.", Modifier.padding(16.dp), color = colors.muted, style = type.label)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Also add the ${s.trades.size} trades to the Journal", color = colors.text, style = type.body)
            Text("With their fees; trades already there are skipped.", color = colors.muted, style = type.secondary)
        }
        Switch(state.addToJournal, { state.addToJournal = it })
    }
    Text("The positions replace the Scalable Capital holdings in Portfolio.", Modifier.padding(16.dp), color = colors.muted, style = type.label)
}
