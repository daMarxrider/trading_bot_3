// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.heatmap

import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.company.SAME_PRICE
import io.github.damarxrider.tradebot.data.Day
import io.github.damarxrider.tradebot.data.FundamentalsClient
import io.github.damarxrider.tradebot.data.MarketDataException
import io.github.damarxrider.tradebot.data.getJson
import io.github.damarxrider.tradebot.screener.IndexUniverses
import io.github.damarxrider.tradebot.start.parseQuote
import io.ktor.client.HttpClient
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.abs

private const val YAHOO = "Yahoo Finance"
private const val COINGECKO = "CoinGecko"
private const val BINANCE = "Binance"
private const val VERSION = 1
private const val AT_ONCE = 6
private const val BATCH = 20 // the most symbols Yahoo's quote list answers
private const val PAGE = 250 // the most its screener answers
internal const val PER_SECTOR = 55
private const val PER_KIND = 100
private const val COINS = 100
private const val WEEK = 7 * 86_400_000L
private const val DAY = 86_400_000L

/** The 55th largest company of each sector was worth this much, in billions of dollars, in December 2026, less a tenth and more. */
internal val WORTH = mapOf(
    "technology" to 75.0, "financial_services" to 85.0, "industrials" to 54.0, "communication_services" to 17.0, "consumer_cyclical" to 31.0, "healthcare" to 41.0,
    "energy" to 20.0, "consumer_defensive" to 22.0, "basic_materials" to 18.5, "utilities" to 18.0, "realestate" to 11.0,
)
/** More of the companies on these countries' exchanges are foreign ones than their own. */
private val MANY_FOREIGN = listOf("de", "br", "mx")
private val SCREENER_NAMES = SECTORS.keys.associateWith { k -> if (k == "realestate") "Real Estate" else k.split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) } }
private val COUNTRY_AT = EXCHANGES.flatMap { (country, codes) -> codes.split(' ').map { it to country } }.toMap()
internal val STABLECOINS = setOf("USDT", "USDC", "DAI", "BUSD", "TUSD", "FDUSD", "USDE", "USDS", "PYUSD")
private val NOT_COINS = listOf("stablecoins", "tokenized-products")
/** How long a history a period needs, and the periods it is enough for: a week's is a fifth of a year's. */
private val HISTORY = linkedMapOf("1mo" to listOf("1w"), "3mo" to listOf("1w", "1m"), "6mo" to listOf("1w", "1m", "3m"), "1y" to PERIODS)

private val JsonElement?.obj: JsonObject? get() = this as? JsonObject
private val JsonElement?.arr: JsonArray get() = this as? JsonArray ?: JsonArray(emptyList())
private val JsonElement?.str: String? get() = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
private val JsonElement?.num: Double? get() = str?.toDoubleOrNull()?.takeIf { it.isFinite() }

private fun term(operator: String, vararg operands: JsonElement) = buildJsonObject { put("operator", operator); put("operands", JsonArray(operands.toList())) }
private fun any(terms: List<JsonObject>): JsonObject = terms.singleOrNull() ?: term("or", *terms.toTypedArray())
private fun any(field: String, values: List<String>): JsonObject = any(values.map { term("eq", JsonPrimitive(field), JsonPrimitive(it)) })

/**
 * The figures of the Heat map page (#452). The desktop asks each of 25 countries for each sector, 275 questions; one
 * question a sector for all companies worth more than [WORTH] gives the phone the same map of the world with eleven.
 * The last answers are kept in [store] under `heat.`.
 */
class HeatClient(private val http: HttpClient, private val fundamentals: FundamentalsClient, private val store: KeyValueStore, private val now: () -> Long) {
    private val gate = Semaphore(AT_ONCE)

    /** The last answer, null when there is none this version can read. Main-safe. */
    suspend fun kept(kind: HeatKind, show: String): Heat? = withContext(Dispatchers.Default) { readKept(kind, show) }

    /**
     * New figures, kept for the next time; [Heat.note] says what is missing. [part] gets the sectors that are there so far.
     * Throws a [MarketDataException] when nothing could be loaded; what was kept stays. Main-safe.
     */
    suspend fun load(kind: HeatKind, show: String, part: (Heat) -> Unit = {}): Heat = withContext(Dispatchers.Default) {
        val heat = when (kind) {
            HeatKind.Stocks -> stocks(show, part)
            HeatKind.Etfs -> etfs(part)
            HeatKind.Coins -> coins()
        }
        store.put(key(kind, show), write(heat))
        heat
    }

    // -- asking -----------------------------------------------------------------------------------------------------
    private suspend fun <T> twice(ask: suspend () -> T): T = gate.withPermit { try { ask() } catch (_: MarketDataException) { ask() } }

    private suspend fun <T> trying(ask: suspend () -> T): Result<T> = try { Result.success(twice(ask)) } catch (e: MarketDataException) { Result.failure(e) }

    /** The [size] largest that fit all [terms]; with [all] also those after them. Yahoo ranks by the number, whatever its currency. */
    private suspend fun screen(terms: List<JsonObject>, size: Int, etf: Boolean = false, all: Boolean = false): List<JsonObject> {
        val rows = mutableListOf<JsonObject>()
        do {
            val answer = fundamentals.screen(buildJsonObject {
                put("offset", rows.size); put("size", size); put("sortField", if (etf) "fundnetassets" else "intradaymarketcap"); put("sortType", "DESC")
                put("quoteType", if (etf) "ETF" else "EQUITY"); put("query", term("and", *terms.toTypedArray())); put("userId", ""); put("userIdType", "guid")
            }.toString())
            val page = answer["quotes"].arr.mapNotNull { it.obj }
            rows += page
        } while (all && page.isNotEmpty() && rows.size < (answer["total"].num ?: 0.0))
        return rows
    }

    private suspend fun quotes(symbols: List<String>): Map<String, Double> = coroutineScope {
        val answers = symbols.chunked(BATCH).map { batch ->
            async { trying { http.getJson(YAHOO, Url("https://query1.finance.yahoo.com/v7/finance/spark?symbols=${batch.joinToString(",").encodeURLParameter()}&range=5d&interval=1d")) } }
        }.awaitAll()
        if (answers.isNotEmpty() && answers.all { it.isFailure }) throw answers.first().exceptionOrNull()!!
        answers.flatMap { it.getOrNull().obj?.get("spark").obj?.get("result").arr }.mapNotNull { r -> parseQuote(r)?.let { it.symbol to it.price } }.toMap()
    }

    /** What a unit of each currency is worth in dollars, and a note when one isn't today's or unknown. */
    private suspend fun dollars(): Pair<Map<String, Double>, String> {
        val before = keptObject(RATES).mapNotNull { (k, v) -> v.num?.let { k to it } }.toMap()
        val new = try {
            quotes(CURRENCIES.map { "$it=X" }).map { (symbol, price) -> symbol.removeSuffix("=X") to 1 / price }.toMap() // euros for a dollar
        } catch (_: MarketDataException) {
            emptyMap()
        }
        val rates = before + new + ("USD" to 1.0)
        if (new.isNotEmpty()) store.put(RATES, JsonObject(rates.mapValues { JsonPrimitive(it.value) }).toString())
        val old = CURRENCIES.filter { it !in new && it in before }
        val unknown = CURRENCIES.filter { it !in rates }
        return rates to listOfNotNull(
            if (old.isEmpty()) null else "Values in ${listed(old)} use an older exchange rate.",
            if (unknown.isEmpty()) null else "Shares in ${listed(unknown)} are missing: no exchange rate.",
        ).joinToString(" ")
    }

    // -- companies --------------------------------------------------------------------------------------------------
    private fun sectorTerms(show: String, sector: String, members: List<String>, rates: Map<String, Double>): List<JsonObject> {
        val which = term("eq", JsonPrimitive("sector"), JsonPrimitive(SCREENER_NAMES.getValue(sector)))
        if (show.startsWith("index:")) return listOf(which, any("ticker", members))
        fun at(countries: List<String>) = listOf(any("region", countries), any("exchange", countries.flatMap { EXCHANGES.getValue(it).split(' ') }))
        if (show != "world") return listOf(which) + at(listOf(show.substringAfter(':')))
        val large = COUNTRIES.keys.groupBy { CURRENCY_OF[it] ?: "EUR" }.mapNotNull { (currency, countries) ->
            val rate = rates[currency] ?: return@mapNotNull null
            term("and", *at(countries).toTypedArray(), term("gt", JsonPrimitive("intradaymarketcap"), JsonPrimitive((WORTH.getValue(sector) * 1e9 / rate).toLong())))
        }
        return listOf(which, any(large + UNVALUED[sector]?.split(' ').orEmpty().map { term("eq", JsonPrimitive("ticker"), JsonPrimitive(it)) }))
    }

    private suspend fun stocks(show: String, part: (Heat) -> Unit): Heat = coroutineScope {
        val index = show.substringAfter("index:", "")
        val only = show.substringAfter("country:", "")
        val universe = IndexUniverses.firstOrNull { it.id == index }
        val members = universe?.symbols.orEmpty()
        val (rates, note) = dollars()
        val learnt = keptObject(HOMES_KEY).mapNotNull { (k, v) -> v.str?.let { k to it } }.toMap()
        val homes = KNOWN_HOMES + learnt
        var shares = keptObject(SHARES).let { o -> if (now() - (o["t"].num ?: 0.0) < WEEK) o["shares"].obj.orEmpty().mapValues { it.value.num } else emptyMap() }
        val caption = if (universe != null) "" else "Up to $PER_SECTOR companies of each sector, the largest" + if (only.isEmpty()) ", from ${COUNTRIES.size} countries" else ""

        /** The tiles of [found], and where the companies are at home as far as these rows tell. */
        fun pick(found: Map<String, List<JsonObject>>): Pair<List<HeatTile>, Map<String, String>> {
            val rows = found.flatMap { (sector, rows) -> rows.map { (COUNTRY_AT[it["exchange"].str] ?: INDEX_COUNTRY[index] ?: only) to sector to it } }.groupBy({ it.first }, { it.second })
            val all = listings(rows.filterKeys { it.first.isNotEmpty() }, rates, shares)
            val known = when {
                universe != null -> emptyMap()
                only.isNotEmpty() -> homes
                // in several lists: the trading tells. In one only, the home may just be under the limit
                else -> all.groupBy { it.company }.values.filter { its -> its.distinctBy { it.tile.country }.size == 1 }.flatten().mapNotNull { l -> homes[l.board]?.let { l.board to it } }.toMap()
            }
            val (tiles, told) = oneEach(if (universe != null) all.filter { it.tile.symbol in members } else all, known)
            return (if (universe != null) tiles else SECTORS.keys.flatMap { s -> tiles.filter { it.group == s }.take(PER_SECTOR) }.sortedByDescending { it.cap }) to told
        }

        val found = mutableMapOf<String, List<JsonObject>>()
        val failed = mutableMapOf<String, Throwable>()
        val lock = Mutex()
        SECTORS.keys.map { sector ->
            async {
                val terms = sectorTerms(show, sector, members, rates)
                val answer = trying { screen(terms, if (only.isEmpty()) PAGE else if (only in MANY_FOREIGN) 150 else 100, all = only.isEmpty()) }
                lock.withLock {
                    answer.onSuccess { found[sector] = it }.onFailure { failed[sector] = it }
                    if (found.isNotEmpty() && found.size + failed.size < SECTORS.size) pick(found).first.let { if (it.isNotEmpty()) part(Heat(it, now(), note, caption)) }
                }
            }
        }.awaitAll()
        if (found.isEmpty()) throw failed.values.first()
        val asked = withoutValue(found.entries.flatMap { (s, rows) -> rows.map { (COUNTRY_AT[it["exchange"].str] ?: "") to s to it } }.groupBy({ it.first }, { it.second }), rates, shares.keys)
        val counted = asked.map { s -> async { s to trying { shareCount(s) } } }.awaitAll().mapNotNull { (s, r) -> if (r.isSuccess) s to r.getOrNull() else null }
        if (counted.isNotEmpty()) {
            val first = if (shares.isEmpty()) now() else keptObject(SHARES)["t"].num?.toLong() ?: now()
            shares = shares + counted
            store.put(SHARES, buildJsonObject { put("t", first); put("shares", JsonObject(shares.mapValues { JsonPrimitive(it.value) })) }.toString())
        }
        val (picked, told) = pick(found)
        var tiles = picked
        if (show == "world" && failed.isEmpty()) store.put(HOMES_KEY, JsonObject(told.filter { KNOWN_HOMES[it.key] != it.value }.mapValues { JsonPrimitive(it.value) }).toString())
        val notes = mutableListOf(note)
        if (universe != null && universe.note.isNotEmpty()) notes += "The phone knows only ${members.size} of the largest members."
        if (failed.isNotEmpty()) {
            val have = tiles.map { it.symbol }.toSet()
            val old = readKept(HeatKind.Stocks, show)?.tiles.orEmpty().filter { it.group in failed && it.symbol !in have }
            tiles = (tiles + old).sortedByDescending { it.cap }
            notes += "$YAHOO did not answer for ${listed(failed.keys.map { SECTORS.getValue(it) })}${if (old.isEmpty()) "" else ": those figures are older"}."
        } else if (universe != null) {
            val have = found.values.flatten().filter { r -> (r["marketCap"].num ?: 0.0) > 0 || shares[r["symbol"].str] != null }.mapNotNull { it["symbol"].str }.toSet()
            members.filter { it !in have }.let { if (it.isNotEmpty()) notes += "Without figures: ${listed(it)}." }
        }
        if (tiles.isEmpty()) throw MarketDataException("$YAHOO sent no companies")
        Heat(tiles, now(), notes.filter { it.isNotEmpty() }.joinToString(" "), caption)
    }

    /** How many shares the company's last annual accounts tell of. */
    private suspend fun shareCount(symbol: String): Double? {
        val type = "annualOrdinarySharesNumber"
        val end = now() / 1000
        val name = symbol.encodeURLPathPart()
        val answer = http.getJson(YAHOO, Url("https://query2.finance.yahoo.com/ws/fundamentals-timeseries/v1/finance/timeseries/$name?symbol=$name&type=$type&period1=${end - 900 * 86_400}&period2=$end"))
        return answer.obj?.get("timeseries").obj?.get("result").arr.flatMap { it.obj?.get(type).arr }.mapNotNull { it.obj?.get("reportedValue").obj?.get("raw").num }.lastOrNull()
    }

    // -- ETFs -------------------------------------------------------------------------------------------------------
    /** The largest funds of each kind. One of the largest of all that no category lists has the group "". */
    private suspend fun etfs(part: (Heat) -> Unit): Heat = coroutineScope {
        val base = listOf(any("region", listOf("us")), any("exchange", ETF_EXCHANGES))
        val caption = "The largest ETFs listed in the US, up to $PER_KIND of each kind, without leveraged and inverse ones"
        val jobs = ETF_KINDS.keys.associateWith { base + any("categoryname", ETF_CATEGORIES.getValue(it)) } + mapOf("" to base, "bets" to base + any("categoryname", ETF_BETS))
        fun pick(rows: List<JsonObject>, group: String) = rows.mapNotNull { tile(it, group, "us", mapOf("USD" to 1.0), etf = true) }.take(PER_KIND)
        fun whole(tiles: List<HeatTile>, note: String = "") = Heat(tiles.associateBy { it.symbol }.values.sortedByDescending { it.cap }, now(), note, caption)
        val found = mutableMapOf<String, List<JsonObject>>()
        val failed = mutableMapOf<String, Throwable>()
        val lock = Mutex()
        fun kinds() = ETF_KINDS.keys.filter { it in found }.flatMap { pick(found.getValue(it), it) }
        jobs.map { (kind, terms) ->
            async {
                val answer = trying { screen(terms, PER_KIND, etf = true) }
                lock.withLock {
                    answer.onSuccess { found[kind] = it }.onFailure { failed[kind] = it }
                    if (kind in ETF_KINDS && found.size + failed.size < jobs.size) kinds().let { if (it.isNotEmpty()) part(whole(it)) }
                }
            }
        }.awaitAll()
        if (found.isEmpty()) throw failed.values.first()
        var tiles = kinds()
        val lost = ETF_KINDS.keys.filter { it in failed }
        val old = if (lost.isEmpty()) emptyList() else readKept(HeatKind.Etfs, "world")?.tiles.orEmpty().filter { it.group in lost }
        if (failed.isEmpty()) { // with a list missing, its funds would look as if they had no kind
            val known = found.filterKeys { it.isNotEmpty() }.values.flatten().mapNotNull { it["symbol"].str }.toSet()
            tiles = tiles + pick(found.getValue("").filter { it["symbol"].str !in known }, "")
        }
        if (tiles.isEmpty() && old.isEmpty()) throw MarketDataException("$YAHOO sent no ETFs")
        whole(old + tiles, if (lost.isEmpty()) "" else "$YAHOO did not answer for ${listed(lost.map { ETF_KINDS.getValue(it) })}${if (old.isEmpty()) "" else ": those figures are older"}.")
    }

    // -- coins ------------------------------------------------------------------------------------------------------
    private fun coinsUrl(more: String) = Url("https://api.coingecko.com/api/v3/coins/markets?vs_currency=usd&order=market_cap_desc&per_page=250&page=1&$more")

    /** The ids of CoinGecko's stablecoins and tokenised products, kept for a week, and whether both lists are there. After a refusal the rest waits: it allows a few requests a minute. */
    private suspend fun notCoins(): Pair<Set<String>, Boolean> {
        val lists = keptObject(COIN_LISTS).toMutableMap()
        for (name in NOT_COINS) {
            if (now() - (lists[name].obj?.get("t").num ?: 0.0) < WEEK) continue
            try {
                val ids = gate.withPermit { http.getJson(COINGECKO, coinsUrl("category=$name")) }.arr.mapNotNull { it.obj?.get("id") }
                lists[name] = buildJsonObject { put("t", now()); put("ids", JsonArray(ids)) }
            } catch (_: MarketDataException) {
                break
            }
        }
        store.put(COIN_LISTS, JsonObject(lists).toString())
        return lists.values.flatMap { it.obj?.get("ids").arr.mapNotNull { id -> id.str } }.toSet() to NOT_COINS.all { it in lists }
    }

    private fun same(a: Double?, b: Double?) = a != null && b != null && a > 0 && b > 0 && abs(a / b - 1) <= SAME_PRICE

    private suspend fun coins(): Heat {
        val rows = twice { http.getJson(COINGECKO, coinsUrl("price_change_percentage=24h,7d,30d,1y")) }.arr.mapNotNull { it.obj }
        val (leftOut, complete) = notCoins()
        val notes = mutableListOf<String>()
        if (!complete) notes += "$COINGECKO's lists of stablecoins and tokenised funds are missing: some may be shown."
        val found = LinkedHashMap<String, JsonObject>()
        for (r in rows) {
            val ticker = r["symbol"].str.orEmpty().uppercase()
            if (r["id"].str !in leftOut && ticker !in STABLECOINS && ticker.isNotEmpty() && ticker.all { it in 'A'..'Z' || it in '0'..'9' } && (r["market_cap"].num ?: 0.0) != 0.0) {
                if (ticker !in found) found[ticker] = r // the largest of those that share a ticker
            }
        }
        fun price(t: String) = found[t]?.get("current_price").num
        val traded = trying { http.getJson(BINANCE, Url("https://api.binance.com/api/v3/ticker/price")).arr.associate { it.obj?.get("symbol").str to it.obj?.get("price").num } }
            .onFailure { notes += "$BINANCE did not answer: some coins are missing." }.getOrDefault(emptyMap())
        val symbols = found.keys.filter { same(traded["${it}USDT"], price(it)) }.associateWith { "$it/USDT" }.toMutableMap()
        val others = found.keys.filter { it !in symbols }.associateBy { "$it-USD" }
        try {
            quotes(others.keys.toList()).forEach { (symbol, p) -> others[symbol]?.let { if (same(p, price(it))) symbols[it] = symbol } }
        } catch (_: MarketDataException) {
            notes += "$YAHOO did not answer: coins that $BINANCE doesn't trade are missing."
        }
        val tiles = found.mapNotNull { (t, r) ->
            val symbol = symbols[t] ?: return@mapNotNull null
            val money = r["total_volume"].num
            HeatTile(symbol, r["name"].str ?: t, t, "", "", r["market_cap"].num, over(money, price(t)), money,
                mapOf("1d" to "24h", "1w" to "7d", "1m" to "30d", "1y" to "1y").mapValues { (_, k) -> r["price_change_percentage_${k}_in_currency"].num?.div(100) })
        }.sortedByDescending { it.cap }.take(COINS)
        if (tiles.isEmpty()) throw MarketDataException("No coins could be loaded")
        return Heat(tiles, now(), notes.joinToString(" "), "The $COINS largest coins with a chart, without stablecoins and tokenised shares, funds or metals")
    }

    // -- changes over a week and longer -----------------------------------------------------------------------------
    /**
     * The changes over [period], and those that come with it, of [symbols]; one that Yahoo has no history of has none.
     * Kept for the day. Throws when nothing could be loaded. Main-safe.
     */
    suspend fun changes(symbols: List<String>, period: String): Map<String, Map<String, Double?>> = withContext(Dispatchers.Default) {
        val today = Day.ofMillis(now()).toString()
        val known = keptObject(CHANGES).takeIf { it["day"].str == today }?.get("changes").obj.orEmpty().mapValues { (_, v) -> v.obj.orEmpty().mapValues { it.value.num } }
        val wanted = symbols.filter { period !in known[it].orEmpty() }
        val (range, covered) = HISTORY.entries.first { period in it.value }
        val answers = coroutineScope {
            wanted.chunked(BATCH).map { batch ->
                async { trying { http.getJson(YAHOO, Url("https://query1.finance.yahoo.com/v7/finance/spark?symbols=${batch.joinToString(",").encodeURLParameter()}&range=$range&interval=1d")) } }
            }.awaitAll()
        }
        if (answers.isNotEmpty() && answers.all { it.isFailure }) throw answers.first().exceptionOrNull()!!
        val new = answers.flatMap { it.getOrNull().obj?.get("spark").obj?.get("result").arr }.mapNotNull { r ->
            val symbol = r.obj?.get("symbol").str ?: return@mapNotNull null
            sparkChanges(r)?.let { c -> symbol to known[symbol].orEmpty() + c.filterKeys { it in covered } }
        }.toMap()
        val all = known + new
        if (new.isNotEmpty()) store.put(CHANGES, buildJsonObject {
            put("day", today)
            put("changes", JsonObject(all.mapValues { (_, c) -> JsonObject(c.mapValues { JsonPrimitive(it.value) }) }))
        }.toString())
        all
    }

    // -- keeping ----------------------------------------------------------------------------------------------------
    private fun keptObject(key: String): JsonObject = try {
        store.get(key)?.let { Json.parseToJsonElement(it) as? JsonObject } ?: JsonObject(emptyMap())
    } catch (_: IllegalArgumentException) { // malformed JSON
        JsonObject(emptyMap())
    }

    private fun readKept(kind: HeatKind, show: String): Heat? = try {
        store.get(key(kind, show))?.let { read(it) }
    } catch (_: IllegalArgumentException) { // malformed, or another version's
        null
    } catch (_: NoSuchElementException) {
        null
    } catch (_: IndexOutOfBoundsException) {
        null
    }

    companion object {
        /** Where the last answers are; the cache screen counts and clears what starts with it. */
        const val PREFIX = "heat."
        private const val RATES = "heat.rates"
        private const val SHARES = "heat.shares"
        private const val HOMES_KEY = "heat.homes"
        private const val COIN_LISTS = "heat.coinlists"
        private const val CHANGES = "heat.changes"

        internal fun key(kind: HeatKind, show: String) = "$PREFIX${kind.name}:$show"

        /** One symbol of Yahoo's quote list: its changes over all periods, null without a history. */
        internal fun sparkChanges(result: JsonElement): Map<String, Double?>? {
            val series = result.obj?.get("response").arr.firstOrNull().obj ?: return null
            val meta = series["meta"].obj ?: return null
            val price = meta["regularMarketPrice"].num
            val offset = meta["gmtoffset"].num ?: 0.0
            val known = series["indicators"].obj?.get("quote").arr.firstOrNull().obj?.get("close").arr.map { it.num }
            if (known.isEmpty()) return null
            val closes = series["timestamp"].arr.zip(known.dropLast(1) + price).mapNotNull { (at, close) -> // a running day has no close yet
                val seconds = at.num ?: return@mapNotNull null
                close?.let { Day.ofMillis(((seconds + offset) * 1000).toLong()) to it }
            }
            return periodChanges(closes, price, meta["chartPreviousClose"].num)
        }

        internal fun write(h: Heat): String = buildJsonObject {
            put("v", VERSION); put("t", h.stamp); put("note", h.note); put("caption", h.caption)
            putJsonArray("tiles") {
                h.tiles.forEach { t ->
                    addJsonArray {
                        add(t.symbol); add(t.name); add(t.label); add(t.group); add(t.country); add(t.cap); add(t.volume); add(t.money)
                        addJsonObject { t.figures.forEach { (k, v) -> put(k, v) } }
                    }
                }
            }
        }.toString()

        internal fun read(text: String): Heat? = Json.parseToJsonElement(text).jsonObject.let { o ->
            require(o.getValue("v").jsonPrimitive.content == VERSION.toString())
            val tiles = o.getValue("tiles").jsonArray.map { e ->
                val a = e.jsonArray
                fun s(i: Int) = a[i].jsonPrimitive.content
                HeatTile(s(0), s(1), s(2), s(3), s(4), a[5].num, a[6].num, a[7].num, a[8].jsonObject.mapValues { it.value.num })
            }
            if (tiles.isEmpty()) null else Heat(tiles, o.getValue("t").jsonPrimitive.content.toLong(), o.getValue("note").jsonPrimitive.content, o.getValue("caption").jsonPrimitive.content)
        }
    }
}
