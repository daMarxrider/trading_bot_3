// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import io.github.damarxrider.tradebot.theme.screenBackground
import io.github.damarxrider.tradebot.ui.DialogTitle
import io.github.damarxrider.tradebot.ui.rememberAppScope
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.AlertDialog
import io.github.damarxrider.tradebot.ui.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import io.github.damarxrider.tradebot.ui.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.backtest.ChipRow
import io.github.damarxrider.tradebot.brokers.plainDecimal
import io.github.damarxrider.tradebot.rememberAuthenticator
import io.github.damarxrider.tradebot.settings.AppSettings
import io.github.damarxrider.tradebot.studies.ScreenBar
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.SearchTarget
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.formatPrice
import kotlinx.coroutines.launch
import io.github.damarxrider.tradebot.ui.ScrollWithActions
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

/**
 * The order ticket: exchange, pair, side, market or limit, amount. Review shows the rounded order; the first real
 * order needs the risk notice accepted (mockup "About & first live run" B), and every order the screen lock.
 */
@Composable
fun OrderTicket(state: OrderState, settings: AppSettings, markets: MarketsState, now: () -> Long) {
    if (!state.open) return
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val scope = rememberAppScope()
    val auth = rememberAuthenticator()
    var review by remember { mutableStateOf<Pair<Double, Double?>?>(null) }
    var riskNotice by remember { mutableStateOf(false) }
    val close = { state.open = false }
    PlatformBackHandler(enabled = true) { close() }
    LaunchedEffect(state.broker, state.symbol) { state.prepare() }
    fun confirmAndPlace() {
        val (amount, price) = review ?: return
        val r = state.rules ?: return
        val what = "${state.side.replaceFirstChar { it.uppercase() }} ${plainDecimal(amount, r.step)} ${r.base}" +
            (if (price != null) " at ${plainDecimal(price, r.tick)} ${r.quote}" else " at market") + " on ${state.broker?.title}"
        auth.confirm("Confirm order", what) { ok, reason ->
            if (ok) {
                review = null
                scope.launch { state.place() }
            } else {
                state.error = reason?.let { "Not placed: $it" } ?: "Not placed."
                review = null
            }
        }
    }
    Box(Modifier.fillMaxSize().screenBackground().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
        Column(Modifier.align(androidx.compose.ui.Alignment.TopCenter).widthIn(max = io.github.damarxrider.tradebot.shell.READABLE_WIDTH).fillMaxSize()) {
            ScreenBar("New order", lead = { TipIconButton(TbIcons.Close, "Close", "Closes the ticket. Nothing is ordered.", close) }, actions = {})
            val placed = state.placed
            if (placed != null) {
                Column(Modifier.weight(1f).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Order placed", color = colors.text, style = type.title)
                    Text(
                        "${state.broker?.title} order ${placed.id}: ${placed.status}. Filled ${formatPrice(placed.filled)} of ${formatPrice(placed.amount)}" +
                            (placed.averagePrice?.let { " at ${formatPrice(it)}" } ?: "") + ".",
                        color = colors.text, style = type.body,
                    )
                    Text("It is in the Journal, tagged manual.", color = colors.muted, style = type.secondary)
                }
                Button(onClick = close, modifier = Modifier.fillMaxWidth().padding(16.dp).height(48.dp)) { Text("Done") }
                return@Column
            }
            ScrollWithActions(Modifier.weight(1f), content = {
                val brokers = state.let { settingsBrokers(it) }
                SubHeader("Exchange", tip = "The exchanges whose API keys you added in Settings. The order goes to the one picked here.")
                ChipRow(brokers.map { it.title }, brokers.indexOf(state.broker).coerceAtLeast(0), tips = brokers.map { "Order on ${it.title}." }) { state.broker = brokers[it] }
                SubHeader("Pair", tip = "What to trade, such as BTC/USDT: buy or sell the first currency, paid in the second. Tap to pick another.")
                Row(Modifier.fillMaxWidth().clickable { markets.openSearch(SearchTarget.Pick("Order for") { state.symbol = it.symbol }) }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(state.symbol, Modifier.weight(1f), color = colors.text, style = type.title)
                    state.lastPrice?.let { Text("last ${formatPrice(it)}", color = colors.muted, style = type.secondary) }
                    Icon(TbIcons.ChevronDown, null, Modifier.padding(start = 8.dp).size(20.dp), tint = colors.muted)
                }
                ChipRow(
                    listOf("Buy", "Sell"), if (state.side == "buy") 0 else 1,
                    tips = listOf("Buy the first currency of the pair with the second.", "Sell the first currency of the pair for the second."),
                ) { state.side = if (it == 0) "buy" else "sell" }
                ChipRow(
                    listOf("Market", "Limit"), if (state.type == "market") 0 else 1,
                    tips = listOf(
                        "Fills right away at the best price on offer. Fast, but in a thin market the price can be worse than the last one.",
                        "Fills only at your price or better. It may wait, or never fill.",
                    ),
                ) { state.type = if (it == 0) "market" else "limit" }
                val r = state.rules
                OutlinedTextField(
                    state.amountText, { state.amountText = it; state.error = null }, label = { Text("Amount" + (r?.let { " (${it.base})" } ?: "")) },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    supportingText = r?.let { { Text("Steps of ${plainDecimal(it.step, it.step)}, at least ${plainDecimal(maxOf(it.minAmount, it.step), it.step)}") } },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
                if (state.type == "limit") {
                    OutlinedTextField(
                        state.priceText, { state.priceText = it; state.error = null }, label = { Text("Limit price" + (r?.let { " (${it.quote})" } ?: "")) },
                        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                val amount = state.amountText.replace(',', '.').toDoubleOrNull()
                val px = if (state.type == "limit") state.priceText.replace(',', '.').toDoubleOrNull() else state.lastPrice
                if (amount != null && px != null && r != null) {
                    Text("About ${formatPrice(amount * px)} ${r.quote}" + if (state.type == "market") ", at whatever the market pays" else "", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.secondary)
                }
                state.error?.let { Text(it, Modifier.padding(16.dp), color = colors.warn, style = type.secondary) }
                Text("Every order is confirmed with your fingerprint, face or screen lock. Not financial advice.", Modifier.padding(16.dp), color = colors.muted, style = type.label)
            }) {
            val checking = state.checking
            Tip(if (checking) "Asks the exchange whether the last order arrived. Nothing is ordered." else "Shows the order rounded to the exchange's steps before anything is sent. Placing it then asks for your fingerprint, face or screen lock.", Modifier.fillMaxWidth().padding(16.dp)) {
                Button(
                    enabled = !state.placing && (checking || state.rules != null),
                    onClick = { if (checking) scope.launch { state.place() } else state.check()?.let { review = it } },
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) { Text(if (state.placing) (if (checking) "Waiting for the exchange…" else "Placing…") else if (checking) "Check the order" else "Review order") }
            }
            }
        }
    }
    review?.let { (amount, price) ->
        val r = state.rules ?: return@let
        val real = state.broker?.let { state.isTestnet(it) } != true
        AlertDialog(
            onDismissRequest = { review = null },
            title = { DialogTitle(if (state.side == "buy") "Buy ${r.base}?" else "Sell ${r.base}?") },
            text = {
                Text(
                    "${state.side.replaceFirstChar { it.uppercase() }} ${plainDecimal(amount, r.step)} ${r.base} " +
                        (if (price != null) "with a limit of ${plainDecimal(price, r.tick)} ${r.quote}" else "at market") +
                        " on ${state.broker?.title}${if (real) "" else " (testnet)"}." +
                        (state.lastPrice?.let { " About ${formatPrice(amount * (price ?: it))} ${r.quote}." } ?: ""),
                )
            },
            confirmButton = {
                TextButton(onClick = { if (real && settings.riskAccepted == null) riskNotice = true else confirmAndPlace() }) { Text("Place order") }
            },
            dismissButton = { TextButton(onClick = { review = null }) { Text("Cancel") } },
        )
    }
    if (riskNotice) {
        var ticked by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { riskNotice = false },
            icon = { Icon(TbIcons.Alert, null, tint = colors.down) },
            title = { DialogTitle("Trade with real money?") },
            text = {
                Column {
                    Text(
                        "This order goes to ${state.broker?.title} with real money. You can lose more than you expect. tradebot gives no advice and no warranty.",
                        color = colors.muted, style = type.body,
                    )
                    Row(Modifier.padding(top = 12.dp).clickable { ticked = !ticked }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(ticked, { ticked = it })
                        Text("I understand and accept the risk.", style = type.body, color = colors.text)
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = ticked, onClick = { settings.acceptRisk(now()); riskNotice = false; confirmAndPlace() }) { Text("Go on") }
            },
            dismissButton = { TextButton(onClick = { riskNotice = false; review = null }) { Text("Cancel") } },
        )
    }
}

private fun settingsBrokers(state: OrderState) = state.connected
