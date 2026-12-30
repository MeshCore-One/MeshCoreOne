package one.meshcore.contact

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.TelemetrySnapshotEntry
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.BleMac
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.RadioEndpoint
import one.meshcore.connection.meshLinkFactory
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.remotenode.LPPSensorType
import one.meshcore.remotenode.NodePasswordLoadOutcome
import one.meshcore.remotenode.NodePasswordScope
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.remotenode.testOwnerInfoResponse
import one.meshcore.remotenode.testStatusResponse
import one.meshcore.rust.LoginWireReply
import one.meshcore.rust.OwnerInfoWireReply
import one.meshcore.rust.StatusWireReply
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.bridge.RustBridgeClock
import one.meshcore.rust.ffi.toFfiRadioId
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.transport.WakefulScheduler
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import uniffi.mc1_store.WatchlistFailureKind as RustWatchlistFailureKind

class RustWatchlistCoordinatorTest {
    @Test
    fun refreshPersistsBatteryAndFirmwarePreservesPasswordAndSupportsSingleRetry() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = AdvancingWatchlistClock()
        val passwords = InMemoryNodePasswordStore()
        val rustRuntime = TestRustRuntime(
            prefix = "rust-watchlist-success-",
            passwordStore = passwords,
            clock = clock,
            wakefulScheduler = WakefulScheduler.CoroutineDelay,
        )
        val selfKey = ByteArray(32) { 0x11 }
        val repKey = ByteArray(32) { 0x22 }
        val deviceId = Uuid.normalized("D0000000-0000-0000-0000-000000000041")
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000041")
        val repId = Uuid.normalized("B0000000-0000-0000-0000-000000000041")
        val repContact = testContactDto(
            id = repId,
            radioID = radioId,
            publicKey = repKey,
            name = "SummitRep",
            typeRawValue = ContactType.REPEATER.raw,
            outPathLength = 0,
            outPath = ByteArray(0),
            isFavorite = true,
            isMyNode = true,
        )
        val link = watchlistTestLink(
            selfPublicKey = selfKey,
            radioId = radioId,
            repeaters = mapOf(
                repKey.toList() to ScriptedRepeater(
                    publicKey = repKey,
                    name = "SummitRep",
                    batteryMv = 4_120,
                    firmwareVersion = "1.16.0-rep",
                ),
            ),
        )
        try {
            passwords.storePassword(NodePasswordScope.REMOTE_ADMIN, repKey, "rep-secret")
            rustRuntime.seedBackup(
                devices = listOf(testRadioDevice(deviceId, radioId, selfKey)),
                contacts = listOf(repContact),
            )
            val manager = AndroidRadioTransport(
                scope = scope,
                links = meshLinkFactory(ble = { link }),
                nowEpochSeconds = { 1_700_000_000.0 },
                rustHostProvider = rustRuntime.hostProvider,
                rustBridgeProvider = rustRuntime.bridgeProvider,
            )
            val contactsChanged = AtomicInteger(0)
            val coordinator = WatchlistRefreshCoordinator(
                rustHostProvider = rustRuntime.hostProvider,
                fetchBatteries = { keys -> manager.nodeSnapshotStore.fetchLatestBatterySnapshots(keys) },
                nowEpochSeconds = { 1_700_000_000.0 },
                radioId = { manager.radioId },
                connectionState = { RadioConnectionState.Ready("AA:BB:CC:DD:EE:41") },
                onContactsChanged = { contactsChanged.incrementAndGet() },
                defaultScope = scope,
            )
            withTimeout(10_000L) { manager.connectBle(BleMac.parse("AA:BB:CC:DD:EE:41")) }
            coordinator.loadReadings(listOf(repContact), radioId)

            val sawRefreshing = CompletableDeferred<Unit>()
            val watchJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                coordinator.state.first { it.refreshing }
                sawRefreshing.complete(Unit)
            }
            coordinator.refresh(listOf(repContact), WatchlistScope.ALL)
            withTimeout(10_000L) {
                sawRefreshing.await()
                coordinator.state.first { !it.refreshing && it.batteryReadings[repId]?.millivolts == 4_120 }
            }
            watchJob.cancel()

            val updatedContact = rustRuntime.contactStore.fetchContact(repId)
            assertNotNull(updatedContact)
            assertEquals("1.16.0-rep", updatedContact.myNodeFirmwareVersion)
            assertEquals("rep-secret", passwords.retrievePassword(NodePasswordScope.REMOTE_ADMIN, repKey))
            assertTrue(contactsChanged.get() >= 1)
            assertTrue(coordinator.state.value.failures.isEmpty())
            assertTrue(rustRuntime.host.fetchWatchlistFailures(radioId.toFfiRadioId()).isEmpty())

            coordinator.shutdown()
            manager.disconnect()
        } finally {
            scope.cancel()
            rustRuntime.close()
        }
    }

    @Test
    fun deviceLockedSecretStoreFastFailsWithDeviceLockedWithoutRadioLogin() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = AdvancingWatchlistClock()
        var locked = true
        val lockedPasswords = object : NodePasswordStore {
            override suspend fun storePassword(scope: NodePasswordScope, publicKey: ByteArray, password: String) = Unit
            override suspend fun retrievePasswordOutcome(
                scope: NodePasswordScope,
                publicKey: ByteArray,
            ): NodePasswordLoadOutcome =
                if (locked) NodePasswordLoadOutcome.DeviceLocked else NodePasswordLoadOutcome.Found("rep-secret")
            override suspend fun deletePassword(scope: NodePasswordScope, publicKey: ByteArray) = Unit
            override suspend fun hasPassword(scope: NodePasswordScope, publicKey: ByteArray): Boolean = true
        }
        val rustRuntime = TestRustRuntime(
            prefix = "rust-watchlist-locked-",
            passwordStore = lockedPasswords,
            clock = clock,
            wakefulScheduler = WakefulScheduler.CoroutineDelay,
        )
        val selfKey = ByteArray(32) { 0x12 }
        val repKey = ByteArray(32) { 0x33 }
        val deviceId = Uuid.normalized("D0000000-0000-0000-0000-000000000042")
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000042")
        val repId = Uuid.normalized("B0000000-0000-0000-0000-000000000042")
        val repContact = testContactDto(
            id = repId,
            radioID = radioId,
            publicKey = repKey,
            name = "LockedRep",
            typeRawValue = ContactType.REPEATER.raw,
            outPathLength = 0,
            outPath = ByteArray(0),
            isFavorite = true,
            isMyNode = true,
        )
        val link = watchlistTestLink(
            selfPublicKey = selfKey,
            radioId = radioId,
            repeaters = mapOf(
                repKey.toList() to ScriptedRepeater(repKey, "LockedRep", 4_000, "1.16.0"),
            ),
        )
        try {
            rustRuntime.seedBackup(
                devices = listOf(testRadioDevice(deviceId, radioId, selfKey)),
                contacts = listOf(repContact),
            )
            val manager = AndroidRadioTransport(
                scope = scope,
                links = meshLinkFactory(ble = { link }),
                nowEpochSeconds = { 1_700_000_000.0 },
                rustHostProvider = rustRuntime.hostProvider,
                rustBridgeProvider = rustRuntime.bridgeProvider,
            )
            val coordinator = WatchlistRefreshCoordinator(
                rustHostProvider = rustRuntime.hostProvider,
                fetchBatteries = { keys -> manager.nodeSnapshotStore.fetchLatestBatterySnapshots(keys) },
                nowEpochSeconds = { 1_700_000_000.0 },
                radioId = { manager.radioId },
                connectionState = { RadioConnectionState.Ready("AA:BB:CC:DD:EE:42") },
                defaultScope = scope,
            )
            withTimeout(10_000L) { manager.connectBle(BleMac.parse("AA:BB:CC:DD:EE:42")) }
            coordinator.loadReadings(listOf(repContact), radioId)

            coordinator.refresh(listOf(repContact), WatchlistScope.ALL)
            withTimeout(10_000L) {
                coordinator.state.first {
                    !it.refreshing && it.failures[repId]?.kind == WatchlistFailureKind.DEVICE_LOCKED
                }
            }
            assertTrue(link.sendLoginCalls.isEmpty())
            val persisted = rustRuntime.host.fetchWatchlistFailures(radioId.toFfiRadioId())
            assertEquals(1, persisted.size)
            assertEquals(repId, persisted.single().contactId.toMc1Uuid())
            assertEquals(RustWatchlistFailureKind.DEVICE_LOCKED, persisted.single().kind)

            val reloaded = WatchlistRefreshCoordinator(
                rustHostProvider = rustRuntime.hostProvider,
                fetchBatteries = { keys -> manager.nodeSnapshotStore.fetchLatestBatterySnapshots(keys) },
                nowEpochSeconds = { 1_700_000_000.0 },
                radioId = { manager.radioId },
                connectionState = { RadioConnectionState.Ready("AA:BB:CC:DD:EE:42") },
                defaultScope = scope,
            )
            reloaded.loadReadings(listOf(repContact), radioId)
            assertEquals(WatchlistFailureKind.DEVICE_LOCKED, reloaded.state.value.failures[repId]?.kind)

            locked = false
            reloaded.clearFailureAndRefresh(repContact)
            withTimeout(10_000L) {
                reloaded.state.first {
                    !it.refreshing && !it.failures.containsKey(repId) && it.batteryReadings[repId]?.millivolts == 4_000
                }
            }
            assertTrue(rustRuntime.host.fetchWatchlistFailures(radioId.toFfiRadioId()).isEmpty())

            reloaded.shutdown()
            coordinator.shutdown()
            manager.disconnect()
        } finally {
            scope.cancel()
            rustRuntime.close()
        }
    }

    @Test
    fun cancelRefreshStopsInFlightWatchlistWalkCleanly() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = AdvancingWatchlistClock()
        val loginSent = CompletableDeferred<Unit>()
        val rustRuntime = TestRustRuntime(
            prefix = "rust-watchlist-cancel-",
            clock = clock,
            wakefulScheduler = WakefulScheduler.CoroutineDelay,
        )
        val selfKey = ByteArray(32) { 0x14 }
        val repKey = ByteArray(32) { 0x44 }
        val deviceId = Uuid.normalized("D0000000-0000-0000-0000-000000000043")
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000043")
        val repId = Uuid.normalized("B0000000-0000-0000-0000-000000000043")
        val repContact = testContactDto(
            id = repId,
            radioID = radioId,
            publicKey = repKey,
            name = "SilentRep",
            typeRawValue = ContactType.REPEATER.raw,
            outPathLength = 0,
            outPath = ByteArray(0),
            isFavorite = true,
            isMyNode = true,
        )
        val link = watchlistTestLink(
            selfPublicKey = selfKey,
            radioId = radioId,
            repeaters = mapOf(
                repKey.toList() to ScriptedRepeater(repKey, "SilentRep", 4_000, "1.16.0", dropLoginReply = true),
            ),
            onLoginSent = { loginSent.complete(Unit) },
        )
        try {
            rustRuntime.seedBackup(
                devices = listOf(testRadioDevice(deviceId, radioId, selfKey)),
                contacts = listOf(repContact),
            )
            val manager = AndroidRadioTransport(
                scope = scope,
                links = meshLinkFactory(ble = { link }),
                nowEpochSeconds = { 1_700_000_000.0 },
                rustHostProvider = rustRuntime.hostProvider,
                rustBridgeProvider = rustRuntime.bridgeProvider,
            )
            val coordinator = WatchlistRefreshCoordinator(
                rustHostProvider = rustRuntime.hostProvider,
                fetchBatteries = { keys -> manager.nodeSnapshotStore.fetchLatestBatterySnapshots(keys) },
                nowEpochSeconds = { 1_700_000_000.0 },
                radioId = { manager.radioId },
                connectionState = { RadioConnectionState.Ready("AA:BB:CC:DD:EE:43") },
                defaultScope = scope,
            )
            withTimeout(10_000L) { manager.connectBle(BleMac.parse("AA:BB:CC:DD:EE:43")) }
            coordinator.loadReadings(listOf(repContact), radioId)

            coordinator.refresh(listOf(repContact), WatchlistScope.ALL)
            val liveState = withTimeout(10_000L) {
                loginSent.await()
                coordinator.state.first { it.refreshing }
            }
            assertTrue(liveState.refreshing)
            coordinator.cancelRefresh()
            val cancelledState = withTimeout(10_000L) {
                coordinator.state.first { !it.refreshing }
            }
            assertFalse(coordinator.isRefreshing)

            coordinator.shutdown()
            manager.disconnect()
        } finally {
            scope.cancel()
            rustRuntime.close()
        }
    }

    private fun testRadioDevice(
        @Suppress("UNUSED_PARAMETER") deviceId: Uuid,
        radioId: Uuid,
        publicKey: ByteArray,
    ): DeviceDto = testDeviceDto(
        radioID = radioId,
        publicKey = publicKey,
        nodeName = "FieldNode",
        firmwareVersion = 13,
        firmwareVersionString = "1.16.0",
        manufacturerName = "RAK 4631",
        maxContacts = 50,
        maxChannels = 4,
        endpoints = listOf(RadioEndpoint.Ble("AA:BB:CC:DD:EE:40", displayName = "FieldNode")),
    )

    private class AdvancingWatchlistClock : RustBridgeClock {
        private val mono = AtomicLong(1_000L)
        private val unix = AtomicLong(1_700_000_000L)

        override fun monotonicMs(): ULong = mono.get().toULong()

        override fun unixSeconds(): UInt = unix.get().toUInt()
    }

    private data class ScriptedRepeater(
        val publicKey: ByteArray,
        val name: String,
        val batteryMv: Int,
        val firmwareVersion: String,
        val dropLoginReply: Boolean = false,
    )

    private fun watchlistTestLink(
        selfPublicKey: ByteArray,
        radioId: Uuid,
        repeaters: Map<List<Byte>, ScriptedRepeater>,
        onLoginSent: () -> Unit = {},
    ): TestMeshLink = TestMeshLink(
        publicKey = selfPublicKey,
        nodeName = "FieldNode",
        firmwareVersion = 13,
        firmwareVersionString = "1.16.0",
        manufacturerName = "RAK 4631",
        maxContacts = 50,
        maxChannels = 4,
        initialContacts = repeaters.values.map { rep ->
            testContactDto(
                radioID = radioId,
                publicKey = rep.publicKey,
                name = rep.name,
                typeRawValue = ContactType.REPEATER.raw,
                flags = 0x01,
                outPathLength = 0,
            )
        },
    ).apply {
        onSendLogin = { _, destKey, _ ->
            onLoginSent()
            val rep = repeaters[destKey.toList()]
            if (rep == null || rep.dropLoginReply) {
                LoginWireReply.NoReply(10_000u)
            } else {
                LoginWireReply.Success(isAdmin = true, permissions = 1, firmwareLevel = 2)
            }
        }
        onRequestStatus = { _, destKey ->
            val rep = repeaters[destKey.toList()]
            if (rep == null) {
                StatusWireReply.DeviceError(1)
            } else {
                StatusWireReply.Response(testStatusResponse(publicKey = rep.publicKey).copy(battery = rep.batteryMv))
            }
        }
        onRequestOwnerInfo = { _, destKey ->
            val rep = repeaters[destKey.toList()]
            if (rep == null) {
                OwnerInfoWireReply.DeviceError(1)
            } else {
                OwnerInfoWireReply.Response(
                    testOwnerInfoResponse(
                        firmwareVersion = rep.firmwareVersion,
                        nodeName = rep.name,
                        ownerInfo = "Ops",
                    ),
                )
            }
        }
    }

    @Test
    fun directorySectionsAndEligibilitySplitRepeatersAndNonVCompanions() {
        val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000051")
        val selfKey = ByteArray(32) { 0x11 }
        val vKey = requireNotNull(VContactIdentity.publicKey(selfKey))
        val repeater = testContactDto(
            id = Uuid.normalized("B0000000-0000-0000-0000-000000000051"),
            radioID = radio,
            publicKey = ByteArray(32) { 0x22 },
            name = "AlphaRep",
            typeRawValue = ContactType.REPEATER.raw,
            isMyNode = true,
            isFavorite = true,
        )
        val companion = testContactDto(
            id = Uuid.normalized("B0000000-0000-0000-0000-000000000052"),
            radioID = radio,
            publicKey = ByteArray(32) { 0x33 },
            name = "BravoChat",
            typeRawValue = ContactType.CHAT.raw,
            isMyNode = true,
            isFavorite = true,
        )
        val vContact = testContactDto(
            id = Uuid.normalized("B0000000-0000-0000-0000-000000000053"),
            radioID = radio,
            publicKey = vKey,
            name = "Loopback",
            typeRawValue = ContactType.CHAT.raw,
            isMyNode = true,
            isFavorite = true,
        )
        val room = testContactDto(
            id = Uuid.normalized("B0000000-0000-0000-0000-000000000054"),
            radioID = radio,
            publicKey = ByteArray(32) { 0x44 },
            name = "Room",
            typeRawValue = ContactType.ROOM.raw,
            isMyNode = true,
        )

        assertTrue(WatchlistDirectory.isEligible(repeater, selfKey))
        assertTrue(WatchlistDirectory.isEligible(companion, selfKey))
        assertFalse(WatchlistDirectory.isEligible(vContact, selfKey))
        assertFalse(WatchlistDirectory.isEligible(room, selfKey))

        val sections = WatchlistDirectory.sections(
            contacts = listOf(companion, vContact, room, repeater),
            radioID = radio,
            selfPublicKey = selfKey,
            pendingRemovalIds = emptySet(),
        )
        assertEquals(listOf(repeater), sections.repeaters)
        assertEquals(listOf(companion), sections.companions)
        assertFalse(
            WatchlistDirectory.showsButton(
                searchText = "",
                contacts = listOf(vContact, room),
                radioID = radio,
                pendingRemovalIds = emptySet(),
                selfPublicKey = selfKey,
            ),
        )
        assertTrue(
            WatchlistDirectory.showsButton(
                searchText = "",
                contacts = listOf(companion.copy(isMyNode = false)),
                radioID = radio,
                pendingRemovalIds = emptySet(),
                selfPublicKey = selfKey,
            ),
        )
        assertTrue(
            WatchlistFavoriteExplanation.locksFavorite(
                supportsWatchlist = companion.supportsWatchlist(),
                isMyNode = true,
                isFavorite = true,
                isVContact = false,
            ),
        )
        assertFalse(
            WatchlistFavoriteExplanation.locksFavorite(
                supportsWatchlist = vContact.supportsWatchlist(),
                isMyNode = true,
                isFavorite = true,
                isVContact = true,
            ),
        )
    }

    @Test
    fun companionReadingsLoadFromTelemetryAndIgnoreRepeaterSessions() = runTest {
        val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000061")
        val compKey = ByteArray(32) { 0x66 }
        val compId = Uuid.normalized("B0000000-0000-0000-0000-000000000061")
        val companion = testContactDto(
            id = compId,
            radioID = radio,
            publicKey = compKey,
            name = "FieldCompanion",
            typeRawValue = ContactType.CHAT.raw,
            isMyNode = true,
            isFavorite = true,
        )
        val rustRuntime = TestRustRuntime(prefix = "rust-watchlist-comp-", clock = AdvancingWatchlistClock())
        try {
            val coordinator = WatchlistRefreshCoordinator(
                rustHostProvider = rustRuntime.hostProvider,
                fetchBatteries = { error("repeaters not requested") },
                nowEpochSeconds = { 600.0 },
                radioId = { radio },
                connectionState = { RadioConnectionState.Ready("AA:BB:CC:DD:EE:61") },
                fetchTelemetryBatteries = { keys ->
                    assertEquals(1, keys.size)
                    assertTrue(compKey.contentEquals(keys.single()))
                    listOf(
                        NodeStatusSnapshotDto(
                            id = Uuid.normalized("C0000000-0000-0000-0000-000000000061"),
                            timestamp = 400.0,
                            nodePublicKey = compKey,
                            telemetryEntries = listOf(
                                TelemetrySnapshotEntry(channel = 1, sensorType = LPPSensorType.VOLTAGE, value = 3.88),
                            ),
                        ),
                    )
                },
            )
            coordinator.loadReadings(listOf(companion), radio)

            val reading = coordinator.state.value.batteryReadings[compId]
            assertNotNull(reading)
            assertEquals(3_880, reading.millivolts)
            assertTrue(coordinator.state.value.failures.isEmpty())
        } finally {
            rustRuntime.close()
        }
    }
}
