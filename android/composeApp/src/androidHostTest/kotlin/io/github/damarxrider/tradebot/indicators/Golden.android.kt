// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.indicators

import java.io.File

// Host tests run with the module directory (composeApp/) as the working directory.
actual fun readGoldenJson(): String {
    val file = File("src/commonTest/resources/indicators/golden.json")
    check(file.isFile) { "golden values not found at ${file.absolutePath}; run android/tools/indicator_goldens.py" }
    return file.readText(Charsets.UTF_8)
}
