// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.heatmap

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Heat map page's choices, the way back, and what it shows while figures come, change or stay away (#452). */
class HeatStateTest {
    private val web = FakeSources().apply {
        firms = listOf(
            Firm("AAPL", "technology", 5e12, change = 0.5), Firm("NVDA", "technology", 4e12, change = -2.0), Firm("SMALL", "technology", 1e11, change = 20.0),
            Firm("XOM", "energy", 6e11, "NYQ", change = 1.0), Firm("SAP.DE", "technology", 4e11, "GER", "EUR"),
        )
        funds = mapOf("Large Blend" to listOf("VTI" to 1.7e12))
    }
    private val state = web.state()

    @Test
    fun theFirstScreenHasTheSectorsAndWhatMovedThemMost() = runTest {
        state.refresh()
        val (technology, energy) = state.groupsShown()
        assertEquals("Technology" to "NVDA", technology.label to technology.most?.symbol) // the change times the value: not SMALL's 20%
        assertEquals("Energy" to 0.01, energy.label to energy.change)
        assertTrue(state.overview)
    }

    @Test
    fun aSectorOpensWithItsCompaniesAndBackReturnsToAll() = runTest {
        state.refresh()
        state.openGroup("energy")
        assertEquals(listOf("XOM"), state.tiles().map { it.symbol })
        assertEquals("Whole world, Energy", state.title())
        state.mark("XOM")
        state.openGroup(null)
        assertTrue(state.overview && state.marked == null)
        assertEquals(1, web.questions("\"Technology\"").size) // opening a sector asks for nothing
    }

    @Test
    fun aCompanyIsMarkedUntilTappedAgain() {
        state.mark("XOM")
        state.mark("NVDA")
        assertEquals("NVDA", state.marked)
        state.mark("NVDA")
        assertNull(state.marked)
    }

    @Test
    fun theListRanksByChangeOrSizeAndCounts() = runTest {
        state.refresh()
        state.openGroup("technology")
        assertEquals(listOf("SMALL", "SAP.DE", "AAPL", "NVDA"), state.ranked().map { it.symbol })
        state.order(size = true)
        assertEquals(listOf("AAPL", "NVDA", "SAP.DE", "SMALL"), state.ranked().map { it.symbol })
        assertEquals("3 up, 1 down", state.counts())
        assertTrue(web.state().bySize) // remembered
    }

    @Test
    fun choicesAreRememberedAndFitTheirKind() = runTest {
        state.choose(show = "country:de", colour = "3m")
        assertEquals(HeatView(show = "country:de", colour = "3m"), web.state().view)
        state.openGroup("technology")
        state.choose(kind = HeatKind.Coins)
        assertEquals(HeatView(HeatKind.Coins), state.view) // no countries, and no source for three months
        assertFalse(state.overview || state.open != null)
        assertEquals(HeatView(), HeatView.read("Bonds|moon|2w|Huge"))
        assertEquals(HeatView(), HeatView.read("broken"))
    }

    @Test
    fun aLateAnswerForAnEarlierChoiceIsDropped() = runTest {
        val gate = CompletableDeferred<Unit>()
        web.hold = gate
        val world = async { state.refresh() }
        testScheduler.runCurrent()
        assertTrue(state.loading)
        state.choose(kind = HeatKind.Etfs)
        assertFalse(state.loading)
        gate.complete(Unit)
        world.await()
        assertNull(state.heat)
        state.refresh()
        assertEquals(listOf("VTI"), state.tiles().map { it.symbol })
    }

    @Test
    fun offlineTheKeptFiguresStayAndSaySo() = runTest {
        state.refresh()
        web.clock += HeatState.REFRESH_MS
        web.broken = setOf("finance")
        val later = web.state()
        later.refresh()
        assertEquals(5, later.tiles().size)
        assertTrue(later.error.isNotEmpty() && later.note { "9:00" }.startsWith("These figures are from 9:00: new ones can't be loaded."))
        // not again and again: the user can ask, or two minutes pass
        val asked = web.asked.size
        later.refresh()
        assertEquals(asked, web.asked.size)
        web.broken = emptySet()
        later.refresh(retry = true)
        assertEquals("" to web.clock, later.error to later.heat?.stamp)
    }

    @Test
    fun offlineWithNothingKeptThereIsOnlyTheReason() = runTest {
        web.broken = setOf("finance")
        state.refresh()
        assertTrue(state.heat == null && state.error.isNotEmpty() && !state.loading)
    }

    @Test
    fun figuresAreRenewedAfterAQuarterOfAnHour() = runTest {
        state.refresh()
        val asked = web.asked.size
        web.clock += HeatState.REFRESH_MS - 1
        state.refresh()
        assertEquals(asked, web.asked.size)
        web.clock += 1
        state.refresh()
        assertTrue(web.asked.size > asked)
    }

    @Test
    fun aLoadThatIsStoppedLeavesNoHalfMap() = runTest {
        val gate = CompletableDeferred<Unit>()
        web.hold = gate
        val load = async { state.refresh() }
        testScheduler.runCurrent()
        load.cancelAndJoin()
        assertTrue(state.heat == null && !state.loading)
    }

    @Test
    fun aLongerChangeIsLoadedWhenChosenAndOnlyForWhatIsShown() = runTest {
        state.refresh()
        state.openGroup("energy")
        state.choose(colour = "1w")
        assertNull(state.figure(state.tiles().single()))
        web.asked.clear()
        state.loadChanges()
        assertEquals(1.0, state.figure(state.tiles().single()))
        assertTrue(web.asked.single().let { "XOM" in it && "AAPL" !in it })
        state.loadChanges()
        assertEquals(1, web.asked.size)
    }

    @Test
    fun aSymbolWithoutAHistoryIsAskedOnce() = runTest {
        web.firms = listOf(Firm("UNKNOWN", "energy", 1e11))
        state.refresh()
        state.choose(colour = "1w")
        state.loadChanges()
        val asked = web.asked.size
        state.loadChanges()
        assertEquals(asked, web.asked.size)
        assertTrue("There are no figures for this colour now." in state.note { "" })
    }

    @Test
    fun theStartPagesSectorsComeFromThisPageWithoutADownload() = runTest {
        val start = web.state()
        start.readSectors()
        assertEquals(emptyList(), start.sectors)
        assertEquals(0, web.asked.size)
        state.refresh()
        assertEquals(listOf("technology", "energy"), state.sectors.map { it.key })
        val asked = web.asked.size
        start.readSectors()
        assertEquals(state.sectors to web.clock, start.sectors to start.sectorsAt)
        assertEquals(asked, web.asked.size)
        // a map of a country is not the world
        state.choose(show = "country:de")
        state.refresh()
        assertEquals(start.sectors, state.sectors)
        state.showWorld("energy")
        assertEquals("world" to "energy", state.view.show to state.open)
    }
}
