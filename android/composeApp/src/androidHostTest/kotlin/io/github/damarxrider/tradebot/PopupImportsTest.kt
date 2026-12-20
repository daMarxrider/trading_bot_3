// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The pages use the app's dialogs, menus, sheets and main buttons (ui/Popups.kt), never material3's directly: those
 * carry the distressed themes' edges (#391), and a material3 one would show a plain rectangle in a torn theme.
 */
class PopupImportsTest {
    @Test
    fun noPageUsesMaterialsPopupsDirectly() {
        val root = File("src/commonMain/kotlin")
        assertTrue(root.isDirectory, "run from the composeApp module: ${File(".").absolutePath}")
        val banned = Regex("""androidx\.compose\.material3\.(AlertDialog|DropdownMenu|ModalBottomSheet|Button|OutlinedButton)\b(?!Defaults|Colors|Elevation)""")
        val offenders = root.walk().filter { it.extension == "kt" && it.name != "Popups.kt" }.flatMap { file ->
            file.readLines(Charsets.UTF_8).withIndex().filter { banned.containsMatchIn(it.value) }
                .map { "${file.relativeTo(root)}:${it.index + 1}: ${it.value.trim()}" }
        }.toList()
        assertTrue(offenders.isEmpty(), "use io.github.damarxrider.tradebot.ui's instead:\n" + offenders.joinToString("\n"))
    }
}
