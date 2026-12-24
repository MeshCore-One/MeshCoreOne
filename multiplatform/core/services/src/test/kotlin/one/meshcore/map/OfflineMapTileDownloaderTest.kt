package one.meshcore.map

import kotlinx.coroutines.test.runTest
import one.meshcore.prefs.InMemoryPreferencesStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflineMapStoredResumeTest {
    @Test
    fun `a stored zoom zero world pack resumes on its saved range`() {
        val bounds = worldBounds()
        val fullDetail = OfflineMapDownloadOptions(
            baseMaximumZoom = OfflineMapTileDownloader.SELECTABLE_BASE_MAXIMUM_ZOOM,
        )
        assertFalse(offlineDownloadSummary(bounds, fullDetail).permitsDownload)
        val pack = storedPack(
            id = OVERVIEW_PACK_ID,
            layer = OfflineMapLayer.BASE,
            maximumZoom = OfflineMapTileDownloader.SELECTABLE_MINIMUM_ZOOM,
        )
        val range = offlineDownloadZoomRange(pack)
        assertEquals(OfflineMapTileDownloader.DOWNLOAD_MINIMUM_ZOOM, range.minimumZoom)
        assertEquals(OfflineMapTileDownloader.SELECTABLE_MINIMUM_ZOOM.toDouble(), range.maximumZoom)
        val resumed = resumeBothWays(pack)
        assertEquals(listOf(pack.id, pack.id), resumed.map { it.id })
        assertEquals(listOf(pack.maximumZoom, pack.maximumZoom), resumed.map { it.maximumZoom })
        assertEquals(listOf(range, range), resumed.map { offlineDownloadZoomRange(it) })
    }

    @Test
    fun `a stored topography pack does not resume`() {
        val pack = storedPack(
            id = LEGACY_TOPO_PACK_ID,
            layer = OfflineMapLayer.TOPO,
            maximumZoom = OfflineMapLayer.TOPO.historicalMaximumZoom(),
        )
        val inactive = pack.copy(downloadActivity = OfflineDownloadActivity.INACTIVE)
        val resumed = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val manual = resumeOfflinePackIfAllowed(
            pack = inactive,
            onError = { errors += it },
            onResume = { resumed += it.id },
        )
        val actions = OfflineResumeActions(
            onResume = { resumed += it.id },
            onError = { errors += it },
            onRequestProgress = {},
        )
        val foreground = applyForegroundOfflineResume(
            packs = listOf(inactive),
            pendingIds = mutableSetOf(),
            actions = actions,
        )
        assertFalse(manual)
        assertEquals(emptyList(), resumed)
        assertEquals(emptyList(), errors)
        assertEquals(pack.maximumZoom, foreground.single().maximumZoom)
        assertTrue(offlinePackShowsPaused(foreground.single()))
    }

    @Test
    fun `topography does not resume after its status is discovered`() {
        val pack = storedPack(
            id = LEGACY_TOPO_PACK_ID,
            layer = OfflineMapLayer.TOPO,
            maximumZoom = OfflineMapLayer.TOPO.historicalMaximumZoom(),
        ).copy(downloadActivity = OfflineDownloadActivity.UNKNOWN)
        val pending = mutableSetOf<String>()
        val resumed = mutableListOf<String>()
        val requested = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val actions = OfflineResumeActions(
            onResume = { resumed += it.id },
            onError = { errors += it },
            onRequestProgress = { requested += it.id },
        )
        applyForegroundOfflineResume(packs = listOf(pack), pendingIds = pending, actions = actions)
        assertEquals(listOf(pack.id), requested)
        assertEquals(emptyList(), resumed)
        val discovered = applyDiscoveredOfflineStatus(
            pack = pack,
            progress = OfflineRegionProgress(
                completedResourceCount = COMPLETED_RESOURCES,
                requiredResourceCount = REQUIRED_RESOURCES,
                completedResourceSize = COMPLETED_BYTES,
                isComplete = false,
                downloadActive = false,
            ),
            speedBytesPerSec = null,
            pendingIds = pending,
            actions = actions,
        )
        assertEquals(emptyList(), resumed)
        assertEquals(emptyList(), errors)
        assertEquals(pack.maximumZoom, discovered.maximumZoom)
        assertTrue(offlinePackShowsPaused(discovered))
    }
}

private fun resumeBothWays(pack: OfflineMapPack): List<OfflineMapPack> {
    val resumed = mutableListOf<OfflineMapPack>()
    val errors = mutableListOf<String>()
    val inactive = pack.copy(downloadActivity = OfflineDownloadActivity.INACTIVE)
    val manual = resumeOfflinePackIfAllowed(
        pack = inactive,
        onError = { errors += it },
        onResume = { resumed += it },
    )
    assertTrue(manual)
    applyForegroundOfflineResume(
        packs = listOf(inactive),
        pendingIds = mutableSetOf(),
        actions = OfflineResumeActions(
            onResume = { resumed += it },
            onError = { errors += it },
            onRequestProgress = {},
        ),
    )
    assertEquals(emptyList(), errors)
    return resumed
}

private fun storedPack(id: String, layer: OfflineMapLayer, maximumZoom: Int): OfflineMapPack = OfflineMapPack(
    id = id,
    name = "World",
    layer = layer,
    createdAtEpochSeconds = CREATED_EPOCH_SECONDS,
    bounds = worldBounds(),
    maximumZoom = maximumZoom,
)

private fun worldBounds(): CoordinateBounds = CoordinateBounds(
    LatLng(WORLD_SOUTH, WORLD_WEST),
    LatLng(WORLD_NORTH, WORLD_EAST),
)

private const val OVERVIEW_PACK_ID = "world-overview"
private const val LEGACY_TOPO_PACK_ID = "legacy-topo"
private const val CREATED_EPOCH_SECONDS = 60L
private const val WORLD_SOUTH = -85.0
private const val WORLD_WEST = -180.0
private const val WORLD_NORTH = 85.0
private const val WORLD_EAST = 180.0
private const val COMPLETED_RESOURCES = 4L
private const val REQUIRED_RESOURCES = 20L
private const val COMPLETED_BYTES = 128L

class OfflineMapTerminalInactiveTest {
    @Test
    fun inactiveProgressDoesNotRepeatAnEarlierForegroundResume() {
        val pack = ridge(activity = OfflineDownloadActivity.INACTIVE, paused = false)
        val resumed = mutableListOf<String>()
        val allowed = resumeOfflinePackIfAllowed(
            pack = pack,
            onError = { error("resume refused: $it") },
            onResume = { resumed += it.id },
        )
        assertTrue(allowed)
        val afterResume = offlinePackAfterForegroundResume(pack)
        assertEquals(listOf(PACK_ID), resumed)
        assertEquals(OfflineDownloadActivity.ACTIVE, afterResume.downloadActivity)
        assertFalse(offlinePackShowsPaused(afterResume))

        val afterProgress = offlinePackAfterProgress(
            pack = afterResume,
            progress = status(downloadActive = false, isComplete = false),
            speedBytesPerSec = SAMPLE_SPEED_BYTES_PER_SEC,
        )
        assertEquals(listOf(PACK_ID), resumed)
        assertEquals(OfflineDownloadActivity.INACTIVE, afterProgress.downloadActivity)
        assertFalse(afterProgress.completed)
        assertFalse(afterProgress.paused)
        assertTrue(offlinePackShowsPaused(afterProgress))
        assertNull(afterProgress.downloadSpeedBytesPerSec)
        assertEquals(SAMPLE_SIZE_BYTES, afterProgress.sizeBytes)
    }

    @Test
    fun activeProgressKeepsThePackDownloading() {
        val updated = offlinePackAfterProgress(
            pack = ridge(activity = OfflineDownloadActivity.INACTIVE, paused = false),
            progress = status(downloadActive = true, isComplete = false),
            speedBytesPerSec = SAMPLE_SPEED_BYTES_PER_SEC,
        )
        assertEquals(OfflineDownloadActivity.ACTIVE, updated.downloadActivity)
        assertFalse(updated.paused)
        assertFalse(offlinePackShowsPaused(updated))
        assertEquals(SAMPLE_SPEED_BYTES_PER_SEC, updated.downloadSpeedBytesPerSec)
    }

    @Test
    fun completedProgressStaysComplete() {
        val updated = offlinePackAfterProgress(
            pack = ridge(activity = OfflineDownloadActivity.ACTIVE, paused = false),
            progress = status(downloadActive = true, isComplete = true),
            speedBytesPerSec = SAMPLE_SPEED_BYTES_PER_SEC,
        )
        assertTrue(updated.completed)
        assertFalse(offlinePackShowsPaused(updated))
        assertNull(updated.downloadSpeedBytesPerSec)
    }

    @Test
    fun inactiveProgressKeepsAUserPause() {
        val updated = offlinePackAfterProgress(
            pack = ridge(activity = OfflineDownloadActivity.ACTIVE, paused = true),
            progress = status(downloadActive = false, isComplete = false),
            speedBytesPerSec = SAMPLE_SPEED_BYTES_PER_SEC,
        )
        assertTrue(updated.paused)
        assertEquals(OfflineDownloadActivity.INACTIVE, updated.downloadActivity)
        assertTrue(offlinePackShowsPaused(updated))
    }

    private fun ridge(activity: OfflineDownloadActivity, paused: Boolean) = OfflineMapPack(
        id = PACK_ID,
        name = "Ridge",
        layer = OfflineMapLayer.BASE,
        createdAtEpochSeconds = 10L,
        downloadActivity = activity,
        paused = paused,
    )

    private fun status(downloadActive: Boolean, isComplete: Boolean) = OfflineRegionProgress(
        completedResourceCount = 4L,
        requiredResourceCount = 20L,
        completedResourceSize = SAMPLE_SIZE_BYTES,
        isComplete = isComplete,
        downloadActive = downloadActive,
    )

    private companion object {
        const val PACK_ID = "ridge"
        const val SAMPLE_SIZE_BYTES = 128L
        const val SAMPLE_SPEED_BYTES_PER_SEC = 50L
    }
}

class OfflineMapTileDownloaderTest {
    @Test
    fun `new downloads request zoom zero through the default maxima`() {
        val registry = OfflineMapPackRegistry()
        val bounds = CoordinateBounds(LatLng(37.0, -123.0), LatLng(37.01, -122.99))
        val started = mutableListOf<Pair<OfflineMapPack, CoordinateBounds>>()
        val errors = mutableListOf<String>()
        val startedDownload = confirmOfflineRegionDownload(
            download = OfflineRegionDownload(
                name = "Trailhead",
                layers = setOf(OfflineMapLayer.BASE),
                bounds = bounds,
                createdAtEpochSeconds = TRAILHEAD_CREATED_EPOCH_SECONDS,
            ),
            registry = registry,
            onError = { errors += it },
            onStartDownload = { pack, region -> started += pack to region },
        )
        assertTrue(startedDownload)
        assertEquals(emptyList(), errors)
        assertEquals(listOf("Trailhead"), started.map { it.first.name })
        assertEquals(listOf(bounds), started.map { it.second })
        assertEquals(
            listOf(0.0 to 11.0),
            started.map { (pack, _) ->
                val range = offlineDownloadZoomRange(pack)
                range.minimumZoom to range.maximumZoom
            },
        )
        assertEquals(started.map { it.first.id }, registry.list().map { it.id }.sorted())
    }

    @Test
    fun `explicit zoom 14 selection still requests zero through 14`() {
        val registry = OfflineMapPackRegistry()
        val bounds = CoordinateBounds(LatLng(37.0, -123.0), LatLng(37.01, -122.99))
        val started = mutableListOf<OfflineMapPack>()
        val startedDownload = confirmOfflineRegionDownload(
            download = OfflineRegionDownload(
                name = "Trailhead Detailed",
                layers = setOf(OfflineMapLayer.BASE),
                bounds = bounds,
                createdAtEpochSeconds = TRAILHEAD_CREATED_EPOCH_SECONDS + 1,
            ),
            registry = registry,
            onError = { error("unexpected error: $it") },
            onStartDownload = { pack, _ -> started += pack },
            options = OfflineMapDownloadOptions(
                baseMaximumZoom = OfflineMapTileDownloader.SELECTABLE_BASE_MAXIMUM_ZOOM,
            ),
        )
        assertTrue(startedDownload)
        val range = offlineDownloadZoomRange(started.single())
        assertEquals(0.0, range.minimumZoom)
        assertEquals(14.0, range.maximumZoom)
    }

    @Test
    fun `oversized downloads are rejected before creating packs`() {
        val registry = OfflineMapPackRegistry()
        val bounds = CoordinateBounds(
            LatLng(WORLD_SOUTH_LATITUDE, WORLD_WEST_LONGITUDE),
            LatLng(WORLD_NORTH_LATITUDE, WORLD_EAST_LONGITUDE),
        )
        val layers = setOf(OfflineMapLayer.BASE)
        val tiles = offlineRegionTileCount(bounds, layers)
        assertTrue(tiles > OfflineMapStorageGate.PROVIDER_TILE_LIMIT)
        val started = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val startedDownload = confirmOfflineRegionDownload(
            download = OfflineRegionDownload(
                name = "World",
                layers = layers,
                bounds = bounds,
                createdAtEpochSeconds = WORLD_CREATED_EPOCH_SECONDS,
            ),
            registry = registry,
            onError = { errors += it },
            onStartDownload = { pack, _ -> started += pack.id },
        )
        assertFalse(startedDownload)
        assertEquals(listOf(OFFLINE_MAP_TILE_LIMIT_TOKEN), errors)
        assertEquals(
            OfflineMapDownloadErrorKind.TILE_LIMIT_REACHED,
            classifyOfflineMapDownloadError(errors.single()),
        )
        assertEquals(emptyList(), registry.list())
        assertEquals(emptyList(), started)
    }

    @Test
    fun `a region inside the provider cap still starts`() {
        val registry = OfflineMapPackRegistry()
        val bounds = CoordinateBounds(LatLng(37.0, -123.0), LatLng(37.01, -122.99))
        val layers = setOf(OfflineMapLayer.BASE)
        val tiles = offlineRegionTileCount(bounds, layers)
        val bytes = OfflineMapDownloadEstimate.estimatedDownloadSize(bounds)
        assertTrue(tiles <= OfflineMapStorageGate.PROVIDER_TILE_LIMIT)
        assertTrue(bytes <= OfflineMapStorageGate.PROVIDER_PACK_BYTE_LIMIT)
        val started = mutableListOf<Pair<String, CoordinateBounds>>()
        val errors = mutableListOf<String>()
        val startedDownload = confirmOfflineRegionDownload(
            download = OfflineRegionDownload(
                name = "Trailhead",
                layers = layers,
                bounds = bounds,
                createdAtEpochSeconds = TRAILHEAD_CREATED_EPOCH_SECONDS,
            ),
            registry = registry,
            onError = { errors += it },
            onStartDownload = { pack, region -> started += pack.id to region },
        )
        assertTrue(startedDownload)
        assertEquals(emptyList(), errors)
        assertEquals(listOf("Trailhead"), registry.list().map { it.name })
        assertEquals(listOf(bounds), started.map { it.second })
        assertEquals(registry.list().map { it.id }, started.map { it.first })
    }

    @Test
    fun `offline style uses liberty base`() {
        assertEquals(MapTileUrls.OPEN_FREE_MAP_LIBERTY, OfflineMapLayer.BASE.styleUrlForOffline())
        assertEquals(TOPO_OFFLINE_STYLE_ASSET, OfflineMapLayer.TOPO.styleUrlForOffline())
    }

    @Test
    fun tileLimitTokenMapsToLocalizedTileLimitReached() {
        assertEquals(
            OfflineMapDownloadErrorKind.TILE_LIMIT_REACHED,
            classifyOfflineMapDownloadError(OFFLINE_MAP_TILE_LIMIT_TOKEN),
        )
        assertEquals(null, classifyOfflineMapDownloadError("some sdk error"))
    }

    @Test
    fun blankCreateAndDownloadFallbacksMapToAnErrorOccurred() {
        assertEquals(
            OfflineMapDownloadErrorKind.GENERIC,
            classifyOfflineMapDownloadError(OFFLINE_MAP_CREATE_FAILED_TOKEN),
        )
        assertEquals(
            OfflineMapDownloadErrorKind.GENERIC,
            classifyOfflineMapDownloadError(OFFLINE_MAP_DOWNLOAD_FAILED_TOKEN),
        )
        assertEquals(
            OfflineMapDownloadErrorKind.GENERIC,
            classifyOfflineMapDownloadError(OFFLINE_MAP_UNAVAILABLE_TOKEN),
        )
    }
}

private const val TRAILHEAD_CREATED_EPOCH_SECONDS = 100L
private const val WORLD_CREATED_EPOCH_SECONDS = 200L
private const val WORLD_SOUTH_LATITUDE = -80.0
private const val WORLD_WEST_LONGITUDE = -180.0
private const val WORLD_NORTH_LATITUDE = 80.0
private const val WORLD_EAST_LONGITUDE = 180.0

class OfflineMapUnknownResumeTest {
    @Test
    fun foregroundResumeWaitsForUnknownPackStatus() {
        val pending = mutableSetOf<String>()
        val resumed = mutableListOf<String>()
        val requested = mutableListOf<String>()
        val actions = actions(resumed, requested)
        val unknown = pack(id = UNKNOWN_ID, completed = false, activity = OfflineDownloadActivity.UNKNOWN)
        val completed = pack(id = COMPLETED_ID, completed = true, activity = OfflineDownloadActivity.ACTIVE)

        val afterForeground = applyForegroundOfflineResume(
            packs = listOf(unknown, completed),
            pendingIds = pending,
            actions = actions,
        )
        assertEquals(emptyList(), resumed)
        assertEquals(listOf(UNKNOWN_ID), requested)
        assertEquals(setOf(UNKNOWN_ID), pending)
        assertFalse(offlinePackShowsPaused(afterForeground.first { it.id == UNKNOWN_ID }))

        val discovered = applyDiscoveredOfflineStatus(
            pack = unknown,
            progress = inactiveStatus(),
            speedBytesPerSec = SAMPLE_SPEED,
            pendingIds = pending,
            actions = actions,
        )
        assertEquals(listOf(UNKNOWN_ID), resumed)
        assertEquals(OfflineDownloadActivity.ACTIVE, discovered.downloadActivity)
        assertFalse(offlinePackShowsPaused(discovered))
        assertTrue(pending.isEmpty())

        val afterProgress = applyDiscoveredOfflineStatus(
            pack = discovered,
            progress = activeStatus(),
            speedBytesPerSec = SAMPLE_SPEED,
            pendingIds = pending,
            actions = actions,
        )
        applyForegroundOfflineResume(
            packs = listOf(afterProgress, completed),
            pendingIds = pending,
            actions = actions,
        )
        assertEquals(listOf(UNKNOWN_ID), resumed)
        assertFalse(resumed.contains(COMPLETED_ID))
    }

    @Test
    fun restoredIncompletePackStartsUnknown() = runTest {
        val prefs = InMemoryPreferencesStore()
        val stored = OfflineMapPackRegistry()
        stored.upsert(pack(id = UNKNOWN_ID, completed = false, activity = OfflineDownloadActivity.ACTIVE))
        stored.saveToPrefs(prefs)
        val loaded = OfflineMapPackRegistry()
        loaded.loadFromPrefs(prefs)
        val pack = loaded.list().single()
        assertEquals(OfflineDownloadActivity.UNKNOWN, pack.downloadActivity)
        assertFalse(pack.completed)
    }

    private fun actions(resumed: MutableList<String>, requested: MutableList<String>) = OfflineResumeActions(
        onResume = { resumed += it.id },
        onError = { error("resume refused: $it") },
        onRequestProgress = { requested += it.id },
    )

    private fun pack(id: String, completed: Boolean, activity: OfflineDownloadActivity) = OfflineMapPack(
        id = id,
        name = id,
        layer = OfflineMapLayer.BASE,
        createdAtEpochSeconds = 10L,
        completed = completed,
        downloadActivity = activity,
    )

    private fun inactiveStatus() = OfflineRegionProgress(
        completedResourceCount = 4L,
        requiredResourceCount = 20L,
        completedResourceSize = SAMPLE_SIZE,
        isComplete = false,
        downloadActive = false,
    )

    private fun activeStatus() = OfflineRegionProgress(
        completedResourceCount = 8L,
        requiredResourceCount = 20L,
        completedResourceSize = SAMPLE_SIZE,
        isComplete = false,
        downloadActive = true,
    )

    private companion object {
        const val UNKNOWN_ID = "ridge"
        const val COMPLETED_ID = "summit"
        const val SAMPLE_SIZE = 128L
        const val SAMPLE_SPEED = 50L
    }
}
