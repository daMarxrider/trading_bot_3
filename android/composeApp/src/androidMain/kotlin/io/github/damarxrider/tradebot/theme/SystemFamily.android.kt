// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot.theme

import android.graphics.Typeface
import androidx.compose.ui.text.font.FontFamily

/** Android's own families (fonts.xml): "sans-serif-condensed" is Roboto Condensed, "serif-monospace" Cutive Mono.
 * A name the system lacks gives its default face, as the desktop's font stacks fall back. */
actual fun systemFamily(name: String): FontFamily? = FontFamily(Typeface.create(name, Typeface.NORMAL))
