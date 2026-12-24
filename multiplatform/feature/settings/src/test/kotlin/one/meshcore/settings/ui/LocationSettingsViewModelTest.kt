package one.meshcore.settings.ui

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.connection.RadioConnectionState
import one.meshcore.map.LatLng
import one.meshcore.settings.AdvertLocationPolicy
import one.meshcore.settings.DeviceGpsState
import one.meshcore.settings.DeviceSettingsSnapshots
import one.meshcore.settings.GpsSource
import one.meshcore.settings.LocationSettingsSnapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LocationSettingsViewModelTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun aShareWriteStoresTheStoredCoordinatePolicy() = runTest {
        val harness = LocationHarness(LocationScript())
        val vm = harness.viewModel(locationScope())
        vm.writeAdvertPolicy(share = true, onFailure = { harness.failures += 1 })
        advanceUntilIdle()

        assertEquals(listOf(AdvertLocationPolicy.PREFS), harness.policies)
        assertEquals(AdvertLocationPolicy.PREFS.rawValue, vm.uiState.value.snapshot?.advertLocationPolicyRaw)
        assertNull(vm.uiState.value.error)
        assertNull(vm.uiState.value.retryPrompt)
        assertFalse(vm.uiState.value.isSaving)
        assertEquals(0, harness.failures)
    }

    @Test
    fun anUnchangedPolicySkipsTheWrite() = runTest {
        val harness = LocationHarness(LocationScript(policy = AdvertLocationPolicy.PREFS))
        val vm = harness.viewModel(locationScope())
        vm.writeAdvertPolicy(share = true, onFailure = { harness.failures += 1 })
        advanceUntilIdle()

        assertTrue(harness.policies.isEmpty())
        assertEquals(0, harness.failures)
        assertNull(vm.uiState.value.error)
        assertFalse(vm.uiState.value.isSaving)
    }

    @Test
    fun aMissingSnapshotSkipsThePolicyWrite() = runTest {
        val harness = LocationHarness(LocationScript(snapshot = null))
        val vm = harness.viewModel(locationScope())
        vm.writeAdvertPolicy(share = true, onFailure = { harness.failures += 1 })
        advanceUntilIdle()

        assertTrue(harness.policies.isEmpty())
        assertEquals(0, harness.failures)
    }

    @Test
    fun aPolicyExceptionReportsError() = runTest {
        val harness =
            LocationHarness(LocationScript(policyWrite = { _ -> throw IllegalArgumentException("bad policy") }))
        val vm = harness.viewModel(locationScope())
        vm.writeAdvertPolicy(share = true, onFailure = { harness.failures += 1 })
        advanceUntilIdle()

        assertEquals(1, harness.failures)
        assertTrue(harness.policies.isEmpty())
        assertEquals(AdvertLocationPolicy.NONE.rawValue, vm.uiState.value.snapshot?.advertLocationPolicyRaw)
        assertEquals("bad policy", vm.uiState.value.error?.message)
        assertNull(vm.uiState.value.retryPrompt)
        assertFalse(vm.uiState.value.isSaving)
    }

    @Test
    fun aRetryablePolicyFailureShowsRetryPrompt() = runTest {
        val harness =
            LocationHarness(LocationScript(policyWrite = { _ -> throw IllegalStateException("No radio connected") }))
        val vm = harness.viewModel(locationScope())
        vm.writeAdvertPolicy(share = true, onFailure = { harness.failures += 1 })
        advanceUntilIdle()

        assertEquals(1, harness.failures)
        val prompt = assertNotNull(vm.uiState.value.retryPrompt)
        assertEquals("No radio connected", prompt.error.message)
        assertNull(vm.uiState.value.error)
        assertEquals(AdvertLocationPolicy.NONE.rawValue, vm.uiState.value.snapshot?.advertLocationPolicyRaw)
        assertFalse(vm.uiState.value.isSaving)
    }

    @Test
    fun aCancelledPolicyWritePropagatesWithoutAFailure() = runTest {
        val cancelled = CancellationException("superseded")
        val harness = LocationHarness(LocationScript(policyWrite = { _ -> throw cancelled }))
        locationScope()
        val vm = harness.viewModel(Unit)
        vm.writeAdvertPolicy(share = true, onFailure = { harness.failures += 1 })
        val children = vm.viewModelScope.coroutineContext[Job]!!.children.toList()
        children.last().invokeOnCompletion { harness.cause = it }
        advanceUntilIdle()

        assertSame(cancelled, harness.cause)
        assertEquals(0, harness.failures)
        assertNull(vm.uiState.value.error)
        assertNull(vm.uiState.value.retryPrompt)
        assertEquals(AdvertLocationPolicy.NONE.rawValue, vm.uiState.value.snapshot?.advertLocationPolicyRaw)
        assertFalse(vm.uiState.value.isSaving)
    }

    @Test
    fun aGpsWriteEnablesTheRadioAndClearsTheSpinner() = runTest {
        val harness = LocationHarness(LocationScript(gps = RADIO_GPS_OFF))
        val vm = harness.viewModel(locationScope())
        vm.writeDeviceGps(enabled = true, onSuccess = { harness.successes += 1 })
        advanceUntilIdle()

        assertEquals(listOf(true), harness.gpsWrites)
        assertTrue(vm.uiState.value.deviceGps.isEnabled)
        assertEquals(1, harness.successes)
        assertNull(vm.uiState.value.error)
        assertNull(vm.uiState.value.retryPrompt)
        assertFalse(vm.uiState.value.isSaving)
    }

    @Test
    fun aMissingGpsWriterReturnsBeforeWriting() = runTest {
        val harness = LocationHarness(LocationScript(gpsWrite = null))
        val vm = harness.viewModel(locationScope())
        vm.writeDeviceGps(enabled = true, onSuccess = { harness.successes += 1 })
        advanceUntilIdle()

        assertEquals(0, harness.successes)
        assertFalse(vm.uiState.value.isSaving)
        assertFalse(vm.uiState.value.deviceGps.isEnabled)
    }

    @Test
    fun aGpsExceptionRollsBackAndReportsError() = runTest {
        val harness = LocationHarness(
            LocationScript(
                gps = RADIO_GPS_OFF,
                gpsWrite = { _ -> throw IllegalArgumentException("bad gps") },
            ),
        )
        val vm = harness.viewModel(locationScope())
        vm.writeDeviceGps(
            enabled = true,
            onSuccess = { harness.successes += 1 },
            onFailure = { harness.failures += 1 },
        )
        advanceUntilIdle()

        assertEquals(1, harness.failures)
        assertEquals(0, harness.successes)
        assertEquals(RADIO_GPS_OFF, vm.uiState.value.deviceGps)
        assertEquals("bad gps", vm.uiState.value.error?.message)
        assertNull(vm.uiState.value.retryPrompt)
        assertFalse(vm.uiState.value.isSaving)
    }

    @Test
    fun aRetryableGpsFailureShowsRetryPrompt() = runTest {
        val harness = LocationHarness(
            LocationScript(
                gps = RADIO_GPS_OFF,
                gpsWrite = { _ -> throw IllegalStateException("No radio connected") },
            ),
        )
        val vm = harness.viewModel(locationScope())
        vm.writeDeviceGps(
            enabled = true,
            onFailure = { harness.failures += 1 },
        )
        advanceUntilIdle()

        assertEquals(1, harness.failures)
        val prompt = assertNotNull(vm.uiState.value.retryPrompt)
        assertEquals("No radio connected", prompt.error.message)
        assertNull(vm.uiState.value.error)
        assertFalse(vm.uiState.value.deviceGps.isEnabled)
        assertFalse(vm.uiState.value.isSaving)
    }

    @Test
    fun aCancelledGpsWritePropagatesWithoutAFailure() = runTest {
        val cancelled = CancellationException("superseded")
        val harness = LocationHarness(
            LocationScript(gps = RADIO_GPS_OFF, gpsWrite = { _ -> throw cancelled }),
        )
        locationScope()
        val vm = harness.viewModel(Unit)
        vm.writeDeviceGps(enabled = true, onFailure = { harness.failures += 1 })
        val children = vm.viewModelScope.coroutineContext[Job]!!.children.toList()
        children.last().invokeOnCompletion { harness.cause = it }
        advanceUntilIdle()

        assertSame(cancelled, harness.cause)
        assertEquals(0, harness.failures)
        assertEquals(RADIO_GPS_OFF, vm.uiState.value.deviceGps)
        assertNull(vm.uiState.value.error)
        assertNull(vm.uiState.value.retryPrompt)
        assertFalse(vm.uiState.value.isSaving)
    }

    @Test
    fun aPickedCoordinateDisablesTheRadioGps() = runTest {
        val harness = LocationHarness(LocationScript(gps = RADIO_GPS_ON))
        val vm = harness.viewModel(locationScope())
        vm.persistManualCoordinate(PICKED)
        advanceUntilIdle()

        assertEquals(listOf(PICKED), harness.picks)
        assertEquals(PICKED.latitude, vm.uiState.value.snapshot?.latitude)
        assertEquals(PICKED.longitude, vm.uiState.value.snapshot?.longitude)
        assertFalse(vm.uiState.value.deviceGps.isEnabled)
        assertTrue(vm.uiState.value.deviceGps.isSupported)
        assertTrue(harness.policies.isEmpty())
    }

    @Test
    fun aFailedCoordinateRollsBack() = runTest {
        val failed = IllegalArgumentException("bad fix")
        val harness = LocationHarness(LocationScript(pick = { _ -> throw failed }))
        val vm = harness.viewModel(locationScope())

        val error = assertFailsWith<IllegalArgumentException> {
            vm.persistManualCoordinate(PICKED)
        }

        assertSame(failed, error)
        assertEquals(START, vm.uiState.value.snapshot)
    }

    @Test
    fun aCancelledCoordinateRollsBackAndPropagates() = runTest {
        val cancelled = CancellationException("superseded")
        val harness = LocationHarness(LocationScript(pick = { _ -> throw cancelled }))
        val vm = harness.viewModel(locationScope())

        val error = assertFailsWith<CancellationException> {
            vm.persistManualCoordinate(PICKED)
        }

        assertSame(cancelled, error)
        assertEquals(START, vm.uiState.value.snapshot)
    }

    @Test
    fun aLiveFixPolicyBecomesTheStoredCoordinate() = runTest {
        val harness = LocationHarness(LocationScript(policy = AdvertLocationPolicy.SHARE, gps = RADIO_GPS_ON))
        val vm = harness.viewModel(locationScope())
        vm.persistManualCoordinate(PICKED)
        advanceUntilIdle()

        assertEquals(listOf(AdvertLocationPolicy.PREFS), harness.policies)
        assertEquals(AdvertLocationPolicy.PREFS.rawValue, vm.uiState.value.snapshot?.advertLocationPolicyRaw)
        assertEquals(PICKED.latitude, vm.uiState.value.snapshot?.latitude)
        assertFalse(vm.uiState.value.deviceGps.isEnabled)
    }

    @Test
    fun aFailedPolicyDemotionRollsTheCoordinateBack() = runTest {
        val failed = IllegalArgumentException("bad policy")
        val harness = LocationHarness(
            LocationScript(
                policy = AdvertLocationPolicy.SHARE,
                gps = RADIO_GPS_ON,
                policyWrite = { _ -> throw failed },
            ),
        )
        val vm = harness.viewModel(locationScope())

        val error = assertFailsWith<IllegalArgumentException> {
            vm.persistManualCoordinate(PICKED)
        }

        assertSame(failed, error)
        assertEquals(START_SHARE, vm.uiState.value.snapshot)
        assertFalse(vm.uiState.value.deviceGps.isEnabled)
        assertTrue(harness.policies.isEmpty())
    }

    @Test
    fun aDeviceFedAutoUpdateTurnsOffAfterAManualCoordinate() = runTest {
        val harness = LocationHarness(
            LocationScript(
                auto = true,
                source = GpsSource.DEVICE,
                gps = RADIO_GPS_ON,
            ),
        )
        val vm = harness.viewModel(locationScope())
        vm.persistManualCoordinate(PICKED)
        advanceUntilIdle()

        assertFalse(vm.uiState.value.autoUpdateLocation)
        assertFalse(vm.uiState.value.deviceGps.isEnabled)
        assertTrue(harness.policies.isEmpty())
        assertEquals(PICKED.latitude, vm.uiState.value.snapshot?.latitude)
    }

    @Test
    fun gpsPollingStopsOnDisconnectNonRetryableErrorAndBoundedRetryableFailures() = runTest {
        locationScope()
        val conn = MutableStateFlow<RadioConnectionState>(RadioConnectionState.Disconnected.Idle)
        var polls = 0
        val disconnectedVm = LocationSettingsViewModel(
            connectionState = conn,
            deviceSnapshots = MutableStateFlow(DeviceSettingsSnapshots(location = START)),
            refreshDeviceSettings = { polls += 1 },
            initialAutoUpdateLocation = true,
            initialGpsSource = GpsSource.DEVICE,
            initialDeviceGps = RADIO_GPS_ON,
        )
        disconnectedVm.pollDeviceGpsWhileNeeded()
        assertEquals(0, polls)

        conn.value = RadioConnectionState.Ready("")
        val terminalVm = LocationSettingsViewModel(
            connectionState = conn,
            deviceSnapshots = MutableStateFlow(DeviceSettingsSnapshots(location = START)),
            refreshDeviceSettings = {
                polls += 1
                throw IllegalArgumentException("unsupported")
            },
            initialAutoUpdateLocation = true,
            initialGpsSource = GpsSource.DEVICE,
            initialDeviceGps = RADIO_GPS_ON,
        )
        val terminalJob = launch { terminalVm.pollDeviceGpsWhileNeeded() }
        advanceTimeBy(3_100L)
        advanceUntilIdle()
        assertTrue(terminalJob.isCompleted)
        assertEquals(1, polls)

        polls = 0
        val retryableVm = LocationSettingsViewModel(
            connectionState = conn,
            deviceSnapshots = MutableStateFlow(DeviceSettingsSnapshots(location = START)),
            refreshDeviceSettings = {
                polls += 1
                throw IllegalStateException("No radio connected")
            },
            initialAutoUpdateLocation = true,
            initialGpsSource = GpsSource.DEVICE,
            initialDeviceGps = RADIO_GPS_ON,
        )
        val retryJob = launch { retryableVm.pollDeviceGpsWhileNeeded() }
        advanceTimeBy(15_000L)
        advanceUntilIdle()
        assertTrue(retryJob.isCompleted)
        assertEquals(3, polls)
    }

    @Test
    fun radioWritesAreSerializedByWriteMutex() = runTest {
        locationScope()
        val events = mutableListOf<String>()
        val firstGate = CompletableDeferred<Unit>()
        val vm = LocationSettingsViewModel(
            deviceSnapshots = MutableStateFlow(DeviceSettingsSnapshots(location = START)),
            setAdvertLocationPolicy = { _ ->
                events += "policy-start"
                firstGate.await()
                events += "policy-end"
            },
            setDeviceGpsEnabled = { _ ->
                events += "gps-start"
                events += "gps-end"
            },
            initialDeviceGps = RADIO_GPS_OFF,
        )
        vm.writeAdvertPolicy(share = true)
        runCurrent()
        assertEquals(listOf("policy-start"), events)

        vm.writeDeviceGps(enabled = true)
        runCurrent()
        assertEquals(listOf("policy-start"), events)

        firstGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("policy-start", "policy-end", "gps-start", "gps-end"), events)
    }
}

private val START = LocationSettingsSnapshot(
    latitude = 1.0,
    longitude = 2.0,
    advertLocationPolicyRaw = AdvertLocationPolicy.NONE.rawValue,
)

private val START_SHARE = START.copy(advertLocationPolicyRaw = AdvertLocationPolicy.SHARE.rawValue)

private val PICKED = LatLng(latitude = 10.0, longitude = 20.0)

private val RADIO_GPS_OFF = DeviceGpsState(isSupported = true, isEnabled = false)

private val RADIO_GPS_ON = DeviceGpsState(isSupported = true, isEnabled = true)

private fun TestScope.locationScope() {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
}

private data class LocationScript(
    val snapshot: LocationSettingsSnapshot? = START,
    val policyWrite: suspend (AdvertLocationPolicy) -> Unit = { _ -> },
    val gpsWrite: (suspend (Boolean) -> Unit)? = { _ -> },
    val pick: suspend (LatLng) -> Unit = { _ -> },
    val auto: Boolean = false,
    val source: GpsSource = GpsSource.PHONE,
    val gps: DeviceGpsState = DeviceGpsState.unsupported,
    val policy: AdvertLocationPolicy = AdvertLocationPolicy.NONE,
)

private class LocationHarness(private val script: LocationScript = LocationScript()) {
    private val initialSnapshot = script.snapshot?.copy(advertLocationPolicyRaw = script.policy.rawValue)
    val policies = mutableListOf<AdvertLocationPolicy>()
    val gpsWrites = mutableListOf<Boolean>()
    val picks = mutableListOf<LatLng>()
    var failures = 0
    var successes = 0
    var cause: Throwable? = null

    fun viewModel(@Suppress("UNUSED_PARAMETER") scope: Unit): LocationSettingsViewModel = LocationSettingsViewModel(
        deviceSnapshots = MutableStateFlow(DeviceSettingsSnapshots(location = initialSnapshot)),
        setAdvertLocationPolicy = { value ->
            script.policyWrite(value)
            policies += value
        },
        setDeviceCoordinates = { lat, lng ->
            val latLng = LatLng(lat, lng)
            script.pick(latLng)
            picks += latLng
        },
        setDeviceGpsEnabled = script.gpsWrite?.let { write ->
            { enabled ->
                write(enabled)
                gpsWrites += enabled
            }
        },
        initialAutoUpdateLocation = script.auto,
        initialGpsSource = script.source,
        initialDeviceGps = script.gps,
    )
}
