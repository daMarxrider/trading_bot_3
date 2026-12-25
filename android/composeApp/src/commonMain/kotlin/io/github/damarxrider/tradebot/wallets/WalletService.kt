// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.wallets

import io.github.damarxrider.tradebot.account.Fill
import kotlin.math.abs
import kotlin.math.log10
import kotlin.random.Random

/*
 * Choosing decoys (src/tradebot/wallets/decoys.py) and the service the Wallets page and the Portfolio use
 * (src/tradebot/wallets/service.py): add wallets (with their decoys), read the balances and history of every watched
 * wallet, price them in EUR, turn the history into fills.
 */

private const val MAX_AGE_SECONDS = 30L * 24 * 3600
private const val MAX_DEPTH = 10 // blocks (pages) looked at before giving up
private const val PROBES_PER_DECOY = 8
/** More transactions than this looks like an exchange or a service, not a person. */
private val MAX_TX = mapOf(Chain.BTC to 500, Chain.SOL to 99, Chain.TRX to 199, Chain.ADA to 99)
private const val DEFAULT_MAX_TX = 1000

/** The rules a decoy must meet, besides the address type and not being excluded. */
fun isEligible(chain: Chain, cand: Candidate, probe: Probe, now: Long): Boolean =
    probe.balance > 0 && now - cand.lastSeen <= MAX_AGE_SECONDS && !probe.isContract && !probe.tagged && probe.txCount <= (MAX_TX[chain] ?: DEFAULT_MAX_TX)

class DecoyPicker(private val chain: Chain, private val explorers: Explorers, private val rng: Random = Random.Default, private val clock: () -> Long) {
    /**
     * [count] new decoys of address type [kind] not in [exclude]; a balance close to [balanceHint] is preferred where
     * the chain has enough to choose from.
     */
    suspend fun pick(kind: String, count: Int, exclude: Set<String>, balanceHint: Double? = null): List<Decoy> {
        val skip = (exclude.map { it.lowercase() } + BURN).toMutableSet()
        val pool = count * (if (balanceHint != null) 4 else 2) // more to choose from when matching a balance
        var found = gather(kind, pool, count * PROBES_PER_DECOY, skip)
        if (found.size < count) {
            throw WalletException("found only ${found.size} of $count active ${chain.title} addresses of this type to hide among; try again in a moment or lower the number")
        }
        found = if (balanceHint != null) found.sortedBy { abs(log10(it.first / balanceHint)) } else found.shuffled(rng)
        return found.take(count).map { Decoy(it.second, kind) }
    }

    /** Eligible (balance, address) pairs from ever older blocks, at most [pool] of them. */
    private suspend fun gather(kind: String, pool: Int, maxProbes: Int, skip: MutableSet<String>): List<Pair<Double, String>> {
        val found = ArrayList<Pair<Double, String>>()
        var probes = 0
        for (depth in 0 until MAX_DEPTH) {
            val cands = try {
                fresh(depth, kind, skip)
            } catch (e: WalletException) {
                if (depth == 0) throw e
                break // no older block to look at
            }
            for (cand in cands) {
                if (probes >= maxProbes || found.size >= pool) return found
                probes++
                skip += cand.address.lowercase()
                check(cand)?.let { found += it }
            }
        }
        return found
    }

    private suspend fun check(cand: Candidate): Pair<Double, String>? {
        val probe = try {
            explorers.one { it.probe(cand.address) }
        } catch (_: WalletException) {
            return null // skipping a decoy candidate the explorer could not tell about
        }
        return if (isEligible(chain, cand, probe, clock())) probe.balance to cand.address else null
    }

    private suspend fun fresh(depth: Int, kind: String, skip: Set<String>): List<Candidate> {
        val cands = explorers.one { it.candidates(depth) }
        val seen = HashSet<String>()
        val out = cands.filter { c -> c.kind == kind && c.address.lowercase() !in skip && seen.add(c.address.lowercase()) }
        return out.shuffled(rng)
    }
}

// ---------------------------------------------------------------- the service

class WalletBalance(val chain: Chain, val address: String, val label: String, val shown: List<Holding>, val hidden: List<Holding>, /** Vetted tokens whose balance is unknown. */ val unread: List<String> = emptyList()) {
    /** What the user has to know about this wallet's balances, null if all were read. */
    val note: String? get() = if (unread.isEmpty()) null else "${chain.title}: could not read ${unread.joinToString(", ")} of ${label.ifEmpty { address }}"
}

class WalletPosition(val chain: Chain, val address: String, val label: String, val symbol: String, val amount: Double, val price: Double?, val listed: Boolean = true) {
    val value: Double? get() = price?.let { it * amount }
}

class WalletService(
    val store: WalletStore,
    private val runner: Runner,
    val lists: TokenLists,
    private val endpoints: Map<String, String> = emptyMap(),
    private val rng: Random = Random.Default,
    val clock: () -> Long,
) {
    suspend fun explorers(chain: Chain): Explorers {
        val tokens = if (chain.isEvm) try {
            lists.rpcTokens(chain)
        } catch (_: WalletException) {
            emptyList() // no token list: the native balance still reads
        } else emptyList()
        return Explorers(buildClients(chain, store.keys(), tokens, endpoints), runner)
    }

    /** A rough length of one balance refresh in seconds, to tell the user what the decoys cost. */
    suspend fun refreshSeconds(chain: Chain): Double {
        val client = explorers(chain).clients.first()
        val n = store.wallets(chain).size + (if (store.decoyOn(chain)) store.decoys(chain).size else 0)
        return n * 2 * client.interval * 1.15
    }

    /** Watch [address]. With decoys on, the wallet's own new decoys are chosen first and saved in the same write. */
    suspend fun addWallet(chain: Chain, address: String, label: String = ""): String {
        var canonical = validate(chain, address)
        val ex = explorers(chain)
        if (chain == Chain.ADA && canonical.startsWith("addr")) canonical = ex.one { it.resolveStake(canonical) }
        val need = store.missingDecoys(chain, listOf(canonical))
        val fresh = if (need.isNotEmpty()) pickFor(chain, ex, need, canonical) else emptyList()
        return store.addWallet(chain, canonical, label, fresh)
    }

    /** One 0x address on every enabled EVM chain; the chains that failed are in the error. */
    suspend fun addEvmWallet(address: String, label: String = ""): List<Chain> {
        val done = ArrayList<Chain>()
        val failed = ArrayList<String>()
        for (chain in Chain.entries.filter { it.isEvm && store.enabled(it) }) {
            try {
                addWallet(chain, address, label)
                done += chain
            } catch (e: WalletException) {
                failed += "${chain.title}: ${e.message}"
            }
        }
        if (failed.isNotEmpty()) throw WalletException(failed.joinToString("; "))
        return done
    }

    /** Top the chain's decoys up to the count for every wallet. Never removes or replaces one. Returns how many were added. */
    suspend fun ensureDecoys(chain: Chain): Int {
        val need = store.missingDecoys(chain)
        if (need.isEmpty()) return 0
        val mine = store.wallets(chain)
        val fresh = pickFor(chain, explorers(chain), need, mine.firstOrNull()?.address.orEmpty())
        store.addDecoys(chain, fresh)
        return fresh.size
    }

    /** Switch an optional chain on; the EVM addresses already watched are added to it. */
    suspend fun enableChain(chain: Chain) {
        store.setEnabled(chain, true)
        if (chain.isEvm) {
            val known = Chain.entries.filter { it.isEvm && it != chain }.flatMap { store.wallets(it) }.associateBy { it.address.lowercase() }
            for (w in known.values) {
                try {
                    addWallet(chain, w.address, w.label)
                } catch (_: WalletException) {
                    // not added to this chain; the next refresh says so
                }
            }
        }
    }

    private suspend fun pickFor(chain: Chain, ex: Explorers, need: Map<String, Int>, hintFor: String): List<Decoy> {
        val exclude = (store.wallets(chain).map { it.address } + store.decoys(chain).map { it.address } + hintFor).toMutableSet()
        val picker = DecoyPicker(chain, ex, rng, clock)
        val out = ArrayList<Decoy>()
        for ((kind, count) in need) {
            val fresh = picker.pick(kind, count, exclude)
            exclude += fresh.map { it.address }
            out += fresh
        }
        return out
    }

    private fun addresses(chain: Chain): Pair<List<String>, Set<String>> {
        val mine = store.wallets(chain).map { it.address }
        val decoys = if (store.decoyOn(chain)) store.decoys(chain).map { it.address } else emptyList()
        return (mine + decoys) to mine.toSet()
    }

    suspend fun balances(chain: Chain): List<WalletBalance> {
        val (all, users) = addresses(chain)
        if (users.isEmpty()) return emptyList()
        if (chain.isEvm) lists.vetted(chain) // without the list no token can be read or shown: say so (#404)
        val answers = explorers(chain).batch(all, users) { c, a -> c.balances(a) }
        return store.wallets(chain).map { w ->
            val (shown, hidden) = splitHoldings(chain, answers.getValue(w.address).orEmpty(), lists)
            WalletBalance(chain, w.address, w.label, shown.filter { !it.unread }, hidden.filter { !it.unread }, shown.filter { it.unread }.map { it.symbol })
        }
    }

    /** Transfers per wallet address; an [UnavailableException] says why a chain has none. */
    suspend fun history(chain: Chain): Map<String, List<Transfer>> {
        val (all, users) = addresses(chain)
        if (users.isEmpty()) return emptyMap()
        return explorers(chain).batch(all, users) { c, a -> c.history(a) }.mapValues { it.value.orEmpty() }
    }

    /** The balances priced in EUR; a token without a market price counts as unlisted. */
    fun positions(balances: List<WalletBalance>, price: (String) -> Double?, showHidden: Boolean = false): List<WalletPosition> {
        val out = ArrayList<WalletPosition>()
        for (b in balances) {
            for (h in b.shown) {
                val px = price(if (h.contract == null) b.chain.priceSymbol else h.symbol)
                if (px == null && h.contract != null) {
                    if (showHidden) out += WalletPosition(b.chain, b.address, b.label, h.symbol, h.amount, null, listed = false)
                    continue
                }
                out += WalletPosition(b.chain, b.address, b.label, h.symbol, h.amount, px)
            }
            if (showHidden) out += b.hidden.map { WalletPosition(b.chain, b.address, b.label, it.symbol, it.amount, null, false) }
        }
        return out
    }
}

private const val EPS = 1e-9
private const val DAY_SECONDS = 86_400L

/** The prefix of the symbols the wallets' fills carry; the portfolio prices them in EUR (see [WalletPrices]). */
const val WALLET_PREFIX = "wallet:"

/**
 * The journal-style fills of a wallet's history: a deposit is a buy, a withdrawal a sell, at the day's EUR price
 * (cash-like: external flows, #309). The quantity before the first read transfer, `now - sum of deltas`, becomes an
 * opening deposit a day before it, so a history cut off at the explorer's page limit still ends on today's balance.
 */
fun walletFills(transfers: List<Transfer>, nowAmounts: Map<String, Double>, priceAt: (String, Long) -> Double?): List<Fill> {
    val fills = ArrayList<Fill>()
    for ((symbol, list) in transfers.groupBy { it.symbol }) {
        val now = nowAmounts[symbol] ?: continue // unlisted or unpriced: not part of the portfolio
        var moves = list
        val opening = now - moves.sumOf { it.delta }
        if (opening > EPS) moves = listOf(Transfer(moves.minOf { it.time } - DAY_SECONDS, symbol, opening)) + moves
        for (m in moves) {
            val px = priceAt(symbol, m.time) ?: continue
            fills += Fill(0, m.time * 1000, "wallet", "wallets", "", WALLET_PREFIX + symbol, if (m.delta > 0) "buy" else "sell", abs(m.delta), px, 0.0)
        }
    }
    return fills.sortedBy { it.time }
}
