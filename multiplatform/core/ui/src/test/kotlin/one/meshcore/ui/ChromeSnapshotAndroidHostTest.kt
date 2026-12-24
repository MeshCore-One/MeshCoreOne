@file:OptIn(ExperimentalMaterial3Api::class)

package one.meshcore.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import one.meshcore.connection.RadioConnectionState
import one.meshcore.navigation.SendAdvertShortcutOutcome
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h500dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChromeSnapshotAndroidHostTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun appRootTopBarLight() {
        composeRule.setContent {
            SnapshotTheme(dark = false) {
                Box(Modifier.fillMaxWidth()) {
                    AppRootTopBar(
                        title = "Chats",
                        windowInsets = WindowInsets(0),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage(
            filePath = "src/test/screenshots/app_root_top_bar_light.png",
            roborazziOptions = SNAPSHOT_OPTIONS,
        )
    }

    @Test
    fun appRootTopBarDark() {
        composeRule.setContent {
            SnapshotTheme(dark = true) {
                Box(Modifier.fillMaxWidth()) {
                    AppRootTopBar(
                        title = "Chats",
                        windowInsets = WindowInsets(0),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage(
            filePath = "src/test/screenshots/app_root_top_bar_dark.png",
            roborazziOptions = SNAPSHOT_OPTIONS,
        )
    }

    @Test
    fun appNestedTopBarLight() {
        composeRule.setContent {
            SnapshotTheme(dark = false) {
                Box(Modifier.fillMaxWidth()) {
                    AppNestedTopBar(
                        title = "Repeater Alpha",
                        subtitle = "Direct",
                        onBack = {},
                        windowInsets = WindowInsets(0),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage(
            filePath = "src/test/screenshots/app_nested_top_bar_light.png",
            roborazziOptions = SNAPSHOT_OPTIONS,
        )
    }

    @Test
    fun appNestedTopBarDark() {
        composeRule.setContent {
            SnapshotTheme(dark = true) {
                Box(Modifier.fillMaxWidth()) {
                    AppNestedTopBar(
                        title = "Repeater Alpha",
                        subtitle = "Direct",
                        onBack = {},
                        windowInsets = WindowInsets(0),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage(
            filePath = "src/test/screenshots/app_nested_top_bar_dark.png",
            roborazziOptions = SNAPSHOT_OPTIONS,
        )
    }

    @Test
    fun mcModalBottomSheetContentLight() {
        composeRule.setContent {
            SnapshotTheme(dark = false) {
                McModalBottomSheet(
                    onDismiss = {},
                    sheetState = rememberBottomSheetState(
                        initialValue = SheetValue.Expanded,
                        enabledValues = modalSheetExpandedValues,
                    ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = "Quick Messages",
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            text = "Confirm receipt and ETA.",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNode(isDialog()).captureRoboImage(
            filePath = "src/test/screenshots/mc_modal_bottom_sheet_light.png",
            roborazziOptions = SNAPSHOT_OPTIONS,
        )
    }

    @Composable
    private fun SnapshotTheme(dark: Boolean, content: @Composable () -> Unit) {
        val chrome = ShellConnectionChromeState(
            visible = true,
            connectionState = RadioConnectionState.Ready("test"),
            battery = null,
            batteryOcvArray = emptyList(),
            nodeName = "MC1-Node",
            clientRepeat = false,
            onConnect = {},
            onDisconnect = {},
            onChangeDevice = {},
            onSendAdvert = { SendAdvertShortcutOutcome.Sent },
            onAdvancedSettings = {},
        )
        MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
            CompositionLocalProvider(LocalShellConnectionChrome provides chrome) {
                Surface(content = content)
            }
        }
    }

    private companion object {
        val SNAPSHOT_OPTIONS = RoborazziOptions(
            compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.01f),
        )
    }
}
