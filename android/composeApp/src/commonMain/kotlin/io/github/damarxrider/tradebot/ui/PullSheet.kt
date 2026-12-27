// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.theme.Edge
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.panel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private const val FLING_VELOCITY = 1_200f

/** The stop a drag released at [height] with [velocity] (px/s, positive = down) settles on. */
internal fun settleStop(height: Float, velocity: Float, stops: List<Float>): Float = when {
    velocity < -FLING_VELOCITY -> stops.firstOrNull { it > height + 1 } ?: stops.last()
    velocity > FLING_VELOCITY -> stops.lastOrNull { it < height - 1 } ?: stops.first()
    else -> stops.minBy { abs(it - height) }
}

/**
 * A sheet over the lower part of a page that stays there: dragged by its handle or its [head] it rests at one of
 * [stops] (heights in pixels, lowest first), the first one to begin with. The height is read only during layout, so
 * dragging doesn't recompose the content. [head] and [body] hear whether it is above the first stop; `pullUp` takes it to
 * the second.
 */
@Composable
fun PullSheet(
    stops: List<Float>,
    modifier: Modifier = Modifier,
    head: @Composable (open: Boolean, pullUp: () -> Unit) -> Unit,
    body: @Composable (open: Boolean) -> Unit,
) {
    val colors = LocalTradebotColors.current
    val scope = rememberCoroutineScope()
    var height by remember { mutableFloatStateOf(stops.first()) }
    val lowest = stops.first()
    val open by remember(lowest) { derivedStateOf { height > lowest + 1 } } // flips twice per drag, not every frame

    fun settle(target: Float, velocity: Float = 0f) {
        scope.launch { animate(height, target, velocity, spring(stiffness = 500f)) { v, _ -> height = v } }
    }

    val drag = rememberDraggableState { delta -> height = (height - delta).coerceIn(stops.first(), stops.last()) }
    val shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    Column(
        modifier.fillMaxWidth()
            .layout { measurable, constraints ->
                val h = height.roundToInt().coerceAtMost(constraints.maxHeight)
                val placeable = measurable.measure(constraints.copy(minHeight = h, maxHeight = h))
                layout(placeable.width, h) { placeable.place(0, 0) }
            }
            .shadow(8.dp, shape)
            .clip(shape)
            .panel(28.dp, setOf(Edge.Bottom)),
    ) {
        Column(
            Modifier.fillMaxWidth().draggable(
                drag,
                Orientation.Vertical,
                onDragStopped = { velocity -> settle(settleStop(height, velocity, stops), -velocity) },
            ),
        ) {
            Box(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 10.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.size(32.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(colors.outline))
            }
            head(open) { settle(stops[1]) }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { body(open) }
    }
}
