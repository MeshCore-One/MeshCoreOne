package one.meshcore.room

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.chat.ChatConstants
import one.meshcore.mcoimg.MCOImageContent
import one.meshcore.meshseq.MeshSeqContent
import one.meshcore.model.ContactType
import one.meshcore.model.MessageStatus
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.remotenode.RemoteNodeService
import one.meshcore.remotenode.testPublicKey
import one.meshcore.remotenode.testUuid
import one.meshcore.room.ui.ROOM_SESSION_REFRESH_FAILED
import one.meshcore.room.ui.RoomConversationViewModel
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustRoomReadStore
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testRoomMessageDto
import one.meshcore.testing.testRoomSessionDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RoomConversationControllerTest {
    private val sessionId = testUuid(1)
    private val radioId = testUuid(99)

    private class Fixture(
        scope: CoroutineScope,
        private val radioId: Uuid,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : AutoCloseable {
        val runtime = TestRustRuntime("mc1-room-conv-", ioDispatcher = ioDispatcher)
        private val radioPk = ByteArray(32) { 0x40 }
        val store = runtime.roomStore { radioId }
        val remoteStore = runtime.remoteNodeStore { radioId }
        val passwords = InMemoryNodePasswordStore()
        val remoteNode = RemoteNodeService(remoteStore, passwords, scope, runtime.host)
        val service = RoomServerService(
            remoteNode,
            store,
            scope,
            runtime.host,
            edges = RoomServerEdges(now = { NOW }),
        )
        var viewedCount = 0
        val vm = RoomConversationViewModel(
            scope = scope,
            session = testRoomSessionDto(
                id = testUuid(1),
                radioID = radioId,
                publicKey = testPublicKey(),
                name = "Test Room",
                role = RemoteNodeRole.ROOM_SERVER,
                isConnected = true,
                permissionLevel = RoomPermissionLevel.READ_WRITE,
            ),
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { service },
                fetchSession = { id -> store.fetchSession(id) },
                onViewed = { viewedCount++ },
                loadFailedMessage = { LOAD_ERROR },
                sendFailedMessage = { SEND_ERROR },
            ),
            autoStartPresence = false,
        )

        suspend fun seed(session: RemoteNodeSessionDto, messages: List<RoomMessageDto> = emptyList()) {
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = radioPk)),
                remoteNodeSessions = listOf(session),
                roomMessages = messages,
            )
        }

        override fun close() {
            vm.dispose()
            runtime.close()
        }

        companion object {
            const val NOW = 1_720_000_000L
            const val LOAD_ERROR = "Localized load error"
            const val SEND_ERROR = "Localized send error"
        }
    }

    private suspend inline fun TestScope.withFixture(block: suspend (Fixture) -> Unit) {
        Fixture(backgroundScope, radioId, UnconfinedTestDispatcher(testScheduler)).use { block(it) }
    }

    @Test
    fun loadMessagesFetchesResetsUnreadAndFiresOnViewed() = runTest {
        withFixture { f ->
            val session = sampleSession(unreadCount = 3)
            f.seed(
                session = session,
                messages = listOf(
                    sampleMessage(testUuid(20), sessionID = sessionId, timestamp = 100),
                    sampleMessage(testUuid(21), sessionID = sessionId, timestamp = 200),
                ),
            )

            f.vm.loadMessages(session)

            assertEquals(2, f.vm.state.value.messages.size)
            assertTrue(f.vm.state.value.hasLoadedOnce)
            assertFalse(f.vm.state.value.isLoading)
            assertEquals(0, f.store.fetchSession(sessionId)!!.unreadCount)
            assertEquals(1, f.viewedCount)
        }
    }

    @Test
    fun loadMessagesMarksUnseenFailedSendsSeen() = runTest {
        withFixture { f ->
            val session = sampleSession()
            val failed = sampleMessage(
                testUuid(30),
                sessionID = sessionId,
                timestamp = 100,
                isFromSelf = true,
                statusRawValue = MessageStatus.FAILED.raw,
            )
            f.seed(session = session, messages = listOf(failed))

            f.vm.loadMessages(session)

            assertTrue(f.store.fetchRoomMessage(failed.id)!!.failureSeen)
        }
    }

    @Test
    fun loadMessagesNilServiceMarksLoadedEmpty() = runTest {
        val session = sampleSession()
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = session,
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                loadFailedMessage = { Fixture.LOAD_ERROR },
                sendFailedMessage = { Fixture.SEND_ERROR },
            ),
            autoStartPresence = false,
        )
        vm.loadMessages(session)
        assertTrue(vm.state.value.hasLoadedOnce)
        assertFalse(vm.state.value.isLoading)
        assertTrue(vm.state.value.messages.isEmpty())
    }

    @Test
    fun sendMessagePostsAndAppends() = runBlocking {
        val radioPk = ByteArray(32) { 0x41 }
        val roomPk = testPublicKey()
        val contact = roomContactDto(roomPk)
        val session = sampleSession(id = sessionId, radioID = radioId, publicKey = roomPk)
        val link = TestMeshLink(publicKey = radioPk, initialContacts = listOf(contact), emitDeliveryAck = true)
        TestRustRuntime("mc1-room-send-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = radioPk)),
                contacts = listOf(contact),
                remoteNodeSessions = listOf(session),
            )
            val activeRadio = runtime.connectLink(link)
            val roomStore = runtime.roomStore { activeRadio }
            val remoteStore = runtime.remoteNodeStore { activeRadio }
            val passwords = InMemoryNodePasswordStore()
            val remoteNode = RemoteNodeService(remoteStore, passwords, this, runtime.host)
            val service = RoomServerService(
                remoteNode,
                roomStore,
                this,
                runtime.host,
                edges = RoomServerEdges(now = { Fixture.NOW }),
            )
            val vm = RoomConversationViewModel(
                scope = this,
                session = session,
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { service },
                    fetchSession = { id -> roomStore.fetchSession(id) },
                    loadFailedMessage = { Fixture.LOAD_ERROR },
                    sendFailedMessage = { Fixture.SEND_ERROR },
                ),
                autoStartPresence = false,
            )
            try {
                vm.loadMessages(session)

                vm.sendMessage("hi room")

                assertEquals(1, vm.state.value.messages.size)
                assertEquals("hi room", vm.state.value.messages.single().text)
                assertFalse(vm.state.value.isSending)
            } finally {
                vm.dispose()
            }
        }
    }

    @Test
    fun sendMessageOverTheByteBudgetStashesAndDoesNotPost() = runTest {
        withFixture { f ->
            assertEquals(150, ChatConstants.MAX_ROOM_POST_LENGTH_BYTES)
            val session = sampleSession()
            f.seed(session = session)
            f.vm.loadMessages(session)
            val tooLong = "a".repeat(151)

            f.vm.sendMessage(tooLong)

            assertEquals(tooLong, f.vm.state.value.composingText)
            assertTrue(f.vm.state.value.messages.isEmpty())
        }
    }

    @Test
    fun sendMessageAccepts150BytesAndRejects151Bytes() = runBlocking {
        val radioPk = ByteArray(32) { 0x49 }
        val roomPk = testPublicKey()
        val contact = roomContactDto(roomPk)
        val session = sampleSession(id = sessionId, radioID = radioId, publicKey = roomPk)
        val link = TestMeshLink(publicKey = radioPk, initialContacts = listOf(contact), emitDeliveryAck = true)
        TestRustRuntime("mc1-room-send-150-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = radioPk)),
                contacts = listOf(contact),
                remoteNodeSessions = listOf(session),
            )
            val activeRadio = runtime.connectLink(link)
            val roomStore = runtime.roomStore { activeRadio }
            val remoteStore = runtime.remoteNodeStore { activeRadio }
            val passwords = InMemoryNodePasswordStore()
            val remoteNode = RemoteNodeService(remoteStore, passwords, this, runtime.host)
            val service = RoomServerService(
                remoteNode,
                roomStore,
                this,
                runtime.host,
                edges = RoomServerEdges(now = { Fixture.NOW }),
            )
            val vm = RoomConversationViewModel(
                scope = this,
                session = session,
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { service },
                    fetchSession = { id -> roomStore.fetchSession(id) },
                    loadFailedMessage = { Fixture.LOAD_ERROR },
                    sendFailedMessage = { Fixture.SEND_ERROR },
                ),
                autoStartPresence = false,
            )
            try {
                vm.loadMessages(session)
                val exact150 = "a".repeat(ChatConstants.MAX_ROOM_POST_LENGTH_BYTES)
                val over151 = "a".repeat(ChatConstants.MAX_ROOM_POST_LENGTH_BYTES + 1)

                vm.sendMessage(exact150)

                assertEquals(1, vm.state.value.messages.size)
                assertEquals(exact150, vm.state.value.messages.single().text)
                assertEquals(null, vm.state.value.errorMessage)

                vm.sendMessage(over151)

                assertEquals(over151, vm.state.value.composingText)
                assertEquals(1, vm.state.value.messages.size)
            } finally {
                vm.dispose()
            }
        }
    }

    @Test
    fun sendMessagePersistFaultClearsTheSpinnerAndSurfacesTheError() = runBlocking {
        val radioPk = ByteArray(32) { 0x42 }
        val roomPk = testPublicKey()
        val session = sampleSession(id = sessionId, radioID = radioId, publicKey = roomPk)
        TestRustRuntime("mc1-room-send-fault-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = radioPk)),
                remoteNodeSessions = listOf(session),
            )
            val roomStore = runtime.roomStore { radioId }
            val remoteStore = runtime.remoteNodeStore { radioId }
            val passwords = InMemoryNodePasswordStore()
            val remoteNode = RemoteNodeService(remoteStore, passwords, this, runtime.host)
            val service = RoomServerService(
                remoteNode,
                roomStore,
                this,
                runtime.host,
                edges = RoomServerEdges(now = { Fixture.NOW }),
            )
            val vm = RoomConversationViewModel(
                scope = this,
                session = session,
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { service },
                    fetchSession = { id -> roomStore.fetchSession(id) },
                    loadFailedMessage = { Fixture.LOAD_ERROR },
                    sendFailedMessage = { Fixture.SEND_ERROR },
                ),
                autoStartPresence = false,
            )
            try {
                vm.loadMessages(session)

                vm.sendMessage("hi room")

                assertFalse(vm.state.value.isSending)
                assertTrue(vm.state.value.messages.isEmpty())
                assertEquals(Fixture.SEND_ERROR, vm.state.value.errorMessage)
            } finally {
                vm.dispose()
            }
        }
    }

    @Test
    fun aSendFailureShowsSendFailedNotEnglish() = runBlocking {
        val radioPk = ByteArray(32) { 0x43 }
        val roomPk = testPublicKey()
        val session = sampleSession(id = sessionId, radioID = radioId, publicKey = roomPk)
        TestRustRuntime("mc1-room-send-copy-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = radioPk)),
                remoteNodeSessions = listOf(session),
            )
            val roomStore = runtime.roomStore { radioId }
            val remoteStore = runtime.remoteNodeStore { radioId }
            val passwords = InMemoryNodePasswordStore()
            val remoteNode = RemoteNodeService(remoteStore, passwords, this, runtime.host)
            val service = RoomServerService(
                remoteNode,
                roomStore,
                this,
                runtime.host,
                edges = RoomServerEdges(now = { Fixture.NOW }),
            )
            val vm = RoomConversationViewModel(
                scope = this,
                session = session,
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { service },
                    fetchSession = { id -> roomStore.fetchSession(id) },
                    sendFailedMessage = { "send fail" },
                    loadFailedMessage = { Fixture.LOAD_ERROR },
                ),
                autoStartPresence = false,
            )
            try {
                vm.loadMessages(session)

                vm.sendMessage("hi room")

                assertEquals("send fail", vm.state.value.errorMessage)
                assertFalse(vm.state.value.isSending)
            } finally {
                vm.dispose()
            }
        }
    }

    @Test
    fun loadMessagesFaultShowsLoadFailedNotEnglish() = runTest {
        TestRustRuntime("mc1-room-load-fault-").use { runtime ->
            val session = sampleSession()
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x45 })),
                remoteNodeSessions = listOf(session),
            )
            val inner = runtime.roomStore { radioId }
            val store = object : RoomStore by inner {
                override suspend fun fetchRoomMessages(sessionID: Uuid) = error("radio down")

                override suspend fun fetchLatestRoomMessages(sessionID: Uuid, limit: Int) = error("radio down")
            }
            val passwords = InMemoryNodePasswordStore()
            val remoteStore = runtime.remoteNodeStore { radioId }
            val remoteNode = RemoteNodeService(remoteStore, passwords, backgroundScope, runtime.host)
            val service = RoomServerService(
                remoteNode,
                store,
                backgroundScope,
                runtime.host,
                edges = RoomServerEdges(now = { Fixture.NOW }),
            )
            val vm = RoomConversationViewModel(
                scope = backgroundScope,
                session = session,
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { service },
                    fetchSession = { id -> store.fetchSession(id) },
                    loadFailedMessage = { "load fail" },
                    sendFailedMessage = { Fixture.SEND_ERROR },
                ),
                autoStartPresence = false,
            )

            vm.loadMessages(session)

            assertEquals("load fail", vm.state.value.errorMessage)
            assertTrue(vm.state.value.hasLoadedOnce)
            assertFalse(vm.state.value.isLoading)
            vm.dispose()
        }
    }

    @Test
    fun sendMessageEmptyOrDisconnectedStashesComposingText() = runTest {
        withFixture { f ->
            val vm = RoomConversationViewModel(
                scope = backgroundScope,
                session = sampleSession(isConnected = false),
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { null },
                    loadFailedMessage = { Fixture.LOAD_ERROR },
                    sendFailedMessage = { Fixture.SEND_ERROR },
                ),
                autoStartPresence = false,
            )
            vm.sendMessage("draft")
            assertEquals("draft", vm.state.value.composingText)
            assertTrue(vm.state.value.messages.isEmpty())
            vm.dispose()
            assertTrue(f.vm.state.value.messages.isEmpty())
        }
    }

    @Test
    fun retryMessageReplacesInPlace() = runBlocking {
        val radioPk = ByteArray(32) { 0x44 }
        val roomPk = testPublicKey()
        val contact = roomContactDto(roomPk)
        val session = sampleSession(id = sessionId, radioID = radioId, publicKey = roomPk)
        val failed = sampleMessage(
            testUuid(30),
            sessionID = sessionId,
            isFromSelf = true,
            statusRawValue = MessageStatus.FAILED.raw,
        )
        val link = TestMeshLink(publicKey = radioPk, initialContacts = listOf(contact), emitDeliveryAck = true)
        TestRustRuntime("mc1-room-retry-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = radioPk)),
                contacts = listOf(contact),
                remoteNodeSessions = listOf(session),
                roomMessages = listOf(failed),
            )
            val activeRadio = runtime.connectLink(link)
            val roomStore = runtime.roomStore { activeRadio }
            val remoteStore = runtime.remoteNodeStore { activeRadio }
            val passwords = InMemoryNodePasswordStore()
            val remoteNode = RemoteNodeService(remoteStore, passwords, this, runtime.host)
            val service = RoomServerService(
                remoteNode,
                roomStore,
                this,
                runtime.host,
                edges = RoomServerEdges(now = { Fixture.NOW }),
            )
            val vm = RoomConversationViewModel(
                scope = this,
                session = session,
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { service },
                    fetchSession = { id -> roomStore.fetchSession(id) },
                    loadFailedMessage = { Fixture.LOAD_ERROR },
                    sendFailedMessage = { Fixture.SEND_ERROR },
                ),
                autoStartPresence = false,
            )
            try {
                vm.loadMessages(session)

                vm.retryMessage(failed.id)
                val replaced = vm.state.value.messages.single { it.id == failed.id }
                assertTrue(replaced.statusRawValue != MessageStatus.FAILED.raw)
                assertEquals(1, replaced.retryAttempt)

                withTimeout(5_000L) {
                    while (roomStore.fetchRoomMessage(failed.id)?.statusRawValue != MessageStatus.DELIVERED.raw) {
                        delay(10L)
                    }
                }
                vm.loadMessages(session)
                assertEquals(
                    MessageStatus.DELIVERED.raw,
                    vm.state.value.messages.single { it.id == failed.id }.statusRawValue,
                )
            } finally {
                vm.dispose()
            }
        }
    }

    @Test
    fun statusUpdatedForHeldMessageCoalescesReload() = runTest {
        withFixture { f ->
            val session = sampleSession()
            val held = sampleMessage(testUuid(40), sessionID = sessionId, timestamp = 100)
            f.seed(session = session, messages = listOf(held))
            f.vm.loadMessages(session)
            f.viewedCount = 0
            f.seed(
                session = session,
                messages = listOf(sampleMessage(testUuid(41), sessionID = sessionId, timestamp = 200)),
            )

            f.vm.handleServerEvent(RoomServerEvent.StatusUpdated(held.id, MessageStatus.SENT))
            f.vm.handleServerEvent(RoomServerEvent.StatusUpdated(held.id, MessageStatus.DELIVERED))
            advanceTimeBy(RoomConversationViewModel.RELOAD_DEBOUNCE_MS)
            runCurrent()

            assertEquals(2, f.vm.state.value.messages.size)
            assertEquals(1, f.viewedCount)
        }
    }

    @Test
    fun closeCancelsTheCoalescedReload() = runTest {
        withFixture { f ->
            val session = sampleSession()
            val held = sampleMessage(testUuid(40), sessionID = sessionId, timestamp = 100)
            f.seed(session = session, messages = listOf(held))
            f.vm.loadMessages(session)
            f.viewedCount = 0
            f.seed(
                session = session,
                messages = listOf(sampleMessage(testUuid(41), sessionID = sessionId, timestamp = 200)),
            )
            f.vm.handleServerEvent(RoomServerEvent.StatusUpdated(held.id, MessageStatus.SENT))

            f.vm.dispose()
            advanceTimeBy(RoomConversationViewModel.RELOAD_DEBOUNCE_MS)
            runCurrent()

            assertEquals(1, f.vm.state.value.messages.size)
            assertEquals(0, f.viewedCount)
        }
    }

    @Test
    fun statusUpdatedForUnknownMessageDoesNotReload() = runTest {
        withFixture { f ->
            val session = sampleSession()
            f.seed(session = session, messages = listOf(sampleMessage(testUuid(50), sessionID = sessionId)))
            f.vm.loadMessages(session)
            f.viewedCount = 0

            f.vm.handleServerEvent(RoomServerEvent.StatusUpdated(testUuid(999), MessageStatus.SENT))
            advanceTimeBy(RoomConversationViewModel.RELOAD_DEBOUNCE_MS)
            runCurrent()

            assertEquals(0, f.viewedCount)
        }
    }

    @Test
    fun inThreadFailMarksFailedSendsSeenBeforeTheListReload() = runTest {
        withFixture { f ->
            val session = sampleSession()
            val held = sampleMessage(
                testUuid(60),
                sessionID = sessionId,
                timestamp = 100,
                isFromSelf = true,
                statusRawValue = MessageStatus.SENT.raw,
            )
            f.seed(session = session, messages = listOf(held))
            f.vm.loadMessages(session)
            val unseenFailed = sampleMessage(
                testUuid(61),
                sessionID = sessionId,
                timestamp = 200,
                isFromSelf = true,
                statusRawValue = MessageStatus.FAILED.raw,
            )
            f.seed(session = session, messages = listOf(unseenFailed))
            f.viewedCount = 0

            f.vm.handleServerEvent(RoomServerEvent.StatusUpdated(held.id, MessageStatus.FAILED))
            runCurrent()

            assertTrue(f.store.fetchRoomMessage(unseenFailed.id)!!.failureSeen)
            assertEquals(1, f.viewedCount)
        }
    }

    @Test
    fun refreshSessionPersistFaultKeepsTheOpenSession() = runTest {
        val session = sampleSession(isConnected = false)
        val warnings = mutableListOf<String>()
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = session,
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                fetchSession = { error("db locked") },
                logWarning = warnings::add,
                loadFailedMessage = { Fixture.LOAD_ERROR },
                sendFailedMessage = { Fixture.SEND_ERROR },
            ),
            autoStartPresence = false,
        )
        vm.loadMessages(session)

        vm.refreshSessionNow()

        assertEquals(session.id, vm.currentSession.id)
        assertFalse(vm.currentSession.isConnected)
        assertEquals(listOf("$ROOM_SESSION_REFRESH_FAILED: db locked"), warnings)
    }

    @Test
    fun refreshSessionCancellationLeavesTheOpenSession() = runTest {
        val session = sampleSession(isConnected = false)
        val warnings = mutableListOf<String>()
        val cancelled = CancellationException("left the room")
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = session,
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                fetchSession = { throw cancelled },
                logWarning = warnings::add,
                loadFailedMessage = { Fixture.LOAD_ERROR },
                sendFailedMessage = { Fixture.SEND_ERROR },
            ),
            autoStartPresence = false,
        )
        vm.loadMessages(session)

        val thrown = assertFailsWith<CancellationException> {
            vm.refreshSessionNow()
        }

        assertSame(cancelled, thrown)
        assertEquals(session.id, vm.currentSession.id)
        assertFalse(vm.currentSession.isConnected)
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun connectionRecoveredRefreshesSession() = runTest {
        var currentSession = sampleSession(isConnected = false)
        val vm = RoomConversationViewModel(
            scope = backgroundScope,
            session = currentSession,
            dependencies = RoomConversationViewModel.Dependencies(
                roomServerService = { null },
                fetchSession = { currentSession },
                loadFailedMessage = { Fixture.LOAD_ERROR },
                sendFailedMessage = { Fixture.SEND_ERROR },
            ),
            autoStartPresence = false,
        )
        vm.loadMessages(currentSession)
        assertFalse(vm.currentSession.isConnected)

        currentSession = currentSession.copy(isConnected = true)
        vm.handleServerEvent(RoomServerEvent.ConnectionRecovered(sessionId))

        assertTrue(vm.currentSession.isConnected)
    }

    @Test
    fun onMessageReceivedAppendsAndReloads() = runTest {
        withFixture { f ->
            val session = sampleSession()
            f.seed(session = session)
            f.vm.loadMessages(session)

            val incoming = sampleMessage(testUuid(60), sessionID = sessionId, timestamp = 300)
            f.seed(session = session, messages = listOf(incoming))
            f.vm.onMessageReceived(incoming, sessionId)

            assertTrue(f.vm.state.value.messages.any { it.id == incoming.id })
        }
    }

    @Test
    fun onMessageReceivedForOtherSessionIgnored() = runTest {
        withFixture { f ->
            val session = sampleSession()
            f.seed(session = session)
            f.vm.loadMessages(session)

            f.vm.onMessageReceived(sampleMessage(testUuid(70)), testUuid(2))
            assertTrue(f.vm.state.value.messages.isEmpty())
        }
    }

    @Test
    fun appendMessageIfNewInsertsInTimestampOrder() = runTest {
        withFixture { f ->
            f.vm.appendMessageIfNew(sampleMessage(testUuid(90), timestamp = 100))
            f.vm.appendMessageIfNew(sampleMessage(testUuid(92), timestamp = 300))

            f.vm.appendMessageIfNew(sampleMessage(testUuid(91), timestamp = 200))
            f.vm.appendMessageIfNew(sampleMessage(testUuid(89), timestamp = 50))
            f.vm.appendMessageIfNew(sampleMessage(testUuid(93), timestamp = 400))

            assertEquals(
                listOf(testUuid(89), testUuid(90), testUuid(91), testUuid(92), testUuid(93)),
                f.vm.state.value.messages.map { it.id },
            )
        }
    }

    @Test
    fun appendMessageIfNewKeepsArrivalOrderForEqualTimestamps() = runTest {
        withFixture { f ->
            f.vm.appendMessageIfNew(sampleMessage(testUuid(100), timestamp = 100))
            f.vm.appendMessageIfNew(sampleMessage(testUuid(101), timestamp = 100))
            f.vm.appendMessageIfNew(sampleMessage(testUuid(102), timestamp = 100))

            assertEquals(
                listOf(testUuid(100), testUuid(101), testUuid(102)),
                f.vm.state.value.messages.map { it.id },
            )
        }
    }

    @Test
    fun appendMessageIfNewDedupsById() = runTest {
        withFixture { f ->
            f.vm.appendMessageIfNew(sampleMessage(testUuid(110), timestamp = 100, text = "first"))
            f.vm.appendMessageIfNew(sampleMessage(testUuid(110), timestamp = 999, text = "second"))

            assertEquals(1, f.vm.state.value.messages.size)
            assertEquals("first", f.vm.state.value.messages.single().text)
        }
    }

    @Test
    fun shouldShowTimestampFirstAndOnGap() {
        val messages = listOf(
            sampleMessage(testUuid(80), timestamp = 1000),
            sampleMessage(testUuid(81), timestamp = 1200),
            sampleMessage(testUuid(82), timestamp = 1600),
        )
        assertTrue(RoomConversationViewModel.shouldShowTimestamp(0, messages))
        assertFalse(RoomConversationViewModel.shouldShowTimestamp(1, messages))
        assertTrue(RoomConversationViewModel.shouldShowTimestamp(2, messages))
    }

    @Test
    fun samePrefixBurstBooksNameOnFirstAndAvatarOnLast() {
        val alice = byteArrayOf(0xAA.toByte())
        val messages = listOf(
            sampleMessage(testUuid(10), timestamp = 100, authorName = "Alice", authorKeyPrefix = alice),
            sampleMessage(testUuid(11), timestamp = 160, authorName = "Alice", authorKeyPrefix = alice),
            sampleMessage(testUuid(12), timestamp = 220, authorName = "Alice", authorKeyPrefix = alice),
        )
        val bookends = RoomConversationViewModel.incomingBookends(messages)
        assertEquals(setOf(messages[0].id), bookends.nameIDs)
        assertEquals(setOf(messages[2].id), bookends.avatarIDs)
    }

    @Test
    fun differentPrefixesAreTwoClustersEvenWhenDisplayNamesMatch() {
        val messages = listOf(
            sampleMessage(
                testUuid(10),
                timestamp = 100,
                authorName = "Alice",
                authorKeyPrefix = byteArrayOf(0xAA.toByte()),
            ),
            sampleMessage(
                testUuid(11),
                timestamp = 160,
                authorName = "Alice",
                authorKeyPrefix = byteArrayOf(0xBB.toByte()),
            ),
        )
        val bookends = RoomConversationViewModel.incomingBookends(messages)
        assertEquals(setOf(messages[0].id, messages[1].id), bookends.nameIDs)
        assertEquals(setOf(messages[0].id, messages[1].id), bookends.avatarIDs)
    }

    @Test
    fun selfMessagesNeverShowANameOrAvatar() {
        val prefix = byteArrayOf(0xAA.toByte())
        val messages = listOf(
            sampleMessage(
                testUuid(10),
                timestamp = 100,
                authorName = "Me",
                isFromSelf = true,
                authorKeyPrefix = prefix,
            ),
            sampleMessage(
                testUuid(11),
                timestamp = 160,
                authorName = "Me",
                isFromSelf = true,
                authorKeyPrefix = prefix,
            ),
        )
        val bookends = RoomConversationViewModel.incomingBookends(messages)
        assertTrue(bookends.nameIDs.isEmpty())
        assertTrue(bookends.avatarIDs.isEmpty())
    }

    @Test
    fun threeHundredSecondsSamePrefixIsOneClusterThreeHundredOneIsTwo() {
        val prefix = byteArrayOf(0xAA.toByte())
        val a = sampleMessage(testUuid(10), timestamp = 1000, authorName = "Alice", authorKeyPrefix = prefix)
        val at300 = sampleMessage(testUuid(11), timestamp = 1300, authorName = "Alice", authorKeyPrefix = prefix)
        val at301 = sampleMessage(testUuid(12), timestamp = 1301, authorName = "Alice", authorKeyPrefix = prefix)

        val clustered = RoomConversationViewModel.incomingBookends(listOf(a, at300))
        assertEquals(setOf(a.id), clustered.nameIDs)
        assertEquals(setOf(at300.id), clustered.avatarIDs)

        val split = RoomConversationViewModel.incomingBookends(listOf(a, at301))
        assertEquals(setOf(a.id, at301.id), split.nameIDs)
        assertEquals(setOf(a.id, at301.id), split.avatarIDs)
    }

    @Test
    fun selfMessageBreaksAnIncomingPrefixCluster() {
        val prefix = byteArrayOf(0xAA.toByte())
        val first = sampleMessage(testUuid(10), timestamp = 100, authorName = "Alice", authorKeyPrefix = prefix)
        val me =
            sampleMessage(
                testUuid(11),
                timestamp = 160,
                authorName = "Alice",
                isFromSelf = true,
                authorKeyPrefix = prefix,
            )
        val third = sampleMessage(testUuid(12), timestamp = 220, authorName = "Alice", authorKeyPrefix = prefix)

        val bookends = RoomConversationViewModel.incomingBookends(listOf(first, me, third))
        assertEquals(setOf(first.id, third.id), bookends.nameIDs)
        assertEquals(setOf(first.id, third.id), bookends.avatarIDs)
    }

    @Test
    fun prebakesMcoImageAndMeshSeqOffMainThreadAndClearsOnClose() = runTest {
        TestRustRuntime("mc1-room-prebake-").use { runtime ->
            val session = sampleSession()
            val seqId = testUuid(81)
            val imgId = testUuid(82)
            val mixedId = testUuid(83)
            val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
            val im3 = "im3:g/5WjAL`NA"
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x46 })),
                remoteNodeSessions = listOf(session),
                roomMessages = listOf(
                    sampleMessage(seqId, sessionID = sessionId, timestamp = 100, text = ringtone),
                    sampleMessage(imgId, sessionID = sessionId, timestamp = 200, text = im3),
                    sampleMessage(mixedId, sessionID = sessionId, timestamp = 300, text = "listen $ringtone"),
                ),
            )
            val store = runtime.roomStore { radioId }
            val passwords = InMemoryNodePasswordStore()
            val remoteStore = runtime.remoteNodeStore { radioId }
            val remoteNode = RemoteNodeService(remoteStore, passwords, backgroundScope, runtime.host)
            val service = RoomServerService(
                remoteNode,
                store,
                backgroundScope,
                runtime.host,
                edges = RoomServerEdges(now = { Fixture.NOW }),
            )

            var prebakeNotifications = 0
            val dispatcher = StandardTestDispatcher(testScheduler)
            val vm = RoomConversationViewModel(
                scope = this,
                session = session,
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { service },
                    fetchSession = { id -> store.fetchSession(id) },
                    loadFailedMessage = { Fixture.LOAD_ERROR },
                    sendFailedMessage = { Fixture.SEND_ERROR },
                    computeDispatcher = dispatcher,
                    onPrebaked = { prebakeNotifications += 1 },
                ),
                autoStartPresence = false,
            )

            vm.loadMessages(session)
            assertEquals(3, vm.state.value.messages.size)
            assertTrue(vm.state.value.prebakedMessages.isEmpty())
            advanceUntilIdle()

            assertEquals(1, prebakeNotifications)
            val seqBaked = vm.state.value.prebakedMessages[seqId]
            val imgBaked = vm.state.value.prebakedMessages[imgId]
            val mixedBaked = vm.state.value.prebakedMessages[mixedId]
            assertTrue(seqBaked?.parsedMeshSeq?.isPureSequenceMessage == true)
            assertTrue(seqBaked?.parsedMeshSeq?.contents?.firstOrNull() is MeshSeqContent.Sequence)
            assertTrue(imgBaked?.mcoImage is MCOImageContent.Raster)
            assertEquals("listen", mixedBaked?.parsedMeshSeq?.proseText)
            assertFalse(mixedBaked?.parsedMeshSeq?.isPureSequenceMessage == true)

            vm.dispose()
            assertEquals(1, prebakeNotifications)
        }
    }

    @Test
    fun rustRoomReadStoreAndControllerPreserveChronologicalAscOrderAcrossPages() = runBlocking {
        val runtime = TestRustRuntime(prefix = "room-controller-paging-")
        val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val totalMessages = 60
            val seededIds = List(totalMessages) { index ->
                Uuid("20000000-0000-4000-8000-${(1_000 + index).toString().padStart(12, '0')}")
            }
            val baseTs = 1_700_001_000L
            val session = sampleSession(isConnected = false)
            val rows = seededIds.mapIndexed { index, id ->
                sampleMessage(
                    id = id,
                    sessionID = session.id,
                    text = "room-$index",
                    timestamp = baseTs + index,
                    authorName = "Peer",
                )
            }
            runtime.seedBackup(
                devices = listOf(
                    testDeviceDto(
                        id = Uuid("20000000-0000-4000-8000-000000000021"),
                        radioID = session.radioID,
                    ),
                ),
                remoteNodeSessions = listOf(session),
                roomMessages = rows,
            )
            val roomStore = RustRoomReadStore(runtime.hostProvider)
            val storedSession = kotlin.test.assertNotNull(roomStore.fetchSessionById(session.id))
            val vm = RoomConversationViewModel(
                scope = controllerScope,
                session = storedSession,
                dependencies = RoomConversationViewModel.Dependencies(
                    roomServerService = { null },
                    offlineHistoryStore = { roomStore },
                    loadFailedMessage = { "load failed" },
                    sendFailedMessage = { "send failed" },
                ),
                autoStartPresence = false,
            )
            vm.loadMessages(storedSession)
            assertTrue(vm.state.value.hasMoreOlder)
            assertEquals(seededIds.takeLast(50), vm.state.value.messages.map { it.id })

            vm.loadOlderMessagesPage()
            assertFalse(vm.state.value.hasMoreOlder)
            assertEquals(seededIds, vm.state.value.messages.map { it.id })
            vm.dispose()
        } finally {
            controllerScope.cancel()
            runtime.close()
        }
    }

    private fun sampleSession(
        id: Uuid = sessionId,
        radioID: Uuid = radioId,
        publicKey: ByteArray = testPublicKey(),
        isConnected: Boolean = true,
        unreadCount: Int = 0,
    ): RemoteNodeSessionDto = testRoomSessionDto(
        id = id,
        radioID = radioID,
        publicKey = publicKey,
        name = "Test Room",
        role = RemoteNodeRole.ROOM_SERVER,
        isConnected = isConnected,
        permissionLevel = RoomPermissionLevel.READ_WRITE,
        unreadCount = unreadCount,
    )

    @Suppress("LongParameterList")
    private fun sampleMessage(
        id: Uuid,
        sessionID: Uuid = sessionId,
        text: String = "hello",
        timestamp: Long = 1_720_000_000L,
        isFromSelf: Boolean = false,
        authorName: String? = "Alice",
        statusRawValue: Int = MessageStatus.DELIVERED.raw,
        authorKeyPrefix: ByteArray = byteArrayOf(1, 2, 3, 4),
    ): RoomMessageDto = testRoomMessageDto(
        id = id,
        sessionID = sessionID,
        authorKeyPrefix = authorKeyPrefix,
        text = text,
        timestamp = timestamp,
        createdAt = timestamp.toDouble(),
        isFromSelf = isFromSelf,
        deduplicationKey = "room-${id.value}",
        statusRawValue = statusRawValue,
        authorName = authorName,
    )

    private fun roomContactDto(roomPk: ByteArray): ContactDto = testContactDto(
        id = testUuid(50),
        radioID = radioId,
        publicKey = roomPk,
        name = "Test Room",
        typeRawValue = ContactType.ROOM.raw,
    )
}
