package one.meshcore.chat.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.navigationevent.compose.rememberNavigationEventDispatcherOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageRepeatDto
import one.meshcore.backup.OutgoingReactionRow
import one.meshcore.backup.ReactionStatus
import one.meshcore.chat.BaseColorSlot
import one.meshcore.chat.ChatConstants
import one.meshcore.chat.ChatRenderState
import one.meshcore.chat.ChatThreadRenderState
import one.meshcore.chat.ComposerState
import one.meshcore.chat.ConversationSearchHit
import one.meshcore.chat.GroupingFlags
import one.meshcore.chat.MessageActionAvailability
import one.meshcore.chat.MessageEnvelope
import one.meshcore.chat.MessageFooter
import one.meshcore.chat.MessageFragment
import one.meshcore.chat.MessageItem
import one.meshcore.chat.MessageTextPayload
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.chat.NodeNameResolution
import one.meshcore.chat.SendDMViewModel
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.core.resources.R
import one.meshcore.model.ContactType
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.RoomMessageStatus
import one.meshcore.model.RouteType
import one.meshcore.model.Uuid
import one.meshcore.remotenode.testUuid
import one.meshcore.room.roomMessage
import one.meshcore.room.ui.RoomMessageActionsSheet
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.persistence.seedDevice
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testRoomMembershipDto
import one.meshcore.uitesting.chat.ui.JvmTimestampFormatter
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneId
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class ChatThreadHotPathAndSheetTest {
    @Test
    fun composerTextUpdatesDoNotRecomposeThreadListMessages() = runComposeUiTest {
        var translationPhaseReads = 0
        val composerFlow = MutableStateFlow(ComposerState(maxBytes = ChatConstants.MAX_DIRECT_MESSAGE_LENGTH_BYTES))
        val item = MessageItem(
            id = testUuid(42),
            content = listOf(
                MessageFragment.Text(
                    MessageTextPayload(
                        raw = "Hello mesh",
                        formattedText = null,
                        baseColor = BaseColorSlot.INCOMING,
                        isOutgoing = false,
                        currentUserName = "Me",
                    ),
                ),
            ),
            envelope = MessageEnvelope(
                messageID = testUuid(42),
                isOutgoing = false,
                senderName = "Alice",
                senderResolution = NodeNameResolution(displayName = "Alice", matchKind = NodeNameMatchKind.EXACT),
                status = MessageStatus.Received,
                dateEpochSeconds = 1_700_000_000.0,
                containsSelfMention = false,
                mentionSeen = false,
            ),
            footer = MessageFooter(
                showStatusRow = false,
                status = MessageStatus.Received,
                isChannelMessage = false,
                heardRepeats = 0,
                retryAttempt = 0,
                maxRetryAttempts = 0,
                sendCount = 1,
                sendTimeToShowEpochSeconds = 1_700_000_000.0,
                sendTimeWasCorrected = false,
                showHop = false,
                hopCount = 0,
                formattedPath = null,
                regionToShow = null,
            ),
            grouping = GroupingFlags(
                showTimestamp = false,
                showDirectionGap = false,
                showSenderName = false,
                showNewMessagesDivider = false,
            ),
            shouldRequestPreviewFetch = false,
            actionAvailability = MessageActionAvailability(
                canReply = false,
                canCopy = true,
                canSendAgain = false,
                canBlockSender = false,
                canSendDM = false,
                canShowRepeatDetails = false,
                canViewPath = false,
                canDelete = true,
            ),
        )
        val screenState = ChatThreadScreenState(
            thread = ChatThreadRenderState.EMPTY.copy(
                phase = ChatRenderState.LoadPhase.LOADED,
                items = listOf(item),
            ),
            title = "Alice",
            isReady = true,
            isEncrypted = true,
        )
        val dependencies = ChatThreadScreenDependencies(
            translationPhase = {
                translationPhaseReads += 1
                null
            },
        )
        setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalTimestampFormatter provides JvmTimestampFormatter(Locale.US, ZoneId.of("UTC"), "Unavailable"),
                ) {
                    ChatThreadScreen(
                        screenState = screenState,
                        actions = idleChatThreadActions(onBack = {}),
                        dependencies = dependencies,
                        composerStateFlow = composerFlow,
                    )
                }
            }
        }
        waitForIdle()
        val initialReads = translationPhaseReads
        assertEquals(1, initialReads)

        composerFlow.value = composerFlow.value.copy(text = "a")
        waitForIdle()
        composerFlow.value = composerFlow.value.copy(text = "ab")
        waitForIdle()
        composerFlow.value = composerFlow.value.copy(text = "abc")
        waitForIdle()

        assertEquals(initialReads, translationPhaseReads)
        onNodeWithText("abc").assertExists()
    }

    @Test
    fun chatMessageBubbleRendersFailedOutgoingReactionRetryAndDeleteActions() = runComposeUiTest {
        val messageId = testUuid(43)
        val reactionId = testUuid(44)
        val item = MessageItem(
            id = messageId,
            content = listOf(
                MessageFragment.Text(
                    MessageTextPayload(
                        raw = "Hello mesh",
                        formattedText = null,
                        baseColor = BaseColorSlot.INCOMING,
                        isOutgoing = false,
                        currentUserName = "Me",
                    ),
                ),
            ),
            envelope = MessageEnvelope(
                messageID = messageId,
                isOutgoing = false,
                senderName = "Alice",
                senderResolution = NodeNameResolution(displayName = "Alice", matchKind = NodeNameMatchKind.EXACT),
                status = MessageStatus.Received,
                dateEpochSeconds = 1_700_000_000.0,
                containsSelfMention = false,
                mentionSeen = false,
            ),
            footer = MessageFooter(
                showStatusRow = false,
                status = MessageStatus.Received,
                isChannelMessage = false,
                heardRepeats = 0,
                retryAttempt = 0,
                maxRetryAttempts = 0,
                sendCount = 1,
                sendTimeToShowEpochSeconds = 1_700_000_000.0,
                sendTimeWasCorrected = false,
                showHop = false,
                hopCount = 0,
                formattedPath = null,
                regionToShow = null,
            ),
            grouping = GroupingFlags(
                showTimestamp = false,
                showDirectionGap = false,
                showSenderName = false,
                showNewMessagesDivider = false,
            ),
            shouldRequestPreviewFetch = false,
            actionAvailability = MessageActionAvailability(
                canReply = false,
                canCopy = true,
                canSendAgain = false,
                canBlockSender = false,
                canSendDM = false,
                canShowRepeatDetails = false,
                canViewPath = false,
                canDelete = true,
            ),
        )
        val failedReaction = OutgoingReactionRow(
            id = reactionId,
            targetMessageID = messageId,
            radioID = ChatFixtures.RADIO,
            contactID = ChatFixtures.CONTACT,
            emoji = "🔥",
            senderName = "Me",
            status = ReactionStatus.OUTGOING_FAILED,
            failureSeen = false,
            receivedAt = 1_700_000_001.0,
        )
        val retried = mutableListOf<Uuid>()
        val deleted = mutableListOf<Uuid>()

        setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalTimestampFormatter provides JvmTimestampFormatter(Locale.US, ZoneId.of("UTC"), "Unavailable"),
                ) {
                    ChatMessageBubble(
                        item = item,
                        onRetry = {},
                        failedOutgoingReactions = listOf(failedReaction),
                        onRetryReaction = { retried += it },
                        onDeleteReaction = { deleted += it },
                    )
                }
            }
        }
        waitForIdle()

        onNodeWithTag("failed-reaction-retry-${reactionId.value}", useUnmergedTree = true).performClick()
        onNodeWithTag("failed-reaction-delete-${reactionId.value}", useUnmergedTree = true).performClick()
        waitForIdle()

        assertEquals(listOf(reactionId), retried)
        assertEquals(listOf(reactionId), deleted)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class ChatSheetDismissAndAccessibilityTest {
    @get:org.junit.Rule
    val composeRule = createComposeRule()

    @Test
    fun newChatSheetAnimatesHideAndGuardsDoubleTapWhileExposingHeadingSemantics() {
        composeRule.enableAccessibilityChecks()
        val contact = testContactDto(
            id = testUuid(1),
            radioID = ChatFixtures.RADIO,
            publicKey = ByteArray(32) { 0x01 },
            name = "Bob",
            typeRawValue = ContactType.CHAT.raw,
        )
        val selected = mutableListOf<ContactDto>()
        var dismissedCount = 0
        lateinit var titleText: String
        composeRule.mainClock.autoAdvance = false

        composeRule.setContent {
            MaterialTheme {
                titleText = stringResource(R.string.chats_new_chat_title)
                NewChatSheet(
                    state = NewChatState(contacts = listOf(contact), isLoading = false),
                    onLoad = {},
                    serviceOwner = null,
                    radioId = ChatFixtures.RADIO,
                    onSelect = { selected += it },
                    onDismiss = { dismissedCount += 1 },
                    onSearchTextChange = {},
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(SETTLE_MS)
        composeRule.waitForIdle()
        composeRule.onRoot().tryPerformAccessibilityChecks()

        composeRule.onNodeWithText(titleText).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        composeRule.onNodeWithText("Bob").performClick()
        composeRule.onNodeWithText("Bob").performClick()

        composeRule.mainClock.advanceTimeBy(SETTLE_MS)
        composeRule.waitForIdle()
        assertEquals(listOf(contact), selected)
        assertEquals(1, dismissedCount)
    }

    @Test
    fun sendDmSheetAnimatesHideAndExposesHeadingSemantics() {
        composeRule.enableAccessibilityChecks()
        val alice = testContactDto(
            id = testUuid(2),
            radioID = ChatFixtures.RADIO,
            publicKey = ByteArray(32) { 0x02 },
            name = "Alice",
            typeRawValue = ContactType.CHAT.raw,
        )
        TestRustRuntime(prefix = "mc1-send-dm-sheet-", ioDispatcher = Dispatchers.Unconfined).use { runtime ->
            runBlocking {
                runtime.seedBackup(
                    devices = listOf(
                        seedDevice(ChatFixtures.RADIO, ByteArray(32) { 0x7F }, emptyList()),
                    ),
                    contacts = listOf(alice),
                )
            }
            val service = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)
            val vm = SendDMViewModel(SendDMViewModel.Dependencies(contactService = { service }))
            val selected = mutableListOf<ContactDto>()
            var dismissedCount = 0
            lateinit var expectedTitle: String

            composeRule.setContent {
                MaterialTheme {
                    CompositionLocalProvider(
                        LocalTimestampFormatter provides JvmTimestampFormatter(
                            Locale.US,
                            ZoneId.of("UTC"),
                            "Unavailable",
                        ),
                    ) {
                        expectedTitle = stringResource(R.string.chats_send_dm_title, "Alice")
                        SendDMSheet(
                            viewModel = vm,
                            serviceOwner = service,
                            senderName = "Alice",
                            radioID = ChatFixtures.RADIO,
                            unverifiedNickname = null,
                            onSelect = { selected += it },
                            onDismiss = { dismissedCount += 1 },
                        )
                    }
                }
            }
            composeRule.waitForIdle()
            composeRule.onRoot().tryPerformAccessibilityChecks()

            composeRule.onNodeWithText(expectedTitle).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            composeRule.onNode(hasText("Alice", substring = true) and hasClickAction()).performClick()
            composeRule.waitForIdle()
            val expectedAlice = runBlocking { requireNotNull(runtime.contactStore.fetchContact(alice.id)) }
            assertEquals(listOf(expectedAlice), selected)
            assertEquals(1, dismissedCount)
        }
    }

    @Test
    fun messageActionsSheetDismissesOncePerActionItemTap() {
        val item = MessageItem(
            id = testUuid(7),
            content = listOf(
                MessageFragment.Text(
                    MessageTextPayload(
                        raw = "Hello mesh",
                        formattedText = null,
                        baseColor = BaseColorSlot.INCOMING,
                        isOutgoing = false,
                        currentUserName = "Me",
                    ),
                ),
            ),
            envelope = MessageEnvelope(
                messageID = testUuid(7),
                isOutgoing = false,
                senderName = "Alice",
                senderResolution = NodeNameResolution(displayName = "Alice", matchKind = NodeNameMatchKind.EXACT),
                status = MessageStatus.Received,
                dateEpochSeconds = 1_700_000_000.0,
                containsSelfMention = false,
                mentionSeen = false,
            ),
            footer = MessageFooter(
                showStatusRow = false,
                status = MessageStatus.Received,
                isChannelMessage = false,
                heardRepeats = 0,
                retryAttempt = 0,
                maxRetryAttempts = 0,
                sendCount = 1,
                sendTimeToShowEpochSeconds = 1_700_000_000.0,
                sendTimeWasCorrected = false,
                showHop = false,
                hopCount = 0,
                formattedPath = null,
                regionToShow = null,
            ),
            grouping = GroupingFlags(
                showTimestamp = false,
                showDirectionGap = false,
                showSenderName = false,
                showNewMessagesDivider = false,
            ),
            shouldRequestPreviewFetch = false,
            actionAvailability = MessageActionAvailability(
                canReply = false,
                canCopy = true,
                canSendAgain = false,
                canBlockSender = false,
                canSendDM = false,
                canShowRepeatDetails = false,
                canViewPath = false,
                canDelete = true,
            ),
        )
        var copyCount = 0
        var dismissedCount = 0
        lateinit var copyLabel: String
        composeRule.mainClock.autoAdvance = false

        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalTimestampFormatter provides JvmTimestampFormatter(
                        Locale.US,
                        ZoneId.of("UTC"),
                        "Unavailable",
                    ),
                ) {
                    copyLabel = stringResource(R.string.chats_message_action_copy)
                    MessageActionsSheet(
                        item = item,
                        onCopy = { copyCount += 1 },
                        onDelete = {},
                        onDismiss = { dismissedCount += 1 },
                    )
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(SETTLE_MS)
        composeRule.waitForIdle()

        composeRule.onNodeWithText(copyLabel).performClick()
        composeRule.mainClock.advanceTimeBy(SETTLE_MS)
        composeRule.waitForIdle()

        assertEquals(1, copyCount)
        assertEquals(1, dismissedCount)
    }

    @Test
    fun messageActionsSheetPlacesEmojiPickerFirstWithoutPreviewHeaderAndExpandsPathInline() {
        val messageId = testUuid(18)
        val item = sheetMessageItem(id = messageId, canViewPath = true)
        val details = ChatFixtures.message(
            id = messageId,
            direction = MessageDirection.INCOMING,
        ).copy(
            routeType = RouteType.FLOOD,
            pathLength = 2,
            pathNodes = byteArrayOf(0x11, 0x22),
            snr = 5.0,
            rssi = -81,
        )
        var dismissedCount = 0
        var pathExpandCalls = 0
        lateinit var moreEmojisLabel: String
        lateinit var copyLabel: String
        lateinit var pathDetailsLabel: String
        lateinit var regionUnscopedLabel: String
        lateinit var rssiLabel: String
        composeRule.mainClock.autoAdvance = false

        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalTimestampFormatter provides JvmTimestampFormatter(
                        Locale.US,
                        ZoneId.of("UTC"),
                        "Unavailable",
                    ),
                ) {
                    moreEmojisLabel = stringResource(R.string.chats_reactions_more_emojis)
                    copyLabel = stringResource(R.string.chats_message_action_copy)
                    pathDetailsLabel = stringResource(R.string.chats_message_action_path_and_details)
                    regionUnscopedLabel = "${stringResource(R.string.chats_channel_info_region)}: " +
                        stringResource(R.string.chats_channel_info_region_all_regions)
                    rssiLabel = "${stringResource(R.string.tools_live_map_detail_rssi)}: " +
                        stringResource(R.string.tools_live_map_detail_rssi_value, -81)
                    MessageActionsSheet(
                        item = item,
                        onCopy = {},
                        onDelete = {},
                        onDismiss = { dismissedCount += 1 },
                        onReact = {},
                        onOpenPathMap = {},
                        onPathDetailsExpand = { pathExpandCalls += 1 },
                        messageDetails = details,
                    )
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(SETTLE_MS)
        composeRule.waitForIdle()

        val emojiTop = composeRule.onNodeWithContentDescription(moreEmojisLabel)
            .fetchSemanticsNode().boundsInRoot.top
        val copyTop = composeRule.onNodeWithText(copyLabel).fetchSemanticsNode().boundsInRoot.top
        assertTrue(emojiTop < copyTop, "Expected emoji picker ($emojiTop) above copy ($copyTop)")
        composeRule.onNodeWithText("Hello mesh").assertDoesNotExist()
        composeRule.onNodeWithText("Alice").assertDoesNotExist()
        composeRule.onNodeWithText(regionUnscopedLabel).assertExists()
        composeRule.onNodeWithText(rssiLabel).assertExists()

        composeRule.onNodeWithText(pathDetailsLabel).performClick()
        composeRule.mainClock.advanceTimeBy(SETTLE_MS)
        composeRule.waitForIdle()

        assertEquals(0, dismissedCount)
        assertEquals(1, pathExpandCalls)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w392dp-h851dp-mdpi")
    fun messageActionsSheetOpensExpandedOnCompactPhonesSoBottomActionsStayVisible() {
        val messageId = testUuid(22)
        val item = sheetMessageItem(id = messageId, canViewPath = true)
        val details = ChatFixtures.message(
            id = messageId,
            direction = MessageDirection.INCOMING,
        ).copy(
            routeType = RouteType.FLOOD,
            pathLength = 2,
            pathNodes = byteArrayOf(0x11, 0x22),
            snr = 5.0,
            rssi = -81,
        )
        lateinit var deleteLabel: String
        composeRule.mainClock.autoAdvance = false

        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalTimestampFormatter provides JvmTimestampFormatter(
                        Locale.US,
                        ZoneId.of("UTC"),
                        "Unavailable",
                    ),
                ) {
                    deleteLabel = stringResource(R.string.chats_message_action_delete)
                    MessageActionsSheet(
                        item = item,
                        onCopy = {},
                        onDelete = {},
                        onDismiss = {},
                        onReply = {},
                        onSendDm = {},
                        onTranslate = {},
                        onBlockSender = {},
                        onReact = {},
                        onOpenPathMap = {},
                        messageDetails = details,
                    )
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(SETTLE_MS)
        composeRule.waitForIdle()

        val deleteNode = composeRule.onNodeWithText(deleteLabel)
        deleteNode.assertIsDisplayed()
        val deleteBounds = deleteNode.fetchSemanticsNode().boundsInRoot
        assertTrue(
            deleteBounds.bottom <= 851f,
            "Expected Delete action bottom (${deleteBounds.bottom}) within compact viewport height",
        )
    }

    @Test
    fun threadMessageActionsOverlayLoadsPathContactsOnDemand() {
        val messageId = testUuid(19)
        val item = sheetMessageItem(id = messageId, canViewPath = true)
        val details = ChatFixtures.message(
            id = messageId,
            direction = MessageDirection.INCOMING,
            channelID = ChatFixtures.CHANNEL,
        ).copy(
            routeType = RouteType.FLOOD,
            pathLength = 1,
            pathNodes = byteArrayOf(0x44),
        )
        val repeater = testContactDto(
            id = testUuid(20),
            radioID = ChatFixtures.RADIO,
            publicKey = ByteArray(32) { 0x44 },
            name = "Ridge Repeater",
            typeRawValue = ContactType.REPEATER.raw,
        )
        TestRustRuntime(prefix = "mc1-path-overlay-", ioDispatcher = Dispatchers.Unconfined).use { runtime ->
            runBlocking {
                runtime.seedBackup(
                    devices = listOf(
                        seedDevice(ChatFixtures.RADIO, ByteArray(32) { 0x7F }, emptyList()),
                    ),
                    contacts = listOf(repeater),
                )
            }
            val delegateStore = runtime.contactStore
            var contactFetchCount = 0
            var repeaterDiscoveryFetchCount = 0
            var repeatFetchCount = 0
            val countingStore = object : ContactStore by delegateStore {
                override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> {
                    contactFetchCount += 1
                    return delegateStore.fetchContacts(radioID)
                }
            }
            val overlays = ThreadOverlayState().apply { select(item) }
            val dependencies = ChatThreadScreenDependencies(
                radioId = { ChatFixtures.RADIO },
                contactStore = { countingStore },
                fetchMessage = { details },
                fetchRepeats = {
                    repeatFetchCount += 1
                    emptyList<MessageRepeatDto>()
                },
                fetchDiscoveredRepeaters = {
                    repeaterDiscoveryFetchCount += 1
                    emptyList()
                },
            )
            lateinit var pathDetailsLabel: String
            composeRule.mainClock.autoAdvance = false

            composeRule.setContent {
                MaterialTheme {
                    CompositionLocalProvider(
                        LocalTimestampFormatter provides JvmTimestampFormatter(
                            Locale.US,
                            ZoneId.of("UTC"),
                            "Unavailable",
                        ),
                    ) {
                        pathDetailsLabel = stringResource(R.string.chats_message_action_path_and_details)
                        ThreadMessageActionsOverlay(
                            overlays = overlays,
                            selected = item,
                            clipboardCopy = {},
                            actions = idleChatThreadActions(onBack = {}),
                            dependencies = dependencies,
                            youLabel = "You",
                            isNetworkOffline = false,
                        )
                    }
                }
            }
            composeRule.mainClock.advanceTimeBy(SETTLE_MS)
            composeRule.waitForIdle()

            assertEquals(0, contactFetchCount)
            assertEquals(0, repeaterDiscoveryFetchCount)
            assertEquals(0, repeatFetchCount)

            composeRule.onNodeWithText(pathDetailsLabel).performClick()
            composeRule.mainClock.advanceTimeBy(SETTLE_MS)
            composeRule.waitForIdle()

            assertEquals(1, contactFetchCount)
            assertEquals(1, repeaterDiscoveryFetchCount)
            assertEquals(1, repeatFetchCount)
            composeRule.onNodeWithText("Ridge Repeater").assertExists()
        }
    }

    @Test
    fun roomMessageActionsSheetOmitsHeaderAndShowsStatusLabel() {
        val message = roomMessage(
            id = testUuid(21),
            authorName = "Alice",
            text = "Room check",
            isFromSelf = false,
            status = RoomMessageStatus.Received,
        )
        val session = testRoomMembershipDto(radioID = ChatFixtures.RADIO)
        lateinit var copyLabel: String
        lateinit var expectedStatus: String
        composeRule.mainClock.autoAdvance = false

        composeRule.setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalTimestampFormatter provides JvmTimestampFormatter(
                        Locale.US,
                        ZoneId.of("UTC"),
                        "Unavailable",
                    ),
                ) {
                    copyLabel = stringResource(R.string.chats_message_action_copy)
                    expectedStatus = "${stringResource(R.string.chats_message_detail_label_status)}: " +
                        stringResource(R.string.chats_message_status_sent)
                    RoomMessageActionsSheet(
                        message = message,
                        session = session,
                        onAction = {},
                        onDismiss = {},
                    )
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(SETTLE_MS)
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Alice").assertDoesNotExist()
        composeRule.onNodeWithText("Room check").assertDoesNotExist()
        composeRule.onNodeWithText(copyLabel).assertExists()
        composeRule.onNodeWithText(expectedStatus).assertExists()
    }

    private fun sheetMessageItem(id: Uuid, canViewPath: Boolean): MessageItem = MessageItem(
        id = id,
        content = listOf(
            MessageFragment.Text(
                MessageTextPayload(
                    raw = "Hello mesh",
                    formattedText = null,
                    baseColor = BaseColorSlot.INCOMING,
                    isOutgoing = false,
                    currentUserName = "Me",
                ),
            ),
        ),
        envelope = MessageEnvelope(
            messageID = id,
            isOutgoing = false,
            senderName = "Alice",
            senderResolution = NodeNameResolution(displayName = "Alice", matchKind = NodeNameMatchKind.EXACT),
            status = MessageStatus.Received,
            dateEpochSeconds = 1_700_000_000.0,
            containsSelfMention = false,
            mentionSeen = false,
        ),
        footer = MessageFooter(
            showStatusRow = false,
            status = MessageStatus.Received,
            isChannelMessage = false,
            heardRepeats = 0,
            retryAttempt = 0,
            maxRetryAttempts = 0,
            sendCount = 1,
            sendTimeToShowEpochSeconds = 1_700_000_000.0,
            sendTimeWasCorrected = false,
            showHop = false,
            hopCount = 0,
            formattedPath = null,
            regionToShow = null,
        ),
        grouping = GroupingFlags(
            showTimestamp = false,
            showDirectionGap = false,
            showSenderName = false,
            showNewMessagesDivider = false,
        ),
        shouldRequestPreviewFetch = false,
        actionAvailability = MessageActionAvailability(
            canReply = false,
            canCopy = true,
            canSendAgain = false,
            canBlockSender = false,
            canSendDM = false,
            canShowRepeatDetails = false,
            canViewPath = canViewPath,
            canDelete = true,
        ),
    )

    @Test
    fun chatSearchFindBarHandlesBackAndKeyboardShortcuts() = runComposeUiTest {
        lateinit var backInput: DirectNavigationEventInput
        var stepOlderCount = 0
        var stepNewerCount = 0
        var dismissCount = 0
        var showingSheet by mutableStateOf(false)

        setContent {
            val navigationOwner = rememberNavigationEventDispatcherOwner()
            val state = remember(showingSheet) {
                ChatSearchUiState(
                    isActive = true,
                    scopeTitle = "#ops",
                    queryText = "beacon",
                    isShowingResultsSheet = showingSheet,
                )
            }
            MaterialTheme {
                CompositionLocalProvider(LocalNavigationEventDispatcherOwner provides navigationOwner) {
                    DisposableEffect(navigationOwner) {
                        val input = DirectNavigationEventInput().also { backInput = it }
                        navigationOwner.navigationEventDispatcher.addInput(input)
                        onDispose { navigationOwner.navigationEventDispatcher.removeInput(input) }
                    }
                    ChatSearchFindBar(
                        state = state,
                        onQueryChange = {},
                        onStepOlder = { stepOlderCount += 1 },
                        onStepNewer = { stepNewerCount += 1 },
                        onOpenResultsSheet = {},
                        onDismiss = { dismissCount += 1 },
                    )
                }
            }
        }
        waitForIdle()

        onNode(hasSetTextAction()).performKeyInput {
            withKeyDown(Key.CtrlLeft) { pressKey(Key.G) }
            withKeyDown(Key.CtrlLeft) {
                withKeyDown(Key.ShiftLeft) { pressKey(Key.G) }
            }
            pressKey(Key.F3)
            withKeyDown(Key.ShiftLeft) { pressKey(Key.F3) }
        }
        waitForIdle()
        assertEquals(2, stepNewerCount)
        assertEquals(2, stepOlderCount)

        showingSheet = true
        waitForIdle()
        backInput.backCompleted()
        waitForIdle()
        assertEquals(0, dismissCount)

        showingSheet = false
        waitForIdle()
        backInput.backCompleted()
        waitForIdle()
        assertEquals(1, dismissCount)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w392dp-h851dp-mdpi")
    fun chatSearchFindBarStacksFullWidthInputOnCompactPhones() = runComposeUiTest {
        var openSheetCount = 0
        val hits = (1..3).map { index ->
            ConversationSearchHit(
                id = testUuid(index),
                sortDate = 1_700_000_000.0 + index,
                timestamp = 1_700_000_000L + index,
                text = "Live heartbeat update $index",
                senderName = "Maya",
                authorKeyPrefix = null,
                isOutgoing = false,
            )
        }
        lateinit var showResultsDesc: String
        lateinit var matchCounterText: String

        setContent {
            showResultsDesc = stringResource(R.string.chats_search_show_results_list)
            matchCounterText = stringResource(R.string.chats_search_match_position, 1, 3)
            MaterialTheme {
                ChatSearchFindBar(
                    state = ChatSearchUiState(
                        isActive = true,
                        scopeTitle = "MC1Lab",
                        queryText = "heartbeat",
                        hits = hits,
                        currentHitIndex = 0,
                    ),
                    onQueryChange = {},
                    onStepOlder = {},
                    onStepNewer = {},
                    onOpenResultsSheet = { openSheetCount += 1 },
                    onDismiss = {},
                )
            }
        }
        waitForIdle()

        val fieldBounds = onNode(hasSetTextAction()).getUnclippedBoundsInRoot()
        assertTrue(
            fieldBounds.right - fieldBounds.left >= 300.dp,
            "Expected compact Find field width >= 300.dp, got ${fieldBounds.right - fieldBounds.left}",
        )
        onNodeWithText(matchCounterText).assertIsDisplayed()
        onNodeWithContentDescription(showResultsDesc).assertIsDisplayed().performClick()
        waitForIdle()

        assertEquals(1, openSheetCount)
        onNode(hasSetTextAction()).assertIsNotFocused()
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi", fontScale = 1.3f)
    fun chatSearchFindBarHandlesSmallPhoneLargeFontWithoutClippingOrOverlap() {
        val hits = (1..3).map { index ->
            ConversationSearchHit(
                id = testUuid(100 + index),
                sortDate = 1_700_000_000.0 + index,
                timestamp = 1_700_000_000L + index,
                text = "Search hit $index",
                senderName = "Maya",
                authorKeyPrefix = null,
                isOutgoing = false,
            )
        }
        lateinit var showResultsDesc: String
        lateinit var closeDesc: String
        lateinit var matchCounterText: String

        composeRule.setContent {
            showResultsDesc = stringResource(R.string.chats_search_show_results_list)
            closeDesc = stringResource(R.string.chats_common_done)
            matchCounterText = stringResource(R.string.chats_search_match_position, 1, 3)
            MaterialTheme {
                ChatSearchFindBar(
                    state = ChatSearchUiState(
                        isActive = true,
                        scopeTitle = "Emergency Coordination",
                        queryText = "heartbeat",
                        hits = hits,
                        currentHitIndex = 0,
                    ),
                    onQueryChange = {},
                    onStepOlder = {},
                    onStepNewer = {},
                    onOpenResultsSheet = {},
                    onDismiss = {},
                )
            }
        }
        composeRule.waitForIdle()

        val rootBounds = composeRule.onRoot().getUnclippedBoundsInRoot()
        val fieldBounds = composeRule.onNode(hasSetTextAction()).getUnclippedBoundsInRoot()
        val counterBounds = composeRule.onNodeWithText(matchCounterText).getUnclippedBoundsInRoot()
        val resultsBounds = composeRule.onNodeWithContentDescription(showResultsDesc).getUnclippedBoundsInRoot()
        val closeBounds = composeRule.onNodeWithContentDescription(closeDesc).getUnclippedBoundsInRoot()

        assertTrue(fieldBounds.right - fieldBounds.left >= 280.dp)
        assertTrue(fieldBounds.right <= rootBounds.right + 1.dp)
        assertTrue(closeBounds.right <= rootBounds.right + 1.dp)
        assertTrue(fieldBounds.bottom <= resultsBounds.top + 1.dp)
        assertTrue(counterBounds.right <= resultsBounds.left + 1.dp)
        assertTrue(resultsBounds.right <= closeBounds.left + 1.dp)

        val bitmap = composeRule.onRoot().captureToImage()
        assertTrue(bitmap.width > 0 && bitmap.height > 0)
    }

    private companion object {
        const val SETTLE_MS = 1_000L
    }
}
