package one.meshcore.map

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import one.meshcore.prefs.InMemoryPreferencesStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

internal class FakeLocationService(
    status: LocationAuthorizationStatus = LocationAuthorizationStatus.AUTHORIZED_WHEN_IN_USE,
    private val locationResult: () -> LatLng = { LatLng(0.0, 0.0) },
) : LocationService {
    override val authorizationStatus = MutableStateFlow(status)
    override val currentLocation = MutableStateFlow<LatLng?>(null)
    override val currentAltitudeMeters = MutableStateFlow<Double?>(null)
    override val isRequestingLocation = MutableStateFlow(false)

    var requestCount = 0
        private set

    override fun requestPermissionIfNeeded() = Unit

    override fun requestLocation() = Unit

    override suspend fun requestCurrentLocation(timeout: Duration): LatLng {
        requestCount++
        return locationResult()
    }
}

internal class FakeGeocoder(
    private val result: GeocodeResult? = null,
    private val onReverse: (suspend () -> GeocodeResult?)? = null,
) : Geocoder {
    var cancelCount = 0
        private set
    var lastLocale: String? = null
        private set

    override suspend fun reverseGeocode(location: LatLng, preferredLocale: String?): GeocodeResult? {
        lastLocale = preferredLocale
        return onReverse?.invoke() ?: result
    }

    override fun cancelGeocode() {
        cancelCount++
    }
}

internal class FakeRegionalAreasMatcher(private val subdivision: String? = null, private val county: String? = null) :
    RegionalAreasMatcher {
    var subdivisionNormalized: String? = null
        private set
    var countyNormalized: String? = null
        private set

    override fun matchSubdivision(country: String, normalized: String?): String? {
        subdivisionNormalized = normalized
        return subdivision
    }

    override fun matchCounty(country: String, state: String?, normalized: String?): String? {
        countyNormalized = normalized
        return county
    }
}

internal class FakeGeoHttpClient(private val responder: suspend (String) -> GeoHttpResponse) : GeoHttpClient {
    val requestedUrls = mutableListOf<String>()

    override suspend fun get(url: String): GeoHttpResponse {
        requestedUrls.add(url)
        return responder(url)
    }
}

class OfflineCoverageViewportTest {
    private val seattle = CoordinateBounds(sw = LatLng(47.4, -122.5), ne = LatLng(47.8, -122.1))
    private val denver = CoordinateBounds(sw = LatLng(39.5, -105.2), ne = LatLng(39.9, -104.8))

    private fun pack(bounds: CoordinateBounds?, layer: OfflineMapLayer = OfflineMapLayer.TOPO) = OfflineMapPack(
        id = "p-${bounds?.sw?.latitude}",
        name = "Region",
        layer = layer,
        createdAtEpochSeconds = 1,
        completed = true,
        bounds = bounds,
    )

    @Test
    fun boxesOverlapOnlyWhenTheyShareArea() {
        assertTrue(seattle.overlaps(seattle))
        assertFalse(seattle.overlaps(denver))
        assertFalse(denver.overlaps(seattle))
        val touching = CoordinateBounds(sw = LatLng(47.8, -122.1), ne = LatLng(48.2, -121.7))
        assertTrue(seattle.overlaps(touching))
    }

    @Test
    fun overlapIsSymmetricAcrossTheDateLine() {
        val east = box(south = -1.0, west = 179.0, north = 1.0, east = 181.0)
        val west = box(south = -0.5, west = -180.0, north = 0.5, east = -179.5)
        val separate = box(south = -1.0, west = -170.0, north = 1.0, east = -160.0)
        val otherLat = box(south = 10.0, west = 179.0, north = 11.0, east = 181.0)
        val world = box(south = -1.0, west = -180.0, north = 1.0, east = 180.0)
        assertTrue(east.overlaps(west))
        assertTrue(west.overlaps(east))
        assertFalse(east.overlaps(separate))
        assertFalse(east.overlaps(otherLat))
        assertTrue(world.overlaps(west))
    }

    @Test
    fun aPackForAnotherRegionDoesNotCoverTheViewport() {
        val registry = OfflineMapPackRegistry()
        registry.upsert(pack(denver))
        assertFalse(
            registry.hasCompletedPack(OfflineMapLayer.TOPO, seattle),
            "a topo pack downloaded for Denver must not report coverage over Seattle",
        )
        assertTrue(registry.hasCompletedPack(OfflineMapLayer.TOPO, denver))
    }

    @Test
    fun noViewportAsksTheLayerWideQuestion() {
        val registry = OfflineMapPackRegistry()
        registry.upsert(pack(denver))
        assertTrue(registry.hasCompletedPack(OfflineMapLayer.TOPO))
        assertTrue(registry.hasCompletedPack(OfflineMapLayer.TOPO, viewport = null))
    }

    @Test
    fun anUnfinishedOrBoundlessPackBacksNoViewport() {
        val registry = OfflineMapPackRegistry()
        registry.upsert(pack(bounds = null))
        assertFalse(registry.hasCompletedPack(OfflineMapLayer.TOPO, seattle))
        registry.upsert(pack(seattle).copy(id = "partial", completed = false))
        assertFalse(registry.hasCompletedPack(OfflineMapLayer.TOPO, seattle))
        registry.upsert(pack(seattle))
        assertTrue(registry.hasCompletedPack(OfflineMapLayer.TOPO, seattle))
    }

    @Test
    fun offlineTopoStaysDisabledOverAnUncoveredViewport() {
        val registry = OfflineMapPackRegistry()
        registry.upsert(pack(denver))
        val reason = MapStyleGate.disabledReason(
            style = MapStyleSelection.TOPO,
            isNetworkAvailable = false,
            hasOfflineCoverage = registry.hasCompletedPack(MapStyleSelection.TOPO.offlineMapLayer, seattle),
        )
        assertEquals(MapStyleDisabledReason.NO_OFFLINE_COVERAGE, reason)
    }

    @Test
    fun packBoundsSurvivePrefsRoundTrip() = runTest {
        val prefs = InMemoryPreferencesStore()
        val registry = OfflineMapPackRegistry()
        registry.upsert(pack(seattle))
        registry.saveToPrefs(prefs)
        val loaded = OfflineMapPackRegistry()
        loaded.loadFromPrefs(prefs)
        assertEquals(seattle, loaded.list().first().bounds)
        assertTrue(loaded.hasCompletedPack(OfflineMapLayer.TOPO, seattle))
    }

    @Test
    fun aLegacyRecordWithoutBoundsStillDecodes() = runTest {
        val prefs = InMemoryPreferencesStore()
        prefs.putString(
            OFFLINE_MAP_PACKS_PREFS_KEY,
            """[{"id":"old","name":"Old","layer":"topo","createdAtEpochSeconds":5,"completed":true}]""",
        )
        val loaded = OfflineMapPackRegistry()
        loaded.loadFromPrefs(prefs)
        assertEquals(1, loaded.list().size)
        assertEquals(null, loaded.list().first().bounds)
        assertTrue(loaded.hasCompletedPack(OfflineMapLayer.TOPO))
    }
}

private fun box(south: Double, west: Double, north: Double, east: Double): CoordinateBounds =
    CoordinateBounds(sw = LatLng(south, west), ne = LatLng(north, east))

class OfflineMapDownloadEstimateTest {
    @Test
    fun estimatedSizeIncludesSupportingResourcesAndGrowsWithSpan() {
        val small = CoordinateBounds(
            sw = LatLng(37.0, -122.5),
            ne = LatLng(37.5, -122.0),
        )
        val large = CoordinateBounds(
            sw = LatLng(30.0, -130.0),
            ne = LatLng(45.0, -110.0),
        )
        val smallBytes = OfflineMapDownloadEstimate.estimatedDownloadSize(small)
        val largeBytes = OfflineMapDownloadEstimate.estimatedDownloadSize(large)
        assertTrue(smallBytes >= BASE_SUPPORTING_RESOURCE_BYTES)
        assertTrue(largeBytes > smallBytes)
    }

    @Test
    fun selectionBoundsInsetsCameraSpan() {
        val region = MapCameraRegion(
            center = LatLng(10.0, 20.0),
            spanLatDeg = 10.0,
            spanLonDeg = 20.0,
        )
        val bounds = assertNotNull(OfflineMapDownloadEstimate.selectionBounds(region))
        assertEquals(10.0 - 5.0 + 1.2, bounds.sw.latitude, absoluteTolerance = 1e-9)
        assertEquals(10.0 + 5.0 - 1.2, bounds.ne.latitude, absoluteTolerance = 1e-9)
        assertEquals(20.0 - 10.0 + 2.4, bounds.sw.longitude, absoluteTolerance = 1e-9)
        assertEquals(20.0 + 10.0 - 2.4, bounds.ne.longitude, absoluteTolerance = 1e-9)
    }

    @Test
    fun selectionBoundsRejectsInvalidRegion() {
        assertNull(
            OfflineMapDownloadEstimate.selectionBounds(
                MapCameraRegion(LatLng(91.0, 0.0), 1.0, 1.0),
            ),
        )
        assertNull(
            OfflineMapDownloadEstimate.selectionBounds(
                MapCameraRegion(LatLng(0.0, 0.0), 0.0, 1.0),
            ),
        )
    }

    @Test
    fun expandForDownloadEnforcesMinimumSpan() {
        val tight = MapCameraRegion(LatLng(1.0, 2.0), spanLatDeg = 0.01, spanLonDeg = 0.02)
        val expanded = OfflineMapDownloadEstimate.expandForDownload(tight)
        assertEquals(OfflineMapDownloadEstimate.MIN_OFFLINE_SPAN_DEG, expanded.spanLatDeg)
        assertEquals(OfflineMapDownloadEstimate.MIN_OFFLINE_SPAN_DEG, expanded.spanLonDeg)
    }

    @Test
    fun buildOfflinePacksSingleLayerKeepsBareName() {
        val packs = buildOfflinePacks(
            name = "  Field  ",
            layers = setOf(OfflineMapLayer.BASE),
            createdAtEpochSeconds = 50,
        )
        assertEquals(1, packs.size)
        assertEquals("Field", packs[0].name)
        assertEquals(OfflineMapLayer.BASE, packs[0].layer)
    }

    @Test
    fun formatApproximateSizeUsesSiSteps() {
        assertEquals("500 B", OfflineMapDownloadEstimate.formatApproximateSize(500))
        assertEquals("1.5 KB", OfflineMapDownloadEstimate.formatApproximateSize(1_500))
        assertEquals("12 MB", OfflineMapDownloadEstimate.formatApproximateSize(12_000_000))
    }

    @Test
    fun equivalentDateLineBoundsHaveEqualTileBudgets() {
        val eastern = dateLineBox(south = 1.0, west = 179.9, north = 1.01, east = 180.1)
        val western = dateLineBox(south = 1.0, west = -180.1, north = 1.01, east = -179.9)
        val wrapped = dateLineBox(south = 1.0, west = 179.9, north = 1.01, east = -179.9)
        val eastTiles = baseTileCount(eastern)
        assertEquals(eastTiles, baseTileCount(western))
        assertEquals(eastTiles, baseTileCount(wrapped))
        assertTrue(eastTiles in 1L..PROVIDER_TILE_CAP)
    }

    @Test
    fun tileCountAtZoomIsAtLeastOne() {
        val pointish = CoordinateBounds(
            sw = LatLng(37.77, -122.42),
            ne = LatLng(37.78, -122.41),
        )
        assertTrue(OfflineMapDownloadEstimate.tileCountAtZoom(pointish, 10) >= 1)
    }
}

private fun dateLineBox(south: Double, west: Double, north: Double, east: Double): CoordinateBounds =
    CoordinateBounds(sw = LatLng(south, west), ne = LatLng(north, east))

private fun baseTileCount(bounds: CoordinateBounds): Long {
    val minZoom = OfflineMapDownloadEstimate.DEFAULT_MIN_ZOOM
    val maxZoom = OfflineMapDownloadEstimate.maxZoom(OfflineMapLayer.BASE)
    return (minZoom..maxZoom).sumOf { zoom -> OfflineMapDownloadEstimate.tileCountAtZoom(bounds, zoom) }
}

private const val PROVIDER_TILE_CAP = 3000L

class OfflineMapDownloadPolicyTest {
    @Test
    fun sourceRangesAndByteCoefficientsMatchNativeSourceLevels() {
        val rows = listOf(
            SourceRow(maximum = 0.0, tiles = 2L, bytes = 6_555_752L),
            SourceRow(maximum = 5.0, tiles = 12L, bytes = 6_655_752L),
            SourceRow(maximum = 14.0, tiles = 21L, bytes = 6_950_752L),
        )
        rows.forEach { row ->
            val summary = offlineDownloadSummary(TINY_BOUNDS, minZoom = 0.0, maxZoom = row.maximum)
            assertEquals(row.tiles, summary.tileCount, "base ${row.maximum}")
            assertEquals(
                row.bytes,
                OfflineMapDownloadEstimate.estimatedDownloadSize(
                    bounds = TINY_BOUNDS,
                    minZoom = 0,
                    maxZoom = row.maximum.toInt(),
                ),
            )
        }
    }

    @Test
    fun storedSourceRangesIntersectWithoutNormalizingCameraZoom() {
        val rows = listOf(
            RangeRow(minimum = 10.25, maximum = 12.5, tiles = 3L, bytes = 6_620_752L),
            RangeRow(minimum = 10.0, maximum = 14.0, tiles = 5L, bytes = 6_790_752L),
            RangeRow(minimum = 0.0, maximum = 17.0, tiles = 21L, bytes = 6_950_752L),
            RangeRow(
                minimum = 15.0,
                maximum = 17.0,
                tiles = 0L,
                bytes = BASE_SUPPORTING_RESOURCE_BYTES,
            ),
        )
        rows.forEach { row ->
            val summary = offlineDownloadSummary(
                bounds = TINY_BOUNDS,
                minZoom = row.minimum,
                maxZoom = row.maximum,
            )
            assertEquals(row.tiles, summary.tileCount)
            assertEquals(row.bytes, summary.estimatedBytes)
        }
    }

    @Test
    fun providerBoundaryCountsBothBaseSources() {
        val allowed = bounds(
            south = 42.31387756616186,
            west = 0.0054931640625,
            north = 43.321181429266616,
            east = 0.7635498046875,
        )
        val blocked = bounds(
            south = -1.927736780140595,
            west = 0.0054931640625,
            north = -0.005493164054084669,
            east = 0.5438232421875,
        )
        val allowedSummary = offlineDownloadSummary(
            allowed,
            minZoom = 0.0,
            maxZoom = 14.0,
        )
        assertEquals(3000L, allowedSummary.baseTileCount)
        assertTrue(allowedSummary.permitsDownload)
        val blockedSummary = offlineDownloadSummary(
            blocked,
            minZoom = 0.0,
            maxZoom = 14.0,
        )
        assertEquals(3001L, blockedSummary.baseTileCount)
        assertFalse(blockedSummary.permitsDownload)
    }

    @Test
    fun worldCopiesDeduplicateWithinEachSource() {
        val world = bounds(south = -90.0, west = -540.0, north = 90.0, east = 540.0)
        val summary = offlineDownloadSummary(world, minZoom = 0.0, maxZoom = 0.0)
        assertEquals(5L, summary.tileCount)
        assertEquals(6_585_752L, summary.estimatedBytes)
    }

    private fun bounds(south: Double, west: Double, north: Double, east: Double) = CoordinateBounds(
        sw = LatLng(south, west),
        ne = LatLng(north, east),
    )

    private data class SourceRow(val maximum: Double, val tiles: Long, val bytes: Long)

    private data class RangeRow(val minimum: Double, val maximum: Double, val tiles: Long, val bytes: Long)

    private companion object {
        val TINY_BOUNDS: CoordinateBounds = CoordinateBounds(
            sw = LatLng(1.0, 1.0),
            ne = LatLng(1.000001, 1.000001),
        )
    }
}

class OfflineMapOversizedResumeTest {
    @Test
    fun oversizedExistingPackCannotResumeManuallyOrOnForeground() {
        val bounds = worldBounds()
        val tiles = offlineRegionTileCount(bounds, setOf(OfflineMapLayer.BASE))
        assertTrue(tiles > OfflineMapStorageGate.PROVIDER_TILE_LIMIT)
        val pack = worldPack(layer = OfflineMapLayer.BASE)
        val resumes = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val manual = resumeOfflinePackIfAllowed(
            pack = pack,
            onError = { errors += it },
            onResume = { resumes += it.id },
        )
        val foreground = resumeOfflinePackIfAllowed(
            pack = pack,
            onError = { errors += it },
            onResume = { resumes += it.id },
        )
        assertFalse(manual)
        assertFalse(foreground)
        assertEquals(listOf(OFFLINE_MAP_TILE_LIMIT_TOKEN, OFFLINE_MAP_TILE_LIMIT_TOKEN), errors)
        assertEquals(
            OfflineMapDownloadErrorKind.TILE_LIMIT_REACHED,
            classifyOfflineMapDownloadError(errors.first()),
        )
        assertEquals(emptyList(), resumes)
        assertFalse(pack.paused)
    }

    @Test
    fun topographyCannotResumeAndAPackWithoutBoundsStillCan() {
        val resumes = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val topo = resumeOfflinePackIfAllowed(
            pack = worldPack(layer = OfflineMapLayer.TOPO),
            onError = { errors += it },
            onResume = { resumes += it.id },
        )
        val missingBounds = resumeOfflinePackIfAllowed(
            pack = worldPack(layer = OfflineMapLayer.BASE).copy(bounds = null, id = "legacy-base"),
            onError = { errors += it },
            onResume = { resumes += it.id },
        )
        assertFalse(topo)
        assertTrue(missingBounds)
        assertEquals(emptyList(), errors)
        assertEquals(listOf("legacy-base"), resumes)
    }
}

private fun worldBounds(): CoordinateBounds = CoordinateBounds(
    LatLng(WORLD_SOUTH_LATITUDE, WORLD_WEST_LONGITUDE),
    LatLng(WORLD_NORTH_LATITUDE, WORLD_EAST_LONGITUDE),
)

private fun worldPack(layer: OfflineMapLayer): OfflineMapPack = OfflineMapPack(
    id = "world-${layer.rawValue}",
    name = "World",
    layer = layer,
    createdAtEpochSeconds = WORLD_CREATED_EPOCH_SECONDS,
    paused = false,
    bounds = worldBounds(),
)

private const val WORLD_CREATED_EPOCH_SECONDS = 300L
private const val WORLD_SOUTH_LATITUDE = -80.0
private const val WORLD_WEST_LONGITUDE = -180.0
private const val WORLD_NORTH_LATITUDE = 80.0
private const val WORLD_EAST_LONGITUDE = 180.0
