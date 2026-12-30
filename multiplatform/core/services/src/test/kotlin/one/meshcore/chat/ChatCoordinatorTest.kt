package one.meshcore.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.MessageDto
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustChatThreadStore
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatCoordinatorTest {
    private val conversationId = ChatConversationID.dm(ChatFixtures.RADIO, ChatFixtures.CONTACT)

    private fun sampleInputs(id: Uuid): MessageBuildInputs = MessageBuildInputs(
        messageID = id,
        baseColor = BaseColorSlot.INCOMING,
        senderResolution = NodeNameResolution(displayName = "Sender", matchKind = NodeNameMatchKind.EXACT),
        showTimestamp = false,
        showDirectionGap = false,
        showSenderName = false,
        showNewMessagesDivider = false,
    )

    private suspend inline fun TestScope.withCoordinator(
        messages: List<MessageDto> = emptyList(),
        wrapStore: (ChatCoordinatorStore) -> ChatCoordinatorStore = { it },
        block: suspend (ChatCoordinator, ChatCoordinatorStore) -> Unit,
    ) {
        TestRustRuntime("mc1-coord-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            if (messages.isNotEmpty()) {
                runtime.seedBackup(
                    devices = listOf(testDeviceDto(radioID = ChatFixtures.RADIO, publicKey = ByteArray(32) { 0x01 })),
                    contacts = listOf(ChatFixtures.contact(name = "Pat", id = ChatFixtures.CONTACT)),
                    messages = messages,
                )
            }
            val store = wrapStore(RustChatThreadStore({ ChatFixtures.RADIO }, runtime.hostProvider))
            val coordinator = ChatCoordinator(
                conversationID = conversationId,
                store = store,
                scope = backgroundScope,
                computeDispatcher = StandardTestDispatcher(testScheduler),
            )
            block(coordinator, store)
        }
    }

    @Test
    fun `append update remove and renderStateID mutations behave consistently`() = runTest {
        withCoordinator { coordinator, _ ->
            val message = ChatFixtures.message(text = "before")
            val initial = coordinator.renderStateID

            assertTrue(coordinator.append(message))
            assertEquals(1, coordinator.messages.size)
            assertEquals(message, coordinator.messagesByID[message.id])
            assertEquals(initial + 1uL, coordinator.renderStateID)

            val idAfterInsert = coordinator.renderStateID
            assertFalse(coordinator.append(message))
            assertEquals(1, coordinator.messages.size)
            assertEquals(idAfterInsert, coordinator.renderStateID)

            coordinator.update(ChatFixtures.freshUuid()) { it.copy(text = "x") }
            assertEquals(idAfterInsert, coordinator.renderStateID)

            coordinator.update(message.id) { it.copy(text = "after") }
            assertEquals("after", coordinator.messages.first().text)
            assertEquals("after", coordinator.messagesByID[message.id]?.text)
            assertEquals(idAfterInsert + 1uL, coordinator.renderStateID)

            val beforeBatch = coordinator.renderStateID
            coordinator.replaceAll(listOf(ChatFixtures.message()))
            coordinator.append(ChatFixtures.message())
            coordinator.remove(coordinator.messages[0].id)
            coordinator.updateRenderState { it.copy(hasMoreMessages = false, totalFetchedCount = 12) }
            assertEquals(beforeBatch + 4uL, coordinator.renderStateID)
            assertFalse(coordinator.renderState.hasMoreMessages)
            assertEquals(12, coordinator.renderState.totalFetchedCount)
        }
    }

    @Test
    fun `rebuildItems and setRenderState apply on matching ID and reject stale builds`() = runTest {
        withCoordinator { coordinator, _ ->
            val message = ChatFixtures.message()
            coordinator.append(message)

            var invalidated = 0
            coordinator.renderStateInvalidated = { invalidated += 1 }

            coordinator.rebuildItems(listOf(message to sampleInputs(message.id)), EnvInputs.DEFAULT)
            coordinator.append(ChatFixtures.message())
            testScheduler.runCurrent()
            assertTrue(coordinator.renderState.items.isEmpty())
            assertEquals(1, invalidated)

            coordinator.rebuildItems(listOf(message to sampleInputs(message.id)), EnvInputs.DEFAULT)
            testScheduler.runCurrent()
            assertEquals(listOf(message.id), coordinator.renderState.items.map { it.id })

            val currentID = coordinator.renderStateID
            assertTrue(coordinator.setRenderState(ChatRenderState.EMPTY.copy(hasMoreMessages = false), currentID))
            assertFalse(coordinator.renderState.hasMoreMessages)

            val staleID = coordinator.renderStateID
            coordinator.append(ChatFixtures.message())
            assertFalse(coordinator.setRenderState(ChatRenderState.EMPTY.copy(hasMoreMessages = true), staleID))
            assertFalse(coordinator.renderState.hasMoreMessages)
        }
    }

    @Test
    fun `enqueueReload unions IDs refreshes DTOs skips unknown and collapses bursts`() = runTest {
        val overrides = mutableMapOf<Uuid, MessageDto>()
        val first = ChatFixtures.message(status = MessageStatus.DM_PENDING)
        val second = ChatFixtures.message(status = MessageStatus.DM_PENDING)
        val pagedOut = ChatFixtures.message(status = MessageStatus.DM_SENT)
        val gate = CompletableDeferred<Unit>()
        var gatedFirst = false

        withCoordinator(
            messages = listOf(first, second, pagedOut),
            wrapStore = { base ->
                object : ChatCoordinatorStore by base {
                    override suspend fun fetchMessage(id: Uuid): MessageDto? {
                        if (!gatedFirst && id == first.id) {
                            gatedFirst = true
                            gate.await()
                        }
                        return overrides[id] ?: base.fetchMessage(id)
                    }

                    override suspend fun fetchMessages(ids: List<Uuid>): Map<Uuid, MessageDto> = buildMap {
                        for (id in ids) fetchMessage(id)?.let { put(id, it) }
                    }
                }
            },
        ) { coordinator, _ ->
            coordinator.append(first)
            coordinator.append(second)
            overrides[first.id] = first.copy(status = MessageStatus.DM_SENT)
            overrides[second.id] = second.copy(status = MessageStatus.DM_DELIVERED)

            val rebuilt = mutableListOf<Any>()
            coordinator.renderItemRebuilder = { rebuilt.add(it) }

            coordinator.enqueueReload(setOf(first.id, pagedOut.id))
            assertTrue(coordinator.pendingReloadIDs.contains(first.id))
            assertTrue(coordinator.reloadInFlight)
            testScheduler.runCurrent()
            assertEquals(1, coordinator.coalescedReloadLaunches)

            coordinator.enqueueReload(second.id)
            assertEquals(1, coordinator.coalescedReloadLaunches)

            gate.complete(Unit)
            testScheduler.runCurrent()

            assertEquals(1, coordinator.coalescedReloadLaunches)
            assertFalse(coordinator.reloadInFlight)
            assertEquals(MessageStatus.DM_SENT, coordinator.messagesByID[first.id]?.status)
            assertEquals(MessageStatus.DM_DELIVERED, coordinator.messagesByID[second.id]?.status)
            assertTrue(first.id in rebuilt)
            assertTrue(second.id in rebuilt)
            assertFalse(pagedOut.id in rebuilt)
        }
    }

    @Test
    fun `a null fetch for a held id triggers a hard reset that refetches the loaded window`() = runTest {
        val rows = List(60) { index ->
            val ts = (index + 1) * 1_000L
            ChatFixtures.dmMessage(timestamp = ts, createdAt = ts.toDouble())
        }
        withCoordinator(messages = rows) { coordinator, _ ->
            coordinator.replaceAll(rows)
            coordinator.updateRenderState { it.copy(hasMoreMessages = false, totalFetchedCount = rows.size) }

            val ghost = ChatFixtures.dmMessage(timestamp = 99_000L, createdAt = 99_000.0)
            coordinator.append(ghost)

            var invalidated = 0
            coordinator.renderStateInvalidated = { invalidated += 1 }

            coordinator.enqueueReload(ghost.id)
            testScheduler.runCurrent()

            assertEquals(rows.map { it.id }, coordinator.messages.map { it.id })
            assertEquals(ChatRenderState.LoadPhase.LOADED, coordinator.renderState.phase)
            assertEquals(rows.size, coordinator.renderState.totalFetchedCount)
            assertFalse(coordinator.renderState.hasMoreMessages)
            assertFalse(coordinator.hardResetInFlight)
            assertEquals(1, invalidated)
        }
    }

    @Test
    fun `applyStatusUpdate enforces status guards preserves rtt and updates rendered items`() = runTest {
        withCoordinator { coordinator, _ ->
            val message = ChatFixtures.message(status = MessageStatus.DM_PENDING).copy(roundTripTime = 1234L)
            coordinator.append(message)
            coordinator.rebuildItems(listOf(message to sampleInputs(message.id)), EnvInputs.DEFAULT)
            testScheduler.runCurrent()

            coordinator.applyStatusUpdate(message.id, MessageStatus.DM_SENT)
            val item = coordinator.renderState.items.single()
            assertEquals(MessageStatus.DM_SENT, item.envelope.status)
            assertEquals(MessageStatus.DM_SENT, item.footer.status)

            coordinator.applyStatusUpdate(message.id, MessageStatus.DM_DELIVERED)
            assertEquals(1234L, coordinator.messagesByID[message.id]?.roundTripTime)
            assertEquals(MessageStatus.DM_DELIVERED, coordinator.messagesByID[message.id]?.status)

            val failedMsg = ChatFixtures.message(status = MessageStatus.DM_PENDING)
            coordinator.append(failedMsg)
            coordinator.applyStatusUpdate(failedMsg.id, MessageStatus.DM_FAILED)
            coordinator.applyStatusUpdate(failedMsg.id, MessageStatus.DM_PENDING)
            assertEquals(MessageStatus.DM_FAILED, coordinator.messagesByID[failedMsg.id]?.status)
            coordinator.applyStatusUpdate(failedMsg.id, MessageStatus.DM_PENDING, userInitiated = true)
            assertEquals(MessageStatus.DM_PENDING, coordinator.messagesByID[failedMsg.id]?.status)
        }
    }

    @Test
    fun `load phase transitions and shared registry instance stay consistent`() = runTest {
        TestRustRuntime("mc1-coord-phase-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            val registry = ChatCoordinatorRegistry(
                store = RustChatThreadStore({ ChatFixtures.RADIO }, runtime.hostProvider),
                scope = backgroundScope,
                computeDispatcher = StandardTestDispatcher(testScheduler),
            )
            val a = registry.coordinator(conversationId)
            val b = registry.coordinator(conversationId)
            assertTrue(a === b)
            assertEquals(ChatRenderState.LoadPhase.UNINITIALIZED, a.renderState.phase)

            val beforeLoading = a.renderStateID
            a.beginLoading()
            assertEquals(ChatRenderState.LoadPhase.LOADING, a.renderState.phase)
            assertEquals(beforeLoading + 1uL, a.renderStateID)
            a.beginLoading()
            assertEquals(beforeLoading + 1uL, a.renderStateID)

            a.replaceAll(emptyList())
            assertEquals(ChatRenderState.LoadPhase.LOADED, a.renderState.phase)
            assertEquals(ChatRenderState.LoadPhase.LOADED, b.renderState.phase)
            val afterLoaded = a.renderStateID
            a.markLoaded()
            assertEquals(afterLoaded, a.renderStateID)
        }
    }

    @Test
    fun `a failed reload fetch does not wedge later reloads`() = runTest {
        var shouldThrow = true
        val initial = ChatFixtures.message(status = MessageStatus.DM_PENDING)
        val updated = initial.copy(status = MessageStatus.DM_SENT)
        withCoordinator(
            messages = listOf(initial),
            wrapStore = { base ->
                object : ChatCoordinatorStore by base {
                    override suspend fun fetchMessage(id: Uuid): MessageDto? {
                        if (shouldThrow) error("transient db failure")
                        return if (id == initial.id) updated else base.fetchMessage(id)
                    }

                    override suspend fun fetchMessages(ids: List<Uuid>): Map<Uuid, MessageDto> {
                        if (shouldThrow) error("transient db failure")
                        return buildMap {
                            for (id in ids) fetchMessage(id)?.let { put(id, it) }
                        }
                    }
                }
            },
        ) { coordinator, _ ->
            coordinator.append(initial)

            coordinator.enqueueReload(initial.id)
            testScheduler.runCurrent()
            assertFalse(coordinator.reloadInFlight)

            shouldThrow = false
            coordinator.enqueueReload(initial.id)
            testScheduler.runCurrent()

            assertFalse(coordinator.reloadInFlight)
            assertEquals(MessageStatus.DM_SENT, coordinator.messagesByID[initial.id]?.status)
        }
    }

    @Test
    fun `rebuildItems clears buildItemsJob after apply without invoking onCancel`() = runTest {
        withCoordinator { coordinator, _ ->
            val message = ChatFixtures.message(text = "hello")
            coordinator.append(message)
            var cancelled = 0
            var applied = 0

            coordinator.rebuildItems(
                inputs = listOf(message to sampleInputs(message.id)),
                envInputs = EnvInputs.DEFAULT,
                onCancel = { cancelled += 1 },
                postApply = { applied += 1 },
            )
            testScheduler.runCurrent()

            assertEquals(1, applied)
            assertEquals(0, cancelled)
            assertEquals(listOf(message.id), coordinator.renderState.items.map { it.id })
            assertNull(coordinator.buildItemsJob)
        }
    }

    @Test
    fun `failed batch reload does not fall back to N plus 1 single message fetches`() = runTest {
        val messages = List(4) { idx -> ChatFixtures.message(text = "m$idx", status = MessageStatus.DM_PENDING) }
        var batchCalls = 0
        var singleCalls = 0
        var failBatch = true

        withCoordinator(
            messages = messages,
            wrapStore = { base ->
                object : ChatCoordinatorStore by base {
                    override suspend fun fetchMessage(id: Uuid): MessageDto? {
                        singleCalls += 1
                        return base.fetchMessage(id)
                    }

                    override suspend fun fetchMessages(ids: List<Uuid>): Map<Uuid, MessageDto> {
                        batchCalls += 1
                        if (failBatch) error("db locked")
                        return base.fetchMessages(ids)
                    }
                }
            },
        ) { coordinator, _ ->
            messages.forEach { coordinator.append(it) }

            coordinator.enqueueReload(messages.map { it.id }.toSet())
            testScheduler.runCurrent()

            assertEquals(1, batchCalls)
            assertEquals(0, singleCalls)
            assertFalse(coordinator.reloadInFlight)

            failBatch = false
            coordinator.enqueueReload(messages.map { it.id }.toSet())
            testScheduler.runCurrent()

            assertEquals(2, batchCalls)
            assertEquals(0, singleCalls)
            assertFalse(coordinator.reloadInFlight)
        }
    }

    @Test
    fun `concurrent scroll render waits and render state updates never double resume or leak`() = runBlocking {
        TestRustRuntime("mc1-coord-race-", ioDispatcher = Dispatchers.IO).use { runtime ->
            val store = RustChatThreadStore({ ChatFixtures.RADIO }, runtime.hostProvider)
            val coordinator = ChatCoordinator(
                conversationID = conversationId,
                store = store,
                scope = this,
                computeDispatcher = Dispatchers.Default,
            )
            repeat(64) { iteration ->
                val targetId = ChatFixtures.freshUuid()
                coordinator.updateRenderState {
                    ChatRenderState.EMPTY.copy(hasMoreMessages = true, totalFetchedCount = iteration)
                }
                val waiterJob = launch(Dispatchers.Default) {
                    coordinator.waitForHonorableScrollRender(targetId)
                }
                val updaterJob = launch(Dispatchers.Default) {
                    coordinator.updateRenderState {
                        it.copy(
                            hasMoreMessages = false,
                            totalFetchedCount = iteration + 1,
                        )
                    }
                }
                waiterJob.join()
                updaterJob.join()
                assertNull(coordinator.scrollRenderWaiter)
            }
        }
    }
}
