// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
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
            return price?.let { Quote(isin, it, germanNumber(o["delta"]) ?: Double.NaN) }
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
            EURO_VENUES.flatMap { (code, suffix) -> listings.filter { it.first == code }.map { it.second + suffix } }.distinct()
    }
}

/** A listing whose last day is older than the newest candidate's by more than this is not current (#309). */
const val CURRENT_DAYS = 10

/** A history starting this many days after the first trade still covers it (weekends, the order). */
const val COVER_DAYS = 5

/** Venues whose history is looked at per security, best first. */
const val MAX_CANDIDATES = 8

/**
 * The listing to price a security with (desktop `isin.pick_by_history`): among the [candidates] (best venue first) with a price
 * history in [spans] (first and last epoch day), the first that covers [firstTrade] and is still current (its last day within
 * [CURRENT_DAYS] of the newest candidate's); when none covers it, the current one with the longest history. Null when no candidate has
 * any history. A thin listing with a quote but a chart of one day is not chosen over one with the years before.
 */
fun pickByHistory(candidates: List<String>, firstTrade: Long, spans: Map<String, Pair<Long, Long>>): String? {
    val have = candidates.take(MAX_CANDIDATES).filter { it in spans }
    if (have.isEmpty()) return null
    val newest = have.maxOf { spans.getValue(it).second }
    val current = have.filter { spans.getValue(it).second >= newest - CURRENT_DAYS }
    return current.firstOrNull { spans.getValue(it).first <= firstTrade + COVER_DAYS }
        ?: current.minWithOrNull(compareBy({ spans.getValue(it).first }, { candidates.indexOf(it) }))
}
