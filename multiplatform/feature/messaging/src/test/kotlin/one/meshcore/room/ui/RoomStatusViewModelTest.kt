package one.meshcore.room.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.TelemetrySnapshotEntry
import one.meshcore.battery.OCVPreset
import one.meshcore.battery.OcvCurveError
import one.meshcore.contact.ContactLocalFieldsPatch
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.remotenode.LPPValue
import one.meshcore.remotenode.NodeSnapshotService
import one.meshcore.remotenode.testPublicKey
import one.meshcore.remotenode.ui.NodeSectionError
import one.meshcore.room.RoomAdminService
import one.meshcore.room.RoomMembershipStore
import one.meshcore.room.roomSession
import one.meshcore.rust.StatusWireReply
import one.meshcore.rust.TelemetryWireReply
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.persistence.seedDevice
import one.meshcore.testing.testContactDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class RoomStatusViewModelTest {
    private class StatusHarness(val rig: ConnectedRoomRustRig, val session: RoomMembershipDto) : AutoCloseable {
        val admin: RoomAdminService get() = rig.services.roomAdminService
        val snapshots: NodeSnapshotService get() = rig.services.nodeSnapshotService
        val link: TestMeshLink get() = rig.link

        override fun close() = rig.close()
    }

    private suspend fun TestScope.openStatusHarness(
        publicKey: ByteArray = testPublicKey(),
        outPathLength: Int = ROOM_FLOOD_PATH_LENGTH,
        initialSnapshots: List<NodeStatusSnapshotDto> = emptyList(),
        unixSecs: UInt = ROOM_RIG_UNIX_SECS.toUInt(),
    ): StatusHarness {
        val rig = openConnectedRoomRig(
            contacts = listOf(roomWireContact(publicKey = publicKey, outPathLength = outPathLength)),
            initialSnapshots = initialSnapshots,
            unixSecs = unixSecs,
        )
        val session = rig.joinRoom(publicKey = publicKey)
        return StatusHarness(rig = rig, session = session)
    }

    private fun TestScope.viewModel(
        harness: StatusHarness,
        nowEpochSeconds: () -> Double = { ROOM_RIG_UNIX_SECS.toDouble() },
    ): RoomStatusViewModel = RoomStatusViewModel(
        scope = backgroundScope,
        target = harness.session.toTarget(),
        dependencies = RoomStatusViewModel.Dependencies(
            roomAdminService = { harness.admin },
            nodeSnapshotService = { harness.snapshots },
            nowEpochSeconds = nowEpochSeconds,
        ),
    )

    @Test
    fun closePreventsFurtherRequestsFromReachingTheRadio() = runTest {
        openStatusHarness().use { harness ->
            val vm = viewModel(harness)
            runCurrent()
            val statusCalls = harness.link.requestStatusCalls.size
            val telemetryCalls = harness.link.requestTelemetryCalls.size

            vm.close()
            vm.requestStatus()
            vm.requestTelemetry()
            runCurrent()

            assertEquals(statusCalls, harness.link.requestStatusCalls.size)
            assertEquals(telemetryCalls, harness.link.requestTelemetryCalls.size)
        }
    }

    @Test
    fun unchangedPresetAndCollapsedStatusKeepRadioQuiet() = runTest {
        var reads = 0
        val vm = RoomStatusViewModel(
            scope = backgroundScope,
            target = roomSession().toTarget(),
            dependencies = RoomStatusViewModel.Dependencies(
                roomAdminService = { null.also { reads += 1 } },
                contactService = { null.also { reads += 1 } },
                radioId = { null.also { reads += 1 } },
            ),
        )
        runCurrent()
        vm.commitOcvValues(OCVPreset.LI_ION.ocvArray)
        vm.setStatusExpanded(false)
        runCurrent()

        assertEquals(0, reads)
        assertEquals(OCVPreset.LI_ION, vm.state.value.ocvPreset)
        assertFalse(vm.state.value.statusExpanded)
    }

    @Test
    fun firstExpandLoadsStatusWithRoomPosts() = runTest {
        openStatusHarness().use { h ->
            h.link.onRequestStatus = { _, _ ->
                StatusWireReply.RawPayload(roomStatusPayload(posted = 42, pushed = 7))
            }
            val vm = viewModel(h)

            assertFalse(vm.state.value.statusLoaded)
            vm.setStatusExpanded(true)
            awaitCondition { vm.state.value.statusLoaded }

            assertTrue(vm.state.value.statusExpanded)
            assertTrue(vm.state.value.statusLoaded)
            val status = assertNotNull(vm.state.value.status)
            assertEquals(42, status.roomServerPostedCount)
            assertEquals(7, status.roomServerPostPushCount)
            assertEquals(1, h.link.requestStatusCalls.size)

            vm.setStatusExpanded(false)
            vm.setStatusExpanded(true)
            runCurrent()
            assertEquals(1, h.link.requestStatusCalls.size)
            vm.close()
        }
    }

    @Test
    fun requestStatusUnknownSessionSurfacesFailed() = runTest {
        withIdleRustRuntime { runtime ->
            val admin = RoomAdminService(
                runtime.roomMembershipStore,
                runtime.remoteAdminTargetStore,
                engine = runtime.host,
            )
            val vm = RoomStatusViewModel(
                scope = backgroundScope,
                target = roomSession().toTarget(),
                dependencies = RoomStatusViewModel.Dependencies(roomAdminService = { admin }),
            )
            vm.requestStatus()
            awaitCondition { vm.state.value.statusSectionError != null }
            assertIs<NodeSectionError.Failed>(vm.state.value.statusSectionError)
            assertFalse(vm.state.value.isLoadingStatus)
            assertNull(vm.state.value.status)
            vm.close()
        }
    }

    @Test
    fun firstTelemetryExpandDecodesPointsAndReloadsHistory() = runTest {
        val publicKey = testPublicKey()
        openStatusHarness(publicKey = publicKey).use { h ->
            h.link.onRequestTelemetry = { _, _ ->
                TelemetryWireReply.RawLpp(lppVoltageBytes(1, 3.99))
            }
            val vm = viewModel(h)

            vm.setTelemetryExpanded(true)
            awaitCondition { vm.state.value.telemetryLoaded && vm.state.value.historySnapshots.isNotEmpty() }

            assertTrue(vm.state.value.telemetryLoaded)
            assertEquals(1, h.link.requestTelemetryCalls.size)
            assertNull(vm.state.value.telemetrySectionError)
            assertEquals(1, vm.state.value.telemetryDataPoints.size)
            val volts = (vm.state.value.telemetryDataPoints[0].value as LPPValue.FloatValue).value
            assertEquals(3.99, volts, absoluteTolerance = 0.001)

            vm.setTelemetryExpanded(false)
            vm.setTelemetryExpanded(true)
            runCurrent()
            assertEquals(1, h.link.requestTelemetryCalls.size)

            val rows = vm.state.value.historySnapshots
            assertTrue(rows.isNotEmpty())
            assertEquals(
                listOf(TelemetrySnapshotEntry(1, one.meshcore.remotenode.LPPSensorType.VOLTAGE, 3.99)),
                rows.last().telemetryEntries.orEmpty(),
            )
            vm.close()
        }
    }

    @Test
    fun emptyTelemetryRawMarksLoadedWithNoSensorRows() = runTest {
        openStatusHarness().use { h ->
            h.link.onRequestTelemetry = { _, _ -> TelemetryWireReply.RawLpp(ByteArray(0)) }
            val vm = viewModel(h)

            vm.setTelemetryExpanded(true)
            awaitCondition { vm.state.value.telemetryLoaded }

            assertTrue(vm.state.value.telemetryLoaded)
            assertTrue(vm.state.value.telemetryDataPoints.isEmpty())
            vm.close()
        }
    }

    @Test
    fun gpsOnlyTelemetryExtractsLocationFix() = runTest {
        val publicKey = testPublicKey()
        openStatusHarness(publicKey = publicKey).use { h ->
            h.link.onRequestTelemetry = { _, _ ->
                TelemetryWireReply.RawLpp(lppGpsBytes(1, GPS_LATITUDE, GPS_LONGITUDE, GPS_ALTITUDE))
            }
            val vm = viewModel(h)

            vm.requestTelemetry()
            awaitCondition { vm.state.value.telemetryLoaded }

            val fix = assertNotNull(vm.state.value.currentLocationFix)
            assertEquals(GPS_LATITUDE, fix.latitude)
            assertEquals(GPS_LONGITUDE, fix.longitude)
            vm.close()
        }
    }

    @Test
    fun statusTimeoutSurfacesTheTimeoutSectionError() = runTest {
        openStatusHarness(outPathLength = ROOM_FLOOD_PATH_LENGTH).use { h ->
            h.link.onRequestStatus = { _, _ -> StatusWireReply.NoReply(suggestedTimeoutMs = 500u) }
            val vm = viewModel(h)

            vm.requestStatus()
            awaitCondition { h.link.requestStatusCalls.size >= 1 }
            advanceRustUntil(h.rig, REMOTE_TIMEOUT_STEP) { vm.state.value.statusSectionError != null }

            assertIs<NodeSectionError.Timeout>(vm.state.value.statusSectionError)
            assertFalse(vm.state.value.statusLoaded)
            assertFalse(vm.state.value.isLoadingStatus)
            vm.close()
        }
    }

    @Test
    fun telemetryTimeoutSurfacesSectionError() = runTest {
        openStatusHarness(outPathLength = ROOM_FLOOD_PATH_LENGTH).use { h ->
            h.link.onRequestTelemetry = { _, _ -> TelemetryWireReply.NoReply(suggestedTimeoutMs = 500u) }
            val vm = viewModel(h)

            vm.requestTelemetry()
            awaitCondition { h.link.requestTelemetryCalls.size >= 1 }
            advanceRustUntil(h.rig, REMOTE_TIMEOUT_STEP) { vm.state.value.telemetrySectionError != null }

            assertIs<NodeSectionError.Timeout>(vm.state.value.telemetrySectionError)
            assertFalse(vm.state.value.telemetryLoaded)
            assertFalse(vm.state.value.isLoadingTelemetry)
            vm.close()
        }
    }

    @Test
    fun requestTelemetryUnknownSessionSurfacesFailed() = runTest {
        withIdleRustRuntime { runtime ->
            val admin = RoomAdminService(
                runtime.roomMembershipStore,
                runtime.remoteAdminTargetStore,
                engine = runtime.host,
            )
            val vm = RoomStatusViewModel(
                scope = backgroundScope,
                target = roomSession().toTarget(),
                dependencies = RoomStatusViewModel.Dependencies(roomAdminService = { admin }),
            )
            vm.requestTelemetry()
            awaitCondition { vm.state.value.telemetrySectionError != null }
            assertIs<NodeSectionError.Failed>(vm.state.value.telemetrySectionError)
            assertFalse(vm.state.value.isLoadingTelemetry)
            assertFalse(vm.state.value.telemetryLoaded)
            vm.close()
        }
    }

    @Test
    fun failedAndCancelledRequestsSurfaceErrorsOrClearLoading() = runTest {
        withIdleRustRuntime { runtime ->
            val failingAdmin = RoomAdminService(
                throwingRoomStore(runtime) { IllegalStateException("link down") },
                engine = runtime.host,
            )
            val failingVm = RoomStatusViewModel(
                scope = backgroundScope,
                target = roomSession().toTarget(),
                dependencies = RoomStatusViewModel.Dependencies(roomAdminService = { failingAdmin }),
            )
            failingVm.requestStatus()
            failingVm.requestTelemetry()
            runCurrent()
            assertEquals(NodeSectionError.Message("link down"), failingVm.state.value.statusSectionError)
            assertEquals(NodeSectionError.Message("link down"), failingVm.state.value.telemetrySectionError)
            assertFalse(failingVm.state.value.isLoadingStatus)
            assertFalse(failingVm.state.value.isLoadingTelemetry)
            failingVm.close()

            val cancellingAdmin = RoomAdminService(
                throwingRoomStore(runtime) { CancellationException("superseded") },
                engine = runtime.host,
            )
            val cancellingVm = RoomStatusViewModel(
                scope = backgroundScope,
                target = roomSession().toTarget(),
                dependencies = RoomStatusViewModel.Dependencies(roomAdminService = { cancellingAdmin }),
            )
            cancellingVm.requestStatus()
            cancellingVm.requestTelemetry()
            runCurrent()
            assertFalse(cancellingVm.state.value.isLoadingStatus)
            assertFalse(cancellingVm.state.value.isLoadingTelemetry)
            assertNull(cancellingVm.state.value.statusSectionError)
            assertNull(cancellingVm.state.value.telemetrySectionError)
            cancellingVm.close()
        }
    }

    @Test
    fun statusLoadReloadsHistorySnapshots() = runTest {
        openStatusHarness().use { h ->
            h.link.onRequestStatus = { _, _ ->
                StatusWireReply.RawPayload(roomStatusPayload(posted = 11, pushed = 3))
            }
            val vm = viewModel(h)

            vm.requestStatus()
            awaitCondition { vm.state.value.statusLoaded && vm.state.value.historySnapshots.isNotEmpty() }

            val latest = vm.state.value.historySnapshots.lastOrNull()
            assertNotNull(latest)
            assertEquals(11, latest.postedCount)
            assertEquals(3, latest.postPushCount)
            vm.close()
        }
    }

    @Test
    fun statusLoadExposesPreviousSnapshotDeltas() = runTest {
        val publicKey = testPublicKey()
        val baseline = NodeStatusSnapshotDto(
            id = Uuid.random(),
            timestamp = 1_000.0,
            nodePublicKey = publicKey,
            batteryMillivolts = 3800,
            lastSNR = 7.0,
            lastRSSI = -90,
            noiseFloor = -118,
            uptimeSeconds = 100,
        )
        val nowSeconds = 10_000L
        openStatusHarness(
            publicKey = publicKey,
            initialSnapshots = listOf(baseline),
            unixSecs = nowSeconds.toUInt(),
        ).use { h ->
            h.link.onRequestStatus = { _, _ ->
                StatusWireReply.RawPayload(
                    roomStatusPayload(
                        batteryMv = 3900,
                        lastSnrQuarterDb = 34,
                        lastRssi = -87,
                        noiseFloor = -120,
                    ),
                )
            }
            val vm = viewModel(h, nowEpochSeconds = { nowSeconds.toDouble() })

            vm.requestStatus()
            awaitCondition { vm.state.value.statusLoaded }

            assertNotNull(vm.state.value.previousStatusSnapshot)
            val deltas = vm.state.value.statusDeltas
            assertEquals(0.1, deltas.batteryVolts!!, absoluteTolerance = 1e-9)
            assertEquals(1.5, deltas.snr!!, absoluteTolerance = 1e-9)
            assertEquals(3.0, deltas.rssi!!, absoluteTolerance = 1e-9)
            assertEquals(-2.0, deltas.noiseFloor!!, absoluteTolerance = 1e-9)
            vm.close()
        }
    }

    @Test
    fun loadAndSaveOcvPresetAndRejectAscendingValues() = runTest {
        withIdleRustRuntime { runtime ->
            val publicKey = testPublicKey()
            val radioId = Uuid.normalized("A1000000-0000-0000-0000-0000000000A1")
            val contactId = Uuid.normalized("C0000000-0000-0000-0000-0000000000A1")
            val session = roomSession(radioID = radioId, publicKey = publicKey)
            runtime.seedBackup(
                devices = listOf(seedDevice(radioId, ByteArray(32) { 0x01 }, emptyList())),
                contacts = listOf(
                    testContactDto(
                        id = contactId,
                        radioID = radioId,
                        publicKey = publicKey,
                        name = "Room Server",
                        typeRawValue = ContactType.ROOM.raw,
                    ).copy(ocvPreset = OCVPreset.LI_FE_PO4.rawValue),
                ),
                roomMemberships = listOf(session),
            )
            val admin =
                RoomAdminService(runtime.roomMembershipStore, runtime.remoteAdminTargetStore, engine = runtime.host)
            val contactService = ContactService(
                store = runtime.contactStore,
                now = { 0L },
                engine = runtime.host,
            )
            val vm = RoomStatusViewModel(
                scope = backgroundScope,
                target = session.toTarget(),
                dependencies = RoomStatusViewModel.Dependencies(
                    roomAdminService = { admin },
                    contactService = { contactService },
                    radioId = { radioId },
                ),
            )
            vm.setBatteryCurveExpanded(true)
            awaitCondition { vm.state.value.ocvLoaded }
            assertEquals(OCVPreset.LI_FE_PO4, vm.state.value.ocvPreset)

            vm.selectOcvPreset(OCVPreset.LI_ION)
            awaitCondition { !vm.state.value.isSavingOcv && vm.state.value.ocvPreset == OCVPreset.LI_ION }
            val saved = runtime.contactStore.fetchContact(contactId)
            assertEquals(OCVPreset.LI_ION.rawValue, saved?.ocvPreset)
            assertNull(saved?.customOCVArrayString)

            val bad = listOf(3000, 3100, 3200, 3300, 3400, 3500, 3600, 3700, 3800, 3900, 4000)
            vm.commitOcvValues(bad)
            runCurrent()
            assertEquals(OCVPreset.LI_ION, vm.state.value.ocvPreset)
            assertEquals(OcvCurveError.NotDescending, vm.state.value.ocvError)
            assertNull(runtime.contactStore.fetchContact(contactId)?.customOCVArrayString)
            vm.close()
        }
    }

    @Test
    fun ocvLoadAndSaveFaultsSurfaceErrorsAndCancellationRecovers() = runTest {
        withIdleRustRuntime { runtime ->
            val publicKey = testPublicKey()
            val radioId = Uuid.normalized("A2000000-0000-0000-0000-0000000000A2")
            val contactId = Uuid.normalized("C0000000-0000-0000-0000-0000000000A2")
            val session = roomSession(radioID = radioId, publicKey = publicKey)
            runtime.seedBackup(
                devices = listOf(seedDevice(radioId, ByteArray(32) { 0x01 }, emptyList())),
                contacts = listOf(
                    testContactDto(
                        id = contactId,
                        radioID = radioId,
                        publicKey = publicKey,
                        name = "Room Server",
                        typeRawValue = ContactType.ROOM.raw,
                    ).copy(ocvPreset = OCVPreset.LI_FE_PO4.rawValue),
                ),
                roomMemberships = listOf(session),
            )
            val backing = runtime.contactStore
            val admin =
                RoomAdminService(runtime.roomMembershipStore, runtime.remoteAdminTargetStore, engine = runtime.host)

            val failLoadStore = object : ContactStore by backing {
                override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = error("disk full")
            }
            val failLoadService = ContactService(failLoadStore, { 0L }, runtime.host)
            val failLoadVm = RoomStatusViewModel(
                scope = backgroundScope,
                target = session.toTarget(),
                dependencies = RoomStatusViewModel.Dependencies(
                    roomAdminService = { admin },
                    contactService = { failLoadService },
                    radioId = { radioId },
                ),
            )
            failLoadVm.setBatteryCurveExpanded(true)
            awaitCondition { failLoadVm.state.value.ocvLoaded }
            assertTrue(failLoadVm.state.value.ocvLoaded)
            assertEquals(
                OcvCurveError.LoadFailed,
                failLoadVm.state.value.ocvError,
            )
            failLoadVm.close()

            var fetches = 0
            var saves = 0
            val faultStore = object : ContactStore by backing {
                override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? {
                    fetches += 1
                    if (fetches == 1) throw CancellationException("superseded")
                    return backing.fetchContact(radioID, publicKey)
                }

                override suspend fun updateContactLocalFields(id: Uuid, patch: ContactLocalFieldsPatch): Boolean {
                    saves += 1
                    return when (saves) {
                        1 -> error("disk full")
                        2 -> throw CancellationException("superseded")
                        else -> backing.updateContactLocalFields(id, patch)
                    }
                }
            }
            val faultService = ContactService(faultStore, { 0L }, runtime.host)
            val vm = RoomStatusViewModel(
                scope = backgroundScope,
                target = session.toTarget(),
                dependencies = RoomStatusViewModel.Dependencies(
                    roomAdminService = { admin },
                    contactService = { faultService },
                    radioId = { radioId },
                ),
            )
            vm.setBatteryCurveExpanded(true)
            runCurrent()
            assertFalse(vm.state.value.ocvLoaded)
            assertNull(vm.state.value.ocvError)

            vm.setBatteryCurveExpanded(true)
            awaitCondition { vm.state.value.ocvLoaded }
            assertEquals(OCVPreset.LI_FE_PO4, vm.state.value.ocvPreset)

            vm.selectOcvPreset(OCVPreset.LI_ION)
            awaitCondition { !vm.state.value.isSavingOcv && vm.state.value.ocvError != null }
            assertEquals(
                OcvCurveError.SaveFailed,
                vm.state.value.ocvError,
            )
            assertEquals(OCVPreset.LI_FE_PO4.rawValue, backing.fetchContact(contactId)?.ocvPreset)

            vm.selectOcvPreset(OCVPreset.LEAD_ACID)
            awaitCondition { !vm.state.value.isSavingOcv && saves == 2 }
            assertNull(vm.state.value.ocvError)
            assertEquals(OCVPreset.LI_FE_PO4.rawValue, backing.fetchContact(contactId)?.ocvPreset)

            vm.selectOcvPreset(OCVPreset.LILY_GO_T_BEAM_1W)
            awaitCondition { !vm.state.value.isSavingOcv && saves == 3 }
            assertEquals(OCVPreset.LILY_GO_T_BEAM_1W.rawValue, backing.fetchContact(contactId)?.ocvPreset)
            vm.close()
        }
    }

    private fun throwingRoomStore(runtime: TestRustRuntime, failure: () -> Throwable): RoomMembershipStore {
        val delegate = runtime.roomMembershipStore
        return object : RoomMembershipStore by delegate {
            override suspend fun fetchMembershipById(roomMembershipID: Uuid): RoomMembershipDto? = throw failure()
        }
    }

    private fun RoomMembershipDto.toTarget(): RemoteAdminTargetDto = RemoteAdminTargetDto(
        id = id,
        radioID = radioID,
        publicKey = publicKey,
        name = name,
        role = one.meshcore.model.RemoteNodeRole.ROOM_SERVER,
        latitude = latitude,
        longitude = longitude,
        isConnected = isConnected,
        permissionLevel = permissionLevel,
        lastConnectedDate = lastConnectedDate,
    )

    private companion object {
        const val GPS_LATITUDE = 10.0
        const val GPS_LONGITUDE = 20.0
        const val GPS_ALTITUDE = 100.0
        val REMOTE_TIMEOUT_STEP = 30.seconds
    }
}
