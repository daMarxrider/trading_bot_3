// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.shell

import kotlin.test.Test
import kotlin.test.assertEquals

class NavigationTest {
    @Test
    fun groupsAndTabOrderMatchTheMockup() {
        assertEquals(listOf("Start", "Markets", "Strategies", "Account"), NavGroup.shown.map { it.label }) // Start since #440
        assertEquals(NavGroup.entries.toSet(), NavGroup.shown.toSet())
        // the mockup's five plus Calendar, the phone's home for the desktop's `tradebot calendar`, Company (#435) and the Heat map (#452)
        assertEquals(listOf("Chart", "Heat map", "Company", "Screener", "Scanner", "Pairs", "News", "Calendar"), NavGroup.Markets.pages.map { it.label })
        assertEquals(listOf("Backtest", "Evolve", "Basket", "Scripts"), NavGroup.Strategies.pages.map { it.label })
        assertEquals(listOf("Portfolio", "Bots", "Journal"), NavGroup.Account.pages.map { it.label })
    }

    @Test
    fun everyPageBelongsToExactlyOneGroup() {
        Page.entries.forEach { page -> assertEquals(1, NavGroup.entries.count { page in it.pages }, page.name) }
    }

    @Test
    fun startsOnMarketsChart() {
        assertEquals(NavGroup.Markets, NavSelection().group)
        assertEquals(Page.Chart, NavSelection().page)
    }

    @Test
    fun switchingGroupsKeepsTheLastTabOfEachGroup() {
        val s = NavSelection()
            .selectPage(Page.Pairs)
            .selectGroup(NavGroup.Strategies)
            .selectPage(Page.Evolve)
            .selectGroup(NavGroup.Account)
        assertEquals(Page.Portfolio, s.page) // the Account group opens on Portfolio
        assertEquals(Page.Evolve, s.selectGroup(NavGroup.Strategies).page)
        assertEquals(Page.Pairs, s.selectGroup(NavGroup.Markets).page)
    }

    @Test
    fun selectingAPageSwitchesToItsGroup() {
        val s = NavSelection().selectPage(Page.Journal)
        assertEquals(NavGroup.Account, s.group)
        assertEquals(Page.Journal, s.page)
    }

    @Test
    fun selectionSurvivesSaveAndRestore() {
        val s = NavSelection().selectPage(Page.News).selectPage(Page.Scripts)
        val restored = NavSelection.fromInts(s.toInts())
        assertEquals(s.group, restored.group)
        NavGroup.entries.forEach { assertEquals(s.pageOf(it), restored.pageOf(it)) }
    }

    @Test
    fun aSelectionSavedBeforePortfolioMovedFirstStillRestoresBots() {
        // saved by an older version: Account open, its last tab Bots; pages are saved by Page.ordinal (10 = Bots),
        // so the enum keeps its order and only the Account tab list changed (#384)
        val restored = NavSelection.fromInts(listOf(NavGroup.Account.ordinal, 0, 6, 10))
        assertEquals(Page.Bots, restored.page)
    }

    @Test
    fun aSelectionSavedBeforeStartWasAddedKeepsItsGroup() {
        val restored = NavSelection.fromInts(listOf(2, 0, 6, 12)) // Account, its last tab Journal, saved with three groups
        assertEquals(Page.Journal, restored.page)
        assertEquals(Page.Start, restored.pageOf(NavGroup.Start))
    }

    @Test
    fun startOpensAndIsLeftAgain() {
        val s = NavSelection().selectPage(Page.Start)
        assertEquals(NavGroup.Start to Page.Start, s.group to s.page)
        assertEquals(Page.Chart, s.selectGroup(NavGroup.Markets).page)
    }

    @Test
    fun corruptSavedStateFallsBackToDefaults() {
        val restored = NavSelection.fromInts(listOf(99, Page.Journal.ordinal, -1))
        assertEquals(NavGroup.Markets, restored.group)
        assertEquals(Page.Chart, restored.pageOf(NavGroup.Markets)) // Journal is not a Markets page
        assertEquals(Page.Backtest, restored.pageOf(NavGroup.Strategies))
    }

    @Test
    fun railFromMediumWidthOn() {
        assertEquals(NavLayout.BottomBar, navLayoutFor(360f))
        assertEquals(NavLayout.BottomBar, navLayoutFor(599.9f))
        assertEquals(NavLayout.Rail, navLayoutFor(600f))
        assertEquals(NavLayout.Rail, navLayoutFor(1280f))
    }

    @Test
    fun modeChipShortensWhenTheBarIsTooNarrow() {
        val mode = TradingMode.Research
        assertEquals("RESEARCH · NO ORDERS", modeLabelFor(mode, 500f, 128f, 100f, 150f))
        assertEquals("NO ORDERS", modeLabelFor(mode, 360f, 128f, 100f, 150f))
        assertEquals(mode.label, modeLabelFor(mode, 378f, 128f, 100f, 150f)) // exactly fits
    }
}
