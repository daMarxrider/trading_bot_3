// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalTime::class)

package io.github.damarxrider.tradebot.news

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * Symbols the news page asks the per-symbol feeds about and tags headlines with, until the app has a watchlist
 * of its own (the desktop uses its watchlist and portfolio).
 */
val DEFAULT_NEWS_SYMBOLS = listOf("BTC/USDT", "ETH/USDT", "SOL/USDT", "NVDA", "AAPL", "MSFT", "SPY")

/** Price change of [symbol] in percent since [since] (a headline's publish time); null if unknown. */
fun interface PriceChangeSince {
    suspend fun percentSince(symbol: String, since: Instant): Double?
}

/** Last price and today's change in percent, for the symbol rows of the reader. */
data class SymbolQuote(val price: Double, val changePercent: Double)

/** Looks up a [SymbolQuote]; null if the symbol has no price. */
fun interface QuoteLookup {
    suspend fun quote(symbol: String): SymbolQuote?
}

/**
 * The headlines on screen and their loading state. Observable Compose state, kept for the app's lifetime
 * ([NewsService.feed]) so switching tabs doesn't refetch.
 */
class NewsFeed(private val repository: NewsRepository, private val clock: () -> Instant = { Clock.System.now() }) {
    var report: NewsReport? by mutableStateOf(null)
        private set
    var loading: Boolean by mutableStateOf(false)
        private set
    var fetchedAt: Instant? by mutableStateOf(null)
        private set
    /** Why the last refresh failed as a whole (not per source); null if it worked. */
    var failure: String? by mutableStateOf(null)
        private set
    private var fetchedFor: List<String> = emptyList()

    /** True if nothing was fetched for [symbols] within [maxAge]. */
    fun isStale(symbols: List<String>, maxAge: Duration): Boolean {
        val at = fetchedAt ?: return true
        return symbols != fetchedFor || clock() - at > maxAge
    }

    /** Fetches all feeds again; does nothing if a refresh is already running. Call on the main thread. */
    suspend fun refresh(symbols: List<String>) {
        if (loading) return
        loading = true
        try {
            report = repository.fetch(symbols)
            fetchedFor = symbols
            fetchedAt = clock()
            failure = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) { // fetch() reports per-source errors itself; this is anything else
            failure = e.message ?: e::class.simpleName ?: "failed"
        } finally {
            loading = false
        }
    }
}

/** The app-wide news client and feed. */
object NewsService {
    val repository: NewsRepository by lazy { NewsRepository(createNewsHttpClient()) }
    val feed: NewsFeed by lazy { NewsFeed(repository) }
}
