// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.update

import io.github.damarxrider.tradebot.ui.rememberAppScope
import io.github.damarxrider.tradebot.ui.DialogTitle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import kotlinx.coroutines.launch

/** Where the update flow is: offering, explaining the permission, downloading, or a problem to show. */
private sealed interface Step {
    data object Offer : Step
    data object Permission : Step
    data object Downloading : Step
    data class Failed(val message: String) : Step
}

/**
 * The update offer (#268): the version and its notes with Update / Later; then, if tradebot may not install apps yet,
 * why it needs that and the system screen for it; then the download, after which the system installer asks the user.
 */
@Composable
fun UpdateDialogs(state: UpdateState, installer: UpdateInstaller?, current: String) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val scope = rememberAppScope()
    var step by remember { mutableStateOf<Step>(Step.Offer) }
    var progress by remember { mutableFloatStateOf(0f) }

    state.notice?.let { notice ->
        AlertDialog(
            onDismissRequest = { state.notice = null },
            title = { DialogTitle("Update checks are off") },
            text = { Text(notice) },
            confirmButton = { TextButton(onClick = { state.notice = null }) { Text("OK") } },
        )
    }
    val release = state.offer ?: return
    if (installer == null) return

    fun download() {
        step = Step.Downloading
        progress = 0f
        scope.launch {
            val problem = installer.install(release) { progress = it }
            if (problem == null) state.offer = null else step = Step.Failed(problem)
        }
    }

    fun close() {
        state.offer = null
        step = Step.Offer
    }

    when (val s = step) {
        Step.Offer -> AlertDialog(
            onDismissRequest = ::close,
            title = { DialogTitle("tradebot ${release.version} is out") },
            text = {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    Text("You have $current. What's new:", color = colors.muted, style = type.secondary)
                    Text(release.notes.ifBlank { "No notes for this release." }, Modifier.padding(top = 8.dp), color = colors.text, style = type.body)
                }
            },
            confirmButton = {
                TextButton(onClick = { if (installer.canInstall()) download() else step = Step.Permission }) { Text("Update") }
            },
            dismissButton = { TextButton(onClick = ::close) { Text("Later") } },
        )
        Step.Permission -> AlertDialog(
            onDismissRequest = { state.permissionDenied(); step = Step.Offer },
            title = { DialogTitle("Allow tradebot to install the update") },
            text = {
                Text(
                    "Android installs apps from outside the Play Store only for apps you allow. Open the setting, allow " +
                        "tradebot, then come back; Android still asks you before it installs anything.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    installer.requestPermission { granted ->
                        if (granted) download() else { state.permissionDenied(); step = Step.Offer }
                    }
                }) { Text("Open setting") }
            },
            dismissButton = { TextButton(onClick = { state.permissionDenied(); step = Step.Offer }) { Text("Not now") } },
        )
        Step.Downloading -> AlertDialog(
            onDismissRequest = {},
            title = { DialogTitle("Downloading ${release.version}") },
            text = {
                Column {
                    LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth())
                    Text("Then Android asks you to confirm the install.", Modifier.padding(top = 12.dp), color = colors.muted, style = type.secondary)
                }
            },
            confirmButton = {},
        )
        is Step.Failed -> AlertDialog(
            onDismissRequest = ::close,
            title = { DialogTitle("The update wasn't installed") },
            text = { Text(s.message) },
            confirmButton = { TextButton(onClick = ::download) { Text("Try again") } },
            dismissButton = { TextButton(onClick = ::close) { Text("Later") } },
        )
    }
}
