package one.meshcore.pathedit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.ConnectionMethod
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.ControllableRustClock
import one.meshcore.rust.ControllableWakefulScheduler
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testDeviceDto
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.PushEvent
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PathManagementViewModelTest {
    @Test
    fun insertAddsAtEndAndRespectsPathCapacity() = runTest {
        val vm = viewModel(service = null, hashSize = 3)
        vm.setInsertionIntent(AddHopIntent.APPEND)
        vm.insert(PathEditFixtures.key(0x01), "A")
        runCurrent()
        assertEquals(1, vm.state.value.editablePath.size)
        assertEquals(AddHopIntent.APPEND, vm.state.value.insertionIntent)
        assertContentEquals(PathEditFixtures.key(0x01), vm.state.value.recentPublicKeys[0])

        repeat(vm.maxHopCount() - 1) { i -> vm.insert(PathEditFixtures.key(i + 2, i + 2, i + 2), "H$i") }
        assertTrue(vm.isPathFull())
        vm.insert(PathEditFixtures.key(0xFF, 0xFF, 0xFF), "Overflow")
        assertEquals(vm.maxHopCount(), vm.state.value.editablePath.size)
    }

    @Test
    fun localPathEditsKeepRadioQuiet() = runTest {
        var serviceReads = 0
        val vm = PathManagementViewModel(
            scope = backgroundScope,
            recents = RecentHopsStore(InMemoryPreferencesStore()),
            dependencies = PathManagementViewModel.Dependencies(
                contactService = { null.also { serviceReads += 1 } },
                radioId = { null },
                errorText = { LOCALIZED_ERROR },
            ),
        )
        vm.removeRepeater(0)
        vm.moveRepeater(0, 1)
        vm.setInsertionIntent(AddHopIntent.APPEND)
        vm.insert(PathEditFixtures.key(0x01), "A")
        vm.insert(PathEditFixtures.key(0x02), "B")
        vm.moveRepeater(0, 2)
        vm.removeRepeater(0)
        vm.setInsertionIntent(null)
        runCurrent()

        assertEquals(0, serviceReads)
        assertNull(vm.state.value.insertionIntent)
        assertContentEquals(PathEditFixtures.key(0x01), vm.state.value.editablePath.single().publicKey)
    }

    @Test
    fun initializeClearsStaleInsertionIntent() = runTest {
        withContactStore { store ->
            val vm = viewModel(service = null, store = store)
            vm.setInsertionIntent(AddHopIntent.APPEND)
            vm.initializeEditablePath(target())
            assertNull(vm.state.value.insertionIntent)
            assertTrue(vm.state.value.editablePath.isEmpty())
        }
    }

    @Test
    fun initializeResolvesPublicKeyForUniqueContact() = runTest {
        val fullKey = PathEditFixtures.key(0xA1, 0xB2, 0xC3)
        val repeater = PathEditFixtures.contact(
            name = "Hop1",
            publicKey = fullKey,
            type = ContactType.REPEATER,
            radioID = radio,
            id = PathEditFixtures.uuid(1),
        )
        val contact = target(outPathLength = 0x01, outPath = byteArrayOf(0xA1.toByte()))
        withContactStore(repeater, contact) { store ->
            val vm = viewModel(service = null, store = store)
            vm.loadContacts(radio)
            vm.initializeEditablePath(contact)
            assertEquals(1, vm.state.value.editablePath.size)
            assertContentEquals(fullKey, vm.state.value.editablePath[0].publicKey)
            assertEquals("Hop1", vm.state.value.editablePath[0].resolvedName)
        }
    }

    @Test
    fun initializeNarrowsWiderStoredHopsWhenResolutionFails() = runTest {
        val contact = target(outPathLength = 0x41, outPath = byteArrayOf(0xA1.toByte(), 0xB2.toByte()))
        withContactStore(contact) { store ->
            val vm = viewModel(service = null, store = store, hashSize = 1)
            vm.loadContacts(radio)
            vm.initializeEditablePath(contact)
            assertEquals(1, vm.state.value.editablePath.size)
            assertContentEquals(byteArrayOf(0xA1.toByte()), vm.state.value.editablePath[0].hashBytes)
            assertNull(vm.state.value.editablePath[0].publicKey)
        }
    }

    @Test
    fun initializeReslicesResolvedHopToDeviceHashSize() = runTest {
        val fullKey = PathEditFixtures.key(0xA1, 0xB2, 0xC3)
        val repeater = PathEditFixtures.contact(
            name = "Hop1",
            publicKey = fullKey,
            type = ContactType.REPEATER,
            radioID = radio,
            id = PathEditFixtures.uuid(1),
        )
        val contact = target(outPathLength = 0x41, outPath = byteArrayOf(0xA1.toByte(), 0xB2.toByte()))
        withContactStore(repeater, contact) { store ->
            val vm = viewModel(service = null, store = store, hashSize = 1)
            vm.loadContacts(radio)
            vm.initializeEditablePath(contact)
            assertEquals(1, vm.state.value.editablePath.size)
            assertContentEquals(fullKey, vm.state.value.editablePath[0].publicKey)
            assertContentEquals(byteArrayOf(0xA1.toByte()), vm.state.value.editablePath[0].hashBytes)
        }
    }

    @Test
    fun loadContactsClearsTheListsWhenTheReadFails() = runTest {
        var fail = false
        val hop = PathEditFixtures.contact(name = "Hop", radioID = radio, id = PathEditFixtures.uuid(3))
        withContactStore(hop) { backing ->
            val throwing = object : ContactStore by backing {
                override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> {
                    if (fail) error("db locked")
                    return backing.fetchContacts(radioID)
                }
            }
            val vm = viewModel(service = null, store = throwing)
            vm.loadContacts(radio)
            assertEquals(listOf("Hop"), vm.state.value.allContacts.map { it.name })

            fail = true
            vm.loadContacts(radio, forceReload = true)

            assertTrue(vm.state.value.allContacts.isEmpty())
            assertTrue(vm.state.value.availableRepeaters.isEmpty())
            assertTrue(vm.state.value.availableRooms.isEmpty())
            assertTrue(vm.state.value.discoveredNodes.isEmpty())
        }
    }

    @Test
    fun loadContactsPropagatesCancellationAndKeepsTheLoadedLists() = runTest {
        val cancelled = CancellationException("superseded")
        var cancel = false
        val hop = PathEditFixtures.contact(name = "Hop", radioID = radio, id = PathEditFixtures.uuid(3))
        withContactStore(hop) { backing ->
            val throwing = object : ContactStore by backing {
                override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> {
                    if (cancel) throw cancelled
                    return backing.fetchContacts(radioID)
                }
            }
            val vm = viewModel(service = null, store = throwing)
            vm.loadContacts(radio)
            assertEquals(listOf("Hop"), vm.state.value.allContacts.map { it.name })

            cancel = true
            assertSame(cancelled, assertFailsWith<CancellationException> { vm.loadContacts(radio, forceReload = true) })
            assertEquals(listOf("Hop"), vm.state.value.allContacts.map { it.name })
        }
    }

    @Test
    fun saveEditedPathEncodesAndPersistsWholePath() = runTest {
        val contact = target()
        withPathHarness(listOf(contact)) { h ->
            var refreshed = false
            val vm = viewModel(
                h.service,
                hashSize = 1,
                options = PathOptions(onRefresh = { refreshed = true }),
            )
            vm.insert(PathEditFixtures.key(0xA1, 0xB2), "H1")
            val ok = vm.saveEditedPath(contact)
            assertTrue(ok)
            assertTrue(refreshed)
            val saved = h.runtime.contactStore.fetchContact(radio, contact.publicKey)
            assertEquals(0x01, saved?.outPathLength)
            assertContentEquals(byteArrayOf(0xA1.toByte()), saved?.outPath)
        }
    }

    @Test
    fun saveEditedPathEncodesAtTheDeviceHashSize() = runTest {
        val contact = target()
        withPathHarness(listOf(contact)) { h ->
            val vm = viewModel(h.service, hashSize = 2)
            vm.insert(PathEditFixtures.key(0xA1, 0xB2, 0xC3), "H1")
            assertTrue(vm.saveEditedPath(contact))
            val saved = h.runtime.contactStore.fetchContact(radio, contact.publicKey)
            assertEquals(0x41, saved?.outPathLength)
            assertContentEquals(byteArrayOf(0xA1.toByte(), 0xB2.toByte()), saved?.outPath)
        }
    }

    @Test
    fun saveEditedPathRejectionSetsError() = runTest {
        val contact = target(outPathLength = 0x01, outPath = byteArrayOf(0xA1.toByte()))
        withContactStore(contact) { store, service ->
            val vm = viewModel(service = service, store = store, hashSize = 2)
            vm.loadContacts(radio)
            vm.initializeEditablePath(contact)
            val ok = vm.saveEditedPath(contact)
            assertFalse(ok)
            assertIs<PathEditError.HopResizeRequired>(vm.state.value.errorMessage)
        }
    }

    @Test
    fun saveEditedPathRadioFaultSetsErrorAndClearsBusy() = runTest {
        val contact = target()
        withPathHarness(
            contacts = listOf(contact),
            linkConfigurator = {
                commandInterceptor = { cmd, _ ->
                    if (cmd == CMD_UPDATE_CONTACT) listOf(byteArrayOf(TestMeshLink.RESP_ERR, 0x01)) else null
                }
            },
        ) { h ->
            val vm = viewModel(h.service, hashSize = 1)
            vm.insert(PathEditFixtures.key(0xA1, 0xB2), "H1")
            val ok = vm.saveEditedPath(contact)
            assertFalse(ok)
            val error = vm.state.value.errorMessage
            assertIs<PathEditError.SaveFailed>(error)
            assertEquals(LOCALIZED_ERROR, error.message)
            assertFalse(vm.state.value.isSettingPath)
        }
    }

    @Test
    fun saveEditedPathCancellationClearsBusyAndLeavesNoError() = runTest {
        val contact = target()
        val writeStarted = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        try {
            withPathHarness(
                contacts = listOf(contact),
                linkConfigurator = {
                    commandInterceptor = { cmd, _ ->
                        if (cmd == CMD_UPDATE_CONTACT) {
                            writeStarted.complete(Unit)
                            gate.await()
                            listOf(byteArrayOf(TestMeshLink.RESP_OK))
                        } else {
                            null
                        }
                    }
                },
            ) { h ->
                val vm = viewModel(h.service, hashSize = 1)
                vm.insert(PathEditFixtures.key(0xA1, 0xB2), "H1")
                val job = launch { vm.saveEditedPath(contact) }
                awaitCondition { writeStarted.isCompleted }
                job.cancel(CancellationException("superseded"))
                job.join()

                assertTrue(job.isCancelled)
                assertNull(vm.state.value.errorMessage)
                assertFalse(vm.state.value.isSettingPath)
            }
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun resetPathCallsServiceReset() = runTest {
        val contact = target(outPathLength = 0x01, outPath = byteArrayOf(0xA1.toByte()))
        withPathHarness(listOf(contact)) { h ->
            var refreshed = false
            val vm = viewModel(h.service, options = PathOptions(onRefresh = { refreshed = true }))
            val ok = vm.resetPath(contact)
            assertTrue(ok)
            assertTrue(refreshed)
            assertEquals(1, h.link.resetPathPublicKeys.size)
            assertContentEquals(contact.publicKey, h.link.resetPathPublicKeys[0])
            assertEquals(
                PathEditFixtures.FLOOD_SENTINEL,
                h.runtime.contactStore.fetchContact(radio, contact.publicKey)?.outPathLength,
            )
        }
    }

    @Test
    fun resetPathFaultShowsMappedCopyNotDeviceError() = runTest {
        val contact = target()
        withPathHarness(
            contacts = listOf(contact),
            linkConfigurator = {
                commandInterceptor = { cmd, _ ->
                    if (cmd == TestMeshLink.CMD_RESET_PATH) listOf(byteArrayOf(TestMeshLink.RESP_ERR, 0x01)) else null
                }
            },
        ) { h ->
            val vm = viewModel(h.service, options = PathOptions(errorText = { "reset fail" }))
            val ok = vm.resetPath(contact)
            assertFalse(ok)
            val error = vm.state.value.errorMessage
            assertIs<PathEditError.ResetFailed>(error)
            assertEquals("reset fail", error.message)
        }
    }

    @Test
    fun resetPathCancellationClearsBusyAndLeavesNoError() = runTest {
        val contact = target()
        val resetStarted = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        try {
            withPathHarness(
                contacts = listOf(contact),
                linkConfigurator = {
                    commandInterceptor = { cmd, _ ->
                        if (cmd == TestMeshLink.CMD_RESET_PATH) {
                            resetStarted.complete(Unit)
                            gate.await()
                            listOf(byteArrayOf(TestMeshLink.RESP_OK))
                        } else {
                            null
                        }
                    }
                },
            ) { h ->
                val vm = viewModel(h.service)
                val job = launch { vm.resetPath(contact) }
                awaitCondition { resetStarted.isCompleted }
                job.cancel(CancellationException("superseded"))
                job.join()

                assertTrue(job.isCancelled)
                assertNull(vm.state.value.errorMessage)
                assertFalse(vm.state.value.isSettingPath)
            }
        } finally {
            gate.complete(Unit)
        }
    }

    @Test
    fun setDirectRoutingWritesZeroLength() = runTest {
        val contact = target()
        withPathHarness(listOf(contact)) { h ->
            var refreshed = false
            val vm = viewModel(h.service, options = PathOptions(onRefresh = { refreshed = true }))
            val ok = vm.setDirectRouting(contact)
            assertTrue(ok)
            assertTrue(refreshed)
            val saved = h.runtime.contactStore.fetchContact(radio, contact.publicKey)
            assertEquals(0x00, saved?.outPathLength)
            assertEquals(0, saved?.outPath?.size)
        }
    }

    @Test
    fun disconnectedWritesKeepRadioQuiet() = runTest {
        val contact = target()
        withPathHarness(listOf(contact)) { h ->
            var refreshCount = 0
            val vm = viewModel(
                h.service,
                options = PathOptions(onRefresh = { refreshCount += 1 }, isRadioConnected = false),
            )
            val framesBefore = h.link.sentFrames.size
            assertFalse(vm.resetPath(contact))
            vm.insert(PathEditFixtures.key(0x01), "A")
            runCurrent()
            assertFalse(vm.saveEditedPath(contact))
            vm.clearError()
            assertEquals(0, refreshCount)
            assertEquals(framesBefore, h.link.sentFrames.size)
            assertNull(vm.state.value.errorMessage)
        }
    }

    @Test
    fun addCodesAppendsResolvableCodeAndBucketsErrors() = runTest {
        val repeater = PathEditFixtures.contact(
            name = "R",
            publicKey = PathEditFixtures.key(0xA1),
            type = ContactType.REPEATER,
            radioID = radio,
            id = PathEditFixtures.uuid(1),
        )
        withContactStore(repeater) { store ->
            val vm = viewModel(service = null, store = store, hashSize = 1)
            vm.loadContacts(radio)
            val result = vm.addCodes("A1, ZZ, B1")
            assertEquals(listOf("A1"), result.added)
            assertEquals(listOf("ZZ"), result.invalidFormat)
            assertEquals(listOf("B1"), result.notFound)
            assertEquals(1, vm.state.value.editablePath.size)
        }
    }

    @Test
    fun discoverPathResolvesToSuccessAndRefreshes() = runTest {
        val contact = target()
        withPathHarness(
            contacts = listOf(contact),
            linkConfigurator = {
                onPathDiscovery = { destKey ->
                    listOf(
                        TestMeshLink.sentFrame(byteArrayOf(1, 0, 0, 0), 5_000u),
                        pathDiscoveryResponseFrame(
                            destKey,
                            outPathLength = 0x02,
                            outPath = byteArrayOf(0xA1.toByte(), 0xB2.toByte()),
                        ),
                    )
                }
            },
        ) { h ->
            var refreshed = false
            val vm = viewModel(h.service, options = PathOptions(onRefresh = { refreshed = true }))
            vm.discoverPath(contact)
            awaitCondition { !vm.state.value.isDiscovering }
            assertEquals(PathDiscoveryResult.Success(2), vm.state.value.discoveryResult)
            assertTrue(vm.state.value.showDiscoveryResult)
            assertTrue(refreshed)
        }
    }

    @Test
    fun discoverPathTimeoutResolvesToNoPathFound() = runTest {
        val contact = target()
        withPathHarness(
            contacts = listOf(contact),
            linkConfigurator = {
                onPathDiscovery = { _ -> listOf(TestMeshLink.sentFrame(byteArrayOf(1, 0, 0, 0), 1_000u)) }
            },
        ) { h ->
            val vm = viewModel(h.service)
            vm.discoverPath(contact)
            awaitCondition { h.link.sentFrames.any { it.firstOrNull()?.toInt() == TestMeshLink.CMD_PATH_DISCOVERY } }
            val deadline = System.nanoTime() + 5_000L * 1_000_000L
            while (vm.state.value.isDiscovering && System.nanoTime() < deadline) {
                awaitCondition {
                    !vm.state.value.isDiscovering ||
                        (
                            !h.link.hasPendingImmediatePushes &&
                                h.scheduler.waitingCount.get() > 0 &&
                                h.scheduler.latestDelayMs.get() != LOCAL_COMMAND_TIMEOUT_MS
                            )
                }
                if (!vm.state.value.isDiscovering) break
                h.advanceClock(30_000L)
                runCurrent()
                Thread.sleep(5L)
            }
            awaitCondition { !vm.state.value.isDiscovering }
            assertEquals(PathDiscoveryResult.NoPathFound, vm.state.value.discoveryResult)
        }
    }

    @Test
    fun cancelStopsAnInFlightDiscoveryAndLeavesNoResult() = runTest {
        val contact = target()
        withPathHarness(
            contacts = listOf(contact),
            linkConfigurator = {
                onPathDiscovery = { _ -> listOf(TestMeshLink.sentFrame(byteArrayOf(1, 0, 0, 0), 30_000u)) }
            },
        ) { h ->
            var refreshed = false
            val vm = viewModel(h.service, options = PathOptions(onRefresh = { refreshed = true }))
            startDiscovery(vm, contact, h)
            vm.cancelDiscovery()

            assertFalse(vm.state.value.isDiscovering)
            assertNull(vm.state.value.discoveryResult)
            assertFalse(vm.state.value.showDiscoveryResult)
            assertFalse(refreshed)
        }
    }

    @Test
    fun closeCancelsAndRetiresPathWork() = runTest {
        val contact = target()
        withPathHarness(
            contacts = listOf(contact),
            linkConfigurator = {
                onPathDiscovery = { _ -> listOf(TestMeshLink.sentFrame(byteArrayOf(1, 0, 0, 0), 30_000u)) }
            },
        ) { h ->
            val vm = viewModel(h.service)
            startDiscovery(vm, contact, h)

            vm.close()
            vm.discoverPath(contact)
            vm.insert(PathEditFixtures.key(0x01), "late")
            runCurrent()

            assertFalse(vm.state.value.isDiscovering)
            assertTrue(vm.state.value.editablePath.isEmpty())
            assertTrue(vm.state.value.recentPublicKeys.isEmpty())
            assertEquals(
                1,
                h.link.sentFrames.count { it.firstOrNull()?.toInt() == TestMeshLink.CMD_PATH_DISCOVERY },
            )
        }
    }

    @Test
    fun aRestartedDiscoveryKeepsItsOwnStateWhenThePriorPassUnwinds() = runTest {
        val contact = target()
        var call = 0
        withPathHarness(
            contacts = listOf(contact),
            linkConfigurator = {
                onPathDiscovery = { _ ->
                    call += 1
                    listOf(TestMeshLink.sentFrame(byteArrayOf(call.toByte(), 0, 0, 0), 30_000u))
                }
            },
        ) { h ->
            val vm = viewModel(h.service)
            startDiscovery(vm, contact, h)
            vm.discoverPath(contact)
            awaitCondition { call >= 2 }
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()

            assertTrue(vm.state.value.isDiscovering)
            assertNotNull(vm.state.value.discoverySecondsRemaining)
            h.link.pushFrame(
                pathDiscoveryResponseFrame(
                    contact.publicKey,
                    outPathLength = 0x02,
                    outPath = byteArrayOf(0xA1.toByte(), 0xB2.toByte()),
                ),
            )
            awaitCondition { !vm.state.value.isDiscovering }
            assertEquals(PathDiscoveryResult.Success(2), vm.state.value.discoveryResult)
        }
    }

    @Test
    fun discoverPathSendFaultShowsMappedCopy() = runTest {
        val contact = target()
        withPathHarness(
            contacts = listOf(contact),
            linkConfigurator = {
                onPathDiscovery = { _ -> listOf(byteArrayOf(TestMeshLink.RESP_ERR, 0x01)) }
            },
        ) { h ->
            val vm = viewModel(h.service, options = PathOptions(errorText = { "discover fail" }))
            vm.discoverPath(contact)
            awaitCondition { !vm.state.value.isDiscovering }
            val result = vm.state.value.discoveryResult
            assertIs<PathDiscoveryResult.Failed>(result)
            assertEquals("discover fail", result.message)
            assertTrue(vm.state.value.showDiscoveryResult)
        }
    }
}

private val radio = PathEditFixtures.uuid(100)
private val radioDeviceId = PathEditFixtures.uuid(101)
private val radioPublicKey = ByteArray(32) { 0x01 }
private const val CMD_UPDATE_CONTACT = 0x09

private class PathRadioHarness(
    val runtime: TestRustRuntime,
    val clock: ControllableRustClock,
    val scheduler: ControllableWakefulScheduler,
    val link: TestMeshLink,
    val service: ContactService,
) : AutoCloseable {
    fun advanceClock(deltaMs: Long) {
        clock.advanceMs(deltaMs)
        runCatching { runBlocking { runtime.host.runBlockingWrite { it.tick(runtime.host.currentClock()) } } }
    }

    override fun close() {
        runBlocking {
            withContext(Dispatchers.IO) {
                runCatching { runtime.bridgeProvider.awaitBridge().close() }
                runtime.close()
            }
        }
    }
}

private suspend fun withContactStore(vararg contacts: ContactDto, block: suspend (ContactStore) -> Unit) {
    withContactStore(*contacts) { store, _ -> block(store) }
}

private suspend fun withContactStore(
    vararg contacts: ContactDto,
    block: suspend (ContactStore, ContactService) -> Unit,
) {
    val runtime = TestRustRuntime(prefix = "mc1-ui-path-store-")
    try {
        runtime.seedBackup(
            devices = listOf(testDeviceDto(id = radioDeviceId, radioID = radio, publicKey = radioPublicKey)),
            contacts = contacts.toList(),
        )
        val service = ContactService(store = runtime.contactStore, now = { 0L }, engine = runtime.host)
        block(runtime.contactStore, service)
    } finally {
        runtime.close()
    }
}

private suspend fun withPathHarness(
    contacts: List<ContactDto>,
    linkConfigurator: TestMeshLink.() -> Unit = {},
    block: suspend (PathRadioHarness) -> Unit,
) {
    val clock = ControllableRustClock()
    val scheduler = ControllableWakefulScheduler(clock)
    val runtime = TestRustRuntime(prefix = "mc1-ui-path-", clock = clock, wakefulScheduler = scheduler)
    val device = testDeviceDto(
        id = radioDeviceId,
        radioID = radio,
        publicKey = radioPublicKey,
        connectionMethods = listOf(ConnectionMethod.Bluetooth(radioDeviceId, "TestRadio")),
    )
    try {
        runtime.seedBackup(devices = listOf(device), contacts = contacts)
        val link = TestMeshLink(publicKey = radioPublicKey, initialContacts = contacts).apply(linkConfigurator)
        withContext(Dispatchers.IO) {
            val bridge = runtime.bridgeProvider.awaitBridge()
            val syncComplete = CompletableDeferred<Unit>()
            val watcherScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val watcher = watcherScope.launch(start = CoroutineStart.UNDISPATCHED) {
                runtime.host.events.collect { event ->
                    if (event is PushEvent.SyncCompleted) {
                        syncComplete.complete(Unit)
                    }
                }
            }
            try {
                bridge.attachLink(link, radioDeviceId, device.connectionMethods.first())
                withTimeout(5_000L) {
                    bridge.connectionState.first { it is EngineConnectionState.Ready }
                    syncComplete.await()
                }
            } finally {
                watcher.cancel()
                watcherScope.cancel()
            }
        }
        val service = ContactService(store = runtime.contactStore, now = { 0L }, engine = runtime.host)
        val harness = PathRadioHarness(runtime, clock, scheduler, link, service)
        try {
            block(harness)
        } finally {
            harness.close()
        }
    } catch (error: Throwable) {
        runCatching { runtime.close() }
        throw error
    }
}

private data class PathOptions(
    val discovered: List<DiscoveredNode> = emptyList(),
    val preferences: InMemoryPreferencesStore = InMemoryPreferencesStore(),
    val onRefresh: () -> Unit = {},
    val errorText: (Throwable) -> String = { LOCALIZED_ERROR },
    val isRadioConnected: Boolean = true,
    val warning: (String) -> Unit = {},
)

private fun TestScope.viewModel(
    service: ContactService?,
    store: ContactStore? = service?.store,
    hashSize: Int? = 1,
    options: PathOptions = PathOptions(),
): PathManagementViewModel = PathManagementViewModel(
    scope = backgroundScope,
    recents = RecentHopsStore(options.preferences),
    dependencies = PathManagementViewModel.Dependencies(
        contactService = { service },
        contactStore = { store },
        radioId = { radio },
        isRadioConnected = { options.isRadioConnected },
        hashSize = { hashSize },
        discoveredNodes = { options.discovered },
        onContactNeedsRefresh = options.onRefresh,
        errorText = options.errorText,
        warning = options.warning,
    ),
)

private fun target(
    publicKey: ByteArray = PathEditFixtures.key(0xFE),
    type: ContactType = ContactType.CHAT,
    outPathLength: Int = PathEditFixtures.FLOOD_SENTINEL,
    outPath: ByteArray = ByteArray(0),
) = PathEditFixtures.contact(
    name = "Target",
    publicKey = publicKey,
    type = type,
    radioID = radio,
    outPathLength = outPathLength,
    outPath = outPath,
    id = PathEditFixtures.uuid(200),
)

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.awaitCondition(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (true) {
        runCurrent()
        if (condition()) return
        if (System.nanoTime() >= deadline) error("Timed out after ${timeoutMs}ms waiting for path condition")
        Thread.sleep(2L)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.startDiscovery(vm: PathManagementViewModel, contact: ContactDto, harness: PathRadioHarness) {
    vm.discoverPath(contact)
    awaitCondition {
        vm.state.value.isDiscovering &&
            harness.link.sentFrames.any { it.firstOrNull()?.toInt() == TestMeshLink.CMD_PATH_DISCOVERY }
    }
}

private fun pathDiscoveryResponseFrame(
    publicKey: ByteArray,
    outPathLength: Int,
    outPath: ByteArray,
    inPathLength: Int = 0,
    inPath: ByteArray = ByteArray(0),
): ByteArray = byteArrayOf(TestMeshLink.PUSH_PATH_DISCOVERY_RESPONSE, 0x00) +
    publicKey.copyOf(TestMeshLink.PREFIX_LENGTH) +
    byteArrayOf(outPathLength.toByte()) +
    outPath +
    byteArrayOf(inPathLength.toByte()) +
    inPath

private const val LOCALIZED_ERROR = "Localized error"
private const val LOCAL_COMMAND_TIMEOUT_MS = 8_000L
