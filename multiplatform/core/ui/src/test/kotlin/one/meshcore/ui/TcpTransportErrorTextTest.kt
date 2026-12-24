@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalTestApi::class)

package one.meshcore.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import one.meshcore.transport.TcpTransportException
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McFabDismissScrim
import one.meshcore.ui.menu.McFabMenu
import one.meshcore.ui.menu.McFabMenuItem
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
class FeedbackPresentationTest {
    @Test
    fun modalSheetErrorDialogRendersAboveSheetAndNeverAutoDismisses() = runComposeUiTest {
        setContent {
            MaterialTheme {
                var errorMessage by remember { mutableStateOf<String?>(null) }
                val sheetState = rememberBottomSheetState(
                    initialValue = SheetValue.Hidden,
                    enabledValues = modalSheetExpandedValues,
                )
                ModalBottomSheet(onDismissRequest = {}, sheetState = sheetState) {
                    Column {
                        Text("Channel sheet body")
                        Button(onClick = { errorMessage = "Radio path write failed" }) {
                            Text("Trigger write failure")
                        }
                    }
                    errorMessage?.let { message ->
                        AcknowledgedAlertDialog(
                            title = "Write failed",
                            message = message,
                            confirmLabel = "Acknowledge",
                            onDismiss = { errorMessage = null },
                        )
                    }
                }
            }
        }

        onNodeWithText("Trigger write failure").performClick()
        waitForIdle()
        onNodeWithText("Write failed").assertIsDisplayed()
        onNodeWithText("Radio path write failed").assertIsDisplayed()

        mainClock.advanceTimeBy(35_000L)
        waitForIdle()
        onNodeWithText("Write failed").assertIsDisplayed()

        onNodeWithText("Acknowledge").performClick()
        waitForIdle()
        assertEquals(0, onAllNodesWithText("Write failed").fetchSemanticsNodes().size)
    }

    @Test
    @Config(sdk = [31], qualifiers = "w1024dp-h768dp-mdpi")
    fun rootSnackbarHostDisplaysTransientCopyConfirmation() = runComposeUiTest {
        var copiedValue: String? = null
        setContent {
            val snackbarHostState = remember { SnackbarHostState() }
            MaterialTheme {
                CompositionLocalProvider(LocalShellSnackbarHostState provides snackbarHostState) {
                    val copy = rememberShellCopyAction(onCopy = { copiedValue = it })
                    Box(Modifier.fillMaxSize()) {
                        Button(onClick = { copy("ABCD-1234") }) {
                            Text("Copy node key")
                        }
                        SnackbarHost(
                            hostState = snackbarHostState,
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }
        }

        onNodeWithText("Copy node key").performClick()
        waitForIdle()
        assertEquals("ABCD-1234", copiedValue)
        onNodeWithText("Copied!").assertIsDisplayed()
    }

    @Test
    fun fabMenuExpandsInvokesEnabledItemAndCloses() = runComposeUiTest {
        var added = 0
        var shared = 0
        setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    McFabMenu(
                        expandedContentDescription = "Close actions",
                        collapsedContentDescription = "Open actions",
                        collapsedIcon = AppIcons.Add,
                        items = listOf(
                            McFabMenuItem(label = "Add node", icon = AppIcons.PersonAdd, onClick = { added++ }),
                            McFabMenuItem(
                                label = "Share node",
                                icon = AppIcons.Share,
                                onClick = { shared++ },
                                enabled = false,
                            ),
                        ),
                        modifier = Modifier.align(Alignment.BottomEnd),
                    )
                }
            }
        }

        onNodeWithContentDescription("Open actions").performClick()
        waitForIdle()
        onNodeWithText("Add node").assertIsDisplayed()
        onNodeWithContentDescription("Share node").assertIsNotEnabled()
        onNodeWithText("Share node").performTouchInput { click() }
        waitForIdle()
        assertEquals(0, shared)

        onNodeWithText("Add node").performClick()
        waitForIdle()
        assertEquals(1, added)
    }

    @Test
    fun fabMenuDismissesOnBackAndScrimTap() = runComposeUiTest {
        lateinit var backInput: DirectNavigationEventInput
        var expandedState = false
        setContent {
            val navigationOwner = rememberNavigationEventDispatcherOwner()
            var expanded by remember { mutableStateOf(false) }
            expandedState = expanded
            MaterialTheme {
                CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides navigationOwner) {
                    androidx.compose.runtime.DisposableEffect(navigationOwner) {
                        val input = DirectNavigationEventInput().also { backInput = it }
                        navigationOwner.navigationEventDispatcher.addInput(input)
                        onDispose { navigationOwner.navigationEventDispatcher.removeInput(input) }
                    }
                    Box(Modifier.fillMaxSize()) {
                        McFabDismissScrim(
                            expanded = expanded,
                            onDismiss = { expanded = false },
                            modifier = Modifier.testTag("fab-scrim"),
                        )
                        McFabMenu(
                            expandedContentDescription = "Close actions",
                            collapsedContentDescription = "Open actions",
                            collapsedIcon = AppIcons.Add,
                            expanded = expanded,
                            onExpandedChange = { expanded = it },
                            items = listOf(
                                McFabMenuItem(label = "Add node", icon = AppIcons.PersonAdd, onClick = {}),
                                McFabMenuItem(label = "Discover", icon = AppIcons.Sensors, onClick = {}),
                            ),
                            modifier = Modifier.align(Alignment.BottomEnd),
                        )
                    }
                }
            }
        }

        onNodeWithContentDescription("Open actions").performClick()
        waitForIdle()
        assertTrue(expandedState)

        backInput.backCompleted()
        waitForIdle()
        assertFalse(expandedState)

        onNodeWithContentDescription("Open actions").performClick()
        waitForIdle()
        assertTrue(expandedState)

        onNodeWithTag("fab-scrim").performClick()
        waitForIdle()
        assertFalse(expandedState)
    }
}

class TcpTransportErrorTextTest {
    private val cases = listOf(
        TcpTransportException.ConnectionFailed(reason = "refused"),
        TcpTransportException.ConnectionTimeout(),
        TcpTransportException.InvalidHost(),
        TcpTransportException.InvalidPort(),
    )

    @Test
    fun everyFailureResolvesToItsOwnMessage() {
        assertEquals(
            cases.size,
            cases.map { it.messageResource() }.toSet().size,
            "two failures share a message, so one of them explains the wrong problem",
        )
    }

    @Test
    fun everyMessageIsResolvableAheadOfTheFailure() {
        cases.forEach { failure ->
            assertTrue(
                failure.messageResource() in TcpTransportErrorText.allResources,
                "${failure::class.simpleName} maps to a message the connect sheet never resolved",
            )
        }
    }

    @Test
    fun onlyConnectionFailedTakesAReason() {
        val quoting = cases.filter { it.formatArgs().isNotEmpty() }

        assertEquals(
            listOf(TcpTransportErrorText.CONNECTION_FAILED),
            quoting.map { it.errorText() },
        )
        assertEquals(listOf(listOf("refused")), quoting.map { it.formatArgs() })
    }

    @Test
    fun aFormattedMessageQuotesTheReasonInsteadOfTheSpecifier() {
        val failure = TcpTransportException.ConnectionFailed(reason = "refused")
        val formatted = formatTemplate("Connection failed: %s", failure.formatArgs())

        assertEquals("Connection failed: refused", formatted)
        assertTrue("%s" !in formatted)
    }

    @Test
    fun mappedErrorTextFormatsAResolvedTemplateAndLeavesTheRestNull() {
        val failure = TcpTransportException.ConnectionFailed(reason = "refused")
        val templates = mapOf(failure.messageResource() to "Connection failed: %s")
        assertEquals(
            "Connection failed: refused",
            mappedErrorText(
                templates,
                failure,
                { it as? TcpTransportException },
                TcpTransportException::messageResource,
                TcpTransportException::formatArgs,
            ),
        )
        assertNull(
            mappedErrorText(
                templates,
                IllegalStateException("radio down"),
                { it as? TcpTransportException },
                TcpTransportException::messageResource,
                TcpTransportException::formatArgs,
            ),
        )
        assertNull(
            mappedErrorText(
                emptyMap(),
                failure,
                { it as? TcpTransportException },
                TcpTransportException::messageResource,
                TcpTransportException::formatArgs,
            ),
        )
    }
}
