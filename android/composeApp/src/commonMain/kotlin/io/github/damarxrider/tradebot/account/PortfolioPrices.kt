// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import kotlin.math.abs
import io.github.damarxrider.tradebot.data.Day

/*
 * The price of a holding on every day (#309; desktop portfolio_prices.py and portfolio_quality.py): quotes, fills and cash in the
 * portfolio currency (#347, Settings, euros by default), physical
 * crypto products priced by their coin (setting "Price crypto ETPs by the coin itself", off by default), and a data-quality
 * check of the prices against the trades the portfolio is rebuilt from.
 *
 * A physical crypto ETP holds a fixed amount of the coin per share, the entitlement, which the fee shrinks a little every day. The
 * issuers' published entitlements are not a stable machine-readable source, so it is derived: the median of product close / coin
 * close over the trailing days both have data (the median shrugs off a bad quote, the trailing window follows the fee's decay).
 */

/** The portfolio currency when none is set (the currency of the supported brokers). */
const val BASE_CURRENCY = "EUR"

/** The currencies the portfolio can be shown in (#347; desktop `PORTFOLIO_CURRENCIES`): Yahoo has `<base><code>=X` of each. */
val PORTFOLIO_CURRENCIES = listOf("EUR", "USD", "GBP", "CHF", "JPY", "CAD", "AUD", "SEK", "NOK", "DKK", "PLN")

/** The currency a broker books trades, fees and cash in; an exchange books a pair in its quote. */
val ACCOUNT_CURRENCY = mapOf("scalable" to "EUR", "traderepublic" to "EUR")

/** `(unit, divisor)`: Yahoo's `GBp` is `GBP` / 100; a stablecoin counts as USD. */
fun unitOf(currency: String): Pair<String, Double> {
    val (unit, divisor) = SUBUNITS[currency] ?: (currency.uppercase() to 1.0)
    return (if (unit in STABLECOINS) "USD" else unit) to divisor
}

/** Days of overlap the entitlement is the median over, and the fewest days before it is trusted. */
const val ENTITLEMENT_WINDOW = 30
const val MIN_OVERLAP = 5

/** Coin names as an issuer writes them in a product's name -> the coin's euro pair. */
private val COINS = mapOf(
    "bitcoin" to "BTC/EUR", "ethereum" to "ETH/EUR", "ether" to "ETH/EUR", "solana" to "SOL/EUR", "xrp" to "XRP/EUR", "cardano" to "ADA/EUR",
    "polkadot" to "DOT/EUR", "litecoin" to "LTC/EUR", "chainlink" to "LINK/EUR", "avalanche" to "AVAX/EUR", "polygon" to "POL/EUR",
    "dogecoin" to "DOGE/EUR", "stellar" to "XLM/EUR", "cosmos" to "ATOM/EUR",
)
private val BACKED = Regex("""\b(physical|physically|backed|staked|etp|etc|spot)\b""", RegexOption.IGNORE_CASE)
private val NOT_ONE_COIN = Regex("""\b(basket|index|top|miners|mining|futures?|blockchain|short|leveraged|2x|3x|inverse|multi|crypto market)\b""", RegexOption.IGNORE_CASE)
private val SUBUNITS = mapOf("GBp" to ("GBP" to 100.0), "GBX" to ("GBP" to 100.0), "ZAc" to ("ZAR" to 100.0), "ILA" to ("ILS" to 100.0))

private fun names(name: String, word: String) = Regex("""\b$word\b""", RegexOption.IGNORE_CASE).containsMatchIn(name)

/** Whether a name looks like a crypto product at all (it names a coin and is backed or an ETP). */
fun mentionsCoin(name: String): Boolean = name.isNotEmpty() && BACKED.containsMatchIn(name) && COINS.keys.any { names(name, it) }

/** The coin's euro pair (`BTC/EUR`) a physically backed product holds, from its name; null when the name is no such product or names several coins. */
fun underlyingCoin(name: String): String? {
    if (name.isEmpty() || !BACKED.containsMatchIn(name) || NOT_ONE_COIN.containsMatchIn(name)) return null
    val pairs = COINS.filterKeys { names(name, it) }.values.toSet()
    return pairs.singleOrNull()
}

private fun median(v: List<Double>): Double {
    val s = v.sorted()
    return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
}

/**
 * The coin per share on every day the coin has a close: the median of product / coin over the last [window] days with both,
 * carried forward after the product's last close and back before its first. Empty when the two share fewer than [MIN_OVERLAP] days.
 */
fun entitlementSeries(product: Closes, coin: Closes, window: Int = ENTITLEMENT_WINDOW): Map<Long, Double> {
    val p = daily(product)
    val c = daily(coin)
    val ratio = sortedMapOf<Long, Double>()
    for ((d, pv) in p) c[d]?.let { cv -> if (cv > 0 && pv / cv > 0) ratio[d] = pv / cv }
    if (ratio.size < MIN_OVERLAP) return emptyMap()
    val keys = ratio.keys.toList()
    val rolling = sortedMapOf<Long, Double>()
    for (i in keys.indices) if (i + 1 >= MIN_OVERLAP) rolling[keys[i]] = median(keys.subList(maxOf(0, i + 1 - window), i + 1).map { ratio.getValue(it) })
    val rk = rolling.keys.toList()
    var k = 0
    var cur = rolling.getValue(rk.first())
    val out = sortedMapOf<Long, Double>()
    for (d in c.keys) {
        while (k < rk.size && rk[k] <= d) { cur = rolling.getValue(rk[k]); k++ }
        out[d] = cur
    }
    return out
}

/** The product's price on every day of the coin's history: coin close x entitlement; its own close where it traded. Null without an entitlement. */
fun priceByCoin(product: Closes, coin: Closes): Closes? {
    val ent = entitlementSeries(product, coin)
    if (ent.isEmpty()) return null
    val own = daily(product)
    val c = daily(coin)
    val millis = 86_400_000L
    return c.map { (d, cv) -> d * millis to (own[d] ?: (cv * ent.getValue(d))) }
}

/**
 * [close] in [base]. [currency] is Yahoo's code (`GBp` is pence); [rate] the units of that currency per [base] unit on each day
 * (Yahoo's `EURUSD=X` for euros), carried over weekends. A subunit is divided into its unit first. Null when the currency is not
 * [base] and no rate is given: the price is then not used rather than guessed.
 */
fun toBase(close: Closes, currency: String, rate: Closes? = null, base: String = BASE_CURRENCY): Closes? {
    if (currency.isEmpty() || currency.uppercase() == base) return close
    val (unit, divisor) = unitOf(currency)
    val c = daily(close).mapValues { it.value / divisor }
    val millis = 86_400_000L
    if (unit == base) return c.map { (d, v) -> d * millis to v }
    if (rate == null || rate.isEmpty()) return null
    val r = daily(rate)
    val keys = r.keys.toList()
    var k = 0
    var cur = r.getValue(keys.first())
    return c.map { (d, v) ->
        while (k < keys.size && keys[k] <= d) { cur = r.getValue(keys[k]); k++ }
        d * millis to v / cur
    }
}

/**
 * How the closes, fills and cash of an analysis become prices in [base], the portfolio currency (#347), with a note per symbol
 * where it mattered: [currencyOf] is a listing's quote currency, [fx] a unit's units per [base] unit (null: no rate), [names] the
 * product names by symbol and [byCoin] the setting "Price crypto ETPs by the coin itself" (off: every product by its own quote).
 * [notes] fills as [apply] runs.
 */
class PriceRules(
    val currencyOf: suspend (String) -> String = { "" },
    val fx: suspend (String) -> Closes? = { null },
    val names: Map<String, String> = emptyMap(),
    val byCoin: Boolean = false,
    val base: String = BASE_CURRENCY,
) {
    val notes = LinkedHashMap<String, String>()

    private suspend fun rate(currency: String): Closes? = unitOf(currency).first.let { if (it == base) null else fx(it) }

    /** The currency [sym]'s prices are in: a pair's quote asset, a wallet token's euros, else its listing's. */
    suspend fun quoteOf(sym: String): String = when {
        '/' in sym -> sym.substringAfter('/').substringBefore(':')
        sym.startsWith(io.github.damarxrider.tradebot.wallets.WALLET_PREFIX) -> "EUR"
        else -> currencyOf(sym)
    }

    /** The currency a fill of [sym] at [broker] was paid in: a pair's quote, a wallet's euros, else the broker account's. */
    suspend fun bookedIn(sym: String, broker: String = ""): String = when {
        '/' in sym || sym.startsWith(io.github.damarxrider.tradebot.wallets.WALLET_PREFIX) -> quoteOf(sym)
        broker == "paper" -> quoteOf(sym).ifEmpty { BASE_CURRENCY }
        else -> ACCOUNT_CURRENCY[broker] ?: BASE_CURRENCY
    }

    /** [value] in [currency] as [base] on the day of [atMillis] (null: the latest rate); null without a rate, not a guess. */
    suspend fun amount(value: Double?, currency: String, atMillis: Long? = null): Double? {
        if (value == null || currency.isEmpty()) return value
        val (unit, divisor) = unitOf(currency)
        if (unit == base) return value / divisor
        val r = rate(unit)?.takeIf { it.isNotEmpty() }?.let { daily(it) } ?: return null
        val day = atMillis?.let { Day.ofMillis(it).epochDay.toLong() }
        val at = if (day == null) r.values.last() else (r.entries.lastOrNull { it.key <= day } ?: r.entries.first()).value
        return value / divisor / at
    }

    /** The fills with price and fee in [base] at each fill's day; one whose currency has no rate is kept and named in [notes]. */
    suspend fun fills(fills: List<Fill>): List<Fill> = fills.map { f ->
        val cur = bookedIn(f.symbol, f.broker)
        val px = amount(f.price, cur, f.time)
        if (px == null) {
            notes[f.symbol] = "booked in $cur and no exchange rate: not converted"
            f
        } else f.copy(price = px, fee = amount(f.fee, cur, f.time) ?: 0.0)
    }

    /** An export's cash account (booked in [currency]) in [base] at each entry's day. */
    suspend fun cash(cash: List<CashEntry>?, currency: String = BASE_CURRENCY): List<CashEntry>? =
        if (cash == null || unitOf(currency).first == base) cash else cash.map { c -> amount(c.amount, currency, c.time)?.let { c.copy(amount = it) } ?: c }

    /** [close] of [sym] in [base] by its quote currency only (a benchmark, a wallet token). */
    suspend fun plain(sym: String, close: Closes?): Closes? {
        if (close == null || close.isEmpty()) return close
        val cur = quoteOf(sym)
        return if (cur.isEmpty()) close else toBase(close, cur, rate(cur), base)
    }

    /** The price series of [sym] in [base] from its raw [close] ([load] gets other symbols). */
    suspend fun apply(sym: String, close: Closes?, load: suspend (String) -> Closes?): Closes? {
        if (close == null || close.isEmpty()) return close
        var c: Closes = close
        val cur = quoteOf(sym)
        if (cur.isNotEmpty() && unitOf(cur).first != base) {
            c = toBase(c, cur, rate(cur), base) ?: run {
                notes[sym] = "quoted in $cur and no exchange rate: valued at its trade price"
                return null
            }
        }
        val name = names[sym].orEmpty()
        if (byCoin && mentionsCoin(name)) {
            val pair = underlyingCoin(name)
            val coin = pair?.let { plain(it, load(it)) }
            val derived = if (coin != null && coin.isNotEmpty()) priceByCoin(c, coin) else null
            if (derived != null) {
                notes[sym] = "priced by $pair x entitlement"
                return derived
            }
            notes[sym] = "own price: " + if (pair == null) "its underlying is not unambiguous" else "no $pair history"
        }
        return c
    }
}

// -- is the price on every day the right one? --------------------------------------------------------------------------

/** Calendar days between two closes that is no longer a weekend or a holiday; a fill price this far (fraction) from its day's close is reported. */
const val MAX_GAP_DAYS = 7
const val DEVIATION = 0.15
private const val NEAR_DAYS = 4

/** The quality of one symbol's prices against its fills; [issues] is empty when all is well. */
class SymbolQuality(
    val symbol: String, val firstTrade: Long, val firstClose: Long?, val lastClose: Long?, val maxGapDays: Int,
    /** The largest |fill / close − 1| over the fills with a close nearby. */
    val deviation: Double?, val currency: String, val issues: List<String>,
) {
    val ok: Boolean get() = issues.isEmpty()
}

private fun dayText(d: Long) = io.github.damarxrider.tradebot.data.Day.ofEpochDay(d).toString()

private fun fillDeviation(fills: List<Fill>, close: Map<Long, Double>): Double? {
    val keys = close.keys.toList()
    var worst: Double? = null
    for (f in fills) {
        val d = f.time.floorDiv(86_400_000L)
        val near = keys.lastOrNull { it <= d && it >= d - NEAR_DAYS }?.let { close.getValue(it) } ?: continue
        if (!(near > 0) || !(f.price > 0)) continue
        val dev = abs(f.price / near - 1)
        worst = if (worst == null) dev else maxOf(worst, dev)
    }
    return worst
}

/** The quality of one symbol's prices against its [fills], up to [end] (an epoch day). */
fun checkSymbol(symbol: String, fills: List<Fill>, close: Closes?, end: Long, currency: String = ""): SymbolQuality {
    val first = fills.minOf { it.time.floorDiv(86_400_000L) }
    val issues = mutableListOf<String>()
    var firstClose: Long? = null
    var lastClose: Long? = null
    var gap = 0
    var deviation: Double? = null
    if (close == null || close.isEmpty()) {
        issues += "no price history: valued at its last trade price"
    } else {
        val c = daily(close)
        firstClose = c.keys.first()
        lastClose = c.keys.last()
        gap = c.keys.filter { it >= first }.zipWithNext { a, b -> (b - a).toInt() }.maxOrNull() ?: 0
        deviation = fillDeviation(fills, c)
        if (firstClose > first + NEAR_DAYS) issues += "history starts ${dayText(firstClose)}, after the first trade ${dayText(first)}: valued at trade prices before"
        if (end - lastClose > STALE_DAYS) issues += "last close ${dayText(lastClose)} is stale"
        if (gap > MAX_GAP_DAYS) issues += "a gap of $gap days between closes"
        if (deviation != null && deviation > DEVIATION) {
            issues += "a fill is ${kotlin.math.round(deviation * 100).toInt()}% off that day's close: another listing, currency or an unadjusted split?"
        }
    }
    if (currency.isNotEmpty()) issues += "quoted in $currency, not the portfolio's currency: convert first" // the caller passes a foreign one only (#347)
    return SymbolQuality(symbol, first, firstClose, lastClose, gap, deviation, currency, issues)
}

/** [checkSymbol] for every traded symbol, the ones with problems first. */
fun checkPrices(fills: List<Fill>, closes: Map<String, Closes>, end: Long? = null, currencies: Map<String, String> = emptyMap(), base: String = BASE_CURRENCY): List<SymbolQuality> {
    val last = closes.values.filter { it.isNotEmpty() }.maxOfOrNull { daily(it).keys.last() }
    val stop = end ?: last ?: fills.maxOfOrNull { it.time.floorDiv(86_400_000L) } ?: 0L
    return fills.groupBy { it.symbol }.map { (s, fs) -> checkSymbol(s, fs, closes[s], stop, currencies[s].orEmpty().takeIf { it != base }.orEmpty()) }
        .sortedWith(compareBy({ it.ok }, { it.symbol }))
}

/** The lines the page shows under the performance: what was valued at a trade price, what is stale, how prices were made and every problem found. */
fun priceNotes(s: PerformanceSummary, priceNotes: Map<String, String>, quality: List<SymbolQuality>): List<String> {
    val lines = mutableListOf<String>()
    if (s.tradePriced.isNotEmpty()) lines += "Valued at the last trade price (no usable close): " + s.tradePriced.joinToString(", ")
    if (s.unpriced.isNotEmpty()) lines += "No price at all, counted as 0: " + s.unpriced.joinToString(", ")
    if (s.stale.isNotEmpty()) lines += "Last close is stale: " + s.stale.joinToString(", ")
    priceNotes.toSortedMap().forEach { (sym, n) -> lines += "$sym: $n" }
    quality.forEach { q -> q.issues.forEach { lines += "${q.symbol}: $it" } }
    return lines
}

// -- a provider's rewritten history against the broker's fills ---------------------------------------------------------

/** A lone last fill this many times off its neighbouring run is a booking, no trade (#387; desktop `END_OFF`). */
const val END_OFF = 5.0

/** The same for a lone first fill: a real adjustment of the history can be several times, a nominal booking is 50 times off and
 *  more (a single early buy against a history scaled more than this is taken for a booking and left uncorrected; desktop `FIRST_OFF`). */
const val FIRST_OFF = 50.0

/**
 * [runs] without the lone fills that are bookings at a nominal or wrong price, no break (#387; desktop `_without_lone_outliers`):
 * a lone first or last fill more than [FIRST_OFF] or [END_OFF] times off its neighbouring run and farther from the close than it; then a run
 * of one fill between two runs whose ratio lies outside theirs (by more than [DEVIATION]), the two then joined when they agree.
 * A lone fill between the two (a measure in two steps) stays.
 */
private fun withoutLoneOutliers(runs: MutableList<MutableList<Pair<Long, Double>>>) {
    fun med(run: List<Pair<Long, Double>>) = median(run.map { it.second })
    for (end in listOf(0, -1)) { // the ends first: a lone end fill is no neighbour to judge by
        if (runs.size < 2) break
        val i = if (end == 0) 0 else runs.size - 1
        val near = if (end == 0) 1 else runs.size - 2
        if (runs[i].size != 1) continue
        val x = runs[i][0].second
        val n = med(runs[near])
        val off = if (end == 0) FIRST_OFF else END_OFF
        if (maxOf(x / n, n / x) > off && abs(kotlin.math.ln(x)) > abs(kotlin.math.ln(n))) runs.removeAt(i)
    }
    val all = runs.toList()
    runs.clear()
    for (run in all) {
        runs += run
        if (runs.size >= 3 && runs[runs.size - 2].size == 1) {
            val a = med(runs[runs.size - 3])
            val b = med(runs.last())
            val x = runs[runs.size - 2][0].second
            if (x < minOf(a, b) * (1 - DEVIATION) || x > maxOf(a, b) * (1 + DEVIATION)) {
                runs.removeAt(runs.size - 2)
                if (abs(a / b - 1) <= DEVIATION) {
                    val merged = (runs[runs.size - 2] + runs.last()).toMutableList()
                    repeat(2) { runs.removeAt(runs.size - 1) }
                    runs += merged
                }
            }
        }
    }
}

/**
 * [close] made continuous with the prices the account really traded at, and a note saying so (null when nothing changed).
 * Yahoo rewrites the history of a security behind a capital measure without a split on record: the old closes are scaled,
 * the fills at the time are not. Fills are grouped in runs of a similar fill/close ratio; between two runs whose ratio
 * differs by more than [DEVIATION], the day with the largest step in the closes is the break (it must step the same way)
 * and the closes before it are multiplied by the ratio of the runs. The latest run is the reference (desktop `rebase_to_fills`).
 * Lone fills far off the others change nothing (#387, [withoutLoneOutliers]).
 */
fun rebaseToFills(close: Closes, fills: List<Fill>): Pair<Closes, String?> {
    val c = daily(close)
    val keys = c.keys.toList()
    val pts = fills.sortedBy { it.time }.mapNotNull { f ->
        val d = f.time.floorDiv(86_400_000L)
        val near = keys.lastOrNull { it <= d && it >= d - NEAR_DAYS }?.let { c.getValue(it) } ?: return@mapNotNull null
        if (!(near > 0) || !(f.price > 0)) null else d to f.price / near
    }
    val runs = mutableListOf<MutableList<Pair<Long, Double>>>()
    for (pt in pts) {
        if (runs.isNotEmpty() && abs(pt.second / median(runs.last().map { it.second }) - 1) <= DEVIATION) runs.last() += pt else runs += mutableListOf(pt)
    }
    withoutLoneOutliers(runs)
    val breaks = mutableListOf<Pair<Long, Double>>()
    for (k in runs.size - 1 downTo 1) {
        val before = runs[k - 1]
        val after = runs[k]
        val a = median(before.map { it.second })
        val b = median(after.map { it.second })
        var day: Long? = null
        var step = 1.0
        for (i in 1 until keys.size) {
            if (keys[i] <= before.last().first || keys[i] > after.first().first) continue
            val s = c.getValue(keys[i]) / c.getValue(keys[i - 1])
            if (s > 0 && (day == null || abs(s - 1) > abs(step - 1))) { day = keys[i]; step = s }
        }
        if (day == null || abs(step - 1) < DEVIATION || (step > 1) != (a > b)) continue
        breaks += day to a / b
    }
    if (breaks.isEmpty()) return close to null
    val out = close.map { (t, v) ->
        val d = io.github.damarxrider.tradebot.data.Day.ofMillis(t).epochDay.toLong()
        t to breaks.filter { d < it.first }.fold(v) { acc, br -> acc * br.second }
    }
    val note = breaks.joinToString("; ") { (d, f) ->
        "history before ${dayText(d)} scaled x${kotlin.math.round(f * 100) / 100.0} to match your trades (the data provider adjusted it for a capital measure)"
    }
    return out to note
}
