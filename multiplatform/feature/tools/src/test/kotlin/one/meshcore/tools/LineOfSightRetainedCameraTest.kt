package one.meshcore.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.map.ElevationService
import one.meshcore.map.GeoHttpResponse
import one.meshcore.map.LatLng
import one.meshcore.map.MapCameraRegion
import one.meshcore.rf.ElevationSample
import one.meshcore.rf.GeoCoordinate
import one.meshcore.testing.map.FakeGeoHttpClient
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LineOfSightAnalysisFaultTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun aCancelledPathFetchKeepsThePreviousVerdict() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val stopped = CancellationException("stopped")
        var cancelPath = false
        val vm = viewModel { url ->
            val latitudes = latitudesOf(url)
            if (cancelPath && latitudes.contains(',')) throw stopped
            seaLevelResponse(latitudes)
        }
        vm.placeEnds()
        advanceUntilIdle()
        vm.analyze()
        advanceUntilIdle()
        val profile = vm.elevationProfile
        assertTrue(profile.isNotEmpty())
        assertIs<LosAnalysisStatus.Result>(vm.analysisStatus)

        cancelPath = true
        vm.analyze()
        advanceUntilIdle()

        assertSame(stopped, vm.analysisJob?.completionCause())
        assertIs<LosAnalysisStatus.Result>(vm.analysisStatus)
        assertEquals(profile, vm.elevationProfile)
        assertTrue(vm.isAnalyzing)
    }

    @Test
    fun aCancelledOffPathFetchKeepsThePreviousVerdict() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val stopped = CancellationException("stopped")
        var cancelPath = false
        val vm = viewModel { url ->
            val latitudes = latitudesOf(url)
            if (cancelPath && latitudes.contains(',')) throw stopped
            seaLevelResponse(latitudes)
        }
        vm.placeEnds()
        advanceUntilIdle()
        vm.analyze()
        advanceUntilIdle()
        val profile = vm.elevationProfile
        assertIs<LosAnalysisStatus.Result>(vm.analysisStatus)

        vm.setRepeaterOffPath(LatLng(37.05, -122.05))
        advanceUntilIdle()
        cancelPath = true
        vm.analyzeWithRepeater()
        advanceUntilIdle()

        assertSame(stopped, vm.analysisJob?.completionCause())
        assertIs<LosAnalysisStatus.Result>(vm.analysisStatus)
        assertEquals(profile, vm.elevationProfile)
        assertTrue(vm.elevationProfileAr.isEmpty())
        assertTrue(vm.isAnalyzing)
    }

    @Test
    fun anOffPathTerrainFailureClearsTheCachedProfile() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        var failPath = false
        val vm = viewModel { url ->
            val latitudes = latitudesOf(url)
            if (failPath && latitudes.contains(',')) {
                GeoHttpResponse(500, "")
            } else {
                seaLevelResponse(latitudes)
            }
        }
        vm.placeEnds()
        advanceUntilIdle()
        vm.analyze()
        advanceUntilIdle()
        assertIs<LosAnalysisStatus.Result>(vm.analysisStatus)
        assertTrue(vm.elevationProfile.isNotEmpty())

        vm.setRepeaterOffPath(LatLng(37.05, -122.05))
        advanceUntilIdle()
        failPath = true
        vm.analyzeWithRepeater()
        advanceUntilIdle()

        val status = assertIs<LosAnalysisStatus.Error>(vm.analysisStatus)
        assertIs<LosAnalysisFailure.ApiError>(status.failure)
        assertTrue(vm.elevationProfile.isEmpty())
        assertTrue(vm.elevationProfileAr.isEmpty())
        assertTrue(vm.elevationProfileRb.isEmpty())
        assertTrue(vm.profileSamples.isEmpty())
        assertFalse(vm.isAnalyzing)
    }
}

private fun viewModel(responder: suspend (String) -> GeoHttpResponse): LineOfSightViewModel = LineOfSightViewModel(
    elevationService = ElevationService(FakeGeoHttpClient(responder)),
)

private fun LineOfSightViewModel.placeEnds() {
    setPointA(LatLng(37.0, -122.0))
    setPointB(LatLng(37.1, -122.1))
}

private fun latitudesOf(url: String): String = url.substringAfter("latitude=").substringBefore("&")

private fun seaLevelResponse(latitudes: String): GeoHttpResponse {
    val count = latitudes.split(',').size.coerceAtLeast(1)
    val elevations = List(count) { 0.0 }.joinToString(",")
    return GeoHttpResponse(200, """{"elevation":[$elevations]}""")
}

@OptIn(ExperimentalCoroutinesApi::class)
class LineOfSightRetainedCameraTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun idleStoresFullRegionWithoutIssuingCameraCommand() = runTest {
        val model = LineOfSightViewModel()
        model.acceptUserCameraRegion(region)
        assertEquals(region, model.cameraRegion)
        assertEquals(0, model.cameraTargetVersion)
        assertNull(model.cameraTarget)
    }

    @Test
    fun recreationReplaysRetainedUserRegion() = runTest {
        val model = LineOfSightViewModel()
        model.acceptUserCameraRegion(region)
        model.restoreCameraAfterMapRecreation()
        assertEquals(region, model.cameraTarget)
        assertEquals(1, model.cameraTargetVersion)
        model.consumeCameraTarget()
        assertEquals(region, model.cameraRegion)
        model.restoreCameraAfterMapRecreation()
        assertEquals(region, model.cameraTarget)
        assertEquals(2, model.cameraTargetVersion)
    }

    @Test
    fun programmaticFramingRetainsRegionAfterCommandConsumption() = runTest {
        val model = LineOfSightViewModel()
        model.frameOnUser(region.center)
        val framed = model.cameraTarget
        model.consumeCameraTarget()
        assertEquals(framed, model.cameraRegion)
        assertEquals(1, model.cameraTargetVersion)
        assertNull(model.cameraTarget)
    }

    @Test
    fun emptyInitialFitRemainsAvailableAndUserPanConsumesIt() = runTest {
        val model = LineOfSightViewModel()
        model.applyInitialRepeaterCameraFitIfNeeded()
        assertFalse(model.hasAppliedInitialCameraFit)
        model.acceptUserCameraRegion(region)
        model.applyInitialRepeaterCameraFitIfNeeded()
        assertEquals(region, model.cameraRegion)
        assertEquals(0, model.cameraTargetVersion)
        assertEquals(true, model.hasAppliedInitialCameraFit)
    }

    @Test
    fun explicitOfflineCommitEvenAtDefaultPreventsDeviceReseeding() = runTest {
        val model = LineOfSightViewModel()
        val default = model.frequencyMHz
        model.setFrequencyMHz(default)
        model.seedDeviceFrequency(868_000)
        assertEquals(default, model.frequencyMHz)
    }

    @Test
    fun staleConsumptionCannotClearNewFramingCommand() = runTest {
        val model = LineOfSightViewModel()
        model.frameOnUser(LatLng(1.0, 2.0))
        val oldVersion = model.cameraTargetVersion
        model.frameOnUser(region.center)
        model.consumeCameraTarget(oldVersion)
        assertEquals(region.center, model.cameraTarget?.center)
    }

    @Test
    fun firstDeviceSeedPublishesWithoutRepeaterLoad() = runTest {
        val model = LineOfSightViewModel()
        model.seedDeviceFrequency(868_000)
        assertEquals(868.0, model.frequencyMHz)
        assertEquals(868.0, model.uiState.value.frequencyMHz)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun firstDeviceSeedRecomputesRetainedCachedVerdict() = runTest {
        val model = LineOfSightViewModel()
        val a = LatLng(38.0, -121.0)
        val b = LatLng(38.01, -121.01)
        model.pointA = LosSelectedPoint(a, groundElevation = 0.0)
        model.pointB = LosSelectedPoint(b, groundElevation = 0.0)
        model.elevationProfile = listOf(
            ElevationSample(GeoCoordinate(a.latitude, a.longitude), 0.0, 0.0),
            ElevationSample(GeoCoordinate(38.005, -121.005), 0.0, 500.0),
            ElevationSample(GeoCoordinate(b.latitude, b.longitude), 0.0, 1000.0),
        )
        model.reanalyzeWithCachedProfileIfNeeded()
        runCurrent()
        val old = assertIs<LosAnalysisStatus.Result>(model.analysisStatus).value.freeSpacePathLoss
        model.seedDeviceFrequency(868_000)
        runCurrent()
        val fresh = assertIs<LosAnalysisStatus.Result>(model.analysisStatus).value.freeSpacePathLoss
        assertNotEquals(old, fresh)
        assertEquals(868.0, model.frequencyMHz)
    }

    private companion object {
        val region = MapCameraRegion(LatLng(38.0, -121.0), 0.3, 0.7)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LosNumericDraftTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun LosNumericDraft.keystroke(text: String, isAcceptable: (Double) -> Boolean = { true }) =
        typed(text, isAcceptable).let { it.synced(it.committed) }

    @Test
    fun typingAMultiDigitHeightCommitsTheNumberTyped() {
        var draft = LosNumericDraft.forValue(7.0)
        for (text in listOf("1", "10")) draft = draft.keystroke(text)
        assertEquals("10", draft.text)
        assertEquals(10.0, draft.committed)
    }

    @Test
    fun typingAFrequencyCommitsTheBandTyped() {
        var draft = LosNumericDraft.forValue(868.0)
        for (text in listOf("9", "91", "915")) draft = draft.keystroke(text) { it > 0 }
        assertEquals("915", draft.text)
        assertEquals(915.0, draft.committed)
    }

    @Test
    fun aCommittedLargeFrequencyCanBeReopenedForEditing() = runTest {
        val viewModel = LineOfSightViewModel()
        val typed = "99999999999999999999"
        val draft = LosNumericDraft.forValue(viewModel.frequencyMHz).typed(typed) { it > 0 }

        viewModel.setFrequencyMHz(draft.committed)

        assertEquals(typed, draft.synced(viewModel.frequencyMHz).text)
        assertEquals(1e20, viewModel.frequencyMHz)
        val reopened = LosNumericDraft.forValue(viewModel.frequencyMHz)
        assertEquals(viewModel.frequencyMHz, parseLosNumber(reopened.text))
    }

    @Test
    fun frequenciesAtAndBeyondTheIntegerBoundaryRoundTripThroughTheField() = runTest {
        val boundary = Long.MAX_VALUE.toDouble()
        val values = listOf(
            Double.fromBits(boundary.toBits() - 1),
            boundary,
            Double.fromBits(boundary.toBits() + 1),
            Double.MAX_VALUE,
        )
        val viewModel = LineOfSightViewModel()
        for (value in values) {
            viewModel.setFrequencyMHz(value)
            val reopened = LosNumericDraft.forValue(viewModel.frequencyMHz)
            val parsed = assertNotNull(parseLosNumber(reopened.text))
            assertEquals(value, parsed)
            assertEquals(value, reopened.typed(reopened.text) { it > 0 }.committed)
        }
    }

    @Test
    fun aPartlyTypedDecimalSurvivesAndKeepsTheLastCommit() {
        var draft = LosNumericDraft.forValue(7.0)
        for (text in listOf("1", "12", "12.")) draft = draft.keystroke(text)
        assertEquals("12.", draft.text)
        assertEquals(12.0, draft.committed)
        draft = draft.keystroke("12.5")
        assertEquals(12.5, draft.committed)
    }

    @Test
    fun anExternalChangeStillReseedsTheField() {
        val draft = LosNumericDraft.forValue(7.0).keystroke("25")
        assertEquals(25.0, draft.committed)
        val reseeded = draft.synced(7.0)
        assertEquals("7.0", reseeded.text)
        assertEquals(7.0, reseeded.committed)
    }

    @Test
    fun commaDecimalsParseAndNonFiniteInputIsRejected() {
        assertEquals(1.33, parseLosNumber("1,33"))
        assertEquals(915.0, parseLosNumber("915"))
        assertNull(parseLosNumber("Infinity"))
        assertNull(parseLosNumber("NaN"))
        assertNull(parseLosNumber(""))
    }

    @Test
    fun anUnacceptableValueIsNotCommitted() {
        val draft = LosNumericDraft.forValue(868.0).keystroke("0") { it > 0 }
        assertEquals("0", draft.text)
        assertEquals(868.0, draft.committed)
    }
}

class PacketRateTest {
    private val now = 1_000_000L
    private val window = PacketRate.WINDOW_MS

    @Test
    fun fullMinuteWindowCountsAllRecentPackets() {
        val timestamps = (1..12).map { now - it * 1_000L }
        assertEquals(12, PacketRate.packetsPerMinute(timestamps, now))
    }

    @Test
    fun packetsOlderThanWindowAreExcluded() {
        val recent = listOf(now - 5_000L, now - 30_000L)
        val stale = listOf(now - window - 1L, now - window * 2)
        assertEquals(2, PacketRate.packetsPerMinute(recent + stale, now))
    }

    @Test
    fun packetExactlyAtWindowEdgeCounts() {
        assertEquals(1, PacketRate.packetsPerMinute(listOf(now - window), now))
    }

    @Test
    fun noPacketsIsZero() {
        assertEquals(0, PacketRate.packetsPerMinute(emptyList(), now))
    }

    @Test
    fun shortWindowScalesToPerMinuteRate() {
        val half = window / 2
        val timestamps = (1..5).map { now - it * 1_000L }
        assertEquals(10, PacketRate.packetsPerMinute(timestamps, now, half))
    }
}

class RefractionPresetTest {
    @Test
    fun aStoredKFactorSelectsItsOwnPreset() {
        RefractionPreset.entries.forEach { preset ->
            assertEquals(preset, RefractionPreset.forKFactor(preset.kFactor))
        }
    }

    @Test
    fun aRoundedStandardStillSelectsStandard() {
        assertEquals(RefractionPreset.STANDARD, RefractionPreset.forKFactor(ROUNDED_STANDARD))
    }

    @Test
    fun anUnknownKFactorFallsBackToStandardRatherThanNothing() {
        assertEquals(RefractionPreset.STANDARD, RefractionPreset.forKFactor(OFF_GRID_K))
    }

    @Test
    fun theCaptionStatesTheKFactorToTwoDigits() {
        assertEquals("k=1.00", formatKFactor(RefractionPreset.NONE.kFactor))
        assertEquals("k=1.33", formatKFactor(RefractionPreset.STANDARD.kFactor))
        assertEquals("k=4.00", formatKFactor(RefractionPreset.DUCTING.kFactor))
    }

    @Test
    fun theFootnoteStatesTheFrequencyWithoutATrailingZero() {
        assertEquals("906 MHz", formatFrequencyMHz(WHOLE_MHZ))
        assertEquals("868.5 MHz", formatFrequencyMHz(FRACTIONAL_MHZ))
    }

    @Test
    fun largeFrequencyCaptionsPreserveTheCommittedMagnitude() {
        val scaledBoundary = Long.MAX_VALUE.toDouble() / 10
        for (frequency in listOf(scaledBoundary, 1e20, Double.MAX_VALUE)) {
            val number = formatFrequencyMHz(frequency).removeSuffix(" MHz")
            assertEquals(frequency, parseLosNumber(number))
        }
    }

    @Test
    fun ordinaryFrequencyCaptionsStillRoundToOneDecimal() {
        assertEquals("915.5 MHz", formatFrequencyMHz(915.525))
        assertEquals("915.6 MHz", formatFrequencyMHz(915.56))
        assertEquals("0.1 MHz", formatFrequencyMHz(0.1))
    }

    private companion object {
        const val ROUNDED_STANDARD = 1.333
        const val OFF_GRID_K = 2.5
        const val WHOLE_MHZ = 906.0
        const val FRACTIONAL_MHZ = 868.5
    }
}
