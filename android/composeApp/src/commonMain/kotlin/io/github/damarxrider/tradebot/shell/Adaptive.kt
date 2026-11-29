// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Material's expanded width class starts here: rail, list-detail and capped forms (mockup "Tablet"). */
val EXPANDED_WIDTH: Dp = 840.dp

/** Forms and lists stop growing here on tablets, so lines stay readable and values sit near their labels. */
val READABLE_WIDTH: Dp = 760.dp

/** [content] at full width on phones, centred and at most [READABLE_WIDTH] wide on tablets. */
@Composable
fun Readable(modifier: Modifier, content: @Composable (Modifier) -> Unit) {
    BoxWithConstraints(modifier) {
        if (maxWidth >= EXPANDED_WIDTH) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) { content(Modifier.widthIn(max = READABLE_WIDTH).fillMaxHeight()) }
        } else content(Modifier.fillMaxSize())
    }
}
