package one.meshcore.ui.testing

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import one.meshcore.uitesting.ui.testing.assertAccessibilityInvariants
import one.meshcore.uitesting.ui.testing.runSizedComposeUiTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w800dp-h4000dp-mdpi")
class SizedComposeUiTestTest {
    @Test
    fun tallViewportRendersAndClicksAt3600dp() = runSizedComposeUiTest(
        size = Size(800f, 3600f),
    ) {
        setContent {
            var clicks by remember { mutableIntStateOf(0) }
            Column(Modifier.fillMaxSize()) {
                Spacer(Modifier.height(3500.dp))
                Button(onClick = { clicks++ }) {
                    Text("Clicks:$clicks")
                }
            }
        }
        assertAccessibilityInvariants()
        onNodeWithText("Clicks:0").assertIsDisplayed().performClick()
        onNodeWithText("Clicks:1").assertIsDisplayed()
    }

    @Test
    fun undersizedUnlabeledTargetTriggersAccessibilityChecks() = runSizedComposeUiTest {
        setContent {
            Box(
                Modifier
                    .size(10.dp)
                    .testTag("tiny-target")
                    .clickable { },
            )
        }
        val error = assertFailsWith<IllegalStateException> {
            assertAccessibilityInvariants()
        }
        val message = checkNotNull(error.message)
        assertTrue(message.contains("touch target"))
        assertTrue(message.contains("accessible text or contentDescription"))
    }
}
