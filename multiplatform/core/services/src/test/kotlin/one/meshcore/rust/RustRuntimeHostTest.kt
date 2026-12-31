package one.meshcore.rust

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.remotenode.NodePasswordLoadOutcome
import one.meshcore.remotenode.NodePasswordScope
import one.meshcore.rustffi.PublicKey
import one.meshcore.rustffi.RadioId
import uniffi.mc1_app.PushEvent
import uniffi.mc1_ffi.FfiConversationKey
import uniffi.mc1_ffi.FfiDeadlineUpdate
import uniffi.mc1_ffi.FfiEventBatch
import uniffi.mc1_ffi.FfiScopedInvalidation
import uniffi.mc1_ffi.FfiSecretLoadResult
import uniffi.mc1_ffi.FfiSecretWriteResult
import uniffi.mc1_store.SecretScope
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RustRuntimeHostTest {
    @Test
    fun runAsyncOpAlwaysDispatchesOffCallerThreadEvenWhenDispatcherNeedsDispatch() = runBlocking {
        val callerThreadName = "mc1-fake-main-thread"
        val fakeMainExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, callerThreadName).apply { isDaemon = true }
        }
        val fakeMainDispatcher = fakeMainExecutor.asCoroutineDispatcher()
        TestRustRuntime("mc1-run-async-op-").use { rt ->
            try {
                val (beforeThread, insideThread) = withContext(fakeMainDispatcher) {
                    val before = Thread.currentThread().name
                    val inside = rt.host.runAsyncOp { _, _ -> Thread.currentThread().name }
                    before to inside
                }
                assertTrue(
                    beforeThread.startsWith(callerThreadName),
                    "Positive witness: caller started on fake main thread (got $beforeThread)",
                )
                assertFalse(
                    insideThread.startsWith(callerThreadName),
                    "runAsyncOp must dispatch off caller thread (got $insideThread)",
                )
            } finally {
                fakeMainDispatcher.close()
                fakeMainExecutor.shutdownNow()
            }
        }
    }

    @Test
    fun observeRadioScopeFiltersByTargetRadioAndAcceptsGlobalAndDroppedBits(): Unit = runBlocking {
        val radioA = RadioId.fromString("A0000000-0000-0000-0000-000000000001")
        val radioB = RadioId.fromString("B0000000-0000-0000-0000-000000000002")
        TestRustRuntime("mc1-scoped-radio-").use { rt ->
            val countA = AtomicInteger(0)
            val countB = AtomicInteger(0)
            val observedA = MutableStateFlow(0)
            val observedB = MutableStateFlow(0)
            val jobA = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                rt.host.observeRadioScope(radioA, { it.contacts }) { countA.incrementAndGet() }
                    .collect { observedA.value = it }
            }
            val jobB = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                rt.host.observeRadioScope(radioB, { it.contacts }) { countB.incrementAndGet() }
                    .collect { observedB.value = it }
            }
            try {
                withTimeout(TIMEOUT_MS) {
                    observedA.first { it == 1 }
                    observedB.first { it == 1 }
                }

                rt.host.eventObserver.onEvents(
                    scopedBatch(
                        scopedInvalidations = listOf(
                            FfiScopedInvalidation(radioB, DirtyScopeBits.CONTACTS.toUByte()),
                        ),
                    ),
                )
                withTimeout(TIMEOUT_MS) { observedB.first { it == 2 } }
                assertEquals(1, observedA.value)

                rt.host.eventObserver.onEvents(
                    scopedBatch(
                        scopedInvalidations = listOf(
                            FfiScopedInvalidation(radioA, DirtyScopeBits.MESSAGES.toUByte()),
                        ),
                    ),
                )
                rt.host.eventObserver.onEvents(
                    scopedBatch(
                        scopedInvalidations = listOf(
                            FfiScopedInvalidation(null, DirtyScopeBits.CONTACTS.toUByte()),
                        ),
                    ),
                )
                withTimeout(TIMEOUT_MS) {
                    observedA.first { it == 2 }
                    observedB.first { it == 3 }
                }

                rt.host.eventObserver.onEvents(
                    scopedBatch(droppedDirtyScopesBits = DirtyScopeBits.CONTACTS.toUByte()),
                )
                withTimeout(TIMEOUT_MS) {
                    observedA.first { it == 3 }
                    observedB.first { it == 4 }
                }
            } finally {
                jobA.cancel()
                jobB.cancel()
            }
        }
    }

    @Test
    fun observeConversationMessagesFiltersByKeyAndFallsBackOnOverflowOrDropped(): Unit = runBlocking {
        val radioA = RadioId.fromString("A0000000-0000-0000-0000-000000000011")
        val contact1Bytes = ByteArray(16) { 0x11 }
        val contact2Bytes = ByteArray(16) { 0x22 }
        val conv1 = FfiConversationKey.Direct(radioA, contact1Bytes)
        val conv2 = FfiConversationKey.Direct(radioA, contact2Bytes)
        TestRustRuntime("mc1-scoped-conv-").use { rt ->
            val count1 = AtomicInteger(0)
            val count2 = AtomicInteger(0)
            val observed1 = MutableStateFlow(0)
            val observed2 = MutableStateFlow(0)
            val job1 = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                rt.host.observeConversationMessages(radioA, conv1) { count1.incrementAndGet() }
                    .collect { observed1.value = it }
            }
            val job2 = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                rt.host.observeConversationMessages(radioA, conv2) { count2.incrementAndGet() }
                    .collect { observed2.value = it }
            }
            try {
                withTimeout(TIMEOUT_MS) {
                    observed1.first { it == 1 }
                    observed2.first { it == 1 }
                }

                rt.host.eventObserver.onEvents(
                    scopedBatch(
                        scopedInvalidations = listOf(
                            FfiScopedInvalidation(radioA, DirtyScopeBits.MESSAGES.toUByte()),
                        ),
                        changedConversations = listOf(
                            FfiConversationKey.Direct(radioA, contact1Bytes.copyOf()),
                        ),
                    ),
                )
                withTimeout(TIMEOUT_MS) { observed1.first { it == 2 } }
                assertEquals(1, observed2.value)

                rt.host.eventObserver.onEvents(
                    scopedBatch(
                        scopedInvalidations = listOf(
                            FfiScopedInvalidation(radioA, DirtyScopeBits.MESSAGES.toUByte()),
                        ),
                        changedConversations = listOf(
                            FfiConversationKey.Direct(radioA, contact1Bytes.copyOf()),
                        ),
                        changedConversationsOverflowed = true,
                    ),
                )
                withTimeout(TIMEOUT_MS) {
                    observed1.first { it == 3 }
                    observed2.first { it == 2 }
                }

                rt.host.eventObserver.onEvents(
                    scopedBatch(droppedDirtyScopesBits = DirtyScopeBits.MESSAGES.toUByte()),
                )
                withTimeout(TIMEOUT_MS) {
                    observed1.first { it == 4 }
                    observed2.first { it == 3 }
                }
            } finally {
                job1.cancel()
                job2.cancel()
            }
        }
    }

    @Test
    fun secretStoreTimesOutInsteadOfBlockingIndefinitelyAndZeroizesInputBuffer() {
        val gate = CompletableDeferred<Unit>()
        val store = object : BinaryNodePasswordStore {
            override suspend fun storeSecretUtf8(
                scope: NodePasswordScope,
                publicKey: ByteArray,
                secretUtf8: ByteArray,
            ) {
                gate.await()
            }

            override suspend fun retrieveSecretUtf8Outcome(
                scope: NodePasswordScope,
                publicKey: ByteArray,
            ): BinarySecretLoadOutcome {
                gate.await()
                return BinarySecretLoadOutcome.NotFound
            }

            override suspend fun storePassword(scope: NodePasswordScope, publicKey: ByteArray, password: String) {
                gate.await()
            }

            override suspend fun retrievePasswordOutcome(
                scope: NodePasswordScope,
                publicKey: ByteArray,
            ): NodePasswordLoadOutcome {
                gate.await()
                return NodePasswordLoadOutcome.NotFound
            }

            override suspend fun deletePassword(scope: NodePasswordScope, publicKey: ByteArray) {
                gate.await()
            }

            override suspend fun hasPassword(scope: NodePasswordScope, publicKey: ByteArray): Boolean = false
        }
        val ffiStore = NodePasswordFfiSecretStore(store, Dispatchers.IO, timeoutMs = 80L)
        val pk = PublicKey.fromBytes(ByteArray(32) { 0x42 })
        val secretBytes = "super-secret".encodeToByteArray()
        try {
            val loadResult = ffiStore.loadSecret(SecretScope.REMOTE_ADMIN, pk)
            assertIs<FfiSecretLoadResult.IoError>(loadResult)
            assertTrue(loadResult.message.contains("timed out"))

            val saveResult = ffiStore.saveSecret(SecretScope.REMOTE_ADMIN, pk, secretBytes)
            assertIs<FfiSecretWriteResult.IoError>(saveResult)
            assertContentEquals(ByteArray(secretBytes.size), secretBytes)
        } finally {
            gate.complete(Unit)
            ffiStore.close()
        }
    }

    @Test
    fun discoveredNodesEpochSkipsUnrelatedContactMutationsAndFiresOnGenuineDiscoveryUpdates(): Unit = runBlocking {
        val radioA = RadioId.fromString("A0000000-0000-0000-0000-000000000021")
        val contactIdBytes = ByteArray(16) { 0x33 }
        val directKey = FfiConversationKey.Direct(radioA, contactIdBytes)
        TestRustRuntime("mc1-discovered-scope-").use { rt ->
            val contactsLoads = AtomicInteger(0)
            val discoveredLoads = AtomicInteger(0)
            val observedContacts = MutableStateFlow(0)
            val observedDiscovered = MutableStateFlow(0)
            val contactsJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                rt.host.observeRadioScope(radioA, { it.contacts }) { contactsLoads.incrementAndGet() }
                    .collect { observedContacts.value = it }
            }
            val discoveredJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                rt.host.observeRadioScope(radioA, { it.discoveredNodes }) { discoveredLoads.incrementAndGet() }
                    .collect { observedDiscovered.value = it }
            }
            try {
                withTimeout(TIMEOUT_MS) {
                    observedContacts.first { it == 1 }
                    observedDiscovered.first { it == 1 }
                }

                // Unrelated DM / unread-clear / local-fields / watchlist mutations must bump contacts, not discovered.
                rt.host.eventObserver.onEvents(
                    scopedBatch(
                        scopedInvalidations = listOf(
                            FfiScopedInvalidation(
                                radioA,
                                (DirtyScopeBits.CONTACTS or DirtyScopeBits.MESSAGES).toUByte(),
                            ),
                        ),
                        changedConversations = listOf(directKey),
                    ),
                )
                withTimeout(TIMEOUT_MS) { observedContacts.first { it == 2 } }
                rt.host.eventObserver.onEvents(
                    scopedBatch(
                        scopedInvalidations = listOf(
                            FfiScopedInvalidation(radioA, DirtyScopeBits.CONTACTS.toUByte()),
                        ),
                        changedConversations = listOf(directKey),
                    ),
                )
                withTimeout(TIMEOUT_MS) { observedContacts.first { it == 3 } }
                rt.host.eventObserver.onEvents(
                    scopedBatch(
                        scopedInvalidations = listOf(
                            FfiScopedInvalidation(
                                radioA,
                                (DirtyScopeBits.CONTACTS or DirtyScopeBits.WATCHLIST).toUByte(),
                            ),
                        ),
                    ),
                )
                withTimeout(TIMEOUT_MS) { observedContacts.first { it == 4 } }
                assertEquals(1, observedDiscovered.value)

                // Coalesced advert + DM batch must still trigger discoveredNodes reload.
                rt.host.eventObserver.onEvents(
                    scopedBatch(
                        events = listOf(
                            PushEvent.ContactAdvertisementApplied(
                                radioId = radioA,
                                publicKey = PublicKey.fromBytes(ByteArray(32) { 0x77 }),
                            ),
                        ),
                        scopedInvalidations = listOf(
                            FfiScopedInvalidation(
                                radioA,
                                (DirtyScopeBits.CONTACTS or DirtyScopeBits.MESSAGES).toUByte(),
                            ),
                        ),
                        changedConversations = listOf(directKey),
                    ),
                )
                withTimeout(TIMEOUT_MS) {
                    observedContacts.first { it == 5 }
                    observedDiscovered.first { it == 2 }
                }

                // Pure per-radio CONTACTS invalidation (clear/remove/touchContactHeard) reloads discoveredNodes.
                rt.host.eventObserver.onEvents(
                    scopedBatch(
                        scopedInvalidations = listOf(
                            FfiScopedInvalidation(radioA, DirtyScopeBits.CONTACTS.toUByte()),
                        ),
                    ),
                )
                withTimeout(TIMEOUT_MS) {
                    observedContacts.first { it == 6 }
                    observedDiscovered.first { it == 3 }
                }

                // Global CONTACTS invalidation (backup commit / erase) reloads discoveredNodes.
                rt.host.eventObserver.onEvents(
                    scopedBatch(
                        scopedInvalidations = listOf(
                            FfiScopedInvalidation(null, DirtyScopeBits.CONTACTS.toUByte()),
                        ),
                    ),
                )
                withTimeout(TIMEOUT_MS) {
                    observedContacts.first { it == 7 }
                    observedDiscovered.first { it == 4 }
                }
            } finally {
                contactsJob.cancel()
                discoveredJob.cancel()
            }
        }
    }

    private fun scopedBatch(
        events: List<PushEvent> = emptyList(),
        scopedInvalidations: List<FfiScopedInvalidation> = emptyList(),
        changedConversations: List<FfiConversationKey> = emptyList(),
        changedConversationsOverflowed: Boolean = false,
        droppedDirtyScopesBits: UByte = 0u,
    ): FfiEventBatch = FfiEventBatch(
        transportControl = emptyList(),
        deadlineUpdate = FfiDeadlineUpdate.Unchanged,
        events = events,
        rxPulses = emptyList(),
        rxLogEntries = emptyList(),
        scopedInvalidations = scopedInvalidations,
        changedConversations = changedConversations,
        changedConversationsOverflowed = changedConversationsOverflowed,
        droppedDirtyScopesBits = droppedDirtyScopesBits,
    )

    private companion object {
        const val TIMEOUT_MS = 5_000L
    }
}
