// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * Securities by ISIN (#272), for brokers that book by ISIN (Scalable Capital): OpenFIGI maps an ISIN to its tickers
 * per exchange, so the Xetra or another euro listing can be found where Yahoo's search by ISIN only knows a USD or
 * HKD line; Tradegate quotes an ISIN directly in euros, also where Yahoo has no listing at all.
 */

/** "1 069,00", "0,7209", 252.65, "+8,30", "./." -> the number, or null. */
internal fun germanNumber(e: JsonElement?): Double? {
    if (e == null || e is JsonNull) return null
    val p = e as? JsonPrimitive ?: return null
    if (!p.isString) return p.content.toDoubleOrNull()
    val t = p.content.trim().replace(" ", "").replace(" ", "").replace(" ", "").removePrefix("+")
    if (t.isEmpty() || t == "./." || t == "-") return null
    return (if (',' in t) t.replace(".", "").replace(',', '.') else t).toDoubleOrNull()
}

/** Tradegate's quote of an ISIN (euros): the last price, else the middle of bid and ask; null when it doesn't trade there. */
class TradegateClient(private val http: HttpClient, private val base: String = "https://www.tradegatebsx.com") {
    suspend fun quote(isin: String): Quote? {
        val text = try {
            val r = http.get("$base/refresh.php?isin=$isin") { header("User-Agent", "Mozilla/5.0") }
            if (!r.status.isSuccess()) return null
            r.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        return parse(isin, text)
    }

    companion object {
        fun parse(isin: String, text: String): Quote? {
            val o = runCatching { Json.parseToJsonElement(text) as JsonObject }.getOrNull() ?: return null
            val bid = germanNumber(o["bid"])
            val ask = germanNumber(o["ask"])
            val price = germanNumber(o["last"])?.takeIf { it > 0 }
                ?: if (bid != null && ask != null && bid > 0 && ask > 0) (bid + ask) / 2 else null
            return price?.let { Quote(isin, it, germanNumber(o["delta"]) ?: Double.NaN, source = "Tradegate", currency = "EUR") }
        }
    }
}

/** OpenFIGI (Bloomberg's open identifiers): the tickers of ISINs per exchange code, up to 10 ISINs per request without a key. */
class OpenFigiClient(private val http: HttpClient, private val url: String = "https://api.openfigi.com/v3/mapping") {
    /**
     * OpenFIGI's entry for one [id] of [idType] (`ID_ISIN`, `ID_WERTPAPIER` for a WKN), as [figiMatches] reads it;
     * throws [MarketDataException] when the service can't be reached, so search counts it as unavailable.
     */
    suspend fun mapping(id: String, idType: String): JsonElement? {
        val body = buildJsonArray { add(buildJsonObject { put("idType", idType); put("idValue", id) }) }.toString()
        val text = try {
            val r = http.post(url) { contentType(ContentType.Application.Json); setBody(body) }
            if (!r.status.isSuccess()) throw MarketDataException("OpenFIGI: HTTP ${r.status.value}")
            r.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (e: MarketDataException) {
            throw e
        } catch (e: Exception) {
            throw MarketDataException("OpenFIGI: ${e.message}", e)
        }
        return (runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonArray)?.firstOrNull()
    }

    /** ISIN -> (exchange code, ticker) of every listing; ISINs the service doesn't know map to nothing. */
    suspend fun listings(isins: List<String>): Map<String, List<Pair<String, String>>> {
        val out = LinkedHashMap<String, List<Pair<String, String>>>()
        for (chunk in isins.distinct().chunked(10)) {
            val body = buildJsonArray { chunk.forEach { add(buildJsonObject { put("idType", "ID_ISIN"); put("idValue", it) }) } }.toString()
            val text = try {
                val r = http.post(url) { contentType(ContentType.Application.Json); setBody(body) }
                if (!r.status.isSuccess()) continue
                r.bodyAsText()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                continue
            }
            out += parse(chunk, text)
        }
        return out
    }

    companion object {
        fun parse(isins: List<String>, text: String): Map<String, List<Pair<String, String>>> {
            val arr = runCatching { Json.parseToJsonElement(text) as JsonArray }.getOrNull() ?: return emptyMap()
            return isins.zip(arr).associate { (isin, r) ->
                val data = (r as? JsonObject)?.get("data") as? JsonArray
                isin to data.orEmpty().mapNotNull { d ->
                    val o = d as? JsonObject ?: return@mapNotNull null
                    val ex = o.str("exchCode") ?: return@mapNotNull null
                    val t = o.str("ticker") ?: return@mapNotNull null
                    ex to t
                }
            }
        }

        /** OpenFIGI exchange codes of euro venues and their Yahoo suffixes, best first: Xetra, other German, then EU. */
        val EURO_VENUES = listOf(
            "GY" to ".DE", "GF" to ".F", "GS" to ".SG", "GM" to ".MU", "GD" to ".DU", "GB" to ".BE", "GH" to ".HM", "GI" to ".HA",
            "FP" to ".PA", "NA" to ".AS", "IM" to ".MI", "BB" to ".BR", "SM" to ".MC", "PL" to ".LS", "AV" to ".VI", "FH" to ".HE", "ID" to ".IR",
        )

        /** Yahoo symbols of an ISIN's euro listings, best venue first. */
        fun euroCandidates(listings: List<Pair<String, String>>): List<String> =
            EURO_VENUES.flatMap { (code, suffix) -> listings.filter { it.first == code }.map { yahooTicker(it.second) + suffix } }.distinct()

        /** OpenFIGI codes of other venues worth a look when no euro line has the history (#314), with their Yahoo suffix (desktop `HOME_VENUES`). */
        val HOME_VENUES = listOf(
            "US" to "", "UN" to "", "UQ" to "", "UW" to "", "UA" to "", "UR" to "", "UP" to "",
            "LN" to ".L", "JT" to ".T", "SW" to ".SW", "SS" to ".ST", "CT" to ".TO", "MM" to ".MX",
        )

        /** Yahoo symbols of an ISIN's listings outside the euro venues. */
        fun homeCandidates(listings: List<Pair<String, String>>): List<String> =
            HOME_VENUES.flatMap { (code, suffix) -> listings.filter { it.first == code }.map { yahooTicker(it.second) + suffix } }.distinct()
    }
}

/** OpenFIGI's ticker as Yahoo spells it: `BRK/B` -> `BRK-B`, `WOLF*` -> `WOLF`. */
fun yahooTicker(ticker: String): String = ticker.trim().trimEnd('*').replace('/', '-').replace(' ', '-')

/**
 * Wikidata (CC0 data): the tickers of an ISIN (P946) on the stock exchanges (P414) of [EXCHANGES], as Yahoo symbols. Stays silent
 * for the time Wikidata names after an HTTP 429, as Wikimedia's policy for automated clients says.
 */
class WikidataClient(private val http: HttpClient, private val url: String = "https://query.wikidata.org/sparql") {
    private var pausedUntil = 0L

    suspend fun symbols(isin: String, nowMillis: Long): List<String> {
        if (nowMillis < pausedUntil) return emptyList()
        val query = "SELECT ?ex ?t WHERE { ?i wdt:P946 \"$isin\". ?i p:P414 ?s. ?s ps:P414 ?ex. ?s pq:P249 ?t. }"
        val text = try {
            val r = http.get(url) {
                parameter("query", query)
                parameter("format", "json")
                header("User-Agent", "tradebot (open-source trading app)")
                header("Accept", "application/sparql-results+json")
            }
            if (r.status.value == 429) {
                pausedUntil = nowMillis + (r.headers["Retry-After"]?.toLongOrNull() ?: 60L) * 1000
                return emptyList()
            }
            if (!r.status.isSuccess()) return emptyList()
            r.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return emptyList()
        }
        return parse(text)
    }

    companion object {
        /** Exchange item -> Yahoo suffix: Nasdaq, NYSE, Tokyo, London. */
        val EXCHANGES = mapOf("Q82059" to "", "Q13677" to "", "Q217475" to ".T", "Q171240" to ".L")

        fun parse(text: String): List<String> {
            val o = runCatching { Json.parseToJsonElement(text) as JsonObject }.getOrNull() ?: return emptyList()
            val rows = ((o["results"] as? JsonObject)?.get("bindings") as? JsonArray).orEmpty()
            return rows.mapNotNull { b ->
                val bo = b as? JsonObject ?: return@mapNotNull null
                val qid = (bo["ex"] as? JsonObject)?.str("value")?.substringAfterLast('/') ?: return@mapNotNull null
                val t = (bo["t"] as? JsonObject)?.str("value") ?: return@mapNotNull null
                EXCHANGES[qid]?.let { yahooTicker(t) + it }
            }.distinct()
        }
    }
}

/** A listing whose last day is older than the newest candidate's by more than this is not current (#309). */
const val CURRENT_DAYS = 10

/** A history starting this many days after the first trade still covers it (weekends, the order). */
const val COVER_DAYS = 5

/** Venues whose history is looked at per security, best first. */
const val MAX_CANDIDATES = 8

/** Venues looked at once the euro ones don't reach back to the first trade (#314). */
const val MAX_WIDE = 14

/**
 * The listing to price a security with (desktop `isin.pick_by_history`): among the [candidates] (best venue first) with a price
 * history in [spans] (first and last epoch day), the first that covers [firstTrade] and is still current (its last day within
 * [CURRENT_DAYS] of the newest candidate's); when none covers it, the current one with the longest history. Null when no candidate has
 * any history. A thin listing with a quote but a chart of one day is not chosen over one with the years before.
 */
fun pickByHistory(candidates: List<String>, firstTrade: Long, spans: Map<String, Pair<Long, Long>>, limit: Int = MAX_CANDIDATES): String? {
    val have = candidates.take(limit).filter { it in spans }
    if (have.isEmpty()) return null
    val newest = have.maxOf { spans.getValue(it).second }
    val current = have.filter { spans.getValue(it).second >= newest - CURRENT_DAYS }
    return current.firstOrNull { spans.getValue(it).first <= firstTrade + COVER_DAYS }
        ?: current.minWithOrNull(compareBy({ spans.getValue(it).first }, { candidates.indexOf(it) }))
}

/** The answer of [pickFor]: the listing chosen by history (null without), the euro candidates, and the search results. */
data class ListingPick(val pick: String?, val euro: List<String>, val searched: List<String>)

private val SEARCH_EURO = listOf(".DE", ".F", ".SG", ".MU", ".DU", ".BE", ".HM", ".HA", ".MI", ".AS", ".PA", ".BR", ".MC", ".LS", ".VI", ".HE", ".IR")

/**
 * The listing for a security (desktop `isin._pick_for`, the same rules): the euro venues of the ISIN and its related ISINs
 * ([group], itself first; [listings] are OpenFIGI's) by price history; when no listing there reaches back to [firstDay], Yahoo's
 * [search], the home exchanges and Wikidata join the candidates. [remembered] (a pick of an earlier version) is tried first.
 */
suspend fun pickFor(
    group: List<String>,
    listings: Map<String, List<Pair<String, String>>>,
    firstDay: Long,
    remembered: String?,
    span: suspend (String) -> Pair<Long, Long>?,
    search: suspend (String) -> List<String>,
    wikidata: suspend (String) -> List<String>,
): ListingPick {
    val memo = HashMap<String, Pair<Long, Long>?>()
    suspend fun spans(cs: List<String>, limit: Int): Map<String, Pair<Long, Long>> =
        cs.take(limit).mapNotNull { c -> memo.getOrPut(c) { span(c) }?.let { c to it } }.toMap()
    val euro = (listOfNotNull(remembered) + group.flatMap { OpenFigiClient.euroCandidates(listings[it].orEmpty()) }).distinct()
    val pick = pickByHistory(euro, firstDay, spans(euro, MAX_CANDIDATES))
    val got = pick?.let { memo[it] }
    if (got != null && got.first <= firstDay + COVER_DAYS) return ListingPick(pick, euro, emptyList())
    val found = group.flatMap { search(it) }.sortedBy { s -> SEARCH_EURO.none { s.uppercase().endsWith(it) } } // stable: euro lines first
    val home = group.flatMap { OpenFigiClient.homeCandidates(listings[it].orEmpty()) }
    val wiki = group.filter { listings[it].orEmpty().isNotEmpty() }.flatMap { wikidata(it) } // only ISINs OpenFIGI knows: Wikidata is asked sparingly
    val wide = (euro + found + home + wiki).distinct()
    return ListingPick(pickByHistory(wide, firstDay, spans(wide, MAX_WIDE), MAX_WIDE), euro, found)
}
