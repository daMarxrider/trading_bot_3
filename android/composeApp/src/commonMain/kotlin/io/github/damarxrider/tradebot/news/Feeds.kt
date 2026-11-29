// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalTime::class)

package io.github.damarxrider.tradebot.news

import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Which symbols a source is asked about (per-symbol feeds) or matched to (general feeds). */
enum class SourceScope { Stocks, Crypto, Any }

/**
 * A news feed. A per-symbol feed has `{q}` in its [url] and is asked once per symbol; a general feed is fetched once
 * and its items are tagged with the symbols they mention. Same list as the desktop app (src/tradebot/news.py,
 * `SOURCES`), minus its yfinance source, which is not a feed.
 */
data class NewsSource(
    val id: String,
    val name: String,
    val scope: SourceScope,
    val url: String,
    val perSymbol: Boolean = false,
    val default: Boolean = true,
) {
    fun covers(symbol: String): Boolean = when (scope) {
        SourceScope.Any -> true
        SourceScope.Crypto -> isCrypto(symbol)
        SourceScope.Stocks -> !isCrypto(symbol)
    }
}

private const val GOOGLE_NEWS = "https://news.google.com/rss/search?q={q}&hl=en-US&gl=US&ceid=US:en"

val NEWS_SOURCES: List<NewsSource> = listOf(
    NewsSource("yahoo_rss", "Yahoo Finance", SourceScope.Any,
        "https://feeds.finance.yahoo.com/rss/2.0/headline?s={q}&region=US&lang=en-US", perSymbol = true),
    NewsSource("google_stocks", "Google News (stocks)", SourceScope.Stocks, GOOGLE_NEWS, perSymbol = true),
    NewsSource("google_crypto", "Google News (crypto)", SourceScope.Crypto, GOOGLE_NEWS, perSymbol = true),
    NewsSource("cnbc", "CNBC Markets", SourceScope.Stocks, "https://www.cnbc.com/id/100003114/device/rss/rss.html"),
    NewsSource("marketwatch", "MarketWatch", SourceScope.Stocks, "https://feeds.content.dowjones.io/public/rss/mw_topstories"),
    NewsSource("coindesk", "CoinDesk", SourceScope.Crypto, "https://www.coindesk.com/arc/outboundfeeds/rss/"),
    NewsSource("cointelegraph", "Cointelegraph", SourceScope.Crypto, "https://cointelegraph.com/rss"),
    NewsSource("decrypt", "Decrypt", SourceScope.Crypto, "https://decrypt.co/feed"),
    NewsSource("theblock", "The Block", SourceScope.Crypto, "https://www.theblock.co/rss.xml"),
    NewsSource("bitcoinmagazine", "Bitcoin Magazine", SourceScope.Crypto, "https://bitcoinmagazine.com/feed", default = false),
)

/** One headline. [symbols] are the symbols it was fetched for or mentions; [scope] is its source's scope. */
data class NewsItem(
    val title: String,
    val publisher: String,
    val url: String,
    val published: Instant,
    val summary: String = "",
    val symbols: List<String> = emptyList(),
    val scope: SourceScope = SourceScope.Any,
)

/** The feed could not be read; the message says why. */
class FeedException(message: String, cause: Throwable? = null) : Exception(message, cause)

private const val TITLE_LIMIT = 400
private const val SUMMARY_LIMIT = 1000

/**
 * The entries of an RSS 2.0 or Atom document, untagged. Entries without a title or an http(s) link are skipped;
 * an entry without a readable date gets [now]. Throws [FeedException] if the document isn't readable XML.
 */
fun parseFeed(xml: String, publisher: String, now: Instant): List<NewsItem> {
    val root = try {
        parseXml(xml)
    } catch (e: XmlException) {
        throw FeedException("not an RSS or Atom feed (${e.message})", e)
    }
    return root.descendants().filter { it.name == "item" || it.name == "entry" }.mapNotNull { el ->
        val title = cleanText(el.childText("title"), TITLE_LIMIT)
        val link = el.childText("link").ifEmpty { atomLink(el) }
        if (title.isEmpty() || !isWebUrl(link)) return@mapNotNull null
        NewsItem(
            title = title,
            publisher = el.childText("source").ifEmpty { publisher }, // Google News names the real publisher here
            url = link,
            published = parseFeedDate(el.childText("pubDate", "published", "updated", "date")) ?: now,
            summary = cleanText(el.childText("description", "summary"), SUMMARY_LIMIT),
        )
    }.toList()
}

/** Atom `<link href>`: the `alternate` one (the article) if marked, else the first. */
private fun atomLink(entry: XmlElement): String {
    val links = entry.children.filter { it.name == "link" && !it.attributes["href"].isNullOrBlank() }
    val link = links.firstOrNull { (it.attributes["rel"] ?: "alternate") == "alternate" } ?: links.firstOrNull()
    return link?.attributes?.get("href")?.trim().orEmpty()
}

/** Only web links are opened in the browser; feeds sometimes carry `javascript:` or relative links. */
fun isWebUrl(url: String): Boolean = url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)

private val TAG = Regex("<[^>]+>")
private val SPACE = Regex("\\s+")

/** Feed text as plain text: tags dropped, HTML entities decoded, whitespace collapsed, cut to [limit] with "…". */
fun cleanText(text: String, limit: Int): String {
    val plain = decodeEntities(text.replace(TAG, " "), HTML_ENTITIES).replace(SPACE, " ").trim()
    return if (plain.length <= limit) plain else plain.take(limit - 1).trimEnd() + "…"
}

private val HTML_ENTITIES = mapOf(
    "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
    "hellip" to "…", "mdash" to "—", "ndash" to "–", "lsquo" to "‘", "rsquo" to "’", "ldquo" to "“", "rdquo" to "”",
    "laquo" to "«", "raquo" to "»", "middot" to "·", "bull" to "•", "euro" to "€", "pound" to "£", "yen" to "¥",
    "copy" to "©", "reg" to "®", "trade" to "™", "deg" to "°", "times" to "×", "minus" to "−",
)

private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
private val ZONES = mapOf(
    "GMT" to 0, "UT" to 0, "UTC" to 0, "Z" to 0,
    "EST" to -5 * 60, "EDT" to -4 * 60, "CST" to -6 * 60, "CDT" to -5 * 60,
    "MST" to -7 * 60, "MDT" to -6 * 60, "PST" to -8 * 60, "PDT" to -7 * 60,
)
private val RFC822 = Regex(
    """^(?:[A-Za-z]{3},?\s*)?(\d{1,2})\s+([A-Za-z]{3})[A-Za-z]*\s+(\d{2,4})\s+(\d{1,2}):(\d{2})(?::(\d{2}))?\s*([A-Za-z]+|[+-]\d{4})?$""",
)
private val ISO8601 = Regex(
    """^(\d{4})-(\d{2})-(\d{2})(?:[T ](\d{2}):(\d{2})(?::(\d{2})(?:\.\d+)?)?)?\s*(Z|[+-]\d{2}:?\d{2})?$""",
    RegexOption.IGNORE_CASE,
)

/** RFC 822 (RSS `pubDate`) or ISO 8601 (Atom, `dc:date`); a missing zone means UTC. Null if neither. */
fun parseFeedDate(raw: String): Instant? {
    val s = raw.trim()
    RFC822.matchEntire(s)?.let { m ->
        val (d, mon, y, h, min, sec, zone) = m.destructured
        val month = MONTHS.indexOf(mon.lowercase()) + 1
        if (month == 0) return null
        var year = y.toInt()
        if (y.length == 2) year += if (year < 50) 2000 else 1900
        val offset = zoneMinutes(zone) ?: return null
        return instantOf(year, month, d.toInt(), h.toInt(), min.toInt(), sec.toIntOrNull() ?: 0, offset)
    }
    ISO8601.matchEntire(s)?.let { m ->
        val (y, mo, d, h, min, sec, zone) = m.destructured
        val offset = zoneMinutes(zone) ?: return null
        return instantOf(y.toInt(), mo.toInt(), d.toInt(), h.toIntOrNull() ?: 0, min.toIntOrNull() ?: 0, sec.toIntOrNull() ?: 0, offset)
    }
    return null
}

/** Minutes east of UTC for "+0100", "-05:00", "GMT", "EST"…; "" is UTC; null for an unknown name. */
private fun zoneMinutes(zone: String): Int? {
    if (zone.isEmpty()) return 0
    if (zone[0] == '+' || zone[0] == '-') {
        val digits = zone.substring(1).replace(":", "")
        val minutes = digits.take(2).toInt() * 60 + digits.drop(2).toInt()
        return if (zone[0] == '-') -minutes else minutes
    }
    return ZONES[zone.uppercase()]
}

private fun instantOf(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int, offsetMinutes: Int): Instant? {
    if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..60) return null
    val seconds = daysFromCivil(year, month, day) * 86_400L + hour * 3600L + minute * 60L + second - offsetMinutes * 60L
    return Instant.fromEpochSeconds(seconds)
}

/** Days since 1970-01-01 of a proleptic Gregorian date (H. Hinnant's algorithm). */
private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val y = (if (month <= 2) year - 1 else year).toLong()
    val era = (if (y >= 0) y else y - 399) / 400
    val yoe = y - era * 400
    val mp = (month + 9) % 12
    val doy = (153 * mp + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return era * 146_097 + doe - 719_468
}
