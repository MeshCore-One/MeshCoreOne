package one.meshcore.navigation

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import one.meshcore.ui.AppShell
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DisplayContentKeySaveableAndroidHostTest {
    @Test
    fun chatsTabRootKeyCanBeSaved() {
        val coordinator = NavigationCoordinator(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val error = runCatching {
            activity.setContent {
                AppShell(
                    coordinator = coordinator,
                    chatsContent = { Text(CHATS_LABEL) },
                )
            }
        }.exceptionOrNull()
        val message = error?.message.orEmpty()
        assertTrue(
            error == null,
            "tab root key saveable=false message=$message",
        )
    }
}

private const val CHATS_LABEL = "Chats"
