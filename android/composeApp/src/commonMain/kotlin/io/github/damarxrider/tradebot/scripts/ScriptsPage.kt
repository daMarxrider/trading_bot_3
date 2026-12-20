// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.scripts

import io.github.damarxrider.tradebot.theme.screenBackground
import io.github.damarxrider.tradebot.ui.DialogTitle
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import io.github.damarxrider.tradebot.ui.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import io.github.damarxrider.tradebot.ui.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.damarxrider.tradebot.PlatformBackHandler
import io.github.damarxrider.tradebot.news.rememberShareText
import io.github.damarxrider.tradebot.rememberOpenTextFile
import io.github.damarxrider.tradebot.studies.ScreenBar
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.LocalTradebotType
import io.github.damarxrider.tradebot.ui.SubHeader
import io.github.damarxrider.tradebot.ui.TbIcons
import io.github.damarxrider.tradebot.ui.ScrollWithActions
import io.github.damarxrider.tradebot.ui.Tip
import io.github.damarxrider.tradebot.ui.TipIconButton

/** The Scripts page state: the library and the file open in the editor. */
class ScriptsState(val store: ScriptStore) {
    var revision by mutableIntStateOf(0)
    var editing by mutableStateOf<String?>(null)
    var draft by mutableStateOf<String?>(null)

    fun changed() {
        revision++
    }

    fun newScript() {
        val file = store.freeName("my_indicator")
        draft = ScriptStore.template(file.removeSuffix(".py"))
        editing = file
    }

    fun open(file: String) {
        draft = store.entries.firstOrNull { it.file == file }?.source
        editing = file
    }
}

/** Mockup A: the library with each script's state, on/off, and the error inline. */
@Composable
fun ScriptsPage(state: ScriptsState, modifier: Modifier = Modifier) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    var importMessage by remember { mutableStateOf<String?>(null) }
    val import = rememberOpenTextFile { text ->
        if (text != null) {
            val stem = Regex("""name\s*=\s*["']([a-z_][a-z0-9_]*)["']""").find(text)?.groupValues?.get(1) ?: "imported"
            val r = state.store.save(state.store.freeName(stem), text)
            importMessage = r?.let { if (it.ok) it.message else "Imported, but it doesn't load: ${it.message}" }
            state.changed()
        }
    }
    state.revision.let { _ ->
        Column(modifier) {
            ScrollWithActions(Modifier.weight(1f), content = {
                val entries = state.store.entries
                if (entries.isEmpty()) {
                    Text(
                        "Your own indicators and strategies, written in Python like the desktop's scripts and plugins. The same .py file works in both apps: " +
                            "the phone runs the part of Python that indicators use (ops, numpy, math, loops, the built-in indicators).",
                        Modifier.padding(16.dp), color = colors.muted, style = type.secondary,
                    )
                }
                val (inds, rest) = entries.partition { it.result?.strategies.isNullOrEmpty() }
                listOf("Indicators" to inds, "Strategies" to rest).forEach { (title, list) ->
                    if (list.isEmpty()) return@forEach
                    SubHeader(
                        title,
                        tip = if (title == "Indicators") "Scripts that add indicators. Switched on, they show up in the chart's indicator list."
                        else "Scripts that add strategies. Switched on, they show up in Backtest, Basket and as chart signals.",
                    )
                    list.forEach { e -> ScriptRow(state, e) }
                }
                importMessage?.let { Text(it, Modifier.padding(16.dp), color = colors.text, style = type.secondary) }
                Text("Kept on this phone. Import a .py file from the desktop's plugin folder, or share one back.", Modifier.padding(16.dp), color = colors.muted, style = type.label)
            }) {
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Tip("Pick a .py file, such as one from the desktop's plugin folder. It is copied onto the phone.", Modifier.weight(1f)) {
                    OutlinedButton(onClick = import, modifier = Modifier.fillMaxWidth().height(48.dp)) { Text("Import .py") }
                }
                Tip("Opens the editor with a small example indicator to start from.", Modifier.weight(1f)) {
                    Button(onClick = { state.newScript() }, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                        Icon(TbIcons.Plus, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("New script")
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun ScriptRow(state: ScriptsState, e: ScriptEntry) {
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val r = e.result
    val failed = e.enabled && r != null && !r.ok
    Row(
        Modifier.fillMaxWidth().clickable { state.open(e.file) }.heightIn(min = 64.dp).padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(if (failed) TbIcons.Alert else TbIcons.Code, null, Modifier.size(24.dp), tint = if (failed) colors.down else colors.muted)
        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            Text(e.file, color = colors.text, style = type.body.copy(fontWeight = FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                when {
                    !e.enabled -> "Off"
                    r == null -> "Not loaded"
                    r.ok -> (r.indicators.map { it.id } + r.strategies.map { it.id }).joinToString() + " · loaded"
                    else -> r.message
                },
                color = if (failed) colors.down else colors.muted, style = type.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        Tip(if (e.enabled) "On: the script runs and its indicators or strategies are offered. Off keeps the file but doesn't run it." else "Off: the file is kept but not run. Switch on to load it.") {
            Switch(checked = e.enabled, onCheckedChange = { state.store.setEnabled(e.file, it); state.changed() })
        }
    }
}

private val SYMBOLS = listOf("⇥" to "    ", "(" to "(", ")" to ")", ":" to ":", "=" to "=", "." to ".", "_" to "_", "[" to "[", "]" to "]", "\"" to "\"", "#" to "#", "<" to "<", ">" to ">", "*" to "*", "/" to "/", "+" to "+", "-" to "-", "," to ",")

/** Mockup B: a monospace editor with line numbers and a row of the characters Python needs above the keyboard. */
@Composable
fun ScriptEditor(state: ScriptsState) {
    val file = state.editing ?: return
    val colors = LocalTradebotColors.current
    val type = LocalTradebotType.current
    val share = rememberShareText()
    var value by remember(file) { mutableStateOf(TextFieldValue(state.draft.orEmpty())) }
    var result by remember(file) { mutableStateOf<LoadResult?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    val close = { state.editing = null; state.draft = null }
    PlatformBackHandler(enabled = true) { close() }
    val mono = type.body.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp)
    fun insert(s: String) {
        val t = value.text
        val sel = value.selection
        value = TextFieldValue(t.substring(0, sel.min) + s + t.substring(sel.max), TextRange(sel.min + s.length))
    }
    Box(Modifier.fillMaxSize().screenBackground().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
        Column(Modifier.fillMaxSize()) {
            ScreenBar(file, lead = { TipIconButton(TbIcons.Back, "Back", "Back to the script library.", close) }, actions = {
                TipIconButton(TbIcons.Share, "Share the file", "Sends the script as text to another app, for example to copy it to the desktop.", { share(value.text) })
                if (state.store.entries.any { it.file == file }) TipIconButton(TbIcons.Trash, "Delete", "Deletes the script from the phone. Asks first.", { confirmDelete = true }, tint = colors.muted)
                Tip("Saves the script and loads it at once. Errors show above the code with their line.") {
                    TextButton(onClick = {
                        result = state.store.save(file, value.text)
                        state.changed()
                    }) { Text("Save") }
                }
            })
            result?.let { r ->
                Text(
                    if (r.ok) r.message + ". Find it in the indicator list (or Backtest for a strategy)." else r.message,
                    Modifier.fillMaxWidth().background(if (r.ok) colors.surfaceHi else colors.down.copy(alpha = 0.12f)).padding(horizontal = 16.dp, vertical = 8.dp),
                    color = if (r.ok) colors.text else colors.down, style = type.secondary,
                )
            }
            val lines = value.text.count { it == '\n' } + 1
            val errLine = result?.line
            Row(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                // one text block, so each number sits exactly on its line (separate Texts trim their line height)
                Text(
                    androidx.compose.ui.text.buildAnnotatedString {
                        for (i in 1..lines) {
                            if (i == errLine) withStyle(androidx.compose.ui.text.SpanStyle(color = colors.down)) { append("$i") } else append("$i")
                            if (i < lines) append("\n")
                        }
                    },
                    Modifier.width(if (lines >= 100) 40.dp else 30.dp).padding(top = 8.dp),
                    color = colors.muted, style = mono, textAlign = TextAlign.End,
                )
                Box(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                    BasicTextField(
                        value, { value = it },
                        textStyle = mono.copy(color = colors.text),
                        cursorBrush = SolidColor(colors.accent),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                        modifier = Modifier.widthIn(min = 600.dp).padding(start = 8.dp, top = 8.dp, end = 16.dp, bottom = 16.dp),
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().background(colors.surface).horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SYMBOLS.forEach { (label, text) ->
                    Box(
                        Modifier.widthIn(min = 36.dp).height(40.dp).clip(RoundedCornerShape(6.dp)).background(colors.surfaceTop).clickable { insert(text) },
                        contentAlignment = Alignment.Center,
                    ) { Text(label, Modifier.padding(horizontal = 8.dp), color = colors.text, style = mono.copy(fontSize = 15.sp)) }
                }
            }
        }
    }
    if (confirmDelete) {
        io.github.damarxrider.tradebot.ui.AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { DialogTitle("Delete $file?") },
            text = { Text("Its indicators and strategies disappear from the app. Charts and alerts that use them stop working.") },
            confirmButton = { TextButton(onClick = { state.store.delete(file); state.changed(); confirmDelete = false; close() }) { Text("Delete", color = colors.down) } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}
