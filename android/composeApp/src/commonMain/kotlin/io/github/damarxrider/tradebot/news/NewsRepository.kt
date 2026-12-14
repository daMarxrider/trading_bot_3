// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalTime::class)

package io.github.damarxrider.tradebot.news

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.io.readByteArray
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Headlines newest first, plus `source name -> error` for the sources that failed this time. */
data class NewsReport(val items: List<NewsItem>, val errors: Map<String, String>)

private const val USER_AGENT = "Mozilla/5.0 (compatible; tradebot-news)"
private const val MAX_BYTES = 5_000_000L
private const val PARALLEL = 8

/**
 * Fetches the [sources] (desktop defaults unless given) and merges them, like the desktop's `fetch_news_report`:
 * per-symbol feeds are asked about each symbol they cover, general feeds once; every source is fetched on its
 * own, so one that is down is reported in [NewsReport.errors] and the others still count.
 */
class NewsRepository(
    private val client: HttpClient,
    /** The sources fetched; Settings → News feeds replaces them (the next refresh uses the new list). */
    var sources: List<NewsSource> = NEWS_SOURCES.filter { it.default },
    private val clock: () -> Instant = { Clock.System.now() },
) {
    /** Main-safe (#359): the feeds are parsed and merged on [Dispatchers.Default]. */
    suspend fun fetch(symbols: List<String>, limit: Int = 150): NewsReport = withContext(Dispatchers.Default) {
        val now = clock()
        val permits = Semaphore(PARALLEL)
        val jobs = sources.flatMap { src ->
            if (src.perSymbol) symbols.filter(src::covers).map { src to it } else listOf(src to null)
        }
        val results = jobs.map { (src, symbol) ->
            async {
                permits.withPermit {
                    try {
                        Result.success(fetchOne(src, symbol, symbols, now))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) { // one broken feed must not hide the others
                        Result.failure(e)
                    }
                }
            }
        }.awaitAll()
        val errors = LinkedHashMap<String, String>()
        val items = ArrayList<NewsItem>()
        results.forEachIndexed { i, result ->
            result.onSuccess { items += it }.onFailure { e ->
                errors.getOrPut(jobs[i].first.name) { e.message ?: e::class.simpleName ?: "failed" }
            }
        }
        NewsReport(mergeNews(items).take(limit), errors)
    }

    private suspend fun fetchOne(src: NewsSource, symbol: String?, symbols: List<String>, now: Instant): List<NewsItem> {
        val url = if (symbol == null) src.url else src.url.replace("{q}", feedQuery(src, symbol).encodeURLParameter(spaceToPlus = true))
        val items = parseFeed(download(url), src.name, now)
        val pool = symbols.filter(src::covers)
        return items.map { item ->
            val mentioned = matchSymbols(item, pool)
            val tags = if (symbol == null) mentioned else listOf(symbol) + (mentioned - symbol)
            item.copy(symbols = tags, scope = src.scope)
        }
    }

    private suspend fun download(url: String): String {
        val response = client.get(url) { header(HttpHeaders.UserAgent, USER_AGENT) }
        if (!response.status.isSuccess()) throw FeedException("HTTP ${response.status.value}")
        val bytes = response.bodyAsChannel().readRemaining(MAX_BYTES + 1).readByteArray()
        if (bytes.size > MAX_BYTES) throw FeedException("feed larger than ${MAX_BYTES / 1_000_000} MB")
        return bytes.decodeToString()
    }
}

/**
 * Newest first, de-duplicated by link (query string dropped, except for Google News whose links differ only
 * there) and by headline; a duplicate's symbols are added to the item that is kept.
 */
fun mergeNews(items: List<NewsItem>): List<NewsItem> {
    val out = ArrayList<NewsItem>()
    val byUrl = HashMap<String, Int>()
    val byTitle = HashMap<String, Int>()
    for (item in items.sortedByDescending { it.published }) {
        val urlKey = if ("news.google" in item.url) item.url else item.url.substringBefore('?')
        val titleKey = titleKey(item.title)
        val at = byUrl[urlKey] ?: byTitle[titleKey]
        if (at != null) {
            val kept = out[at]
            out[at] = kept.copy(symbols = (kept.symbols + item.symbols).distinct())
            continue
        }
        byUrl[urlKey] = out.size
        byTitle[titleKey] = out.size
        out += item
    }
    return out
}

private val PUBLISHER_SUFFIX = Regex(""" [-–|] [^-–|]{2,40}$""")
private val NON_ALNUM = Regex("[^a-z0-9]+")

/** "Bitcoin rallies - Reuters" and "Bitcoin rallies!" are the same story. */
internal fun titleKey(title: String): String = title.lowercase().replace(PUBLISHER_SUFFIX, "").replace(NON_ALNUM, "")

/** The list chips of mockup variant A. */
enum class NewsCategory(val label: String, val tip: String) {
    All("All", "Every headline from your news sources."),
    Watchlist("Watchlist", "Only headlines about symbols in your watchlists."),
    Crypto("Crypto", "Only crypto news."),
    Stocks("Stocks", "Only stock market news."),
}

/** The items in [category], and only those tagged [symbol] if it is set. */
fun filterNews(
    items: List<NewsItem>,
    category: NewsCategory,
    watchlist: List<String>,
    symbol: String? = null,
    /** Text the title, summary or symbols contain, any case (the desktop's "filter headlines"). */
    query: String = "",
    /** Only this publisher's headlines (the desktop's source choice). */
    publisher: String? = null,
): List<NewsItem> =
    items.filter { item ->
        val needle = query.trim().lowercase()
        if (needle.isNotEmpty() && needle !in (item.title + item.summary + item.symbols.joinToString(" ")).lowercase()) return@filter false
        if (publisher != null && item.publisher != publisher) return@filter false
        val inCategory = when (category) {
            NewsCategory.All -> true
            NewsCategory.Watchlist -> item.symbols.any { it in watchlist }
            NewsCategory.Crypto -> item.scope == SourceScope.Crypto || item.symbols.any(::isCrypto)
            NewsCategory.Stocks -> item.scope == SourceScope.Stocks || item.symbols.any { !isCrypto(it) }
        }
        inCategory && (symbol == null || symbol in item.symbols)
    }
