package one.meshcore.remotenode.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.backup.NeighborSnapshotEntry
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.battery.BatteryOcv
import one.meshcore.battery.OCVPreset
import one.meshcore.contact.ContactLocalFieldsPatch
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.meshcore.OwnerInfoResponse
import one.meshcore.meshcore.StatusResponse
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.model.ContactType
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.remotenode.LPPValue
import one.meshcore.remotenode.MeshError
import one.meshcore.remotenode.NodeSnapshotService
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.testNeighbour
import one.meshcore.remotenode.testNeighboursResponse
import one.meshcore.remotenode.testPublicKey
import one.meshcore.remotenode.testSession
import one.meshcore.remotenode.testStatusResponse
import one.meshcore.remotenode.testTelemetryResponse
import one.meshcore.remotenode.voltagePoint
import one.meshcore.rust.NeighboursWireReply
import one.meshcore.rust.OwnerInfoWireReply
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.StatusWireReply
import one.meshcore.rust.TelemetryWireReply
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustNodeSnapshotStore
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val RUST_TIMEOUT_STEP_MS = 15_000L
private const val RADIO_ERR_NOT_FOUND = 2

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun TestScope.withStatusHarness(
    connected: Boolean = true,
    permissionLevel: RoomPermissionLevel = RoomPermissionLevel.ADMIN,
    publicKey: ByteArray = testPublicKey(),
    nodeStatusSnapshots: List<NodeStatusSnapshotDto> = emptyList(),
    linkConfigurator: TestMeshLink.() -> Unit = {},
    block: suspend (RemoteAdminTestHarness, RemoteNodeSessionDto) -> Unit,
) {
    val session = testSession(
        publicKey = publicKey,
        isConnected = connected,
        permissionLevel = permissionLevel,
    )
    val harness = RemoteAdminTestHarness.create(
        scope = backgroundScope,
        sessions = listOf(session),
        nodeStatusSnapshots = nodeStatusSnapshots,
        linkConfigurator = linkConfigurator,
    )
    try {
        block(harness, session)
    } finally {
        harness.closeAsync()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.viewModel(
    harness: RemoteAdminTestHarness,
    session: RemoteNodeSessionDto = harness.defaultSession,
    snapshotService: NodeSnapshotService? = null,
    nowEpochSeconds: Double = 10_000.0,
): NodeStatusViewModel = NodeStatusViewModel(
    scope = backgroundScope,
    session = session,
    dependencies = NodeStatusViewModel.Dependencies(
        repeaterAdminService = { harness.repeater },
        nodeSnapshotService = { snapshotService },
        nowEpochSeconds = { nowEpochSeconds + testScheduler.currentTime / 1_000.0 },
    ),
)

@OptIn(ExperimentalCoroutinesApi::class)
class NodeStatusViewModelTest {
    @Test
    fun closePreventsFurtherRequestsFromReachingTheRadio() = runTest {
        withStatusHarness { harness, session ->
            val vm = viewModel(harness, session)
            runCurrent()
            val statusCalls = harness.link.requestStatusCalls.size
            val telemetryCalls = harness.link.requestTelemetryCalls.size
            val ownerInfoCalls = harness.link.requestOwnerInfoCalls.size
            val neighborCalls = harness.link.requestNeighboursCalls.size

            vm.close()
            vm.requestStatus()
            vm.requestTelemetry()
            vm.requestOwnerInfo()
            vm.requestNeighbors()
            runCurrent()

            assertEquals(statusCalls, harness.link.requestStatusCalls.size)
            assertEquals(telemetryCalls, harness.link.requestTelemetryCalls.size)
            assertEquals(ownerInfoCalls, harness.link.requestOwnerInfoCalls.size)
            assertEquals(neighborCalls, harness.link.requestNeighboursCalls.size)
        }
    }

    @Test
    fun collapsedSectionsKeepRadioQuiet() = runTest {
        val quiet = quietRepeaterStatus()
        val vm = quiet.vm
        vm.setBatteryCurveExpanded(false)
        vm.setTelemetryExpanded(false)
        vm.setOwnerInfoExpanded(false)
        vm.setNeighborsExpanded(false)
        runCurrent()

        quiet.assertStillQuiet()
        assertEquals(0, quiet.reads.adminReads)
        assertFalse(vm.state.value.telemetryExpanded)
        assertFalse(vm.state.value.ownerInfoExpanded)
        assertFalse(vm.state.value.neighborsExpanded)
    }

    @Test
    fun firstExpandLoadsStatusOnce() = runTest {
        withStatusHarness { h, session ->
            val vm = viewModel(h, session)
            h.link.statusResponse = testStatusResponse()

            assertFalse(vm.state.value.statusLoaded)
            vm.setStatusExpanded(true)
            awaitRust { vm.state.value.statusLoaded }

            assertTrue(vm.state.value.statusExpanded)
            assertTrue(vm.state.value.statusLoaded)
            assertNotNull(vm.state.value.status)
            assertEquals(1, h.link.requestStatusCalls.size)

            vm.setStatusExpanded(false)
            vm.setStatusExpanded(true)
            runCurrent()
            assertEquals(1, h.link.requestStatusCalls.size)
        }
    }

    @Test
    fun telemetryLoadsOnFirstExpandAndDecodesPoints() = runTest {
        val publicKey = testPublicKey()
        withStatusHarness(
            publicKey = publicKey,
            linkConfigurator = {
                telemetryResponse = testTelemetryResponse(publicKey = publicKey, points = listOf(voltagePoint()))
            },
        ) { h, session ->
            val vm = NodeStatusViewModel(
                scope = backgroundScope,
                session = session,
                dependencies = NodeStatusViewModel.Dependencies(
                    repeaterAdminService = { h.repeater },
                ),
            )

            assertFalse(vm.state.value.telemetryLoaded)
            vm.setTelemetryExpanded(true)
            awaitRust { vm.state.value.telemetryLoaded }

            assertTrue(vm.state.value.telemetryExpanded)
            assertTrue(vm.state.value.telemetryLoaded)
            assertEquals(1, vm.state.value.telemetryDataPoints.size)
            val volts = (vm.state.value.telemetryDataPoints[0].value as LPPValue.FloatValue).value
            assertEquals(3.99, volts, absoluteTolerance = 0.001)
            assertEquals(1, h.link.requestTelemetryCalls.size)

            vm.setTelemetryExpanded(false)
            vm.setTelemetryExpanded(true)
            runCurrent()
            assertEquals(1, h.link.requestTelemetryCalls.size)
        }
    }

    @Test
    fun eachSectionSurfacesTimeoutError() = runTest {
        withStatusHarness(linkConfigurator = {
            statusTimeout = true
            telemetryTimeout = true
            ownerInfoTimeout = true
            neighboursTimeout = true
        }) { h, session ->
            val vm = viewModel(h, session)
            vm.requestStatus()
            awaitRust { h.link.requestStatusCalls.size == 1 }
            expireRustTimeouts(h) { !vm.state.value.isLoadingStatus }
            assertIs<NodeSectionError.Timeout>(vm.state.value.statusSectionError)
            assertNull(vm.state.value.status)

            vm.requestTelemetry()
            awaitRust { h.link.requestTelemetryCalls.size == 1 }
            expireRustTimeouts(h) { !vm.state.value.isLoadingTelemetry }
            assertIs<NodeSectionError.Timeout>(vm.state.value.telemetrySectionError)
            assertFalse(vm.state.value.telemetryLoaded)

            vm.requestOwnerInfo()
            awaitRust { h.link.requestOwnerInfoCalls.size == 1 }
            expireRustTimeouts(h) { !vm.state.value.isLoadingOwnerInfo }
            assertIs<NodeSectionError.Timeout>(vm.state.value.ownerInfoSectionError)
            assertNull(vm.state.value.ownerInfo)

            vm.requestNeighbors()
            awaitRust { h.link.requestNeighboursCalls.size == 1 }
            expireRustTimeouts(h) { !vm.state.value.isLoadingNeighbors }
            assertIs<NodeSectionError.Timeout>(vm.state.value.neighborsSectionError)
            assertTrue(vm.state.value.neighbors.isEmpty())
        }
    }

    @Test
    fun eachSectionSurfacesDeviceErrorMessage() = runTest {
        val expected = checkNotNull(RemoteNodeError.SessionError(MeshError.DeviceError(RADIO_ERR_NOT_FOUND)).message)
        withStatusHarness(linkConfigurator = {
            statusErrorCode = RADIO_ERR_NOT_FOUND
            telemetryErrorCode = RADIO_ERR_NOT_FOUND
            ownerInfoErrorCode = RADIO_ERR_NOT_FOUND
            neighboursErrorCode = RADIO_ERR_NOT_FOUND
        }) { h, session ->
            val vm = viewModel(h, session)

            vm.requestStatus()
            awaitRust { !vm.state.value.isLoadingStatus && vm.state.value.statusSectionError != null }
            assertEquals(NodeSectionError.Message(expected), vm.state.value.statusSectionError)
            assertNull(vm.state.value.status)

            vm.requestTelemetry()
            awaitRust { !vm.state.value.isLoadingTelemetry && vm.state.value.telemetrySectionError != null }
            assertEquals(NodeSectionError.Message(expected), vm.state.value.telemetrySectionError)
            assertFalse(vm.state.value.telemetryLoaded)

            vm.requestOwnerInfo()
            awaitRust { !vm.state.value.isLoadingOwnerInfo && vm.state.value.ownerInfoSectionError != null }
            assertEquals(NodeSectionError.Message(expected), vm.state.value.ownerInfoSectionError)
            assertNull(vm.state.value.ownerInfo)

            vm.requestNeighbors()
            awaitRust { !vm.state.value.isLoadingNeighbors && vm.state.value.neighborsSectionError != null }
            assertEquals(NodeSectionError.Message(expected), vm.state.value.neighborsSectionError)
            assertTrue(vm.state.value.neighbors.isEmpty())
        }
    }

    @Test
    fun eachSectionCancellationClearsLoadingWithoutError() = runTest {
        val parkedStatus = CompletableDeferred<StatusResponse>()
        val parkedTelemetry = CompletableDeferred<TelemetryResponse>()
        val parkedOwnerInfo = CompletableDeferred<OwnerInfoResponse>()
        val parkedNeighbours = CompletableDeferred<one.meshcore.meshcore.NeighboursResponse>()
        withStatusHarness(linkConfigurator = {
            onRequestStatus = { _, _ -> StatusWireReply.Deferred(parkedStatus) }
            onRequestTelemetry = { _, _ -> TelemetryWireReply.Deferred(parkedTelemetry) }
            onRequestOwnerInfo = { _, _ -> OwnerInfoWireReply.Deferred(parkedOwnerInfo) }
            onRequestNeighbours = { _, _, _, _ -> NeighboursWireReply.Deferred(parkedNeighbours) }
        }) { h, session ->
            val vm = viewModel(h, session)

            vm.requestStatus()
            awaitRust { h.link.requestStatusCalls.size == 1 }
            vm.statusJob?.cancel()
            awaitRust { !vm.state.value.isLoadingStatus }
            assertNull(vm.state.value.statusSectionError)

            vm.requestTelemetry()
            awaitRust { h.link.requestTelemetryCalls.size == 1 }
            vm.telemetryJob?.cancel()
            awaitRust { !vm.state.value.isLoadingTelemetry }
            assertNull(vm.state.value.telemetrySectionError)

            vm.requestOwnerInfo()
            awaitRust { h.link.requestOwnerInfoCalls.size == 1 }
            vm.ownerInfoJob?.cancel()
            awaitRust { !vm.state.value.isLoadingOwnerInfo }
            assertNull(vm.state.value.ownerInfoSectionError)

            vm.requestNeighbors()
            awaitRust { h.link.requestNeighboursCalls.size == 1 }
            vm.neighborsJob?.cancel()
            awaitRust { !vm.state.value.isLoadingNeighbors }
            assertNull(vm.state.value.neighborsSectionError)
        }
    }

    @Test
    fun telemetryPrefixMismatchIsIgnored() = runTest {
        withStatusHarness { h, session ->
            val vm = viewModel(h, session)
            val mismatched = testTelemetryResponse(
                publicKey = ByteArray(32) { 0x11 },
                points = listOf(voltagePoint()),
            )

            vm.applyTelemetry(mismatched)
            runCurrent()

            assertFalse(vm.state.value.telemetryLoaded)
            assertTrue(vm.state.value.telemetryDataPoints.isEmpty())
            assertFalse(vm.state.value.isLoadingTelemetry)
        }
    }

    @Test
    fun ownerInfoLoadsOnFirstExpand() = runTest {
        withStatusHarness(
            linkConfigurator = {
                ownerInfoResponse = OwnerInfoResponse(
                    firmwareVersion = "1.0",
                    nodeName = "Test Node",
                    ownerInfo = "Alice",
                )
            },
        ) { h, session ->
            val vm = viewModel(h, session)

            vm.setOwnerInfoExpanded(true)
            awaitRust { vm.state.value.ownerInfoLoaded }

            assertTrue(vm.state.value.ownerInfoLoaded)
            assertEquals("Alice", vm.state.value.ownerInfo)
            assertEquals("1.0", vm.state.value.firmwareVersion)
            assertEquals(1, h.link.requestOwnerInfoCalls.size)
        }
    }

    @Test
    fun anEmptyFirmwareStringLeavesTheFirmwareRowHidden() = runTest {
        withStatusHarness(
            linkConfigurator = {
                ownerInfoResponse = OwnerInfoResponse(
                    firmwareVersion = "",
                    nodeName = "Test Node",
                    ownerInfo = "Alice",
                )
            },
        ) { h, session ->
            val vm = viewModel(h, session)

            vm.setOwnerInfoExpanded(true)
            awaitRust { vm.state.value.ownerInfoLoaded }

            assertNull(vm.state.value.firmwareVersion)
        }
    }

    @Test
    fun anotherNodesStatusPushLeavesThisNodesRequestLoading() = runTest {
        withStatusHarness { h, session ->
            val vm = viewModel(h, session)
            vm.statusState.update { it.copy(isLoadingStatus = true) }

            val accepted = vm.applyStatus(testStatusResponse(publicKey = ByteArray(32) { 0x11 }))

            assertFalse(accepted)
            assertTrue(vm.state.value.isLoadingStatus)
            assertNull(vm.state.value.status)
        }
    }

    @Test
    fun neighborsLoadOnFirstExpand() = runTest {
        withStatusHarness(
            linkConfigurator = {
                neighboursResponse = testNeighboursResponse(
                    totalCount = 1,
                    neighbours = listOf(testNeighbour(prefix = 0x42, snr = 7.5)),
                )
            },
        ) { h, session ->
            val vm = viewModel(h, session)

            assertFalse(vm.state.value.neighborsLoaded)
            vm.setNeighborsExpanded(true)
            awaitRust { vm.state.value.neighborsLoaded }

            assertTrue(vm.state.value.neighborsExpanded)
            assertTrue(vm.state.value.neighborsLoaded)
            assertEquals(1, vm.state.value.neighbors.size)
            assertEquals(7.5, vm.state.value.neighbors[0].snr)
            assertTrue(h.link.requestNeighboursCalls.isNotEmpty())

            vm.setNeighborsExpanded(false)
            vm.setNeighborsExpanded(true)
            runCurrent()
            assertEquals(1, h.link.requestNeighboursCalls.size)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class NodeStatusViewModelSnapshotTest {
    @Test
    fun statusLoadExposesDeltaAgainstPreviousSnapshot() = runTest {
        val publicKey = testPublicKey()
        withStatusHarness(
            publicKey = publicKey,
            nodeStatusSnapshots = listOf(
                NodeStatusSnapshotDto(
                    id = Uuid.random(),
                    timestamp = 1_699_990_000.0,
                    nodePublicKey = publicKey,
                    batteryMillivolts = 3800,
                    lastSNR = 7.0,
                    lastRSSI = -90,
                    noiseFloor = -118,
                    uptimeSeconds = 100,
                ),
            ),
            linkConfigurator = {
                statusResponse = testStatusResponse(
                    publicKey = publicKey,
                    battery = 3900,
                    lastSNR = 8.5,
                    lastRSSI = -87,
                    noiseFloor = -120,
                )
            },
        ) { h, session ->
            val snapshotStore = RustNodeSnapshotStore(h.runtime.hostProvider)
            val snapshots = NodeSnapshotService(snapshotStore)
            val vm = NodeStatusViewModel(
                scope = backgroundScope,
                session = session,
                dependencies = NodeStatusViewModel.Dependencies(
                    repeaterAdminService = { h.repeater },
                    nodeSnapshotService = { snapshots },
                    nowEpochSeconds = { 1_700_000_000.0 },
                ),
            )

            vm.requestStatus()
            awaitRust { vm.state.value.statusLoaded }

            assertNotNull(vm.state.value.previousStatusSnapshot)
            val deltas = vm.state.value.statusDeltas
            assertEquals(0.1, deltas.batteryVolts!!, absoluteTolerance = 1e-9)
            assertEquals(1.5, deltas.snr!!, absoluteTolerance = 1e-9)
            assertEquals(3.0, deltas.rssi!!, absoluteTolerance = 1e-9)
            assertEquals(-2.0, deltas.noiseFloor!!, absoluteTolerance = 1e-9)
        }
    }

    @Test
    fun neighborsLoadExposesBaselineForNewAndDisappeared() = runTest {
        val publicKey = testPublicKey()
        val oldPrefix = ByteArray(6) { 0x11 }
        val keepPrefix = ByteArray(6) { 0x22 }
        withStatusHarness(
            publicKey = publicKey,
            nodeStatusSnapshots = listOf(
                NodeStatusSnapshotDto(
                    id = Uuid.random(),
                    timestamp = 1_699_990_000.0,
                    nodePublicKey = publicKey,
                    neighborSnapshots = listOf(
                        NeighborSnapshotEntry(publicKeyPrefix = oldPrefix, snr = 3.0, secondsAgo = 60),
                        NeighborSnapshotEntry(publicKeyPrefix = keepPrefix, snr = 5.0, secondsAgo = 30),
                    ),
                ),
            ),
            linkConfigurator = {
                neighboursResponse = testNeighboursResponse(
                    totalCount = 2,
                    neighbours = listOf(
                        testNeighbour(prefix = 0x22, snr = 6.0),
                        testNeighbour(prefix = 0x33, snr = 4.0),
                    ),
                )
            },
        ) { h, session ->
            val snapshotStore = RustNodeSnapshotStore(h.runtime.hostProvider)
            val snapshotService = NodeSnapshotService(snapshotStore)
            val vm = NodeStatusViewModel(
                scope = backgroundScope,
                session = session,
                dependencies = NodeStatusViewModel.Dependencies(
                    repeaterAdminService = { h.repeater },
                    nodeSnapshotService = { snapshotService },
                    nowEpochSeconds = { 1_700_000_000.0 },
                ),
            )

            vm.requestNeighbors()
            awaitRust { vm.state.value.neighborsLoaded }

            assertNotNull(vm.state.value.previousNeighborSnapshot)
            assertTrue(vm.state.value.seenNeighborPrefixes.isNotEmpty())
            assertTrue(
                NodeStatusDeltas.isNewNeighbor(
                    prefix = ByteArray(6) { 0x33 },
                    previousNeighborSnapshot = vm.state.value.previousNeighborSnapshot,
                    seenPrefixes = vm.state.value.seenNeighborPrefixes,
                ),
            )
            val disappeared = NodeStatusDeltas.disappearedNeighbors(
                vm.state.value.neighbors,
                vm.state.value.previousNeighborSnapshot?.neighborSnapshots,
            )
            assertEquals(1, disappeared.size)
            assertTrue(disappeared[0].publicKeyPrefix.contentEquals(oldPrefix))
        }
    }

    @Test
    fun startDiscoverySendsCommandAndPollsNeighbors() = runTest {
        withStatusHarness(
            linkConfigurator = {
                neighboursResponse = testNeighboursResponse(
                    totalCount = 1,
                    neighbours = listOf(testNeighbour(prefix = 0x55, snr = 4.0)),
                )
            },
        ) { h, session ->
            val vm = viewModel(h, session)
            runCurrent()

            vm.startDiscovery()
            awaitRust { h.link.sendCommandCalls.lastOrNull()?.second?.endsWith("discover.neighbors") == true }
            assertTrue(vm.state.value.isDiscovering)
            assertEquals(60, vm.state.value.discoverySecondsRemaining)
            assertTrue(h.link.sendCommandCalls.single().second.endsWith("discover.neighbors"))

            answerCli(h.link, session.publicKey, "discover.neighbors", "OK")
            awaitRust { vm.discoveryDeadlineMillis != null }

            advanceTimeBy(5_000)
            awaitRust { h.link.requestNeighboursCalls.isNotEmpty() && vm.state.value.neighbors.size == 1 }
            assertTrue(vm.state.value.discoverySecondsRemaining <= 55)
            assertTrue(h.link.requestNeighboursCalls.isNotEmpty())
            assertEquals(1, vm.state.value.neighbors.size)

            vm.stopDiscovery()
            runCurrent()
            assertFalse(vm.state.value.isDiscovering)
            assertEquals(0, vm.state.value.discoverySecondsRemaining)
        }
    }

    @Test
    fun startDiscoveryIgnoredForGuestSession() = runTest {
        withStatusHarness(permissionLevel = RoomPermissionLevel.GUEST) { h, session ->
            val vm = NodeStatusViewModel(
                scope = backgroundScope,
                session = session,
                dependencies = NodeStatusViewModel.Dependencies(
                    repeaterAdminService = { h.repeater },
                ),
            )
            runCurrent()
            vm.startDiscovery()
            runCurrent()
            assertFalse(vm.state.value.isDiscovering)
            assertTrue(h.link.sendCommandCalls.isEmpty())
        }
    }

    @Test
    fun aFailedDiscoverCommandStopsDiscovery() = runTest {
        withStatusHarness(linkConfigurator = { sendCommandErrorCode = RADIO_ERR_NOT_FOUND }) { h, session ->
            val vm = viewModel(h, session)
            runCurrent()

            vm.startDiscovery()
            awaitRust { !vm.state.value.isDiscovering && vm.state.value.neighborsSectionError != null }

            val expected =
                checkNotNull(RemoteNodeError.SessionError(MeshError.DeviceError(RADIO_ERR_NOT_FOUND)).message)
            assertFalse(vm.state.value.isDiscovering)
            assertEquals(0, vm.state.value.discoverySecondsRemaining)
            assertEquals(NodeSectionError.Message(expected), vm.state.value.neighborsSectionError)
        }
    }

    @Test
    fun aCancelledDiscoverCommandClearsDiscovery() = runTest {
        withStatusHarness { h, session ->
            val vm = viewModel(h, session)
            runCurrent()

            vm.startDiscovery()
            awaitRust { h.link.sendCommandCalls.size == 1 }
            vm.discoverJob?.cancel()
            awaitRust { !vm.state.value.isDiscovering }

            assertFalse(vm.state.value.isDiscovering)
            assertEquals(0, vm.state.value.discoverySecondsRemaining)
            assertNull(vm.state.value.neighborsSectionError)
        }
    }

    @Test
    fun aFailedNeighborPollKeepsDiscoveryRunning() = runTest {
        withStatusHarness { h, session ->
            val vm = viewModel(h, session)
            runCurrent()
            vm.startDiscovery()
            answerCli(h.link, session.publicKey, "discover.neighbors", "OK")
            awaitRust { vm.discoveryDeadlineMillis != null }
            h.link.neighboursErrorCode = RADIO_ERR_NOT_FOUND

            val afterOnePoll =
                NodeStatusViewModel.DISCOVERY_DURATION_SECONDS - NodeStatusViewModel.DISCOVERY_POLL_INTERVAL_SECONDS
            val afterTwoPolls = afterOnePoll - NodeStatusViewModel.DISCOVERY_POLL_INTERVAL_SECONDS
            advanceTimeBy(NodeStatusViewModel.DISCOVERY_POLL_INTERVAL_SECONDS * NodeStatusViewModel.DISCOVERY_TICK_MS)
            awaitRust { vm.state.value.neighborsSectionError != null }
            val expected =
                checkNotNull(RemoteNodeError.SessionError(MeshError.DeviceError(RADIO_ERR_NOT_FOUND)).message)
            assertTrue(vm.state.value.isDiscovering)
            assertEquals(afterOnePoll, vm.state.value.discoverySecondsRemaining)
            assertEquals(NodeSectionError.Message(expected), vm.state.value.neighborsSectionError)

            h.link.neighboursErrorCode = null
            advanceTimeBy(NodeStatusViewModel.DISCOVERY_POLL_INTERVAL_SECONDS * NodeStatusViewModel.DISCOVERY_TICK_MS)
            awaitRust { vm.state.value.neighborsSectionError == null }
            assertTrue(vm.state.value.isDiscovering)
            assertEquals(afterTwoPolls, vm.state.value.discoverySecondsRemaining)
            assertNull(vm.state.value.neighborsSectionError)
            vm.stopDiscovery()
        }
    }

    @Test
    fun aCancelledNeighborPollStopsTheCountdownWithoutASectionError() = runTest {
        val parked = CompletableDeferred<one.meshcore.meshcore.NeighboursResponse>()
        withStatusHarness { h, session ->
            val vm = viewModel(h, session)
            runCurrent()
            vm.startDiscovery()
            answerCli(h.link, session.publicKey, "discover.neighbors", "OK")
            awaitRust { vm.discoveryDeadlineMillis != null }
            h.link.onRequestNeighbours = { _, _, _, _ -> NeighboursWireReply.Deferred(parked) }

            val afterOnePoll =
                NodeStatusViewModel.DISCOVERY_DURATION_SECONDS - NodeStatusViewModel.DISCOVERY_POLL_INTERVAL_SECONDS
            advanceTimeBy(NodeStatusViewModel.DISCOVERY_POLL_INTERVAL_SECONDS * NodeStatusViewModel.DISCOVERY_TICK_MS)
            awaitRust { h.link.requestNeighboursCalls.size == 1 }
            val closing = CoroutineScope(Dispatchers.IO).launch { h.closeAsync() }
            awaitRust { vm.discoverJob?.isActive != true && closing.isCompleted }

            val remaining = vm.state.value.discoverySecondsRemaining
            assertFalse(vm.state.value.isDiscovering)
            assertEquals(afterOnePoll, remaining)
            assertNull(vm.state.value.neighborsSectionError)

            advanceTimeBy(NodeStatusViewModel.DISCOVERY_POLL_INTERVAL_SECONDS * NodeStatusViewModel.DISCOVERY_TICK_MS)
            runCurrent()
            assertEquals(remaining, vm.state.value.discoverySecondsRemaining)
            assertNull(vm.state.value.neighborsSectionError)
        }
    }

    @Test
    fun loadAndSaveOcvPreset() = runTest {
        withOcvRuntime { runtime ->
            val publicKey = testPublicKey()
            val session = testSession(publicKey = publicKey, permissionLevel = RoomPermissionLevel.ADMIN)
            val radioId = Uuid.normalized("D0000000-0000-0000-0000-000000000001")
            val contactId = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
            seedOcvContact(
                runtime,
                repeaterContact(
                    id = contactId,
                    radioID = radioId,
                    publicKey = publicKey,
                    preset = OCVPreset.LI_FE_PO4,
                ),
            )
            val contactService = ContactService(
                store = runtime.contactStore,
                now = { 0L },
                engine = runtime.host,
            )
            val vm = NodeStatusViewModel(
                scope = backgroundScope,
                session = session,
                dependencies = NodeStatusViewModel.Dependencies(
                    repeaterAdminService = { null },
                    contactService = { contactService },
                    radioId = { radioId },
                ),
            )
            vm.setBatteryCurveExpanded(true)
            awaitRust { vm.state.value.ocvLoaded }
            assertEquals(OCVPreset.LI_FE_PO4, vm.state.value.ocvPreset)

            vm.selectOcvPreset(OCVPreset.LI_ION)
            awaitRust { !vm.state.value.isSavingOcv && vm.state.value.ocvPreset == OCVPreset.LI_ION }
            val saved = runtime.contactStore.fetchContact(contactId)
            assertEquals(OCVPreset.LI_ION.rawValue, saved?.ocvPreset)
            assertNull(saved?.customOCVArrayString)
        }
    }

    @Test
    fun selectOcvPresetWhileDisconnectedDoesNotPersist() = runTest {
        withOcvRuntime { runtime ->
            val publicKey = testPublicKey()
            val session = testSession(publicKey = publicKey, permissionLevel = RoomPermissionLevel.ADMIN)
            val radioId = Uuid.normalized("D0000000-0000-0000-0000-000000000002")
            val contactId = Uuid.normalized("C0000000-0000-0000-0000-000000000003")
            seedOcvContact(
                runtime,
                repeaterContact(
                    id = contactId,
                    radioID = radioId,
                    publicKey = publicKey,
                    preset = OCVPreset.LI_FE_PO4,
                ),
            )
            val contactService = ContactService(
                store = runtime.contactStore,
                now = { 0L },
                engine = runtime.host,
            )
            val vm = NodeStatusViewModel(
                scope = backgroundScope,
                session = session,
                dependencies = NodeStatusViewModel.Dependencies(
                    repeaterAdminService = { null },
                    contactService = { contactService },
                    radioId = { radioId },
                    isRadioConnected = { false },
                ),
            )
            runCurrent()
            vm.selectOcvPreset(OCVPreset.LI_ION)
            awaitRust { vm.state.value.ocvError != null }
            assertEquals(
                OCVPreset.LI_FE_PO4.rawValue,
                runtime.contactStore.fetchContact(contactId)?.ocvPreset,
            )
            assertEquals(
                NodeSectionError.Message(NodeStatusViewModel.OCV_SAVE_NO_CONTACT_KEY),
                vm.state.value.ocvError,
            )
        }
    }

    @Test
    fun commitOcvValuesPersistsCustomCurve() = runTest {
        withOcvRuntime { runtime ->
            val publicKey = testPublicKey()
            val session = testSession(publicKey = publicKey, permissionLevel = RoomPermissionLevel.ADMIN)
            val radioId = Uuid.normalized("D0000000-0000-0000-0000-000000000002")
            val contactId = Uuid.normalized("C0000000-0000-0000-0000-000000000002")
            seedOcvContact(
                runtime,
                repeaterContact(
                    id = contactId,
                    radioID = radioId,
                    publicKey = publicKey,
                    preset = OCVPreset.LI_ION,
                ),
            )
            val contactService = ContactService(
                store = runtime.contactStore,
                now = { 0L },
                engine = runtime.host,
            )
            val vm = NodeStatusViewModel(
                scope = backgroundScope,
                session = session,
                dependencies = NodeStatusViewModel.Dependencies(
                    repeaterAdminService = { null },
                    contactService = { contactService },
                    radioId = { radioId },
                ),
            )
            vm.setBatteryCurveExpanded(true)
            awaitRust { vm.state.value.ocvLoaded }

            val custom = listOf(4000, 3900, 3800, 3700, 3600, 3500, 3400, 3300, 3200, 3100, 3000)
            vm.commitOcvValues(custom)
            awaitRust { !vm.state.value.isSavingOcv && vm.state.value.ocvPreset == OCVPreset.CUSTOM }
            assertEquals(custom, vm.state.value.ocvValues)
            val saved = runtime.contactStore.fetchContact(contactId)
            assertEquals(OCVPreset.CUSTOM.rawValue, saved?.ocvPreset)
            assertEquals(BatteryOcv.encodeCustomArray(custom), saved?.customOCVArrayString)
        }
    }

    @Test
    fun commitOcvValuesRejectsAscendingWithoutPersisting() = runTest {
        withOcvRuntime { runtime ->
            val publicKey = testPublicKey()
            val session = testSession(publicKey = publicKey, permissionLevel = RoomPermissionLevel.ADMIN)
            val radioId = Uuid.normalized("D0000000-0000-0000-0000-000000000003")
            val contactId = Uuid.normalized("C0000000-0000-0000-0000-000000000003")
            seedOcvContact(
                runtime,
                repeaterContact(
                    id = contactId,
                    radioID = radioId,
                    publicKey = publicKey,
                    preset = OCVPreset.LI_ION,
                ),
            )
            val contactService = ContactService(
                store = runtime.contactStore,
                now = { 0L },
                engine = runtime.host,
            )
            val vm = NodeStatusViewModel(
                scope = backgroundScope,
                session = session,
                dependencies = NodeStatusViewModel.Dependencies(
                    repeaterAdminService = { null },
                    contactService = { contactService },
                    radioId = { radioId },
                ),
            )
            runCurrent()
            val bad = listOf(4190, 4050, 4100, 3890, 3800, 3720, 3630, 3530, 3420, 3300, 3100)
            vm.commitOcvValues(bad)
            runCurrent()
            assertEquals(OCVPreset.LI_ION, vm.state.value.ocvPreset)
            assertEquals("not_descending", (vm.state.value.ocvError as? NodeSectionError.Message)?.text)
            assertNull(runtime.contactStore.fetchContact(contactId)?.customOCVArrayString)
        }
    }

    @Test
    fun aFailedOcvLoadMarksTheCurveUnavailable() = runTest {
        withOcvRuntime { runtime ->
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = error("disk full")
            }
            val vm = ocvStatusViewModel(runtime.host, store)
            vm.setBatteryCurveExpanded(true)
            runCurrent()
            assertTrue(vm.state.value.ocvLoaded)
            assertEquals(
                NodeSectionError.Message(NodeStatusViewModel.OCV_LOAD_FAILED_KEY),
                vm.state.value.ocvError,
            )
        }
    }

    @Test
    fun aCancelledOcvLoadLeavesTheCurveUnset() = runTest {
        withOcvRuntime { runtime ->
            var failure: Throwable? = CancellationException("superseded")
            val publicKey = testPublicKey()
            seedOcvContact(runtime, repeaterContact(publicKey, OCVPreset.LI_FE_PO4))
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? {
                    failure?.let { throw it }
                    return runtime.contactStore.fetchContact(radioID, publicKey)
                }
            }
            val vm = ocvStatusViewModel(runtime.host, store, publicKey)
            vm.setBatteryCurveExpanded(true)
            runCurrent()
            assertFalse(vm.state.value.ocvLoaded)
            assertNull(vm.state.value.ocvError)

            failure = null
            vm.loadOcvSettings()
            awaitRust { vm.state.value.ocvLoaded }
            assertEquals(OCVPreset.LI_FE_PO4, vm.state.value.ocvPreset)
            assertNull(vm.state.value.ocvError)
        }
    }

    @Test
    fun aFailedOcvSaveReportsTheSaveError() = runTest {
        withOcvRuntime { runtime ->
            val publicKey = testPublicKey()
            seedOcvContact(runtime, repeaterContact(publicKey, OCVPreset.LI_FE_PO4))
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun updateContactLocalFields(id: Uuid, patch: ContactLocalFieldsPatch): Boolean {
                    error("disk full")
                }
            }
            val vm = ocvStatusViewModel(runtime.host, store, publicKey)
            vm.setBatteryCurveExpanded(true)
            awaitRust { vm.state.value.ocvLoaded }
            assertEquals(OCVPreset.LI_FE_PO4, vm.state.value.ocvPreset)

            vm.selectOcvPreset(OCVPreset.LI_ION)
            awaitRust { !vm.state.value.isSavingOcv && vm.state.value.ocvError != null }
            assertEquals(
                NodeSectionError.Message(NodeStatusViewModel.OCV_SAVE_FAILED_KEY),
                vm.state.value.ocvError,
            )
            assertEquals(OCVPreset.LI_FE_PO4.rawValue, runtime.contactStore.fetchContact(repeaterContactId)?.ocvPreset)
        }
    }

    @Test
    fun aCancelledOcvSaveClearsTheBusyFlagWithoutAnError() = runTest {
        withOcvRuntime { runtime ->
            var saveFailure: Throwable? = null
            val publicKey = testPublicKey()
            seedOcvContact(runtime, repeaterContact(publicKey, OCVPreset.LI_FE_PO4))
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun updateContactLocalFields(id: Uuid, patch: ContactLocalFieldsPatch): Boolean {
                    saveFailure?.let { throw it }
                    return runtime.contactStore.updateContactLocalFields(id, patch)
                }
            }
            val vm = ocvStatusViewModel(runtime.host, store, publicKey)
            vm.setBatteryCurveExpanded(true)
            awaitRust { vm.state.value.ocvLoaded }
            saveFailure = CancellationException("superseded")

            vm.selectOcvPreset(OCVPreset.LI_ION)
            awaitRust { !vm.state.value.isSavingOcv }
            assertNull(vm.state.value.ocvError)
            assertEquals(OCVPreset.LI_FE_PO4.rawValue, runtime.contactStore.fetchContact(repeaterContactId)?.ocvPreset)

            saveFailure = null
            vm.selectOcvPreset(OCVPreset.LILY_GO_T_BEAM_1W)
            awaitRust { !vm.state.value.isSavingOcv && vm.state.value.ocvPreset == OCVPreset.LILY_GO_T_BEAM_1W }
            assertNull(vm.state.value.ocvError)
            assertEquals(
                OCVPreset.LILY_GO_T_BEAM_1W.rawValue,
                runtime.contactStore.fetchContact(repeaterContactId)?.ocvPreset,
            )
        }
    }

    private suspend fun withOcvRuntime(block: suspend (TestRustRuntime) -> Unit) {
        val runtime = TestRustRuntime(prefix = "mc1-ui-ocv-")
        try {
            block(runtime)
        } finally {
            runtime.close()
        }
    }

    private suspend fun seedOcvContact(runtime: TestRustRuntime, contact: ContactDto) {
        runtime.seedBackup(
            devices = listOf(testDeviceDto(radioID = contact.radioID, publicKey = ByteArray(32) { 0x01 })),
            contacts = listOf(contact),
        )
    }

    private val repeaterRadioId = Uuid.normalized("D0000000-0000-0000-0000-0000000000A1")
    private val repeaterContactId = Uuid.normalized("C0000000-0000-0000-0000-0000000000A1")

    private fun TestScope.ocvStatusViewModel(
        host: RustRuntimeHost,
        store: ContactStore,
        publicKey: ByteArray = testPublicKey(),
    ): NodeStatusViewModel {
        val session = testSession(publicKey = publicKey, permissionLevel = RoomPermissionLevel.ADMIN)
        val contactService = ContactService(
            store = store,
            now = { 0L },
            engine = host,
        )
        return NodeStatusViewModel(
            scope = backgroundScope,
            session = session,
            dependencies = NodeStatusViewModel.Dependencies(
                repeaterAdminService = { null },
                contactService = { contactService },
                radioId = { repeaterRadioId },
            ),
        )
    }

    private fun repeaterContact(
        publicKey: ByteArray,
        preset: OCVPreset,
        id: Uuid = repeaterContactId,
        radioID: Uuid = repeaterRadioId,
    ): ContactDto = testContactDto(
        id = id,
        radioID = radioID,
        publicKey = publicKey,
        name = "Repeater",
        typeRawValue = ContactType.REPEATER.raw,
    ).copy(ocvPreset = preset.rawValue)
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.quietRepeaterStatus(): QuietRepeaterStatus {
    val reads = QuietRepeaterStatusReads()
    val vm = NodeStatusViewModel(
        scope = backgroundScope,
        session = testSession(),
        dependencies = NodeStatusViewModel.Dependencies(
            repeaterAdminService = {
                reads.adminReads += 1
                null
            },
            contactService = {
                reads.contactReads += 1
                null
            },
            radioId = {
                reads.radioReads += 1
                null
            },
        ),
    )
    runCurrent()
    val adminAfterInit = reads.adminReads
    assertEquals(0, adminAfterInit)
    assertEquals(0, reads.contactReads)
    assertEquals(0, reads.radioReads)
    return QuietRepeaterStatus(vm, adminAfterInit, reads)
}

private class QuietRepeaterStatus(
    val vm: NodeStatusViewModel,
    private val adminAfterInit: Int,
    val reads: QuietRepeaterStatusReads,
) {
    fun assertStillQuiet() {
        assertEquals(adminAfterInit, reads.adminReads)
        assertEquals(0, reads.contactReads)
        assertEquals(0, reads.radioReads)
    }
}

private class QuietRepeaterStatusReads {
    var adminReads = 0
    var contactReads = 0
    var radioReads = 0
}
