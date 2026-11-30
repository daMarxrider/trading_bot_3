// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.shell

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When the window counts as a phone on its side (#287): the chart goes full screen, other pages drop the app bar. */
class LandscapeTest {
    @Test
    fun aPhoneOnItsSideIsCompactAndATabletOrPortraitIsNot() {
        assertTrue(isCompactHeight(914f, 411f), "a phone in landscape")
        assertFalse(isCompactHeight(411f, 914f), "the same phone upright")
        assertFalse(isCompactHeight(1280f, 800f), "a tablet in landscape has the room")
        assertFalse(isCompactHeight(400f, 400f), "a square window isn't on its side")
    }
}
