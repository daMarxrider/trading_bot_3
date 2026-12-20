// SPDX-License-Identifier: GPL-3.0-or-later
@file:OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)

package io.github.damarxrider.tradebot.alerts

import io.github.damarxrider.tradebot.theme.screenBackground
import androidx.compose.foundation.background
import io.github.damarxrider.tradebot.ui.SymbolName
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.Button
import io.github.damarxrider.tradebot.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import io.github.damarxrider.tradebot.ui.ModalBottomSheet
import io.github.damarxrider.tradebot.ui.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.KeyValueStore
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.data.MarketData
import io.github.damarxrider.tradebot.data.Timeframe
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.indicators.Indicators
import io.github.damarxrider.tradebot.scanner.FilterOp
import io.github.damarxrider.tradebot.scanner.ScanFilter
import io.github.damarxrider.tradebot.scanner.formatBound
import io.github.damarxrider.tradebot.studies.ScreenBar
import io.github.damarxrider.tradebot.symbols.MarketsState
import io.github.damarxrider.tradebot.symbols.SearchTarget
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.caps
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.FilterChip
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.keepSheetInPlace
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random
import kotlin.time.Clock
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

/** How often the open app checks the due alerts (each alert has its own interval on top). */
private const val FOREGROUND_TICK_MS = 60_000L

/** The alerts list and the new-alert sheet; the list mirrors [AlertStore] so the UI and the worker agree. */
class AlertsState(store: KeyValueStore, private val market: MarketData) {
    private val alerts = AlertStore(store)
    var list by mutableStateOf(alerts.load())
        private set
    var open by mutableStateOf(false)

    /** Counts edits, so the ticker checks right after one instead of up to a minute later. */
    var changes by mutableStateOf(0)
        private set

    /** The alert in the sheet: a new one (not yet in [list]) or one being edited. */
    var editing by mutableStateOf<Alert?>(null)

    fun reload() {
        list = alerts.load()
    }

    fun save(a: Alert, delivery: AlertDelivery) {
        changes++
        alerts.put(a.copy(error = null, lastRun = 0)) // check a new or changed alert at the next tick
        reload()
        delivery.schedule(list.any { it.enabled })
        editing = null
    }

    fun toggle(a: Alert, delivery: AlertDelivery) {
        changes++
        alerts.put(a.copy(enabled = !a.enabled, armed = true, lastRun = 0))
        reload()
        delivery.schedule(list.any { it.enabled })
    }

    fun delete(a: Alert, delivery: AlertDelivery) {
        changes++
        alerts.remove(a.id)
        reload()
        delivery.schedule(list.any { it.enabled })
        editing = null
    }

    /** One pass while the app is open; the worker does the same in the background. */
    suspend fun tick(delivery: AlertDelivery) {
        // a fire nobody can see would switch the alert off for nothing: wait until notifications are allowed
        if (!delivery.allowed) return reload()
        val fired = AlertRunLock.withLock { alerts.runDue(market, Clock.System.now().toEpochMilliseconds()) }
        fired.forEach(delivery::notify)
        reload()
    }

    /** A new price alert on [symbol], pre-filled with [price] (the chart's last price). */
    fun newAlert(symbol: String, price: Double?) {
        editing = Alert(
            id = Random.nextLong().toULong().toString(16).take(8),
            kind = AlertKind.Price,
            symbol = symbol,
            value = price ?: Double.NaN,
        )
    }
}

/** Runs the due alerts every minute while the app is in the foreground (composition keeps it alive). */
@Composable
fun AlertTicker(state: AlertsState, delivery: AlertDelivery) {
    // restarts (and so checks at once) whenever an alert is added, changed or switched
    LaunchedEffect(state, delivery, state.changes) {
        delivery.schedule(state.list.any { it.enabled })
        while (true) {
            state.tick(delivery)
            delay(FOREGROUND_TICK_MS)
        }
    }
}

/** Mockup "Alerts" A: each alert as a sentence with a switch; fired ones say when. */
@Composable
fun AlertsScreen(state: AlertsState, markets: MarketsState, delivery: AlertDelivery) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    PlatformBackHandler(enabled = true) { state.open = false }
    Box(Modifier.fillMaxSize().screenBackground().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Column(Modifier.align(androidx.compose.ui.Alignment.TopCenter).widthIn(max = io.github.damarxrider.tradebot.shell.READABLE_WIDTH).fillMaxSize()) {
            ScreenBar(
                "Alerts",
                lead = { TipIconButton(TbIcons.Back, "Back", "Back to the app. Alerts keep running.", { state.open = false }) },
                actions = {},
            )
            if (!delivery.allowed && state.list.any { it.enabled }) {
                Row(
                    Modifier.fillMaxWidth().background(colors.surfaceHi).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Notifications are off, so alerts can't reach you.", Modifier.weight(1f), color = colors.text, style = type.secondary)
                    Tip("Asks Android to let tradebot post notifications.") { TextButton(onClick = { delivery.requestPermission {} }) { Text("Allow") } }
                }
            }
            if (state.list.isEmpty()) {
                Text(
                    "No alerts yet. Add one for a price or an indicator condition; it notifies you even when the app is closed (checked about every 15 minutes).",
                    Modifier.padding(24.dp),
                    color = colors.muted,
                    style = type.secondary,
                )
            }
            LazyColumn(Modifier.weight(1f)) {
                items(state.list, key = { it.id }) { a ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 72.dp)
                            .selectable(selected = false, role = Role.Button, onClick = { state.editing = a })
                            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(when (a.kind) { AlertKind.Price -> TbIcons.Bell; AlertKind.Indicator -> TbIcons.Chart; AlertKind.Scan -> TbIcons.Scanner }, null, tint = colors.muted)
                        Column(Modifier.weight(1f).padding(start = 14.dp, end = 8.dp)) {
                            if (a.kind == AlertKind.Scan) {
                                Text(a.describe(), color = if (a.enabled) colors.text else colors.muted, style = type.body, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            } else {
                                // ticker over name (#310), then the condition without the ticker it starts with
                                SymbolName(a.symbol)
                                Text(a.describe().removePrefix("${a.symbol} "), color = if (a.enabled) colors.text else colors.muted, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            val sub = buildList {
                                add(a.schedule())
                                if (a.lastFired > 0) add("fired " + formatTime(a.lastFired, TimeStyle.DayClock))
                            }.joinToString(" · ")
                            Text(sub, color = colors.muted, style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            a.error?.let { Text(it, color = colors.warn, style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        }
                        Tip(if (a.enabled) "On: the alert is checked. Off keeps it for later." else "Off: kept but not checked. Switch on to watch again.") {
                            Switch(checked = a.enabled, onCheckedChange = { state.toggle(a, delivery) })
                        }
                    }
                }
                item { Spacer(Modifier.height(88.dp)) }
            }
        }
        Tip("Creates an alert for the charted symbol, starting at its current price.", Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
            ExtendedFloatingActionButton(
                onClick = { state.newAlert(markets.symbol.symbol, markets.quotes[markets.symbol.symbol]?.price) },
                icon = { Icon(TbIcons.Plus, null) },
                text = { Text("New alert") },
            )
        }
    }
    state.editing?.let { AlertSheet(state, markets, delivery, it) }
}

/** Mockup "Alerts" B: symbol, condition, frequency and delivery in one sheet. */
@Composable
fun AlertSheet(state: AlertsState, markets: MarketsState, delivery: AlertDelivery, initial: Alert) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var a by remember(initial.id) { mutableStateOf(initial) }
    var priceText by remember(initial.id) { mutableStateOf(if (initial.value.isFinite()) formatBound(initial.value) else "") }
    var lowText by remember(initial.id) { mutableStateOf(initial.filter?.low?.let(::formatBound) ?: "30") }
    var highText by remember(initial.id) { mutableStateOf(initial.filter?.high?.let(::formatBound) ?: "70") }
    val isNew = state.list.none { it.id == initial.id }
    fun num(t: String) = t.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }
    // the alert as the form reads now
    val current = when (a.kind) {
        AlertKind.Price -> a.copy(value = num(priceText) ?: Double.NaN)
        AlertKind.Indicator, AlertKind.Scan -> if (a.signal != null) a else {
            val f = a.filter ?: ScanFilter(0, 0, Indicators.find(a.indicatorId)?.plotOutputs?.firstOrNull() ?: "value", FilterOp.Outside, 30.0, 70.0)
            val low = num(lowText) ?: Double.NaN
            val high = if (f.op.twoBounds) num(highText) ?: Double.NaN else low
            a.copy(filter = f.copy(low = low, high = high))
        }
    }
    val bad = problem(current) ?: current.filter?.let { f ->
        when {
            !f.low.isFinite() || !f.high.isFinite() -> "Enter the value"
            f.op.twoBounds && f.low >= f.high -> "Low must be below high"
            else -> null
        }
    }
    // the symbol search is a full screen under this popup: hide the sheet while it is open, keeping the form state
    if (markets.search != null) return
    ModalBottomSheet(onDismissRequest = { state.editing = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().keepSheetInPlace().verticalScroll(rememberScrollState()).imePadding().padding(bottom = 16.dp)) {
            Text(colors.caps(if (isNew) "New alert" else "Edit alert"), Modifier.padding(horizontal = 16.dp), color = colors.titleInk, style = type.appBarTitle)
            if (a.kind == AlertKind.Scan) {
                // the desktop's scan alert (#286): a watchlist's symbols, or symbols added one by one
                SubHeader("Symbols", tip = "The symbols this scan alert checks: a whole watchlist, or symbols added one by one.")
                FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    markets.watchlists.lists.forEach { list ->
                        FilterChip("List: ${list.name}", a.symbols.isNotEmpty() && a.symbols == list.symbols, onClick = { a = a.copy(symbols = list.symbols) }, tip = "Checks the ${list.symbols.size} symbols of ${list.name}.")
                    }
                    FilterChip("Add a symbol", false, tip = "Search for one more symbol to check.", onClick = {
                        markets.openSearch(SearchTarget.Pick("Add to the scan") { info -> a = a.copy(symbols = (a.symbols + info.symbol).distinct()) })
                    })
                }
                Text(
                    if (a.symbols.isEmpty()) "No symbols yet" else a.symbols.joinToString(", "),
                    Modifier.padding(horizontal = 16.dp, vertical = 6.dp), color = colors.muted, style = type.secondary, maxLines = 3,
                )
            } else {
                SubHeader("Symbol", tip = "The symbol to watch. Tap the field to search.")
                OutlinedButton(
                    onClick = { markets.openSearch(SearchTarget.Pick("Alert on symbol") { info -> a = a.copy(symbol = info.symbol) }) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                ) { Text(a.symbol.ifBlank { "Pick a symbol" }, Modifier.weight(1f)); Icon(TbIcons.Search, null, Modifier.size(18.dp)) }
            }
            SubHeader("When", tip = "What triggers the alert.")
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip("Price", a.kind == AlertKind.Price, onClick = { a = a.copy(kind = AlertKind.Price) }, tip = "Fires when the price crosses a level you set.")
                FilterChip("Indicator", a.kind == AlertKind.Indicator, tip = "Fires on an indicator: a value above or below a level, or one of its signals such as a cross.", onClick = {
                    a = a.copy(kind = AlertKind.Indicator, indicatorId = a.indicatorId.ifBlank { "rsi" })
                })
                FilterChip("Scan", a.kind == AlertKind.Scan, tip = "Checks an indicator condition on many symbols and reports the ones that newly meet it.", onClick = {
                    val first = markets.watchlists.lists.firstOrNull()?.symbols.orEmpty()
                    a = a.copy(kind = AlertKind.Scan, indicatorId = a.indicatorId.ifBlank { "rsi" }, symbols = a.symbols.ifEmpty { first })
                })
            }
            when (a.kind) {
                AlertKind.Price -> {
                    FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PriceOp.entries.forEach { op -> FilterChip(op.words, a.op == op, onClick = { a = a.copy(op = op) }, tip = "Fires when the price ${op.words} the level.") }
                    }
                    OutlinedTextField(
                        priceText, { priceText = it.take(20) }, label = { Text("Price") }, singleLine = true,
                        isError = num(priceText) == null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    )
                }
                AlertKind.Indicator, AlertKind.Scan -> IndicatorCondition(a, onChange = { a = it }, lowText, { lowText = it }, highText, { highText = it })
            }
            if (a.kind == AlertKind.Scan) {
                Text(
                    "Each run reports the symbols that newly meet the condition; the ones still meeting it from the last run stay quiet.",
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.muted, style = type.secondary,
                )
            }
            SubHeader("Candles and checks", tip = "The candle size the condition is computed on, and how often it is checked.")
            FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Timeframe.entries.forEach { tf -> FilterChip(tf.label, a.timeframe == tf, onClick = { a = a.copy(timeframe = tf) }, tip = tf.tip) }
            }
            FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1, 5, 15, 60).forEach { m ->
                    FilterChip(
                        if (m == 60) "hourly" else "every $m min", a.every == m, onClick = { a = a.copy(every = m) },
                        tip = "Checks ${if (m == 60) "every hour" else "every $m minutes"} while the app is open; in the background about every 15 minutes.",
                    )
                }
                FilterChip("at each close", a.every == null, onClick = { a = a.copy(every = null) }, tip = "Checks once per candle, after it closes.")
            }
            if (a.kind != AlertKind.Scan) Row(
                Modifier.fillMaxWidth().selectable(selected = a.repeat, role = Role.Switch, onClick = { a = a.copy(repeat = !a.repeat) })
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Repeat", color = colors.text, style = type.title)
                    Text("Fire again after the condition was false. Off: fire once, then switch off.", color = colors.muted, style = type.secondary)
                }
                Switch(checked = a.repeat, onCheckedChange = null)
            }
            Text(
                "While the app is closed Android checks about every 15 minutes, so a 1-minute alert may arrive later.",
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                color = colors.muted,
                style = type.label,
            )
            bad?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.warn, style = type.secondary) }
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!isNew) Tip("Deletes this alert.") { TextButton(onClick = { state.delete(initial, delivery) }) { Text("Delete", color = colors.down) } }
                Spacer(Modifier.weight(1f))
                Button(
                    onClick = {
                        delivery.requestPermission { }
                        state.save(current.copy(enabled = true, armed = true), delivery)
                    },
                    enabled = bad == null,
                ) { Text(if (isNew) "Create alert" else "Save") }
            }
        }
    }
}

@Composable
private fun IndicatorCondition(
    a: Alert,
    onChange: (Alert) -> Unit,
    lowText: String,
    onLow: (String) -> Unit,
    highText: String,
    onHigh: (String) -> Unit,
) {
    val ind = Indicators.find(a.indicatorId) ?: return
    var menu by remember { mutableStateOf(false) }
    Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        OutlinedButton(onClick = { menu = true }, modifier = Modifier.fillMaxWidth()) {
            Text(ind.displayName, Modifier.weight(1f))
            Icon(TbIcons.ChevronDown, null, Modifier.size(18.dp))
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            alertIndicators.forEach { i ->
                DropdownMenuItem(text = { Text(i.displayName) }, onClick = {
                    onChange(a.copy(indicatorId = i.id, params = emptyMap(), signal = null, filter = null))
                    menu = false
                })
            }
        }
    }
    val outputs = ind.plotOutputs
    val filter = a.filter ?: ScanFilter(0, 0, outputs.first(), FilterOp.Outside, 30.0, 70.0)
    FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip("Value", a.signal == null, onClick = { onChange(a.copy(signal = null, filter = filter)) }, tip = "Fires when the indicator's value is above, below, between or outside the numbers you set.")
        ind.alerts.forEach { (name, description) ->
            FilterChip(description.take(40), a.signal == name, onClick = { onChange(a.copy(signal = name, filter = null)) }, tip = "Fires when this happens: $description.")
        }
    }
    if (a.signal == null) {
        FlowRow(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (outputs.size > 1) outputs.forEach { o -> FilterChip(o, filter.output == o, onClick = { onChange(a.copy(filter = filter.copy(output = o))) }, tip = "Compare the indicator's $o line.") }
            FilterOp.entries.forEach { op -> FilterChip(op.label, filter.op == op, onClick = { onChange(a.copy(filter = filter.copy(op = op))) }, tip = op.tip) }
        }
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                lowText, { onLow(it.take(14)) }, label = { Text(if (filter.op.twoBounds) "Low" else "Value") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f),
            )
            if (filter.op.twoBounds) {
                OutlinedTextField(
                    highText, { onHigh(it.take(14)) }, label = { Text("High") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f),
                )
            }
        }
    }
    Spacer(Modifier.width(1.dp))
}
