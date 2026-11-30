// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity

/**
 * Stops a list inside a `ModalBottomSheet` from pushing the sheet upward once the list hits its end (#247).
 *
 * Material3 hands the list's leftover scroll and fling to the sheet. An upward fling makes the sheet spring
 * past its open position: the content slides under the status bar, a gap opens below it and the last row is
 * cut off. This connection swallows only the upward leftovers, so pulling down at the top of the list still
 * drags the sheet closed.
 */
object KeepSheetInPlace : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
        if (available.y < 0f) Offset(0f, available.y) else Offset.Zero

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity =
        if (available.y < 0f) Velocity(0f, available.y) else Velocity.Zero
}

/** Put on the scrolling content of a bottom sheet, before `verticalScroll` or on the `LazyColumn`. */
fun Modifier.keepSheetInPlace(): Modifier = nestedScroll(KeepSheetInPlace)
