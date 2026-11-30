// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SheetScrollTest {
    @Test
    fun upwardScrollLeftAtTheEndOfTheListIsSwallowed() {
        val left = KeepSheetInPlace.onPostScroll(Offset.Zero, Offset(0f, -40f), NestedScrollSource.UserInput)
        assertEquals(Offset(0f, -40f), left)
    }

    @Test
    fun downwardPullAtTheTopStillReachesTheSheet() {
        val left = KeepSheetInPlace.onPostScroll(Offset.Zero, Offset(0f, 40f), NestedScrollSource.UserInput)
        assertEquals(Offset.Zero, left)
    }

    @Test
    fun upwardFlingLeftAtTheEndIsSwallowed() = runTest {
        assertEquals(Velocity(0f, -3000f), KeepSheetInPlace.onPostFling(Velocity.Zero, Velocity(0f, -3000f)))
    }

    @Test
    fun downwardFlingAtTheTopStillReachesTheSheet() = runTest {
        assertEquals(Velocity.Zero, KeepSheetInPlace.onPostFling(Velocity.Zero, Velocity(0f, 3000f)))
    }
}
