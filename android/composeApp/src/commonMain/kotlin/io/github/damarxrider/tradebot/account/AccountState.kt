// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.brokers.BrokerClient
import io.github.damarxrider.tradebot.brokers.BrokerException
import io.github.damarxrider.tradebot.brokers.BrokerKeys
import io.github.damarxrider.tradebot.brokers.BrokerKind
import io.github.damarxrider.tradebot.brokers.MarketRules
import io.github.damarxrider.tradebot.brokers.PlacedOrder
import io.github.damarxrider.tradebot.data.FundamentalsClient
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.Timeframe
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** The brokers without a trading API (desktop brokers/stocks.py): their holdings come from a CSV file. */
enum class ManualBroker(val id: String, val title: String) { Scalable("scalable", "Scalable Capital"), TradeRepublic("traderepublic", "Trade Republic") }

/** Where a broker's holdings came from at the last load. */
data class BrokerSync(val title: String, val text: String, val failed: Boolean)

/** The performance periods; [key] is the desktop's `period_start` name, so both apps start on the same day (#276). */
enum class Period(val label: String, val key: String) { M1("1M", "1m"), M3("3M", "3m"), Ytd("YTD", "ytd"), Y1("1Y", "1y"), All("All", "all") }

/** The Portfolio page (desktop #169 + `build_portfolio`): holdings across brokers, allocation, performance. */
class PortfolioState(
    private val market: MarketData,
    private val store: KeyValueStore,
    val keys: BrokerKeys,
    private val http: HttpClient,
    val journal: Journal,
    private val now: () -> Long,
) {
    var fundamentals: FundamentalsClient? = null

    /** The watched crypto wallets (#312): their balances join the holdings, their history the performance. */
    var wallets: io.github.damarxrider.tradebot.wallets.WalletsState? = null

    /** Opens a picked CSV in the import screen, which tells holdings files from broker exports (#269). */
    var onCsv: ((String, ManualBroker) -> Unit)? = null

    var summary by mutableStateOf<PortfolioSummary?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var sync by mutableStateOf<List<BrokerSync>>(emptyList())
        private set
    var missing by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    /** Null = all brokers. */
    var brokerFilter by mutableStateOf<String?>(null)
    var byClass by mutableStateOf(false)

    var benchmark by mutableStateOf(store.get(KEY_BENCH) ?: "SPY")
        private set
    var period by mutableStateOf(Period.Y1)
    var perf by mutableStateOf<Performance?>(null)
        private set
    var perfError by mutableStateOf<String?>(null)
        private set

    /** The last analysis's inputs, so a period restarts without loading again. */
    private class Inputs(val fills: List<Fill>, val closes: Map<String, Closes>, val bench: Closes?, val moves: List<Move>, val cash: List<CashEntry>?)
    private var inputs: Inputs? = null

    /** How prices were made and what is doubtful, from the last analysis (#309): shown muted under the performance. */
    var priceNotes by mutableStateOf<List<String>>(emptyList())
        private set

    /** The performance restarted at [period]'s first day (desktop `performance(start=…)`, #276); null before analysing. */
    fun performanceFor(period: Period): Performance? {
        val p = perf ?: return null
        val i = inputs ?: return p
        return performance(i.fills, i.closes, i.bench, periodStart(period.key, p.history.days.last()), i.moves, i.cash) ?: p
    }
    var risk by mutableStateOf<List<RiskShare>?>(null)
        private set
    var targets by mutableStateOf(store.get(KEY_TARGETS).orEmpty())
        private set

    /** The dividends the broker paid, from Scalable's transaction export (#270); kept until the next import. */
    var distributions by mutableStateOf(readDistributions(store.get(KEY_DISTRIBUTIONS)))
        private set

    /** Fundamentals and dividend dates of the stock holdings, by symbol: the Dividends tab's next payments. */
    var snapshots by mutableStateOf<Map<String, io.github.damarxrider.tradebot.data.Snapshot>>(emptyMap())
        private set

    fun today(): io.github.damarxrider.tradebot.data.Day = io.github.damarxrider.tradebot.data.Day.ofMillis(now())

    /** Every security's dated share changes, sold ones too: the dividend history (#270). */
    var shareChanges by mutableStateOf(readShareChanges(store.get(KEY_CHANGES)))
        private set

    /** Snapshots of every security in [shareChanges] that has a ticker, by symbol. */
    var historySnapshots by mutableStateOf<Map<String, io.github.damarxrider.tradebot.data.Snapshot>>(emptyMap())
        private set

    /** Each broker's imported trades file (#277): the dates of shares its holdings file doesn't have. */
    var tradeFiles by mutableStateOf(ManualBroker.entries.associateWith { readShareChanges(store.get(KEY_TRADES + it.id)) })
        private set

    fun saveTrades(b: ManualBroker, list: List<ShareChange>) {
        tradeFiles = tradeFiles + (b to list)
        store.put(KEY_TRADES + b.id, writeShareChanges(list))
    }

    /** The history's share changes: the export's, the trades files' and the journal's live stock fills (#277), oldest first. */
    val historyChanges: List<ShareChange> get() = (shareChanges + tradeFiles.values.flatten() + journalChanges(journal.fills("live"))).sortedBy { it.day }

    /** The entitlements of the positions sold out long ago that were computed before and still hold (#322). */
    private fun keptClosed(): Map<String, List<Entitlement>> {
        val changes = historyChanges
        val tickers = tickersOf(changes.map { it.isin }.distinct())
        return ClosedPositions.closed(changes, today()).mapNotNull { isin ->
            tickers[isin]?.let { t -> ClosedPositions.read(store, changes, isin, t)?.let { isin to it } }
        }.toMap()
    }

    /** Keeps the entitlements of every closed position that has dividend data now and wasn't kept yet. */
    private fun keepClosed(alreadyKept: Set<String>) {
        val changes = historyChanges
        val tickers = tickersOf(changes.map { it.isin }.distinct())
        for (isin in ClosedPositions.closed(changes, today()) - alreadyKept) {
            val ents = entitlements(changes.filter { it.isin == isin }, tickers, historySnapshots, today())
            tickers[isin]?.let { ClosedPositions.write(store, changes, isin, it, ents) }
        }
    }

    /** Every dividend the shares held on its ex-date were entitled to: the kept ones of closed positions, the rest from the snapshots. */
    fun historyEntitlements(): List<Entitlement> {
        val changes = historyChanges
        val kept = keptClosed()
        val live = entitlements(changes.filter { it.isin !in kept }, tickersOf(changes.map { it.isin }.distinct()), historySnapshots, today())
        return (live + kept.values.flatten()).sortedWith(compareBy({ it.day }, { it.symbol }))
    }

    /** Securities whose dividends can't be looked up; a closed position with kept dividends is known. */
    fun historyUnresolved(): List<String> {
        val changes = historyChanges
        val kept = keptClosed().keys
        return unresolved(changes.filter { it.isin !in kept }, tickersOf(changes.map { it.isin }.distinct()), historySnapshots)
    }

    /** ISIN -> ticker, as the import found or the user typed them; a journal or trades-file symbol is its own ticker. */
    fun tickersOf(isins: Collection<String>): Map<String, String> {
        val ownTickers = (journalChanges(journal.fills("live")) + tradeFiles.values.flatten()).map { it.isin }.toSet()
        return isins.mapNotNull { i ->
            (store.get("isin.$i")?.takeIf { it.isNotBlank() } ?: i.takeIf { it in ownTickers })?.let { i to it }
        }.toMap()
    }

    /** The account as dated events from the transaction export (#309): trades, transfers and the cash account; kept until the next import. */
    var ledger by mutableStateOf(readLedger(store.get(KEY_LEDGER)))
        private set

    fun saveLedger(list: List<LedgerEvent>) {
        ledger = list
        store.put(KEY_LEDGER, writeLedger(list))
    }

    /** The money on the account after the last booked row (never below zero: an export that starts late lacks the opening balance). */
    val cash: Double get() = ledger.sumOf { it.cash }.coerceAtLeast(0.0)

    /** The export's own description of each ticker it could resolve (#310): the product names under the tickers. */
    fun ledgerNames(): Map<String, String> {
        val events = ledger.filter { it.isin.isNotEmpty() && it.name.isNotEmpty() }
        if (events.isEmpty()) return emptyMap()
        val tickers = tickersOf(events.map { it.isin }.distinct())
        return events.mapNotNull { ev -> tickers[ev.isin]?.takeIf { it.isNotBlank() }?.let { it to ev.name } }.toMap()
    }

    /** What sales realised, from the transaction export (#282). */
    var realisations by mutableStateOf(readRealisations(store.get(KEY_REALISED)))
        private set

    fun saveRealisations(list: List<Realisation>) {
        realisations = list
        store.put(KEY_REALISED, writeRealisations(list))
    }

    /** Total return since purchase, or null without the dated transactions (realised gains need them). */
    val totalReturn: TotalReturn?
        get() {
            val s = summary ?: return null
            if (shareChanges.isEmpty()) return null
            return totalReturn(s.holdings.mapNotNull { h -> h.cost?.let { h.value to it } }, realisations, distributions.sumOf { it.net })
        }

    fun saveShareChanges(list: List<ShareChange>) {
        shareChanges = list
        store.put(KEY_CHANGES, writeShareChanges(list))
    }

    fun saveDistributions(list: List<Distribution>) {
        distributions = list
        store.put(KEY_DISTRIBUTIONS, writeDistributions(list))
    }

    fun holdingsText(b: ManualBroker): String? = store.get("holdings.${b.id}")

    /** Saves a holdings file after checking it parses; the error, or null. */
    fun importHoldings(b: ManualBroker, text: String): String? = try {
        val positions = parseHoldings(text, b.id)
        require(positions.isNotEmpty()) { "No holdings in the file: it needs rows of symbol,quantity[,avg_cost]." }
        store.put("holdings.${b.id}", text)
        null
    } catch (e: IllegalArgumentException) {
        e.message
    }

    fun removeHoldings(b: ManualBroker) = store.remove("holdings.${b.id}")

    fun chooseBenchmark(symbol: String) {
        benchmark = symbol
        store.put(KEY_BENCH, symbol)
    }

    fun setTargets(text: String): String? {
        if (text.isNotBlank()) try {
            parseTargets(text)
        } catch (e: IllegalArgumentException) {
            return e.message
        }
        targets = text
        store.put(KEY_TARGETS, text)
        return null
    }

    /** The cash of the export belongs to Scalable Capital: it shows with all brokers and with that one (#309). */
    val shownCash: Double get() = summary?.cash?.takeIf { brokerFilter == null || brokerFilter == ManualBroker.Scalable.id } ?: 0.0

    val shown: List<Holding> get() = summary?.holdings.orEmpty().filter { brokerFilter == null || it.broker == brokerFilter }.sortedByDescending { it.value }

    /** Every broker's positions, priced (crypto against USDT, stablecoins at 1), with stock dividends. */
    private var brokerHoldings: List<Holding> = emptyList()

    /** The brokers' holdings and the wallets' (priced in EUR) as the summary. */
    private fun publish() {
        val hs = brokerHoldings + wallets?.holdings().orEmpty()
        summary = if (cash > 0) PortfolioSummary(hs, cash) else PortfolioSummary(hs)
    }

    suspend fun load(refreshWallets: Boolean = false) {
        loading = true
        try {
            val syncs = mutableListOf<BrokerSync>()
            val positions = mutableListOf<Position>()
            coroutineScope {
                keys.connected.map { kind ->
                    async {
                        try {
                            val a = BrokerClient(http, keys.credentials(kind)!!, now).account()
                            kind to Result.success(a.balances.map { Position(it.asset, it.total, null, AssetClass.Crypto, kind.id) })
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: BrokerException) {
                            kind to Result.failure<List<Position>>(e)
                        }
                    }
                }.awaitAll().forEach { (kind, r) ->
                    r.onSuccess { positions += it; syncs += BrokerSync(kind.title, "API key · ${it.size} assets", false) }
                        .onFailure { syncs += BrokerSync(kind.title, it.message ?: "failed", true) }
                }
            }
            for (b in ManualBroker.entries) {
                val text = holdingsText(b) ?: continue
                try {
                    val ps = parseHoldings(text, b.id)
                    positions += ps
                    syncs += BrokerSync(b.title, "Holdings file · ${ps.size} positions", false)
                } catch (e: IllegalArgumentException) {
                    syncs += BrokerSync(b.title, e.message ?: "unreadable", true)
                }
            }
            // by ISIN (Tradegate, in euros: the exact security the broker books) and by ticker (Yahoo, else EODHD with a
            // key; an ISIN without a ticker on EODHD alone): the one in euros wins, a gap between the two is flagged (#273)
            val tradegate = io.github.damarxrider.tradebot.data.TradegateClient(http)
            val byIsin = coroutineScope {
                positions.map { it.isin }.filter { it.isNotEmpty() }.distinct().map { isin -> async { isin to tradegate.quote(isin) } }.awaitAll()
            }.mapNotNull { (isin, q) -> q?.let { isin to it } }.toMap()
            val isinOf = positions.filter { it.isin.isNotEmpty() }.associate { priceSymbol(it) to it.isin }
            val symbols = positions.filter { it.symbol !in STABLECOINS && !(io.github.damarxrider.tradebot.data.isIsin(it.symbol) && it.isin in byIsin) }
                .map { priceSymbol(it) }.distinct()
            val quotes = if (symbols.isEmpty()) emptyMap() else try {
                market.quotes(symbols)
            } catch (e: MarketDataException) {
                emptyMap()
            }
            val chosen = (symbols + isinOf.keys).distinct().mapNotNull { sym -> choosePrice(isinOf[sym]?.let { byIsin[it] }, quotes[sym])?.let { sym to it } }.toMap()
            val (s, miss) = buildPortfolio(
                positions,
                price = { sym ->
                    chosen[sym]?.quote?.let { it.price to it.changePercent.takeIf { c -> c.isFinite() } } ?: throw MarketDataException("no quote")
                },
                dividends = { sym -> fundamentals?.load(sym)?.let { dividendInfo(it, today()) } ?: DividendInfo() },
                describe = fundamentals?.let { f -> { sym: String -> f.load(sym).fundamentals.let { it.quoteType to it.name } } },
                origin = { sym -> chosen[sym]?.let { it.quote.source to it.disagree } ?: ("" to null) },
            )
            brokerHoldings = s.holdings
            publish()
            missing = miss
            val f = fundamentals
            snapshots = if (f == null) emptyMap() else coroutineScope {
                s.holdings.filter { it.assetClass == AssetClass.Stock }.map { it.symbol }.distinct()
                    .map { sym -> async { sym to f.load(sym) } }.awaitAll().toMap() // cached a day: loaded above for the dividends
            }
            val kept = keptClosed()
            // a position sold out long ago has its dividends kept: no request for its ticker (#322)
            val held = tickersOf(historyChanges.map { it.isin }.distinct().filter { it !in kept }).values.filter { io.github.damarxrider.tradebot.data.FundamentalsParser.supported(it) }.distinct()
            historySnapshots = if (f == null) emptyMap() else coroutineScope {
                held.map { sym -> async { sym to (snapshots[sym] ?: f.load(sym)) } }.awaitAll().toMap()
            }
            keepClosed(kept.keys)
            sync = syncs
            wallets?.takeIf { it.hasWallets }?.let { w ->
                // after the brokers are shown: reading the wallets can take a while (decoys are throttled)
                if (refreshWallets || !w.loaded) w.refresh()
                publish()
                val n = w.store.wallets().size
                sync = syncs + BrokerSync("Wallets", w.message ?: "$n wallet${if (n == 1) "" else "s"} · ${w.holdings().size} assets", w.message != null)
            }
            if (brokerFilter != null && summary?.holdings.orEmpty().none { it.broker == brokerFilter }) brokerFilter = null
        } finally {
            loading = false
        }
    }

    private val settled = io.github.damarxrider.tradebot.data.SettledCloses(store) { kotlin.time.Clock.System.now().toEpochMilliseconds() }

    private suspend fun dailyCloses(symbol: String): Closes? = try {
        settled.load(symbol, 1500, market)
    } catch (e: MarketDataException) {
        null
    }

    /**
     * Performance against [benchmark], and the holdings' risk shares. From the transaction export's ledger when there is one (trades,
     * transfers and the cash account, #309), else from the journal's fills.
     */
    suspend fun analyse() {
        val key = analysisKey()
        val at = now()
        if (key == analysedKey && perf != null && at - analysedAt < ANALYSIS_FRESH_MS) return // reopening the tab: nothing changed (#324)
        analysedKey = null
        perfError = null
        val events = ledger
        val tickers = if (events.isEmpty()) emptyMap() else tickersOf(events.map { it.isin }.filter { it.isNotEmpty() }.distinct())
        val account = if (events.isEmpty()) null else accountInputs(events, tickers)
        val wallet = wallets?.takeIf { it.hasWallets }?.history()
        val fills = (account?.fills ?: journal.fills("real")) + wallet?.fills.orEmpty()
        // with a transaction export only the cash account's external entries are flows: a wallet's deposits are added there too
        val cashEntries = account?.cash?.let { it + wallet?.cashEntries().orEmpty() }
        val moves = account?.moves.orEmpty()
        val symbols = (fills.map { it.symbol } + moves.map { it.symbol } + summary?.holdings.orEmpty().filter { it.symbol !in STABLECOINS }.map { holdingSymbol(it) }).distinct()
            .filter { !it.startsWith(io.github.damarxrider.tradebot.wallets.WALLET_PREFIX) } // priced in EUR by the wallets, below
        val raw = coroutineScope { symbols.map { s -> async { s to dailyCloses(s) } }.awaitAll() }.mapNotNull { (s, c) -> c?.let { s to it } }.toMap().toMutableMap()
        wallet?.let { raw.putAll(it.closes) }
        val rules = account?.let {
            val names = events.filter { it.isin.isNotEmpty() && it.name.isNotEmpty() }.associate { (tickers[it.isin]?.takeIf { t -> t.isNotBlank() } ?: it.isin) to it.name }
            val currencies = HashMap<String, String>()
            symbols.filter { s -> s in raw }.forEach { s -> currencies[s] = currencyOf(s) }
            val rates = HashMap<String, Closes?>()
            PriceRules(
                currencyOf = { currencies[it].orEmpty() },
                fx = { cur ->
                    val unit = when (cur) { "GBp", "GBX" -> "GBP"; "ZAc" -> "ZAR"; "ILA" -> "ILS"; else -> cur.uppercase() }
                    if (unit == BASE_CURRENCY) null else rates.getOrPut(unit) { dailyCloses("EUR$unit=X") }
                },
                names = names, byCoin = store.get(io.github.damarxrider.tradebot.settings.AppSettings.KEY_ETPS) == "true",
            )
        }
        val closes = if (rules == null) raw else {
            val out = LinkedHashMap<String, Closes>()
            for ((s, c) in raw.toMap()) {
                if (s.startsWith(io.github.damarxrider.tradebot.wallets.WALLET_PREFIX) || (s !in fills.map { it.symbol }.toSet() && s !in moves.map { it.symbol }.toSet())) { out[s] = c; continue }
                val priced = rules.apply(s, c) { other -> raw[other] ?: dailyCloses(other)?.also { raw[other] = it } } ?: continue
                val (aligned, note) = rebaseToFills(priced, fills.filter { it.symbol == s })
                if (note != null) rules.notes[s] = listOfNotNull(rules.notes[s], note).joinToString("; ")
                out[s] = aligned
            }
            out
        }
        val bench = dailyCloses(benchmark)
        perf = if (fills.isEmpty() && moves.isEmpty() && cashEntries.isNullOrEmpty()) null else performance(fills, closes, bench, null, moves, cashEntries)
        inputs = Inputs(fills, closes, bench, moves, cashEntries)
        priceNotes = perf?.let { p ->
            priceNotes(p.summary, rules?.notes.orEmpty(), if (account == null) emptyList() else checkPrices(fills, closes, p.history.days.last()))
        }.orEmpty() + wallet?.notes.orEmpty()
        if (perf == null) perfError = "No fills in the journal yet: performance is rebuilt from your trades (place orders here, or import the desktop's journal)."
        else if (bench == null) perfError = "No prices for the benchmark $benchmark."
        val held = summary?.holdings.orEmpty().filter { it.value > 0 && it.symbol !in STABLECOINS }.associateBy { holdingSymbol(it) }.filterKeys { it in closes }
        risk = if (held.size >= 2) {
            val total = held.values.sumOf { it.value }
            riskContributions(closes.filterKeys { it in held }, held.mapValues { it.value.value / total }).takeIf { it.isNotEmpty() }
        } else null
        analysedKey = key
        analysedAt = at
    }

    /** A listing's currency never changes: kept as `cur.<symbol>` once known, instead of loading its fundamentals each time (#324). */
    private suspend fun currencyOf(symbol: String): String {
        store.get(CURRENCY_KEY + symbol)?.takeIf { it.isNotBlank() }?.let { return it }
        val found = fundamentals?.let { f -> runCatching { f.load(symbol).fundamentals.currency }.getOrDefault("") }.orEmpty()
        if (found.isNotBlank()) store.put(CURRENCY_KEY + symbol, found)
        return found
    }

    private var analysedKey: Int? = null
    private var analysedAt = 0L

    /** What the analysis is built from; the same key within [ANALYSIS_FRESH_MS] means the result still stands (#324). */
    private fun analysisKey(): Int = listOf(
        benchmark, ledger, journal.fills("real").size, journal.fills("live").size,
        summary?.holdings.orEmpty().map { it.symbol to it.quantity },
        store.get(io.github.damarxrider.tradebot.settings.AppSettings.KEY_ETPS),
    ).hashCode()

    /** The rebalancing plan for the typed targets, or null. */
    fun rebalancePlan(tolerance: Double = 0.0): List<RebalanceRow>? {
        val s = summary ?: return null
        val t = runCatching { parseTargets(targets) }.getOrNull() ?: return null
        val values = s.holdings.groupBy { holdingSymbol(it) }.mapValues { (_, hs) -> hs.sumOf { it.value } }
        val prices = s.holdings.associate { holdingSymbol(it) to it.price }
        return rebalance(values, prices, t, tolerance)
    }

    companion object {
        /** The last analysis is reused this long when its inputs are unchanged. */
        const val CURRENCY_KEY = "cur."
        const val ANALYSIS_FRESH_MS = 10 * 60_000L

        const val KEY_BENCH = "portfolio.benchmark"
        const val KEY_TARGETS = "portfolio.targets"
        const val KEY_DISTRIBUTIONS = "portfolio.distributions.scalable"
        const val KEY_CHANGES = "portfolio.changes.scalable"
        const val KEY_TRADES = "portfolio.trades."
        const val KEY_REALISED = "portfolio.realised.scalable"
        const val KEY_LEDGER = "portfolio.ledger.scalable"

        /** Holdings named as the journal does: stocks bare, crypto "BTC/USDT". */
        fun holdingSymbol(h: Holding): String = if (h.assetClass == AssetClass.Crypto && '/' !in h.symbol) "${h.symbol}/USDT" else h.symbol
    }
}

/** The order ticket: one order through a connected exchange, confirmed with the screen lock, kept in the journal. */
class OrderState(private val keys: BrokerKeys, private val http: HttpClient, private val market: MarketData, private val journal: Journal, private val now: () -> Long) {
    var open by mutableStateOf(false)
    var broker by mutableStateOf<BrokerKind?>(null)
    var symbol by mutableStateOf("BTC/USDT")
    var side by mutableStateOf("buy")
    var type by mutableStateOf("market")
    var amountText by mutableStateOf("")
    var priceText by mutableStateOf("")
    var rules by mutableStateOf<MarketRules?>(null)
        private set
    var lastPrice by mutableStateOf<Double?>(null)
        private set
    var error by mutableStateOf<String?>(null)
    var placing by mutableStateOf(false)
        private set
    var placed by mutableStateOf<PlacedOrder?>(null)
        private set

    /** Called after a placed order was written to the journal. */
    var onRecorded: () -> Unit = {}

    val connected: List<BrokerKind> get() = keys.connected

    fun isTestnet(kind: BrokerKind): Boolean = keys.credentials(kind)?.testnet == true

    fun start(symbol: String? = null, side: String = "buy") {
        broker = broker?.takeIf { it in keys.connected } ?: keys.connected.firstOrNull()
        symbol?.let { this.symbol = it }
        this.side = side
        amountText = ""
        priceText = ""
        error = null
        placed = null
        rules = null
        open = true
    }

    /** Loads the market's rules and last price for the ticket. */
    suspend fun prepare() {
        val kind = broker ?: return
        error = null
        try {
            rules = BrokerClient(http, keys.credentials(kind) ?: return, now).rules(symbol)
            lastPrice = market.quotes(listOf(symbol))[symbol]?.price
        } catch (e: CancellationException) {
            throw e
        } catch (e: BrokerException) {
            rules = null
            error = e.message
        } catch (e: MarketDataException) {
            error = e.message
        } catch (e: IllegalArgumentException) {
            rules = null
            error = e.message
        }
    }

    /** The order as typed and rounded, or why it can't go out. */
    fun check(): Pair<Double, Double?>? {
        val r = rules ?: return null.also { error = error ?: "Loading the market's rules…" }
        val amount = amountText.replace(',', '.').toDoubleOrNull() ?: return null.also { error = "Enter the amount in ${r.base}." }
        val price = if (type == "limit") priceText.replace(',', '.').toDoubleOrNull() ?: return null.also { error = "Enter the limit price in ${r.quote}." } else null
        r.check(r.roundAmount(amount), price ?: lastPrice ?: 0.0)?.let { error = it; return null }
        error = null
        return r.roundAmount(amount) to price?.let { r.roundPrice(it) }
    }

    /** Sends the order (after the user confirmed it) and records the fill in the journal. */
    suspend fun place() {
        val kind = broker ?: return
        val r = rules ?: return
        val (amount, price) = check() ?: return
        placing = true
        try {
            val creds = keys.credentials(kind) ?: throw BrokerException("The ${kind.title} keys are gone; add them in Settings.")
            val o = BrokerClient(http, creds, now).placeOrder(r, side, type, amount, price, lastPrice ?: price ?: 0.0, "tb${now()}")
            placed = o
            // as the desktop's Journal.record_order: the filled amount, or the ordered one while it is still open
            journal.record(
                symbol, side, if (o.filled > 0) o.filled else o.amount, o.averagePrice ?: price ?: lastPrice ?: 0.0, now(), fee = o.fee,
                mode = if (creds.testnet) "paper" else "live", broker = kind.id, orderId = o.id, status = o.status, tags = "manual",
            )
            onRecorded()
        } catch (e: CancellationException) {
            throw e
        } catch (e: BrokerException) {
            error = e.message
        } finally {
            placing = false
        }
    }
}
