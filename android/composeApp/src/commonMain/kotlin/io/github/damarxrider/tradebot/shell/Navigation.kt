// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.shell

import androidx.compose.ui.graphics.vector.ImageVector
import io.github.damarxrider.tradebot.ui.TbIcons

/** A page of the app; the order inside each group is the tab order (mockup screens.js MT / ST / AT). */
enum class Page(val label: String, val icon: ImageVector) {
    Chart("Chart", TbIcons.Chart),
    Screener("Screener", TbIcons.Screener),
    Scanner("Scanner", TbIcons.Scanner),
    Pairs("Pairs", TbIcons.Pairs),
    News("News", TbIcons.News),
    Calendar("Calendar", TbIcons.Calendar),
    Backtest("Backtest", TbIcons.Flask),
    Evolve("Evolve", TbIcons.Dna),
    Basket("Basket", TbIcons.Basket),
    Scripts("Scripts", TbIcons.Code),
    Bots("Bots", TbIcons.Bot),
    Portfolio("Portfolio", TbIcons.Wallet),
    Journal("Journal", TbIcons.Journal),
}

/** The desktop rail groups, shown as the navigation bar (phone) or rail (tablet). */
enum class NavGroup(val label: String, val icon: ImageVector, val pages: List<Page>) {
    Markets("Markets", TbIcons.Chart, listOf(Page.Chart, Page.Screener, Page.Scanner, Page.Pairs, Page.News, Page.Calendar)),
    Strategies("Strategies", TbIcons.Flask, listOf(Page.Backtest, Page.Evolve, Page.Basket, Page.Scripts)),
    Account("Account", TbIcons.Wallet, listOf(Page.Bots, Page.Portfolio, Page.Journal)),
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
