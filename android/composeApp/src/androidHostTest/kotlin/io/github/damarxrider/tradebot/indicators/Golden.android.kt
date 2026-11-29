// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import java.io.File

// Host tests run with the module directory (composeApp/) as the working directory.
actual fun readTestResource(path: String): String {
    val file = File("src/commonTest/resources/$path")
    check(file.isFile) { "test resource not found at ${file.absolutePath}; run the matching script in android/tools/" }
    return file.readText(Charsets.UTF_8)
}
