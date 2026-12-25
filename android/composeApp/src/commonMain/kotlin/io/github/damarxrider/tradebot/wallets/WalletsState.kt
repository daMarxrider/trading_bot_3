// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.wallets

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.SecretStore
import io.github.damarxrider.tradebot.account.AssetClass
import io.github.damarxrider.tradebot.account.CashEntry
import io.github.damarxrider.tradebot.account.Closes
import io.github.damarxrider.tradebot.account.DividendInfo
import io.github.damarxrider.tradebot.account.Fill
import io.github.damarxrider.tradebot.account.Holding
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.Timeframe
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlin.time.TimeSource

private fun dayOf(ms: Long) = ms.floorDiv(86_400_000L)

private val STABLE = setOf("USDT", "USDC", "DAI", "BUSD", "TUSD", "FDUSD", "USDE")

/** The broker id the wallets' holdings carry in the portfolio. */
const val WALLETS_BROKER = "wallets"

/**
 * Daily EUR closes of a coin (desktop `eur_series`): its EUR pair, else its USDT pair converted through EUR/USDT;
 * stablecoins are worth their dollar, converted the same way. Cached per symbol for the life of this object.
 */
class WalletPrices(private val market: MarketData) {
    private val cache = HashMap<String, Closes?>()

    private suspend fun closes(pair: String): Closes? = try {
        market.history(pair, Timeframe.D1, 1500).map { it.time to it.close }.takeIf { it.isNotEmpty() }
    } catch (e: MarketDataException) {
        null
    }

    suspend fun eur(symbol: String): Closes? {
        if (symbol in cache) return cache[symbol]
        val result = closes("$symbol/EUR") ?: run {
            val eur = closes("EUR/USDT")
            when {
                eur == null -> null
                symbol in STABLE -> eur.map { it.first to 1.0 / it.second }
                else -> closes("$symbol/USDT")?.let { usdt -> convert(usdt, eur) }
            }
        }
        cache[symbol] = result
        return result
    }

    /** USDT closes divided by EUR/USDT of the same day (the last known one before it). */
    private fun convert(usdt: Closes, eur: Closes): Closes {
        val rates = eur.sortedBy { it.first }
        var k = -1
        val out = ArrayList<Pair<Long, Double>>()
        for ((t, p) in usdt.sortedBy { it.first }) {
            while (k + 1 < rates.size && dayOf(rates[k + 1].first) <= dayOf(t)) k++
            if (k >= 0) out += t to p / rates[k].second
        }
        return out
    }

    suspend fun latest(symbol: String): Double? = eur(symbol)?.lastOrNull()?.second

    /** The close on or before [timeSeconds] (the first close for earlier times). */
    fun at(series: Closes?, timeSeconds: Long): Double? {
        if (series.isNullOrEmpty()) return null
        val ms = timeSeconds * 1000
        return (series.lastOrNull { it.first <= ms } ?: series.first()).second
    }
}

/** The Wallets tab and what the Portfolio takes from it (desktop `WalletsView`). */
class WalletsState(
    private val market: MarketData,
    store: KeyValueStore,
    secrets: SecretStore,
    http: HttpClient,
    private val now: () -> Long,
    endpoints: Map<String, String> = emptyMap(),
    pacing: Pacing? = null,
) {
    val store = WalletStore(store, secrets)
    val prices = WalletPrices(market)
    private val transport = Transport(http, pacing ?: defaultPacing())
    val service = WalletService(this.store, Runner(transport), TokenLists(transport, store) { now() / 1000 }, endpoints, clock = { now() / 1000 })

    var positions by mutableStateOf<List<WalletPosition>>(emptyList())
        private set
    var notes by mutableStateOf<List<String>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
    /** Bumps whenever wallets were added or removed: the portfolio reloads. */
    var revision by mutableStateOf(0)
        private set
    var loaded by mutableStateOf(false)
        private set

    val hasWallets: Boolean get() = Chain.entries.any { store.enabledWallets(it) }
    private fun WalletStore.enabledWallets(c: Chain) = enabled(c) && wallets(c).isNotEmpty()

    var showHidden: Boolean
        get() = store.showHiddenTokens
        set(on) {
            store.showHiddenTokens = on
        }

    /** The positions priced in EUR and a note for every chain that failed. */
    private suspend fun fetch(): Pair<List<WalletPosition>, List<String>> {
        val notes = ArrayList<String>()
        val balances = ArrayList<WalletBalance>()
        for (chain in Chain.entries.filter { store.enabledWallets(it) }) {
            try {
                balances += service.balances(chain)
            } catch (e: WalletException) {
                notes += "${chain.title}: ${e.message}"
            }
        }
        notes += balances.mapNotNull { it.note }
        val priced = HashMap<String, Double?>()
        for (b in balances) for (h in b.shown) {
            val sym = if (h.contract == null) b.chain.priceSymbol else h.symbol
            if (sym !in priced) priced[sym] = prices.latest(sym)
        }
        val positions = service.positions(balances, { priced[it] }, store.showHiddenTokens)
        val missing = positions.filter { it.listed && it.price == null && it.amount > 0 }.map { it.symbol }.distinct()
        if (missing.isNotEmpty()) notes += "No price for ${missing.joinToString(", ")}: left out of the total."
        return positions to notes
    }

    suspend fun refresh() {
        loading = true
        message = null
        try {
            val (p, n) = fetch()
            positions = p.sortedByDescending { it.value ?: -1.0 }
            notes = n
            loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: WalletException) {
            message = e.message
        } finally {
            loading = false
        }
    }

    suspend fun refreshIfNeeded() {
        if (!loaded && hasWallets) refresh()
    }

    val total: Double get() = positions.sumOf { it.value ?: 0.0 }

    /** The listed, priced positions as holdings of the portfolio, in EUR. */
    fun holdings(): List<Holding> = positions.filter { it.listed && it.price != null }.groupBy { it.symbol }.map { (sym, ps) ->
        Holding(sym, ps.sumOf { it.amount }, ps.first().price!!, null, DividendInfo(), AssetClass.Crypto, WALLETS_BROKER)
    }

    /** What the performance chart takes: the wallets' history as fills, the closes that price them, and a note per chain without history. */
    class History(val fills: List<Fill>, val closes: Map<String, Closes>, val notes: List<String>) {
        /**
         * With a transaction export the cash account decides what is a flow, so each wallet fill is also a deposit or
         * withdrawal there, offset by a non-external entry: the cash balance stays as it was, the flow counts (desktop
         * `cash_flows`: only external entries are flows).
         */
        fun cashEntries(): List<CashEntry> = fills.flatMap {
            val value = (if (it.side == "buy") 1 else -1) * it.amount * it.price
            listOf(CashEntry(it.time, value, true), CashEntry(it.time, -value, false))
        }
    }

    suspend fun history(): History {
        if (!hasWallets) return History(emptyList(), emptyMap(), emptyList())
        if (!loaded) refresh()
        val amounts = HashMap<String, Double>()
        for (p in positions) if (p.listed && p.price != null) amounts[p.symbol] = (amounts[p.symbol] ?: 0.0) + p.amount
        val notes = ArrayList<String>()
        val fills = ArrayList<Fill>()
        val closes = LinkedHashMap<String, Closes>()
        for (chain in Chain.entries.filter { store.enabledWallets(it) }) {
            val moves = try {
                service.history(chain).values.flatten()
            } catch (e: WalletException) {
                notes += "${chain.title}: history unavailable (${e.message})"
                continue
            }
            for (sym in moves.map { it.symbol }.distinct()) {
                prices.eur(sym)?.let { closes[WALLET_PREFIX + sym] = it }
            }
            fills += walletFills(moves, amounts) { sym, t -> prices.at(closes[WALLET_PREFIX + sym], t) }
        }
        return History(fills, closes, notes)
    }

    // ---------------------------------------------------------------- actions
    suspend fun add(chainOrEvm: String, address: String, label: String) {
        message = null
        try {
            if (chainOrEvm == EVM_ENTRY) service.addEvmWallet(address, label) else service.addWallet(Chain.of(chainOrEvm), address, label)
            revision++
            refresh()
        } catch (e: CancellationException) {
            throw e
        } catch (e: WalletException) {
            message = e.message
        }
    }

    fun remove(w: WalletPosition) {
        store.removeWallet(w.chain, w.address)
        positions = positions.filter { !(it.chain == w.chain && it.address == w.address) }
        revision++
    }

    /** Applies the settings, then tops the decoys up. Returns how many decoys were added. */
    suspend fun ensureDecoys(): Int {
        var added = 0
        try {
            for (c in Chain.entries.filter { store.decoyOn(it) }) added += service.ensureDecoys(c)
        } catch (e: CancellationException) {
            throw e
        } catch (e: WalletException) {
            message = e.message
        }
        return added
    }

    companion object {
        const val EVM_ENTRY = "evm"

        fun defaultPacing(): Pacing {
            val start = TimeSource.Monotonic.markNow()
            return Pacing(clock = { start.elapsedNow().inWholeMilliseconds })
        }
    }
}
