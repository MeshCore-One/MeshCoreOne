package one.meshcore.map

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PreferencesStore
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class OfflineMapPackPersistenceTest {
    @Test
    fun roundTripPacksThroughPrefs() = runTest {
        val prefs = InMemoryPreferencesStore()
        val registry = OfflineMapPackRegistry()
        registry.upsert(
            OfflineMapPack(
                id = "p1",
                name = "Home",
                layer = OfflineMapLayer.TOPO,
                createdAtEpochSeconds = 99,
                completed = true,
                sizeBytes = 1000,
                paused = true,
            ),
        )
        registry.saveToPrefs(prefs)
        val loaded = OfflineMapPackRegistry()
        loaded.loadFromPrefs(prefs)
        assertEquals(1, loaded.list().size)
        val pack = loaded.list().first()
        assertEquals("Home", pack.name)
        assertEquals(OfflineMapLayer.TOPO, pack.layer)
        assertTrue(pack.completed)
        assertEquals(1000L, pack.sizeBytes)
        assertTrue(pack.paused)
    }

    @Test
    fun metadataDecodesLegacyBasePack() = runTest {
        val prefs = InMemoryPreferencesStore()
        prefs.putString(
            OFFLINE_MAP_PACKS_PREFS_KEY,
            """[{"id":"legacy","name":"Legacy","createdAtEpochSeconds":0}]""",
        )
        val loaded = OfflineMapPackRegistry()
        loaded.loadFromPrefs(prefs)
        val pack = loaded.list().single()
        assertEquals("Legacy", pack.name)
        assertEquals(OfflineMapLayer.BASE, pack.layer)
        assertEquals(0L, pack.createdAtEpochSeconds)
        assertEquals(14, pack.maximumZoom)

        loaded.saveToPrefs(prefs)
        val roundTrip = OfflineMapPackRegistry()
        roundTrip.loadFromPrefs(prefs)
        val again = roundTrip.list().single()
        assertEquals(OfflineMapLayer.BASE, again.layer)
        assertEquals(0L, again.createdAtEpochSeconds)
        assertEquals(14, again.maximumZoom)
    }

    @Test
    fun storedMaximumZoomSurvivesAndAMissingKeyKeepsTheLayerMaximum() = runTest {
        val prefs = InMemoryPreferencesStore()
        val registry = OfflineMapPackRegistry()
        registry.upsert(
            OfflineMapPack(
                id = "chosen",
                name = "Chosen",
                layer = OfflineMapLayer.BASE,
                createdAtEpochSeconds = 5,
                maximumZoom = 5,
            ),
        )
        registry.saveToPrefs(prefs)
        val chosen = OfflineMapPackRegistry()
        chosen.loadFromPrefs(prefs)
        assertEquals(5, chosen.list().single().maximumZoom)

        prefs.putString(
            OFFLINE_MAP_PACKS_PREFS_KEY,
            """[{"id":"old-topo","name":"Old topo","layer":"topo","createdAtEpochSeconds":1}]""",
        )
        val legacyTopo = OfflineMapPackRegistry()
        legacyTopo.loadFromPrefs(prefs)
        val topo = legacyTopo.list().single()
        assertEquals(OfflineMapLayer.TOPO, topo.layer)
        assertEquals(17, topo.maximumZoom)
    }

    @Test
    fun loadPreservesPacksChangedWhilePreferencesAreSuspended() = runTest {
        val backing = InMemoryPreferencesStore()
        val stored = OfflineMapPackRegistry().apply {
            upsert(pack(id = "progress", progress = 0.1))
            upsert(pack(id = "stored"))
        }
        stored.saveToPrefs(backing)
        val prefs = GatedOfflinePackReadStore(backing)
        val registry = OfflineMapPackRegistry()

        val load = async { registry.loadFromPrefs(prefs) }
        prefs.readStarted.await()
        registry.upsert(pack(id = "progress", progress = 0.8))
        registry.upsert(pack(id = "new"))
        prefs.releaseRead.complete(Unit)
        load.await()

        val packs = registry.list().associateBy { it.id }
        assertEquals(setOf("progress", "stored", "new"), packs.keys)
        assertEquals(0.8, packs.getValue("progress").progress)
    }

    @Test
    fun persistFaultKeepsTheInMemoryPackList() = runTest {
        val prefs = object : PreferencesStore by InMemoryPreferencesStore() {
            override suspend fun putString(key: String, value: String) {
                error("datastore down")
            }
        }
        val registry = OfflineMapPackRegistry()
        registry.upsert(
            OfflineMapPack(
                id = "p1",
                name = "Home",
                layer = OfflineMapLayer.BASE,
                createdAtEpochSeconds = 1,
            ),
        )

        registry.saveToPrefs(prefs)

        assertEquals(1, registry.list().size)
        assertEquals("Home", registry.list().single().name)
    }

    @Test
    fun aCancelledSavePropagatesAndKeepsTheInMemoryPackList() = runTest {
        val cancelled = CancellationException("superseded")
        val prefs = object : PreferencesStore by InMemoryPreferencesStore() {
            override suspend fun putString(key: String, value: String): Unit = throw cancelled
        }
        val registry = homeRegistry()

        val thrown = assertFailsWith<CancellationException> { registry.saveToPrefs(prefs) }

        assertSame(cancelled, thrown)
        assertEquals("Home", registry.list().single().name)
    }

    private fun homeRegistry(): OfflineMapPackRegistry {
        val registry = OfflineMapPackRegistry()
        registry.upsert(
            OfflineMapPack(
                id = "p1",
                name = "Home",
                layer = OfflineMapLayer.BASE,
                createdAtEpochSeconds = 1,
            ),
        )
        return registry
    }

    private fun pack(id: String, progress: Double = 0.0) = OfflineMapPack(
        id = id,
        name = id,
        layer = OfflineMapLayer.BASE,
        createdAtEpochSeconds = 1,
        progress = progress,
    )
}

private class GatedOfflinePackReadStore(private val backing: InMemoryPreferencesStore) : PreferencesStore by backing {
    val readStarted = CompletableDeferred<Unit>()
    val releaseRead = CompletableDeferred<Unit>()

    override suspend fun getString(key: String): String? {
        if (key == OFFLINE_MAP_PACKS_PREFS_KEY) {
            readStarted.complete(Unit)
            releaseRead.await()
        }
        return backing.getString(key)
    }
}

class OfflineMapRecordedSelectionTest {
    @Test
    fun `recorded selections keep their tile counts and estimates`() {
        recordedSelections.forEach { receipt ->
            val summary = offlineDownloadSummary(receipt.bounds, receipt.options)
            assertEquals(receipt.tiles, summary.tileCount, receipt.label)
            assertEquals(receipt.estimate, summary.estimatedBytes, receipt.label)
        }
    }
}

private data class RecordedSelection(
    val label: String,
    val south: Double,
    val west: Double,
    val north: Double,
    val east: Double,
    val baseMaximum: Int,
    val tiles: Long,
    val estimate: Long,
) {
    val bounds = CoordinateBounds(LatLng(south, west), LatLng(north, east))
    val options = OfflineMapDownloadOptions(baseMaximumZoom = baseMaximum)
}

private val recordedSelections = listOf(
    RecordedSelection(
        label = "northwest city",
        south = 47.60,
        west = -122.35,
        north = 47.68,
        east = -122.25,
        baseMaximum = 14,
        tiles = 82L,
        estimate = 11_835_752L,
    ),
    RecordedSelection(
        label = "eastern city",
        south = 40.70,
        west = -74.03,
        north = 40.80,
        east = -73.93,
        baseMaximum = 12,
        tiles = 28L,
        estimate = 7_095_752L,
    ),
    RecordedSelection(
        label = "inland basin",
        south = 39.0,
        west = -117.1,
        north = 39.1,
        east = -117.0,
        baseMaximum = 14,
        tiles = 84L,
        estimate = 12_165_752L,
    ),
    RecordedSelection(
        label = "ocean edge",
        south = 35.0,
        west = -130.1,
        north = 35.1,
        east = -130.0,
        baseMaximum = 13,
        tiles = 36L,
        estimate = 7_645_752L,
    ),
)

class OfflineMapSelectedDetailTest {
    @Test
    fun `selected maxima and styles are the zoom the download requests`() {
        listOf(
            OfflineMapDownloadOptions(baseMaximumZoom = 0),
            OfflineMapDownloadOptions(baseMaximumZoom = 5),
        ).forEach { options ->
            val registry = OfflineMapPackRegistry()
            val started = mutableListOf<Pair<OfflineMapPack, CoordinateBounds>>()
            val errors = mutableListOf<String>()
            val startedDownload = confirmOfflineRegionDownload(
                download = OfflineRegionDownload(
                    name = CAPTURED_NAME,
                    layers = setOf(OfflineMapLayer.BASE),
                    bounds = TINY_BOUNDS,
                    createdAtEpochSeconds = CREATED_EPOCH_SECONDS,
                ),
                registry = registry,
                onError = { errors += it },
                onStartDownload = { pack, region -> started += pack to region },
                options = options,
            )
            assertTrue(startedDownload, options.toString())
            assertEquals(emptyList(), errors, options.toString())
            assertEquals(listOf(OfflineMapLayer.BASE), started.map { it.first.layer }, options.toString())
            assertEquals(listOf(TINY_BOUNDS), started.map { it.second }.distinct())
            assertEquals(started.size, started.map { it.first.id }.toSet().size)
            started.forEach { (pack, _) ->
                val range = offlineDownloadZoomRange(pack)
                assertEquals(0.0, range.minimumZoom)
                assertEquals(options.baseMaximumZoom.toDouble(), range.maximumZoom)
            }
            assertEquals(MapTileUrls.OPEN_FREE_MAP_LIBERTY, OfflineMapLayer.BASE.styleUrlForOffline())
            assertEquals(started.map { it.first.id }.sorted(), registry.list().map { it.id }.sorted())
        }
    }

    @Test
    fun `an invalid maximum or topo layer adds no pack`() {
        listOf(
            OfflineMapDownloadOptions(baseMaximumZoom = -1) to setOf(OfflineMapLayer.BASE),
            OfflineMapDownloadOptions(baseMaximumZoom = 15) to setOf(OfflineMapLayer.BASE),
            OfflineMapDownloadOptions(baseMaximumZoom = 11) to setOf(OfflineMapLayer.BASE, OfflineMapLayer.TOPO),
        ).forEach { (options, layers) ->
            val registry = OfflineMapPackRegistry()
            val started = mutableListOf<String>()
            val errors = mutableListOf<String>()
            val startedDownload = confirmOfflineRegionDownload(
                download = OfflineRegionDownload(
                    name = "Invalid",
                    layers = layers,
                    bounds = WORLD_BOUNDS,
                    createdAtEpochSeconds = CREATED_EPOCH_SECONDS,
                ),
                registry = registry,
                onError = { errors += it },
                onStartDownload = { pack, _ -> started += pack.id },
                options = options,
            )
            assertFalse(startedDownload, options.toString())
            assertEquals(listOf(OFFLINE_MAP_INVALID_DETAIL_TOKEN), errors, options.toString())
            assertEquals(
                OfflineMapDownloadErrorKind.INVALID_DETAIL,
                classifyOfflineMapDownloadError(errors.single()),
            )
            assertEquals(emptyList(), registry.list())
            assertEquals(emptyList(), started)
        }
    }

    @Test
    fun `default base maximum zoom is 11 while selectable range stays 0 through 14`() {
        assertEquals(11, OfflineMapTileDownloader.DEFAULT_BASE_MAXIMUM_ZOOM)
        assertEquals(0, OfflineMapTileDownloader.SELECTABLE_MINIMUM_ZOOM)
        assertEquals(14, OfflineMapTileDownloader.SELECTABLE_BASE_MAXIMUM_ZOOM)

        val baseOnly = defaultOfflineDownloadOptions()
        assertEquals(11, baseOnly.baseMaximumZoom)

        val packs = buildOfflinePacks(
            name = CAPTURED_NAME,
            layers = setOf(OfflineMapLayer.BASE),
            createdAtEpochSeconds = CREATED_EPOCH_SECONDS,
        )
        assertEquals(11, packs.single().maximumZoom)
    }
}

private const val CAPTURED_NAME = "Captured name"
private const val CREATED_EPOCH_SECONDS = 30L
private val TINY_BOUNDS = CoordinateBounds(LatLng(1.0, 1.0), LatLng(1.000001, 1.000001))
private val WORLD_BOUNDS = CoordinateBounds(LatLng(-80.0, -180.0), LatLng(80.0, 180.0))

class OfflineMapSelectionTest {
    @Test
    fun pitchedCornersStayInsideThePaddedRectangle() {
        val width = 400f
        val height = 600f
        val padding = 40f
        val bounds = assertNotNull(
            paddedSelectionBounds(width, height, padding, ::pitched),
        )
        val corners = listOf(
            pitched(padding, height - padding),
            pitched(width - padding, height - padding),
            pitched(width - padding, padding),
            pitched(padding, padding),
        )
        corners.forEach { corner ->
            assertTrue(bounds.contains(corner), "corner $corner outside $bounds")
        }
        val full = assertNotNull(paddedSelectionBounds(width, height, 0f, ::pitched))
        assertTrue(bounds.sw.latitude > full.sw.latitude)
        assertTrue(bounds.ne.latitude < full.ne.latitude)
        assertTrue(bounds.sw.longitude > full.sw.longitude)
        assertTrue(bounds.ne.longitude < full.ne.longitude)
    }

    @Test
    fun resizeChangesTheBoundsImmediately() {
        val padding = 40f
        val narrow = assertNotNull(paddedSelectionBounds(400f, 600f, padding, ::linear))
        val wide = assertNotNull(paddedSelectionBounds(1024f, 768f, padding, ::linear))
        assertEquals(linear(padding, 600f - padding), narrow.sw)
        assertEquals(linear(400f - padding, padding), narrow.ne)
        assertEquals(linear(padding, 768f - padding), wide.sw)
        assertEquals(linear(1024f - padding, padding), wide.ne)
        assertTrue(narrow != wide)
        assertNull(paddedSelectionBounds(padding * 2f, 600f, padding, ::linear))
    }

    @Test
    fun anUnreadyMapKeepsTheLastRectangle() {
        val last = CoordinateBounds(sw = LatLng(1.0, 2.0), ne = LatLng(3.0, 4.0))
        val kept = currentPaddedSelection(
            widthPx = 400f,
            heightPx = 600f,
            paddingPx = 40f,
            project = { _, _ -> error("map not ready") },
            last = last,
        )
        assertEquals(last, kept)
    }

    @Test
    fun aPaddedRectangleDownloadsAsProjected() {
        val bounds = assertNotNull(paddedSelectionBounds(400f, 600f, 40f, ::tight))
        assertEquals(bounds, bounds.downloadRegionOrNull())
        val grown = OfflineMapDownloadEstimate.expandBoundsForDownload(bounds)
        assertTrue(grown != bounds)
    }

    @Test
    fun anEmptyRectangleIsNotDownloaded() {
        val flat = CoordinateBounds(sw = LatLng(10.0, 20.0), ne = LatLng(10.0, 21.0))
        val invalid = CoordinateBounds(sw = LatLng(91.0, 0.0), ne = LatLng(92.0, 1.0))
        val sameLongitude = CoordinateBounds(sw = LatLng(10.0, 20.0), ne = LatLng(11.0, 20.0))
        val world = CoordinateBounds(sw = LatLng(-10.0, -180.0), ne = LatLng(10.0, 180.0))
        assertNull(flat.downloadRegionOrNull())
        assertNull(invalid.downloadRegionOrNull())
        assertNull(sameLongitude.downloadRegionOrNull())
        assertEquals(world, world.downloadRegionOrNull())
    }

    @Test
    fun aDateLineCrossingStoresTheShortArc() {
        val stored = assertNotNull(
            paddedSelectionBounds(VIEW_WIDTH, VIEW_HEIGHT, VIEW_PADDING, ::acrossDateLine),
        )
        val eastern = CoordinateBounds(
            sw = LatLng(SOUTH_LAT, EASTERN_WEST),
            ne = LatLng(NORTH_LAT, EASTERN_EAST),
        )
        assertEquals(LatLng(SOUTH_LAT, SHORT_WEST), stored.sw)
        assertEquals(LatLng(NORTH_LAT, SHORT_EAST), stored.ne)
        assertTrue(stored.ne.longitude < stored.sw.longitude)
        assertEquals(baseTileTotal(eastern), baseTileTotal(stored))
        assertEquals(stored, stored.downloadRegionOrNull())

        val longArc = assertNotNull(
            paddedSelectionBounds(VIEW_WIDTH, VIEW_HEIGHT, VIEW_PADDING, ::acrossTheLongWay),
        )
        assertEquals(LatLng(SOUTH_LAT, SHORT_EAST), longArc.sw)
        assertEquals(LatLng(NORTH_LAT, SHORT_WEST), longArc.ne)
        assertTrue(baseTileTotal(longArc) > baseTileTotal(stored))
        assertEquals(longArc, longArc.downloadRegionOrNull())
    }
}

private fun CoordinateBounds.contains(point: LatLng): Boolean =
    point.latitude in sw.latitude..ne.latitude && point.longitude in sw.longitude..ne.longitude

private fun linear(x: Float, y: Float): LatLng = LatLng(
    latitude = 20.0 - y * LINEAR_SCALE,
    longitude = 30.0 + x * LINEAR_SCALE,
)

private fun tight(x: Float, y: Float): LatLng = LatLng(
    latitude = 20.0 - y * TIGHT_SCALE,
    longitude = 30.0 + x * TIGHT_SCALE,
)

private fun pitched(x: Float, y: Float): LatLng = LatLng(
    latitude = PITCH_ORIGIN_LAT - y.toDouble().pow(PITCH_EXPONENT) * PITCH_LAT_SCALE,
    longitude = PITCH_ORIGIN_LON + x * PITCH_LON_SCALE,
)

private const val LINEAR_SCALE = 0.01
private const val PITCH_ORIGIN_LAT = 78.0
private const val PITCH_ORIGIN_LON = 20.0
private const val PITCH_EXPONENT = 1.2
private const val PITCH_LAT_SCALE = 0.004
private const val PITCH_LON_SCALE = 0.02f
private const val TIGHT_SCALE = 0.00002
private const val VIEW_WIDTH = 400f
private const val VIEW_HEIGHT = 600f
private const val VIEW_PADDING = 40f
private const val DATE_LINE_TOP = VIEW_PADDING
private const val DATE_LINE_LEFT = VIEW_PADDING
private const val DATE_LINE_RIGHT = VIEW_WIDTH - VIEW_PADDING
private const val SOUTH_LAT = 1.0
private const val NORTH_LAT = 1.01
private const val SHORT_WEST = 179.9
private const val SHORT_EAST = -179.9
private const val EASTERN_WEST = 179.9
private const val EASTERN_EAST = 180.1
private const val DATE_LINE_CENTER_LON = 180.0
private const val OPPOSITE_CENTER_LON = 0.0

private fun acrossDateLine(x: Float, y: Float): LatLng = LatLng(
    latitude = dateLineLatitude(y),
    longitude = dateLineLongitude(x, centerOnDateLine = true),
)

private fun acrossTheLongWay(x: Float, y: Float): LatLng = LatLng(
    latitude = dateLineLatitude(y),
    longitude = dateLineLongitude(x, centerOnDateLine = false),
)

private fun dateLineLatitude(y: Float): Double = if (y == DATE_LINE_TOP) NORTH_LAT else SOUTH_LAT

private fun dateLineLongitude(x: Float, centerOnDateLine: Boolean): Double = when (x) {
    DATE_LINE_LEFT -> SHORT_WEST
    DATE_LINE_RIGHT -> SHORT_EAST
    else -> if (centerOnDateLine) DATE_LINE_CENTER_LON else OPPOSITE_CENTER_LON
}

private fun baseTileTotal(bounds: CoordinateBounds): Long {
    val minZoom = OfflineMapDownloadEstimate.DEFAULT_MIN_ZOOM
    val maxZoom = OfflineMapDownloadEstimate.maxZoom(OfflineMapLayer.BASE)
    return (minZoom..maxZoom).sumOf { zoom -> OfflineMapDownloadEstimate.tileCountAtZoom(bounds, zoom) }
}

class OfflineMapStorageGateTest {
    @Test
    fun exceedsAvailableSpaceWhenEstimateLarger() {
        val room = OfflineMapStorageGate.MINIMUM_OFFLINE_MAP_FREE_BYTES + 1_000
        assertTrue(OfflineMapStorageGate.exceedsAvailableSpace(estimatedBytes = room + 1, availableBytes = room))
        assertFalse(OfflineMapStorageGate.exceedsAvailableSpace(estimatedBytes = room, availableBytes = room))
        assertFalse(OfflineMapStorageGate.exceedsAvailableSpace(estimatedBytes = room - 1, availableBytes = room))
    }

    @Test
    fun exceedsAvailableSpaceWhenBelowTheHundredMegabyteFloor() {
        val below = OfflineMapStorageGate.MINIMUM_OFFLINE_MAP_FREE_BYTES - 1
        assertTrue(OfflineMapStorageGate.exceedsAvailableSpace(estimatedBytes = 1L, availableBytes = below))
        assertTrue(OfflineMapStorageGate.exceedsAvailableSpace(estimatedBytes = null, availableBytes = below))
    }

    @Test
    fun exceedsAvailableSpaceNeverTrueWhenCapacityUnknown() {
        assertFalse(OfflineMapStorageGate.exceedsAvailableSpace(estimatedBytes = 10L, availableBytes = null))
        assertFalse(OfflineMapStorageGate.exceedsAvailableSpace(estimatedBytes = null, availableBytes = null))
    }

    @Test
    fun canDownloadNeedsNameSelectionSpaceAndNetwork() {
        assertTrue(
            OfflineMapStorageGate.canDownload(
                hasRegionName = true,
                hasSelection = true,
                exceedsAvailableSpace = false,
                isNetworkAvailable = true,
            ),
        )
        assertFalse(
            OfflineMapStorageGate.canDownload(
                hasRegionName = false,
                hasSelection = true,
                exceedsAvailableSpace = false,
                isNetworkAvailable = true,
            ),
        )
        assertFalse(
            OfflineMapStorageGate.canDownload(
                hasRegionName = true,
                hasSelection = false,
                exceedsAvailableSpace = false,
                isNetworkAvailable = true,
            ),
        )
        assertFalse(
            OfflineMapStorageGate.canDownload(
                hasRegionName = true,
                hasSelection = true,
                exceedsAvailableSpace = true,
                isNetworkAvailable = true,
            ),
        )
    }

    @Test
    fun canDownloadBlockedWhenOffline() {
        assertFalse(
            OfflineMapStorageGate.canDownload(
                hasRegionName = true,
                hasSelection = true,
                exceedsAvailableSpace = false,
                isNetworkAvailable = false,
            ),
        )
    }

    @Test
    fun totalStorageBytesSumsPackSizes() {
        val packs = listOf(
            OfflineMapPack("a", "A", OfflineMapLayer.BASE, 1, sizeBytes = 1_000),
            OfflineMapPack("b", "B", OfflineMapLayer.TOPO, 2, sizeBytes = 2_500),
            OfflineMapPack("c", "C", OfflineMapLayer.BASE, 3, sizeBytes = -5),
        )
        assertEquals(3_500L, OfflineMapStorageGate.totalStorageBytes(packs))
        assertEquals(0L, OfflineMapStorageGate.totalStorageBytes(emptyList()))
    }
}
