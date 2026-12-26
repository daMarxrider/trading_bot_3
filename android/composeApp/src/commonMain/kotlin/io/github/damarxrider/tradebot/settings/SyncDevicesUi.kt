// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.settings

import androidx.compose.foundation.layout.Arrangement
import io.github.damarxrider.tradebot.ui.DialogTitle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.AlertDialog
import io.github.damarxrider.tradebot.ui.Button
import androidx.compose.material3.CircularProgressIndicator
import io.github.damarxrider.tradebot.ui.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.TimeStyle
import io.github.damarxrider.tradebot.formatTime
import io.github.damarxrider.tradebot.rememberAuthenticator
import io.github.damarxrider.tradebot.sync.PairedDesktop
import io.github.damarxrider.tradebot.sync.QrScanner
import io.github.damarxrider.tradebot.sync.Record
import io.github.damarxrider.tradebot.sync.SyncDevicesState
import io.github.damarxrider.tradebot.sync.SyncStep
import io.github.damarxrider.tradebot.sync.describe
import io.github.damarxrider.tradebot.sync.differences
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.Tip

/** Settings → Sync Devices (#336): the paired computers, and the dialogs of pairing and syncing. */
@Composable
internal fun SyncDevicesScreen(state: SyncDevicesState) {
    val colors = LocalTradebotColors.current
    var removing by remember { mutableStateOf<PairedDesktop?>(null) }
    Note(
        "Syncs the Journal's trades, your broker files and your setup (watchlists, wallets, alerts, portfolio targets and " +
            "benchmark, chart layouts and drawings, news sources) with tradebot on your computer, compressed and encrypted, " +
            "over your own network only. Keys, passwords and this phone's look stay here. Both devices ask before anything " +
            "is written.",
    )
    if (state.scalableExportMissing) {
        // #345, #407: imported before the phone kept exports, and the export rebuilt from that import doesn't read back the same
        Note(
            "Your Scalable dividends, realised gains and cash history can't be sent to the computer yet. This phone kept no copy " +
                "of the export and can't rebuild it exactly. Import the transactions export once more on the Portfolio page " +
                "(Scalable Capital row), then sync.",
            colors.text,
        )
    }
    state.tradesFilesMissing.forEach { broker ->
        Note(
            "Your $broker trades file can't be sent to the computer yet. This phone kept no copy of it and can't rebuild it " +
                "exactly. Import the trades file once more on the Portfolio page ($broker row), then sync.",
            colors.text,
        )
    }
    SubHeader("Paired computers")
    if (state.paired.isEmpty()) Note("None yet. Open Settings → Sync Devices on the computer, then add it here.")
    state.paired.forEach { d ->
        Row(
            TbIcons.Devices, d.name,
            if (d.synced > 0) "Last synced ${formatTime(d.synced, TimeStyle.DayClock)}" else "Not synced yet",
        ) {
            Tip("Unpairs ${d.name}: it can't sync with this phone until you pair it again.") {
                TextButton(onClick = { removing = d }) { Text("Remove", color = colors.down) }
            }
            Tip("Asks ${d.name} to sync. Settings → Sync Devices has to be open on it.") {
                Button(onClick = { state.sync(d) }) { Text("Sync") }
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.End) {
        OutlinedButton(onClick = { state.search() }) { Text("Add a computer") }
    }
    removing?.let { d ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { DialogTitle("Remove ${d.name}?") },
            text = { Text("This phone forgets it and can't sync with it until you pair it again. Nothing synced is deleted.") },
            confirmButton = { TextButton(onClick = { state.remove(d); removing = null }) { Text("Remove", color = colors.down) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Keep") } },
        )
    }
    SyncDialog(state)
}

@Composable
private fun SyncDialog(state: SyncDevicesState) {
    when (val step = state.step) {
        SyncStep.Idle -> {}
        is SyncStep.Picking -> PickerDialog(state, step)
        SyncStep.Scanning -> ScanDialog(state)
        is SyncStep.Pairing -> WaitDialog(
            state, "Pair with ${step.desktop}",
            if (step.code == null) "Connecting…" else "Check that the computer shows this code, then accept it there.",
            step.code?.let { "${it.take(3)} ${it.drop(3)}" },
        )
        is SyncStep.Waiting -> WaitDialog(state, "Sync with ${step.desktop}", "Accept the sync on the computer. It asks while its Sync Devices settings are open.")
        is SyncStep.Review -> ReviewDialog(state, step)
        is SyncStep.Applying -> WaitDialog(state, "Sync with ${step.desktop}", "Writing on both devices…", cancellable = false)
        is SyncStep.Done -> DoneDialog(state, step)
    }
}

/** The device picker: the search runs at once; the QR code is the way out when it finds nothing. */
@Composable
private fun PickerDialog(state: SyncDevicesState, step: SyncStep.Picking) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    AlertDialog(
        onDismissRequest = { state.cancel() },
        title = { DialogTitle("Pick your computer") },
        text = {
            Column {
                if (step.searching) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text("Searching your network…", color = colors.muted, style = type.body)
                    }
                }
                step.found.forEach { d ->
                    Column(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = false, role = Role.Button) { state.pair(d) }
                            .padding(vertical = 8.dp),
                    ) {
                        Text(d.name, color = colors.text, style = type.title)
                        Text(d.address, color = colors.muted, style = type.secondary)
                    }
                }
                step.error?.let { Text(it, color = colors.muted, style = type.secondary, modifier = Modifier.padding(top = 8.dp)) }
                // the quiet way out, always there, like a "Forgot your password?" link
                TextButton(onClick = { state.scan() }, modifier = Modifier.padding(top = 8.dp)) {
                    Text("Use a QR code instead", color = colors.accent, style = type.secondary, textDecoration = TextDecoration.Underline)
                }
            }
        },
        confirmButton = { if (!step.searching) TextButton(onClick = { state.search() }) { Text("Search again") } },
        dismissButton = { TextButton(onClick = { state.cancel() }) { Text("Cancel") } },
    )
}

@Composable
private fun ScanDialog(state: SyncDevicesState) {
    val colors = LocalTradebotColors.current
    var problem by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { state.cancel() },
        title = { DialogTitle("Scan the computer's code") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("On the computer: Settings → Sync Devices → Use a QR code instead.", color = colors.muted)
                val p = problem
                if (p != null) {
                    Text(p, color = colors.down)
                } else {
                    Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                        QrScanner(onCode = { state.scanned(it) }, onUnavailable = { problem = it }, modifier = Modifier.fillMaxWidth().aspectRatio(1f))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { state.cancel() }) { Text("Cancel") } },
    )
}

@Composable
private fun WaitDialog(state: SyncDevicesState, title: String, text: String, code: String? = null, cancellable: Boolean = true) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    AlertDialog(
        onDismissRequest = { if (cancellable) state.cancel() },
        title = { DialogTitle(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (code != null) Text(code, color = colors.text, style = type.title.copy(fontWeight = FontWeight.SemiBold, fontSize = type.title.fontSize * 2))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(text, color = colors.muted, style = type.body)
                }
            }
        },
        confirmButton = {},
        dismissButton = { if (cancellable) TextButton(onClick = { state.cancel() }) { Text("Cancel") } },
    )
}

/** What the sync does, with a choice per conflict; Sync asks for the device unlock first. */
@Composable
private fun ReviewDialog(state: SyncDevicesState, step: SyncStep.Review) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val auth = rememberAuthenticator()
    var problem by remember { mutableStateOf<String?>(null) }
    val p = step.preview
    AlertDialog(
        onDismissRequest = { state.cancel() },
        title = { DialogTitle("Sync with ${step.desktop.name}") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Changes("This phone gets", p.take)
                Changes("${step.desktop.name} gets", p.give)
                if (p.conflicts.isNotEmpty()) {
                    Text("Different on each side: keep which?", color = colors.text, style = type.title)
                    p.conflicts.forEach { (key, versions) ->
                        val (phone, desktop) = versions
                        Text(describe(phone.takeIf { it.data != null } ?: desktop), color = colors.text, style = type.body)
                        differences(phone, desktop).forEach { Text(it, color = colors.muted, style = type.secondary) }
                        Choice("This phone's", key !in step.keepDesktop) { state.choose(key, false) }
                        Choice("The computer's", key in step.keepDesktop) { state.choose(key, true) }
                    }
                }
                problem?.let { Text(it, color = colors.down, style = type.secondary) }
            }
        },
        confirmButton = {
            Button(onClick = {
                if (auth.unavailable != null) state.apply() // no screen lock set: nothing to unlock
                else auth.confirm("Sync with ${step.desktop.name}", "Changes the portfolio on this phone") { ok, why ->
                    if (ok) state.apply() else problem = why ?: "Not confirmed."
                }
            }) { Text("Sync") }
        },
        dismissButton = { TextButton(onClick = { state.cancel() }) { Text("Cancel") } },
    )
}

@Composable
private fun Changes(title: String, records: List<Record>) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val n = records.size
    Text("$title: " + if (n == 0) "nothing" else SyncDevicesState.count(n, "change"), color = colors.text, style = type.title)
    records.take(SHOWN).forEach { Text(describe(it), color = colors.muted, style = type.secondary) }
    if (n > SHOWN) Text("and ${n - SHOWN} more", color = colors.muted, style = type.secondary)
}

private const val SHOWN = 6

@Composable
private fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, Modifier.padding(start = 8.dp), color = LocalTradebotColors.current.text)
    }
}

@Composable
private fun DoneDialog(state: SyncDevicesState, step: SyncStep.Done) {
    val colors = LocalTradebotColors.current
    AlertDialog(
        onDismissRequest = { state.cancel() },
        title = { DialogTitle(if (step.failed) "Sync didn't work" else "Sync Devices") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(step.message, color = colors.text)
                if (step.errors.isNotEmpty()) {
                    Text("Not written:", color = colors.down)
                    step.errors.forEach { Text(it, color = colors.muted, style = LocalTradebotType.current.secondary) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { state.cancel() }) { Text("OK") } },
    )
}
