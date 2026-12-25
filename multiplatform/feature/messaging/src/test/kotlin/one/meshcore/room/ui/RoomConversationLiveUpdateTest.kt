package one.meshcore.room.ui

import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.chat.ConversationSearchHit
import one.meshcore.chat.RoomMessageNotice
import one.meshcore.model.NotificationLevel
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.notification.ActiveConversationState
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.NotificationCoordinatorEdges
import one.meshcore.notification.RecordingPoster
import one.meshcore.notification.UnreadCounts
import one.meshcore.notification.clearActiveConversation
import one.meshcore.notification.setActiveRoom
import one.meshcore.remotenode.disconnect
import one.meshcore.remotenode.stopAllKeepAlives
import one.meshcore.room.RoomNotificationSink
import one.meshcore.room.RoomOfflineHistoryStore
import one.meshcore.room.roomSession
import one.meshcore.testing.testRoomSessionDto
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class RoomConversationLiveUpdateTest {
    private fun TestScope.viewModel(
        rig: ConnectedRoomRustRig,
        session: RemoteNodeSessionDto,
    ): RoomConversationViewModel = RoomConversationViewModel(
        scope = backgroundScope,
        session = session,
        dependencies = RoomConversationViewModel.Dependencies(
            roomServerService = { rig.services.roomServerService },
            loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
            sendFailedMessage = { ROOM_TEST_SEND_ERROR },
        ),
    )

    @Test
    fun incomingRoomMessageReachesTheOpenConversation() = runTest {
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_DIRECT_PATH_LENGTH)),
            loginPermissionRaw = ROOM_ACL_READ_WRITE,
        ).use { rig ->
            val session = rig.joinRoom()
            val vm = viewModel(rig, session)
            awaitCondition { vm.state.value.hasLoadedOnce }
            assertTrue(vm.state.value.messages.isEmpty())

            rig.link.pushRoomMessage(
                roomPrefix6 = session.publicKey.copyOf(6),
                timestampSecs = NOW.toUInt(),
                authorPrefix4 = byteArrayOf(9, 9, 9, 9),
                text = "hello room",
            )
            awaitCondition { vm.state.value.messages.size == 1 }

            assertEquals(listOf("hello room"), vm.state.value.messages.map { it.text })
            assertEquals(0, vm.state.value.unreadWhileScrolledUp)
            vm.dispose()
        }
    }

    @Test
    fun incomingWhileScrolledUpBumpsTheUnreadPill() = runTest {
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_DIRECT_PATH_LENGTH)),
            loginPermissionRaw = ROOM_ACL_READ_WRITE,
        ).use { rig ->
            val session = rig.joinRoom()
            val vm = viewModel(rig, session)
            awaitCondition { vm.state.value.hasLoadedOnce }
            vm.setNearBottom(false)

            rig.link.pushRoomMessage(
                roomPrefix6 = session.publicKey.copyOf(6),
                timestampSecs = NOW.toUInt(),
                authorPrefix4 = byteArrayOf(9, 9, 9, 9),
                text = "later",
            )
            awaitCondition { vm.state.value.messages.size == 1 }

            assertEquals(1, vm.state.value.unreadWhileScrolledUp)
            assertFalse(vm.state.value.isAtBottom)
            vm.requestScrollToBottom()
            assertEquals(0, vm.state.value.unreadWhileScrolledUp)
            assertTrue(vm.state.value.isAtBottom)
            vm.dispose()
        }
    }

    @Test
    fun sessionDisconnectRefreshesTheConversationBanner() = runTest {
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_DIRECT_PATH_LENGTH)),
            loginPermissionRaw = ROOM_ACL_READ_WRITE,
        ).use { rig ->
            val session = rig.joinRoom()
            val vm = viewModel(rig, session)
            awaitCondition { vm.state.value.hasLoadedOnce }
            assertTrue(vm.state.value.isConnected)
            assertTrue(vm.state.value.canPost)

            rig.services.remoteNodeService.disconnect(session.id)
            awaitCondition { !vm.state.value.isConnected }

            assertFalse(vm.state.value.isConnected)
            vm.dispose()
        }
    }

    @Test
    fun keepAliveRunsWhileOnScreenAndStopsOnDispose() = runTest {
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_DIRECT_PATH_LENGTH)),
            loginPermissionRaw = ROOM_ACL_READ_WRITE,
        ).use { rig ->
            val session = rig.joinRoom()
            val vm = viewModel(rig, session)
            awaitCondition {
                rig.link.requestStatusCalls.size == 1 && rig.time.hasWaiterAtLeast(KEEP_ALIVE_WAIT_THRESHOLD)
            }

            assertEquals(1, rig.link.requestStatusCalls.size, "the first tick fires immediately")
            assertEquals(0, rig.link.keepAliveCallCount())
            rig.time.advanceBy(KEEP_ALIVE_STEP)
            awaitCondition { rig.link.requestStatusCalls.size == 2 }
            assertEquals(2, rig.link.requestStatusCalls.size)

            vm.dispose()
            awaitCondition { rig.time.waitingCount == 0 }
            rig.time.advanceBy(KEEP_ALIVE_STEP)
            runCurrent()

            assertEquals(2, rig.link.requestStatusCalls.size, "dispose must stop the loop")
        }
    }

    @Test
    fun disconnectedConversationStartsNoKeepAlive() = runTest {
        val seeded = roomSession(isConnected = false)
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_DIRECT_PATH_LENGTH)),
            initialSessions = listOf(seeded),
        ).use { rig ->
            val vm = viewModel(rig, seeded)
            awaitCondition { vm.state.value.hasLoadedOnce }
            rig.time.advanceBy(RELOAD_STEP)
            advanceTimeBy(RELOAD_STEP)
            runCurrent()

            assertTrue(rig.link.requestStatusCalls.isEmpty())
            assertEquals(0, rig.link.keepAliveCallCount())
            vm.dispose()
        }
    }

    @Test
    fun graphChangeObservationMovesToReplacementFlow() = runTest {
        val seeded = roomSession(isConnected = false)
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_DIRECT_PATH_LENGTH)),
            initialSessions = listOf(seeded),
        ).use { initial ->
            openConnectedRoomRig(
                contacts = listOf(roomWireContact(outPathLength = ROOM_DIRECT_PATH_LENGTH)),
                initialSessions = listOf(seeded.copy(name = "Replacement Room")),
            ).use { replacement ->
                var currentService = initial.services.roomServerService
                val retiredChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                val replacementChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
                val vm = RoomConversationViewModel(
                    scope = backgroundScope,
                    session = seeded,
                    dependencies = RoomConversationViewModel.Dependencies(
                        roomServerService = { currentService },
                        servicesChanged = retiredChanges,
                        loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                        sendFailedMessage = { ROOM_TEST_SEND_ERROR },
                    ),
                )
                awaitCondition { vm.state.value.hasLoadedOnce }

                currentService = replacement.services.roomServerService
                vm.bindServicesChanged(replacementChanges)
                runCurrent()
                retiredChanges.tryEmit(Unit)
                runCurrent()
                assertEquals("Test Room", vm.state.value.sessionName)

                replacementChanges.tryEmit(Unit)
                awaitCondition { vm.state.value.sessionName == "Replacement Room" }
                assertEquals("Replacement Room", vm.state.value.sessionName)
                vm.dispose()
            }
        }
    }

    private companion object {
        const val NOW = 1_720_000_000L
        val KEEP_ALIVE_WAIT_THRESHOLD = 60.seconds
        val KEEP_ALIVE_STEP = 91.seconds
        val RELOAD_STEP = 100.milliseconds
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class RoomConversationNotificationTest {
    @Test
    fun `opening a room claims the slot and clears its delivered notifications`() = runTest {
        val poster = RecordingPoster()
        val coordinator = coordinator(poster)
        viewModel(CoordinatorRoomSink(this, coordinator))
        advanceUntilIdle()

        assertEquals(listOf(SESSION), poster.clearedRooms)
        assertEquals(listOf(UNREAD_ROOMS), poster.badges)
    }

    @Test
    fun `a message in the room on screen raises no notification`() = runTest {
        val poster = RecordingPoster()
        val coordinator = coordinator(poster)
        viewModel(CoordinatorRoomSink(this, coordinator))
        advanceUntilIdle()

        coordinator.postRoomMessage(
            RoomMessageNotice(
                roomName = "Ops",
                sessionID = SESSION,
                senderName = "Bob",
                text = "status?",
                messageID = MESSAGE,
                notificationLevel = NotificationLevel.ALL,
            ),
        )

        assertTrue(poster.roomPosts.isEmpty())
    }

    @Test
    fun `leaving the room hands its notifications back`() = runTest {
        val poster = RecordingPoster()
        val coordinator = coordinator(poster)
        val vm = viewModel(CoordinatorRoomSink(this, coordinator))
        advanceUntilIdle()

        vm.dispose()
        advanceUntilIdle()
        coordinator.postRoomMessage(
            RoomMessageNotice(
                roomName = "Ops",
                sessionID = SESSION,
                senderName = "Bob",
                text = "status?",
                messageID = MESSAGE,
                notificationLevel = NotificationLevel.ALL,
            ),
        )

        assertEquals(1, poster.roomPosts.size)
    }

    @Test
    fun `the screen names its own session on both hooks`() = runTest {
        val sink = RecordingRoomSink()
        val vm = viewModel(sink)
        advanceUntilIdle()
        vm.dispose()

        assertEquals(listOf(SESSION), sink.claimed)
        assertEquals(listOf(SESSION), sink.released)
    }

    private fun TestScope.viewModel(notifications: RoomNotificationSink) = RoomConversationViewModel(
        scope = this,
        session = session(),
        dependencies = RoomConversationViewModel.Dependencies(
            roomServerService = { null },
            notifications = notifications,
            loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
            sendFailedMessage = { ROOM_TEST_SEND_ERROR },
        ),
    )

    private fun TestScope.coordinator(poster: RecordingPoster) = NotificationCoordinator(
        poster = poster,
        activeConversation = ActiveConversationState(),
        scope = this,
        now = { 0.0 },
        edges = NotificationCoordinatorEdges(
            unreadCounts = { UnreadCounts(contacts = 0, channels = 0, rooms = UNREAD_ROOMS) },
        ),
    )

    private fun session() = testRoomSessionDto(
        id = SESSION,
        radioID = RADIO,
        publicKey = ByteArray(PUBLIC_KEY_BYTES) { 3 },
        name = "Ops",
        role = RemoteNodeRole.ROOM_SERVER,
    )

    private class CoordinatorRoomSink(
        private val scope: CoroutineScope,
        private val coordinator: NotificationCoordinator,
    ) : RoomNotificationSink {
        override suspend fun setActiveRoom(sessionID: Uuid) = coordinator.setActiveRoom(sessionID)

        override fun clearActiveRoomAsync(sessionID: Uuid) {
            scope.launch { coordinator.clearActiveConversation() }
        }
    }

    private class RecordingRoomSink : RoomNotificationSink {
        val claimed = mutableListOf<Uuid>()
        val released = mutableListOf<Uuid>()

        override suspend fun setActiveRoom(sessionID: Uuid) {
            claimed += sessionID
        }

        override fun clearActiveRoomAsync(sessionID: Uuid) {
            released += sessionID
        }
    }

    private companion object {
        val SESSION: Uuid = Uuid.normalized("D0000000-0000-0000-0000-000000000001")
        val RADIO: Uuid = Uuid.normalized("D0000000-0000-0000-0000-000000000002")
        val MESSAGE: Uuid = Uuid.normalized("D0000000-0000-0000-0000-000000000003")
        const val UNREAD_ROOMS = 4
        const val PUBLIC_KEY_BYTES = 32
    }
}

internal const val ROOM_TEST_LOAD_ERROR = "Localized load error"
internal const val ROOM_TEST_SEND_ERROR = "Localized send error"

@OptIn(ExperimentalCoroutinesApi::class)
class RoomDetailScreenViewModelTest {
    private val testDispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `roomConversationViewModel disposes when its ViewModelStore is cleared`() = runTest(testDispatcher) {
        val session = fakeSession()
        val model = RoomConversationViewModel(
            session = session,
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                errorText = { error -> "mapped:${error.message}" },
                loadFailedMessage = { "load failed" },
                sendFailedMessage = { "send failed" },
            ),
        )
        val store = ViewModelStore().apply { put("vm", model) }
        try {
            assertEquals("mapped:boom", model.dependencies.errorText(IllegalStateException("boom")))
            assertEquals("load failed", model.dependencies.loadFailedMessage())
            assertEquals("send failed", model.dependencies.sendFailedMessage())
            store.clear()
            assertEquals(true, model.isDisposed)
        } finally {
            store.clear()
        }
    }

    private fun fakeSession() = testRoomSessionDto(
        id = Uuid.normalized("D0000000-0000-0000-0000-000000000001"),
        radioID = Uuid.normalized("D0000000-0000-0000-0000-000000000002"),
        publicKey = ByteArray(PUBLIC_KEY_BYTES) { 3 },
        name = "Room",
        role = RemoteNodeRole.ROOM_SERVER,
    )

    private companion object {
        const val PUBLIC_KEY_BYTES = 32
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class RoomKeepAliveLifecycleTest {
    @Test
    fun aReconnectMovesTheOpenRoomOntoTheRebuiltServiceGraph() = runTest {
        val seeded = roomSession(isConnected = false)
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_DIRECT_PATH_LENGTH)),
            initialSessions = listOf(seeded),
            loginPermissionRaw = ROOM_ACL_READ_WRITE,
        ).use { first ->
            openConnectedRoomRig(
                contacts = listOf(roomWireContact(outPathLength = ROOM_DIRECT_PATH_LENGTH)),
                initialSessions = listOf(seeded),
                loginPermissionRaw = ROOM_ACL_READ_WRITE,
            ).use { second ->
                val session = first.joinRoom()
                second.joinRoom()
                var live = first.services.roomServerService
                val servicesChanged = MutableStateFlow(0)

                val viewModel = RoomConversationViewModel(
                    scope = backgroundScope,
                    session = session,
                    dependencies = RoomConversationViewModel.Dependencies(
                        roomServerService = { live },
                        servicesChanged = servicesChanged,
                        loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                        sendFailedMessage = { ROOM_TEST_SEND_ERROR },
                    ),
                )
                awaitCondition { first.link.requestStatusCalls.size == 1 }
                assertEquals(1, first.link.requestStatusCalls.size, "the room on screen keeps its login alive")

                live = second.services.roomServerService
                servicesChanged.value = 1
                awaitCondition {
                    second.link.requestStatusCalls.size == 1 &&
                        second.time.hasWaiterAtLeast(KEEP_ALIVE_WAIT_THRESHOLD)
                }

                assertEquals(
                    1,
                    second.link.requestStatusCalls.size,
                    "the keep-alive must restart on the container that is actually connected",
                )
                second.time.advanceBy(KEEP_ALIVE_STEP)
                awaitCondition { second.link.requestStatusCalls.size == 2 }
                assertEquals(2, second.link.requestStatusCalls.size, "and it must keep ticking there")

                second.link.pushRoomMessage(
                    roomPrefix6 = session.publicKey.copyOf(6),
                    timestampSecs = NOW.toUInt(),
                    authorPrefix4 = byteArrayOf(9, 9, 9, 9),
                    text = "after the reconnect",
                )
                awaitCondition { viewModel.state.value.messages.size == 1 }
                assertEquals(
                    listOf("after the reconnect"),
                    viewModel.state.value.messages.map { it.text },
                    "the conversation must be listening to the live container, not the dead one",
                )
                viewModel.dispose()
            }
        }
    }

    @Test
    fun theForegroundEdgeRestartsTheKeepAliveBackgroundingStopped() = runTest {
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_DIRECT_PATH_LENGTH)),
            loginPermissionRaw = ROOM_ACL_READ_WRITE,
        ).use { rig ->
            val session = rig.joinRoom()

            val viewModel = RoomConversationViewModel(
                scope = backgroundScope,
                session = session,
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { rig.services.roomServerService },
                    servicesChanged = emptyFlow(),
                    loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                    sendFailedMessage = { ROOM_TEST_SEND_ERROR },
                ),
            )
            awaitCondition { rig.link.requestStatusCalls.size == 1 }
            assertEquals(1, rig.link.requestStatusCalls.size)

            rig.services.remoteNodeService.stopAllKeepAlives()
            awaitCondition { rig.time.waitingCount == 0 }
            rig.time.advanceBy(KEEP_ALIVE_STEP)
            runCurrent()
            assertEquals(1, rig.link.requestStatusCalls.size, "background must stop the loop")

            viewModel.onEnterForeground()
            awaitCondition {
                rig.link.requestStatusCalls.size == 2 && rig.time.hasWaiterAtLeast(KEEP_ALIVE_WAIT_THRESHOLD)
            }

            assertEquals(2, rig.link.requestStatusCalls.size, "foreground must restart it")
            rig.time.advanceBy(KEEP_ALIVE_STEP)
            awaitCondition { rig.link.requestStatusCalls.size >= 3 }
            assertTrue(rig.link.requestStatusCalls.size >= 3, "and the restarted loop must keep ticking")
            viewModel.dispose()
        }
    }

    @Test
    fun inboundConnectionRecoveryRestartsKeepAlive() = runTest {
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_DIRECT_PATH_LENGTH)),
            loginPermissionRaw = ROOM_ACL_READ_WRITE,
        ).use { rig ->
            val session = rig.joinRoom()

            val viewModel = RoomConversationViewModel(
                scope = backgroundScope,
                session = session,
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { rig.services.roomServerService },
                    servicesChanged = emptyFlow(),
                    loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                    sendFailedMessage = { ROOM_TEST_SEND_ERROR },
                ),
            )
            awaitCondition { rig.link.requestStatusCalls.size == 1 }
            assertEquals(1, rig.link.requestStatusCalls.size)

            rig.services.remoteNodeService.disconnect(session.id)
            awaitCondition { !viewModel.state.value.isConnected && rig.time.waitingCount == 0 }
            assertFalse(viewModel.state.value.isConnected)
            rig.time.advanceBy(KEEP_ALIVE_STEP)
            runCurrent()
            assertEquals(1, rig.link.requestStatusCalls.size, "disconnect must stop the loop")

            rig.link.pushRoomMessage(
                roomPrefix6 = session.publicKey.copyOf(6),
                timestampSecs = NOW.toUInt(),
                authorPrefix4 = byteArrayOf(9, 9, 9, 9),
                text = "after recovery",
            )
            awaitCondition {
                viewModel.state.value.isConnected &&
                    rig.link.requestStatusCalls.size == 2 &&
                    rig.time.hasWaiterAtLeast(KEEP_ALIVE_WAIT_THRESHOLD)
            }

            assertTrue(viewModel.state.value.isConnected)
            assertEquals(
                2,
                rig.link.requestStatusCalls.size,
                "inbound recovery must restart keep-alive",
            )
            rig.time.advanceBy(KEEP_ALIVE_STEP)
            awaitCondition { rig.link.requestStatusCalls.size >= 3 }
            assertTrue(
                rig.link.requestStatusCalls.size >= 3,
                "and the restarted loop must keep ticking",
            )
            viewModel.dispose()
        }
    }

    @Test
    fun keepAliveDoesNotStartAgainstAnOfflineServiceWhenTheRadioIsNotReady() = runTest {
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_DIRECT_PATH_LENGTH)),
            loginPermissionRaw = ROOM_ACL_READ_WRITE,
        ).use { rig ->
            val session = rig.joinRoom()
            val vm = RoomConversationViewModel(
                scope = backgroundScope,
                session = session,
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { rig.services.roomServerService },
                    isRadioReady = { false },
                    loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                    sendFailedMessage = { ROOM_TEST_SEND_ERROR },
                ),
            )
            awaitCondition { vm.state.value.hasLoadedOnce }
            assertEquals(0, rig.link.requestStatusCalls.size)
            rig.time.advanceBy(KEEP_ALIVE_STEP)
            advanceTimeBy(KEEP_ALIVE_STEP)
            runCurrent()
            assertEquals(0, rig.link.requestStatusCalls.size)
            vm.dispose()
        }
    }

    @Test
    fun offlineRoomLoadsCachedHistoryPagesOlderAndSearchesWhenDisconnected() = runTest {
        val session = roomSession(isConnected = false)
        val cachedRows = (0 until 75).map { idx ->
            RoomMessageDto(
                id = Uuid.random(),
                sessionID = session.id,
                authorKeyPrefix = byteArrayOf(1, 2, 3, 4),
                authorName = "Alice",
                text = if (idx == 5) "archive-needle" else "cached-$idx",
                timestamp = NOW + idx,
                createdAt = (NOW + idx).toDouble(),
                isFromSelf = false,
                deduplicationKey = "offline-$idx",
            )
        }
        val offlineStore = object : RoomOfflineHistoryStore {
            override suspend fun fetchLatestRoomMessages(
                radioID: Uuid,
                sessionID: Uuid,
                limit: Int,
            ): List<RoomMessageDto> = cachedRows.takeLast(limit)

            override suspend fun fetchRoomMessagesOlderThan(
                radioID: Uuid,
                sessionID: Uuid,
                before: RoomMessageDto,
                limit: Int,
            ): List<RoomMessageDto> = cachedRows.filter { it.timestamp < before.timestamp }.takeLast(limit)
        }
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = session,
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                offlineHistoryStore = { offlineStore },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
                searchRoomMessages = { _, _, query, limit ->
                    cachedRows.asReversed()
                        .filter { query.matches(it.text, it.authorName) }
                        .take(limit)
                        .map { row ->
                            ConversationSearchHit(
                                id = row.id,
                                sortDate = row.createdAt,
                                timestamp = row.timestamp,
                                text = row.text,
                                senderName = row.authorName,
                                authorKeyPrefix = row.authorKeyPrefix,
                                isOutgoing = row.isFromSelf,
                            )
                        }
                },
            ),
        )
        runCurrent()

        assertTrue(vm.state.value.hasLoadedOnce)
        assertTrue(vm.state.value.hasMoreOlder)
        assertEquals(50, vm.state.value.messages.size)

        vm.activateSearch()
        assertTrue(vm.searchState.value.isDisconnectedRoom)
        vm.updateSearchQuery("archive-needle")
        advanceTimeBy(200.milliseconds)
        runCurrent()

        val targetId = cachedRows[5].id
        assertTrue(vm.state.value.messages.any { it.id == targetId })
        assertEquals(targetId, vm.state.value.scrollToMessageTargetId)
        assertEquals(1, vm.state.value.scrollToMessageVersion)
    }

    @Test
    fun ensureMessageLoadedWaitsForInFlightLoadOlderBeforeReturning() = runTest {
        val session = roomSession(isConnected = false)
        val cachedRows = List(110) { index ->
            RoomMessageDto(
                id = Uuid("20000000-0000-4000-8000-${(4_000 + index).toString().padStart(12, '0')}"),
                sessionID = session.id,
                authorKeyPrefix = ByteArray(4) { 0x10 },
                authorName = "Peer",
                text = "row-$index",
                timestamp = NOW + index,
                createdAt = (NOW + index).toDouble(),
                isFromSelf = false,
                deduplicationKey = "dk-wait-$index",
            )
        }
        val pageStarted = CompletableDeferred<Unit>()
        val releasePage = CompletableDeferred<Unit>()
        var beforeCalls = 0
        val offlineStore = object : RoomOfflineHistoryStore {
            override suspend fun fetchLatestRoomMessages(
                radioID: Uuid,
                sessionID: Uuid,
                limit: Int,
            ): List<RoomMessageDto> = cachedRows.takeLast(limit)

            override suspend fun fetchRoomMessagesOlderThan(
                radioID: Uuid,
                sessionID: Uuid,
                before: RoomMessageDto,
                limit: Int,
            ): List<RoomMessageDto> {
                beforeCalls += 1
                if (beforeCalls == 1) {
                    pageStarted.complete(Unit)
                    releasePage.await()
                }
                return cachedRows.filter { it.timestamp < before.timestamp }.takeLast(limit)
            }
        }
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = session,
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                offlineHistoryStore = { offlineStore },
                loadFailedMessage = { ROOM_TEST_LOAD_ERROR },
                sendFailedMessage = { ROOM_TEST_SEND_ERROR },
            ),
            autoStartPresence = false,
        )
        vm.loadMessages(session)
        assertEquals(50, vm.state.value.messages.size)

        val olderJob = backgroundScope.launch { vm.loadOlderMessagesPage() }
        runCurrent()
        assertTrue(pageStarted.isCompleted)

        val targetId = cachedRows[5].id
        var found: Boolean? = null
        val ensureJob = backgroundScope.launch {
            found = vm.ensureMessageLoaded(targetId)
        }
        runCurrent()
        assertEquals(null, found)

        releasePage.complete(Unit)
        runCurrent()
        olderJob.join()
        ensureJob.join()

        assertEquals(true, found)
        assertTrue(vm.state.value.messages.any { it.id == targetId })
        vm.dispose()
    }

    private companion object {
        const val NOW = 1_720_000_000L

        val KEEP_ALIVE_WAIT_THRESHOLD = 60.seconds
        val KEEP_ALIVE_STEP = 91.seconds
    }
}
