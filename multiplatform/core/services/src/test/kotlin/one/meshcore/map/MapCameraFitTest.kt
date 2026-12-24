package one.meshcore.map

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MapCameraFitTest {
    private val sanFrancisco = LatLng(37.7749, -122.4194)
    private val london = LatLng(51.5074, -0.1278)
    private val seattle = LatLng(47.6062, -122.3321)
    private val newYork = LatLng(40.7128, -74.0060)
    private val antarctica = LatLng(-75.0, 0.0)
    private val tokyo = LatLng(35.6762, 139.6503)
    private val paris = LatLng(48.8566, 2.3522)

    private fun covers(region: MapCameraRegion, coordinate: LatLng): Boolean {
        val latDiff = abs(coordinate.latitude - region.center.latitude)
        var lonDiff = abs(coordinate.longitude - region.center.longitude) % 360.0
        if (lonDiff > 180.0) {
            lonDiff = 360.0 - lonDiff
        }
        return latDiff <= region.spanLatDeg / 2.0 + 1e-9 &&
            lonDiff <= region.spanLonDeg / 2.0 + 1e-9
    }

    private fun offsetNorth(origin: LatLng, kilometers: Double): LatLng = LatLng(
        latitude = origin.latitude + kilometers / 111.195,
        longitude = origin.longitude,
    )

    @Test
    fun boundingRegionFramesAcrossAntimeridianWithShortestArc() {
        val westOfDateLine = LatLng(-16.5, 179.5)
        val eastOfDateLine = LatLng(-16.8, -179.5)

        val region = assertNotNull(listOf(westOfDateLine, eastOfDateLine).boundingRegion())

        assertTrue(region.center.isValid)
        assertTrue(abs(region.center.longitude) <= 180.0)
        assertTrue(region.spanLonDeg < 2.0)
        assertTrue(covers(region, westOfDateLine))
        assertTrue(covers(region, eastOfDateLine))
    }

    @Test
    fun boundingRegionMatchesStandardMinMaxAwayFromAntimeridian() {
        val sw = LatLng(37.0, -122.0)
        val ne = LatLng(38.0, -121.0)

        val region = assertNotNull(listOf(sw, ne).boundingRegion())

        assertEquals(37.5, region.center.latitude, 1e-6)
        assertEquals(-121.5, region.center.longitude, 1e-6)
        assertEquals(1.5, region.spanLatDeg, 1e-6)
        assertEquals(1.5, region.spanLonDeg, 1e-6)
    }

    @Test
    fun boundingRegionPreservesPositiveLatitudeSpanAtPoles() {
        listOf(90.0, -90.0).forEach { poleLatitude ->
            val pole = LatLng(poleLatitude, 0.0)
            val region = assertNotNull(listOf(pole).boundingRegion())
            assertTrue(region.center.isValid)
            assertTrue(region.spanLatDeg >= 0.01)
        }
    }

    @Test
    fun boundingRegionFiltersInvalidCoordinatesAndReturnsNullWhenNoneAreValid() {
        val invalid = LatLng(95.0, 200.0)
        assertNull(listOf(invalid).boundingRegion())
        assertNotNull(listOf(invalid, sanFrancisco).boundingRegion())
    }

    @Test
    fun anchoredFitRejectsSingleDistantOutlierEvenWithOneRealNode() {
        val nearby = offsetNorth(sanFrancisco, kilometers = 10.0)
        val result = assertNotNull(
            MapCameraFit.fit(
                listOf(nearby, antarctica),
                anchor = MapCameraFit.AnchorMode.Soft(sanFrancisco, includeInRegion = false),
            ),
        )

        assertEquals(1, result.excludedCount)
        assertTrue(covers(result.region, nearby))
        assertFalse(covers(result.region, antarctica))
        assertTrue(covers(result.fullRegion, antarctica))
    }

    @Test
    fun meshScopeKeepsRegionalNodesAndRejectsGlobalOutlier() {
        val cityNodes = (0 until 20).map { index -> offsetNorth(sanFrancisco, index * 0.1) }
        val regionalNode = offsetNorth(sanFrancisco, 600.0)

        val result = assertNotNull(
            MapCameraFit.fit(
                cityNodes + listOf(regionalNode, tokyo),
                anchor = MapCameraFit.AnchorMode.Soft(sanFrancisco, includeInRegion = false),
                scope = MapCameraFit.Scope.MESH,
            ),
        )

        assertEquals(1, result.excludedCount)
        assertTrue(covers(result.region, regionalNode))
        assertFalse(covers(result.region, tokyo))
    }

    @Test
    fun directNeighborScopeExcludes600KmNodeWhileMeshScopeKeepsIt() {
        val neighbor600Km = offsetNorth(sanFrancisco, 600.0)
        val anchor = MapCameraFit.AnchorMode.Pinned(sanFrancisco)

        val direct = assertNotNull(
            MapCameraFit.fit(
                listOf(offsetNorth(sanFrancisco, 20.0), neighbor600Km),
                anchor = anchor,
                scope = MapCameraFit.Scope.DIRECT_NEIGHBOR,
            ),
        )
        assertEquals(1, direct.excludedCount)
        assertFalse(covers(direct.region, neighbor600Km))

        val mesh = assertNotNull(
            MapCameraFit.fit(
                listOf(offsetNorth(sanFrancisco, 20.0), neighbor600Km),
                anchor = anchor,
                scope = MapCameraFit.Scope.MESH,
            ),
        )
        assertEquals(0, mesh.excludedCount)
        assertTrue(covers(mesh.region, neighbor600Km))
    }

    @Test
    fun softAnchorFallsBackToRemoteClusterWhenNoInliersAreNearAnchor() {
        val remoteA = LatLng(1.0, 1.0)
        val remoteB = LatLng(1.05, 1.05)

        val result = assertNotNull(
            MapCameraFit.fit(
                listOf(remoteA, remoteB, antarctica),
                anchor = MapCameraFit.AnchorMode.Soft(seattle, includeInRegion = true),
            ),
        )

        assertEquals(1, result.excludedCount)
        assertTrue(covers(result.region, remoteA))
        assertTrue(covers(result.region, remoteB))
        assertFalse(covers(result.region, antarctica))
    }

    @Test
    fun pinnedAnchorStaysOnAnchorEvenWhenOutliersClusterElsewhere() {
        val bogusCluster = listOf(LatLng(1.0, 1.0), LatLng(1.05, 1.05))
        val result = assertNotNull(
            MapCameraFit.fit(bogusCluster, anchor = MapCameraFit.AnchorMode.Pinned(seattle)),
        )

        assertEquals(2, result.excludedCount)
        assertTrue(covers(result.region, seattle))
        assertFalse(covers(result.region, bogusCluster[0]))
        assertTrue(covers(result.fullRegion, bogusCluster[0]))
    }

    @Test
    fun anchorlessKeepsTwoDistantPinsAndRejectsThirdOutlierWhenTwoFormCluster() {
        val two = assertNotNull(MapCameraFit.fit(listOf(sanFrancisco, london)))
        assertEquals(0, two.excludedCount)
        assertTrue(covers(two.region, sanFrancisco))
        assertTrue(covers(two.region, london))

        val oakland = LatLng(37.8044, -122.2712)
        val three = assertNotNull(MapCameraFit.fit(listOf(sanFrancisco, oakland, tokyo)))
        assertEquals(1, three.excludedCount)
        assertTrue(covers(three.region, sanFrancisco))
        assertTrue(covers(three.region, oakland))
        assertFalse(covers(three.region, tokyo))
    }

    @Test
    fun anchorlessResistsScatteredOutliersAndSparsePins() {
        val local = (0 until 11).map { index -> offsetNorth(sanFrancisco, index * 1.5) }
        val scatteredTrolls = (0 until 9).map { index ->
            LatLng(-60.0 + index * 14.0, -40.0 + index * 20.0)
        }
        val clustered = assertNotNull(MapCameraFit.fit(local + scatteredTrolls))
        assertEquals(9, clustered.excludedCount)
        assertTrue(covers(clustered.region, sanFrancisco))
        assertTrue(clustered.region.spanLonDeg < 5.0)

        val sparse = assertNotNull(MapCameraFit.fit(listOf(sanFrancisco, newYork, london)))
        assertEquals(0, sparse.excludedCount)
        assertTrue(covers(sparse.region, sanFrancisco))
        assertTrue(covers(sparse.region, newYork))
        assertTrue(covers(sparse.region, london))
    }

    @Test
    fun anchorlessAntimeridianClusterRejectsEuropeanOutlier() {
        val west = LatLng(-16.5, 179.5)
        val east = LatLng(-16.8, -179.5)

        val result = assertNotNull(MapCameraFit.fit(listOf(west, east, paris)))

        assertEquals(1, result.excludedCount)
        assertTrue(result.region.spanLonDeg < 5.0)
        assertTrue(covers(result.region, west))
        assertTrue(covers(result.region, east))
        assertFalse(covers(result.region, paris))
    }

    @Test
    fun anchorlessStrideSamplingHandles600CoordinatesAccurately() {
        val local = (0 until 580).map { index -> offsetNorth(sanFrancisco, (index % 20) * 0.5) }
        val far = (0 until 20).map { index -> offsetNorth(london, index * 0.5) }

        val result = assertNotNull(MapCameraFit.fit(local + far))

        assertEquals(20, result.excludedCount)
        assertTrue(covers(result.region, sanFrancisco))
        assertFalse(covers(result.region, london))
    }

    @Test
    fun deduplicatedCollapsesExactRepeatsBeforeCounting() {
        val oakland = LatLng(37.8044, -122.2712)
        val repeats = List(200) { sanFrancisco } + listOf(oakland, antarctica, antarctica)

        val unique = MapCameraFit.deduplicated(repeats, excluding = null)
        assertEquals(3, unique.size)

        val result = assertNotNull(
            MapCameraFit.fit(
                unique,
                anchor = MapCameraFit.AnchorMode.Soft(sanFrancisco, includeInRegion = true),
            ),
        )
        assertEquals(1, result.excludedCount)
        assertTrue(covers(result.region, oakland))
        assertFalse(covers(result.region, antarctica))
    }
}
