package one.meshcore.map

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import one.meshcore.runExceptionFallback
import kotlin.math.roundToLong

class MapSnapshotStore(private val renderer: MapSnapshotRendering? = null, private val scope: CoroutineScope? = null) {
    private data class StoreState(
        val imageBytes: Map<MapSnapshotRequest, ByteArray> = emptyMap(),
        val totalImageCostBytes: Int = 0,
        val failed: Set<MapSnapshotRequest> = emptySet(),
        val inFlight: Set<MapSnapshotRequest> = emptySet(),
        val readyWithoutImage: Set<MapSnapshotRequest> = emptySet(),
        val clearGeneration: Long = 0L,
    ) {
        fun isResolved(request: MapSnapshotRequest): Boolean =
            imageBytes.containsKey(request) || failed.contains(request) || readyWithoutImage.contains(request)
    }

    private data class TransitionResult<T>(val next: StoreState, val sideEffect: T)

    private val state = MutableStateFlow(StoreState())
    private val _resolutions = MutableSharedFlow<MapSnapshotRequest>(extraBufferCapacity = RESOLUTION_BUFFER)
    val resolutions: SharedFlow<MapSnapshotRequest> = _resolutions.asSharedFlow()
    private val renderSemaphore = Semaphore(MAX_CONCURRENT)
    private val snapshotRender = SnapshotRender()

    fun isResolved(request: MapSnapshotRequest): Boolean = state.value.isResolved(request)

    fun isReady(request: MapSnapshotRequest): Boolean {
        val current = state.value
        return current.imageBytes.containsKey(request) || current.readyWithoutImage.contains(request)
    }

    fun isFailed(request: MapSnapshotRequest): Boolean = state.value.failed.contains(request)

    fun imageBytes(request: MapSnapshotRequest): ByteArray? = state.value.imageBytes[request]

    fun request(request: MapSnapshotRequest) {
        val activeRenderer = renderer
        val activeScope = scope
        if (activeRenderer == null || activeScope == null) {
            val shouldMark = updateState { current ->
                if (current.isResolved(request) || current.inFlight.contains(request)) {
                    TransitionResult(current, false)
                } else {
                    TransitionResult(current.copy(inFlight = current.inFlight + request), true)
                }
            }
            if (shouldMark) markReady(request)
            return
        }
        val generationAtStart = updateState { current ->
            if (current.isResolved(request) || current.inFlight.contains(request)) {
                TransitionResult(current, null)
            } else {
                TransitionResult(current.copy(inFlight = current.inFlight + request), current.clearGeneration)
            }
        } ?: return
        activeScope.launch {
            snapshotRender.perform(request, activeRenderer, generationAtStart)
        }
    }

    fun markReady(request: MapSnapshotRequest, bytes: ByteArray? = null) {
        markReadyWithGeneration(request, bytes, expectedGeneration = null)
    }

    private fun markReadyWithGeneration(request: MapSnapshotRequest, bytes: ByteArray?, expectedGeneration: Long?) {
        val (applied, evicted) = updateState { current ->
            if (expectedGeneration != null && current.clearGeneration != expectedGeneration) {
                return@updateState TransitionResult(current, false to emptyList<MapSnapshotRequest>())
            }
            val nextInFlight = current.inFlight - request
            val nextFailed = current.failed - request
            if (bytes != null) {
                val (nextImages, nextCost, dropped) = putBoundedImage(
                    current.imageBytes,
                    current.totalImageCostBytes,
                    request,
                    bytes,
                )
                TransitionResult(
                    current.copy(
                        imageBytes = nextImages,
                        totalImageCostBytes = nextCost,
                        failed = nextFailed,
                        inFlight = nextInFlight,
                        readyWithoutImage = current.readyWithoutImage - request,
                    ),
                    true to dropped,
                )
            } else {
                val existing = current.imageBytes[request]
                val nextImages = if (existing != null) current.imageBytes - request else current.imageBytes
                val nextCost = if (existing != null) {
                    current.totalImageCostBytes - existing.size
                } else {
                    current.totalImageCostBytes
                }
                val trimmedReady = if (request !in current.readyWithoutImage &&
                    current.readyWithoutImage.size >= CACHE_LIMIT
                ) {
                    current.readyWithoutImage.drop(1).toSet() + request
                } else {
                    current.readyWithoutImage + request
                }
                TransitionResult(
                    current.copy(
                        imageBytes = nextImages,
                        totalImageCostBytes = nextCost,
                        failed = nextFailed,
                        inFlight = nextInFlight,
                        readyWithoutImage = trimmedReady,
                    ),
                    true to emptyList<MapSnapshotRequest>(),
                )
            }
        }
        if (!applied) return
        _resolutions.tryEmit(request)
        evicted.forEach { _resolutions.tryEmit(it) }
    }

    fun markFailed(request: MapSnapshotRequest) {
        markFailedWithGeneration(request, expectedGeneration = null)
    }

    private fun markFailedWithGeneration(request: MapSnapshotRequest, expectedGeneration: Long?) {
        val applied = updateState { current ->
            if (expectedGeneration != null && current.clearGeneration != expectedGeneration) {
                return@updateState TransitionResult(current, false)
            }
            val existing = current.imageBytes[request]
            val nextImages = if (existing != null) current.imageBytes - request else current.imageBytes
            val nextCost = if (existing != null) {
                current.totalImageCostBytes - existing.size
            } else {
                current.totalImageCostBytes
            }
            val nextFailed = if (request !in current.failed && current.failed.size >= FAILED_LIMIT) {
                current.failed.drop(1).toSet() + request
            } else {
                current.failed + request
            }
            TransitionResult(
                current.copy(
                    imageBytes = nextImages,
                    totalImageCostBytes = nextCost,
                    failed = nextFailed,
                    inFlight = current.inFlight - request,
                    readyWithoutImage = current.readyWithoutImage - request,
                ),
                true,
            )
        }
        if (applied) _resolutions.tryEmit(request)
    }

    fun retry(request: MapSnapshotRequest) {
        val removed = updateState { current ->
            if (request !in current.failed) {
                TransitionResult(current, false)
            } else {
                TransitionResult(current.copy(failed = current.failed - request), true)
            }
        }
        if (removed) _resolutions.tryEmit(request)
    }

    fun clearFailures() {
        val cleared = updateState { current ->
            if (current.failed.isEmpty()) {
                TransitionResult(current, emptyList())
            } else {
                TransitionResult(current.copy(failed = emptySet()), current.failed.toList())
            }
        }
        for (request in cleared) {
            _resolutions.tryEmit(request)
        }
    }

    fun clear() {
        val toInvalidate = updateState { current ->
            val keys = buildSet {
                addAll(current.imageBytes.keys)
                addAll(current.failed)
                addAll(current.readyWithoutImage)
            }
            TransitionResult(
                StoreState(clearGeneration = current.clearGeneration + 1),
                keys,
            )
        }
        for (request in toInvalidate) {
            _resolutions.tryEmit(request)
        }
    }

    private inline fun <T> updateState(transform: (StoreState) -> TransitionResult<T>): T {
        while (true) {
            val current = state.value
            val result = transform(current)
            if (result.next === current || state.compareAndSet(current, result.next)) {
                return result.sideEffect
            }
        }
    }

    private inner class SnapshotRender {
        suspend fun perform(
            request: MapSnapshotRequest,
            activeRenderer: MapSnapshotRendering,
            generationAtStart: Long,
        ) {
            try {
                renderSemaphore.withPermit {
                    val bytes = runExceptionFallback({ null }) {
                        activeRenderer.render(request)
                    }
                    if (bytes != null) {
                        markReadyWithGeneration(request, bytes, generationAtStart)
                    } else {
                        markFailedWithGeneration(request, generationAtStart)
                    }
                }
            } finally {
                updateState { current ->
                    if (current.clearGeneration == generationAtStart && request in current.inFlight) {
                        TransitionResult(current.copy(inFlight = current.inFlight - request), Unit)
                    } else {
                        TransitionResult(current, Unit)
                    }
                }
            }
        }
    }

    private companion object {
        const val CACHE_LIMIT = 50
        const val CACHE_COST_LIMIT_BYTES = 12 * 1024 * 1024
        const val FAILED_LIMIT = 200
        const val RESOLUTION_BUFFER = 64
        const val MAX_CONCURRENT = 1

        private fun putBoundedImage(
            existingMap: Map<MapSnapshotRequest, ByteArray>,
            existingCost: Int,
            request: MapSnapshotRequest,
            bytes: ByteArray,
        ): Triple<Map<MapSnapshotRequest, ByteArray>, Int, List<MapSnapshotRequest>> {
            val mutable = LinkedHashMap<MapSnapshotRequest, ByteArray>(existingMap.size + 1)
            var cost = existingCost
            for ((key, value) in existingMap) {
                if (key == request) {
                    cost -= value.size
                } else {
                    mutable[key] = value
                }
            }
            mutable[request] = bytes
            cost += bytes.size
            val evicted = mutableListOf<MapSnapshotRequest>()
            val iterator = mutable.entries.iterator()
            while (mutable.size > 1 && shouldEvictOldest(mutable.size, cost) && iterator.hasNext()) {
                val eldest = iterator.next()
                iterator.remove()
                cost -= eldest.value.size
                evicted += eldest.key
            }
            return Triple(mutable, cost, evicted)
        }

        private fun shouldEvictOldest(size: Int, cost: Int): Boolean =
            size > CACHE_LIMIT || cost > CACHE_COST_LIMIT_BYTES
    }
}

fun shouldClearMapSnapshotFailures(wasOffline: Boolean, isOffline: Boolean): Boolean = wasOffline && !isOffline

object MapSnapshotLayout {
    const val WIDTH_PX = 250
    const val HEIGHT_PX = 150
    const val CORNER_RADIUS_DP = 12
    const val ZOOM_LEVEL = 14.0

    const val PIXEL_RATIO = 2f
}

fun interface MapSnapshotRendering {
    suspend fun render(request: MapSnapshotRequest): ByteArray?
}

data class MapSnapshotRequest(
    val latitude: Double,
    val longitude: Double,
    val isDark: Boolean,
    val isOffline: Boolean,
) {
    companion object {
        private const val COORDINATE_PRECISION = 100_000.0

        fun rounded(latitude: Double, longitude: Double, isDark: Boolean, isOffline: Boolean): MapSnapshotRequest =
            MapSnapshotRequest(
                latitude = roundCoord(latitude),
                longitude = roundCoord(longitude),
                isDark = if (isOffline) false else isDark,
                isOffline = isOffline,
            )

        private fun roundCoord(value: Double): Double {
            val rounded = (value * COORDINATE_PRECISION).roundToLong().toDouble() / COORDINATE_PRECISION
            // -0.0 equals 0.0 but hashes differently, which would split one cache slot in two.
            return if (rounded == 0.0) 0.0 else rounded
        }
    }
}

enum class MapStyleDisabledReason {
    REQUIRES_NETWORK,

    NO_OFFLINE_COVERAGE,
}

object MapStyleGate {
    fun isDisabled(style: MapStyleSelection, isNetworkAvailable: Boolean, hasOfflineCoverage: Boolean): Boolean =
        !isNetworkAvailable && (style.requiresNetwork || !hasOfflineCoverage)

    fun disabledReason(
        style: MapStyleSelection,
        isNetworkAvailable: Boolean,
        hasOfflineCoverage: Boolean,
    ): MapStyleDisabledReason? = when {
        !isDisabled(style, isNetworkAvailable, hasOfflineCoverage) -> null
        style.requiresNetwork -> MapStyleDisabledReason.REQUIRES_NETWORK
        else -> MapStyleDisabledReason.NO_OFFLINE_COVERAGE
    }
}

enum class MapStyleSelection(val rawValue: String) {
    STANDARD("standard"),
    SATELLITE("satellite"),
    TOPO("topo"),
    ;

    companion object {
        fun fromRaw(raw: String): MapStyleSelection? = entries.firstOrNull { it.rawValue == raw }
    }

    val requiresNetwork: Boolean
        get() = when (this) {
            STANDARD -> false
            SATELLITE -> true
            TOPO -> false
        }

    val offlineMapLayer: OfflineMapLayer
        get() = when (this) {
            STANDARD -> OfflineMapLayer.BASE
            SATELLITE -> OfflineMapLayer.BASE
            TOPO -> OfflineMapLayer.TOPO
        }

    fun usesDarkBasemap(isDarkMode: Boolean, isOffline: Boolean = false): Boolean =
        this == STANDARD && isDarkMode && !isOffline

    fun styleUrl(isDarkMode: Boolean, isOffline: Boolean = false): String {
        val useDark = isDarkMode && !isOffline
        return if (useDark) MapTileUrls.OPEN_FREE_MAP_DARK else MapTileUrls.OPEN_FREE_MAP_LIBERTY
    }
}

const val OFFLINE_SELECTION_PADDING_DP: Int = 40

fun paddedSelectionBounds(
    widthPx: Float,
    heightPx: Float,
    paddingPx: Float,
    project: (x: Float, y: Float) -> LatLng,
): CoordinateBounds? {
    if (widthPx <= paddingPx * 2f || heightPx <= paddingPx * 2f) return null
    val left = paddingPx
    val top = paddingPx
    val right = widthPx - paddingPx
    val bottom = heightPx - paddingPx
    val corners = listOf(
        project(left, bottom),
        project(right, bottom),
        project(right, top),
        project(left, top),
    )
    val center = project((left + right) / 2f, (top + bottom) / 2f)
    val unwound = corners.map { corner ->
        corner to longitudeRelativeTo(center.longitude, corner.longitude)
    }
    val south = corners.minOf { it.latitude }
    val north = corners.maxOf { it.latitude }
    val west = LatLng(south, unwound.minBy { it.second }.first.longitude).normalizedWorldLongitude()
    val east = LatLng(north, unwound.maxBy { it.second }.first.longitude).normalizedWorldLongitude()
    val box = CoordinateBounds(sw = west, ne = east)
    val cornersValid = corners.all { it.isValid } && center.isValid
    return if (cornersValid) box.downloadRegionOrNull() else null
}

private fun longitudeRelativeTo(origin: Double, longitude: Double): Double {
    val shifted = (longitude - origin + HALF_CIRCLE_DEG) % FULL_CIRCLE_DEG
    return (shifted + FULL_CIRCLE_DEG) % FULL_CIRCLE_DEG - HALF_CIRCLE_DEG
}

fun currentPaddedSelection(
    widthPx: Float,
    heightPx: Float,
    paddingPx: Float,
    project: (x: Float, y: Float) -> LatLng,
    last: CoordinateBounds?,
): CoordinateBounds? = try {
    paddedSelectionBounds(widthPx, heightPx, paddingPx, project)
} catch (error: CancellationException) {
    throw error
} catch (_: RuntimeException) {
    last
}

fun CoordinateBounds.downloadRegionOrNull(): CoordinateBounds? {
    if (!sw.isValid || !ne.isValid || ne.latitude <= sw.latitude) return null
    return if (longitudeSpanDegrees() > 0.0) this else null
}

private fun CoordinateBounds.longitudeSpanDegrees(): Double = if (ne.longitude < sw.longitude) {
    ne.longitude + FULL_CIRCLE_DEG - sw.longitude
} else {
    ne.longitude - sw.longitude
}

private const val FULL_CIRCLE_DEG = 360.0
private const val HALF_CIRCLE_DEG = 180.0
