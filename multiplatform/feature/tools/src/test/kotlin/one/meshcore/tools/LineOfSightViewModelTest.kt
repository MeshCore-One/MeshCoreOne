package one.meshcore.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.map.ElevationService
import one.meshcore.map.GeoHttpResponse
import one.meshcore.map.LatLng
import one.meshcore.map.LineStyle
import one.meshcore.map.PinStyle
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rf.ClearanceStatus
import one.meshcore.rf.ElevationSample
import one.meshcore.rf.FresnelZoneRenderer
import one.meshcore.rf.GeoCoordinate
import one.meshcore.testing.map.FakeGeoHttpClient
import one.meshcore.testing.testContactDto
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LineOfSightViewModelTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun closeCancelsTheOwnedElevationRequest() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        var cancelled = false
        val vm = LineOfSightViewModel(
            elevationService = ElevationService(
                FakeGeoHttpClient {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled = true
                    }
                },
            ),
        )
        vm.setPointA(LatLng(37.33, -122.03))
        runCurrent()

        vm.close()
        runCurrent()

        assertTrue(cancelled)
        assertNull(vm.pointA?.groundElevation)
    }

    @Test
    fun frameOnUserSetsATightCameraRegion() = runTest(UnconfinedTestDispatcher()) {
        val vm = LineOfSightViewModel(elevationService = seaLevelService())
        val coordinate = LatLng(37.33, -122.03)

        vm.frameOnUser(coordinate)

        val target = assertNotNull(vm.cameraTarget)
        assertEquals(coordinate, target.center)
        assertEquals(0.01, target.spanLatDeg)
        assertEquals(0.01, target.spanLonDeg)
    }

    @Test
    fun selectPointFillsAThenBAndBuildsLosLine() = runTest(UnconfinedTestDispatcher()) {
        val vm = LineOfSightViewModel(elevationService = seaLevelService())
        vm.selectPoint(LatLng(37.0, -122.0))
        advanceUntilIdle()
        assertNotNull(vm.pointA)
        assertNull(vm.pointB)
        assertTrue(vm.mapPoints.any { it.pinStyle == PinStyle.POINT_A })

        vm.selectPoint(LatLng(37.05, -122.05))
        advanceUntilIdle()
        assertNotNull(vm.pointB)
        assertEquals(1, vm.mapLines.size)
        assertEquals(LineStyle.LOS, vm.mapLines[0].style)
        assertTrue(vm.canAnalyze)
    }

    @Test
    fun clearPointAClearsEndpointWithoutExtraFetches() = runTest(UnconfinedTestDispatcher()) {
        var lookups = 0
        var contactReads = 0
        val vm = LineOfSightViewModel(
            elevationService = ElevationService(
                FakeGeoHttpClient { url ->
                    lookups += 1
                    val latParam = url.substringAfter("latitude=").substringBefore("&")
                    val count = latParam.split(',').size.coerceAtLeast(1)
                    GeoHttpResponse(200, """{"elevation":[${List(count) { 0.0 }.joinToString(",")}]}""")
                },
            ),
            fetchContacts = {
                contactReads += 1
                emptyList()
            },
        )
        vm.setPointA(LatLng(37.0, -122.0))
        advanceUntilIdle()
        assertNotNull(vm.pointA?.groundElevation)
        val afterFetch = lookups

        vm.clearPointA()
        advanceUntilIdle()

        assertEquals(afterFetch, lookups)
        assertEquals(0, contactReads)
        assertNull(vm.pointA)
        assertNull(vm.repeaterPoint)
        assertTrue(vm.mapPoints.none { it.pinStyle == PinStyle.POINT_A })
    }

    @Test
    fun additionalHeightClampsToIosStepperRange() = runTest(UnconfinedTestDispatcher()) {
        val vm = LineOfSightViewModel(elevationService = seaLevelService())
        vm.setPointA(LatLng(37.0, -122.0))
        advanceUntilIdle()

        vm.updateAdditionalHeight(LosPointId.POINT_A, 500.0)
        assertEquals(ADDITIONAL_HEIGHT_MAX_M, vm.pointA?.additionalHeight)
        vm.updateAdditionalHeight(LosPointId.POINT_A, -8.0)
        assertEquals(ADDITIONAL_HEIGHT_MIN_M, vm.pointA?.additionalHeight)
        assertEquals(200.0, clampAdditionalHeightMeters(999.0))
        assertEquals(0.0, clampAdditionalHeightMeters(-1.0))
        assertEquals(7.0, clampAdditionalHeightMeters(7.0))
    }

    @Test
    fun localUiTogglesAndEmptyOperationsPerformZeroLookups() = runTest(UnconfinedTestDispatcher()) {
        val los = quietLineOfSight()
        val vm = los.vm

        vm.showLabels = false
        assertFalse(vm.showLabels)
        vm.showLabels = true
        vm.clearAnalysisResults()
        vm.updateAdditionalHeight(LosPointId.POINT_A, 12.0)
        vm.clear()
        vm.setFrequencyMHz(DEFAULT_FREQUENCY_MHZ)
        vm.setFrequencyMHz(915.0)
        assertEquals(915.0, vm.frequencyMHz)
        vm.setRefractionK(DEFAULT_REFRACTION_K)
        vm.setRefractionK(1.33)
        assertEquals(1.33, vm.refractionK)
        vm.updateRepeaterHeight(12.0)
        vm.relocatingPoint = LosPointId.POINT_A
        vm.frameOnUser(LatLng(37.33, -122.03))
        vm.consumeCameraTarget()
        vm.frameOnUser(LatLng(37.33, -122.03))
        vm.centerOnAllRepeaters()
        vm.zoomToShowBothPoints()
        vm.clearPointB()
        vm.clearRepeater()
        advanceUntilIdle()

        assertEquals(0, los.lookups)
        assertEquals(0, los.contactReads)
        assertEquals(LosAnalysisStatus.Idle, vm.analysisStatus)
        assertNull(vm.pointA)
        assertNull(vm.pointB)
        assertNull(vm.repeaterPoint)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LineOfSightAnalysisTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun analyzeProducesResultAndObstructionPinsWhenBlocked() = runTest(UnconfinedTestDispatcher()) {
        val service = ElevationService(
            FakeGeoHttpClient { url ->
                val latParam = url.substringAfter("latitude=").substringBefore("&")
                val count = latParam.split(',').size.coerceAtLeast(1)
                val elevations = List(count) { i ->
                    if (i == 0 || i == count - 1) 0.0 else 200.0
                }
                GeoHttpResponse(200, """{"elevation":[${elevations.joinToString(",")}]}""")
            },
        )
        val vm = LineOfSightViewModel(elevationService = service)
        vm.setPointA(LatLng(37.0, -122.0))
        vm.setPointB(LatLng(37.1, -122.1))
        advanceUntilIdle()
        vm.analyze()
        advanceUntilIdle()
        val status = assertIs<LosAnalysisStatus.Result>(vm.analysisStatus)
        assertTrue(status.value.distanceMeters > 0.0)
        assertTrue(vm.profileSamples.size >= 2)
        assertTrue(status.value.clearanceStatus != ClearanceStatus.Clear)
    }

    @Test
    fun addRepeaterSplitsMapIntoTwoLosSegments() = runTest(UnconfinedTestDispatcher()) {
        val service = ElevationService(
            FakeGeoHttpClient { url ->
                val latParam = url.substringAfter("latitude=").substringBefore("&")
                val count = latParam.split(',').size.coerceAtLeast(1)
                val elevations = List(count) { i -> if (i == 0 || i == count - 1) 0.0 else 200.0 }
                GeoHttpResponse(200, """{"elevation":[${elevations.joinToString(",")}]}""")
            },
        )
        val vm = LineOfSightViewModel(elevationService = service)
        vm.setPointA(LatLng(37.0, -122.0))
        vm.setPointB(LatLng(37.1, -122.1))
        advanceUntilIdle()
        vm.analyze()
        advanceUntilIdle()
        assertTrue(vm.shouldShowRepeaterPlaceholder)
        vm.addRepeater()
        assertNotNull(vm.repeaterPoint)
        assertEquals(2, vm.mapLines.size)
        assertTrue(vm.mapPoints.any { it.pinStyle == PinStyle.CROSSHAIR })

        vm.analyzeWithRepeater()
        advanceUntilIdle()
        assertIs<LosAnalysisStatus.RelayResult>(vm.analysisStatus)
    }

    @Test
    fun everyRepeaterMutationReplacesTheDirectPathVerdict() = runTest(UnconfinedTestDispatcher()) {
        val vm = obstructedViewModel()
        vm.setPointA(LatLng(37.0, -122.0))
        vm.setPointB(LatLng(37.1, -122.1))
        advanceUntilIdle()
        vm.analyze()
        advanceUntilIdle()
        assertIs<LosAnalysisStatus.Result>(vm.analysisStatus)

        vm.addRepeater()
        advanceUntilIdle()
        assertIs<LosAnalysisStatus.RelayResult>(vm.analysisStatus)

        vm.updateRepeaterPosition(0.1)
        advanceUntilIdle()
        val nearA = assertIs<LosAnalysisStatus.RelayResult>(vm.analysisStatus).value
        vm.updateRepeaterPosition(0.9)
        advanceUntilIdle()
        val afterMove = assertIs<LosAnalysisStatus.RelayResult>(vm.analysisStatus).value
        assertTrue(
            afterMove.segmentAR.distanceMeters > nearA.segmentAR.distanceMeters,
            "dragging the repeater toward B must lengthen the analyzed A→R leg",
        )

        vm.updateRepeaterHeight(150.0)
        advanceUntilIdle()
        val afterHeight = assertIs<LosAnalysisStatus.RelayResult>(vm.analysisStatus).value
        assertNotEquals(afterMove, afterHeight, "raising the mast must re-run the clearance analysis")
    }

    @Test
    fun clearResetsPointsAndGeometry() = runTest(UnconfinedTestDispatcher()) {
        val vm = LineOfSightViewModel(elevationService = seaLevelService())
        vm.selectPoint(LatLng(1.0, 2.0))
        vm.selectPoint(LatLng(3.0, 4.0))
        advanceUntilIdle()
        vm.clear()
        assertNull(vm.pointA)
        assertNull(vm.pointB)
        assertTrue(vm.mapLines.isEmpty())
        assertIs<LosAnalysisStatus.Idle>(vm.analysisStatus)
    }

    @Test
    fun terrainFetchFailureLeavesAnErrorAndNoVerdict() = runTest(UnconfinedTestDispatcher()) {
        val vm = LineOfSightViewModel(elevationService = pathFetchFailsService())
        vm.setPointA(LatLng(37.0, -122.0))
        vm.setPointB(LatLng(37.1, -122.1))
        advanceUntilIdle()
        assertFalse(vm.elevationFetchFailed, "endpoint elevations resolved, so the sea-level note is off")

        vm.analyze()
        advanceUntilIdle()

        val status = vm.analysisStatus
        assertIs<LosAnalysisStatus.Error>(status)
        assertIs<LosAnalysisFailure.ApiError>(status.failure)
        assertNull(
            vm.analysisStatus as? LosAnalysisStatus.Result,
            "a failed terrain fetch must publish no clearance verdict",
        )
        assertNull(vm.analysisStatus as? LosAnalysisStatus.RelayResult)
        assertTrue(vm.elevationProfile.isEmpty(), "no fabricated terrain may be kept")
        assertTrue(vm.profileSamples.isEmpty(), "no Fresnel chart may be drawn from terrain never fetched")
        assertFalse(vm.shouldShowRepeaterPlaceholder)
        assertTrue(vm.mapPoints.none { it.pinStyle == PinStyle.OBSTRUCTION })
        assertFalse(vm.isAnalyzing)
    }

    @Test
    fun offlineEndpointLookupFailsHonestlyWithoutSeaLevelFallback() = runTest(UnconfinedTestDispatcher()) {
        var http429Calls = 0
        val vm = LineOfSightViewModel(
            elevationService = ElevationService(
                FakeGeoHttpClient {
                    http429Calls += 1
                    GeoHttpResponse(429, "")
                },
            ),
        )
        vm.setPointA(LatLng(37.0, -122.0))
        vm.setPointB(LatLng(37.1, -122.1))
        advanceUntilIdle()

        assertTrue(http429Calls >= 6, "both endpoints attempted elevation lookup and retried HTTP 429")
        assertNull(vm.pointA?.groundElevation, "must never substitute 0.0 m sea level on Open-Meteo failure")
        assertNull(vm.pointB?.groundElevation, "must never substitute 0.0 m sea level on Open-Meteo failure")
        assertTrue(vm.pointA?.elevationFetchFailed == true)
        assertTrue(vm.pointB?.elevationFetchFailed == true)
        assertFalse(vm.pointA?.isLoadingElevation == true)
        assertTrue(vm.elevationFetchFailed)
        assertFalse(vm.canAnalyze)
    }

    @Test
    fun retryFailedElevationsRecoversOnceOpenMeteoResponds() = runTest(UnconfinedTestDispatcher()) {
        var fail = true
        val vm = LineOfSightViewModel(
            elevationService = ElevationService(
                FakeGeoHttpClient { url ->
                    if (fail) return@FakeGeoHttpClient GeoHttpResponse(500, "")
                    val count = url.substringAfter("latitude=").substringBefore("&").split(',').size
                    GeoHttpResponse(200, """{"elevation":[${List(count) { 350.0 }.joinToString(",")}]}""")
                },
            ),
        )
        vm.setPointA(LatLng(37.0, -122.0))
        vm.setPointB(LatLng(37.1, -122.1))
        advanceUntilIdle()
        assertFalse(vm.canAnalyze)
        assertTrue(vm.elevationFetchFailed)

        fail = false
        vm.retryFailedElevations()
        advanceUntilIdle()

        assertEquals(350.0, vm.pointA?.groundElevation)
        assertEquals(350.0, vm.pointB?.groundElevation)
        assertFalse(vm.elevationFetchFailed)
        assertTrue(vm.canAnalyze)
    }

    @Test
    fun aFailedFetchLeavesNoProfileForALaterAnalysis() = runTest(UnconfinedTestDispatcher()) {
        var offline = false
        val service = ElevationService(
            FakeGeoHttpClient { url ->
                if (offline) error("offline")
                val count = url.substringAfter("latitude=").substringBefore("&").split(',').size
                GeoHttpResponse(200, """{"elevation":[${List(count) { 200.0 }.joinToString(",")}]}""")
            },
        )
        val vm = LineOfSightViewModel(elevationService = service)
        vm.setPointA(LatLng(37.0, -122.0))
        vm.setPointB(LatLng(37.1, -122.1))
        advanceUntilIdle()
        vm.analyze()
        advanceUntilIdle()
        assertIs<LosAnalysisStatus.Result>(vm.analysisStatus)
        assertTrue(vm.elevationProfile.isNotEmpty())

        offline = true
        vm.analyze()
        advanceUntilIdle()
        assertIs<LosAnalysisStatus.Error>(vm.analysisStatus)
        assertTrue(vm.elevationProfile.isEmpty(), "the failed run must not leave the old profile cached")

        vm.setFrequencyMHz(915.0)
        advanceUntilIdle()
        assertIs<LosAnalysisStatus.Error>(vm.analysisStatus)
        assertFalse(vm.isAnalyzing)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LineOfSightEndpointTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun frequencyChangeReanalyzesWithoutAnotherTerrainFetch() = runTest(UnconfinedTestDispatcher()) {
        var fetches = 0
        val service = ElevationService(
            FakeGeoHttpClient { url ->
                fetches += 1
                val latParam = url.substringAfter("latitude=").substringBefore("&")
                val count = latParam.split(',').size.coerceAtLeast(1)
                GeoHttpResponse(200, """{"elevation":[${List(count) { 0.0 }.joinToString(",")}]}""")
            },
        )
        val vm = LineOfSightViewModel(elevationService = service)
        vm.setPointA(LatLng(37.0, -122.0))
        vm.setPointB(LatLng(37.1, -122.1))
        advanceUntilIdle()
        vm.analyze()
        advanceUntilIdle()
        val before = assertIs<LosAnalysisStatus.Result>(vm.analysisStatus)
        assertEquals(DEFAULT_FREQUENCY_MHZ, before.value.frequencyMHz)
        val fetchesAfterAnalyze = fetches
        assertTrue(fetchesAfterAnalyze > 0)

        vm.setFrequencyMHz(915.0)
        advanceUntilIdle()

        assertEquals(fetchesAfterAnalyze, fetches)
        val after = assertIs<LosAnalysisStatus.Result>(vm.analysisStatus)
        assertEquals(915.0, after.value.frequencyMHz)
        assertEquals(915.0, vm.frequencyMHz)
        assertFalse(vm.isAnalyzing)
    }

    @Test
    fun refractionChangeReanalyzesWithoutAnotherTerrainFetch() = runTest(UnconfinedTestDispatcher()) {
        var fetches = 0
        val service = ElevationService(
            FakeGeoHttpClient { url ->
                fetches += 1
                val latParam = url.substringAfter("latitude=").substringBefore("&")
                val count = latParam.split(',').size.coerceAtLeast(1)
                GeoHttpResponse(200, """{"elevation":[${List(count) { 0.0 }.joinToString(",")}]}""")
            },
        )
        val vm = LineOfSightViewModel(elevationService = service)
        vm.setPointA(LatLng(37.0, -122.0))
        vm.setPointB(LatLng(37.1, -122.1))
        advanceUntilIdle()
        vm.analyze()
        advanceUntilIdle()
        val before = assertIs<LosAnalysisStatus.Result>(vm.analysisStatus)
        assertEquals(DEFAULT_REFRACTION_K, before.value.refractionK)
        val fetchesAfterAnalyze = fetches
        assertTrue(fetchesAfterAnalyze > 0)

        vm.setRefractionK(1.0)
        advanceUntilIdle()

        assertEquals(fetchesAfterAnalyze, fetches)
        val after = assertIs<LosAnalysisStatus.Result>(vm.analysisStatus)
        assertEquals(1.0, after.value.refractionK)
        assertEquals(1.0, vm.refractionK)
        assertFalse(vm.isAnalyzing)
    }

    @Test
    fun defaultRefractionUsesStandardFourThirdsEffectiveEarthRadius() {
        assertEquals(4.0 / 3.0, DEFAULT_REFRACTION_K, 1e-9)
        val expectedBulge = (10_000.0 * 10_000.0) / (2.0 * (4.0 / 3.0) * 6_371_000.0)
        val profile = listOf(
            ElevationSample(GeoCoordinate(37.0, -122.0), elevation = 0.0, distanceFromAMeters = 0.0),
            ElevationSample(GeoCoordinate(37.05, -122.0), elevation = 0.0, distanceFromAMeters = 10_000.0),
            ElevationSample(GeoCoordinate(37.1, -122.0), elevation = 0.0, distanceFromAMeters = 20_000.0),
        )
        val samples = FresnelZoneRenderer.buildProfileSamples(
            elevationProfile = profile,
            pointAHeight = 10.0,
            pointBHeight = 10.0,
            frequencyMHz = 910.0,
            refractionK = DEFAULT_REFRACTION_K,
        )
        assertEquals(expectedBulge, samples[1].yTerrain, 1e-9)
    }

    @Test
    fun updatingAdditionalHeightReanalyzesFromCachedProfileWithoutExtraHttpCalls() =
        runTest(UnconfinedTestDispatcher()) {
            var fetches = 0
            val service = ElevationService(
                FakeGeoHttpClient { url ->
                    fetches += 1
                    val latParam = url.substringAfter("latitude=").substringBefore("&")
                    val count = latParam.split(',').size.coerceAtLeast(1)
                    val elevations = List(count) { i -> if (i == 0 || i == count - 1) 100.0 else 130.0 }
                    GeoHttpResponse(200, """{"elevation":[${elevations.joinToString(",")}]}""")
                },
            )
            val vm = LineOfSightViewModel(elevationService = service)
            vm.setPointA(LatLng(37.0, -122.0))
            vm.setPointB(LatLng(37.1, -122.1))
            advanceUntilIdle()
            vm.analyze()
            advanceUntilIdle()
            val before = assertIs<LosAnalysisStatus.Result>(vm.analysisStatus).value
            assertEquals(4.0 / 3.0, before.refractionK, 1e-9)
            val fetchesAfterAnalyze = fetches
            assertTrue(fetchesAfterAnalyze > 0)

            vm.updateAdditionalHeight(LosPointId.POINT_A, 80.0)
            advanceUntilIdle()

            assertEquals(fetchesAfterAnalyze, fetches, "height change must reuse cached elevation profile")
            val after = assertIs<LosAnalysisStatus.Result>(vm.analysisStatus).value
            assertTrue(after.worstClearancePercent > before.worstClearancePercent)
        }

    @Test
    fun shortUnderOneKmPathWithOnPathRepeaterAtExtremeFractionsKeepsRelayResult() =
        runTest(UnconfinedTestDispatcher()) {
            val vm = obstructedViewModel()
            vm.setPointA(LatLng(37.000, -122.000))
            vm.setPointB(LatLng(37.005, -122.000))
            advanceUntilIdle()
            vm.analyze()
            advanceUntilIdle()
            val direct = assertIs<LosAnalysisStatus.Result>(vm.analysisStatus).value
            assertTrue(direct.distanceMeters < 1_000.0)

            vm.addRepeater()
            advanceUntilIdle()
            vm.updateRepeaterPosition(PATH_FRACTION_MIN)
            advanceUntilIdle()
            assertIs<LosAnalysisStatus.RelayResult>(vm.analysisStatus)
            assertTrue(vm.profileSamples.isNotEmpty())
            assertTrue(vm.profileSamplesRb.isNotEmpty())

            vm.updateRepeaterPosition(PATH_FRACTION_MAX)
            advanceUntilIdle()
            assertIs<LosAnalysisStatus.RelayResult>(vm.analysisStatus)
            assertTrue(vm.profileSamples.isNotEmpty())
            assertTrue(vm.profileSamplesRb.isNotEmpty())
        }

    @Test
    fun nonPositiveFrequencyLeavesTheVerdict() = runTest(UnconfinedTestDispatcher()) {
        var fetches = 0
        val service = ElevationService(
            FakeGeoHttpClient { url ->
                fetches += 1
                val latParam = url.substringAfter("latitude=").substringBefore("&")
                val count = latParam.split(',').size.coerceAtLeast(1)
                GeoHttpResponse(200, """{"elevation":[${List(count) { 0.0 }.joinToString(",")}]}""")
            },
        )
        val vm = LineOfSightViewModel(elevationService = service)
        vm.setPointA(LatLng(37.0, -122.0))
        vm.setPointB(LatLng(37.1, -122.1))
        advanceUntilIdle()
        vm.analyze()
        advanceUntilIdle()
        val before = assertIs<LosAnalysisStatus.Result>(vm.analysisStatus)
        assertEquals(DEFAULT_FREQUENCY_MHZ, before.value.frequencyMHz)
        val fetchesAfterAnalyze = fetches
        assertTrue(fetchesAfterAnalyze > 0)

        vm.setFrequencyMHz(0.0)
        advanceUntilIdle()
        vm.setFrequencyMHz(-1.0)
        advanceUntilIdle()

        assertEquals(fetchesAfterAnalyze, fetches)
        assertEquals(DEFAULT_FREQUENCY_MHZ, vm.frequencyMHz)
        val after = assertIs<LosAnalysisStatus.Result>(vm.analysisStatus)
        assertEquals(DEFAULT_FREQUENCY_MHZ, after.value.frequencyMHz)
        assertFalse(vm.isAnalyzing)
    }

    @Test
    fun zoomToBothPointsDoesNotFetchTerrain() = runTest(UnconfinedTestDispatcher()) {
        var fetches = 0
        val service = ElevationService(
            FakeGeoHttpClient { url ->
                fetches += 1
                val latParam = url.substringAfter("latitude=").substringBefore("&")
                val count = latParam.split(',').size.coerceAtLeast(1)
                GeoHttpResponse(200, """{"elevation":[${List(count) { 0.0 }.joinToString(",")}]}""")
            },
        )
        val vm = LineOfSightViewModel(elevationService = service)
        vm.setPointA(LatLng(37.0, -122.0))
        vm.setPointB(LatLng(37.1, -122.1))
        advanceUntilIdle()
        val fetchesAfterPoints = fetches
        assertTrue(fetchesAfterPoints > 0)
        assertNull(vm.cameraTarget)

        vm.zoomToShowBothPoints()
        advanceUntilIdle()

        assertEquals(fetchesAfterPoints, fetches)
        assertNotNull(vm.cameraTarget)
        assertFalse(vm.isAnalyzing)
    }

    @Test
    fun loadingRepeatersWithNoRadioDoesNotFetch() = runTest(UnconfinedTestDispatcher()) {
        val los = quietLineOfSight()
        val vm = los.vm
        assertNull(vm.pointA)
        assertNull(vm.pointB)
        assertNull(vm.repeaterPoint)
        assertNull(vm.cameraTarget)
        assertEquals(LosAnalysisStatus.Idle, vm.analysisStatus)
        assertFalse(vm.isAnalyzing)
        assertTrue(vm.uiState.value.repeatersWithLocation.isEmpty())
        assertTrue(vm.repeatersWithLocation.isEmpty())
        assertTrue(vm.mapPoints.isEmpty())
        assertEquals(0, los.lookups)
        assertEquals(0, los.contactReads)

        vm.loadRepeaters()
        advanceUntilIdle()

        assertNull(vm.pointA)
        assertNull(vm.pointB)
        assertNull(vm.repeaterPoint)
        assertNull(vm.cameraTarget)
        assertEquals(LosAnalysisStatus.Idle, vm.analysisStatus)
        assertFalse(vm.isAnalyzing)
        assertTrue(vm.uiState.value.repeatersWithLocation.isEmpty())
        assertTrue(vm.repeatersWithLocation.isEmpty())
        assertTrue(vm.mapPoints.isEmpty())
        assertEquals(0, los.lookups)
        assertEquals(0, los.contactReads)
    }

    @Test
    fun aFailedEndpointFetchBlocksAnalysisAndNeverFabricatesSeaLevel() = runTest(UnconfinedTestDispatcher()) {
        var pointCalls = 0
        val service = ElevationService(
            FakeGeoHttpClient { url ->
                val latParam = url.substringAfter("latitude=").substringBefore("&")
                val count = latParam.split(',').size
                if (count == 1) {
                    pointCalls += 1
                    error("point lookup down")
                }
                val elevations = List(count) { i -> if (i == 0 || i == count - 1) 0.0 else 200.0 }
                GeoHttpResponse(200, """{"elevation":[${elevations.joinToString(",")}]}""")
            },
        )
        val vm = LineOfSightViewModel(elevationService = service)
        vm.setPointA(LatLng(37.0, -122.0))
        vm.setPointB(LatLng(37.1, -122.1))
        advanceUntilIdle()

        assertEquals(2, pointCalls)
        assertNull(vm.pointA?.groundElevation)
        assertNull(vm.pointB?.groundElevation)
        assertTrue(vm.elevationFetchFailed)
        assertFalse(vm.canAnalyze)
    }

    @Test
    fun anOffPathRepeaterKeepsLoadingWhenItsElevationFetchFails() = runTest(UnconfinedTestDispatcher()) {
        val vm = LineOfSightViewModel(
            elevationService = ElevationService(FakeGeoHttpClient { error("offline") }),
        )
        vm.setRepeaterOffPath(LatLng(37.05, -122.05))
        advanceUntilIdle()
        assertNull(vm.repeaterPoint?.groundElevation, "a failed repeater lookup must not claim sea level")
        assertTrue(vm.repeaterPoint?.elevationFetchFailed == true)
    }

    @Test
    fun retryRecoversAnOffPathRepeaterAfterElevationFetchFailure() = runTest(UnconfinedTestDispatcher()) {
        var fail = true
        val vm = LineOfSightViewModel(
            elevationService = ElevationService(
                FakeGeoHttpClient {
                    if (fail) return@FakeGeoHttpClient GeoHttpResponse(500, "")
                    GeoHttpResponse(200, """{"elevation":[420.0]}""")
                },
            ),
        )
        vm.setRepeaterOffPath(LatLng(37.05, -122.05))
        advanceUntilIdle()
        assertNull(vm.repeaterPoint?.groundElevation)
        assertTrue(vm.repeaterPoint?.elevationFetchFailed == true)

        fail = false
        vm.retryFailedElevations()
        advanceUntilIdle()
        assertEquals(420.0, vm.repeaterPoint?.groundElevation)
        assertFalse(vm.repeaterPoint?.elevationFetchFailed == true)

        fail = true
        vm.setRepeaterOffPath(LatLng(37.06, -122.06))
        advanceUntilIdle()
        assertNull(vm.repeaterPoint?.groundElevation)
        assertTrue(vm.repeaterPoint?.elevationFetchFailed == true)

        fail = false
        vm.retryPointElevation(LosPointId.REPEATER)
        advanceUntilIdle()
        assertEquals(420.0, vm.repeaterPoint?.groundElevation)
        assertFalse(vm.repeaterPoint?.elevationFetchFailed == true)
    }

    @Test
    fun offPathRepeaterMarksElevationFailureAndBackfillsFromRelayProfile() = runTest(UnconfinedTestDispatcher()) {
        val repeaterCoord = LatLng(37.05, -122.05)
        val service = ElevationService(
            FakeGeoHttpClient { url ->
                val latParam = url.substringAfter("latitude=").substringBefore("&")
                val coords = latParam.split(',')
                if (coords.size == 1) {
                    if (coords.single().startsWith("37.05")) {
                        error("repeater point lookup offline")
                    }
                    GeoHttpResponse(200, """{"elevation":[100.0]}""")
                } else {
                    val elevations = List(coords.size) { idx ->
                        when {
                            idx == coords.lastIndex && coords.last().startsWith("37.05") -> 350.0
                            idx == 0 && coords.first().startsWith("37.05") -> 350.0
                            else -> 100.0
                        }
                    }
                    GeoHttpResponse(200, """{"elevation":[${elevations.joinToString(",")}]}""")
                }
            },
        )
        val vm = LineOfSightViewModel(elevationService = service)
        vm.setPointA(LatLng(37.0, -122.0))
        vm.setPointB(LatLng(37.1, -122.1))
        advanceUntilIdle()

        vm.setRepeaterOffPath(repeaterCoord)
        advanceUntilIdle()

        assertNull(vm.repeaterPoint?.groundElevation)
        assertTrue(vm.repeaterPoint?.elevationFetchFailed == true)

        vm.analyzeWithRepeater()
        advanceUntilIdle()

        assertIs<LosAnalysisStatus.RelayResult>(vm.analysisStatus)
        assertEquals(350.0, vm.repeaterPoint?.groundElevation)
        assertFalse(vm.repeaterPoint?.elevationFetchFailed == true)
    }

    @Test
    fun offPathRelayReanalyzesOnParameterChangesWithoutDirectElevationProfile() = runTest(UnconfinedTestDispatcher()) {
        var fetches = 0
        val service = ElevationService(
            FakeGeoHttpClient { url ->
                fetches += 1
                val latParam = url.substringAfter("latitude=").substringBefore("&")
                val count = latParam.split(',').size.coerceAtLeast(1)
                val elevations = List(count) { i -> if (i == 0 || i == count - 1) 100.0 else 150.0 }
                GeoHttpResponse(200, """{"elevation":[${elevations.joinToString(",")}]}""")
            },
        )
        val vm = LineOfSightViewModel(elevationService = service)
        vm.setPointA(LatLng(37.0, -122.0))
        vm.setPointB(LatLng(37.1, -122.1))
        vm.setRepeaterOffPath(LatLng(37.05, -122.02))
        advanceUntilIdle()

        vm.analyzeWithRepeater()
        advanceUntilIdle()

        assertTrue(vm.elevationProfile.isEmpty())
        val initial = assertIs<LosAnalysisStatus.RelayResult>(vm.analysisStatus).value
        val fetchesAfterAnalyze = fetches

        vm.setFrequencyMHz(2400.0)
        advanceUntilIdle()
        val afterFreq = assertIs<LosAnalysisStatus.RelayResult>(vm.analysisStatus).value
        assertNotEquals(initial.segmentAR.worstClearancePercent, afterFreq.segmentAR.worstClearancePercent)
        assertNotEquals(initial.segmentRB.worstClearancePercent, afterFreq.segmentRB.worstClearancePercent)

        vm.setRefractionK(1.0)
        advanceUntilIdle()
        val afterRefraction = assertIs<LosAnalysisStatus.RelayResult>(vm.analysisStatus).value
        assertTrue(afterRefraction.segmentAR.worstClearancePercent < afterFreq.segmentAR.worstClearancePercent)
        assertTrue(afterRefraction.segmentRB.worstClearancePercent < afterFreq.segmentRB.worstClearancePercent)

        vm.updateAdditionalHeight(LosPointId.POINT_A, 80.0)
        advanceUntilIdle()
        val afterHeight = assertIs<LosAnalysisStatus.RelayResult>(vm.analysisStatus).value
        assertTrue(afterHeight.segmentAR.worstClearancePercent > afterRefraction.segmentAR.worstClearancePercent)
        assertEquals(fetchesAfterAnalyze, fetches)
    }

    @Test
    fun centerOnAllRepeatersExcludesOutliersAndSupportsShowAllAndDismiss() = runTest(UnconfinedTestDispatcher()) {
        val localA = testContactDto(
            id = Uuid.normalized("00000000-0000-0000-0000-000000000001"),
            typeRawValue = ContactType.REPEATER.raw,
            latitude = 37.33,
            longitude = -122.03,
            name = "Local A",
        )
        val localB = testContactDto(
            id = Uuid.normalized("00000000-0000-0000-0000-000000000002"),
            typeRawValue = ContactType.REPEATER.raw,
            latitude = 37.77,
            longitude = -122.42,
            name = "Local B",
        )
        val remoteOutlier = testContactDto(
            id = Uuid.normalized("00000000-0000-0000-0000-000000000003"),
            typeRawValue = ContactType.REPEATER.raw,
            latitude = 51.50,
            longitude = -0.12,
            name = "London Outlier",
        )
        val vm = LineOfSightViewModel(
            elevationService = seaLevelService(),
            fetchContacts = { listOf(localA, localB, remoteOutlier) },
            radioIdProvider = { Uuid.normalized("00000000-0000-0000-0000-0000000000aa") },
        )

        vm.loadRepeaters()
        advanceUntilIdle()

        val notice = assertNotNull(vm.uiState.value.outlierNotice)
        assertEquals(1, notice.excludedCount)
        assertTrue(notice.fullRegion.spanLonDeg > 90.0)
        val fittedSpan = assertNotNull(vm.uiState.value.cameraRegion).spanLonDeg
        assertTrue(fittedSpan < 10.0)

        vm.showAllFromOutlierNotice()
        assertNull(vm.uiState.value.outlierNotice)
        assertEquals(notice.fullRegion, vm.uiState.value.cameraRegion)

        vm.centerOnAllRepeaters()
        assertNotNull(vm.uiState.value.outlierNotice)
        val versionBeforeDismiss = vm.uiState.value.cameraTargetVersion
        vm.dismissOutlierNotice()
        assertNull(vm.uiState.value.outlierNotice)
        assertEquals(versionBeforeDismiss, vm.uiState.value.cameraTargetVersion)
    }
}

private fun TestScope.quietLineOfSight(): QuietLineOfSight {
    var lookups = 0
    var contactReads = 0
    val vm = LineOfSightViewModel(
        elevationService = ElevationService(
            FakeGeoHttpClient {
                lookups += 1
                GeoHttpResponse(200, """{"elevation":[0.0]}""")
            },
        ),
        fetchContacts = {
            contactReads += 1
            emptyList()
        },
    )
    return QuietLineOfSight(vm, { lookups }, { contactReads })
}

private class QuietLineOfSight(
    val vm: LineOfSightViewModel,
    private val lookupCount: () -> Int,
    private val contactReadCount: () -> Int,
) {
    val lookups: Int get() = lookupCount()
    val contactReads: Int get() = contactReadCount()
}

private fun pathFetchFailsService(): ElevationService = ElevationService(
    FakeGeoHttpClient { url ->
        val latParam = url.substringAfter("latitude=").substringBefore("&")
        if (latParam.contains(',')) {
            GeoHttpResponse(500, "")
        } else {
            GeoHttpResponse(200, """{"elevation":[12.0]}""")
        }
    },
)

private fun obstructedViewModel(): LineOfSightViewModel = LineOfSightViewModel(
    elevationService = ElevationService(
        FakeGeoHttpClient { url ->
            val latParam = url.substringAfter("latitude=").substringBefore("&")
            val count = latParam.split(',').size.coerceAtLeast(1)
            val elevations = List(count) { i -> if (i == 0 || i == count - 1) 0.0 else 200.0 }
            GeoHttpResponse(200, """{"elevation":[${elevations.joinToString(",")}]}""")
        },
    ),
)

private fun seaLevelService(): ElevationService = ElevationService(
    FakeGeoHttpClient { url ->
        val latParam = url.substringAfter("latitude=").substringBefore("&")
        val count = latParam.split(',').size.coerceAtLeast(1)
        GeoHttpResponse(200, """{"elevation":[${List(count) { 0.0 }.joinToString(",")}]}""")
    },
)
