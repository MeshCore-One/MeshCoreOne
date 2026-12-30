@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalTestApi::class)

package one.meshcore.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import one.meshcore.core.resources.R
import one.meshcore.pathedit.CodeInputResult
import one.meshcore.pathedit.HopCodeClassification
import one.meshcore.pathedit.HopPickerSource
import one.meshcore.pathedit.PathEditState
import one.meshcore.pathedit.PickerNode
import one.meshcore.pathedit.ui.AddHopPickerScreen
import one.meshcore.settings.ui.RadioOptionPicker
import one.meshcore.uitesting.TestLifecycleOwner
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
class PreferenceHubSegmentedChromeAndroidHostTest {
    @Test
    fun segmentedSectionHeaderMatchesStandardSectionHeaderLeftInset() = runComposeUiTest {
        setContent {
            MaterialTheme {
                Column {
                    PreferenceHubCard(title = "Card") {
                        Text("Card body")
                    }
                    PreferenceHubSegmentedSection(title = "Segmented") {
                        SegmentedListItem(
                            onClick = {},
                            shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
                            colors = preferenceHubSegmentedColors(),
                        ) {
                            Text("Segmented body")
                        }
                    }
                }
            }
        }

        val cardHeaderBounds = onNodeWithText("Card").getUnclippedBoundsInRoot()
        val segmentedHeaderBounds = onNodeWithText("Segmented").getUnclippedBoundsInRoot()
        assertEquals(cardHeaderBounds.left, segmentedHeaderBounds.left)
    }

    @Test
    fun preferenceHubSegmentedItemsRendersTitleAndVirtualizesLargeList() = runComposeUiTest {
        val entries = List(200) { index -> "Item $index" }
        setContent {
            MaterialTheme {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    preferenceHubSegmentedItems(
                        items = entries,
                        key = { _, item -> item },
                        sectionKey = "dynamic",
                        title = { "Dynamic Nodes" },
                    ) { _, item, shapes, colors, itemModifier ->
                        SegmentedListItem(
                            onClick = {},
                            shapes = shapes,
                            colors = colors,
                            modifier = itemModifier,
                        ) {
                            Text(item)
                        }
                    }
                }
            }
        }

        onNodeWithText("Dynamic Nodes").assertExists()
        onNodeWithText("Item 0").assertExists()
        onNodeWithText("Item 199").assertDoesNotExist()
    }

    @Test
    fun preferenceHubSegmentedGroupRecomposesWhenEntriesGrow() = runComposeUiTest {
        var rows by mutableStateOf(listOf("Alpha"))
        setContent {
            MaterialTheme {
                PreferenceHubSegmentedGroup(title = "Dynamic Group") {
                    for (entry in rows) {
                        row(key = entry) {
                            Text(entry)
                        }
                    }
                }
            }
        }

        onNodeWithText("Alpha").assertExists()
        onNodeWithText("Beta").assertDoesNotExist()

        runOnUiThread {
            rows = listOf("Alpha", "Beta", "Gamma")
        }
        waitForIdle()

        onNodeWithText("Beta").assertExists()
        onNodeWithText("Gamma").assertExists()
    }

    @Test
    fun radioOptionPickerUsesDropdownListSemanticsAndTypedSelection() = runComposeUiTest {
        var selected by mutableStateOf(PickerChoice.FIRST)
        setContent {
            MaterialTheme {
                RadioOptionPicker(
                    label = "Mode",
                    selected = selected,
                    selectedLabel = selected.label,
                    selectedAccessibilityLabel = selected.spoken,
                    accessibilityHint = "Choose mode",
                    options = PickerChoice.entries,
                    optionLabel = { it.label },
                    optionAccessibilityLabel = { it.spoken },
                    enabled = true,
                    onSelect = { selected = it },
                )
            }
        }

        onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.DropdownList),
        ).assertExists()

        onNodeWithText("Mode").performClick()
        waitForIdle()

        onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("First option spoken")),
        ).assertIsSelected()

        onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Second option spoken")),
        ).performClick()
        waitForIdle()

        assertEquals(PickerChoice.SECOND, selected)
    }

    @Test
    fun addHopPickerSurfacesResizeErrorOnFailedPasteAndClearsWithoutComma() = runComposeUiTest {
        val pastedCodes = "1122,3344"
        val source = FakeRejectingHopPickerSource(rejectInput = pastedCodes)
        val clipboard = FakeClipboard(plainTextClipEntry(pastedCodes))
        lateinit var pasteLabel: String
        lateinit var resizeError: String
        setContent {
            pasteLabel = stringResource(R.string.contacts_path_edit_paste)
            resizeError = stringResource(R.string.contacts_path_management_error_hop_resize_required)
            CompositionLocalProvider(
                LocalLifecycleOwner provides TestLifecycleOwner(),
                LocalClipboard provides clipboard,
            ) {
                MaterialTheme {
                    AddHopPickerScreen(source = source, onBack = {})
                }
            }
        }

        onNodeWithContentDescription(pasteLabel).performClick()
        waitForIdle()
        assertEquals(listOf(pastedCodes), source.adoptedInputs)
        onNodeWithText(resizeError).assertIsDisplayed()

        onNodeWithText(pastedCodes).performTextReplacement("1122")
        waitForIdle()
        onNodeWithText(resizeError).assertDoesNotExist()
        assertTrue(source.adoptedInputs.size == 1)
    }

    private class FakeRejectingHopPickerSource(private val rejectInput: String) : HopPickerSource {
        override val state = MutableStateFlow(PathEditState())
        override val hopLimit: Int? = null
        val adoptedInputs = mutableListOf<String>()

        override fun appendHop(node: PickerNode) = Unit

        override fun addCodes(input: String): CodeInputResult = CodeInputResult()

        override fun classifyCodes(input: String): List<HopCodeClassification> = emptyList()

        override fun adoptHashSize(pastedCodes: String): Boolean {
            adoptedInputs += pastedCodes
            return pastedCodes != rejectInput
        }
    }

    private class FakeClipboard(private var entry: ClipEntry?) : Clipboard {
        override suspend fun getClipEntry(): ClipEntry? = entry

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            entry = clipEntry
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override val nativeClipboard: android.content.ClipboardManager
            get() = error("unused in test")
    }

    private enum class PickerChoice(val label: String, val spoken: String) {
        FIRST("First option", "First option spoken"),
        SECOND("Second option", "Second option spoken"),
    }
}
