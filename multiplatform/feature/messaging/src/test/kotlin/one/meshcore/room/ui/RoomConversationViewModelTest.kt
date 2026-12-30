package one.meshcore.room.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.chat.ChatConstants
import one.meshcore.meshseq.MeshSeqContent
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.room.RoomNotificationSink
import one.meshcore.room.roomMessage
import one.meshcore.testing.testRoomMembershipDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RoomConversationViewModelTest {
    @Test
    fun composingTextUpdatesStateWhenDisconnected() = runTest(UnconfinedTestDispatcher()) {
        val session = fakeSession()
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = session,
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
            ),
        )
        runCurrent()
        vm.setComposingText("hello")
        assertEquals("hello", vm.state.value.composingText)
        assertEquals("Room", vm.state.value.sessionName)
        assertFalse(vm.state.value.canPost)
        assertFalse(vm.state.value.isConnected)
        assertEquals(one.meshcore.model.RoomPermissionLevel.GUEST, vm.state.value.permissionLevel)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendStartsCooldownSoASecondTapIsIgnored() = runTest {
        val session = connectedPostableSession()
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = session,
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                isRadioReady = { true },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
            ),
        )
        vm.setComposingText("hello")
        vm.send()
        assertEquals("", vm.state.value.composingText)
        assertTrue(vm.state.value.isCoolingDown)
        assertEquals(1, vm.state.value.scrollToBottomVersion)
        assertTrue(vm.state.value.isAtBottom)
        vm.setComposingText("again")
        vm.send()
        assertEquals("again", vm.state.value.composingText)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendWhileScrolledUpDoesNotYankTheViewport() = runTest {
        val session = connectedPostableSession()
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = session,
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                isRadioReady = { true },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
            ),
        )
        vm.setNearBottom(false)
        val version = vm.state.value.scrollToBottomVersion
        vm.setComposingText("hello")
        vm.send()
        assertEquals("", vm.state.value.composingText)
        assertEquals(version, vm.state.value.scrollToBottomVersion)
        assertFalse(vm.state.value.isAtBottom)
        assertEquals(0, vm.state.value.unreadWhileScrolledUp)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendAndSendTextGateOnRoomConnectionPermissionAndCooldown() = runTest {
        var disconnectedServiceReads = 0
        val disconnectedVm = RoomConversationViewModel(
            scope = backgroundScope,
            session = fakeSession().copy(isConnected = false, permissionLevel = RoomPermissionLevel.READ_WRITE),
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = {
                    disconnectedServiceReads += 1
                    null
                },
                isRadioReady = { true },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
            ),
        )
        runCurrent()
        val readsAfterInit = disconnectedServiceReads
        disconnectedVm.setComposingText("blocked")
        disconnectedVm.send()
        disconnectedVm.sendText("blocked again")
        runCurrent()
        assertEquals("blocked", disconnectedVm.state.value.composingText)
        assertFalse(disconnectedVm.state.value.isCoolingDown)
        assertEquals(readsAfterInit, disconnectedServiceReads)

        val viewOnlyVm = RoomConversationViewModel(
            scope = backgroundScope,
            session = fakeSession().copy(isConnected = true, permissionLevel = RoomPermissionLevel.GUEST),
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                isRadioReady = { true },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
            ),
        )
        runCurrent()
        viewOnlyVm.setComposingText("guest blocked")
        viewOnlyVm.send()
        viewOnlyVm.sendText("guest again")
        runCurrent()
        assertEquals("guest blocked", viewOnlyVm.state.value.composingText)
        assertFalse(viewOnlyVm.state.value.isCoolingDown)

        var postServiceReads = 0
        val postableVm = RoomConversationViewModel(
            scope = backgroundScope,
            session = connectedPostableSession(),
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = {
                    postServiceReads += 1
                    null
                },
                isRadioReady = { true },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
            ),
        )
        runCurrent()
        val beforeSendText = postServiceReads
        postableVm.sendText("first post")
        runCurrent()
        assertTrue(postableVm.state.value.isCoolingDown)
        val afterFirstSendText = postServiceReads
        assertTrue(afterFirstSendText > beforeSendText)

        postableVm.sendText("duplicate flood")
        runCurrent()
        assertEquals(afterFirstSendText, postServiceReads)

        advanceTimeBy(ChatConstants.SEND_COOLDOWN_MS)
        runCurrent()
        assertFalse(postableVm.state.value.isCoolingDown)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun composerFocusOnlyRePinsWhenAtBottom() = runTest {
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = fakeSession(),
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
            ),
        )
        val initialVersion = vm.state.value.scrollToBottomVersion
        vm.requestPinToBottom()
        assertEquals(initialVersion + 1, vm.state.value.scrollToBottomVersion)
        assertTrue(vm.state.value.isAtBottom)

        vm.setNearBottom(false)
        val scrolledUpVersion = vm.state.value.scrollToBottomVersion
        vm.requestPinToBottom()
        assertEquals(scrolledUpVersion, vm.state.value.scrollToBottomVersion)
        assertFalse(vm.state.value.isAtBottom)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun requestComposerFocusIncrementsAfterTheSheetDismissalDelay() = runTest {
        val session = fakeSession()
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = session,
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
            ),
        )
        assertEquals(0, vm.state.value.focusRequest)
        vm.requestComposerFocus()
        assertEquals(0, vm.state.value.focusRequest)
        advanceTimeBy(ChatConstants.MESSAGE_ACTIONS_DISMISSAL_MS)
        runCurrent()
        assertEquals(1, vm.state.value.focusRequest)
        assertEquals(1, vm.state.value.composer.focusRequest)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun disposeCancelsTheDelayedComposerFocus() = runTest {
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = fakeSession(),
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
            ),
        )
        runCurrent()
        vm.requestComposerFocus()

        vm.dispose()
        advanceTimeBy(ChatConstants.MESSAGE_ACTIONS_DISMISSAL_MS)
        runCurrent()

        assertEquals(0, vm.state.value.focusRequest)
    }

    @Test
    fun offlineOrBlankActionsDoNotTouchTheRoomService() = runTest(UnconfinedTestDispatcher()) {
        var calls = 0
        var ready = false
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = fakeSession(),
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = {
                    calls += 1
                    null
                },
                isRadioReady = { ready },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
            ),
        )
        runCurrent()
        val before = calls
        vm.setComposingText("hello")
        vm.send()
        vm.retry(Uuid.normalized("E0000000-0000-0000-0000-000000000001"))
        vm.sendText("again")
        runCurrent()
        assertEquals("hello", vm.state.value.composingText)
        assertEquals(0, vm.state.value.scrollToBottomVersion)

        ready = true
        vm.sendText("   ")
        vm.sendText("")
        runCurrent()
        assertEquals(before, calls)
        assertNull(vm.state.value.errorMessage)
    }

    @Test
    fun disconnectedUiActionsAndDisposeKeepRadioQuiet() = runTest(UnconfinedTestDispatcher()) {
        var readyReads = 0
        var clears = 0
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = fakeSession(),
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                isRadioReady = { false.also { readyReads += 1 } },
                notifications = object : RoomNotificationSink {
                    override suspend fun setActiveRoom(sessionID: Uuid) = Unit
                    override fun clearActiveRoomAsync(sessionID: Uuid) {
                        clears += 1
                    }
                },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
            ),
        )
        runCurrent()
        vm.clearError()
        vm.setNearBottom(true)
        vm.setComposingText("")
        vm.dispose()
        runCurrent()

        assertEquals(0, readyReads)
        assertEquals(1, clears)
        assertNull(vm.state.value.errorMessage)
        assertTrue(vm.state.value.isAtBottom)
        assertEquals("", vm.state.value.composingText)
    }

    @Test
    fun returningToADisconnectedRoomDoesNotStartKeepAlive() = runTest(UnconfinedTestDispatcher()) {
        var serviceReads = 0
        var readyReads = 0
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = fakeSession(),
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = {
                    serviceReads += 1
                    null
                },
                isRadioReady = {
                    readyReads += 1
                    false
                },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
            ),
        )
        runCurrent()
        val serviceAfterInit = serviceReads
        val readyAfterInit = readyReads
        assertTrue(serviceAfterInit > 0)
        assertEquals(0, readyAfterInit)
        assertEquals(false, vm.state.value.isConnected)

        vm.onEnterForeground()
        runCurrent()

        val state = vm.state.value
        assertEquals(serviceAfterInit, serviceReads)
        assertEquals(0, readyReads)
        assertEquals(false, state.isConnected)
        assertNull(state.errorMessage)
        assertTrue(state.messages.isEmpty())
        assertEquals(false, state.isSending)
        assertEquals("Room", state.sessionName)
    }

    @Test
    fun composerEnforces150ByteRoomPostLimit() = runTest(UnconfinedTestDispatcher()) {
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = fakeSession(),
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                isRadioReady = { true },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
            ),
        )
        runCurrent()

        assertEquals(150, vm.state.value.composer.maxBytes)
        assertEquals(ChatConstants.MAX_ROOM_POST_LENGTH_BYTES, vm.state.value.composer.maxBytes)

        vm.setComposingText("a".repeat(150))
        assertFalse(vm.state.value.composer.isOverLimit)
        assertTrue(vm.state.value.composer.canSend(isReady = true))

        vm.setComposingText("a".repeat(151))
        assertTrue(vm.state.value.composer.isOverLimit)
        assertFalse(vm.state.value.composer.canSend(isReady = true))
    }

    @Test
    fun prebakeSkipsMediaDecoderWhenHasInlineMediaIsFalseAndDecodesOffMainWhenTrue() = runTest {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        var decodeCalls = 0
        val dispatcher = StandardTestDispatcher(testScheduler)
        val session = fakeSession()
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = session,
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
                computeDispatcher = dispatcher,
                decodeInlineMedia = { text ->
                    decodeCalls += 1
                    decodeRoomInlineMedia(text)
                },
            ),
            autoStartPresence = false,
        )

        val plainMessage = roomMessage(
            id = Uuid.normalized("E1000000-0000-0000-0000-000000000001"),
            sessionID = session.id,
            text = ringtone,
        ).copy(hasInlineMedia = false)
        vm.updateMessages(listOf(plainMessage))
        advanceUntilIdle()

        assertEquals(0, decodeCalls)
        val plainPrebaked = vm.state.value.prebakedMessages[plainMessage.id]
        assertEquals(ringtone, plainPrebaked?.sourceText)
        assertNull(plainPrebaked?.mcoImage)
        assertNull(plainPrebaked?.parsedMeshSeq)

        val mediaMessage = roomMessage(
            id = Uuid.normalized("E1000000-0000-0000-0000-000000000002"),
            sessionID = session.id,
            text = ringtone,
        ).copy(hasInlineMedia = true)
        vm.updateMessages(listOf(plainMessage, mediaMessage))
        assertTrue(vm.prebakeJob != null)
        assertEquals(0, decodeCalls)
        runCurrent()
        advanceUntilIdle()
        vm.prebakeJob?.join()

        assertEquals(1, decodeCalls)
        val mediaPrebaked = vm.state.value.prebakedMessages[mediaMessage.id]
        assertTrue(mediaPrebaked?.parsedMeshSeq?.contents?.firstOrNull() is MeshSeqContent.Sequence)
        vm.dispose()
    }

    private fun fakeSession() = testRoomMembershipDto(
        id = Uuid.normalized("D0000000-0000-0000-0000-000000000001"),
        radioID = Uuid.normalized("D0000000-0000-0000-0000-000000000002"),
        publicKey = ByteArray(32) { 3 },
    )

    private fun connectedPostableSession() = fakeSession().copy(
        isConnected = true,
        permissionLevel = RoomPermissionLevel.READ_WRITE,
    )
}
