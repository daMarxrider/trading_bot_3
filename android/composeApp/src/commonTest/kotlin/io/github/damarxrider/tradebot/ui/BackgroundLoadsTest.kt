// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The loads that outlive their page (#331). */
class BackgroundLoadsTest {
    @Test
    fun askingAgainWhileItRunsJoinsTheRunningLoad() = runTest {
        val loads = BackgroundLoads(backgroundScope)
        val gate = CompletableDeferred<Unit>()
        var started = 0
        loads.start("k", listOf(1)) { started++; gate.await() }
        runCurrent()
        loads.start("k", listOf(1)) { started++ } // the page came back
        runCurrent()
        assertEquals(1, started)
        assertTrue(loads.running("k"))
        gate.complete(Unit)
        runCurrent()
        assertFalse(loads.running("k"))
        loads.start("k", listOf(1)) { started++ } // finished: asking again loads again, as the page's effect did
        runCurrent()
        assertEquals(2, started)
    }

    @Test
    fun otherInputsReplaceTheRunningLoadAfterItCleanedUp() = runTest {
        val loads = BackgroundLoads(backgroundScope)
        val order = mutableListOf<String>()
        loads.start("k", listOf("old")) {
            try {
                awaitCancellation()
            } finally {
                order += "old cleaned up"
            }
        }
        runCurrent()
        loads.start("k", listOf("new")) { order += "new"; awaitCancellation() }
        runCurrent()
        assertEquals(listOf("old cleaned up", "new"), order)
        assertTrue(loads.running("k"), "the replaced load's end doesn't mark the new one as done")
    }
}
