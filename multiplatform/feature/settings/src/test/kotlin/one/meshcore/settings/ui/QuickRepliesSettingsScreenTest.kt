package one.meshcore.settings.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import one.meshcore.core.resources.R
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.quickreplies.QuickRepliesStore
import one.meshcore.quickreplies.ui.QuickRepliesSettingsContent
import one.meshcore.settings.ChatDisplayPreferencesStore
import one.meshcore.uitesting.TestLifecycleOwner
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h915dp-mdpi")
class QuickRepliesSettingsScreenTest {
    @Test
    fun chatSettingsRowOpensQuickRepliesAndSettingsContentMutatesFormat() = runComposeUiTest {
        val context = RuntimeEnvironment.getApplication()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val prefs = InMemoryPreferencesStore()
            val chatStore = ChatDisplayPreferencesStore(prefs, scope)
            val quickStore = QuickRepliesStore(prefs, scope)
            var opened by mutableStateOf(false)

            setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides TestLifecycleOwner()) {
                    MaterialTheme {
                        if (!opened) {
                            ChatSettingsScreen(
                                store = chatStore,
                                onOpenQuickReplies = { opened = true },
                            )
                        } else {
                            QuickRepliesSettingsContent(store = quickStore)
                        }
                    }
                }
            }

            onNodeWithText(context.getString(R.string.settings_quick_replies_title)).performClick()
            waitForIdle()
            assertTrue(opened)

            onNodeWithText(context.getString(R.string.settings_quick_replies_path_format_uppercase_hex)).performClick()
            waitForIdle()
            assertFalse(quickStore.state.value.pathFormat.uppercaseHex)
        } finally {
            scope.cancel()
        }
    }
}
