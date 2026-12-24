package one.meshcore.tools

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import one.meshcore.chart.linearAxisTicks
import one.meshcore.chart.niceAxisStep
import one.meshcore.contact.displayName
import one.meshcore.map.ElevationService
import one.meshcore.map.ElevationServiceError
import one.meshcore.map.LatLng
import one.meshcore.map.LineStyle
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapLine
import one.meshcore.map.MapPoint
import one.meshcore.map.PinStyle
import one.meshcore.map.boundingRegion
import one.meshcore.map.formatRoadDistanceMeters
import one.meshcore.map.userLocateCameraRegion
import one.meshcore.remotenode.LPPSensorType
import one.meshcore.remotenode.LocalizedLengthSymbols
import one.meshcore.remotenode.MeasurementSystem
import one.meshcore.remotenode.formatFixed
import one.meshcore.rf.ElevationSample
import one.meshcore.rf.FresnelZoneRenderer
import one.meshcore.rf.GeoCoordinate
import one.meshcore.rf.ProfileSample
import one.meshcore.rf.RFCalculator
import one.meshcore.rf.RelayPathAnalysisResult
import one.meshcore.rf.SegmentAnalysisResult
import one.meshcore.rf.terrainProfileFromMapSamples
import one.meshcore.runExceptionFallback
import one.meshcore.runReportingException
import kotlin.math.abs
import kotlin.math.roundToInt

fun LineOfSightViewModel.clearAnalysisResults() {
    analysisJob?.cancel()
    analysisJob = null
    isAnalyzing = false
    analysisStatus = LosAnalysisStatus.Idle
    shouldAutoZoomOnNextResult = false
    bump()
}

fun LineOfSightViewModel.analyze() {
    val a = pointA
    val b = pointB
    if (a?.groundElevation == null || b?.groundElevation == null) return

    analysisJob?.cancel()
    isAnalyzing = true
    bump()

    val pointACoord = a.coordinate
    val pointBCoord = b.coordinate
    val heightA = a.additionalHeight
    val heightB = b.additionalHeight
    val freq = frequencyMHz
    val k = refractionK

    analysisJob = scope.launch {
        val caller = currentCoroutineContext()
        runReportingException<Unit>(onFailure = { error ->
            caller.ensureActive()
            failAnalysis(error)
        }) {
            val profile = fetchPathProfile(pointACoord, pointBCoord)
            val result = RFCalculator.analyzePath(
                elevationProfile = profile,
                pointAHeightMeters = heightA,
                pointBHeightMeters = heightB,
                frequencyMHz = freq,
                refractionK = k,
            )
            if (!result.isValid) throw ElevationServiceError.NoData
            elevationProfile = profile
            profileSamples = FresnelZoneRenderer.buildProfileSamples(
                elevationProfile = profile,
                pointAHeight = heightA,
                pointBHeight = heightB,
                frequencyMHz = freq,
                refractionK = k,
            )
            profileSamplesRb = emptyList()
            isAnalyzing = false
            analysisStatus = LosAnalysisStatus.Result(result)
            rebuildMapPoints()
            rebuildMapLines()
            if (shouldAutoZoomOnNextResult) {
                shouldAutoZoomOnNextResult = false
                zoomToShowBothPoints()
            }
            bump()
        }
    }
}

fun LineOfSightViewModel.analyzeWithRepeater() {
    analysisJob?.cancel()
    analysisJob = null
    isAnalyzing = false
    val repeater = repeaterPoint
    val a = pointA
    val b = pointB
    if (repeater == null || a == null || b == null) return
    if (repeater.isOnPath) {
        analyzeWithRepeaterOnPath()
    } else if (elevationProfileAr.isNotEmpty() && elevationProfileRb.isNotEmpty()) {
        applyRelayAnalysis(
            RelayAnalysisRequest(
                profileAr = elevationProfileAr,
                profileRb = elevationProfileRb,
                pointAHeight = a.additionalHeight,
                repeaterHeight = repeater.additionalHeight,
                pointBHeight = b.additionalHeight,
                frequencyMHz = frequencyMHz,
                refractionK = refractionK,
            ),
        )
        bump()
    } else {
        isAnalyzing = true
        analysisJob = scope.launch { analyzeWithRepeaterOffPath() }
    }
}

internal fun LineOfSightViewModel.failAnalysis(error: Throwable) {
    isAnalyzing = false
    elevationProfile = emptyList()
    elevationProfileAr = emptyList()
    elevationProfileRb = emptyList()
    profileSamples = emptyList()
    profileSamplesRb = emptyList()
    analysisStatus = LosAnalysisStatus.Error(losAnalysisFailure(error))
    rebuildMapPoints()
    rebuildMapLines()
    bump()
}

internal fun LineOfSightViewModel.analyzeWithRepeaterOnPath() {
    val repeater = repeaterPoint ?: return
    val a = pointA ?: return
    val b = pointB ?: return
    val pathFraction = repeater.pathFraction
    val indices = interpolationIndices(pathFraction)
    val coordinate = coordinateAt(pathFraction)
    val elevation = elevationAt(pathFraction)
    if (indices == null || coordinate == null || elevation == null) {
        reportMissingTerrain()
        return
    }
    val lowerSample = elevationProfile[indices.lower]
    val upperSample = elevationProfile[indices.upper]
    val junction = ElevationSample(
        coordinate = GeoCoordinate(coordinate.latitude, coordinate.longitude),
        elevation = elevation,
        distanceFromAMeters = lowerSample.distanceFromAMeters +
            indices.t * (upperSample.distanceFromAMeters - lowerSample.distanceFromAMeters),
    )
    val profileAr = ensureMinimumSegmentSamples(
        elevationProfile.takeWhile { it.distanceFromAMeters < junction.distanceFromAMeters } + junction,
    )
    val profileRb = ensureMinimumSegmentSamples(
        listOf(junction) + elevationProfile.dropWhile { it.distanceFromAMeters <= junction.distanceFromAMeters },
    )
    applyRelayAnalysis(
        RelayAnalysisRequest(
            profileAr = profileAr,
            profileRb = profileRb,
            pointAHeight = a.additionalHeight,
            repeaterHeight = repeater.additionalHeight,
            pointBHeight = b.additionalHeight,
            frequencyMHz = frequencyMHz,
            refractionK = refractionK,
        ),
    )
    bump()
}

internal fun ensureMinimumSegmentSamples(samples: List<ElevationSample>): List<ElevationSample> {
    if (samples.size != MIN_INTERPOLATABLE_SEGMENT_SAMPLES) return samples
    val start = samples[0]
    val end = samples[1]
    if (end.distanceFromAMeters <= start.distanceFromAMeters) return samples
    val midCoord = RFCalculator.interpolateCoordinate(start.coordinate, end.coordinate, MIDPOINT_FRACTION)
        ?: return samples
    val midpoint = ElevationSample(
        coordinate = midCoord,
        elevation = (start.elevation + end.elevation) * MIDPOINT_FRACTION,
        distanceFromAMeters = (start.distanceFromAMeters + end.distanceFromAMeters) * MIDPOINT_FRACTION,
    )
    return listOf(start, midpoint, end)
}

private const val MIN_INTERPOLATABLE_SEGMENT_SAMPLES = 2
private const val MIDPOINT_FRACTION = 0.5

internal suspend fun LineOfSightViewModel.analyzeWithRepeaterOffPath() {
    val repeater = repeaterPoint ?: return
    val a = pointA ?: return
    val b = pointB ?: return
    isAnalyzing = true
    bump()
    val caller = currentCoroutineContext()
    runReportingException<Unit>(onFailure = { error ->
        caller.ensureActive()
        failAnalysis(error)
    }) {
        val profileAr = fetchPathProfile(a.coordinate, repeater.coordinate)
        val profileRbRaw = fetchPathProfile(repeater.coordinate, b.coordinate)
        val distanceAr = profileAr.lastOrNull()?.distanceFromAMeters ?: 0.0
        val profileRb = profileRbRaw.map { sample ->
            sample.copy(distanceFromAMeters = sample.distanceFromAMeters + distanceAr)
        }
        elevationProfileAr = profileAr
        elevationProfileRb = profileRb
        val currentRepeater = repeaterPoint
        if (
            currentRepeater != null &&
            currentRepeater.groundElevation == null &&
            LineOfSightViewModel.sameCoordinate(currentRepeater.coordinate, repeater.coordinate)
        ) {
            val backfilledElevation = profileAr.lastOrNull()?.elevation
                ?: profileRbRaw.firstOrNull()?.elevation
            if (backfilledElevation != null) {
                repeaterPoint = currentRepeater.copy(
                    groundElevation = backfilledElevation,
                    elevationFetchFailed = false,
                )
            }
        }
        applyRelayAnalysis(
            RelayAnalysisRequest(
                profileAr = profileAr,
                profileRb = profileRb,
                pointAHeight = a.additionalHeight,
                repeaterHeight = repeater.additionalHeight,
                pointBHeight = b.additionalHeight,
                frequencyMHz = frequencyMHz,
                refractionK = refractionK,
            ),
        )
        isAnalyzing = false
        bump()
    }
}

internal fun LineOfSightViewModel.applyRelayAnalysis(request: RelayAnalysisRequest) {
    val toRepeater = request.relaySegment(RelayLeg.TO_REPEATER)
    val fromRepeater = request.relaySegment(RelayLeg.FROM_REPEATER)
    if (toRepeater.analysis.distanceMeters <= 0.0 || fromRepeater.analysis.distanceMeters <= 0.0) {
        reportMissingTerrain()
        return
    }
    val relay = RelayPathAnalysisResult(
        segmentAR = toRepeater.analysis,
        segmentRB = fromRepeater.analysis,
    )
    profileSamples = toRepeater.samples
    profileSamplesRb = fromRepeater.samples
    analysisStatus = LosAnalysisStatus.RelayResult(relay)
    rebuildMapPoints()
    rebuildMapLines()
}

internal fun LineOfSightViewModel.invalidateAnalysisOnly() {
    analysisJob?.cancel()
    isAnalyzing = false
    analysisStatus = LosAnalysisStatus.Idle
    shouldAutoZoomOnNextResult = false
}

internal fun LineOfSightViewModel.invalidateAnalysis() {
    invalidateAnalysisOnly()
    repeaterElevationJob?.cancel()
    elevationProfile = emptyList()
    elevationProfileAr = emptyList()
    elevationProfileRb = emptyList()
    profileSamples = emptyList()
    profileSamplesRb = emptyList()
    elevationFetchFailed = pointA?.elevationFetchFailed == true || pointB?.elevationFetchFailed == true
    repeaterPoint = null
}

internal fun LineOfSightViewModel.reanalyzeWithCachedProfileIfNeeded() {
    analysisJob?.cancel()
    analysisJob = null
    val cachedA = pointA?.takeIf { it.groundElevation != null }
    val cachedB = pointB?.takeIf { it.groundElevation != null }
    if (cachedA == null || cachedB == null) {
        isAnalyzing = false
        return
    }
    val repeater = repeaterPoint
    if (repeater != null) {
        isAnalyzing = false
        val hasCachedRelayProfile = if (repeater.isOnPath) {
            elevationProfile.isNotEmpty()
        } else {
            elevationProfileAr.isNotEmpty() && elevationProfileRb.isNotEmpty()
        }
        if (hasCachedRelayProfile) {
            analyzeWithRepeater()
        }
        return
    }
    if (elevationProfile.isEmpty()) {
        isAnalyzing = false
        return
    }
    isAnalyzing = true
    val profile = elevationProfile
    val heightA = cachedA.additionalHeight
    val heightB = cachedB.additionalHeight
    val freq = frequencyMHz
    val k = refractionK
    analysisJob = scope.launch {
        val result = RFCalculator.analyzePath(
            elevationProfile = profile,
            pointAHeightMeters = heightA,
            pointBHeightMeters = heightB,
            frequencyMHz = freq,
            refractionK = k,
        )
        if (!result.isValid) {
            reportMissingTerrain()
            return@launch
        }
        profileSamples = FresnelZoneRenderer.buildProfileSamples(
            elevationProfile = profile,
            pointAHeight = heightA,
            pointBHeight = heightB,
            frequencyMHz = freq,
            refractionK = k,
        )
        profileSamplesRb = emptyList()
        isAnalyzing = false
        analysisStatus = LosAnalysisStatus.Result(result)
        rebuildMapPoints()
        rebuildMapLines()
        bump()
    }
}

fun LineOfSightViewModel.zoomToShowBothPoints() {
    val a = pointA?.coordinate ?: return
    val b = pointB?.coordinate ?: return
    listOf(a, b).boundingRegion()?.let { setCameraRegion(it) }
}

fun LineOfSightViewModel.consumeCameraTarget(version: Int = cameraTargetVersion) {
    if (version != cameraTargetVersion) return
    cameraTarget = null
}

fun LineOfSightViewModel.frameOnUser(coordinate: LatLng) {
    setCameraRegion(userLocateCameraRegion(coordinate))
}

internal fun LineOfSightViewModel.setCameraRegion(region: MapCameraRegion) {
    outlierNotice = null
    cameraRegion = region
    cameraTarget = region
    cameraTargetVersion++
    bump()
}

fun LineOfSightViewModel.acceptUserCameraRegion(region: MapCameraRegion) {
    outlierNotice = null
    cameraRegion = region
    hasUserAdjustedCamera = true
    bump()
}

fun LineOfSightViewModel.showAllFromOutlierNotice() {
    val notice = outlierNotice ?: return
    setCameraRegion(notice.fullRegion)
}

fun LineOfSightViewModel.dismissOutlierNotice() {
    if (outlierNotice == null) return
    outlierNotice = null
    bump()
}

internal fun LineOfSightViewModel.applyInitialRepeaterCameraFitIfNeeded() {
    if (hasUserAdjustedCamera || cameraTargetVersion > 0) {
        hasAppliedInitialCameraFit = true
        return
    }
    if (hasAppliedInitialCameraFit || repeatersWithLocation.isEmpty()) return
    hasAppliedInitialCameraFit = true
    centerOnAllRepeaters()
}

fun LineOfSightViewModel.restoreCameraAfterMapRecreation() {
    cameraRegion?.let { setCameraRegion(it) }
}

const val ADDITIONAL_HEIGHT_MIN_M = 0.0
const val ADDITIONAL_HEIGHT_MAX_M = 200.0
const val ADDITIONAL_HEIGHT_STEP_M = 1.0

const val ADDITIONAL_HEIGHT_STEP_IMPERIAL_M = 0.3048

fun clampAdditionalHeightMeters(meters: Double): Double =
    meters.coerceIn(ADDITIONAL_HEIGHT_MIN_M, ADDITIONAL_HEIGHT_MAX_M)

fun additionalHeightStepMeters(system: MeasurementSystem): Double =
    if (system == MeasurementSystem.IMPERIAL) ADDITIONAL_HEIGHT_STEP_IMPERIAL_M else ADDITIONAL_HEIGHT_STEP_M

fun formatLosHeightMeters(
    meters: Double,
    system: MeasurementSystem,
    symbols: LocalizedLengthSymbols = LocalizedLengthSymbols.LATIN,
): String {
    val converted = LPPSensorType.ALTITUDE.convertedValue(meters, system)
    val unit = LPPSensorType.ALTITUDE.localizedUnitSymbol(system, symbols)
    val digits = LPPSensorType.ALTITUDE.convertedFractionLength(system)
    return "${formatFixed(converted, digits)} $unit"
}

fun formatLosDistanceMeters(
    meters: Double,
    system: MeasurementSystem,
    symbols: LocalizedLengthSymbols = LocalizedLengthSymbols.LATIN,
): String = formatRoadDistanceMeters(meters, system, symbols)

const val REPEATER_DRAG_HINT_MS = 5_000L

fun shouldShowRepeaterDragHint(hadRepeater: Boolean, repeaterOnPath: Boolean, hasSeenHint: Boolean): Boolean =
    !hadRepeater && repeaterOnPath && !hasSeenHint

internal fun LineOfSightViewModel.reportMissingTerrain() {
    isAnalyzing = false
    profileSamples = emptyList()
    profileSamplesRb = emptyList()
    analysisStatus = LosAnalysisStatus.Error(LosAnalysisFailure.NoData)
    rebuildMapPoints()
    rebuildMapLines()
    bump()
}

fun LineOfSightViewModel.elevationAt(pathFraction: Double): Double? {
    val indices = interpolationIndices(pathFraction) ?: return null
    val lower = elevationProfile[indices.lower].elevation
    val upper = elevationProfile[indices.upper].elevation
    return lower + indices.t * (upper - lower)
}

fun LineOfSightViewModel.coordinateAt(pathFraction: Double): LatLng? {
    val indices = interpolationIndices(pathFraction) ?: return null
    val lower = elevationProfile[indices.lower].coordinate
    val upper = elevationProfile[indices.upper].coordinate
    val coordinate = RFCalculator.interpolateCoordinate(
        GeoCoordinate(lower.latitude, lower.longitude),
        GeoCoordinate(upper.latitude, upper.longitude),
        indices.t,
    ) ?: return null
    return LatLng(coordinate.latitude, coordinate.longitude)
}

internal fun LineOfSightViewModel.rebuildMapPoints() {
    val points = mutableListOf<MapPoint>()
    points += buildRepeaterMapPoints()
    points += buildEndpointMapPoints()
    repeaterPoint?.let { target ->
        points += MapPoint(
            id = repeaterTargetMapId,
            coordinate = target.coordinate,
            pinStyle = PinStyle.CROSSHAIR,
            label = null,
            isClusterable = false,
        )
    }
    points += buildObstructionMapPoints()
    mapPoints = points
}

internal fun LineOfSightViewModel.buildRepeaterMapPoints(): List<MapPoint> {
    val aId = pointA?.contact?.id
    val bId = pointB?.contact?.id
    return repeatersWithLocation.map { repeater ->
        val selectedAs = when (repeater.id) {
            aId -> LosPointId.POINT_A
            bId -> LosPointId.POINT_B
            else -> null
        }
        val style = when (selectedAs) {
            LosPointId.POINT_A -> PinStyle.REPEATER_RING_BLUE
            LosPointId.POINT_B -> PinStyle.REPEATER_RING_GREEN
            else -> PinStyle.REPEATER
        }
        MapPoint(
            id = repeater.id.value,
            coordinate = LatLng(repeater.latitude, repeater.longitude),
            pinStyle = style,
            label = if (showLabels) repeater.displayName else null,
            isClusterable = selectedAs == null,
        )
    }
}

internal fun LineOfSightViewModel.buildEndpointMapPoints(): List<MapPoint> {
    val points = mutableListOf<MapPoint>()
    val a = pointA
    if (a != null && a.contact == null) {
        points += MapPoint(
            id = pointAMapId,
            coordinate = a.coordinate,
            pinStyle = PinStyle.POINT_A,
            label = null,
            isClusterable = false,
        )
    }
    val b = pointB
    if (b != null && b.contact == null) {
        points += MapPoint(
            id = pointBMapId,
            coordinate = b.coordinate,
            pinStyle = PinStyle.POINT_B,
            label = null,
            isClusterable = false,
        )
    }
    return points
}

internal fun LineOfSightViewModel.buildObstructionMapPoints(): List<MapPoint> {
    if (repeaterPoint != null) return emptyList()
    val result = (analysisStatus as? LosAnalysisStatus.Result)?.value ?: return emptyList()
    if (result.clearanceStatus == one.meshcore.rf.ClearanceStatus.Clear) return emptyList()
    if (result.distanceMeters <= 0) return emptyList()
    return result.peakObstructionPerRegion.mapNotNull { obstruction ->
        val fraction = obstruction.distanceFromAMeters / result.distanceMeters
        val coordinate = coordinateAt(fraction) ?: return@mapNotNull null
        MapPoint(
            id = "obs-${obstruction.distanceFromAMeters}",
            coordinate = coordinate,
            pinStyle = PinStyle.OBSTRUCTION,
            label = null,
            isClusterable = false,
        )
    }
}

internal fun LineOfSightViewModel.rebuildMapLines() {
    val a = pointA?.coordinate
    val b = pointB?.coordinate
    if (a == null || b == null) {
        mapLines = emptyList()
        return
    }
    val activeOpacity = LineOfSightViewModel.LINE_ACTIVE_OPACITY
    val dimOpacity = LineOfSightViewModel.LINE_DIM_OPACITY
    val r = repeaterPoint?.coordinate
    mapLines = if (r != null) {
        val opacityAr = if (relocatingPoint == LosPointId.POINT_A) dimOpacity else activeOpacity
        val opacityRb = if (relocatingPoint == LosPointId.POINT_B) dimOpacity else activeOpacity
        val repDim = relocatingPoint == LosPointId.REPEATER
        listOf(
            MapLine(
                id = "los-ar",
                coordinates = listOf(a, r),
                style = LineStyle.LOS,
                opacity = if (repDim) dimOpacity else opacityAr,
            ),
            MapLine(
                id = "los-rb",
                coordinates = listOf(r, b),
                style = LineStyle.LOS,
                opacity = if (repDim) dimOpacity else opacityRb,
            ),
        )
    } else {
        val opacity = if (relocatingPoint != null) dimOpacity else activeOpacity
        listOf(
            MapLine(
                id = "los-ab",
                coordinates = listOf(a, b),
                style = LineStyle.LOS,
                opacity = opacity,
            ),
        )
    }
}

fun terrainNiceStep(range: Double, targetDivisions: Int): Double =
    niceAxisStep(range = range, targetDivisions = targetDivisions, includeTwoAndHalf = true)

fun terrainTickValues(lower: Double, upper: Double, step: Double): List<Double> =
    linearAxisTicks(lower = lower, upper = upper, step = step)

fun terrainElevationTickLabel(meters: Double, isLast: Boolean): String {
    val number = meters.toInt().toString()
    return if (isLast) "$number m" else number
}

fun terrainDistanceTickLabel(meters: Double, stepMeters: Double, isLast: Boolean): String {
    val km = meters / METERS_PER_KM
    val wholeKm = stepMeters >= METERS_PER_KM && abs(km - km.toInt()) < WHOLE_KM_EPSILON
    val number = if (wholeKm) km.toInt().toString() else oneDecimalKm(km)
    return if (isLast) "$number km" else number
}

private fun oneDecimalKm(km: Double): String {
    val scaled = (km * ONE_DECIMAL_SCALE).roundToInt() / ONE_DECIMAL_SCALE
    return scaled.toString()
}

private const val METERS_PER_KM = 1000.0
private const val ONE_DECIMAL_SCALE = 10.0
private const val WHOLE_KM_EPSILON = 1e-9

fun LineOfSightViewModel.seedDeviceFrequency(deviceFrequencyKHz: Long?) {
    if (!hasSeededFrequency && deviceFrequencyKHz != null && deviceFrequencyKHz > 0) {
        setFrequencyMHz(deviceFrequencyKHz.toDouble() / LineOfSightViewModel.KHZ_PER_MHZ)
    }
}

internal suspend fun LineOfSightViewModel.fetchElevationForPointA() {
    fetchPointElevation(read = { pointA }, write = { pointA = it })
}

internal suspend fun LineOfSightViewModel.fetchElevationForPointB() {
    fetchPointElevation(read = { pointB }, write = { pointB = it })
}

private suspend fun LineOfSightViewModel.fetchPointElevation(
    read: () -> LosSelectedPoint?,
    write: (LosSelectedPoint) -> Unit,
) {
    val coordinate = read()?.coordinate ?: return
    val elevation = fetchElevationOrNull(coordinate)
    currentCoroutineContext().ensureActive()
    val current = read() ?: return
    if (!LineOfSightViewModel.sameCoordinate(current.coordinate, coordinate)) return
    if (elevation != null) {
        write(current.copy(groundElevation = elevation, elevationFetchFailed = false))
    } else {
        write(current.copy(groundElevation = null, elevationFetchFailed = true))
    }
    elevationFetchFailed = pointA?.elevationFetchFailed == true || pointB?.elevationFetchFailed == true
    bump()
}

internal suspend fun LineOfSightViewModel.fetchElevationOrNull(coordinate: LatLng): Double? {
    val service = elevationService ?: return null
    val caller = currentCoroutineContext()
    val elevation = runExceptionFallback({
        caller.ensureActive()
        null
    }) {
        service.fetchElevation(coordinate)
    }
    currentCoroutineContext().ensureActive()
    return elevation
}

internal suspend fun LineOfSightViewModel.fetchPathProfile(from: LatLng, to: LatLng): List<ElevationSample> {
    val service = elevationService ?: throw ElevationServiceError.NoData
    val distance = RFCalculator.distance(
        GeoCoordinate(from.latitude, from.longitude),
        GeoCoordinate(to.latitude, to.longitude),
    )
    val sampleCount = ElevationService.optimalSampleCount(distance)
    val path = ElevationService.sampleCoordinates(from, to, sampleCount)
    val elevations = service.fetchElevations(path)
    currentCoroutineContext().ensureActive()
    return terrainProfileFromMapSamples(elevations)
}

@Immutable
internal data class RelayAnalysisRequest(
    val profileAr: List<ElevationSample>,
    val profileRb: List<ElevationSample>,
    val pointAHeight: Double,
    val repeaterHeight: Double,
    val pointBHeight: Double,
    val frequencyMHz: Double,
    val refractionK: Double,
)

internal enum class RelayLeg {
    TO_REPEATER,
    FROM_REPEATER,
}

@Immutable
internal data class RelaySegment(val analysis: SegmentAnalysisResult, val samples: List<ProfileSample>)

internal fun RelayAnalysisRequest.relaySegment(leg: RelayLeg): RelaySegment {
    val toRepeater = leg == RelayLeg.TO_REPEATER
    val profile = if (toRepeater) profileAr else profileRb
    val startHeight = if (toRepeater) pointAHeight else repeaterHeight
    val endHeight = if (toRepeater) repeaterHeight else pointBHeight
    val result = RFCalculator.analyzePathSegment(
        elevationProfile = profile,
        startHeightMeters = startHeight,
        endHeightMeters = endHeight,
        frequencyMHz = frequencyMHz,
        refractionK = refractionK,
    )
    return RelaySegment(
        analysis = SegmentAnalysisResult(
            startLabel = if (toRepeater) "A" else "R",
            endLabel = if (toRepeater) "R" else "B",
            clearanceStatus = result.clearanceStatus,
            distanceMeters = result.distanceMeters,
            worstClearancePercent = result.worstClearancePercent,
        ),
        samples = FresnelZoneRenderer.buildProfileSamples(
            elevationProfile = profile,
            pointAHeight = startHeight,
            pointBHeight = endHeight,
            frequencyMHz = frequencyMHz,
            refractionK = refractionK,
        ),
    )
}
