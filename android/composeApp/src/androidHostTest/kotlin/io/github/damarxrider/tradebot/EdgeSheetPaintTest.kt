// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.damarxrider.tradebot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.github.damarxrider.tradebot.theme.ExtraColors
import io.github.damarxrider.tradebot.theme.GazetteColors
import io.github.damarxrider.tradebot.theme.LocalTradebotColors
import io.github.damarxrider.tradebot.theme.NeonColors
import io.github.damarxrider.tradebot.theme.PhosphorColors
import io.github.damarxrider.tradebot.theme.TradebotColors
import io.github.damarxrider.tradebot.ui.ModalBottomSheet
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import kotlin.test.assertEquals

/**
 * A distressed theme's bottom sheet is painted where Material puts the sheet. Material offsets the sheet inside the
 * modifier it is given, so paint on that modifier alone stays at the top of the screen, away from the content.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-mdpi")
class EdgeSheetPaintTest {
    @Test fun extraEdition() = paintedBehindTheSheet(ExtraColors)

    @Test fun letterpressGazette() = paintedBehindTheSheet(GazetteColors)

    @Test fun greenPhosphor() = paintedBehindTheSheet(PhosphorColors)

    @Test fun neonCyberdeck() = paintedBehindTheSheet(NeonColors)

    @OptIn(ExperimentalMaterial3Api::class)
    private fun paintedBehindTheSheet(colors: TradebotColors) {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            CompositionLocalProvider(LocalTradebotColors provides colors) {
                ModalBottomSheet(
                    onDismissRequest = {},
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                    scrimColor = Color.Transparent, // so only the sheet itself leaves paint
                ) { Spacer(Modifier.fillMaxWidth().height(200.dp)) }
            }
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2)) // the sheet slides in

        val view = ShadowDialog.getLatestDialog().window!!.decorView
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(image))
        fun alpha(y: Int) = image.getPixel(view.width / 2, y) ushr 24
        assertEquals(0, alpha(view.height / 4), "nothing is painted above the sheet")
        assertEquals(255, alpha(view.height - 100), "the sheet's paper is behind its content")
    }
}
