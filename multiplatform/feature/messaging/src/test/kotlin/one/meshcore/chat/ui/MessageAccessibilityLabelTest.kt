package one.meshcore.chat.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.up
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import one.meshcore.chat.BaseColorSlot
import one.meshcore.chat.GroupingFlags
import one.meshcore.chat.MessageActionAvailability
import one.meshcore.chat.MessageEnvelope
import one.meshcore.chat.MessageFooter
import one.meshcore.chat.MessageFragment
import one.meshcore.chat.MessageItem
import one.meshcore.chat.MessageTextPayload
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.chat.NodeNameResolution
import one.meshcore.core.resources.R
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.RoomMessageStatus
import one.meshcore.remotenode.testUuid
import one.meshcore.room.roomMessage
import one.meshcore.room.ui.RoomMessageDetailsSection
import one.meshcore.room.ui.RoomMessageRow
import one.meshcore.room.ui.roomStatusLabel
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.ui.AppHaptics
import one.meshcore.ui.LocalAppHaptics
import one.meshcore.uitesting.chat.ui.JvmTimestampFormatter
import one.meshcore.uitesting.ui.testing.assertAccessibilityInvariants
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ConversationListTimeTest {
    private val formatter = JvmTimestampFormatter(Locale.US, ZoneId.systemDefault(), "Unavailable")
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.of(2026, 8, 15)
    private val nowSeconds = today.atTime(LocalTime.of(18, 0)).atZone(zone).toEpochSecond()

    @Test
    fun todayIsTheClockTime() {
        val morning = today.atTime(LocalTime.of(10, 30)).atZone(zone).toEpochSecond()
        val stamp = conversationListTime(morning, nowSeconds, formatter = formatter)
        assertIs<ConversationListTime.Clock>(stamp)
        assertTrue(stamp.text.isNotBlank())
    }

    @Test
    fun previousLocalDayIsYesterday() {
        val yesterday = today.minusDays(1).atTime(LocalTime.of(10, 0)).atZone(zone).toEpochSecond()
        assertEquals(ConversationListTime.Yesterday, conversationListTime(yesterday, nowSeconds, formatter = formatter))
    }

    @Test
    fun roomClusterTimeUsesLocalClockNotUtcHours() {
        val local = today.atTime(LocalTime.of(15, 0)).atZone(zone)
        val label = chatMonthDayClockLabel(local.toEpochSecond(), formatter = formatter)
        assertTrue(label.contains(chatClockLabel(local.toEpochSecond().toDouble(), formatter = formatter)))
        val utcHours = local.withZoneSameInstant(java.time.ZoneOffset.UTC).hour
        val utcStamp = utcHours.toString().padStart(2, '0') + ":00"
        if (utcHours != local.hour) {
            assertTrue(utcStamp !in label, "must not print UTC $utcStamp")
        }
    }

    @Test
    fun olderDaysAreMonthAndDayWithoutAYear() {
        val older = today.minusDays(20).atTime(LocalTime.of(10, 0)).atZone(zone).toEpochSecond()
        val stamp = conversationListTime(older, nowSeconds, formatter = formatter)
        val monthDay = assertIs<ConversationListTime.MonthDay>(stamp)
        assertTrue(monthDay.text.isNotBlank())
        assertTrue("2026" !in monthDay.text, "month+day must omit the year")
        assertEquals(chatMonthDayLabel(older, formatter = formatter), monthDay.text)
    }

    @Test
    fun timestampTextUsesClockYesterdayAndMonthDay() {
        val morning = today.atTime(LocalTime.of(10, 30)).atZone(zone).toEpochSecond()
        val yesterday = today.minusDays(1).atTime(LocalTime.of(10, 0)).atZone(zone).toEpochSecond()
        val older = today.minusDays(20).atTime(LocalTime.of(10, 0)).atZone(zone).toEpochSecond()
        val yesterdayWord = "Yesterday"
        val todayStamp = conversationListTime(morning, nowSeconds, formatter = formatter)
        val clock = assertIs<ConversationListTime.Clock>(todayStamp)
        assertEquals(clock.text, conversationTimestampText(todayStamp, yesterdayWord))
        assertEquals(
            yesterdayWord,
            conversationTimestampText(
                conversationListTime(yesterday, nowSeconds, formatter = formatter),
                yesterdayWord,
            ),
        )
        val olderStamp = conversationListTime(older, nowSeconds, formatter = formatter)
        val monthDay = assertIs<ConversationListTime.MonthDay>(olderStamp)
        assertEquals(monthDay.text, conversationTimestampText(olderStamp, yesterdayWord))
    }

    @Test
    fun monthDayLabelIsCalendarMonthAndDayNotADayIndex() {
        val local = today.atTime(LocalTime.of(10, 0)).atZone(zone).toEpochSecond()
        val label = chatMonthDayLabel(local, formatter = formatter)
        assertTrue(label.isNotBlank())
        assertTrue("2026" !in label, "month+day must omit the year")
        val dayIndex = local / 86_400L
        assertTrue("d$dayIndex" !in label, "must not print epoch day-index d$dayIndex")
    }
}

class MessageAccessibilityLabelTest {
    private val strings = MessageAccessibilityStrings(
        unverifiedNicknameSuffix = "(WireName)",
        unverifiedNicknameWarning = "Unverified name match",
        possibleMatch = "Possible match, matched by short prefix",
        status = "Delivered",
        hopCount = "Hop count: 3",
        path = "Routing path: A > B",
        region = "Region EU",
    )

    @Test
    fun outgoingLabelSpeaksTheTextThenTheDeliveryStatus() {
        val label = messageAccessibilityLabel(item(text = "on my way", outgoing = true), strings)
        assertEquals("on my way, Delivered", label)
    }

    @Test
    fun incomingLabelAppendsHopPathAndRegionInOrder() {
        val item = item(
            text = "roger",
            outgoing = false,
            footer = footer(
                outgoing = false,
                showHop = true,
                hopCount = 3,
                formattedPath = "A > B",
                regionToShow = "EU",
            ),
        )
        assertEquals("roger, Hop count: 3, Routing path: A > B, Region EU", messageAccessibilityLabel(item, strings))
    }

    @Test
    fun incomingLabelOmitsRoutingSlotsThatHaveNothingToSay() {
        val item = item(text = "roger", outgoing = false, footer = footer(outgoing = false))
        assertEquals("roger", messageAccessibilityLabel(item, strings))
    }

    @Test
    fun outgoingLabelNeverSpeaksIncomingRoutingMetadata() {
        val item = item(
            text = "on my way",
            outgoing = true,
            footer = footer(
                outgoing = true,
                showHop = true,
                hopCount = 3,
                formattedPath = "A > B",
                regionToShow = "EU",
            ),
        )
        val label = messageAccessibilityLabel(item, strings)
        assertEquals("on my way, Delivered", label)
        assertTrue("Hop count" !in label, "an outgoing bubble has no inbound hop count to speak")
    }

    @Test
    fun channelSenderLeadsTheLabel() {
        val item = item(
            text = "net check",
            outgoing = false,
            senderName = "Alice",
            footer = footer(outgoing = false, isChannel = true),
        )
        assertEquals("Alice: net check", messageAccessibilityLabel(item, strings))
    }

    @Test
    fun unverifiedNicknameSpeaksTheWireNameAndTheWarning() {
        val item = item(
            text = "net check",
            outgoing = false,
            senderName = "WireName",
            resolution = NodeNameResolution(
                displayName = "WireName",
                matchKind = NodeNameMatchKind.EXACT,
                unverifiedNickname = "Alice",
            ),
            footer = footer(outgoing = false, isChannel = true),
        )
        assertEquals(
            "Alice (WireName): Unverified name match, net check",
            messageAccessibilityLabel(item, strings),
        )
    }

    @Test
    fun prefixMatchedSenderIsMarkedAsAGuess() {
        val item = item(
            text = "net check",
            outgoing = false,
            senderName = "Alice",
            resolution = NodeNameResolution(displayName = "Alice", matchKind = NodeNameMatchKind.FALLBACK),
            footer = footer(outgoing = false, isChannel = true),
        )
        assertEquals(
            "Alice: Possible match, matched by short prefix, net check",
            messageAccessibilityLabel(item, strings),
        )
    }

    @Test
    fun showingTranslationSpeaksTheTranslatedBody() {
        val item = item(text = "bonjour tout le monde", outgoing = false)
        assertEquals(
            "Translated: Hello everyone",
            messageAccessibilityLabel(item, strings, spokenBody = "Translated: Hello everyone"),
        )
    }

    @Test
    fun directMessageNeverLeadsWithASenderName() {
        val item = item(text = "roger", outgoing = false, senderName = "Alice", footer = footer(outgoing = false))
        assertEquals("roger", messageAccessibilityLabel(item, strings))
    }

    private fun item(
        text: String,
        outgoing: Boolean,
        senderName: String = "",
        resolution: NodeNameResolution = NodeNameResolution(senderName, NodeNameMatchKind.EXACT),
        footer: MessageFooter = footer(outgoing = outgoing),
    ): MessageItem = MessageItem(
        id = ChatFixtures.freshUuid(),
        envelope = MessageEnvelope(
            messageID = ChatFixtures.freshUuid(),
            isOutgoing = outgoing,
            senderName = senderName,
            senderResolution = resolution,
            status = footer.status,
            dateEpochSeconds = ChatFixtures.BASE_EPOCH_SECONDS,
            containsSelfMention = false,
            mentionSeen = false,
        ),
        content = listOf(
            MessageFragment.Text(
                MessageTextPayload(
                    raw = text,
                    formattedText = null,
                    baseColor = if (outgoing) BaseColorSlot.OUTGOING else BaseColorSlot.INCOMING,
                    isOutgoing = outgoing,
                    currentUserName = "Me",
                ),
            ),
        ),
        footer = footer,
        grouping = GroupingFlags(
            showTimestamp = false,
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

    @Suppress("LongParameterList")
    private fun footer(
        outgoing: Boolean,
        isChannel: Boolean = false,
        showHop: Boolean = false,
        hopCount: Int = 0,
        formattedPath: String? = null,
        regionToShow: String? = null,
    ): MessageFooter = MessageFooter(
        showStatusRow = outgoing,
        status = if (outgoing) MessageStatus.DM_DELIVERED else MessageStatus.Received,
        isChannelMessage = isChannel,
        heardRepeats = 0,
        retryAttempt = 0,
        maxRetryAttempts = 0,
        sendCount = 1,
        sendTimeToShowEpochSeconds = null,
        sendTimeWasCorrected = false,
        showHop = showHop,
        hopCount = hopCount,
        formattedPath = formattedPath,
        regionToShow = regionToShow,
    )
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class MessageActionDateTimeTest {
    private val formatter = JvmTimestampFormatter(Locale.GERMANY, ZoneId.of("UTC"), "Unavailable")

    @Test
    fun incomingChatDetailsIncludeSeconds() = runComposeUiTest {
        val message = ChatFixtures.message(
            direction = MessageDirection.INCOMING,
            timestamp = SENT_EPOCH,
            createdAt = RECEIVED_EPOCH.toDouble(),
            timestampCorrected = true,
            senderTimestamp = ORIGINAL_EPOCH,
        )
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalTimestampFormatter provides formatter) {
                    ChatMessageDetailsSection(message = message)
                }
            }
        }
        waitForIdle()
        val descriptions = detailDescriptions()
        assertTrue(descriptions.any { it.contains(SENT_CLOCK) }, "Sent clock missing. Saw $descriptions")
        assertTrue(descriptions.any { it.contains(ORIGINAL_CLOCK) }, "Original clock missing. Saw $descriptions")
        assertTrue(descriptions.any { it.contains(RECEIVED_CLOCK) }, "Received clock missing. Saw $descriptions")
    }

    @Test
    fun incomingRoomDetailsIncludeSeconds() = runComposeUiTest {
        val message = roomMessage(
            id = testUuid(1),
            timestamp = SENT_EPOCH,
            isFromSelf = false,
        ).copy(createdAt = RECEIVED_EPOCH.toDouble())
        setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalTimestampFormatter provides formatter) {
                    RoomMessageDetailsSection(message = message)
                }
            }
        }
        waitForIdle()
        val descriptions = detailDescriptions()
        assertTrue(descriptions.any { it.contains(SENT_CLOCK) }, "Sent clock missing. Saw $descriptions")
        assertTrue(descriptions.any { it.contains(RECEIVED_CLOCK) }, "Received clock missing. Saw $descriptions")
    }

    private fun ComposeUiTest.detailDescriptions(): List<String> =
        onAllNodes(HAS_CONTENT_DESCRIPTION, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .map { node -> node.config[SemanticsProperties.ContentDescription].joinToString() }

    private companion object {
        val SENT_EPOCH = Instant.parse("2026-08-15T20:13:07Z").epochSecond
        val ORIGINAL_EPOCH = Instant.parse("2026-08-15T20:13:04Z").epochSecond
        val RECEIVED_EPOCH = Instant.parse("2026-08-15T20:13:11Z").epochSecond
        const val SENT_CLOCK = "20:13:07"
        const val ORIGINAL_CLOCK = "20:13:04"
        const val RECEIVED_CLOCK = "20:13:11"
        val HAS_CONTENT_DESCRIPTION = SemanticsMatcher("has content description") { node ->
            node.config.contains(SemanticsProperties.ContentDescription)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class MessageBubbleLongPressUiTest {
    @Test
    fun clickRunsTheClickAndNotTheLongPress() {
        runComposeUiTest {
            val haptic = RecordingHaptic()
            var clicks = 0
            var longPresses = 0
            setContent {
                ProductionBubble(
                    haptic = haptic,
                    onClick = { clicks += 1 },
                    onLongPress = { longPresses += 1 },
                )
            }
            onNodeWithTag(BUBBLE_TAG).performClick()
            assertEquals(1, clicks)
            assertEquals(0, longPresses)
            assertEquals(0, haptic.longPressCount)
        }
    }

    @Test
    fun longPressRunsTheActionAndHaptic() {
        runComposeUiTest {
            val haptic = RecordingHaptic()
            var clicks = 0
            var longPresses = 0
            setContent {
                ProductionBubble(
                    haptic = haptic,
                    onClick = { clicks += 1 },
                    onLongPress = { longPresses += 1 },
                )
            }
            onNodeWithTag(BUBBLE_TAG).performTouchInput { longClick() }
            assertEquals(0, clicks)
            assertEquals(1, longPresses)
            assertEquals(1, haptic.longPressCount)
        }
    }

    @Test
    fun heldPressWaitsThenScalesWithoutTintingTheBubble() {
        runComposeUiTest {
            mainClock.autoAdvance = false
            setContent {
                ProductionBubble(haptic = RecordingHaptic(), onClick = {}, onLongPress = {})
            }
            mainClock.advanceTimeByFrame()
            assertBubblePixels(scaled = false)

            onNodeWithTag(BUBBLE_TAG).performTouchInput { down(center) }
            mainClock.advanceTimeBy(PRESS_BEFORE_DELAY_MS)
            assertBubblePixels(scaled = false)

            mainClock.advanceTimeBy(PRESS_UNTIL_SETTLED_MS)
            assertBubblePixels(scaled = true)
            onNodeWithTag(BUBBLE_TAG).performTouchInput { up() }
        }
    }

    @Test
    fun reduceMotionSnapsTheScaleBeforeTheTapDelay() {
        runComposeUiTest {
            mainClock.autoAdvance = false
            setContent {
                ReduceMotionBubble(onLongPress = {})
            }
            mainClock.advanceTimeByFrame()
            onNodeWithTag(BUBBLE_TAG).performTouchInput { down(center) }
            mainClock.advanceTimeBy(PRESS_BEFORE_DELAY_MS)
            assertBubblePixels(scaled = true)
            onNodeWithTag(BUBBLE_TAG).performTouchInput { up() }
        }
    }

    @Test
    fun failedOutgoingAndAmbiguousIncomingBubblesMeetTouchTargetAndCustomActionAccessibility() {
        runComposeUiTest {
            lateinit var trustActionLabel: String
            lateinit var regionActionLabel: String
            val failedItem = MessageItem(
                id = testUuid(10),
                content = listOf(
                    MessageFragment.Text(
                        MessageTextPayload(
                            raw = "Retry me",
                            formattedText = null,
                            baseColor = BaseColorSlot.OUTGOING,
                            isOutgoing = true,
                            currentUserName = "Me",
                        ),
                    ),
                ),
                envelope = MessageEnvelope(
                    messageID = testUuid(10),
                    isOutgoing = true,
                    senderName = "Me",
                    senderResolution = NodeNameResolution(displayName = "Me", matchKind = NodeNameMatchKind.EXACT),
                    status = MessageStatus.DM_FAILED,
                    dateEpochSeconds = 1_700_000_000.0,
                    containsSelfMention = false,
                    mentionSeen = false,
                ),
                footer = MessageFooter(
                    showStatusRow = true,
                    status = MessageStatus.DM_FAILED,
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
            val incomingAmbiguous = MessageItem(
                id = testUuid(11),
                content = listOf(
                    MessageFragment.Text(
                        MessageTextPayload(
                            raw = "Channel check",
                            formattedText = null,
                            baseColor = BaseColorSlot.INCOMING,
                            isOutgoing = false,
                            currentUserName = "Me",
                        ),
                    ),
                ),
                envelope = MessageEnvelope(
                    messageID = testUuid(11),
                    isOutgoing = false,
                    senderName = "AliceWire",
                    senderResolution = NodeNameResolution(
                        displayName = "AliceWire",
                        matchKind = NodeNameMatchKind.EXACT,
                        unverifiedNickname = "AliceNick",
                    ),
                    status = MessageStatus.Received,
                    dateEpochSeconds = 1_700_000_010.0,
                    containsSelfMention = false,
                    mentionSeen = false,
                ),
                footer = MessageFooter(
                    showStatusRow = false,
                    status = MessageStatus.Received,
                    isChannelMessage = true,
                    heardRepeats = 0,
                    retryAttempt = 0,
                    maxRetryAttempts = 0,
                    sendCount = 1,
                    sendTimeToShowEpochSeconds = 1_700_000_010.0,
                    sendTimeWasCorrected = false,
                    showHop = false,
                    hopCount = 0,
                    formattedPath = null,
                    regionToShow = "EU",
                    regionMatchNames = listOf("EU-West", "EU-Central"),
                ),
                grouping = GroupingFlags(
                    showTimestamp = false,
                    showDirectionGap = false,
                    showSenderName = true,
                    showNewMessagesDivider = false,
                ),
                shouldRequestPreviewFetch = false,
                actionAvailability = MessageActionAvailability(
                    canReply = true,
                    canCopy = true,
                    canSendAgain = false,
                    canBlockSender = false,
                    canSendDM = false,
                    canShowRepeatDetails = false,
                    canViewPath = false,
                    canDelete = true,
                ),
            )
            setContent {
                MaterialTheme {
                    CompositionLocalProvider(
                        LocalTimestampFormatter provides
                            JvmTimestampFormatter(Locale.US, ZoneId.of("UTC"), "Unavailable"),
                    ) {
                        trustActionLabel = stringResource(R.string.android_chat_action_sender_trust_info)
                        regionActionLabel = stringResource(R.string.android_chat_action_region_help)
                        androidx.compose.foundation.layout.Column {
                            ChatMessageBubble(item = failedItem, onRetry = {})
                            ChatMessageBubble(item = incomingAmbiguous, onRetry = {})
                        }
                    }
                }
            }
            waitForIdle()
            assertAccessibilityInvariants()

            val unmergedClickables = onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick),
                useUnmergedTree = true,
            ).fetchSemanticsNodes()
            assertTrue(unmergedClickables.isNotEmpty())
            val minPx = with(density) { 48.dp.toPx() } - 0.5f
            for (clickableNode in unmergedClickables) {
                assertTrue(
                    clickableNode.boundsInRoot.width >= minPx && clickableNode.boundsInRoot.height >= minPx,
                    "Touch target too small: ${clickableNode.boundsInRoot}",
                )
            }
            val customActionLabels = onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions),
                useUnmergedTree = true,
            ).fetchSemanticsNodes().flatMap { node ->
                node.config[SemanticsActions.CustomActions].map { it.label }
            }
            assertTrue(trustActionLabel in customActionLabels, "Missing $trustActionLabel in $customActionLabels")
            assertTrue(regionActionLabel in customActionLabels, "Missing $regionActionLabel in $customActionLabels")
        }
    }

    @Test
    fun roomOutgoingSentStatusAnnouncesSentNotDelivered() = runComposeUiTest {
        assertEquals(R.string.chats_message_status_sent, RoomMessageStatus.SENT.roomStatusLabel())
        assertEquals(
            R.string.remotenodes_remote_nodes_room_message_status_sending_label,
            RoomMessageStatus.PENDING.roomStatusLabel(),
        )
        assertEquals(
            R.string.remotenodes_remote_nodes_room_message_status_failed_label,
            RoomMessageStatus.FAILED.roomStatusLabel(),
        )
        val sentMsg = roomMessage(
            id = testUuid(301),
            text = "Sent post",
            isFromSelf = true,
            status = RoomMessageStatus.SENT,
        )
        val pendingMsg = roomMessage(
            id = testUuid(302),
            text = "Pending post",
            isFromSelf = true,
            status = RoomMessageStatus.PENDING,
        )
        lateinit var sentLabel: String
        lateinit var deliveredLabel: String
        lateinit var sendingLabel: String
        setContent {
            MaterialTheme {
                CompositionLocalProvider(
                    LocalTimestampFormatter provides
                        JvmTimestampFormatter(Locale.US, ZoneId.of("UTC"), "Unavailable"),
                ) {
                    sentLabel = stringResource(R.string.chats_message_status_sent)
                    sendingLabel = stringResource(
                        R.string.remotenodes_remote_nodes_room_message_status_sending_label,
                    )
                    deliveredLabel = stringResource(
                        R.string.remotenodes_remote_nodes_room_message_status_delivered_label,
                    )
                    androidx.compose.foundation.layout.Column {
                        RoomMessageRow(
                            message = sentMsg,
                            showTimestamp = false,
                            showSenderName = false,
                            showAvatar = false,
                            onRetry = {},
                            onLongPress = {},
                            onLinkTap = {},
                            localNodeName = "Me",
                            translationPhase = null,
                            onTranslate = {},
                        )
                        RoomMessageRow(
                            message = pendingMsg,
                            showTimestamp = false,
                            showSenderName = false,
                            showAvatar = false,
                            onRetry = {},
                            onLongPress = {},
                            onLinkTap = {},
                            localNodeName = "Me",
                            translationPhase = null,
                            onTranslate = {},
                        )
                    }
                }
            }
        }
        waitForIdle()

        val descriptions = onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription),
            useUnmergedTree = false,
        ).fetchSemanticsNodes().flatMap { node ->
            node.config[SemanticsProperties.ContentDescription]
        }
        val sentDesc = descriptions.firstOrNull { it.contains("Sent post") }
        val pendingDesc = descriptions.firstOrNull { it.contains("Pending post") }
        assertTrue(sentDesc != null && sentDesc.contains(sentLabel), "Expected '$sentLabel' in $sentDesc")
        assertFalse(sentDesc.contains(deliveredLabel), "SENT must never announce '$deliveredLabel': $sentDesc")
        assertTrue(
            pendingDesc != null && pendingDesc.contains(sendingLabel),
            "Expected '$sendingLabel' in $pendingDesc",
        )
    }

    @Test
    fun failedDirectMessageStatusLabelIncludesNoReceiptAndRepeatCount() = runComposeUiTest {
        fun failedFooter(heardRepeats: Int, isChannelMessage: Boolean = false) = MessageFooter(
            showStatusRow = true,
            status = MessageStatus.failedFor(isChannelMessage),
            isChannelMessage = isChannelMessage,
            heardRepeats = heardRepeats,
            retryAttempt = 0,
            maxRetryAttempts = 0,
            sendCount = 1,
            sendTimeToShowEpochSeconds = null,
            sendTimeWasCorrected = false,
            showHop = false,
            hopCount = 0,
            formattedPath = null,
            regionToShow = null,
        )
        lateinit var pluralLabel: String
        lateinit var singularLabel: String
        lateinit var zeroRepeatsLabel: String
        lateinit var channelLabel: String
        setContent {
            MaterialTheme {
                pluralLabel = statusAccessibilityLabel(failedFooter(heardRepeats = 3))
                singularLabel = statusAccessibilityLabel(failedFooter(heardRepeats = 1))
                zeroRepeatsLabel = statusAccessibilityLabel(failedFooter(heardRepeats = 0))
                channelLabel = statusAccessibilityLabel(failedFooter(heardRepeats = 3, isChannelMessage = true))
            }
        }
        waitForIdle()
        assertEquals("Failed • No receipt • 3 repeats", pluralLabel)
        assertEquals("Failed • No receipt • 1 repeat", singularLabel)
        assertEquals("Failed", zeroRepeatsLabel)
        assertEquals("Failed", channelLabel)
    }

    private fun ComposeUiTest.assertBubblePixels(scaled: Boolean) {
        val pixels = onNodeWithTag(FRAME_TAG).captureToImage().toPixelMap()
        val corner = pixels[0, 0]
        val center = pixels[pixels.width / 2, pixels.height / 2]
        assertEquals(1f, center.red)
        assertEquals(0f, center.green)
        assertEquals(0f, center.blue)
        assertEquals(1f, center.alpha)
        if (scaled) {
            assertTrue(corner.blue > SCALED_CORNER_MIN_BACKDROP)
            assertEquals(0f, corner.green)
        } else {
            assertEquals(1f, corner.red)
            assertEquals(0f, corner.blue)
            assertEquals(1f, corner.alpha)
        }
    }
}

private const val FRAME_TAG = "frame"
private const val BUBBLE_TAG = "bubble"
private const val PRESS_BEFORE_DELAY_MS = 60L
private const val PRESS_UNTIL_SETTLED_MS = 1_000L
private const val SCALED_CORNER_MIN_BACKDROP = 0.5f
private val BubbleSize = 100.dp

@Composable
private fun ProductionBubble(haptic: HapticFeedback, onClick: () -> Unit, onLongPress: () -> Unit) {
    CompositionLocalProvider(LocalAppHaptics provides AppHaptics(haptic)) {
        MaterialTheme {
            Box(Modifier.size(BubbleSize).background(Color.Blue).testTag(FRAME_TAG)) {
                Box(
                    Modifier
                        .messageBubbleLongPress(onLongPress = onLongPress, onClick = onClick)
                        .testTag(BUBBLE_TAG)
                        .size(BubbleSize)
                        .background(Color.Red),
                )
            }
        }
    }
}

@Composable
private fun ReduceMotionBubble(onLongPress: () -> Unit) {
    CompositionLocalProvider(LocalAppHaptics provides AppHaptics(RecordingHaptic())) {
        MaterialTheme {
            Box(Modifier.size(BubbleSize).background(Color.Blue).testTag(FRAME_TAG)) {
                Box(
                    Modifier
                        .messageBubblePressFeedback(
                            onLongPress = onLongPress,
                            onClick = {},
                            role = null,
                            reduceMotion = true,
                        )
                        .testTag(BUBBLE_TAG)
                        .size(BubbleSize)
                        .background(Color.Red),
                )
            }
        }
    }
}

private class RecordingHaptic : HapticFeedback {
    var longPressCount: Int = 0

    override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
        if (hapticFeedbackType == HapticFeedbackType.LongPress) {
            longPressCount += 1
        }
    }
}
