package one.meshcore.map

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.tan

object OfflineMapDownloadEstimate {
    const val LARGE_DOWNLOAD_THRESHOLD_BYTES: Long = 500_000_000L

    const val DEFAULT_MIN_ZOOM: Int = 10

    const val SELECTION_INSET_FRACTION: Double = 0.12

    const val MIN_OFFLINE_SPAN_DEG: Double = 0.25

    const val DEFAULT_PICKER_SPAN_DEGREES: Double = 0.4

    val DEFAULT_PICKER_CAMERA: MapCameraRegion = MapCameraRegion(
        center = LatLng(latitude = 39.5, longitude = -98.35),
        spanLatDeg = DEFAULT_PICKER_SPAN_DEGREES,
        spanLonDeg = DEFAULT_PICKER_SPAN_DEGREES,
    )

    fun maxZoom(layer: OfflineMapLayer): Int = when (layer) {
        OfflineMapLayer.BASE -> OfflineMapTileDownloader.MAX_ZOOM_BASE.toInt()
        OfflineMapLayer.TOPO -> OfflineMapTileDownloader.MAX_ZOOM_BASE.toInt()
    }

    fun estimatedDownloadSize(
        bounds: CoordinateBounds,
        minZoom: Int = DEFAULT_MIN_ZOOM,
        maxZoom: Int = OfflineMapTileDownloader.MAX_ZOOM_BASE.toInt(),
    ): Long = offlineDownloadSummary(
        bounds = bounds,
        minZoom = minZoom.toDouble(),
        maxZoom = maxZoom.toDouble(),
    ).estimatedBytes

    fun selectionBounds(region: MapCameraRegion): CoordinateBounds? {
        if (!region.center.isValid) return null
        if (!region.spanLatDeg.isFinite() || !region.spanLonDeg.isFinite()) return null
        if (region.spanLatDeg <= 0.0 || region.spanLonDeg <= 0.0) return null
        val latInset = region.spanLatDeg * SELECTION_INSET_FRACTION
        val lonInset = region.spanLonDeg * SELECTION_INSET_FRACTION
        val halfLat = region.spanLatDeg / 2.0 - latInset
        val halfLon = region.spanLonDeg / 2.0 - lonInset
        if (halfLat <= 0.0 || halfLon <= 0.0) return null
        val swLat = (region.center.latitude - halfLat).coerceIn(MIN_LATITUDE, MAX_LATITUDE)
        val neLat = (region.center.latitude + halfLat).coerceIn(MIN_LATITUDE, MAX_LATITUDE)
        return CoordinateBounds(
            sw = LatLng(swLat, region.center.longitude - halfLon),
            ne = LatLng(neLat, region.center.longitude + halfLon),
        )
    }

    fun expandForDownload(region: MapCameraRegion): MapCameraRegion = region.copy(
        spanLatDeg = max(region.spanLatDeg, MIN_OFFLINE_SPAN_DEG),
        spanLonDeg = max(region.spanLonDeg, MIN_OFFLINE_SPAN_DEG),
    )

    fun expandBoundsForDownload(bounds: CoordinateBounds): CoordinateBounds? {
        val centerLat = (bounds.sw.latitude + bounds.ne.latitude) / 2.0
        val centerLon = (bounds.sw.longitude + bounds.ne.longitude) / 2.0
        val spanLat = max(abs(bounds.ne.latitude - bounds.sw.latitude), MIN_OFFLINE_SPAN_DEG)
        val spanLon = max(abs(bounds.ne.longitude - bounds.sw.longitude), MIN_OFFLINE_SPAN_DEG)
        return MapCameraRegion(
            center = LatLng(centerLat, centerLon),
            spanLatDeg = spanLat,
            spanLonDeg = spanLon,
        ).validatedBounds()
    }

    fun formatApproximateSize(bytes: Long): String {
        if (bytes < 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unitIndex = 0
        while (value >= SI_STEP && unitIndex < units.lastIndex) {
            value /= SI_STEP
            unitIndex++
        }
        return if (unitIndex == 0) {
            "$bytes B"
        } else {
            val tenths = (value * TENTHS_SCALE).toInt()
            val whole = tenths / TENTHS_SCALE
            val frac = tenths % TENTHS_SCALE
            if (frac == 0) {
                "$whole ${units[unitIndex]}"
            } else {
                "$whole.$frac ${units[unitIndex]}"
            }
        }
    }

    fun tileCountAtZoom(bounds: CoordinateBounds, z: Int): Long {
        if (z < 0) return 0L
        val n = (1 shl z).toDouble()
        val west = bounds.sw.longitude
        val east = if (bounds.ne.longitude < west) bounds.ne.longitude + LON_RANGE else bounds.ne.longitude
        val width = if (east - west > LON_RANGE) LON_RANGE else east - west
        val firstX = floor((west + LON_OFFSET) / LON_RANGE * n)
        val lastX = floor((west + width + LON_OFFSET) / LON_RANGE * n)
        val xSpan = lastX - firstX + 1.0
        val xCount = if (xSpan > n) n else xSpan
        val yMin = mercatorY(bounds.ne.latitude, n)
        val yMax = mercatorY(bounds.sw.latitude, n)
        val yCount = abs(yMax - yMin) + 1
        return xCount.toLong() * yCount.toLong()
    }

    private fun mercatorY(latitudeDeg: Double, n: Double): Int {
        val lat = latitudeDeg.coerceIn(-MERCATOR_LAT_LIMIT, MERCATOR_LAT_LIMIT)
        val latRad = lat * PI / DEGREES_HALF_CIRCLE
        val y = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
        // A pole sits past the last tile. Leaving that row unclamped counts a world copy twice.
        return floor(y).toInt().coerceIn(0, n.toInt() - 1)
    }

    private const val LON_OFFSET = 180.0
    private const val LON_RANGE = 360.0
    private const val DEGREES_HALF_CIRCLE = 180.0
    private const val MERCATOR_LAT_LIMIT = 85.05112878
    private const val SI_STEP = 1000.0
    private const val TENTHS_SCALE = 10
}

fun offlineRegionTileCount(bounds: CoordinateBounds, layers: Set<OfflineMapLayer>): Long = layers.sumOf { layer ->
    val minZoom = OfflineMapDownloadEstimate.DEFAULT_MIN_ZOOM
    val zoomCeiling = OfflineMapDownloadEstimate.maxZoom(layer)
    if (minZoom > zoomCeiling) {
        0L
    } else {
        (minZoom..zoomCeiling).sumOf { zoom -> OfflineMapDownloadEstimate.tileCountAtZoom(bounds, zoom) }
    }
}

fun buildOfflinePacks(
    name: String,
    layers: Set<OfflineMapLayer>,
    createdAtEpochSeconds: Long,
    options: OfflineMapDownloadOptions = defaultOfflineDownloadOptions(),
): List<OfflineMapPack> {
    val trimmed = name.trim()
    require(trimmed.isNotEmpty()) { "Region name must not be blank" }
    require(layers.isNotEmpty()) { "At least one layer is required" }
    val multi = layers.size > 1
    return layers.sortedBy { it.ordinal }.mapIndexed { index, layer ->
        val packName = if (multi) "$trimmed (${layer.rawValue})" else trimmed
        OfflineMapPack(
            id = OfflineMapPackRegistry.newPackId(packName, createdAtEpochSeconds + index),
            name = packName,
            layer = layer,
            createdAtEpochSeconds = createdAtEpochSeconds + index,
            completed = false,
            progress = 0.0,
            maximumZoom = options.baseMaximumZoom,
        )
    }
}

fun startConfirmedOfflinePacks(
    packs: List<OfflineMapPack>,
    bounds: CoordinateBounds,
    registry: OfflineMapPackRegistry,
    onStartDownload: (OfflineMapPack, CoordinateBounds) -> Unit,
) {
    packs.forEach { pack ->
        registry.upsert(pack)
        onStartDownload(pack, bounds)
    }
}

data class OfflineRegionDownload(
    val name: String,
    val layers: Set<OfflineMapLayer>,
    val bounds: CoordinateBounds,
    val createdAtEpochSeconds: Long,
    val availableBytes: Long? = null,
)

fun offlineDownloadStartLimit(bounds: CoordinateBounds, options: OfflineMapDownloadOptions): String? {
    val summary = offlineDownloadSummary(bounds, options)
    return if (summary.permitsDownload) null else OFFLINE_MAP_TILE_LIMIT_TOKEN
}

fun offlineDownloadDiskLimit(
    bounds: CoordinateBounds,
    options: OfflineMapDownloadOptions,
    availableBytes: Long?,
): String? {
    val summary = offlineDownloadSummary(bounds, options)
    return if (OfflineMapStorageGate.exceedsAvailableSpace(summary.estimatedBytes, availableBytes)) {
        OFFLINE_MAP_DISK_SPACE_TOKEN
    } else {
        null
    }
}

fun offlineOptionsForPack(pack: OfflineMapPack): OfflineMapDownloadOptions {
    val maximum = pack.maximumZoom ?: pack.layer.historicalMaximumZoom()
    return OfflineMapDownloadOptions(baseMaximumZoom = maximum)
}

fun confirmOfflineRegionDownload(
    download: OfflineRegionDownload,
    registry: OfflineMapPackRegistry,
    onError: (String) -> Unit,
    onStartDownload: (OfflineMapPack, CoordinateBounds) -> Unit,
    options: OfflineMapDownloadOptions = defaultOfflineDownloadOptions(),
): Boolean {
    val refusal = (if (OfflineMapLayer.TOPO in download.layers) OFFLINE_MAP_INVALID_DETAIL_TOKEN else null)
        ?: offlineDownloadDetailError(options)
        ?: offlineDownloadStartLimit(download.bounds, options)
        ?: offlineDownloadDiskLimit(download.bounds, options, download.availableBytes)
    if (refusal != null) {
        onError(refusal)
        return false
    }
    val packs = buildOfflinePacks(
        name = download.name,
        layers = download.layers,
        createdAtEpochSeconds = download.createdAtEpochSeconds,
        options = options,
    )
    startConfirmedOfflinePacks(packs, download.bounds, registry, onStartDownload)
    return true
}

data class OfflineDownloadSummary(val tileCount: Long, val baseTileCount: Long, val estimatedBytes: Long) {
    val permitsDownload: Boolean
        get() = baseTileCount <= OfflineMapStorageGate.PROVIDER_TILE_LIMIT
}

data class OfflineMapDownloadOptions(val baseMaximumZoom: Int)

fun defaultOfflineDownloadOptions(): OfflineMapDownloadOptions = OfflineMapDownloadOptions(
    baseMaximumZoom = OfflineMapTileDownloader.DEFAULT_BASE_MAXIMUM_ZOOM,
)

fun offlineDownloadSummary(bounds: CoordinateBounds, options: OfflineMapDownloadOptions): OfflineDownloadSummary =
    offlineDownloadSummary(
        bounds = bounds,
        minZoom = SOURCE_MINIMUM_ZOOM,
        maxZoom = options.baseMaximumZoom.toDouble(),
    )

fun offlineDownloadSummary(bounds: CoordinateBounds, minZoom: Double, maxZoom: Double): OfflineDownloadSummary {
    val sources = listOf(OPEN_MAP_TILES, NATURAL_EARTH)
    var count = 0L
    var bytes = 0L
    for (source in sources) {
        val offset = log2(MAP_TILE_SIZE / source.tileSize)
        val first = max(sourceZoom(minZoom + offset, source.raster), source.minimumZoom)
        val last = min(sourceZoom(maxZoom + offset, source.raster), source.maximumZoom)
        if (first > last) continue
        for (zoom in first..last) {
            val tiles = OfflineMapDownloadEstimate.tileCountAtZoom(bounds, zoom)
            count += tiles
            bytes += tiles * source.bytesAt(zoom)
        }
    }
    bytes += BASE_SUPPORTING_RESOURCE_BYTES
    return OfflineDownloadSummary(
        tileCount = count,
        baseTileCount = count,
        estimatedBytes = bytes,
    )
}

private fun sourceZoom(shiftedZoom: Double, raster: Boolean): Int =
    if (raster) round(shiftedZoom).toInt() else floor(shiftedZoom).toInt()

private data class OfflineTileSource(
    val minimumZoom: Int,
    val maximumZoom: Int,
    val tileSize: Double,
    val raster: Boolean,
    val bytesPerTile: Map<Int, Long>,
) {
    fun bytesAt(zoom: Int): Long = bytesPerTile[zoom] ?: DEFAULT_BYTES_PER_TILE
}

private val OPEN_MAP_TILES = OfflineTileSource(
    minimumZoom = 0,
    maximumZoom = 14,
    tileSize = MAP_TILE_SIZE,
    raster = false,
    bytesPerTile = mapOf(
        10 to 15_000L,
        11 to 25_000L,
        12 to 45_000L,
        13 to 70_000L,
        14 to 100_000L,
    ),
)

private val NATURAL_EARTH = OfflineTileSource(
    minimumZoom = 0,
    maximumZoom = 6,
    tileSize = RASTER_TILE_SIZE,
    raster = true,
    bytesPerTile = emptyMap(),
)

internal const val BASE_SUPPORTING_RESOURCE_BYTES = 6_535_752L

private const val SOURCE_MINIMUM_ZOOM = 0.0
private const val MAP_TILE_SIZE = 512.0
private const val RASTER_TILE_SIZE = 256.0
private const val DEFAULT_BYTES_PER_TILE = 10_000L

interface OfflineMapTileDownloader {
    fun startDownload(
        pack: OfflineMapPack,
        bounds: CoordinateBounds,
        onUpdate: (OfflineMapPack) -> Unit,
        onError: (String) -> Unit,
    )

    fun pauseDownload(packId: String)

    fun resumeDownload(pack: OfflineMapPack, onUpdate: (OfflineMapPack) -> Unit, onError: (String) -> Unit)

    fun requestPackProgress(pack: OfflineMapPack, onUpdate: (OfflineMapPack) -> Unit, onError: (String) -> Unit) = Unit

    fun deleteNativePack(packId: String)

    fun deleteNativePack(packId: String, onDeleted: () -> Unit, onError: (String) -> Unit) {
        deleteNativePack(packId)
        onDeleted()
    }

    companion object {
        const val DEFAULT_MIN_ZOOM = 10.0

        const val DOWNLOAD_MINIMUM_ZOOM = 0.0

        const val MAX_ZOOM_BASE = 14.0

        const val SELECTABLE_MINIMUM_ZOOM = 0
        const val DEFAULT_BASE_MAXIMUM_ZOOM = 11
        const val SELECTABLE_BASE_MAXIMUM_ZOOM = 14
    }
}

private const val HISTORICAL_MAX_ZOOM_TOPO = 17

fun OfflineMapLayer.historicalMaximumZoom(): Int = when (this) {
    OfflineMapLayer.BASE -> OfflineMapTileDownloader.MAX_ZOOM_BASE.toInt()
    OfflineMapLayer.TOPO -> HISTORICAL_MAX_ZOOM_TOPO
}

fun offlineDownloadZoomRange(pack: OfflineMapPack): OfflineDownloadZoomRange {
    val maximum = pack.maximumZoom ?: pack.layer.historicalMaximumZoom()
    return OfflineDownloadZoomRange(
        minimumZoom = OfflineMapTileDownloader.DOWNLOAD_MINIMUM_ZOOM,
        maximumZoom = maximum.toDouble(),
    )
}

const val OFFLINE_MAP_INVALID_DETAIL_TOKEN: String = "offline-map-invalid-detail"

fun offlineDownloadDetailError(options: OfflineMapDownloadOptions): String? {
    val limits = OfflineMapTileDownloader
    val baseOk = options.baseMaximumZoom in limits.SELECTABLE_MINIMUM_ZOOM..limits.SELECTABLE_BASE_MAXIMUM_ZOOM
    return if (baseOk) null else OFFLINE_MAP_INVALID_DETAIL_TOKEN
}

data class OfflineDownloadZoomRange(val minimumZoom: Double, val maximumZoom: Double)

fun OfflineMapLayer.styleUrlForOffline(): String = when (this) {
    OfflineMapLayer.BASE -> MapTileUrls.OPEN_FREE_MAP_LIBERTY
    // A topo pack must cache the OpenTopoMap raster the topo style draws; caching the base style
    // satisfies the coverage gate with no topo tiles offline.
    OfflineMapLayer.TOPO -> TOPO_OFFLINE_STYLE_ASSET
}

const val TOPO_OFFLINE_STYLE_ASSET: String = "asset://topo-offline.json"

const val OFFLINE_MAP_TILE_LIMIT_TOKEN: String = "offline-map-tile-limit-reached"

const val OFFLINE_MAP_DISK_SPACE_TOKEN: String = "offline-map-insufficient-disk-space"

const val OFFLINE_MAP_CREATE_FAILED_TOKEN: String = "offline-map-create-failed"

const val OFFLINE_MAP_DOWNLOAD_FAILED_TOKEN: String = "offline-map-download-failed"

const val OFFLINE_MAP_UNAVAILABLE_TOKEN: String = "offline-map-unavailable"

enum class OfflineMapDownloadErrorKind {
    TILE_LIMIT_REACHED,
    STORAGE_REMEDIATION,
    INVALID_DETAIL,
    GENERIC,
}

fun classifyOfflineMapDownloadError(raw: String): OfflineMapDownloadErrorKind? = when (raw) {
    OFFLINE_MAP_TILE_LIMIT_TOKEN -> OfflineMapDownloadErrorKind.TILE_LIMIT_REACHED
    OFFLINE_MAP_DISK_SPACE_TOKEN -> OfflineMapDownloadErrorKind.STORAGE_REMEDIATION
    OFFLINE_MAP_INVALID_DETAIL_TOKEN -> OfflineMapDownloadErrorKind.INVALID_DETAIL
    OFFLINE_MAP_CREATE_FAILED_TOKEN,
    OFFLINE_MAP_DOWNLOAD_FAILED_TOKEN,
    OFFLINE_MAP_UNAVAILABLE_TOKEN,
    -> OfflineMapDownloadErrorKind.GENERIC
    else -> null
}

fun nextOfflineDownloadSpeed(
    previous: OfflineDownloadSpeedSnapshot?,
    currentBytes: Long,
    currentElapsedMs: Long,
    minElapsedMs: Long = OFFLINE_DOWNLOAD_SPEED_MIN_ELAPSED_MS,
): OfflineDownloadSpeedSnapshot {
    if (previous == null) {
        return OfflineDownloadSpeedSnapshot(currentBytes, currentElapsedMs, speedBytesPerSec = null)
    }
    val elapsedMs = currentElapsedMs - previous.elapsedMs
    val speed = when {
        elapsedMs > minElapsedMs && currentBytes > previous.bytes ->
            ((currentBytes - previous.bytes) * MILLIS_PER_SECOND) / elapsedMs
        currentBytes == previous.bytes -> 0L
        else -> previous.speedBytesPerSec
    }
    return OfflineDownloadSpeedSnapshot(currentBytes, currentElapsedMs, speed)
}

fun displayedOfflineDownloadSpeed(completed: Boolean, paused: Boolean, speedBytesPerSec: Long?): Long? =
    speedBytesPerSec?.takeIf { !completed && !paused && it > 0 }

fun offlineMapStorageUsedBytes(databaseFileLength: Long?): Long = databaseFileLength?.coerceAtLeast(0L) ?: 0L

private const val OFFLINE_DOWNLOAD_SPEED_MIN_ELAPSED_MS = 500L
private const val MILLIS_PER_SECOND = 1_000L

data class OfflineDownloadSpeedSnapshot(val bytes: Long, val elapsedMs: Long, val speedBytesPerSec: Long?)

@Serializable
enum class OfflineMapLayer(val rawValue: String) {
    @SerialName("base")
    BASE("base"),

    @SerialName("topo")
    TOPO("topo"),
}

object OfflineMapStorageGate {
    fun exceedsAvailableSpace(estimatedBytes: Long?, availableBytes: Long?): Boolean {
        if (availableBytes == null) return false
        if (availableBytes < MINIMUM_OFFLINE_MAP_FREE_BYTES) return true
        if (estimatedBytes == null) return false
        return estimatedBytes > availableBytes
    }

    const val MINIMUM_OFFLINE_MAP_FREE_BYTES = 100_000_000L

    const val PROVIDER_PACK_BYTE_LIMIT = 50_000_000L

    const val PROVIDER_TILE_LIMIT = 3_000L

    fun exceedsProviderAllowance(estimatedBytes: Long?, tileCount: Long): Boolean {
        val overBytes = estimatedBytes != null && estimatedBytes > PROVIDER_PACK_BYTE_LIMIT
        return overBytes || tileCount > PROVIDER_TILE_LIMIT
    }

    fun totalStorageBytes(packs: List<OfflineMapPack>): Long = packs.sumOf { it.sizeBytes.coerceAtLeast(0L) }

    fun canDownload(
        hasRegionName: Boolean,
        hasSelection: Boolean,
        exceedsAvailableSpace: Boolean,
        isNetworkAvailable: Boolean,
    ): Boolean = hasRegionName && hasSelection && !exceedsAvailableSpace && isNetworkAvailable
}

data class OfflineRegionProgress(
    val completedResourceCount: Long,
    val requiredResourceCount: Long,
    val completedResourceSize: Long,
    val isComplete: Boolean,
    val downloadActive: Boolean,
)

fun offlinePackAfterProgress(
    pack: OfflineMapPack,
    progress: OfflineRegionProgress,
    speedBytesPerSec: Long?,
): OfflineMapPack {
    val required = progress.requiredResourceCount.coerceAtLeast(MINIMUM_REQUIRED_RESOURCES)
    val fraction = progress.completedResourceCount.toDouble() / required.toDouble()
    val stillDownloading = progress.downloadActive && !progress.isComplete
    return pack.copy(
        progress = fraction.coerceIn(0.0, 1.0),
        completed = progress.isComplete,
        sizeBytes = progress.completedResourceSize,
        downloadSpeedBytesPerSec = if (stillDownloading) speedBytesPerSec else null,
        paused = if (stillDownloading || progress.isComplete) false else pack.paused,
        downloadActivity = if (stillDownloading) OfflineDownloadActivity.ACTIVE else OfflineDownloadActivity.INACTIVE,
    )
}

private const val MINIMUM_REQUIRED_RESOURCES = 1L

class OfflineResumeActions(
    val onResume: (OfflineMapPack) -> Unit,
    val onError: (String) -> Unit,
    val onRequestProgress: (OfflineMapPack) -> Unit,
)

fun applyForegroundOfflineResume(
    packs: List<OfflineMapPack>,
    pendingIds: MutableSet<String>,
    actions: OfflineResumeActions,
): List<OfflineMapPack> {
    pendingIds.addAll(packs.map { it.id })
    return packs.map { pack -> settlePendingOfflineResume(pack, pendingIds, actions) }
}

fun applyDiscoveredOfflineStatus(
    pack: OfflineMapPack,
    progress: OfflineRegionProgress,
    speedBytesPerSec: Long?,
    pendingIds: MutableSet<String>,
    actions: OfflineResumeActions,
): OfflineMapPack {
    val discovered = offlinePackAfterProgress(pack, progress, speedBytesPerSec)
    return settlePendingOfflineResume(discovered, pendingIds, actions)
}

private fun settlePendingOfflineResume(
    pack: OfflineMapPack,
    pendingIds: MutableSet<String>,
    actions: OfflineResumeActions,
): OfflineMapPack {
    val settled = if (pack.downloadActivity == OfflineDownloadActivity.UNKNOWN) {
        actions.onRequestProgress(pack)
        pack
    } else {
        val wasPending = pendingIds.remove(pack.id)
        val stillWaiting = !pack.completed && !pack.paused && pack.downloadActivity == OfflineDownloadActivity.INACTIVE
        if (!wasPending || !stillWaiting) {
            pack
        } else {
            val resumed = resumeOfflinePackIfAllowed(
                pack = pack,
                onError = actions.onError,
                onResume = actions.onResume,
            )
            if (resumed) offlinePackAfterForegroundResume(pack) else pack
        }
    }
    return settled
}
