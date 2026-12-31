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
import io.github.damarxrider.tradebot.brokers.Credentials
import io.github.damarxrider.tradebot.brokers.MarketRules
import io.github.damarxrider.tradebot.brokers.PlacedOrder
import io.github.damarxrider.tradebot.brokers.needsPrice
import io.github.damarxrider.tradebot.brokers.spendsQuote
import io.github.damarxrider.tradebot.data.FundamentalsClient
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.Timeframe
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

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

    /**
     * The performance restarted at [period]'s first day (desktop `performance(start=…)`, #276); null before analysing.
     * Computed on [Dispatchers.Default] (#359): a large portfolio takes tens of milliseconds.
     */
    suspend fun performanceFor(period: Period): Performance? {
        val p = perf ?: return null
        val i = inputs ?: return p
        return withContext(Dispatchers.Default) {
            performance(i.fills, i.closes, i.bench, periodStart(period.key, p.history.days.last()), i.moves, i.cash) ?: p
        }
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

    /** What the portfolio holds, for the symbol search. */
    fun heldSymbols(): List<io.github.damarxrider.tradebot.data.SymbolInfo> = summary?.holdings.orEmpty().filter { it.symbol !in STABLECOINS }.map { holdingInfo(it) }

    /** The companies inside the funds (#421), of the [summary] it was made for; null before the X-ray tab asked. */
    var xray by mutableStateOf<XRay?>(null)
        private set

    /** Asks for the funds' holdings (kept a week) and works out [xray]; the names of direct stocks come from [snapshots]. */
    suspend fun loadXRay() {
        val s = summary ?: return
        val f = fundamentals ?: return
        val funds = coroutineScope {
            s.holdings.filter { it.kind == "etf" }.map { it.symbol }.distinct().map { sym -> async { sym to f.fund(sym) } }.awaitAll().toMap()
        }
        val made = withContext(Dispatchers.Default) { xray(s.holdings, funds) { snapshots[it]?.fundamentals?.name.orEmpty() } }
        if (s === summary) xray = made
    }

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
    val historyChanges: List<ShareChange>
        get() {
            // built again only when an input changed: the dividend history reads it several times per frame (#359)
            val key = Triple(shareChanges, tradeFiles, journal.fills("live"))
            changesMemo?.let { (k, v) -> if (k.first === key.first && k.second === key.second && k.third == key.third) return v }
            val covered = tradeFiles.filterValues { it.isNotEmpty() }.keys.map { it.id }.toSet() + (if (shareChanges.isEmpty()) emptySet() else setOf("scalable"))
            return (shareChanges + tradeFiles.values.flatten() + journalChanges(key.third, covered)).sortedBy { it.day }.also { changesMemo = key to it }
        }
    private var changesMemo: Pair<Triple<List<ShareChange>, Map<ManualBroker, List<ShareChange>>, List<Fill>>, List<ShareChange>>? = null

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
            return totalReturn(s.holdings.mapNotNull { h -> h.cost?.let { h.value to it } }, money.realisations(realisations), shownDistributions.sumOf { it.net })
        }

    /** Converts the dividends and sales into [currency] (#347), with the rates fetched at the last [load]. */
    var money by mutableStateOf(Money(BASE_CURRENCY, emptyMap()))
        private set

    /** The booked dividends in [currency], each at its pay day's rate. */
    val shownDistributions: List<Distribution> get() = money.distributions(distributions)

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

    /** Reads the benchmark and targets again (a sync wrote them, #345). */
    fun reloadSetup() {
        benchmark = store.get(KEY_BENCH) ?: "SPY"
        targets = store.get(KEY_TARGETS).orEmpty()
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

    val shown: List<Holding>
        get() {
            // filtered and sorted again only when the summary or the broker changed: read several times per frame (#359)
            val s = summary
            val b = brokerFilter
            shownMemo?.let { (k, v) -> if (k.first === s && k.second == b) return v }
            return s?.holdings.orEmpty().filter { b == null || it.broker == b }.sortedByDescending { it.value }.also { shownMemo = (s to b) to it }
        }
    private var shownMemo: Pair<Pair<PortfolioSummary?, String?>, List<Holding>>? = null

    /** Every broker's positions, priced (crypto against USDT, stablecoins at 1), with stock dividends. */
    private var brokerHoldings: List<Holding> = emptyList()

    /** The portfolio currency (#347) the summary is in: the brokers' prices, costs and dividends converted at [load]. */
    var currency by mutableStateOf(BASE_CURRENCY)
        private set

    /** One euro in [currency] at the last [load] (the wallets and the cash account are in euros); null without a rate. */
    var eurToBase by mutableStateOf<Double?>(1.0)
        private set

    /** The brokers' holdings, the wallets' and the cash account, all in [currency], as the summary. */
    private fun publish() {
        val k = eurToBase
        val hs = brokerHoldings + if (k == null) emptyList() else wallets?.holdings().orEmpty().map { it.copy(price = it.price * k) }
        val c = if (k == null) 0.0 else cash * k
        summary = if (c > 0) PortfolioSummary(hs, c) else PortfolioSummary(hs)
    }

    /** The price rules of one load or analysis: everything in the portfolio currency, rates as `<base><code>=X` closes (#347). */
    private fun priceRules(names: Map<String, String> = emptyMap(), byCoin: Boolean = false): PriceRules {
        val base = io.github.damarxrider.tradebot.settings.AppSettings.portfolioCurrency(store)
        val rates = HashMap<String, Closes?>()
        return PriceRules(
            currencyOf = { currencyOf(it) },
            fx = { unit -> if (rates.containsKey(unit)) rates[unit] else dailyCloses("$base$unit=X").also { rates[unit] = it } },
            names = names, byCoin = byCoin, base = base,
        )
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
            // every amount in the portfolio currency (#347): a price by its quote's currency, a cost by the broker's, dividends by the listing's
            val rules = priceRules()
            currency = rules.base
            eurToBase = rules.amount(1.0, "EUR")
            val costs = positions.map { p -> p.copy(avgCost = rules.amount(p.avgCost, rules.bookedIn(priceSymbol(p), p.broker))) }
            val (s, miss) = buildPortfolio(
                costs,
                price = { sym ->
                    val q = chosen[sym]?.quote ?: throw MarketDataException("no quote")
                    val cur = if ('/' in sym) rules.quoteOf(sym) else q.currency.ifEmpty { rules.quoteOf(sym) }
                    val px = rules.amount(q.price, cur) ?: throw MarketDataException("no ${rules.base} rate for $cur")
                    px to q.changePercent.takeIf { c -> c.isFinite() }
                },
                dividends = { sym ->
                    fundamentals?.load(sym)?.let { snap ->
                        val d = dividendInfo(snap, today())
                        val cur = snap.fundamentals.currency
                        DividendInfo(rules.amount(d.forwardAnnual, cur) ?: 0.0, rules.amount(d.trailingAnnual, cur) ?: 0.0)
                    } ?: DividendInfo()
                },
                describe = fundamentals?.let { f -> { sym: String -> f.load(sym).fundamentals.let { it.quoteType to it.name } } },
                origin = { sym -> chosen[sym]?.let { it.quote.source to it.disagree } ?: ("" to null) },
                dollar = { rules.amount(1.0, "USD") ?: throw MarketDataException("no ${rules.base} rate for USD") },
            )
            brokerHoldings = s.holdings
            publish()
            missing = if (eurToBase == null) miss + ("EUR" to "no ${rules.base} rate: the wallets and the cash account are left out") else miss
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
            // the rates the dividends and sales are converted with, fetched now so the screens convert without waiting (#347)
            val units = (listOf("EUR") + (snapshots.values + historySnapshots.values).map { it.fundamentals.currency } + keptClosed().values.flatten().map { it.currency })
                .map { unitOf(it).first }.filter { it.isNotEmpty() && it != rules.base }.distinct()
            money = Money(rules.base, units.mapNotNull { u -> rules.fx(u)?.takeIf { it.isNotEmpty() }?.let { u to daily(it) } }.toMap())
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
        val names = if (account == null) emptyMap() else events.filter { it.isin.isNotEmpty() && it.name.isNotEmpty() }.associate { (tickers[it.isin]?.takeIf { t -> t.isNotBlank() } ?: it.isin) to it.name }
        // journal fills as much as an export's: everything in the portfolio currency, as the closes will be (#347)
        val rules = priceRules(names, byCoin = store.get(io.github.damarxrider.tradebot.settings.AppSettings.KEY_ETPS) == "true")
        val fills = rules.fills((account?.fills ?: journal.fills("real")) + wallet?.fills.orEmpty())
        // with a transaction export only the cash account's external entries are flows: a wallet's deposits are added there too
        val cashEntries = rules.cash(account?.cash?.let { it + wallet?.cashEntries().orEmpty() })
        val moves = account?.moves.orEmpty()
        val symbols = (fills.map { it.symbol } + moves.map { it.symbol } + summary?.holdings.orEmpty().filter { it.symbol !in STABLECOINS }.map { holdingSymbol(it) }).distinct()
            .filter { !it.startsWith(io.github.damarxrider.tradebot.wallets.WALLET_PREFIX) } // priced in EUR by the wallets, below
        val raw = coroutineScope { symbols.map { s -> async { s to dailyCloses(s) } }.awaitAll() }.mapNotNull { (s, c) -> c?.let { s to it } }.toMap().toMutableMap()
        wallet?.let { raw.putAll(it.closes) }
        // pricing in the portfolio currency and lining the closes up with the fills: off the main thread too (#359)
        val closes = withContext(Dispatchers.Default) {
            val out = LinkedHashMap<String, Closes>()
            val traded = fills.map { it.symbol }.toSet() + moves.map { it.symbol }
            for ((s, c) in raw.toMap()) {
                if (s.startsWith(io.github.damarxrider.tradebot.wallets.WALLET_PREFIX)) { rules.plain(s, c)?.let { out[s] = it }; continue } // euros
                if (s !in traded) { out[s] = c; continue }
                val priced = rules.apply(s, c) { other -> raw[other] ?: dailyCloses(other)?.also { raw[other] = it } } ?: continue
                val (aligned, note) = rebaseToFills(priced, fills.filter { it.symbol == s })
                if (note != null) rules.notes[s] = listOfNotNull(rules.notes[s], note).joinToString("; ")
                out[s] = aligned
            }
            out
        }
        val bench = rules.plain(benchmark, dailyCloses(benchmark))
        val held = summary?.holdings.orEmpty().filter { it.value > 0 && it.symbol !in STABLECOINS }
            .groupBy { holdingSymbol(it) }.mapValues { (_, hs) -> hs.sumOf { it.value } } // one symbol may be held at several brokers (#418)
            .filterKeys { it in closes }
        // the valuation, the price checks and the risk shares off the main thread (#359); the state is set back here
        val (newPerf, notes, newRisk) = withContext(Dispatchers.Default) {
            val p = if (fills.isEmpty() && moves.isEmpty() && cashEntries.isNullOrEmpty()) null else performance(fills, closes, bench, null, moves, cashEntries)
            val n = p?.let { priceNotes(it.summary, rules.notes, if (account == null) emptyList() else checkPrices(fills, closes, it.history.days.last(), base = rules.base)) }
            val r = if (held.size >= 2) {
                val total = held.values.sum()
                riskContributions(closes.filterKeys { it in held }, held.mapValues { it.value / total }).takeIf { it.isNotEmpty() }
            } else null
            Triple(p, n, r)
        }
        perf = newPerf
        inputs = Inputs(fills, closes, bench, moves, cashEntries)
        priceNotes = notes.orEmpty() + wallet?.notes.orEmpty()
        if (perf == null) perfError = "No fills in the journal yet: performance is rebuilt from your trades (place orders here, or import the desktop's journal)."
        else if (bench == null) perfError = "No prices for the benchmark $benchmark."
        risk = newRisk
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
        io.github.damarxrider.tradebot.settings.AppSettings.portfolioCurrency(store),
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
        fun holdingInfo(h: Holding): io.github.damarxrider.tradebot.data.SymbolInfo = io.github.damarxrider.tradebot.data.SymbolInfo(holdingSymbol(h))
            .let { if (h.kind == "etf") it.copy(category = io.github.damarxrider.tradebot.data.SymbolCategory.Etfs) else it }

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

    /** An order the exchange didn't answer to: it may have gone through, so nothing else is sent before it is looked up (#425). */
    private class Unanswered(
        val creds: Credentials, val rules: MarketRules, val side: String, val type: String, val amount: Double, val price: Double?,
        val last: Double?, val clientId: String, val at: Long,
    )

    private var unanswered by mutableStateOf<Unanswered?>(null)

    /** Whether the next tap looks an unanswered order up instead of placing one. */
    val checking: Boolean get() = unanswered != null

    private fun Unanswered.note() = "${creds.kind.title} didn't answer: the order to $side ${rules.symbol} may have gone through. Check it before you send another."

    /** What [rules] and [lastPrice] belong to; the ticket may already show another pair. */
    private var prepared: Pair<BrokerKind, String>? = null
    private var preparing = 0

    private fun clearMarket() {
        rules = null
        lastPrice = null
        prepared = null
    }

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
        error = unanswered?.note()
        placed = null
        clearMarket()
        open = true
    }

    /** Loads the market's rules and last price for the ticket. An answer that comes after a newer call is dropped. */
    suspend fun prepare() {
        val run = ++preparing
        clearMarket()
        val kind = broker ?: return
        val pair = symbol
        error = unanswered?.note()
        try {
            val loaded = BrokerClient(http, keys.credentials(kind) ?: return, now).rules(pair)
            if (run != preparing) return
            rules = loaded
            prepared = kind to pair
            val price = market.quotes(listOf(pair))[pair]?.takeUnless { it.old }?.price // days old: no price to order with
            if (run == preparing) lastPrice = price
        } catch (e: CancellationException) {
            throw e
        } catch (e: BrokerException) {
            if (run == preparing) error = e.message
        } catch (e: MarketDataException) {
            if (run == preparing) error = e.message
        } catch (e: IllegalArgumentException) {
            if (run == preparing) error = e.message
        }
    }

    /** The order as typed and rounded, or why it can't go out. */
    fun check(): Pair<Double, Double?>? {
        val r = rules?.takeIf { prepared == broker?.to(symbol) } ?: return null.also { error = error ?: "Loading the market's rules…" }
        val amount = amountText.replace(',', '.').toDoubleOrNull() ?: return null.also { error = "Enter the amount in ${r.base}." }
        val price = if (type == "limit") priceText.replace(',', '.').toDoubleOrNull() ?: return null.also { error = "Enter the limit price in ${r.quote}." } else null
        r.check(r.roundAmount(amount), price ?: lastPrice ?: 0.0)?.let { error = it; return null }
        broker?.takeIf { it.spendsQuote(side, type) && lastPrice == null }?.let { error = it.needsPrice(symbol); return null }
        error = null
        return r.roundAmount(amount) to price?.let { r.roundPrice(it) }
    }

    /** Sends the order (after the user confirmed it) and records the fill in the journal. */
    suspend fun place() {
        unanswered?.let { return lookUp(it) }
        val kind = broker ?: return
        val r = rules ?: return
        val (amount, price) = check() ?: return
        val (side, last) = side to lastPrice // the ticket may change while the order is out
        placing = true
        var sent: Unanswered? = null
        try {
            val creds = keys.credentials(kind) ?: throw BrokerException("The ${kind.title} keys are gone; add them in Settings.")
            val at = now()
            sent = Unanswered(creds, r, side, type, amount, price, last, "tb$at", at)
            unanswered = sent // until an answer comes; a cancelled request may have arrived too
            val o = BrokerClient(http, creds, now).placeOrder(r, side, type, amount, price, last ?: price ?: 0.0, sent.clientId)
            unanswered = null
            book(sent, o)
        } catch (e: CancellationException) {
            throw e
        } catch (e: BrokerException) {
            if (!e.unsure) unanswered = null
            error = if (e.unsure && sent != null) "${e.message}\n${sent.note()}" else e.message
        } finally {
            placing = false
        }
    }

    private fun book(s: Unanswered, o: PlacedOrder) {
        placed = o
        // as the desktop's Journal.record_order: the filled amount, or the ordered one while it is still open
        journal.record(
            s.rules.symbol, s.side, if (o.filled > 0) o.filled else o.amount, o.averagePrice ?: s.price ?: s.last ?: 0.0, s.at, fee = o.fee,
            mode = if (s.creds.testnet) "paper" else "live", broker = s.creds.kind.id, orderId = o.id, status = o.status, tags = "manual",
        )
        onRecorded()
    }

    /** Asks the exchange what became of [s]: booked when it is there, forgotten when it surely isn't. */
    private suspend fun lookUp(s: Unanswered) {
        placing = true
        val name = s.creds.kind.title
        try {
            val o = BrokerClient(http, s.creds, now).findOrder(s.rules, s.clientId, s.at, s.amount, s.price)
            when {
                o != null && o.filled <= 0 && o.status in DEAD -> {
                    unanswered = null
                    error = "$name has the order, but it ended without buying or selling anything. You can send it again."
                }
                o != null -> {
                    unanswered = null
                    error = null
                    book(s, o)
                }
                now() - s.at < ARRIVAL_MS -> error = "$name doesn't have the order yet, but it may still arrive. Check again in half a minute."
                else -> {
                    unanswered = null
                    error = "$name never got the order, so nothing was bought or sold. You can send it again."
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: BrokerException) {
            error = "${e.message}\n${s.note()}"
        } finally {
            placing = false
        }
    }

    private companion object {
        /** The exchanges refuse a request older than this (Pionex: 20 s), so an order not there by then never comes. */
        const val ARRIVAL_MS = 30_000L
        val DEAD = setOf("canceled", "cancelled", "rejected", "expired", "expired_in_match", "closed")
    }
}
