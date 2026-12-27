// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.news.NEWS_SOURCES
import io.github.damarxrider.tradebot.news.NewsSource
import io.github.damarxrider.tradebot.news.SourceScope
import io.github.damarxrider.tradebot.shell.Page
import io.github.damarxrider.tradebot.theme.GlassMotion
import io.github.damarxrider.tradebot.theme.ThemeChoice

/** The settings sub-screens (mockup A's rows). */
enum class SettingsPage { Main, Theme, FirstPage, Currency, Keys, News, Cache, Notifications, LiveTrading, Sync, Glossary, About }

/** What the app opens with (#440, desktop `start_page`). */
enum class FirstPage(val label: String, val summary: String) {
    Start("Start", "The world's markets today, your portfolio and the next dates"),
    Chart("Chart", "The symbol you looked at last"),
    Last("The last page", "Whatever was open when you left"),
}

/** App-wide settings kept in the [KeyValueStore] (the desktop keeps the same choices in config.toml). */
class AppSettings(private val store: KeyValueStore) {
    var screen by mutableStateOf<SettingsPage?>(null)

    var theme by mutableStateOf(ThemeChoice.entries.firstOrNull { it.name == store.get(KEY_THEME) } ?: ThemeChoice.System)
        private set
    var materialYou by mutableStateOf(store.get(KEY_DYNAMIC) == "true")
        private set

    /** How much the Liquid theme's glass moves (#373, desktop `glass_motion`). */
    var glassMotion by mutableStateOf(GlassMotion.entries.firstOrNull { it.name == store.get(KEY_GLASS_MOTION) } ?: GlassMotion.System)
        private set

    fun chooseGlassMotion(m: GlassMotion) {
        glassMotion = m
        store.put(KEY_GLASS_MOTION, m.name)
    }

    var firstPage by mutableStateOf(FirstPage.entries.firstOrNull { it.name == store.get(KEY_FIRST_PAGE) } ?: FirstPage.Start)
        private set

    fun chooseFirstPage(p: FirstPage) {
        firstPage = p
        store.put(KEY_FIRST_PAGE, p.name)
    }

    /** The page to open with; [left] keeps the one open last. */
    fun openingPage(): Page = when (firstPage) {
        FirstPage.Start -> Page.Start
        FirstPage.Chart -> Page.Chart
        FirstPage.Last -> Page.entries.firstOrNull { it.name == store.get(KEY_LAST_PAGE) } ?: Page.Start
    }

    fun left(page: Page) = store.put(KEY_LAST_PAGE, page.name)

    fun chooseTheme(t: ThemeChoice) {
        theme = t
        store.put(KEY_THEME, t.name)
    }

    /** "Price crypto ETPs by the coin itself" (#309, desktop `[portfolio] etps_by_coin`): off keeps every product's own quote. */
    var etpsByCoin by mutableStateOf(store.get(KEY_ETPS) == "true")
        private set

    /** The portfolio currency (#347, desktop `[portfolio] currency`): every amount on the Portfolio tab is converted into it. */
    var portfolioCurrency by mutableStateOf(portfolioCurrency(store))
        private set

    fun choosePortfolioCurrency(code: String) {
        if (code !in io.github.damarxrider.tradebot.account.PORTFOLIO_CURRENCIES) return
        portfolioCurrency = code
        store.put(KEY_CURRENCY, code)
    }

    fun chooseEtpsByCoin(on: Boolean) {
        etpsByCoin = on
        store.put(KEY_ETPS, on.toString())
    }

    fun chooseMaterialYou(on: Boolean) {
        materialYou = on
        store.put(KEY_DYNAMIC, on.toString())
    }

    // -- news sources (desktop #194: `[news] sources` and `custom = ["Name | url"]`) -----------------------------
    var customFeeds by mutableStateOf(parseCustom(store.get(KEY_CUSTOM)))
        private set
    var enabledSources by mutableStateOf(store.get(KEY_SOURCES)?.split('\n')?.filter { it.isNotBlank() }?.toSet() ?: NEWS_SOURCES.filter { it.default }.map { it.id }.toSet())
        private set

    val allSources: List<NewsSource> get() = NEWS_SOURCES + customFeeds

    /** The sources the News page fetches. */
    val newsSources: List<NewsSource> get() = allSources.filter { it.id in enabledSources }

    fun setEnabled(id: String, on: Boolean) {
        enabledSources = if (on) enabledSources + id else enabledSources - id
        store.put(KEY_SOURCES, enabledSources.joinToString("\n"))
    }

    /** Reads what a sync can write again (#345): the portfolio setup and the news sources. */
    fun reloadSynced() {
        etpsByCoin = store.get(KEY_ETPS) == "true"
        portfolioCurrency = portfolioCurrency(store)
        customFeeds = parseCustom(store.get(KEY_CUSTOM))
        enabledSources = store.get(KEY_SOURCES)?.split('\n')?.filter { it.isNotBlank() }?.toSet() ?: NEWS_SOURCES.filter { it.default }.map { it.id }.toSet()
    }

    /** Adds a feed (enabled); one with the same address replaces it. */
    fun addCustom(name: String, url: String) {
        val src = customSource(name, url)
        customFeeds = customFeeds.filter { it.url != src.url } + src
        store.put(KEY_CUSTOM, customFeeds.joinToString("\n") { "${it.name} | ${it.url}" })
        setEnabled(src.id, true)
    }

    fun removeCustom(id: String) {
        customFeeds = customFeeds.filter { it.id != id }
        store.put(KEY_CUSTOM, customFeeds.joinToString("\n") { "${it.name} | ${it.url}" })
        setEnabled(id, false)
    }

    // -- the risk notice, accepted once before the first real order (mockup "About & first live run" B) ----------
    var riskAccepted by mutableStateOf(store.get(KEY_RISK)?.toLongOrNull())
        private set

    fun acceptRisk(now: Long) {
        riskAccepted = now
        store.put(KEY_RISK, now.toString())
    }

    fun revokeRisk() {
        riskAccepted = null
        store.remove(KEY_RISK)
    }

    // -- cached data ----------------------------------------------------------------------------------------
    /** Cached entries on the device: (what, entries, bytes). */
    fun cacheUsage(): List<Triple<String, Int, Long>> {
        val keys = store.keys()
        fun usage(label: String, pick: (String) -> Boolean): Triple<String, Int, Long> {
            val ks = keys.filter(pick)
            return Triple(label, ks.size, ks.sumOf { (store.get(it)?.length ?: 0).toLong() * 2 })
        }
        return listOf(
            usage("Fundamentals and earnings") { it.startsWith("fund.") },
            usage("Economic calendar") { it.startsWith("econ.") },
            usage("Start page") { it.startsWith("start.") },
            usage("Heat map") { it.startsWith("heat.") },
            usage("Price history, names and dividends of sold positions") { it.startsWith("hist.") || it.startsWith("name.") || it.startsWith("ents.") || it.startsWith("cur.") || it.startsWith("extra.") },
        )
    }

    /** Removes the cached data (never settings, watchlists, alerts, strategies or keys). */
    fun clearCache() {
        store.keys().filter { it.startsWith("fund.") || it.startsWith("econ.") || it.startsWith("hist.") || it.startsWith("name.") || it.startsWith("ents.") || it.startsWith("cur.") || it.startsWith("extra.") || it.startsWith("start.") || it.startsWith("heat.") }.forEach { store.remove(it) }
    }

    companion object {
        const val KEY_THEME = "settings.theme"
        const val KEY_DYNAMIC = "settings.material_you"
        const val KEY_GLASS_MOTION = "settings.glass_motion"
        const val KEY_FIRST_PAGE = "settings.first_page"
        const val KEY_LAST_PAGE = "settings.last_page"
        const val KEY_ETPS = "portfolio.etps_by_coin"
        const val KEY_CURRENCY = "portfolio.currency"

        /** The saved portfolio currency; euros when unset or unknown. */
        fun portfolioCurrency(store: KeyValueStore): String =
            store.get(KEY_CURRENCY)?.uppercase()?.takeIf { it in io.github.damarxrider.tradebot.account.PORTFOLIO_CURRENCIES }
                ?: io.github.damarxrider.tradebot.account.BASE_CURRENCY
        const val KEY_SOURCES = "news.sources"
        const val KEY_CUSTOM = "news.custom"
        const val KEY_RISK = "risk.accepted"
        const val CUSTOM_PREFIX = "custom:"

        fun customSource(name: String, url: String): NewsSource =
            NewsSource(CUSTOM_PREFIX + url, name.ifBlank { url }, SourceScope.Any, url, perSymbol = false, default = false)

        internal fun parseCustom(text: String?): List<NewsSource> = text.orEmpty().split('\n').mapNotNull { line ->
            val (name, url) = line.split(" | ", limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
            customSource(name.trim(), url.trim())
        }
    }
}
