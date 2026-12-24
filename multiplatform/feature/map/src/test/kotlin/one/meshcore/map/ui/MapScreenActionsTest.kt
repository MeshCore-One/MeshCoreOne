package one.meshcore.map.ui

import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ConnectionMethod
import one.meshcore.backup.ContactDto
import one.meshcore.contact.AddContactError
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.map.LatLng
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.MapPoint
import one.meshcore.map.MapStyleSelection
import one.meshcore.map.PinStyle
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.map.FakeLocationService
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LocationPickerDeviceFramingTest {
    private val phone = LatLng(47.62, -122.35)
    private val saved = LatLng(37.77, -122.41)

    @Test
    fun anUnsetPositionFramesThePhoneFix() {
        assertEquals(
            LocationPickerDeviceFraming.FRAME_ON_FIX,
            locationPickerDeviceFraming(
                known = null,
                phoneFix = phone,
                isAuthorized = true,
                hasCamera = false,
                isRequestingFix = false,
            ),
        )
    }

    @Test
    fun anAuthorizedPhoneWithNoFixYetAsksForOne() {
        assertEquals(
            LocationPickerDeviceFraming.REQUEST_FIX,
            locationPickerDeviceFraming(
                known = null,
                phoneFix = null,
                isAuthorized = true,
                hasCamera = false,
                isRequestingFix = false,
            ),
        )
    }

    @Test
    fun aRequestAlreadyInFlightIsNotRepeated() {
        assertEquals(
            LocationPickerDeviceFraming.NONE,
            locationPickerDeviceFraming(
                known = null,
                phoneFix = null,
                isAuthorized = true,
                hasCamera = false,
                isRequestingFix = true,
            ),
        )
    }

    @Test
    fun theNodesOwnPositionOutranksThePhoneFix() {
        assertEquals(
            LocationPickerDeviceFraming.NONE,
            locationPickerDeviceFraming(
                known = saved,
                phoneFix = phone,
                isAuthorized = true,
                hasCamera = true,
                isRequestingFix = false,
            ),
        )
    }

    @Test
    fun anUnauthorizedPhoneIsNeverAsked() {
        assertEquals(
            LocationPickerDeviceFraming.NONE,
            locationPickerDeviceFraming(
                known = null,
                phoneFix = null,
                isAuthorized = false,
                hasCamera = false,
                isRequestingFix = false,
            ),
        )
    }

    @Test
    fun aMapTheUserHasMovedKeepsItsFraming() {
        assertEquals(
            LocationPickerDeviceFraming.NONE,
            locationPickerDeviceFraming(
                known = null,
                phoneFix = phone,
                isAuthorized = true,
                hasCamera = true,
                isRequestingFix = false,
            ),
        )
    }
}

class LocationPickerFrameTest {
    private val phone = LatLng(47.62, -122.35)

    @Test
    fun aKnownPositionOpensFramedAndAnEmptyOneDoesNot() {
        assertNull(locationPickerInitialCamera(null))
        assertEquals(
            MapCameraRegion(center = phone, spanLatDeg = DEFAULT_SPAN_DEG, spanLonDeg = DEFAULT_SPAN_DEG),
            locationPickerInitialCamera(phone),
        )
    }

    @Test
    fun framingRequestsAFixOrFramesThePhoneAndOtherwiseDoesNeither() {
        assertEquals(emptyList(), framingEffects(LocationPickerDeviceFraming.NONE, phone))
        assertEquals(listOf("request"), framingEffects(LocationPickerDeviceFraming.REQUEST_FIX, null))
        assertEquals(listOf("frame"), framingEffects(LocationPickerDeviceFraming.FRAME_ON_FIX, phone))
        assertEquals(emptyList(), framingEffects(LocationPickerDeviceFraming.FRAME_ON_FIX, null))
    }

    @Test
    fun aSelectedPinIsTheOnlyMarker() {
        assertEquals(emptyList(), locationPickerPoints(null))
        val points = locationPickerPoints(phone)
        assertEquals(1, points.size)
        assertEquals(PICKER_MARKER_ID, points.single().id)
        assertEquals(phone, points.single().coordinate)
        assertEquals(PinStyle.CROSSHAIR, points.single().pinStyle)
        assertNull(points.single().label)
        assertFalse(points.single().isClusterable)
    }

    private fun framingEffects(framing: LocationPickerDeviceFraming, phoneFix: LatLng?): List<String> {
        val effects = mutableListOf<String>()
        applyLocationPickerFraming(
            framing = framing,
            phoneFix = phoneFix,
            requestFix = { effects += "request" },
            frameOn = { region ->
                effects += "frame"
                assertEquals(locationPickerInitialCamera(phoneFix), region)
            },
        )
        return effects
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MapScreenActionsTest {
    @Test
    fun aKnownPhoneFixFramesWithoutAsking() = runTest {
        val harness = LocateHarness(phone = PHONE, fix = { FIX })
        harness.locate(mapScope())
        advanceUntilIdle()

        assertEquals(0, harness.service.requestCount)
        assertEquals(PHONE, harness.state.viewportRegion?.center)
        assertTrue(harness.state.isCenteredOnUser)
    }

    @Test
    fun aFreshFixFramesTheMap() = runTest {
        val harness = LocateHarness(fix = { FIX })
        harness.locate(mapScope())
        advanceUntilIdle()

        assertEquals(1, harness.service.requestCount)
        assertEquals(FIX, harness.state.viewportRegion?.center)
        assertTrue(harness.state.isCenteredOnUser)
    }

    @Test
    fun aMissedFixFramesTheRadioPosition() = runTest {
        val harness = LocateHarness(
            fix = {
                harnessNode = NODE
                throw IllegalArgumentException("miss")
            },
        )
        harness.locate(mapScope())
        advanceUntilIdle()

        assertEquals(NODE, harness.state.viewportRegion?.center)
        assertTrue(harness.state.isCenteredOnUser)
    }

    @Test
    fun aMissedFixWithNoRadioPositionDoesNotFrame() = runTest {
        val harness = LocateHarness(fix = { throw IllegalArgumentException("miss") })
        harness.locate(mapScope())
        advanceUntilIdle()

        assertNull(harness.state.viewportRegion)
        assertTrue(!harness.state.isCenteredOnUser)
    }

    @Test
    fun aCancelledLocatePropagatesWithoutFraming() = runTest {
        val stopped = CancellationException("superseded")
        val harness = LocateHarness(
            fix = {
                harnessNode = NODE
                throw stopped
            },
        )
        val scope = mapScope()
        harness.locate(scope)
        val child = scope.coroutineContext[Job]!!.children.single()
        child.invokeOnCompletion { harness.cause = it }
        advanceUntilIdle()

        assertSame(stopped, harness.cause)
        assertNull(harness.state.viewportRegion)
        assertTrue(!harness.state.isCenteredOnUser)
    }

    @Test
    fun aDisconnectedAddReportsNotConnected() = runTest {
        withAddHarness(connected = false) { harness ->
            harness.add(mapScope())
            advanceUntilIdle()

            assertEquals(AddContactError.NotConnected, harness.state.addError)
            assertNull(harness.state.addingDiscoveredId)
            assertEquals(0, harness.updateContactCount())
        }
    }

    @Test
    fun anInFlightAddReturnsBeforeTheWrite() = runTest {
        withAddHarness(connected = false) { harness ->
            harness.state.addingDiscoveredId = harness.node.id
            harness.add(mapScope())
            advanceUntilIdle()

            assertEquals(harness.node.id, harness.state.addingDiscoveredId)
            assertNull(harness.state.addError)
            assertEquals(0, harness.updateContactCount())
        }
    }

    @Test
    fun anAddWritesTheNodeAndClearsTheSelection() = runTest {
        withAddHarness { harness ->
            harness.state.selection = MapSelection.DiscoveredCallout(harness.node)
            harness.add(mapScope())
            awaitMapCondition { harness.state.addingDiscoveredId == null }

            assertEquals(1, harness.updateContactCount())
            assertNull(harness.state.selection)
            assertNull(harness.state.addingDiscoveredId)
            assertNull(harness.state.addError)
            assertEquals(1, harness.state.contactReloadKey)
        }
    }

    @Test
    fun anAddExceptionReportsTheMappedText() = runTest {
        withAddHarness(
            linkConfigurator = {
                commandInterceptor = { cmd, _ ->
                    if (cmd == CMD_UPDATE_CONTACT) listOf(byteArrayOf(TestMeshLink.RESP_ERR, 0x04)) else null
                }
            },
        ) { harness ->
            harness.state.selection = MapSelection.DiscoveredCallout(harness.node)
            harness.add(mapScope())
            awaitMapCondition { harness.state.addingDiscoveredId == null }

            assertIs<AddContactError.ServiceMessage>(harness.state.addError)
            assertEquals(MapSelection.DiscoveredCallout(harness.node), harness.state.selection)
            assertNull(harness.state.addingDiscoveredId)
            assertEquals(0, harness.state.contactReloadKey)
        }
    }

    @Test
    fun aCancelledAddPropagatesWithoutAFailure() = runTest {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        try {
            withAddHarness(
                linkConfigurator = {
                    commandInterceptor = { cmd, _ ->
                        if (cmd == CMD_UPDATE_CONTACT) {
                            started.complete(Unit)
                            gate.await()
                            listOf(byteArrayOf(TestMeshLink.RESP_OK))
                        } else {
                            null
                        }
                    }
                },
            ) { harness ->
                val scope = mapScope()
                harness.add(scope)
                val child = scope.coroutineContext[Job]!!.children.single()
                awaitMapCondition { started.isCompleted }
                child.cancel(CancellationException("superseded"))
                child.join()

                assertTrue(child.isCancelled)
                assertNull(harness.state.addError)
                assertNull(harness.state.addingDiscoveredId)
                assertEquals(0, harness.state.contactReloadKey)
            }
        } finally {
            gate.complete(Unit)
        }
    }
}

private val PHONE = LatLng(latitude = 1.0, longitude = 2.0)

private val NODE = LatLng(latitude = 3.0, longitude = 4.0)

private val FIX = LatLng(latitude = 5.0, longitude = 6.0)

private var harnessNode: LatLng? = null

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.mapScope(onError: (Throwable) -> Unit = {}): CoroutineScope = CoroutineScope(
    SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, error -> onError(error) },
)

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.awaitMapCondition(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (true) {
        runCurrent()
        if (condition()) return
        if (System.nanoTime() >= deadline) error("Timed out after ${timeoutMs}ms waiting for map action")
        Thread.sleep(2L)
    }
}

private class LocateHarness(phone: LatLng? = null, private val fix: () -> LatLng) {
    val state = MapScreenState()
    val preferences = InMemoryPreferencesStore()
    val service = FakeLocationService(locationResult = fix)
    var cause: Throwable? = null

    private val inputs = MapLocateInputs(
        service = service,
        userLocation = { phone },
        nodeLocation = { harnessNode },
    )

    fun locate(scope: CoroutineScope) {
        harnessNode = null
        state.locateOnUser(scope, preferences, inputs).invoke()
    }
}

private class AddHarness(val link: TestMeshLink, radioId: Uuid, service: ContactService, connected: Boolean) {
    val state = MapScreenState()
    val node = DiscoveredNodeRecord(
        id = Uuid.random(),
        radioID = radioId,
        publicKey = ByteArray(PUBLIC_KEY_SIZE) { KEY_BYTE.toByte() },
        name = "Relay",
        typeRawValue = ContactType.REPEATER.raw,
        lastHeardEpochSeconds = 0L,
    )

    private val inputs = MapDiscoveredAddInputs(
        contactService = { service },
        isRadioConnected = { connected },
        nowEpochSeconds = { 1_000L },
        maxContacts = { null },
        contactErrorText = { error -> error.message ?: "Localized error" },
    )

    fun add(scope: CoroutineScope) {
        state.addDiscovered(scope, inputs).invoke(node)
    }

    fun updateContactCount(): Int = link.sentFrames.count { it.firstOrNull()?.toInt() == CMD_UPDATE_CONTACT }
}

private suspend fun withAddHarness(
    connected: Boolean = true,
    linkConfigurator: TestMeshLink.() -> Unit = {},
    block: suspend (AddHarness) -> Unit,
) {
    val runtime = TestRustRuntime("map-screen-actions-")
    try {
        val radioKey = ByteArray(PUBLIC_KEY_SIZE) { 0x01 }
        val link = TestMeshLink(publicKey = radioKey).apply(linkConfigurator)
        val radioId = if (connected) {
            val deviceId = Uuid.random()
            val device = testDeviceDto(
                id = deviceId,
                radioID = MAP_TEST_RADIO,
                publicKey = radioKey,
                connectionMethods = listOf(ConnectionMethod.Bluetooth(deviceId, "TestRadio")),
            )
            runtime.seedBackup(devices = listOf(device))
            runtime.connectLink(link, transportId = deviceId, connectionMethod = device.connectionMethods.first())
        } else {
            MAP_TEST_RADIO
        }
        val service = ContactService(store = runtime.contactStore, now = { 1_000L }, engine = runtime.host)
        block(AddHarness(link, radioId, service, connected))
    } finally {
        runtime.close()
    }
}

private val MAP_TEST_RADIO: Uuid = Uuid.normalized("A0000000-0000-0000-0000-000000000099")
private const val CMD_UPDATE_CONTACT = 0x09
private const val PUBLIC_KEY_SIZE = 32
private const val KEY_BYTE = 0x11

class MapScreenLoadTest {
    @Test
    fun aLoadReturnsTheStoredContacts() = runTest {
        val runtime = TestRustRuntime("map-screen-load-")
        try {
            val contact = testContactDto(
                id = Uuid.random(),
                radioID = MAP_TEST_RADIO,
                publicKey = ByteArray(PUBLIC_KEY_SIZE) { 0x22 },
            )
            val device = testDeviceDto(
                radioID = MAP_TEST_RADIO,
                publicKey = ByteArray(PUBLIC_KEY_SIZE) { 0x01 },
            )
            runtime.seedBackup(
                devices = listOf(device),
                contacts = listOf(contact),
            )
            val service = ContactService(store = runtime.contactStore, now = { 0L }, engine = runtime.host)

            val result = loadContacts(service, MAP_TEST_RADIO)

            assertEquals(listOf(contact.id), result.getOrThrow().map { it.id })
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aStoreExceptionBecomesAFailedResult() = runTest {
        val runtime = TestRustRuntime("map-screen-load-fail-")
        try {
            val failure = IllegalArgumentException("bad load")
            val service = ContactService(
                store = FetchThrows(runtime.contactStore) { throw failure },
                now = { 0L },
                engine = runtime.host,
            )

            val result = loadContacts(service, MAP_TEST_RADIO)

            assertSame(failure, result.exceptionOrNull())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun aCancelledLoadPropagates() = runTest {
        val runtime = TestRustRuntime("map-screen-load-cancel-")
        try {
            val cancelled = CancellationException("superseded")
            val service = ContactService(
                store = FetchThrows(runtime.contactStore) { throw cancelled },
                now = { 0L },
                engine = runtime.host,
            )

            val thrown = assertFailsWith<CancellationException> {
                loadContacts(service, MAP_TEST_RADIO)
            }

            assertSame(cancelled, thrown)
        } finally {
            runtime.close()
        }
    }
}

private class FetchThrows(backing: ContactStore, private val fail: () -> Nothing) : ContactStore by backing {
    override suspend fun fetchContacts(radioID: Uuid): List<ContactDto> {
        fail()
    }
}

class MapScreenViewModelPersistenceTest {
    @Test
    fun scalarStateAndPendingSelectionSurviveSavedStateHandleRecreation() {
        val handle = SavedStateHandle()
        val contact = testContactDto(
            id = Uuid.random(),
            radioID = MAP_TEST_RADIO,
            publicKey = ByteArray(PUBLIC_KEY_SIZE) { 0x33 },
        )
        val region = MapCameraRegion(
            center = LatLng(latitude = TEST_LAT, longitude = TEST_LON),
            spanLatDeg = TEST_SPAN,
            spanLonDeg = TEST_SPAN,
        )
        val initial = MapScreenViewModel(savedStateHandle = handle, preferences = InMemoryPreferencesStore())
        initial.state.showAdvancedFilters = true
        initial.state.mapStyle = MapStyleSelection.TOPO
        initial.state.viewportRegion = region
        initial.state.selection = MapSelection.ContactDetail(contact)
        initial.persistScalarState()

        val restored = MapScreenViewModel(savedStateHandle = handle, preferences = InMemoryPreferencesStore())
        assertTrue(restored.state.showAdvancedFilters)
        assertEquals(MapStyleSelection.TOPO, restored.state.mapStyle)
        assertTrue(restored.state.hasRestoredStyle)
        assertEquals(region, restored.state.initialCamera)
        assertEquals(region, restored.state.viewportRegion)
        assertEquals(contact.id.value to true, restored.state.pendingRestoredContactSelection)

        restored.persistScalarState()
        val recreatedAgain = MapScreenViewModel(savedStateHandle = handle, preferences = InMemoryPreferencesStore())
        assertEquals(contact.id.value to true, recreatedAgain.state.pendingRestoredContactSelection)

        recreatedAgain.state.pendingRestoredContactSelection = null
        recreatedAgain.state.selection = null
        recreatedAgain.persistScalarState()
        val cleared = MapScreenViewModel(savedStateHandle = handle, preferences = InMemoryPreferencesStore())
        assertNull(cleared.state.pendingRestoredContactSelection)
        assertEquals(MapStyleSelection.TOPO, cleared.state.mapStyle)
    }

    @Test
    fun gridTogglePersistsViaMapDisplayPreferencesStore() = runTest {
        val prefs = InMemoryPreferencesStore()
        val store = MapDisplayPreferencesStore(prefs, backgroundScope)
        assertFalse(store.mapShowGrid.value)

        toggleMapDisplay(store, MapDisplayToggle.GRID, enabled = true)
        advanceUntilIdle()
        assertTrue(store.mapShowGrid.value)

        toggleMapDisplay(store, MapDisplayToggle.GRID, enabled = false)
        advanceUntilIdle()
        assertFalse(store.mapShowGrid.value)
    }

    @Test
    fun centerAllAndInitialFrameExcludeOutliersAndShowAllRevealsFullRegion() = runTest {
        val prefs = InMemoryPreferencesStore()
        val state = MapScreenState()
        val sf = LatLng(37.7749, -122.4194)
        val oakland = LatLng(37.8044, -122.2712)
        val antarctica = LatLng(-75.0, 0.0)
        val points = listOf(
            MapPoint("sf", sf, PinStyle.CONTACT_CHAT, "SF", isClusterable = true),
            MapPoint("oak", oakland, PinStyle.CONTACT_CHAT, "Oakland", isClusterable = true),
            MapPoint("troll", antarctica, PinStyle.CONTACT_CHAT, "Troll", isClusterable = true),
        )

        state.frameContactsWhenNothingSaved(points, emptyList(), radioLocation = sf)
        val notice = assertIs<MapOutlierNotice>(state.uiState.value.outlierNotice)
        assertEquals(1, notice.excludedCount)
        assertTrue(requireNotNull(state.viewportRegion).spanLatDeg < 5.0)

        state.showAllFromOutlierNotice(notice.fullRegion, this, prefs)
        assertNull(state.uiState.value.outlierNotice)
        assertTrue(requireNotNull(state.viewportRegion).spanLatDeg > 100.0)

        state.centerAll(points, emptyList(), this, prefs, radioLocation = sf)
        assertEquals(1, state.uiState.value.outlierNotice?.excludedCount)
        assertTrue(requireNotNull(state.viewportRegion).spanLatDeg < 5.0)
    }
}

private const val TEST_LAT = 47.6062
private const val TEST_LON = -122.3321
private const val TEST_SPAN = 0.25
