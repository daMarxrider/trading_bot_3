// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import io.github.damarxrider.tradebot.symbols.LocalSymbolNames
import io.github.damarxrider.tradebot.symbols.SymbolNames
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType

/**
 * What a symbol row prints (#310): the ticker line, and the name line under it, or `""` when the name is unknown and
 * the row shows the ticker alone. [detail] (exchange, share class) follows the name after a dot; with no name it
 * stays alone on the second line, as before. Pure, so a host test can pin the rules.
 */
data class SymbolText(val ticker: String, val name: String) {
    companion object {
        fun of(symbol: String, names: SymbolNames, name: String? = null, detail: String = ""): SymbolText {
            val line = (name?.takeIf { it.isNotBlank() } ?: names.name(symbol))
            return SymbolText(SymbolNames.tickerText(symbol), listOf(line, detail).filter { it.isNotBlank() }.joinToString(" · "))
        }
    }
}

/** Ticker 14 / 500, name 11 / 400 in the muted token: the Android size of the approved desktop pair. */
@Composable
fun tickerStyle(): TextStyle = LocalTradebotType.current.body.copy(fontWeight = FontWeight.Medium, lineHeight = 18.sp)

@Composable
fun nameStyle(): TextStyle = LocalTradebotType.current.label.copy(fontSize = 11.sp, lineHeight = 14.sp)

/**
 * The shared symbol line of every list: the ticker, the product's name beneath it in smaller, muted text, each on one
 * line with an ellipsis, never a third line (#310). Without a known name the ticker stands alone and the row keeps
 * its height. [name] overrides the resolver's, [detail] adds to the name line, [ticker] styles the ticker (the bold
 * base asset of a coin pair). Long-press shows the whole text.
 */
@Composable
fun SymbolName(
    symbol: String,
    modifier: Modifier = Modifier,
    name: String? = null,
    detail: String = "",
    ticker: AnnotatedString? = null,
) {
    val colors = LocalTradebotColors.current
    val text = SymbolText.of(symbol, LocalSymbolNames.current, name, detail)
    Tip(symbolTip(text), modifier) {
        Column {
            androidx.compose.material3.Text(
                ticker ?: AnnotatedString(text.ticker), color = colors.text, style = tickerStyle(),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (text.name.isNotEmpty()) {
                androidx.compose.material3.Text(text.name, color = colors.muted, style = nameStyle(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** The long-press text of a row whose name may be cut: the ticker and the whole name; null when there is no name. */
fun symbolTip(text: SymbolText): String? = if (text.name.isEmpty()) null else "${text.ticker}\n${text.name}"

/** Variant B for chips: the ticker only, the name in a long-press tip. */
@Composable
fun symbolChipTip(symbol: String): String? {
    val names = LocalSymbolNames.current
    return symbolTip(SymbolText.of(symbol, names))
}
