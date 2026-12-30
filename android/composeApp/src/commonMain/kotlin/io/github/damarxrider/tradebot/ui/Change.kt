// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import kotlin.math.abs
import kotlin.math.roundToLong

/** [Flat]: unchanged at the decimals shown; [None]: no value at all. */
enum class Direction { Up, Down, Flat, None }

/** A signed figure ready to show: its direction and the text, e.g. `Up` + "+2.41%" or `Down` + "−0.86%". */
data class FormattedChange(val direction: Direction, val text: String) {
    /** What a screen reader says, since the triangle and colour carry the sign visually. */
    val spoken: String
        get() = when (direction) {
            Direction.Up -> "up ${text.removePrefix("+")}"
            Direction.Down -> "down ${text.removePrefix(MINUS)}"
            Direction.Flat -> "unchanged"
            Direction.None -> "no value"
        }
}

private const val MINUS = "−" // typographic minus, as in the mockups
private const val MAX_DECIMALS = 9

/**
 * Formats a change the way the mockups do: sign, en-US digit grouping, fixed [decimals], [suffix].
 * The direction follows the rounded value, so 0 and -0.001 at 2 decimals read "0.00%" and point nowhere.
 * A missing value (NaN or infinite) gives [Direction.None] and an em dash.
 */
fun formatChange(value: Double, decimals: Int = 2, suffix: String = "%"): FormattedChange {
    if (!value.isFinite()) return FormattedChange(Direction.None, "—")
    val magnitude = formatFixed(abs(value), decimals)
    val isZero = magnitude.none { it in '1'..'9' }
    return when {
        isZero -> FormattedChange(Direction.Flat, "$magnitude$suffix")
        value < 0 -> FormattedChange(Direction.Down, "$MINUS$magnitude$suffix")
        else -> FormattedChange(Direction.Up, "+$magnitude$suffix")
    }
}

/** [value] with [decimals] fixed decimals and comma thousands separators, e.g. 64218.5 -> "64,218.50". */
fun formatFixed(value: Double, decimals: Int): String {
    require(decimals in 0..MAX_DECIMALS) { "decimals must be 0..$MAX_DECIMALS, got $decimals" }
    require(value.isFinite()) { "value must be finite, got $value" }
    var scale = 1L
    repeat(decimals) { scale *= 10 }
    val scaled = (abs(value) * scale).roundToLong()
    val whole = (scaled / scale).toString().reversed().chunked(3).joinToString(",").reversed()
    val fraction = if (decimals == 0) "" else "." + (scaled % scale).toString().padStart(decimals, '0')
    val sign = if (value < 0 && scaled != 0L) "-" else ""
    return "$sign$whole$fraction"
}

/**
 * An up/down figure. Colour is always paired with a drawn triangle (project rule), so the sign never relies on
 * colour alone: up = `up` colour + triangle pointing up, down = `down` colour + triangle pointing down.
 */
@Composable
fun ChangeText(
    value: Double,
    modifier: Modifier = Modifier,
    decimals: Int = 2,
    suffix: String = "%",
    style: TextStyle = LocalTradebotType.current.figure,
) {
    val colors = LocalTradebotColors.current
    val change = formatChange(value, decimals, suffix)
    val color = when (change.direction) {
        Direction.Up -> colors.up
        Direction.Down -> colors.down
        Direction.Flat, Direction.None -> colors.muted
    }
    Row(
        modifier.clearAndSetSemantics { contentDescription = change.spoken },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (change.direction == Direction.Up || change.direction == Direction.Down) {
            Triangle(pointsUp = change.direction == Direction.Up, color = color)
            Spacer(Modifier.width(4.dp))
        }
        Text(change.text, color = color, style = style, maxLines = 1)
    }
}

/** The mockup's `.tri`: 9 dp wide, 7 dp tall. Pair it with the up/down colour wherever a direction is shown. */
@Composable
fun Triangle(pointsUp: Boolean, color: Color) {
    Canvas(Modifier.size(width = 9.dp, height = 7.dp)) {
        val path = Path().apply {
            if (pointsUp) {
                moveTo(size.width / 2, 0f); lineTo(size.width, size.height); lineTo(0f, size.height)
            } else {
                moveTo(0f, 0f); lineTo(size.width, 0f); lineTo(size.width / 2, size.height)
            }
            close()
        }
        drawPath(path, color)
    }
}
