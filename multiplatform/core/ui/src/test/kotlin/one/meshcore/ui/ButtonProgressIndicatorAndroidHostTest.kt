@file:OptIn(ExperimentalTestApi::class)

package one.meshcore.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h400dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ButtonProgressIndicatorAndroidHostTest {
    @Test
    fun disabledFilledButtonSpinnerUsesDisabledContentColorInLightTheme() = runComposeUiTest {
        mainClock.autoAdvance = false
        setContent {
            LightTestSurface {
                Button(
                    onClick = {},
                    enabled = false,
                    modifier = Modifier.testTag(BUTTON_TAG),
                ) {
                    FilledButtonProgress()
                }
            }
        }
        assertDisabledSpinnerContrast()
    }

    @Test
    fun disabledTonalButtonSpinnerUsesDisabledContentColorInLightTheme() = runComposeUiTest {
        mainClock.autoAdvance = false
        setContent {
            LightTestSurface {
                FilledTonalButton(
                    onClick = {},
                    enabled = false,
                    modifier = Modifier.testTag(BUTTON_TAG),
                ) {
                    ButtonProgressIndicator()
                }
            }
        }
        assertDisabledSpinnerContrast()
    }

    @Test
    fun disabledOutlinedButtonSpinnerUsesDisabledContentColorInLightTheme() = runComposeUiTest {
        mainClock.autoAdvance = false
        setContent {
            LightTestSurface {
                OutlinedButton(
                    onClick = {},
                    enabled = false,
                    modifier = Modifier.testTag(BUTTON_TAG),
                ) {
                    ButtonProgressIndicator()
                }
            }
        }
        assertDisabledSpinnerContrast()
    }

    private fun ComposeUiTest.assertDisabledSpinnerContrast() {
        mainClock.advanceTimeBy(SPINNER_ANIMATION_ADVANCE_MS)
        val pixels = onNodeWithTag(BUTTON_TAG).captureToImage().toPixelMap()
        var darkInkPixels = 0
        var primaryTintPixels = 0
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                val pixel = pixels[x, y]
                if (pixel.alpha > 0.9f && pixel.luminance() < MAX_DARK_INK_LUMINANCE) {
                    darkInkPixels += 1
                }
                if (abs(pixel.blue - pixel.red) > MAX_NEUTRAL_CHANNEL_DELTA) {
                    primaryTintPixels += 1
                }
            }
        }
        assertTrue(
            darkInkPixels >= MIN_SPINNER_PIXELS,
            "Expected visible disabled-content arc pixels (< $MAX_DARK_INK_LUMINANCE luminance), found $darkInkPixels",
        )
        assertTrue(
            primaryTintPixels == 0,
            "Expected neutral disabled content color rather than MaterialTheme primary/error tint ($primaryTintPixels px)",
        )
    }
}

@Composable
private fun LightTestSurface(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = Color(0xFF0055FF),
            onPrimary = Color.White,
            secondaryContainer = Color(0xFFD6E4FF),
            onSecondaryContainer = Color.Black,
            error = Color(0xFFB3261E),
            surface = Color.White,
            onSurface = Color.Black,
        ),
    ) {
        Box(
            modifier = Modifier
                .background(Color.White)
                .padding(16.dp),
        ) {
            content()
        }
    }
}

private const val BUTTON_TAG = "disabled-spinner-button"
private const val SPINNER_ANIMATION_ADVANCE_MS = 200L
private const val MAX_DARK_INK_LUMINANCE = 0.72f
private const val MAX_NEUTRAL_CHANNEL_DELTA = 0.08f
private const val MIN_SPINNER_PIXELS = 8
