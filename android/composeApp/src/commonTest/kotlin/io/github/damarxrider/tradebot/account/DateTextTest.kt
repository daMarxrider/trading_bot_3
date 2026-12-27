// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.account

import kotlin.test.Test
import kotlin.test.assertTrue

class DateTextTest {
    /** The chart's readout said "20702" for 6 September 2026. */
    @Test
    fun aDayIsWrittenAsItsDate() {
        val text = dateText(20702)
        assertTrue("2026" in text && "20702" !in text, text)
    }
}
