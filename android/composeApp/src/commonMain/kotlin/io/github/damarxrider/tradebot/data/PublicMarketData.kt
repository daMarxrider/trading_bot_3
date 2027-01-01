// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The desktop's provider order (src/tradebot/data/engine.py): crypto from Binance first and Yahoo as the fallback
 * (a pair Binance lacks, or Binance blocked in the user's country), everything else from Yahoo and, with the user's
 * key, EODHD as the fallback for days and weeks (#273). A security known only by its ISIN is asked for by its first
 * listing on OpenFIGI, then of EODHD.
 */
class PublicMarketData(
    private val binance: BinanceClient,
    private val yahoo: YahooClient,
    clock: () -> Long = monotonicClock(),
    /** ISIN and WKN lookups (#263); null: search by ticker and name only. */
    private val figi: OpenFigiClient? = null,
    /** The second source for stocks (#273); null or without a key: Yahoo only. */
    private val eodhd: EodhdClient? = null,
) : MarketData {
    /** Binance's pair list is ~150 kB, so search keeps it for a while instead of fetching it per keystroke. */
    private val pairs = TtlCache<Unit, List<SymbolInfo>>(PAIRS_TTL_MS, clock)

    /** Whether an ETF paid dividends in the last year, for its share class in search. */
    private val payouts = TtlCache<String, Boolean>(PAYOUTS_TTL_MS, clock)

    /** ISIN -> Yahoo symbol of its first listing (null: none), for positions known only by their ISIN. */
    private val listings = HashMap<String, String?>()
    private val listingsLock = Mutex()

    override suspend fun candles(symbol: String, timeframe: Timeframe): List<Candle> = cryptoFirst(symbol) { crypto ->
        if (crypto) binance.candles(symbol, timeframe)
        else stockFirst(symbol, timeframe, { yahoo.candles(it, timeframe) }) { it.candles(symbol, timeframe, spanDays(timeframe, 500)) }
    }

    override suspend fun latest(symbol: String, timeframe: Timeframe): List<Candle> = cryptoFirst(symbol) { crypto ->
        if (crypto) binance.candles(symbol, timeframe, limit = 3)
        else stockFirst(symbol, timeframe, { yahoo.candles(it, timeframe, latestRange(timeframe)) }) { it.candles(symbol, timeframe, 14) }
    }

    override suspend fun history(symbol: String, timeframe: Timeframe, bars: Int): List<Candle> = cryptoFirst(symbol) { crypto ->
        when {
            crypto -> binance.history(symbol, timeframe, bars)
            // daily and weekly bars go back to the listing; intraday ranges are capped by Yahoo itself
            timeframe == Timeframe.D1 || timeframe == Timeframe.W1 -> stockFirst(symbol, timeframe, { yahoo.candles(it, timeframe, "max").takeLast(bars) }) {
                it.candles(symbol, timeframe, spanDays(timeframe, bars)).takeLast(bars)
            }
            else -> yahoo.candles(symbol, timeframe)
        }
    }

    override suspend fun quotes(symbols: List<String>): Map<String, Quote> = coroutineScope {
        val results = symbols.distinct().map { symbol ->
            async {
                try {
                    Result.success(cryptoFirst(symbol) { crypto -> if (crypto) binance.quote(symbol) else stockFirst(symbol, Timeframe.D1, { yahoo.quote(it).copy(symbol = symbol) }) { it.quote(symbol) } })
                } catch (e: MarketDataException) {
                    Result.failure(e)
                }
            }
        }.awaitAll()
        val found = results.mapNotNull { it.getOrNull() }.associateBy { it.symbol }
        if (found.isEmpty() && results.isNotEmpty()) throw results.first().exceptionOrNull()!!
        found
    }

    override suspend fun orderBook(symbol: String, levels: Int): OrderBook {
        if (!isCrypto(symbol)) throw DepthUnavailableException(symbol)
        return binance.orderBook(symbol, levels)
    }

    override suspend fun search(query: String): List<SymbolInfo> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return coroutineScope {
            val crypto = async { attempt { pairs.getOrLoad(Unit) { binance.pairs() } } }
            val other = async { attempt { yahoo.search(q) } }
            val ids = async { attempt { identifierMatches(q) } }
            val (pairList, pairError) = crypto.await()
            val (searched, yahooError) = other.await()
            val exact = q.uppercase().takeIf { t -> LISTING.matches(t) && searched.orEmpty().none { it.symbol == t } }?.let { yahoo.listing(it) }
            val listed = if (exact == null) searched else listOf(exact) + searched.orEmpty()
            val typed = q.lowercase()
            val asTyped = (pairList.orEmpty() + listed.orEmpty()).any { m -> (rank(q, m) ?: 9) <= NAME_PREFIX }
            val name = if (listed == null) "" else if (typed in BRANDS) typed else if (!asTyped) meant(q) else ""
            suspend fun ask(text: String) = attempt { yahoo.search(text) }.first.orEmpty()
            val company = BRANDS[name]
            val brands = if (company == null) emptyList() else {
                ask(company).filter { it.name.lowercase().startsWith(company) }.map { it.copy(via = name.replaceFirstChar(Char::uppercase)) }
            }
            var yahooList = listed
            if (listed != null && company == null && canBeMisspelled(q)) {
                // ahead of what only has a similar ticker: "tsela" is Tesla, then the funds on TSLA
                if (name.isNotEmpty() && listed.none { " $name" in " ${it.name.lowercase()}" }) yahooList = ask(name).filter { near(q, it) } + listed
                // still nothing close: Yahoo's fuzzy search misses "xiami", but "xia" has Xiaomi
                if (!asTyped && yahooList.orEmpty().none { near(q, it) }) yahooList = yahooList.orEmpty() + ask(q.take(3)).filter { near(q, it) }
            }
            val (idList, _) = ids.await()
            if (pairList == null && yahooList == null && idList.isNullOrEmpty()) {
                throw MarketDataException("Search failed. ${pairError?.message}; ${yahooError?.message}")
            }
            val merged = mergeSearch(q, pairList.orEmpty(), yahooList.orEmpty(), idList.orEmpty() + brands)
            withPayouts(merged, q)
        }
    }

    override suspend fun recent(symbol: String, days: Int): List<Candle> = cryptoFirst(symbol) { crypto ->
        if (crypto) binance.history(symbol, Timeframe.D1, days)
        else stockFirst(symbol, Timeframe.D1, { yahoo.candles(it, Timeframe.D1, yahooRange(days)) }) { it.candles(symbol, Timeframe.D1, days) }
    }

    override suspend fun name(symbol: String): String? = if (isCrypto(symbol)) null else yahoo.name(symbol)

    /** OpenFIGI's listings of an ISIN or WKN; nothing for any other query. */
    private suspend fun identifierMatches(q: String): List<SymbolInfo> {
        val client = figi ?: return emptyList()
        val id = q.trim().uppercase()
        return when {
            isIsin(id) -> figiMatches(client.mapping(id, "ID_ISIN"), "ISIN $id")
            isWkn(id) -> figiMatches(client.mapping(id, "ID_WERTPAPIER"), "WKN $id")
            else -> emptyList()
        }
    }

    /** The share class of the first few ETFs whose name doesn't say it: Dist if they paid in the last year. */
    private suspend fun withPayouts(matches: List<SymbolInfo>, q: String): List<SymbolInfo> = coroutineScope {
        val ask = matches.filter { it.category == SymbolCategory.Etfs && shareClass(it).isEmpty() }.take(PAYOUT_CHECKS)
        val paid = ask.map { m -> async { m.symbol to attempt { payouts.getOrLoad(m.symbol) { yahoo.paidDividends(m.symbol) ?: false } }.first } }
            .awaitAll().filter { it.second == true }.map { it.first }.toSet()
        val out = matches.map { if (it.symbol in paid) it.copy(share = "Dist") else it }
        // one ISIN is one share class: what one listing shows holds for all
        val known = if (isIsin(q)) out.firstNotNullOfOrNull { shareClass(it).ifEmpty { null } } else null
        if (known == null) out else out.map { if (it.category == SymbolCategory.Etfs) it.copy(share = known) else it }
    }

    /**
     * Runs [fetch] with `crypto = true` for a pair and, if Binance fails, once more with `crypto = false` so Yahoo
     * answers; both messages end up in the error if neither can.
     */
    private suspend fun <T> cryptoFirst(symbol: String, fetch: suspend (crypto: Boolean) -> T): T {
        if (!isCrypto(symbol)) return fetch(false)
        return try {
            fetch(true)
        } catch (first: MarketDataException) {
            try {
                fetch(false)
            } catch (second: MarketDataException) {
                throw MarketDataException("$symbol: ${first.message}; ${second.message}", second)
            }
        }
    }

    /**
     * Yahoo, else EODHD where it has a key and serves [timeframe]; both messages end up in the error if neither can.
     * An ISIN (a position without a ticker) is asked of Yahoo by its first listing on OpenFIGI, Xetra first, the way
     * search finds it (#263), so it needs no key; EODHD looks the ISIN up itself.
     */
    private suspend fun <T> stockFirst(symbol: String, timeframe: Timeframe, yahooFetch: suspend (String) -> T, eodhdFetch: suspend (EodhdClient) -> T): T {
        val second = eodhd?.takeIf { it.serves(timeframe) }
        val first = try {
            return yahooFetch(if (isIsin(symbol)) listing(symbol) else symbol)
        } catch (e: MarketDataException) {
            e
        }
        if (second == null) throw first
        return try {
            eodhdFetch(second)
        } catch (other: MarketDataException) {
            throw MarketDataException("$symbol: ${first.message}; ${other.message}", other)
        }
    }

    /** The Yahoo symbol of [isin]'s first listing on OpenFIGI, looked up once a session (a failed request is retried). */
    private suspend fun listing(isin: String): String {
        val client = figi ?: throw MarketDataException("$isin: no ticker to ask Yahoo for")
        val (known, cached) = listingsLock.withLock { (isin in listings) to listings[isin] }
        val found = if (known) cached else {
            figiMatches(client.mapping(isin, "ID_ISIN"), "ISIN $isin").firstOrNull()?.symbol.also { listingsLock.withLock { listings[isin] = it } }
        }
        return found ?: throw MarketDataException("$isin: OpenFIGI knows no listing to ask Yahoo for")
    }

    private suspend fun <T> attempt(block: suspend () -> T): Pair<T?, MarketDataException?> = try {
        block() to null
    } catch (e: CancellationException) {
        throw e
    } catch (e: MarketDataException) {
        null to e
    }

    companion object {
        /** The smallest Yahoo chart range that covers [days] calendar days. */
        fun yahooRange(days: Int): String = when {
            days <= 5 -> "5d"
            days <= 30 -> "1mo"
            days <= 90 -> "3mo"
            days <= 180 -> "6mo"
            days <= 365 -> "1y"
            days <= 730 -> "2y"
            days <= 1825 -> "5y"
            else -> "max"
        }

        /**
         * The short Yahoo range [latest] asks for: enough for the last two bars of [timeframe] across a weekend or a
         * holiday, instead of the timeframe's whole range (5 years of daily bars) on every chart refresh (#360).
         */
        fun latestRange(timeframe: Timeframe): String = when (timeframe) {
            Timeframe.M1 -> "1d"
            Timeframe.W1 -> "1mo"
            else -> "5d"
        }

        /** Calendar days that hold [bars] candles of [timeframe] (days: weekends and holidays left out). */
        fun spanDays(timeframe: Timeframe, bars: Int): Int = if (timeframe == Timeframe.W1) bars * 7 + 7 else bars * 7 / 5 + 10

        const val PAIRS_TTL_MS = 30 * 60_000L
        const val PAYOUTS_TTL_MS = 24 * 60 * 60_000L
        const val PAYOUT_CHECKS = 4
        const val MAX_RESULTS = 30
    }
}

/**
 * Exchange pairs before Yahoo (so "sol" offers the tradable SOL/USDT ahead of Yahoo's SOL/USD), ranked as the
 * desktop's `symbols.rank`. Binance pairs borrow the coin's name from Yahoo's crypto results ("Solana USD" ->
 * "Solana"), since the pair list has none.
 */
/** An ISIN: two letters, nine letters or digits, a check digit (IE00B5BMR087). */
/**
 * One ranked list: the listings an ISIN or WKN names first ([ids], from OpenFIGI), then the crypto pairs and Yahoo by
 * text rank, each ETF share class before a second listing of one (#263).
 */
fun mergeSearch(query: String, pairs: List<SymbolInfo>, yahoo: List<SymbolInfo>, ids: List<SymbolInfo> = emptyList()): List<SymbolInfo> {
    if (isIsin(query)) {
        // Yahoo matches an ISIN itself; the listings' symbols and names don't contain it, so the text ranking would drop
        // them. Yahoo's name reads better than OpenFIGI's abbreviation.
        val id = query.trim().uppercase()
        val named = yahoo.firstOrNull { it.name.isNotBlank() }?.name
        val listings = ids.map { if (named != null) it.copy(name = named) else it } + yahoo.map { it.copy(via = "ISIN $id") }
        return listings.distinctBy { it.symbol }.take(PublicMarketData.MAX_RESULTS)
    }
    val coinNames = yahoo.filter { it.category == SymbolCategory.Crypto && it.name.isNotBlank() }
        .associate { it.symbol.substringBefore('/') to it.name.substringBeforeLast(' ').ifBlank { it.name } }
    val named = pairs.map { p -> coinNames[p.symbol.substringBefore('/')]?.let { p.copy(name = it) } ?: p }
    val seen = HashSet<String>()
    val ranked = (named + yahoo)
        .mapIndexedNotNull { i, m -> score(query, m)?.let { Triple(it, i, m) } }
        .sortedWith(compareBy({ it.first }, { it.second }))
        .let { all -> if (all.any { it.first <= NAME_PREFIX }) all.filter { rank(query, it.third) != null } else all } // spelled right: no guesses
        .map { it.third }
    // a WKN's listings first: its digits may be some other market's ticker as well
    return classesFirst((ids + ranked).filter { seen.add(it.symbol) }).take(PublicMarketData.MAX_RESULTS)
}

/** A ticker with its exchange's suffix, typed in full: `XNAS.F`. */
private val LISTING = Regex("[A-Z0-9-]{1,15}\\.[A-Z]{1,3}")

/** [found] with the user's [own] symbols that match [query] in front (as the desktop); what the search says of a symbol is kept. */
fun withOwn(query: String, own: List<SymbolInfo>, found: List<SymbolInfo>): List<SymbolInfo> {
    val known = found.associateBy { it.symbol }
    val mine = own.distinctBy { it.symbol }.mapNotNull { m -> rank(query, m)?.let { it to (known[m.symbol] ?: m) } }.sortedBy { it.first }.map { it.second }
    // nothing matches as typed: the user's own symbols a typo away ("xaomi", which no search finds)
    val guesses = if (mine.isEmpty() && found.none { (rank(query, it) ?: 9) <= NAME_PREFIX }) own.filter { near(query, it) }.map { known[it.symbol] ?: it } else emptyList()
    return (mine + guesses + found).distinctBy { it.symbol }
}

/** Lower is better, null = no match: exact symbol < symbol prefix < name word prefix < contains. */
fun rank(query: String, match: SymbolInfo): Int? {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return null
    val symbol = match.symbol.lowercase()
    val name = match.name.lowercase()
    val base = symbol.substringBefore('/').substringBefore('.').substringBefore('-') // "sol" -> SOL/USDT, "sap" -> SAP.DE
    val compact = symbol.replace("/", "") // "btcusdt" finds BTC/USDT
    return when {
        q == symbol || q == base || q == compact -> 0
        symbol.startsWith(q) || compact.startsWith(q) -> 1
        name.startsWith(q) || name.split(' ').any { it.startsWith(q) } -> 2
        q in symbol || q in name -> 3
        else -> null
    }
}

/** [rank] of a name with a word that starts with the query; anything after it is a weak match. */
private const val NAME_PREFIX = 2

/**
 * [rank], and between a name that starts with the query and one that only has it somewhere inside, a name a typo away
 * ([near]): "xiami" lists Xiaomi before the warrant "SG#XIAMIRC2705E" (as the desktop's `symbols.score`).
 */
fun score(query: String, match: SymbolInfo): Double? {
    val found = rank(query, match)
    return if ((found == null || found > NAME_PREFIX) && near(query, match)) NAME_PREFIX + 0.5 else found?.toDouble()
}

/**
 * Whether [query] may be matched loosely: a name of four characters or more. Never a digit or a pair's or listing's
 * sign: an ISIN or WKN a digit off is another security.
 */
fun canBeMisspelled(query: String): Boolean = query.trim().let { q -> q.length >= 4 && q.all { it.isLetter() || it in " &'-" } }

/**
 * Whether the name, from any of its words on, starts with [query] but for a typo (two from eight letters on): a letter
 * missing, added, wrong or swapped with its neighbour. "xiami" is near "XIAOMI-W".
 */
fun near(query: String, match: SymbolInfo): Boolean {
    if (!canBeMisspelled(query) || " / " in match.name) return false // an exchange pair's "SOL / USDT" is no name
    val q = query.trim().lowercase()
    val words = match.name.lowercase().split(' ').filter { it.isNotEmpty() }
    val allowed = if (q.length < 8) 1 else 2
    return words.indices.any { i -> typos(q, words.drop(i).joinToString(" ").take(q.length + allowed)) <= allowed }
}

/** What people call a company its listing's name doesn't say. */
private val BRANDS = linkedMapOf(
    "google" to "alphabet", "youtube" to "alphabet", "facebook" to "meta platforms", "instagram" to "meta platforms",
    "whatsapp" to "meta platforms", "aramco" to "saudi arabian oil", "tsmc" to "taiwan semiconductor",
)

/**
 * The well-known name [near] a misspelled [query]: "ntflix" -> "netflix", "gogle" -> "google"; "" when there is none or
 * [query] begins one as it is. The fewest typos count, then the larger company.
 */
fun meant(query: String): String {
    if (!canBeMisspelled(query)) return ""
    val q = query.lowercase().split(' ').filter { it.isNotEmpty() }.joinToString(" ")
    val allowed = if (q.length < 8) 1 else 2
    var best = allowed + 1
    var found = ""
    for (name in BRANDS.keys + COMPANY_NAMES) {
        val words = name.split(' ')
        for (i in words.indices) {
            val rest = words.drop(i)
            val text = rest.joinToString(" ")
            if (text.startsWith(q)) return ""
            val typos = typos(q, text.take(q.length + allowed))
            if (typos < best) {
                best = typos
                val n = (1..rest.size).firstOrNull { rest.take(it).joinToString(" ").length >= q.length - allowed } ?: rest.size
                found = rest.take(n).joinToString(" ")
            }
        }
    }
    return found
}

/** The fewest typos that turn [query] into a beginning of [text]. */
private fun typos(query: String, text: String): Int {
    var older = IntArray(0)
    var before = IntArray(0)
    var row = IntArray(text.length + 1) { it }
    for (i in 1..query.length) {
        older = before
        before = row
        row = IntArray(text.length + 1)
        row[0] = i
        for (j in 1..text.length) {
            row[j] = minOf(before[j] + 1, row[j - 1] + 1, before[j - 1] + if (query[i - 1] == text[j - 1]) 0 else 1)
            if (i > 1 && j > 1 && query[i - 1] == text[j - 2] && query[i - 2] == text[j - 1]) row[j] = minOf(row[j], older[j - 2] + 1)
        }
    }
    return row.min()
}
