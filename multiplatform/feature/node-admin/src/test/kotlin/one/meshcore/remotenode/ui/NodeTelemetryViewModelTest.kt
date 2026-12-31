package one.meshcore.remotenode.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.battery.BatteryOcv
import one.meshcore.battery.OCVPreset
import one.meshcore.battery.OcvCurveError
import one.meshcore.contact.ContactLocalFieldsPatch
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.remotenode.LPPDataPoint
import one.meshcore.remotenode.LPPSensorType
import one.meshcore.remotenode.LPPValue
import one.meshcore.remotenode.MeshError
import one.meshcore.remotenode.voltageOcvPercent
import one.meshcore.remotenode.voltagePoint
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NodeTelemetryViewModelTest {
    private val publicKey = ByteArray(32) { it.toByte() }
    private val prefix = publicKey.copyOf(6)

    @Test
    fun successDecodesPoints() = runTest {
        val vm = viewModel(request = { voltageResponse() })
        advanceUntilIdle()
        val state = vm.state.value
        assertTrue(state.loaded)
        assertFalse(state.isLoading)
        assertEquals(1, state.dataPoints.size)
        assertEquals(null, state.currentLocationFix)
        val volts = (state.dataPoints[0].value as one.meshcore.remotenode.LPPValue.FloatValue).value
        assertEquals(3.99, volts, absoluteTolerance = 0.001)
    }

    @Test
    fun collapsingLoadedTelemetryDoesNotRequestAgain() = runTest {
        var calls = 0
        val vm = viewModel(
            request = {
                calls += 1
                voltageResponse()
            },
        )
        advanceUntilIdle()
        assertEquals(1, calls)
        assertTrue(vm.state.value.loaded)
        assertTrue(vm.state.value.expanded)

        vm.setExpanded(false)
        advanceUntilIdle()
        vm.setExpanded(true)
        advanceUntilIdle()

        assertEquals(1, calls)
        assertTrue(vm.state.value.expanded)
        assertTrue(vm.state.value.loaded)
        assertFalse(vm.state.value.isLoading)
    }

    @Test
    fun reloadReadsTheCurrentRequestProvider() = runTest {
        var firstCalls = 0
        var secondCalls = 0
        var request: suspend (ByteArray) -> TelemetryResponse = {
            firstCalls += 1
            voltageResponse()
        }
        val vm = NodeTelemetryViewModel(
            scope = this,
            publicKey = publicKey,
            dependencies = NodeTelemetryViewModel.Dependencies(
                requestTelemetry = { request },
                expectedPrefix = prefix,
            ),
        )
        vm.setExpanded(true)
        advanceUntilIdle()

        request = {
            secondCalls += 1
            voltageResponse()
        }
        vm.requestTelemetry()
        advanceUntilIdle()

        assertEquals(1, firstCalls)
        assertEquals(1, secondCalls)
        assertTrue(vm.state.value.loaded)
    }

    @Test
    fun closeCancelsTheOwnedRequest() = runTest {
        var cancelled = false
        var requests = 0
        val vm = viewModel(
            request = {
                requests += 1
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            },
        )
        runCurrent()

        vm.close()
        vm.requestTelemetry()
        vm.setExpanded(false)
        advanceUntilIdle()

        assertEquals(1, requests)
        assertTrue(cancelled)
        assertTrue(vm.state.value.expanded)
        assertFalse(vm.state.value.isLoading)
        assertNull(vm.state.value.sectionError)
    }

    @Test
    fun aReissuedRequestKeepsItsSpinnerWhenTheOlderRequestUnwinds() = runTest {
        val vm = viewModel(request = { awaitCancellation() })
        runCurrent()

        vm.requestTelemetry()
        runCurrent()

        assertTrue(vm.state.value.isLoading)
        vm.close()
    }

    @Test
    fun aFailedRequestMapsTheSectionErrorAndClearsLoading() = runTest {
        val vm = viewModel(request = { error("link down") })
        advanceUntilIdle()
        assertFalse(vm.state.value.isLoading)
        assertFalse(vm.state.value.loaded)
        assertEquals(NodeSectionError.Message("link down"), vm.state.value.sectionError)
    }

    @Test
    fun aCancelledRequestClearsLoadingWithoutASectionError() = runTest {
        val cancelled = CancellationException("superseded")
        val vm = viewModel(request = { throw cancelled })
        val child = coroutineContext.job.children.single()
        var cause: Throwable? = null
        child.invokeOnCompletion { cause = it }
        advanceUntilIdle()
        assertSame(cancelled, cause)
        assertFalse(vm.state.value.isLoading)
        assertFalse(vm.state.value.loaded)
        assertNull(vm.state.value.sectionError)
    }

    @Test
    fun timeoutMapsToSectionError() = runTest {
        val vm = viewModel(request = { throw MeshError.Timeout })
        advanceUntilIdle()
        val state = vm.state.value
        assertFalse(state.loaded)
        assertEquals(NodeSectionError.Timeout, state.sectionError)
    }

    @Test
    fun locationOnlyReadingExtractsLocationFix() = runTest {
        val vm = viewModel(request = { gpsOnlyResponse() })
        advanceUntilIdle()

        assertTrue(vm.state.value.loaded)
        val fix = vm.state.value.currentLocationFix
        assertEquals(GPS_LATITUDE, fix?.latitude)
        assertEquals(GPS_LONGITUDE, fix?.longitude)
    }

    @Test
    fun liveVoltageCaptionUsesTheContactOcvCurve() = runTest {
        val curve = OCVPreset.LILY_GO_T_BEAM_1W.ocvArray
        val vm = viewModel(request = { voltageResponse() }, ocvValues = curve)
        advanceUntilIdle()
        val point = vm.state.value.dataPoints.single()
        assertEquals(curve, vm.state.value.ocvValues)
        assertEquals(
            BatteryOcv.percentage((VOLTAGE_VOLTS * MILLIVOLTS_PER_VOLT).toInt(), curve),
            voltageOcvPercent(point, vm.state.value.ocvValues),
        )
        assertTrue(
            voltageOcvPercent(point, curve) != voltageOcvPercent(point, OCVPreset.LI_ION.ocvArray),
            "the contact curve must change the caption vs the Li-ion default",
        )
    }

    @Test
    fun prefixMismatchIgnored() = runTest {
        val vm = viewModel(
            request = {
                TelemetryResponse(
                    publicKeyPrefix = ByteArray(6) { 0xFF.toByte() }.toImmutableBytes(),
                    tag = null,
                    rawData = ByteArray(0).toImmutableBytes(),
                    points = listOf(voltagePoint()),
                )
            },
        )
        advanceUntilIdle()
        assertFalse(vm.state.value.loaded)
        assertTrue(vm.state.value.dataPoints.isEmpty())
    }

    @Test
    fun ocvCurveControllerEmitsTypedOcvCurveErrorsForValidationLoadAndSave() = runTest {
        val runtime = TestRustRuntime(prefix = "mc1-telemetry-ocv-")
        try {
            val radioId = Uuid.normalized("E0000000-0000-0000-0000-000000000001")
            val contactId = Uuid.normalized("E1000000-0000-0000-0000-000000000001")
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x01 })),
                contacts = listOf(
                    testContactDto(
                        id = contactId,
                        radioID = radioId,
                        publicKey = publicKey,
                        name = "Node",
                        typeRawValue = ContactType.REPEATER.raw,
                    ).copy(ocvPreset = OCVPreset.LI_ION.rawValue),
                ),
            )
            var failLoad = true
            var failSave = false
            var connected = false
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? {
                    if (failLoad) error("load boom")
                    return runtime.contactStore.fetchContact(radioID, publicKey)
                }

                override suspend fun updateContactLocalFields(id: Uuid, patch: ContactLocalFieldsPatch): Boolean {
                    if (failSave) error("save boom")
                    return runtime.contactStore.updateContactLocalFields(id, patch)
                }
            }
            val contactService = ContactService(store = store, now = { 0L }, engine = runtime.host)
            val state = MutableStateFlow(NodeStatusState())
            val controller = OcvCurveController(
                scope = backgroundScope,
                access = OcvCurveAccess(
                    publicKey = publicKey,
                    contactService = { contactService },
                    radioId = { radioId },
                    isRadioConnected = { connected },
                ),
                state = state,
                copyOcv = { fields ->
                    copy(
                        ocvLoaded = fields.loaded,
                        ocvPreset = fields.preset,
                        ocvValues = fields.values,
                        ocvError = fields.error,
                        isSavingOcv = fields.saving,
                    )
                },
            )

            controller.commit(OCVPreset.LI_ION.ocvArray.toMutableList().also { it[5] = 50 })
            assertEquals(OcvCurveError.OutOfRange(50), state.value.ocvError)

            controller.commit(listOf(4190, 4050, 4100, 3890, 3800, 3720, 3630, 3530, 3420, 3300, 3100))
            assertEquals(OcvCurveError.NotDescending, state.value.ocvError)

            controller.load()
            runCurrent()
            assertEquals(OcvCurveError.LoadFailed, state.value.ocvError)

            controller.select(OCVPreset.LI_FE_PO4)
            assertEquals(OcvCurveError.SaveNoContact, state.value.ocvError)

            failLoad = false
            connected = true
            failSave = true
            controller.load()
            awaitRust { state.value.ocvLoaded && state.value.ocvError == null }

            controller.select(OCVPreset.LI_FE_PO4)
            awaitRust { !state.value.isSavingOcv && state.value.ocvError != null }
            assertEquals(OcvCurveError.SaveFailed, state.value.ocvError)
        } finally {
            runtime.close()
        }
    }

    private fun voltageResponse(): TelemetryResponse = TelemetryResponse(
        publicKeyPrefix = prefix.toImmutableBytes(),
        tag = null,
        rawData = ByteArray(0).toImmutableBytes(),
        points = listOf(voltagePoint()),
    )

    private fun gpsOnlyResponse(): TelemetryResponse = TelemetryResponse(
        publicKeyPrefix = prefix.toImmutableBytes(),
        tag = null,
        rawData = ByteArray(0).toImmutableBytes(),
        points = listOf(LPPDataPoint(1, LPPSensorType.GPS, LPPValue.Gps(GPS_LATITUDE, GPS_LONGITUDE, GPS_ALTITUDE))),
    )

    private fun TestScope.viewModel(
        request: suspend (ByteArray) -> TelemetryResponse,
        ocvValues: List<Int> = OCVPreset.LI_ION.ocvArray,
        scope: CoroutineScope = this,
    ): NodeTelemetryViewModel = NodeTelemetryViewModel(
        scope = scope,
        publicKey = publicKey,
        dependencies = NodeTelemetryViewModel.Dependencies(
            requestTelemetry = { request },
            expectedPrefix = prefix,
            ocvValues = ocvValues,
        ),
    ).also { it.setExpanded(true) }

    private companion object {
        const val GPS_LATITUDE = 10.0
        const val GPS_LONGITUDE = 20.0
        const val GPS_ALTITUDE = 100.0
        const val VOLTAGE_VOLTS = 3.99
        const val MILLIVOLTS_PER_VOLT = 1000.0
    }
}
