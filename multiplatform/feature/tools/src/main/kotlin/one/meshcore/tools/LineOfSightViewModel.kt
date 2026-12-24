package one.meshcore.tools

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactStore
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.contact.hasLocation
import one.meshcore.map.ElevationService
import one.meshcore.map.ElevationServiceError
import one.meshcore.map.LatLng
import one.meshcore.map.MapCameraFit
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapLine
import one.meshcore.map.MapPoint
import one.meshcore.map.ui.MapOutlierNotice
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rf.ElevationSample
import one.meshcore.rf.PathAnalysisResult
import one.meshcore.rf.ProfileSample
import one.meshcore.rf.RelayPathAnalysisResult
import one.meshcore.runReportingException
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import kotlin.math.abs

@Immutable
data class LineOfSightUiState(
    val pointA: LosSelectedPoint? = null,
    val pointB: LosSelectedPoint? = null,
    val repeaterPoint: LosRepeaterPoint? = null,
    val relocatingPoint: LosPointId? = null,
    val frequencyMHz: Double = DEFAULT_FREQUENCY_MHZ,
    val refractionK: Double = DEFAULT_REFRACTION_K,
    val showLabels: Boolean = true,
    val mapPoints: List<MapPoint> = emptyList(),
    val mapLines: List<MapLine> = emptyList(),
    val cameraRegion: MapCameraRegion? = null,
    val cameraTargetVersion: Int = 0,
    val cameraTarget: MapCameraRegion? = null,
    val outlierNotice: MapOutlierNotice? = null,
    val repeatersWithLocation: List<ContactDto> = emptyList(),
    val analysisStatus: LosAnalysisStatus = LosAnalysisStatus.Idle,
    val isAnalyzing: Boolean = false,
    val elevationProfile: List<ElevationSample> = emptyList(),
    val profileSamples: List<ProfileSample> = emptyList(),
    val profileSamplesRb: List<ProfileSample> = emptyList(),
    val elevationProfileAr: List<ElevationSample> = emptyList(),
    val elevationProfileRb: List<ElevationSample> = emptyList(),
    val elevationFetchFailed: Boolean = false,
    val canAnalyze: Boolean = false,
    val shouldShowRepeaterPlaceholder: Boolean = false,
    val shouldShowRepeaterRow: Boolean = false,
    val terrainElevationProfile: List<ElevationSample> = emptyList(),
    val terrainProfileSamples: List<ProfileSample> = emptyList(),
)

@ContributesIntoMap(AppScope::class)
@ViewModelKey
class LineOfSightViewModel private constructor(
    private val elevationServiceProvider: () -> ElevationService?,
    internal val fetchContacts: suspend (Uuid) -> List<ContactDto>,
    internal var radioIdProvider: () -> Uuid?,
    internal val radioLocationProvider: () -> LatLng? = { null },
) : ViewModel() {
    val scope: CoroutineScope get() = viewModelScope

    internal val elevationService: ElevationService?
        get() = elevationServiceProvider()

    @Inject
    constructor(
        elevationService: Lazy<ElevationService>,
        activePartition: ActivePartitionTracker,
        contactStore: ContactStore,
        activeDeviceSettings: ActiveDeviceSettings,
    ) : this(
        elevationServiceProvider = { elevationService.value },
        fetchContacts = { radio ->
            val contacts = contactStore.fetchContacts(radio)
            if (radio != activePartition.currentRadioId()) {
                throw CancellationException("Line of Sight contact owner replaced")
            }
            contacts
        },
        radioIdProvider = { activePartition.currentRadioId() },
        radioLocationProvider = {
            activeDeviceSettings.location
                ?.takeIf { it.hasLocation }
                ?.let { LatLng(it.latitude, it.longitude) }
        },
    )

    constructor(
        elevationService: ElevationService? = null,
        fetchContacts: suspend (Uuid) -> List<ContactDto> = { emptyList() },
        radioIdProvider: () -> Uuid? = { null },
        radioLocationProvider: () -> LatLng? = { null },
    ) : this(
        elevationServiceProvider = { elevationService },
        fetchContacts = fetchContacts,
        radioIdProvider = radioIdProvider,
        radioLocationProvider = radioLocationProvider,
    )
    val pointAMapId: String = "los-point-a"
    val pointBMapId: String = "los-point-b"
    val repeaterTargetMapId: String = "los-repeater-target"

    var pointA: LosSelectedPoint? = null
        internal set
    var pointB: LosSelectedPoint? = null
        internal set
    var repeaterPoint: LosRepeaterPoint? = null
    var relocatingPoint: LosPointId? = null
        set(value) {
            field = value
            rebuildMapLines()
            bump()
        }

    var frequencyMHz: Double = DEFAULT_FREQUENCY_MHZ
        internal set
    var refractionK: Double = DEFAULT_REFRACTION_K
        internal set

    var showLabels: Boolean = true
        set(value) {
            field = value
            rebuildMapPoints()
            bump()
        }

    var mapPoints: List<MapPoint> = emptyList()
        internal set
    var mapLines: List<MapLine> = emptyList()
        internal set
    var cameraRegion: MapCameraRegion? = null
        internal set
    var cameraTargetVersion: Int = 0
        internal set
    internal var hasUserAdjustedCamera = false
    internal var hasAppliedInitialCameraFit = false
    internal var hasSeededFrequency = false
    internal var repeaterCatalogRadioId: Uuid? = null
    internal var repeaterLoadGeneration = 0L
    var cameraTarget: MapCameraRegion? = null
        internal set
    var outlierNotice: MapOutlierNotice? = null
        internal set
    var shouldAutoZoomOnNextResult: Boolean = false

    var repeatersWithLocation: List<ContactDto> = emptyList()
        internal set

    var analysisStatus: LosAnalysisStatus = LosAnalysisStatus.Idle
        internal set
    var isAnalyzing: Boolean = false
        internal set
    var elevationProfile: List<ElevationSample> = emptyList()
        internal set
    var profileSamples: List<ProfileSample> = emptyList()
        internal set
    var profileSamplesRb: List<ProfileSample> = emptyList()
        internal set
    var elevationProfileAr: List<ElevationSample> = emptyList()
        internal set
    var elevationProfileRb: List<ElevationSample> = emptyList()
        internal set
    var elevationFetchFailed: Boolean = false
        internal set

    private val _uiState = MutableStateFlow(LineOfSightUiState())
    val uiState: StateFlow<LineOfSightUiState> = _uiState.asStateFlow()

    internal var analysisJob: Job? = null
    internal var pointAElevationJob: Job? = null
    internal var pointBElevationJob: Job? = null
    internal var repeaterElevationJob: Job? = null
    internal var repeaterLoadJob: Job? = null

    fun close() {
        repeaterLoadGeneration++
        analysisJob?.cancel()
        pointAElevationJob?.cancel()
        pointBElevationJob?.cancel()
        repeaterElevationJob?.cancel()
        repeaterLoadJob?.cancel()
        analysisJob = null
        pointAElevationJob = null
        pointBElevationJob = null
        repeaterElevationJob = null
        repeaterLoadJob = null
    }

    override fun onCleared() {
        close()
        super.onCleared()
    }

    val canAnalyze: Boolean
        get() = pointA?.groundElevation != null && pointB?.groundElevation != null

    val shouldShowRepeaterPlaceholder: Boolean
        get() {
            val result = (analysisStatus as? LosAnalysisStatus.Result)?.value ?: return false
            return result.clearanceStatus != one.meshcore.rf.ClearanceStatus.Clear &&
                result.obstructionPoints.isNotEmpty()
        }

    val shouldShowRepeaterRow: Boolean
        get() = repeaterPoint != null || shouldShowRepeaterPlaceholder

    val terrainElevationProfile: List<ElevationSample>
        get() {
            val repeater = repeaterPoint
            if (repeater == null || repeater.isOnPath) return elevationProfile
            if (elevationProfileAr.isEmpty() || elevationProfileRb.isEmpty()) return elevationProfile
            return elevationProfileAr + elevationProfileRb.drop(1)
        }

    val terrainProfileSamples: List<ProfileSample>
        get() {
            if (profileSamples.isEmpty() || profileSamplesRb.isEmpty()) return profileSamples
            return profileSamples + profileSamplesRb.drop(1)
        }

    internal data class Interpolation(val lower: Int, val upper: Int, val t: Double)

    internal fun interpolationIndices(pathFraction: Double): Interpolation? {
        if (elevationProfile.size < 2) return null
        val clamped = pathFraction.coerceIn(0.0, 1.0)
        val index = clamped * (elevationProfile.size - 1)
        val lower = index.toInt()
        val upper = minOf(lower + 1, elevationProfile.size - 1)
        val t = index - lower
        return Interpolation(lower, upper, t)
    }

    fun bump() {
        _uiState.value = LineOfSightUiState(
            pointA = pointA,
            pointB = pointB,
            repeaterPoint = repeaterPoint,
            relocatingPoint = relocatingPoint,
            frequencyMHz = frequencyMHz,
            refractionK = refractionK,
            showLabels = showLabels,
            mapPoints = mapPoints,
            mapLines = mapLines,
            cameraRegion = cameraRegion,
            cameraTargetVersion = cameraTargetVersion,
            cameraTarget = cameraTarget,
            outlierNotice = outlierNotice,
            repeatersWithLocation = repeatersWithLocation,
            analysisStatus = analysisStatus,
            isAnalyzing = isAnalyzing,
            elevationProfile = elevationProfile,
            profileSamples = profileSamples,
            profileSamplesRb = profileSamplesRb,
            elevationProfileAr = elevationProfileAr,
            elevationProfileRb = elevationProfileRb,
            elevationFetchFailed = elevationFetchFailed,
            canAnalyze = canAnalyze,
            shouldShowRepeaterPlaceholder = shouldShowRepeaterPlaceholder,
            shouldShowRepeaterRow = shouldShowRepeaterRow,
            terrainElevationProfile = terrainElevationProfile,
            terrainProfileSamples = terrainProfileSamples,
        )
    }

    companion object {
        internal const val KHZ_PER_MHZ = 1000.0
        internal const val LINE_ACTIVE_OPACITY = 0.7
        internal const val LINE_DIM_OPACITY = 0.3
        internal const val COORD_EPSILON = 1e-9

        internal fun sameCoordinate(a: LatLng, b: LatLng): Boolean = abs(a.latitude - b.latitude) < COORD_EPSILON &&
            abs(a.longitude - b.longitude) < COORD_EPSILON
    }
}

enum class LosPointId {
    POINT_A,
    POINT_B,
    REPEATER,
}

data class LosSelectedPoint(
    val coordinate: LatLng,
    val contact: ContactDto? = null,
    val groundElevation: Double? = null,
    val additionalHeight: Double = DEFAULT_POINT_ADDITIONAL_HEIGHT_M,
    val elevationFetchFailed: Boolean = false,
) {
    val totalHeight: Double?
        get() = groundElevation?.let { it + additionalHeight }

    val isLoadingElevation: Boolean
        get() = groundElevation == null && !elevationFetchFailed

    fun displayName(droppedPinLabel: String): String = contact?.displayName ?: droppedPinLabel
}

data class LosRepeaterPoint(
    val coordinate: LatLng,
    val groundElevation: Double? = null,
    val additionalHeight: Double = DEFAULT_REPEATER_ADDITIONAL_HEIGHT_M,
    val isOnPath: Boolean = true,
    val pathFraction: Double = DEFAULT_REPEATER_PATH_FRACTION,
    val elevationFetchFailed: Boolean = false,
)

@Immutable
sealed class LosAnalysisStatus {
    data object Idle : LosAnalysisStatus()

    @Immutable
    data class Result(val value: PathAnalysisResult) : LosAnalysisStatus()

    @Immutable
    data class RelayResult(val value: RelayPathAnalysisResult) : LosAnalysisStatus()

    data class Error(val failure: LosAnalysisFailure) : LosAnalysisStatus()
}

sealed interface LosAnalysisFailure {
    data class NetworkError(val reason: String) : LosAnalysisFailure

    data object InvalidResponse : LosAnalysisFailure

    data class ApiError(val detail: String) : LosAnalysisFailure

    data object NoData : LosAnalysisFailure

    data object RateLimited : LosAnalysisFailure

    data class Unknown(val detail: String) : LosAnalysisFailure
}

internal fun losAnalysisFailure(error: Throwable): LosAnalysisFailure = when (error) {
    is ElevationServiceError.NetworkError -> LosAnalysisFailure.NetworkError(error.reason)
    is ElevationServiceError.ApiError -> LosAnalysisFailure.ApiError(error.detail)
    ElevationServiceError.InvalidResponse -> LosAnalysisFailure.InvalidResponse
    ElevationServiceError.NoData -> LosAnalysisFailure.NoData
    ElevationServiceError.RateLimited -> LosAnalysisFailure.RateLimited
    else -> LosAnalysisFailure.Unknown(error.message ?: error.toString())
}

const val DEFAULT_POINT_ADDITIONAL_HEIGHT_M = 7.0
const val DEFAULT_REPEATER_ADDITIONAL_HEIGHT_M = 10.0
const val DEFAULT_REPEATER_PATH_FRACTION = 0.5

const val PATH_FRACTION_MIN = 0.05
const val PATH_FRACTION_MAX = 0.95

fun pathFractionFromChartX(x: Float, width: Float): Double {
    if (width <= 0f) return PATH_FRACTION_MIN
    return (x / width).toDouble().coerceIn(PATH_FRACTION_MIN, PATH_FRACTION_MAX)
}

fun interpolateProfileAtFraction(samples: List<ProfileSample>, fraction: Double): ProfileSample? {
    if (samples.size < 2) return null
    val clamped = fraction.coerceIn(0.0, 1.0)
    val index = clamped * samples.lastIndex
    val lo = index.toInt().coerceIn(0, samples.lastIndex - 1)
    val hi = lo + 1
    val t = index - lo
    fun lerp(a: Double, b: Double) = a + (b - a) * t
    val start = samples[lo]
    val end = samples[hi]
    return ProfileSample(
        x = lerp(start.x, end.x),
        yTerrain = lerp(start.yTerrain, end.yTerrain),
        yLos = lerp(start.yLos, end.yLos),
        fresnelRadius = lerp(start.fresnelRadius, end.fresnelRadius),
    )
}

fun repeaterVisualizationPathFraction(
    repeater: LosRepeaterPoint?,
    elevationProfileAr: List<ElevationSample>,
    elevationProfileRb: List<ElevationSample>,
): Double? {
    if (repeater == null) return null
    if (repeater.isOnPath) return repeater.pathFraction
    val arLast = elevationProfileAr.lastOrNull() ?: return null
    val rbLast = elevationProfileRb.lastOrNull() ?: return null
    if (rbLast.distanceFromAMeters <= 0.0) return null
    return arLast.distanceFromAMeters / rbLast.distanceFromAMeters
}

fun terrainProfileEndpointSamples(samples: List<ProfileSample>): Pair<ProfileSample, ProfileSample>? {
    if (samples.size < 2) return null
    return samples.first() to samples.last()
}

fun offPathSegmentArDistanceMeters(repeater: LosRepeaterPoint?, analysisStatus: LosAnalysisStatus): Double? {
    if (repeater == null || repeater.isOnPath) return null
    val result = analysisStatus as? LosAnalysisStatus.RelayResult ?: return null
    return result.value.segmentAR.distanceMeters
}

const val DEFAULT_FREQUENCY_MHZ = 906.0
const val DEFAULT_REFRACTION_K = 4.0 / 3.0

fun LineOfSightViewModel.selectPoint(at: LatLng, from: ContactDto? = null) {
    when {
        pointA == null -> setPointA(at, from)
        pointB == null -> setPointB(at, from)
        else -> setPointB(at, from)
    }
}

fun LineOfSightViewModel.setPointA(coordinate: LatLng, contact: ContactDto? = null) {
    pointAElevationJob?.cancel()
    pointA = LosSelectedPoint(coordinate = coordinate, contact = contact, groundElevation = null)
    invalidateAnalysis()
    rebuildMapPoints()
    rebuildMapLines()
    bump()
    pointAElevationJob = scope.launch { fetchElevationForPointA() }
}

fun LineOfSightViewModel.setPointB(coordinate: LatLng, contact: ContactDto? = null) {
    val a = pointA
    if (a != null && LineOfSightViewModel.sameCoordinate(a.coordinate, coordinate)) return
    pointBElevationJob?.cancel()
    pointB = LosSelectedPoint(coordinate = coordinate, contact = contact, groundElevation = null)
    invalidateAnalysis()
    rebuildMapPoints()
    rebuildMapLines()
    bump()
    pointBElevationJob = scope.launch { fetchElevationForPointB() }
}

fun LineOfSightViewModel.retryPointElevation(forPoint: LosPointId) {
    when (forPoint) {
        LosPointId.POINT_A -> {
            val current = pointA ?: return
            if (current.groundElevation != null) return
            pointAElevationJob?.cancel()
            pointA = current.copy(elevationFetchFailed = false)
            elevationFetchFailed = pointB?.elevationFetchFailed == true
            bump()
            pointAElevationJob = scope.launch { fetchElevationForPointA() }
        }
        LosPointId.POINT_B -> {
            val current = pointB ?: return
            if (current.groundElevation != null) return
            pointBElevationJob?.cancel()
            pointB = current.copy(elevationFetchFailed = false)
            elevationFetchFailed = pointA?.elevationFetchFailed == true
            bump()
            pointBElevationJob = scope.launch { fetchElevationForPointB() }
        }
        LosPointId.REPEATER -> {
            val current = repeaterPoint ?: return
            if (current.isOnPath || current.groundElevation != null) return
            repeaterElevationJob?.cancel()
            repeaterPoint = current.copy(elevationFetchFailed = false)
            bump()
            val coordinate = current.coordinate
            repeaterElevationJob = scope.launch {
                val elev = fetchElevationOrNull(coordinate)
                val r = repeaterPoint ?: return@launch
                if (r.isOnPath || !LineOfSightViewModel.sameCoordinate(r.coordinate, coordinate)) return@launch
                repeaterPoint = if (elev != null) {
                    r.copy(groundElevation = elev, elevationFetchFailed = false)
                } else if (r.groundElevation == null) {
                    r.copy(elevationFetchFailed = true)
                } else {
                    r
                }
                bump()
            }
        }
    }
}

fun LineOfSightViewModel.retryFailedElevations() {
    if (pointA?.elevationFetchFailed == true) retryPointElevation(LosPointId.POINT_A)
    if (pointB?.elevationFetchFailed == true) retryPointElevation(LosPointId.POINT_B)
    if (repeaterPoint?.elevationFetchFailed == true) retryPointElevation(LosPointId.REPEATER)
}

fun LineOfSightViewModel.clearPointA() {
    pointAElevationJob?.cancel()
    pointA = null
    repeaterPoint = null
    invalidateAnalysis()
    rebuildMapPoints()
    rebuildMapLines()
    bump()
}

fun LineOfSightViewModel.clearPointB() {
    pointBElevationJob?.cancel()
    pointB = null
    repeaterPoint = null
    invalidateAnalysis()
    rebuildMapPoints()
    rebuildMapLines()
    bump()
}

fun LineOfSightViewModel.clear() {
    pointAElevationJob?.cancel()
    pointBElevationJob?.cancel()
    analysisJob?.cancel()
    repeaterElevationJob?.cancel()
    pointA = null
    pointB = null
    repeaterPoint = null
    elevationFetchFailed = false
    isAnalyzing = false
    analysisStatus = LosAnalysisStatus.Idle
    elevationProfile = emptyList()
    elevationProfileAr = emptyList()
    elevationProfileRb = emptyList()
    profileSamples = emptyList()
    profileSamplesRb = emptyList()
    rebuildMapPoints()
    rebuildMapLines()
    bump()
}

fun LineOfSightViewModel.updateAdditionalHeight(forPoint: LosPointId, meters: Double) {
    val clamped = clampAdditionalHeightMeters(meters)
    when (forPoint) {
        LosPointId.POINT_A -> {
            val p = pointA ?: return
            pointA = p.copy(additionalHeight = clamped)
            reanalyzeWithCachedProfileIfNeeded()
        }
        LosPointId.POINT_B -> {
            val p = pointB ?: return
            pointB = p.copy(additionalHeight = clamped)
            reanalyzeWithCachedProfileIfNeeded()
        }
        LosPointId.REPEATER -> updateRepeaterHeight(clamped)
    }
    rebuildMapPoints()
    bump()
}

fun LineOfSightViewModel.setFrequencyMHz(value: Double) {
    if (!value.isFinite() || value <= 0) return
    hasSeededFrequency = true
    if (value == frequencyMHz) return
    frequencyMHz = value
    reanalyzeWithCachedProfileIfNeeded()
    bump()
}

fun LineOfSightViewModel.setRefractionK(value: Double) {
    if (value <= 0 || value == refractionK) return
    refractionK = value
    reanalyzeWithCachedProfileIfNeeded()
    bump()
}

fun LineOfSightViewModel.toggleContact(contact: ContactDto) {
    val coordinate = LatLng(contact.latitude, contact.longitude)
    if (pointA?.contact?.id == contact.id) {
        clearPointA()
        return
    }
    if (pointB?.contact?.id == contact.id) {
        clearPointB()
        return
    }
    selectPoint(at = coordinate, from = contact)
}

fun LineOfSightViewModel.loadRepeaters() {
    val generation = ++repeaterLoadGeneration
    repeaterLoadJob?.cancel()
    repeaterLoadJob = null
    val radio = radioIdProvider() ?: return
    if (repeaterCatalogRadioId != null && repeaterCatalogRadioId != radio) {
        repeatersWithLocation = emptyList()
        rebuildMapPoints()
        bump()
    }
    repeaterCatalogRadioId = radio
    repeaterLoadJob = scope.launch {
        val caller = currentCoroutineContext()
        val contacts = runReportingException(onFailure = {
            caller.ensureActive()
            null
        }) {
            fetchContacts(radio)
        } ?: return@launch
        currentCoroutineContext().ensureActive()
        if (generation != repeaterLoadGeneration || radioIdProvider() != radio) return@launch
        repeatersWithLocation = contacts.filter { it.hasLocation && it.contactType == ContactType.REPEATER }
        rebuildMapPoints()
        applyInitialRepeaterCameraFitIfNeeded()
        bump()
    }
}

fun LineOfSightViewModel.addRepeater() {
    val result = (analysisStatus as? LosAnalysisStatus.Result)?.value ?: return
    val worst = result.worstObstructionPoint ?: return
    if (result.distanceMeters <= 0) return
    val pathFraction = (worst.distanceFromAMeters / result.distanceMeters)
        .coerceIn(PATH_FRACTION_MIN, PATH_FRACTION_MAX)
    val coordinate = coordinateAt(pathFraction) ?: return
    val elevation = elevationAt(pathFraction)
    repeaterPoint = LosRepeaterPoint(
        coordinate = coordinate,
        groundElevation = elevation,
        additionalHeight = DEFAULT_REPEATER_ADDITIONAL_HEIGHT_M,
        isOnPath = true,
        pathFraction = pathFraction,
    )
    rebuildMapPoints()
    rebuildMapLines()
    bump()
    analyzeWithRepeater()
}

fun LineOfSightViewModel.updateRepeaterPosition(pathFraction: Double) {
    val current = repeaterPoint ?: return
    if (!current.isOnPath) return
    val clamped = pathFraction.coerceIn(PATH_FRACTION_MIN, PATH_FRACTION_MAX)
    val coordinate = coordinateAt(clamped) ?: current.coordinate
    val elevation = elevationAt(clamped)
    repeaterPoint = current.copy(
        coordinate = coordinate,
        groundElevation = elevation,
        pathFraction = clamped,
    )
    rebuildMapPoints()
    rebuildMapLines()
    bump()
    analyzeWithRepeater()
}

fun LineOfSightViewModel.updateRepeaterHeight(meters: Double) {
    val current = repeaterPoint ?: return
    repeaterPoint = current.copy(additionalHeight = clampAdditionalHeightMeters(meters))
    bump()
    analyzeWithRepeater()
}

fun LineOfSightViewModel.setRepeaterOffPath(coordinate: LatLng) {
    val existingHeight = repeaterPoint?.additionalHeight ?: DEFAULT_REPEATER_ADDITIONAL_HEIGHT_M
    repeaterPoint = LosRepeaterPoint(
        coordinate = coordinate,
        groundElevation = null,
        additionalHeight = existingHeight,
        isOnPath = false,
        pathFraction = DEFAULT_REPEATER_PATH_FRACTION,
    )
    elevationProfileAr = emptyList()
    elevationProfileRb = emptyList()
    rebuildMapPoints()
    rebuildMapLines()
    bump()
    repeaterElevationJob?.cancel()
    repeaterElevationJob = scope.launch {
        val elev = fetchElevationOrNull(coordinate)
        val r = repeaterPoint ?: return@launch
        if (!LineOfSightViewModel.sameCoordinate(r.coordinate, coordinate)) return@launch
        repeaterPoint = if (elev != null) {
            r.copy(groundElevation = elev, elevationFetchFailed = false)
        } else if (r.groundElevation == null) {
            r.copy(elevationFetchFailed = true)
        } else {
            r
        }
        bump()
    }
}

fun LineOfSightViewModel.clearRepeater() {
    repeaterElevationJob?.cancel()
    repeaterPoint = null
    reanalyzeWithCachedProfileIfNeeded()
    rebuildMapPoints()
    rebuildMapLines()
    bump()
}

fun LineOfSightViewModel.centerOnAllRepeaters() {
    val coords = repeatersWithLocation.map { LatLng(it.latitude, it.longitude) }
    val anchor = when {
        pointA != null -> MapCameraFit.AnchorMode.Pinned(requireNotNull(pointA).coordinate)
        radioLocationProvider() != null -> MapCameraFit.AnchorMode.Soft(
            requireNotNull(radioLocationProvider()),
            includeInRegion = false,
        )
        else -> MapCameraFit.AnchorMode.None
    }
    val fit = MapCameraFit.fit(coords, anchor = anchor) ?: return
    setCameraRegion(fit.region)
    outlierNotice = MapOutlierNotice.fromFit(fit)
    bump()
}
