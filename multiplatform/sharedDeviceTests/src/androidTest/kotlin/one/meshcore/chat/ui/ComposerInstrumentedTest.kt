package one.meshcore.chat.ui

import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.chat.ChannelPreviewKey
import one.meshcore.chat.ChatRenderState
import one.meshcore.chat.ChatThreadRenderState
import one.meshcore.chat.ComposerState
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.FailedSendConversationKeys
import one.meshcore.core.resources.R
import one.meshcore.model.NotificationLevel
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.navigation.AppTab
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.navigateToChat
import one.meshcore.navigation.navigateToRoom
import one.meshcore.navigation.pop
import one.meshcore.room.ui.RoomConversationViewModel
import one.meshcore.room.ui.RoomDetailPane
import one.meshcore.room.ui.RoomDetailScreenViewModel
import one.meshcore.ui.AppShell
import one.meshcore.ui.tabLabel
import one.meshcore.uitesting.di.TestMetroHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

@RunWith(AndroidJUnit4::class)
class ComposerAccessibilityInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()

    private val text = mutableStateOf(DRAFT)
    private val encrypted = mutableStateOf(true)
    private lateinit var composeView: View
    private lateinit var label: String
    private var sends = 0

    @Test
    fun nativeCharacterTraversalSelectsTheDraft() {
        showComposer()
        val field = compose.onNode(hasSetTextAction()).performClick()
        val id = field.fetchSemanticsNode().id
        compose.runOnIdle {
            val provider = requireNotNull(composeView.accessibilityNodeProvider)
            val info = requireNotNull(provider.createAccessibilityNodeInfo(id))
            assertEquals(DRAFT, info.text.toString())
            assertTrue(info.isEditable)
            assertTrue(
                provider.performAction(
                    id,
                    AccessibilityNodeInfo.ACTION_SET_SELECTION,
                    Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 0)
                    },
                ),
            )
        }
        compose.waitForIdle()
        compose.runOnIdle {
            val provider = requireNotNull(composeView.accessibilityNodeProvider)
            assertTrue(
                provider.performAction(
                    id,
                    AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY,
                    Bundle().apply {
                        putInt(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_MOVEMENT_GRANULARITY_INT,
                            AccessibilityNodeInfo.MOVEMENT_GRANULARITY_CHARACTER,
                        )
                        putBoolean(AccessibilityNodeInfo.ACTION_ARGUMENT_EXTEND_SELECTION_BOOLEAN, true)
                    },
                ),
            )
        }
        compose.waitForIdle()
        assertEquals(TextRange(0, 1), field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        compose.runOnIdle {
            assertEquals(DRAFT, text.value)
            assertEquals(0, sends)
        }
    }

    @Test
    fun draftEditsEncryptionChangesAndClearKeepNativeTextSeparate() {
        showComposer()
        assertNativeFieldAndLabel()
        val id = compose.onNode(hasSetTextAction()).fetchSemanticsNode().id
        compose.runOnIdle {
            assertTrue(
                requireNotNull(composeView.accessibilityNodeProvider).performAction(
                    id,
                    AccessibilityNodeInfo.ACTION_SET_TEXT,
                    Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, EDITED)
                    },
                ),
            )
            encrypted.value = false
        }
        compose.waitForIdle()
        assertNativeFieldAndLabel()
        compose.runOnIdle {
            assertEquals(EDITED, text.value)
            assertTrue(
                requireNotNull(composeView.accessibilityNodeProvider).performAction(
                    id,
                    AccessibilityNodeInfo.ACTION_SET_TEXT,
                    Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "") },
                ),
            )
        }
        compose.waitForIdle()
        assertNativeFieldAndLabel()
        compose.runOnIdle {
            assertEquals("", text.value)
            assertEquals(0, sends)
        }
    }

    @Test
    fun aLargeFontKeepsThePlaceholderVisibleWithinTheComposer() {
        text.value = ""
        showComposer(fontScale = LARGE_FONT_SCALE)
        assertNativeFieldAndLabel()
        val bounds = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val placeholderBounds = compose.onNodeWithText(
            PLACEHOLDER,
            useUnmergedTree = true,
        ).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(placeholderBounds.left >= bounds.left && placeholderBounds.right <= bounds.right)
        assertTrue(placeholderBounds.top >= bounds.top && placeholderBounds.bottom <= bounds.bottom)
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, SCREENSHOT)
        FileOutputStream(file).use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    private fun assertNativeFieldAndLabel() {
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(1)
        compose.onAllNodesWithText(label, useUnmergedTree = true).assertCountEquals(0)
        val field = compose.onNode(hasSetTextAction()).assertIsDisplayed().fetchSemanticsNode()
        val descriptions = field.config.getOrNull(SemanticsProperties.ContentDescription)
        compose.runOnIdle {
            val provider = requireNotNull(composeView.accessibilityNodeProvider)
            val info = requireNotNull(provider.createAccessibilityNodeInfo(field.id))
            assertEquals("android.widget.EditText", info.className.toString())
            assertTrue(info.isEditable)
            if (text.value.isEmpty()) {
                assertEquals(listOf(label), descriptions)
            } else {
                assertNull(descriptions)
                assertNull(info.contentDescription)
                assertEquals(text.value, info.text?.toString().orEmpty())
            }
        }
        if (text.value.isEmpty()) {
            compose.onNodeWithText(PLACEHOLDER, useUnmergedTree = true).assertIsDisplayed()
        }
    }

    private fun showComposer(fontScale: Float = 1f) {
        compose.setContent {
            composeView = LocalView.current
            val density = LocalDensity.current.density
            label = composerAccessibilityLabel(
                stringResource(R.string.chats_input_accessibility_label),
                stringResource(
                    if (encrypted.value) R.string.chats_input_encrypted else R.string.chats_input_not_encrypted,
                ),
            )
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale)) {
                MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        ChatInputBar(
                            state = ComposerState(text = text.value, maxBytes = MAX_BYTES),
                            isReady = false,
                            isEncrypted = encrypted.value,
                            placeholder = PLACEHOLDER,
                            onTextChange = { text.value = it },
                            onSend = { sends++ },
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                }
            }
        }
    }

    private companion object {
        const val DRAFT = "Proceed to the bridge"
        const val PLACEHOLDER = "Direct Message"
        const val MAX_BYTES = 150
        const val EDITED = "Updated draft"
        const val LARGE_FONT_SCALE = 2f
        const val SCREENSHOT = "composer-label-font2.png"
    }
}

@RunWith(AndroidJUnit4::class)
class ComposerKeyboardInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val navigation = NavigationCoordinator(scope)
    private val draft = mutableStateOf(DRAFT)
    private val interactivePop = mutableStateOf(false)
    private lateinit var composeView: android.view.View
    private lateinit var chatsLabel: String

    @After
    fun tearDown() {
        compose.runOnUiThread { keyboard().hide(WindowInsetsCompat.Type.ime()) }
        scope.cancel()
    }

    @Test
    fun pushedChatStaysOnTheKeyboardAfterHideReopenAndReturn() {
        navigation.navigateToChat(CHAT_ID)
        showShell(detail = { chat() })
        assertClosedComposer()
        openKeyboard()
        assertKeyboardAdjacency()
        capture("composer-chat-keyboard.png")
        hideKeyboard()
        assertClosedComposer()
        openKeyboard()
        assertKeyboardAdjacency()

        compose.runOnIdle { assertTrue(navigation.pop(AppTab.CHATS)) }
        compose.onNodeWithText(ROOT).assertIsDisplayed()
        hideKeyboard()
        compose.onNodeWithText(chatsLabel).assertIsDisplayed()
        compose.runOnIdle { navigation.navigateToChat(CHAT_ID) }
        assertClosedComposer()
        openKeyboard()
        assertKeyboardAdjacency()
        assertEquals(DRAFT, draft.value)
    }

    @Test
    fun realRoomDetailUsesOneKeyboardAndNavigationInset() {
        val store = KeyboardRoomStore()
        navigation.navigateToRoom(store.session.id.value)
        val roomFactory = object : RoomDetailScreenViewModel.Factory {
            override fun create(sessionId: String, savedStateHandle: SavedStateHandle): RoomDetailScreenViewModel =
                RoomDetailScreenViewModel(
                    sessionId = sessionId,
                    savedStateHandle = savedStateHandle,
                    radioIdProvider = { store.session.radioID },
                    conversationListStoreProvider = { store },
                )
        }
        val roomConversationFactory = RoomConversationViewModel.Factory { session, _ ->
            RoomConversationViewModel(
                session = session,
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { null },
                    loadFailedMessage = { "" },
                    sendFailedMessage = { "" },
                ),
            )
        }
        showShell(
            detail = {
                TestMetroHost(
                    manualFactories = mapOf(
                        RoomDetailScreenViewModel.Factory::class to { roomFactory },
                        RoomConversationViewModel.Factory::class to { roomConversationFactory },
                    ),
                ) {
                    RoomDetailPane(
                        sessionId = store.session.id.value,
                        onBack = { navigation.pop(AppTab.CHATS) },
                    )
                }
            },
        )
        compose.waitUntil(TIMEOUT_MS) { compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 1 }
        assertClosedComposer()
        openKeyboard()
        assertKeyboardAdjacency()
        capture("composer-room-keyboard.png")
        hideKeyboard()
        assertClosedComposer()
        openKeyboard()
        assertKeyboardAdjacency()
    }

    @Test
    fun visibleRootTabsReleaseTheirHeightWhenTheKeyboardOpens() {
        showShell(detail = { chat() }, root = { chat() })
        compose.onNodeWithText(chatsLabel).assertIsDisplayed()
        openKeyboard()
        assertKeyboardAdjacency()
        hideKeyboard()
        compose.onNodeWithText(chatsLabel).assertIsDisplayed()
        openKeyboard()
        assertKeyboardAdjacency()
    }

    @Test
    fun interactiveBackHoldKeepsPlacementUntilTheHoldReleases() {
        navigation.navigateToChat(CHAT_ID)
        showShell(detail = { chat() })
        openKeyboard()
        assertKeyboardAdjacency()
        val before = geometry(WindowInsetsCompat.Type.ime())
        compose.runOnIdle { interactivePop.value = true }
        hideKeyboard()
        val held = geometry(WindowInsetsCompat.Type.ime())
        assertEquals("held field position", before.fieldBottom, held.fieldBottom, ROUNDING_DP * density())
        assertEquals("held native origin", before.viewOrigin, held.viewOrigin)
        compose.runOnIdle { interactivePop.value = false }
        assertClosedComposer()
    }

    private fun showShell(detail: @Composable () -> Unit, root: @Composable () -> Unit = { Text(ROOT) }) {
        compose.runOnUiThread {
            compose.activity.enableEdgeToEdge()
            compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        compose.setContent {
            TimestampFormatting {
                composeView = LocalView.current
                chatsLabel = tabLabel(AppTab.CHATS)
                MaterialTheme {
                    CompositionLocalProvider(LocalInteractivePopActive provides interactivePop.value) {
                        AppShell(
                            coordinator = navigation,
                            unreadCount = 0,
                            chatsContent = { Box(Modifier.fillMaxSize()) { root() } },
                            chatDetailContent = { detail() },
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun chat() {
        ChatThreadScreen(
            screenState = ChatThreadScreenState(
                thread = ChatThreadRenderState.EMPTY.copy(phase = ChatRenderState.LoadPhase.LOADED),
                composer = ComposerState(text = draft.value, maxBytes = BYTE_BUDGET),
                title = TITLE,
                isReady = false,
                isEncrypted = true,
            ),
            actions = idleChatThreadActions { navigation.pop(AppTab.CHATS) }.copy(onTextChange = { draft.value = it }),
        )
    }

    private fun openKeyboard() {
        compose.onNode(hasSetTextAction()).assertIsDisplayed().performClick()
        compose.runOnUiThread { keyboard().show(WindowInsetsCompat.Type.ime()) }
        compose.waitUntil(TIMEOUT_MS) { nativeInset(WindowInsetsCompat.Type.ime()) > 0 }
        compose.waitForIdle()
    }

    private fun hideKeyboard() {
        compose.runOnUiThread { keyboard().hide(WindowInsetsCompat.Type.ime()) }
        compose.waitUntil(TIMEOUT_MS) { nativeInset(WindowInsetsCompat.Type.ime()) == 0 }
        compose.waitForIdle()
    }

    private fun assertKeyboardAdjacency() {
        assertComposerGap(WindowInsetsCompat.Type.ime())
        compose.onNodeWithText(chatsLabel).assertDoesNotExist()
    }

    private fun assertClosedComposer() {
        assertEquals(0, nativeInset(WindowInsetsCompat.Type.ime()))
        assertComposerGap(WindowInsetsCompat.Type.navigationBars())
    }

    private fun assertComposerGap(insetType: Int) {
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        var last: KeyboardGeometry? = null
        var stableSamples = 0
        try {
            compose.waitUntil(TIMEOUT_MS) {
                val sample = geometry(insetType)
                val adjacent = kotlin.math.abs(sample.gap - ROW_PADDING_DP * density()) <= ROUNDING_DP * density()
                stableSamples = if (adjacent && sample == last) stableSamples + 1 else 0
                last = sample
                stableSamples >= STABLE_SAMPLES
            }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            capture("composer-keyboard-failure.png")
            throw AssertionError(
                "Keyboard geometry did not settle: $last",
                failure,
            )
        }
        assertEquals(
            "editable field gap above native inset",
            ROW_PADDING_DP * density(),
            geometry(insetType).gap,
            ROUNDING_DP * density(),
        )
    }

    private fun geometry(insetType: Int): KeyboardGeometry {
        val node = compose.onNode(hasSetTextAction()).fetchSemanticsNode()
        var sample: KeyboardGeometry? = null
        compose.runOnUiThread {
            val origin = IntArray(2)
            composeView.getLocationOnScreen(origin)
            val focusRect = android.graphics.Rect()
            composeView.getFocusedRect(focusRect)
            sample = KeyboardGeometry(
                fieldBottom = origin[1] + node.boundsInRoot.bottom,
                windowBottom = compose.activity.windowManager.currentWindowMetrics.bounds.bottom,
                inset = nativeInset(insetType),
                viewOrigin = origin[1],
                viewHeight = composeView.height,
                rootHeight = composeView.rootView.height,
                rootScroll = composeView.rootView.scrollY,
                viewScroll = composeView.scrollY,
                softInputMode = compose.activity.window.attributes.softInputMode,
                focusBottom = focusRect.bottom,
            )
        }
        return requireNotNull(sample)
    }

    private fun keyboard() = WindowInsetsControllerCompat(compose.activity.window, composeView)

    private fun nativeInset(type: Int): Int =
        requireNotNull(ViewCompat.getRootWindowInsets(composeView)).getInsets(type).bottom

    private fun density(): Float = compose.activity.resources.displayMetrics.density

    private fun capture(name: String) {
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, name)
        FileOutputStream(file).use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val STABLE_SAMPLES = 3
        const val ROW_PADDING_DP = 8f
        const val ROUNDING_DP = 2f
        const val BYTE_BUDGET = 150
        val CHAT_ID = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
        const val TITLE = "Keyboard fixture"
        const val ROOT = "Conversation list fixture"
        const val DRAFT = "Draft remains here"
    }

    private data class KeyboardGeometry(
        val fieldBottom: Float,
        val windowBottom: Int,
        val inset: Int,
        val viewOrigin: Int,
        val viewHeight: Int,
        val rootHeight: Int,
        val rootScroll: Int,
        val viewScroll: Int,
        val softInputMode: Int,
        val focusBottom: Int,
    ) {
        val gap: Float get() = windowBottom - inset - fieldBottom
    }
}

@Suppress("TooManyFunctions")
internal class KeyboardRoomStore : ConversationListStore {
    var session = RemoteNodeSessionDto(
        id = Uuid.normalized("D0000000-0000-0000-0000-000000000001"),
        radioID = Uuid.normalized("D0000000-0000-0000-0000-000000000002"),
        publicKey = ByteArray(32),
        name = "Room keyboard fixture",
        role = RemoteNodeRole.ROOM_SERVER,
        latitude = 0.0,
        longitude = 0.0,
        isConnected = true,
        permissionLevel = RoomPermissionLevel.READ_WRITE,
        unreadCount = 0,
        notificationLevel = NotificationLevel.ALL,
        neighborCount = 0,
        lastSyncTimestamp = 0,
    )

    override suspend fun fetchRooms(radioID: Uuid): List<RemoteNodeSessionDto> = listOf(session).filter {
        it.radioID ==
            radioID
    }

    override suspend fun fetchConversationContacts(radioID: Uuid): List<ContactDto> = emptyList()

    override suspend fun fetchContactIDs(radioID: Uuid): Set<Uuid> = emptySet()

    override suspend fun fetchChannels(radioID: Uuid): List<ChannelDto> = emptyList()

    override suspend fun fetchFailedSendConversationKeys(radioID: Uuid) = FailedSendConversationKeys()

    override suspend fun fetchLastContactMessages(
        radioID: Uuid,
        contactIDs: List<Uuid>,
        limit: Int,
    ): Map<Uuid, List<MessageDto>> = emptyMap()

    override suspend fun fetchLastChannelMessages(
        channels: List<ChannelPreviewKey>,
        limit: Int,
    ): Map<Uuid, List<MessageDto>> = emptyMap()

    override suspend fun setContactMuted(contactID: Uuid, isMuted: Boolean) = error("Unexpected write")

    override suspend fun setChannelNotificationLevel(channelID: Uuid, level: NotificationLevel) =
        error("Unexpected write")

    override suspend fun setSessionNotificationLevel(sessionID: Uuid, level: NotificationLevel) =
        error("Unexpected write")

    override suspend fun setContactPinned(contactID: Uuid, isPinned: Boolean) = error("Unexpected write")

    override suspend fun setChannelPinned(channelID: Uuid, isPinned: Boolean) = error("Unexpected write")

    override suspend fun setSessionPinned(sessionID: Uuid, isPinned: Boolean) = error("Unexpected write")

    override suspend fun clearDirectConversation(contactID: Uuid) = error("Unexpected write")

    override suspend fun leaveRoom(session: RemoteNodeSessionDto) = error("Unexpected write")
}
