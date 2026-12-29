package one.meshcore.notification

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import one.meshcore.app.AppLifecycleController
import one.meshcore.app.AutoReconnectDecision
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.battery.BatteryDisplay
import one.meshcore.chat.ChannelMessageNotice
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.RoomMessageNotice
import one.meshcore.connection.RadioConnectionState
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.testing.testContactDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationForegroundSuppressionTest {
    @Test
    fun `a backgrounded app notifies for the DM still on screen`() = runTest {
        val app = ForegroundHarness(this)
        app.coordinator.setActiveContact(NotificationFixtures.CONTACT)
        app.background()

        app.postDirect()

        assertEquals(1, app.poster.directPosts.size)
    }

    @Test
    fun `a backgrounded app notifies for the channel still on screen`() = runTest {
        val app = ForegroundHarness(this)
        app.coordinator.setActiveChannel(NotificationFixtures.RADIO, NotificationFixtures.CHANNEL)
        app.background()

        app.postChannel()

        assertEquals(1, app.poster.channelPosts.size)
    }

    @Test
    fun `a backgrounded app notifies for the room still on screen`() = runTest {
        val app = ForegroundHarness(this)
        app.coordinator.setActiveRoom(SESSION)
        app.background()

        app.postRoom()

        assertEquals(1, app.poster.roomPosts.size)
    }

    @Test
    fun `returning to the foreground suppresses the DM again without re-claiming it`() = runTest {
        val app = ForegroundHarness(this)
        app.coordinator.setActiveContact(NotificationFixtures.CONTACT)
        app.background()
        app.postDirect()
        assertEquals(1, app.poster.directPosts.size)

        app.foreground()
        app.postDirect()

        assertEquals(1, app.poster.directPosts.size)
    }

    @Test
    fun `returning to the foreground suppresses the channel again without re-claiming it`() = runTest {
        val app = ForegroundHarness(this)
        app.coordinator.setActiveChannel(NotificationFixtures.RADIO, NotificationFixtures.CHANNEL)
        app.background()
        app.postChannel()
        assertEquals(1, app.poster.channelPosts.size)

        app.foreground()
        app.postChannel()

        assertEquals(1, app.poster.channelPosts.size)
    }

    @Test
    fun `returning to the foreground suppresses the room again without re-claiming it`() = runTest {
        val app = ForegroundHarness(this)
        app.coordinator.setActiveRoom(SESSION)
        app.background()
        app.postRoom()
        assertEquals(1, app.poster.roomPosts.size)

        app.foreground()
        app.postRoom()

        assertEquals(1, app.poster.roomPosts.size)
    }

    @Test
    fun `a foreground app suppresses the thread on screen`() = runTest {
        val app = ForegroundHarness(this)
        app.foreground()
        app.coordinator.setActiveContact(NotificationFixtures.CONTACT)

        app.postDirect()

        assertTrue(app.poster.directPosts.isEmpty())
    }

    @Test
    fun `a backgrounded app still honors the mute gate`() = runTest {
        val app = ForegroundHarness(this)
        app.coordinator.setActiveContact(NotificationFixtures.CONTACT)
        app.background()

        app.coordinator.postDirectMessage(
            NotificationFixtures.contact(isMuted = true),
            "hi",
            NotificationFixtures.CONTACT,
            hasSelfMention = false,
        )

        assertTrue(app.poster.directPosts.isEmpty())
    }

    private class ForegroundHarness(scope: CoroutineScope) {
        val poster = RecordingPoster()
        val coordinator = NotificationCoordinator(
            poster = poster,
            activeConversation = ActiveConversationState(),
            scope = scope,
            now = { NotificationFixtures.NOW_SECONDS },
        )
        private val lifecycle = AppLifecycleController(
            scope = scope,
            onActivate = { AutoReconnectDecision.NOTHING_TO_RECONNECT },
            onForeground = {},
            onBackground = {},
            onForegroundChanged = { coordinator.isForeground = it },
        )

        fun foreground() = lifecycle.onEnterForeground()

        fun background() = lifecycle.onEnterBackground()

        suspend fun postDirect() = coordinator.postDirectMessage(
            NotificationFixtures.contact(),
            "hi",
            NotificationFixtures.CONTACT,
            hasSelfMention = false,
        )

        suspend fun postChannel() = coordinator.postChannelMessage(
            ChannelMessageNotice(
                channel = NotificationFixtures.channel(id = NotificationFixtures.CHANNEL),
                channelID = NotificationFixtures.CHANNEL,
                radioID = NotificationFixtures.RADIO,
                senderNodeName = "Bob",
                text = "status?",
                messageID = NotificationFixtures.CONTACT,
                hasSelfMention = false,
            ),
        )

        suspend fun postRoom() = coordinator.postRoomMessage(
            RoomMessageNotice(
                roomName = "Ops",
                sessionID = SESSION,
                senderName = "Bob",
                text = "status?",
                messageID = NotificationFixtures.CONTACT,
                notificationLevel = NotificationLevel.ALL,
            ),
        )
    }

    private companion object {
        val SESSION: Uuid = Uuid.normalized("DDDDDDDD-DDDD-DDDD-DDDD-DDDDDDDDDDDD")
    }
}

class NotificationGateTest {
    @Test
    fun `direct posts when not muted and not active`() {
        assertTrue(NotificationGate.shouldPostDirect(isMuted = false, isActiveConversation = false))
    }

    @Test
    fun `direct is suppressed when muted`() {
        assertFalse(NotificationGate.shouldPostDirect(isMuted = true, isActiveConversation = false))
    }

    @Test
    fun `direct is suppressed for the active conversation`() {
        assertFalse(NotificationGate.shouldPostDirect(isMuted = false, isActiveConversation = true))
    }

    @Test
    fun `reaction is suppressed for the open thread`() {
        assertTrue(NotificationGate.shouldPostReaction(isActiveConversation = false))
        assertFalse(NotificationGate.shouldPostReaction(isActiveConversation = true))
    }

    @Test
    fun `channel level all posts regardless of mention`() {
        assertTrue(post(NotificationLevel.ALL, hasSelfMention = false))
        assertTrue(post(NotificationLevel.ALL, hasSelfMention = true))
    }

    @Test
    fun `channel level mentionsOnly posts only on a self-mention`() {
        assertFalse(post(NotificationLevel.MENTIONS_ONLY, hasSelfMention = false))
        assertTrue(post(NotificationLevel.MENTIONS_ONLY, hasSelfMention = true))
    }

    @Test
    fun `channel level muted never posts`() {
        assertFalse(post(NotificationLevel.MUTED, hasSelfMention = false))
        assertFalse(post(NotificationLevel.MUTED, hasSelfMention = true))
    }

    @Test
    fun `channel is suppressed for the active conversation even at level all`() {
        assertFalse(post(NotificationLevel.ALL, hasSelfMention = true, isActiveConversation = true))
    }

    @Test
    fun `phantom channel never posts at any level`() {
        NotificationLevel.entries.forEach { level ->
            assertFalse(
                NotificationGate.shouldPostChannel(
                    level = level,
                    hasSelfMention = true,
                    isActiveConversation = false,
                    channelResolved = false,
                ),
                "unresolved slot must not post at $level",
            )
        }
    }

    @Test
    fun `full channel matrix`() {
        assertEquals(true, post(NotificationLevel.ALL, hasSelfMention = false, isActiveConversation = false))
        assertEquals(false, post(NotificationLevel.ALL, hasSelfMention = false, channelResolved = false))
        assertEquals(true, post(NotificationLevel.MENTIONS_ONLY, hasSelfMention = true))
        assertEquals(false, post(NotificationLevel.MENTIONS_ONLY, hasSelfMention = true, isActiveConversation = true))
    }

    private fun post(
        level: NotificationLevel,
        hasSelfMention: Boolean,
        isActiveConversation: Boolean = false,
        channelResolved: Boolean = true,
    ): Boolean = NotificationGate.shouldPostChannel(level, hasSelfMention, isActiveConversation, channelResolved)
}

class NotificationTapRoutingTest {
    @Test
    fun channelTapUsesTheNotificationRadioEvenWhenAnotherRadioIsConnected() {
        val notificationRadio = Uuid.normalized(RADIO_A)
        val otherRadio = Uuid.normalized(RADIO_B)
        val channels = listOf(
            channel(id = Uuid.normalized(CHANNEL_A), radio = notificationRadio, slotIndex = 2),
            channel(id = Uuid.normalized(CHANNEL_B), radio = otherRadio, slotIndex = 2),
        )
        val id = channelRowIdForNotification(
            channelsOnNotificationRadio = channels.filter { it.radioID == notificationRadio },
            channelID = Uuid.normalized(CHANNEL_A),
        )
        assertEquals(Uuid.normalized(CHANNEL_A), id)
    }

    @Test
    fun channelTapReturnsNullWhenThatRadioHasNoMatchingChannel() {
        val radio = Uuid.normalized(RADIO_A)
        val channels = listOf(channel(id = Uuid.normalized(CHANNEL_A), radio = radio, slotIndex = 0))
        assertNull(channelRowIdForNotification(channels, channelID = Uuid.normalized(CHANNEL_B)))
    }

    @Test
    fun markReadDmUsesTheContactPartitionWithoutALiveRadio() {
        val contactId = Uuid.normalized(CONTACT_A)
        val contactRadio = Uuid.normalized(RADIO_A)
        val conversation = markReadChatConversation(
            ConversationTarget.Direct(contactId),
            contactRadioId = contactRadio,
        )
        assertEquals(ChatConversationID.dm(contactRadio, contactId), conversation)
        assertNull(
            markReadChatConversation(ConversationTarget.Direct(contactId), contactRadioId = null),
            "a missing contact row cannot invent a radio the way last-radio would",
        )
    }

    @Test
    fun markReadChannelUsesTheNotificationRadioWhenLastRadioIsNull() {
        val radio = Uuid.normalized(RADIO_B)
        val channelId = Uuid.normalized(CHANNEL_A)
        val conversation = markReadChatConversation(
            ConversationTarget.Channel(radio, channelID = channelId),
            contactRadioId = null,
        )
        assertEquals(ChatConversationID.channel(radio, channelId), conversation)
    }

    private fun channel(id: Uuid, radio: Uuid, slotIndex: Int?): ChannelDto = ChannelDto(
        id = id,
        radioID = radio,
        name = "ch${slotIndex ?: "x"}",
        secret = ByteArray(SECRET_BYTES),
        isEnabled = true,
        unreadCount = 0,
        slotIndex = slotIndex,
    )

    private companion object {
        const val RADIO_A = "AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA"
        const val RADIO_B = "BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB"
        const val CHANNEL_A = "C0000000-0000-0000-0000-00000000000A"
        const val CHANNEL_B = "C0000000-0000-0000-0000-00000000000B"
        const val CONTACT_A = "D0000000-0000-0000-0000-00000000000A"
        const val SECRET_BYTES = 16
    }
}

class QuickReplySendTest {
    private val radio = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
    private val other = Uuid.normalized("BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB")
    private val contactId = Uuid.normalized("CCCCCCCC-CCCC-CCCC-CCCC-CCCCCCCCCCCC")
    private val channelId = Uuid.normalized("EEEEEEEE-EEEE-EEEE-EEEE-EEEEEEEEEEEE")

    @Test
    fun directReplyAwaitsTheRadioSend() = runTest {
        val sent = mutableListOf<String>()
        val entered = CompletableDeferred<Unit>()
        val accepted = CompletableDeferred<Unit>()
        val reply = async {
            sendQuickReplyOnRadio(
                target = ConversationTarget.Direct(contactId),
                fetchContact = { id ->
                    assertEquals(contactId, id)
                    contact(radio)
                },
                fetchChannel = { error("channel lookup") },
                isConnectionReady = { it == radio },
                sendDirect = {
                    entered.complete(Unit)
                    accepted.await()
                    sent += it.name
                },
                sendChannel = { error("channel") },
            )
        }
        entered.await()
        assertFalse(reply.isCompleted)
        assertEquals(emptyList(), sent)
        accepted.complete(Unit)
        assertTrue(reply.await())
        assertEquals(listOf("Alice"), sent)
    }

    @Test
    fun missingContactDoesNotSend() = runTest {
        val ok = sendQuickReplyOnRadio(
            target = ConversationTarget.Direct(contactId),
            fetchContact = { null },
            fetchChannel = { error("channel lookup") },
            isConnectionReady = { it == radio },
            sendDirect = { error("direct") },
            sendChannel = { error("channel") },
        )
        assertFalse(ok)
    }

    @Test
    fun channelReplyAwaitsTheRadioSend() = runTest {
        val sent = mutableListOf<Pair<Uuid, Uuid>>()
        val entered = CompletableDeferred<Unit>()
        val accepted = CompletableDeferred<Unit>()
        val reply = async {
            sendQuickReplyOnRadio(
                target = ConversationTarget.Channel(radio, channelId),
                fetchContact = { error("contact lookup") },
                fetchChannel = { id ->
                    assertEquals(channelId, id)
                    channel(radio, slotIndex = 3)
                },
                isConnectionReady = { it == radio },
                sendDirect = { error("direct") },
                sendChannel = { ch ->
                    entered.complete(Unit)
                    accepted.await()
                    sent += ch.id to ch.radioID
                },
            )
        }
        entered.await()
        assertFalse(reply.isCompleted)
        assertEquals(emptyList(), sent)
        accepted.complete(Unit)
        assertTrue(reply.await())
        assertEquals(listOf(channelId to radio), sent)
    }

    @Test
    fun channelReplyRejectsUnslottedChannel() = runTest {
        val sent = mutableListOf<ChannelDto>()
        val ok = sendQuickReplyOnRadio(
            target = ConversationTarget.Channel(radio, channelId),
            fetchContact = { error("contact lookup") },
            fetchChannel = { channel(radio, slotIndex = null) },
            isConnectionReady = { it == radio },
            sendDirect = { error("direct") },
            sendChannel = { sent += it },
        )
        assertFalse(ok)
        assertEquals(emptyList(), sent)
    }

    @Test
    fun channelReplyRejectsAnotherRadio() = runTest {
        val sent = mutableListOf<ChannelDto>()
        val ok = sendQuickReplyOnRadio(
            target = ConversationTarget.Channel(other, channelId),
            fetchContact = { error("contact lookup") },
            fetchChannel = { channel(other, slotIndex = 3) },
            isConnectionReady = { it == radio },
            sendDirect = { error("direct") },
            sendChannel = { sent += it },
        )
        assertFalse(ok)
        assertEquals(emptyList(), sent)
    }

    @Test
    fun directReplyRejectsAContactFromAnotherRadio() = runTest {
        val sent = mutableListOf<ContactDto>()
        val ok = sendQuickReplyOnRadio(
            target = ConversationTarget.Direct(contactId),
            fetchContact = { contact(other) },
            fetchChannel = { error("channel lookup") },
            isConnectionReady = { it == radio },
            sendDirect = { sent += it },
            sendChannel = { error("channel") },
        )
        assertFalse(ok)
        assertEquals(emptyList(), sent)
    }

    @Test
    fun directReplyDoesNotSendWhenDisconnected() = runTest {
        val sent = mutableListOf<ContactDto>()
        val ok = sendQuickReplyOnRadio(
            target = ConversationTarget.Direct(contactId),
            fetchContact = { contact(radio) },
            fetchChannel = { error("channel lookup") },
            isConnectionReady = { false },
            sendDirect = { sent += it },
            sendChannel = { error("channel") },
        )
        assertFalse(ok)
        assertEquals(emptyList(), sent)
    }

    @Test
    fun channelReplyDoesNotSendWhenDisconnected() = runTest {
        val ok = sendQuickReplyOnRadio(
            target = ConversationTarget.Channel(radio, channelId),
            fetchContact = { error("contact lookup") },
            fetchChannel = { channel(radio, slotIndex = 3) },
            isConnectionReady = { false },
            sendDirect = { error("direct") },
            sendChannel = { error("channel") },
        )
        assertFalse(ok)
    }

    @Test
    fun roomReplyDoesNotResolveOrSend() = runTest {
        assertFalse(
            sendQuickReplyOnRadio(
                target = ConversationTarget.Room(contactId),
                fetchContact = { error("contact lookup") },
                fetchChannel = { error("channel lookup") },
                isConnectionReady = { error("readiness") },
                sendDirect = { error("direct") },
                sendChannel = { error("channel") },
            ),
        )
    }

    @Test
    fun contactLookupCancellationPropagatesWithoutSending() = runTest {
        val cancellation = CancellationException("lookup cancelled")
        try {
            sendQuickReplyOnRadio(
                target = ConversationTarget.Direct(contactId),
                fetchContact = { throw cancellation },
                fetchChannel = { error("channel lookup") },
                isConnectionReady = { error("readiness") },
                sendDirect = { error("direct") },
                sendChannel = { error("channel") },
            )
            error("expected cancellation")
        } catch (thrown: CancellationException) {
            assertSame(cancellation, thrown)
        }
    }

    private fun contact(radioID: Uuid) = testContactDto(
        id = contactId,
        radioID = radioID,
        publicKey = ByteArray(32),
        name = "Alice",
        typeRawValue = 1,
        outPathLength = -1,
        unreadCount = 2,
    )

    private fun channel(radioID: Uuid, slotIndex: Int?) = ChannelDto(
        id = channelId,
        radioID = radioID,
        name = "Ops",
        secret = ByteArray(16) { 0x11 },
        isEnabled = true,
        unreadCount = 0,
        slotIndex = slotIndex,
    )
}

class StatusQueryDialogTest {
    @Test
    fun connectedWithBatterySpeaksNameAndPercent() {
        for (state in listOf(
            RadioConnectionState.Ready("radio"),
            RadioConnectionState.Syncing("radio"),
        )) {
            val battery = BatteryInfo(level = SEEDED_LEVEL)
            val spoken = statusQueryDialogText(
                snapshot(
                    state = state,
                    connectedName = "Base Camp",
                    battery = battery,
                ),
                ENGLISH,
            )
            val percent = BatteryDisplay.percent(battery, OCV_ARRAY)
            assertEquals(
                "Base Camp is connected. Battery is about $percent%, as of the last reading.",
                spoken,
            )
            assertFalse(spoken.contains(SEEDED_LEVEL.toString()))
            assertEquals(EXPECTED_PERCENT, percent)
        }
    }

    @Test
    fun absentBatteryReportsNoReadingNotZeroPercent() {
        val spoken = statusQueryDialogText(
            snapshot(
                state = RadioConnectionState.Ready("radio"),
                connectedName = "Mains Node",
                battery = BatteryInfo(level = 0),
            ),
            ENGLISH,
        )
        assertEquals("Mains Node is connected. No battery reading is available.", spoken)
        assertFalse(spoken.contains("0%"))
    }

    @Test
    fun missingBatteryReadingReportsNoReading() {
        val spoken = statusQueryDialogText(
            snapshot(
                state = RadioConnectionState.Ready("radio"),
                connectedName = "No Poll Yet",
                battery = null,
            ),
            ENGLISH,
        )
        assertEquals("No Poll Yet is connected. No battery reading is available.", spoken)
    }

    @Test
    fun blankConnectedNameUsesOfflineRadioName() {
        val spoken = statusQueryDialogText(
            snapshot(
                state = RadioConnectionState.Ready("radio"),
                connectedName = "  ",
                offlineName = "Field Radio",
            ),
            ENGLISH,
        )
        assertEquals("Field Radio is connected. No battery reading is available.", spoken)
    }

    @Test
    fun connectingSpeaksConnecting() {
        val spoken = statusQueryDialogText(
            snapshot(
                state = RadioConnectionState.Connecting("radio"),
                connectedName = null,
                offlineName = "Field Radio",
            ),
            ENGLISH,
        )
        assertEquals("Field Radio is connecting.", spoken)
    }

    @Test
    fun disconnectedWithKnownRadioSpeaksOfflineName() {
        val spoken = statusQueryDialogText(
            snapshot(
                state = RadioConnectionState.Disconnected.Idle,
                connectedName = null,
                offlineName = "Last Radio",
            ),
            ENGLISH,
        )
        assertEquals("Last Radio is not connected.", spoken)
    }

    @Test
    fun neverConnectedReportsNoRadio() {
        val spoken = statusQueryDialogText(
            snapshot(
                state = RadioConnectionState.Disconnected.Idle,
                connectedName = null,
                offlineName = null,
            ),
            ENGLISH,
        )
        assertEquals("No radio is connected.", spoken)
    }

    @Test
    fun notReadyWhenAppHasNoState() {
        val spoken = statusQueryDialogText(
            snapshot(appReady = false, state = RadioConnectionState.Ready("radio"), connectedName = "X"),
            ENGLISH,
        )
        assertEquals("MeshCore One is still starting up. Try again in a moment.", spoken)
    }

    private fun snapshot(
        appReady: Boolean = true,
        state: RadioConnectionState,
        connectedName: String? = null,
        offlineName: String? = null,
        battery: BatteryInfo? = null,
    ) = StatusQuerySnapshot(
        appReady = appReady,
        state = state,
        connectedName = connectedName,
        offlineName = offlineName,
        battery = battery,
        ocvArray = OCV_ARRAY,
    )

    private companion object {
        val OCV_ARRAY = listOf(4200, 4060, 3980, 3920, 3870, 3820, 3790, 3770, 3730, 3680, 3000)
        const val SEEDED_LEVEL = 4100
        const val EXPECTED_PERCENT = 93
        val ENGLISH = StatusQueryCopies(
            notReady = "MeshCore One is still starting up. Try again in a moment.",
            connectedWithBattery = "%1\$s is connected. Battery is about %2\$d%, as of the last reading.",
            connectedNoBattery = "%s is connected. No battery reading is available.",
            connecting = "%s is connecting.",
            disconnectedNamed = "%s is not connected.",
            disconnectedUnknown = "No radio is connected.",
            radioFallbackName = "Your radio",
        )
    }
}
