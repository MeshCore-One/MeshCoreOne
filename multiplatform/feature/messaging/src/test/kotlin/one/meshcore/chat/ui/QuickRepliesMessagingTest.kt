package one.meshcore.chat.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.battery.OCVPreset
import one.meshcore.chat.GroupingFlags
import one.meshcore.chat.MessageActionAvailability
import one.meshcore.chat.MessageEnvelope
import one.meshcore.chat.MessageFooter
import one.meshcore.chat.MessageItem
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.chat.NodeNameResolution
import one.meshcore.core.resources.R
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.quickreplies.QuickRepliesPreferences
import one.meshcore.quickreplies.QuickRepliesStore
import one.meshcore.quickreplies.QuickReplyContext
import one.meshcore.quickreplies.QuickReplyEnvironment
import one.meshcore.quickreplies.QuickReplyPathFormat
import one.meshcore.quickreplies.QuickReplyResolver
import one.meshcore.quickreplies.QuickReplySegment
import one.meshcore.quickreplies.QuickReplyTemplate
import one.meshcore.quickreplies.QuickReplyTemplateKind
import one.meshcore.quickreplies.QuickReplyToken
import one.meshcore.quickreplies.ui.ActionsQuickReplySection
import one.meshcore.quickreplies.ui.QuickReplyStripItem
import one.meshcore.room.roomMessage
import one.meshcore.room.ui.RoomMessageActionsSheet
import one.meshcore.testing.testRoomMembershipDto
import one.meshcore.uitesting.TestLifecycleOwner
import one.meshcore.uitesting.chat.ui.JvmTimestampFormatter
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h915dp-mdpi")
class QuickRepliesMessagingTest {
    @Test
    fun quickMessagesPickerLogicAppliesSearchThresholdAndFilters() {
        assertFalse(QuickMessagesPickerLogic.showsSearch(itemCount = 5))
        assertTrue(QuickMessagesPickerLogic.showsSearch(itemCount = 6))

        val batteryTemplate = QuickReplyTemplate(
            id = Uuid.normalized("11111111-1111-1111-1111-111111111111"),
            kind = QuickReplyTemplateKind.QUICK_MESSAGE,
            segments = listOf(QuickReplySegment.Text("batt "), QuickReplySegment.Token(QuickReplyToken.BATTERY)),
        )
        val regionTemplate = QuickReplyTemplate(
            id = Uuid.normalized("22222222-2222-2222-2222-222222222222"),
            kind = QuickReplyTemplateKind.QUICK_MESSAGE,
            segments = listOf(QuickReplySegment.Text("net "), QuickReplySegment.Token(QuickReplyToken.REGION)),
        )
        val blankTemplate = QuickReplyTemplate(
            id = Uuid.normalized("33333333-3333-3333-3333-333333333333"),
            kind = QuickReplyTemplateKind.QUICK_MESSAGE,
            segments = listOf(QuickReplySegment.Text("   ")),
        )
        val context = QuickReplyContext.standalone(
            QuickReplyEnvironment(hasConnectedRadio = true, region = "#us-west"),
        )
        val items = QuickMessagesPickerLogic.buildItems(
            templates = listOf(batteryTemplate, regionTemplate, blankTemplate),
            context = context,
            format = QuickReplyPathFormat.DEFAULT,
        )
        assertEquals(2, items.size)
        assertEquals(
            QuickReplyResolver.Resolution.Unavailable(QuickReplyToken.BATTERY),
            items[0].resolution,
        )
        assertEquals(
            QuickReplyResolver.Resolution.Resolved("net #us-west"),
            items[1].resolution,
        )
        assertEquals(1, QuickMessagesPickerLogic.filteredItems(items, "US-WEST").size)
    }

    @Test
    fun quickMessagesPickerSheetInsertsResolvedTemplateAndShowsUnavailableReason() = runTest {
        val prefs = InMemoryPreferencesStore()
        val custom = QuickRepliesPreferences(
            templates = listOf(
                QuickReplyTemplate(
                    id = Uuid.normalized("11111111-1111-1111-1111-111111111111"),
                    kind = QuickReplyTemplateKind.QUICK_MESSAGE,
                    segments = listOf(
                        QuickReplySegment.Text("region "),
                        QuickReplySegment.Token(QuickReplyToken.REGION),
                    ),
                ),
                QuickReplyTemplate(
                    id = Uuid.normalized("22222222-2222-2222-2222-222222222222"),
                    kind = QuickReplyTemplateKind.QUICK_MESSAGE,
                    segments = listOf(
                        QuickReplySegment.Text("batt "),
                        QuickReplySegment.Token(QuickReplyToken.BATTERY),
                    ),
                ),
            ),
            pathFormat = QuickReplyPathFormat.DEFAULT,
        )
        prefs.putString(PersistenceKeys.QUICK_REPLIES_PREFERENCES, custom.encodeJson())
        val store = QuickRepliesStore(prefs, backgroundScope)
        runCurrent()

        val context = RuntimeEnvironment.getApplication()
        var inserted: String? = null
        var dismissed = false

        runComposeUiTest {
            setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides TestLifecycleOwner()) {
                    MaterialTheme {
                        QuickMessagesPickerSheet(
                            store = store,
                            effectiveRegionName = "#ops",
                            isRadioConnected = true,
                            battery = BatteryInfo(level = 0),
                            batteryOcvArray = OCVPreset.LI_ION.ocvArray,
                            nodeCoordinate = null,
                            locationService = null,
                            onInsert = { inserted = it },
                            onDismiss = { dismissed = true },
                        )
                    }
                }
            }
            onNodeWithText("region #ops").assertIsDisplayed()
            onNodeWithText(context.getString(R.string.chats_quick_reply_unavailable_battery)).assertIsDisplayed()
            onNodeWithText("region #ops").performClick()
            waitForIdle()
            assertEquals("region #ops", inserted)
            assertTrue(dismissed)
        }
    }

    @Test
    fun messageActionsAndRoomActionsSheetsRenderQuickReplyStrip() = runComposeUiTest {
        val messageId = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
        val item = MessageItem(
            id = messageId,
            envelope = MessageEnvelope(
                messageID = messageId,
                senderName = "Alex",
                senderResolution = NodeNameResolution("Alex", NodeNameMatchKind.EXACT),
                status = MessageStatus.Received,
                dateEpochSeconds = 1_700_000_000.0,
                isOutgoing = false,
                containsSelfMention = false,
                mentionSeen = false,
            ),
            content = emptyList(),
            footer = MessageFooter(
                showStatusRow = false,
                status = MessageStatus.Received,
                isChannelMessage = true,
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
                showTimestamp = true,
                showDirectionGap = false,
                showSenderName = true,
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
        var selectedReply: String? = null
        var customized = false
        var showRoomSheet by mutableStateOf(false)
        val roomMessage = roomMessage(
            id = Uuid.normalized("B0000000-0000-0000-0000-000000000001"),
            isFromSelf = false,
            authorName = "Alex",
        )
        val session = testRoomMembershipDto()
        var roomReply: String? = null

        val timestampFormatter = JvmTimestampFormatter(Locale.US, ZoneId.of("UTC"), "Unavailable")

        setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides TestLifecycleOwner(),
                LocalTimestampFormatter provides timestampFormatter,
            ) {
                MaterialTheme {
                    if (!showRoomSheet) {
                        MessageActionsSheet(
                            item = item,
                            onCopy = {},
                            onDelete = {},
                            onDismiss = {},
                            quickReplyStrip = {
                                ActionsQuickReplySection(
                                    items = listOf(
                                        QuickReplyStripItem(
                                            id = Uuid.normalized("A1E0B4C2-1001-4D8E-9A11-000000000001"),
                                            text = "ack, 2A,BB",
                                        ),
                                    ),
                                    selectedArrivalIndex = 1,
                                    onSelect = { selectedReply = it },
                                    onCustomize = { customized = true },
                                )
                            },
                        )
                    } else {
                        RoomMessageActionsSheet(
                            message = roomMessage,
                            session = session,
                            onAction = {},
                            onDismiss = {},
                            quickReplyStrip = {
                                ActionsQuickReplySection(
                                    items = listOf(
                                        QuickReplyStripItem(
                                            id = Uuid.normalized("A1E0B4C2-1001-4D8E-9A11-000000000001"),
                                            text = "roger",
                                        ),
                                    ),
                                    selectedArrivalIndex = null,
                                    onSelect = { roomReply = it },
                                    onCustomize = {},
                                )
                            },
                        )
                    }
                }
            }
        }
        onNodeWithText("ack, 2A,BB").performClick()
        assertEquals("ack, 2A,BB", selectedReply)
        assertFalse(customized)

        showRoomSheet = true
        waitForIdle()
        onNodeWithText("roger").performClick()
        assertEquals("roger", roomReply)
    }
}
