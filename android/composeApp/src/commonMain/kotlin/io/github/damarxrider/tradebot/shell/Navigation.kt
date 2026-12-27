// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.shell

import androidx.compose.ui.graphics.vector.ImageVector
import io.github.damarxrider.tradebot.ui.TbIcons

/** A page of the app, saved by its place here, so a new one goes last; the order inside each group is the tab order (mockup screens.js MT / ST / AT). */
enum class Page(val label: String, val icon: ImageVector, val tip: String) {
    Chart("Chart", TbIcons.Chart, "Candles of one symbol, with indicators, signals and drawings. The chip at the top switches the symbol; pull up the sheet below for its quote, news and key figures."),
    Screener("Screener", TbIcons.Screener, "Filters a whole index or watchlist by conditions such as RSI below 30 or volume above average, and lists the symbols that pass. Tap a result to chart it."),
    Scanner("Scanner", TbIcons.Scanner, "Watches your watchlists while this page is open and lists every signal or threshold that fires, newest first. The Table tab shows the current values side by side."),
    Pairs("Pairs", TbIcons.Pairs, "Finds two symbols whose prices move together (cointegrated), and shows how far their gap has drifted from normal. A wide gap is a chance to bet on it closing again."),
    News("News", TbIcons.News, "Headlines for your watchlists and the markets, from the sources set in Settings > News."),
    Calendar("Calendar", TbIcons.Calendar, "Economic releases (rate decisions, inflation, jobs data) by impact, plus the dividend and earnings dates of the stocks you hold or watch."),
    Backtest("Backtest", TbIcons.Flask, "Replays a strategy on past prices to see what it would have earned, and can search for its best settings."),
    Evolve("Evolve", TbIcons.Dna, "Writes trading rules from scratch: random rules are combined and changed over many generations, and the ones that trade best survive."),
    Basket("Basket", TbIcons.Basket, "Runs one strategy on several symbols at once with a shared account, and checks how alike their returns are."),
    Scripts("Scripts", TbIcons.Code, "Your own indicators and strategies, written in Python. Switched-on scripts show up in the chart's indicator list and in Backtest."),
    Bots("Bots", TbIcons.Bot, "Bots run only on the desktop app. The phone does not start or create them."),
    Portfolio("Portfolio", TbIcons.Wallet, "Your holdings across brokers: value, gains, allocation and dividends. Import a broker's CSV export or connect an API key in Settings."),
    Journal("Journal", TbIcons.Journal, "Every fill with its result, fees and holding time, notes and tags, plus a tax-year summary and exports."),
    Company("Company", TbIcons.Company, "One company, fund or coin in plain words: where its money goes, and questions with their answers. It shows the chart's symbol; search for any other."),
    Start("Start", TbIcons.Globe, "The world's markets today, your portfolio, what moved most, the next dates and the headlines."),
    HeatMap("Heat map", TbIcons.Grid, "The largest companies, ETFs or coins as fields: the larger, the more they are worth; the colour says how much they moved. Tap a sector to see its companies."),
}

/** The desktop rail groups, shown as the navigation bar (phone) or rail (tablet) in the order of [shown]; saved by their place here, so a new one goes last. */
enum class NavGroup(val label: String, val icon: ImageVector, val pages: List<Page>) {
    Markets("Markets", TbIcons.Chart, listOf(Page.Chart, Page.HeatMap, Page.Company, Page.Screener, Page.Scanner, Page.Pairs, Page.News, Page.Calendar)),
    Strategies("Strategies", TbIcons.Flask, listOf(Page.Backtest, Page.Evolve, Page.Basket, Page.Scripts)),
    Account("Account", TbIcons.Wallet, listOf(Page.Portfolio, Page.Bots, Page.Journal)),
    Start("Start", TbIcons.Globe, listOf(Page.Start)),
    ;

    /** "Pages: Chart, Screener, …", the tooltip of the group's navigation item. */
    val tip: String get() = pages.singleOrNull()?.tip ?: ("Pages: " + pages.joinToString(", ") { it.label })

    companion object {
        val shown = listOf(Start, Markets, Strategies, Account)
    }
}

/**
 * Where the user is: the current group plus the last page opened in every group, so switching groups and back
 * returns to the same tab (Material's behaviour for navigation bars).
 */
data class NavSelection(
    val group: NavGroup = NavGroup.Markets,
    private val lastPage: Map<NavGroup, Page> = emptyMap(),
) {
    val page: Page get() = pageOf(group)

    fun pageOf(group: NavGroup): Page = lastPage[group] ?: group.pages.first()

    fun selectGroup(group: NavGroup): NavSelection = copy(group = group)

    fun selectPage(page: Page): NavSelection {
        val owner = NavGroup.entries.first { page in it.pages }
        return NavSelection(owner, lastPage + (owner to page))
    }

    /** Ordinals for state saving: group, then the page of every group. */
    fun toInts(): List<Int> = listOf(group.ordinal) + NavGroup.entries.map { pageOf(it).ordinal }

    companion object {
        fun fromInts(ints: List<Int>): NavSelection {
            val pages = Page.entries
            val last = NavGroup.entries.mapIndexedNotNull { i, g ->
                ints.getOrNull(i + 1)?.let(pages::getOrNull)?.takeIf { it in g.pages }?.let { g to it }
            }.toMap()
            return NavSelection(NavGroup.entries.getOrNull(ints.firstOrNull() ?: 0) ?: NavGroup.Markets, last)
        }
    }
}

enum class NavLayout { BottomBar, Rail }

/** Material window size classes: compact (< 600 dp) gets the navigation bar, medium and expanded get the rail. */
fun navLayoutFor(windowWidthDp: Float): NavLayout = if (windowWidthDp >= 600f) NavLayout.Rail else NavLayout.BottomBar

/** The trading mode shown in the app-bar chip, with a shorter label for narrow bars (mockup MODES). */
enum class TradingMode(val label: String, val shortLabel: String) {
    Research("RESEARCH · NO ORDERS", "NO ORDERS"),
}

/** The long label if the title and the long chip both fit next to the fixed parts of the bar, else the short one. */
fun modeLabelFor(mode: TradingMode, barWidth: Float, fixedWidth: Float, titleWidth: Float, longChipWidth: Float): String =
    if (fixedWidth + titleWidth + longChipWidth <= barWidth) mode.label else mode.shortLabel
