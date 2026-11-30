// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * Search by ISIN or WKN, and ETF share classes (#263), as the desktop's src/tradebot/symbols.py: an ISIN or WKN finds
 * the security's listings through OpenFIGI (Xetra and the other euro venues first, then the US line); an ETF shows
 * whether it accumulates or distributes, and a name search lists each class once before a second listing of one.
 */

/** "US0378331005": two letters, nine letters or digits and a check digit passing Luhn over the letters as numbers. */
fun isIsin(query: String): Boolean {
    val q = query.trim().uppercase()
    if (!Regex("[A-Z]{2}[A-Z0-9]{9}[0-9]").matches(q)) return false
    val digits = q.map { it.digitToInt(36).toString() }.joinToString("")
    var total = 0
    digits.reversed().forEachIndexed { i, ch ->
        val d = ch.digitToInt() * (if (i % 2 == 1) 2 else 1)
        total += if (d > 9) d - 9 else d
    }
    return total % 10 == 0
}

/** "865985", "A0RPWH": six digits or capitals without I and O, at least one a digit. A hint only: tickers look alike. */
fun isWkn(query: String): Boolean {
    val q = query.trim().uppercase()
    return Regex("[0-9A-HJ-NP-Z]{6}").matches(q) && q.any { it.isDigit() }
}

private val ACC = Regex(
    """\((?:acc|a|c)\)|\b(?:acc|accumulating|accumulation|thesaurierend|capitali[sz]ation)\b""",
    RegexOption.IGNORE_CASE,
)
private val DIST = Regex("""\((?:dist|d|dis|inc)\)|\b(?:dist|distributing|distribution|ausschüttend|dis)\b""", RegexOption.IGNORE_CASE)

/** "Acc" or "Dist" for an ETF whose name (or payouts, [SymbolInfo.share]) tells the share class, else "". */
fun shareClass(info: SymbolInfo): String = when {
    info.category != SymbolCategory.Etfs -> ""
    info.share.isNotEmpty() -> info.share
    DIST.containsMatchIn(info.name) -> "Dist"
    ACC.containsMatchIn(info.name) -> "Acc"
    else -> ""
}

/** OpenFIGI exchange codes the app's data covers: Yahoo suffix and display name, euro venues first, Xetra first. */
val FIGI_VENUES = linkedMapOf(
    "GY" to (".DE" to "XETRA"), "GF" to (".F" to "Frankfurt"), "GS" to (".SG" to "Stuttgart"),
    "GM" to (".MU" to "Munich"), "GD" to (".DU" to "Düsseldorf"), "GB" to (".BE" to "Berlin"),
    "GH" to (".HM" to "Hamburg"), "GI" to (".HA" to "Hanover"), "FP" to (".PA" to "Paris"),
    "NA" to (".AS" to "Amsterdam"), "IM" to (".MI" to "Milan"), "BB" to (".BR" to "Brussels"),
    "SM" to (".MC" to "Madrid"), "PL" to (".LS" to "Lisbon"), "AV" to (".VI" to "Vienna"),
    "FH" to (".HE" to "Helsinki"), "ID" to (".IR" to "Dublin"), "US" to ("" to "US"),
)
private val FIGI_ETF_TYPES = setOf("ETP")
private val UPPER_WORDS = setOf(
    "SE", "AG", "NV", "SA", "PLC", "ETF", "UCITS", "USD", "EUR", "GBP", "MSCI", "FTSE", "S&P", "ADR", "KGAA", "SPA",
    "ASA", "AB", "OYJ", "II", "III", "ETC", "ETN",
)
private val TITLE_WORDS = setOf("INC", "LTD", "CO", "THE", "AND", "OF", "NEW", "ONE", "ALL")

/** Listings offered per security: the best euro venues and the US line are enough to pick from. */
const val FIGI_MAX = 3

/** OpenFIGI writes names in capitals: "SAP SE" stays (short words read as initials), "APPLE INC" reads "Apple Inc". */
fun figiName(name: String): String = name.split(' ').filter { it.isNotEmpty() }.joinToString(" ") { w ->
    if (w in UPPER_WORDS || (w.length <= 3 && w !in TITLE_WORDS)) w else w.lowercase().replaceFirstChar { it.uppercase() }
}

/** One identifier's OpenFIGI entry as matches: Xetra, the other euro venues, then the US line; at most [FIGI_MAX]. */
fun figiMatches(entry: JsonElement?, via: String): List<SymbolInfo> {
    val data = ((entry as? JsonObject)?.get("data") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    val order = FIGI_VENUES.keys.toList()
    return data.mapNotNull { d ->
        val code = d.text("exchCode")?.takeIf { it in FIGI_VENUES } ?: return@mapNotNull null
        val ticker = d.text("ticker") ?: return@mapNotNull null
        val (suffix, exchange) = FIGI_VENUES.getValue(code)
        val category = if (d.text("securityType") in FIGI_ETF_TYPES) SymbolCategory.Etfs else SymbolCategory.Stocks
        code to SymbolInfo(ticker.replace('/', '-') + suffix, figiName(d.text("name").orEmpty()), exchange, category, via = via)
    }.sortedBy { order.indexOf(it.first) }.map { it.second }.distinctBy { it.symbol }.take(FIGI_MAX)
}

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** A key shared by the listings of one ETF share class: the name without currency and class words, and the class. */
private fun fundClass(info: SymbolInfo): String {
    var name = info.name.lowercase().replace(Regex("""\b(?:usd|eur|gbp|chf)\b|[^a-z0-9 ]"""), " ")
    name = name.replace(Regex("""\b(?:acc|accumulating|dist|distributing|ac|di|a|d)\b"""), " ")
    return name.split(' ').filter { it.isNotEmpty() }.take(6).joinToString(" ") + "|" + shareClass(info)
}

/** Each ETF share class once before a second listing of the same class, so five Acc listings don't hide the Dist one. */
fun classesFirst(matches: List<SymbolInfo>): List<SymbolInfo> {
    val seen = HashSet<String>()
    val first = mutableListOf<SymbolInfo>()
    val later = mutableListOf<SymbolInfo>()
    for (m in matches) {
        if (m.category != SymbolCategory.Etfs || m.name.isEmpty()) {
            first += m
            continue
        }
        val key = fundClass(m)
        if (!seen.add(key)) later += m else first += m
    }
    return first + later
}
