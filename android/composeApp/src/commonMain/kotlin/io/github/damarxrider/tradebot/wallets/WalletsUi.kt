// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.wallets

import io.github.damarxrider.tradebot.ui.rememberAppScope
import io.github.damarxrider.tradebot.ui.BackgroundLoad
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.account.money
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.caps
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.FilterChip
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.SymbolAvatar
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton
import io.github.damarxrider.tradebot.ui.formatAmount
import kotlinx.coroutines.launch

/*
 * The Wallets tab of the Portfolio (desktop `gui/wallets.py`, mockups/wallets.html phone note): watch-only wallets,
 * their balances in the portfolio currency (#347), "Show hidden tokens", the optional decoys and the explorer keys. One column; adding a wallet
 * and the settings are bottom sheets, the decoy switches list rows with a stepper.
 */

private val NAMES = mapOf("BTC" to "Bitcoin", "ETH" to "Ether", "BNB" to "BNB", "POL" to "Polygon", "SOL" to "Solana", "TRX" to "Tron", "ADA" to "Cardano")

/** What the decoys are and are not: the same words as the desktop. */
const val DECOY_COPY = "With this on, every query for your wallet goes out together with the same query for the decoy wallets of that chain, " +
    "in random order. That is plausible deniability among N+1 wallets, not anonymity: the explorer still sees your IP address and the " +
    "timing. The decoys are chosen once and only ever added to."

fun shortAddress(a: String) = if (a.length <= 14) a else a.take(6) + "…" + a.takeLast(4)

@Composable
fun WalletsView(state: WalletsState, modifier: Modifier = Modifier, currency: String = "EUR", perEuro: Double? = 1.0) {
    // the wallets price in euros; shown in the portfolio currency, or in euros (and named so) without a rate
    val (shownIn, k) = if (perEuro == null) "EUR" to 1.0 else currency to perEuro
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val scope = rememberAppScope()
    var adding by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var hidden by remember { mutableStateOf(state.showHidden) }
    var status by remember { mutableStateOf<String?>(null) }
    BackgroundLoad("wallets", state) { state.refreshIfNeeded() }
    Column(modifier.verticalScroll(rememberScrollState())) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 12.dp), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                val n = state.store.wallets().size
                Text("Total ($shownIn) · $n wallet${if (n == 1) "" else "s"}", color = colors.muted, style = type.label)
                Text(if (state.loaded) money(state.total * k) else "–", color = colors.text, style = type.appBarTitle.copy(fontFamily = type.sans, fontWeight = FontWeight.SemiBold))
            }
            if (state.loading) CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 2.dp)
            else TipIconButton(TbIcons.Refresh, "Refresh", "Reads the balances of every watched wallet again and updates the prices.", { scope.launch { state.refresh() } })
        }
        Tip("Tokens that are on no vetted list or have no market price are hidden: most of them are airdrop spam.", title = "Show hidden tokens") {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { hidden = !hidden; state.showHidden = hidden; scope.launch { state.refresh() } }.padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Show hidden tokens", Modifier.weight(1f), color = colors.text, style = type.body)
                Switch(checked = hidden, onCheckedChange = { hidden = it; state.showHidden = it; scope.launch { state.refresh() } })
            }
        }
        if (state.positions.isEmpty() && !state.loading) {
            Text(
                if (state.store.wallets().isEmpty()) "No wallets watched. Add a public address to see its balance in the portfolio. Nothing here can move your funds."
                else "Nothing to show yet: the wallets hold no listed assets, or the explorers did not answer.",
                Modifier.padding(16.dp), color = colors.muted, style = type.secondary,
            )
        }
        state.positions.forEach { p ->
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                SymbolAvatar(p.symbol)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(p.symbol, color = if (p.listed) colors.text else colors.muted, style = type.body.copy(fontWeight = FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(NAMES[p.symbol] ?: if (p.listed) "token" else "not on a vetted list", color = colors.muted, style = type.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${p.label.ifBlank { shortAddress(p.address) }} · ${p.chain.title}", color = colors.muted, style = type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(p.value?.let { money(it * k) } ?: "–", color = if (p.value == null) colors.muted else colors.text, style = type.listPrice)
                    Text(formatAmount(p.amount), color = colors.muted, style = type.secondary, maxLines = 1)
                }
            }
        }
        (state.notes + listOfNotNull(state.message, status)).forEach {
            Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.warn, style = type.label)
        }
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            Tip("The chains that are on, the decoy wallets per chain and the optional explorer keys.") {
                OutlinedButton(onClick = { settings = true }) { Text("Settings") }
            }
            Tip("Watch a public address: only the address is stored, in the app's own storage. Nothing here can move your funds.") {
                Button(onClick = { adding = true }) { Text("Add wallet") }
            }
        }
        WatchedList(state)
        Text(
            "Balances come from public block explorers, tokens through vetted lists fetched when needed. The history joins the Performance chart as deposits and withdrawals.",
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = colors.muted, style = type.label,
        )
    }
    if (adding) AddWalletSheet(state, onDone = { adding = false })
    if (settings) WalletSettingsSheet(state, onDone = { msg -> settings = false; status = msg })
}

@Composable
private fun WatchedList(state: WalletsState) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val wallets = state.store.wallets()
    if (wallets.isEmpty()) return
    // read again when wallets come and go
    state.revision
    SubHeader("Watched wallets", tip = "The addresses this app watches. Removing one keeps its decoys: the explorers have seen them, and a changed set would single you out.")
    wallets.forEach { w ->
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(w.label.ifBlank { shortAddress(w.address) }, color = colors.text, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (w.label.isBlank()) w.chain.title else "${w.chain.title} · ${shortAddress(w.address)}", color = colors.muted, style = type.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TipIconButton(TbIcons.Trash, "Remove ${w.label.ifBlank { shortAddress(w.address) }}", "Stops watching this address. Its decoys are kept.", {
                state.remove(WalletPosition(w.chain, w.address, w.label, "", 0.0, null))
            }, tint = colors.down)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AddWalletSheet(state: WalletsState, onDone: () -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val scope = rememberCoroutineScope()
    val store = state.store
    val evm = Chain.entries.filter { it.isEvm && store.enabled(it) }
    val choices = buildList {
        add(Chain.BTC.title to Chain.BTC.value)
        if (evm.isNotEmpty()) add("Ethereum and other EVM chains" to WalletsState.EVM_ENTRY)
        Chain.entries.filter { !it.isEvm && it != Chain.BTC && store.enabled(it) }.forEach { add(it.title to it.value) }
    }
    var choice by remember { mutableStateOf(choices.first().second) }
    var address by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val chains = if (choice == WalletsState.EVM_ENTRY) evm else listOf(Chain.of(choice))
    val decoys = chains.filter { store.decoyOn(it) }.sumOf { store.decoyCount(it) }
    ModalBottomSheet(onDismissRequest = { if (!busy) onDone() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().padding(bottom = 16.dp)) {
            Text(colors.caps("Add wallet"), Modifier.padding(horizontal = 16.dp), color = colors.titleInk, style = type.appBarTitle)
            SubHeader("Chain", tip = "One 0x address is watched on every enabled EVM chain: " + evm.joinToString { it.title } + ".")
            FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                choices.forEach { (title, id) -> FilterChip(title, choice == id, onClick = { choice = id }, tip = if (id == WalletsState.EVM_ENTRY) "One 0x address, watched on: " + evm.joinToString { it.title } else null) }
            }
            OutlinedTextField(
                address, { address = it.take(120) }, label = { Text("Address") }, singleLine = true, enabled = !busy,
                supportingText = { Text("A public address, never a key or seed phrase.") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
            OutlinedTextField(
                label, { label = it.take(40) }, label = { Text("Name") }, singleLine = true, enabled = !busy,
                supportingText = { Text("Optional, e.g. Cold storage") },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            )
            Text(
                "Watch-only: only the address is stored, in the app's own storage. Single addresses; xpub is not supported yet.",
                Modifier.padding(16.dp), color = colors.muted, style = type.label,
            )
            if (decoys > 0) Text("Decoys are on: $decoys more decoy wallets are picked first, which can take a minute.", Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.label)
            state.message?.let { Text(it, Modifier.padding(16.dp), color = colors.warn, style = type.label) }
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                if (busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                TextButton(onClick = onDone, enabled = !busy) { Text("Cancel") }
                Button(enabled = !busy && address.isNotBlank(), onClick = {
                    busy = true
                    scope.launch {
                        state.add(choice, address, label.trim())
                        busy = false
                        if (state.message == null) onDone()
                    }
                }) { Text("Add") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WalletSettingsSheet(state: WalletsState, onDone: (String?) -> Unit) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val scope = rememberCoroutineScope()
    val store = state.store
    val enabled = remember { mutableStateMapOf<Chain, Boolean>().apply { Chain.entries.filter { it.optional }.forEach { put(it, store.enabled(it)) } } }
    val decoyOn = remember { mutableStateMapOf<Chain, Boolean>().apply { Chain.entries.forEach { put(it, store.decoyOn(it)) } } }
    val decoyN = remember { mutableStateMapOf<Chain, Int>().apply { Chain.entries.forEach { put(it, store.decoyCount(it)) } } }
    val keys = remember { mutableStateMapOf<String, String>().apply { KEY_NAMES.forEach { put(it, store.key(it)) } } }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    ModalBottomSheet(onDismissRequest = { if (!busy) onDone(null) }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().padding(bottom = 16.dp)) {
            Text(colors.caps("Wallet settings"), Modifier.padding(horizontal = 16.dp), color = colors.titleInk, style = type.appBarTitle)
            SubHeader("Chains that are off until you switch them on", tip = "Each is read from public explorers when on; some have no keyless history (see the notes under the Wallets list).")
            Chain.entries.filter { it.optional }.forEach { c ->
                SwitchLine(c.title, enabled.getValue(c), "Watch your 0x address on ${c.title} too.") { enabled[c] = it }
            }
            SubHeader("Hide among decoy wallets, per chain", tip = DECOY_COPY)
            Text(DECOY_COPY, Modifier.padding(horizontal = 16.dp), color = colors.muted, style = type.label)
            Chain.entries.filter { store.enabled(it) || enabled[it] == true }.forEach { c ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tip("Every query for your ${c.title} wallets goes out with queries for this many decoys per wallet.", Modifier.weight(1f), c.title) {
                        Text(c.title, color = colors.text, style = type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Stepper(decoyN.getValue(c), enabled = decoyOn.getValue(c)) { decoyN[c] = it }
                    Switch(checked = decoyOn.getValue(c), onCheckedChange = { decoyOn[c] = it }, modifier = Modifier.padding(start = 8.dp))
                }
            }
            Text(
                "Tron without a key is throttled to TronGrid's keyless limit: a refresh with ${decoyN.getValue(Chain.TRX)} decoys per wallet takes minutes. " +
                    "Add a key to speed it up, or leave Tron's decoys off.",
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = colors.muted, style = type.label,
            )
            SubHeader("Explorer keys, all optional", tip = "Kept encrypted on this phone like the broker keys, and sent only to their own explorer.")
            KEY_NAMES.forEach { name ->
                OutlinedTextField(
                    keys.getValue(name), { keys[name] = it.take(200) }, label = { Text(name.replaceFirstChar { it.uppercase() } + " key") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), enabled = !busy,
                    supportingText = { Text(KEY_HELP.getValue(name)) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            error?.let { Text(it, Modifier.padding(16.dp), color = colors.warn, style = type.label) }
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                if (busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                TextButton(onClick = { onDone(null) }, enabled = !busy) { Text("Cancel") }
                Button(enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        try {
                            KEY_NAMES.forEach { store.setKey(it, keys.getValue(it)) }
                            for ((c, on) in enabled) if (on != store.enabled(c)) if (on) state.service.enableChain(c) else store.setEnabled(c, false)
                            Chain.entries.forEach { store.setDecoys(it, decoyOn.getValue(it), decoyN.getValue(it)) }
                            val added = state.ensureDecoys()
                            state.message?.let { error = it; busy = false; return@launch }
                            onDone(if (added > 0) "$added decoy wallets added" else null)
                        } catch (e: WalletException) {
                            error = e.message
                            busy = false
                        }
                    }
                }) { Text("Save") }
            }
        }
    }
}

@Composable
private fun SwitchLine(title: String, checked: Boolean, tip: String, onChange: (Boolean) -> Unit) {
    val colors = LocalTradebotColors.current
    Tip(tip, title = title) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { onChange(!checked) }.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), color = colors.text, style = LocalTradebotType.current.body)
            Switch(checked = checked, onCheckedChange = onChange)
        }
    }
}

/** The decoy count, 5 to 100: minus, the number, plus. */
@Composable
private fun Stepper(value: Int, enabled: Boolean, onChange: (Int) -> Unit) {
    val colors = LocalTradebotColors.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { onChange(clampCount(value - 1)) }, enabled = enabled && value > DECOY_MIN, modifier = Modifier.widthIn(min = 48.dp)) { Text("−") }
        Text(value.toString(), color = if (enabled) colors.text else colors.muted, style = LocalTradebotType.current.figure, modifier = Modifier.widthIn(min = 28.dp))
        TextButton(onClick = { onChange(clampCount(value + 1)) }, enabled = enabled && value < DECOY_MAX, modifier = Modifier.widthIn(min = 48.dp)) { Text("+") }
    }
}
