// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.glossary

import io.github.damarxrider.tradebot.backtest.Aggregate
import io.github.damarxrider.tradebot.backtest.Objective
import io.github.damarxrider.tradebot.backtest.SearchMethod
import io.github.damarxrider.tradebot.scanner.INDEX_PREFIX
import io.github.damarxrider.tradebot.scanner.ScanSetup
import io.github.damarxrider.tradebot.screener.IndexUniverses
import io.github.damarxrider.tradebot.symbols.Watchlists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GlossaryTest {
    @Test
    fun everyChoiceTheAppOffersIsExplained() {
        (Objective.entries.map { it.key } + SearchMethod.entries.map { it.key } + Aggregate.entries.map { it.key }).forEach {
            assertNotNull(Glossary.explain(it), it)
        }
        listOf("Return", "Max drawdown", "vs buy & hold (XIRR)", "Sharpe", "Trades", "Win rate", "Profit factor", "CAGR").forEach {
            assertNotNull(Glossary.explainLabel(it), it)
        }
        assertNull(Glossary.explainLabel("Positions on average"))
        assertTrue(Glossary.explain("max_drawdown")!!.startsWith("The biggest fall from a high point"))
    }

    @Test
    fun titlesReadAsWords() {
        assertEquals(listOf("Max drawdown", "XIRR", "Genetic algorithm", "Walk-forward"), listOf("max_drawdown", "xirr", "ga", "walk-forward").map { Glossary.title(it) })
        assertTrue(Glossary.entries.size > 100)
        assertEquals(Glossary.entries.map { it.second }.distinct().size, Glossary.entries.size)
    }

    @Test
    fun theScannerCanWatchAnIndex() {
        val lists = Watchlists(listOf(io.github.damarxrider.tradebot.symbols.Watchlist("Main", emptyList())))
        val dow = IndexUniverses.first { it.id == "dow30" }
        val s = ScanSetup(sources = emptyList()).toggleSource("${INDEX_PREFIX}dow30")
        assertEquals(dow.symbols, s.symbols(lists))
        assertEquals(1, s.sourceCount(lists))
        assertNull(s.problem(lists))
        assertEquals("Switch on a watchlist or an index", ScanSetup(sources = emptyList()).problem(lists))
        assertEquals(s, ScanSetup.fromJson(s.toJson()))
    }
}
