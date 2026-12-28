package one.meshcore.rf

import one.meshcore.map.LatLng
import one.meshcore.map.haversineMeters
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RFCalculatorTest {

    @Test
    fun distanceBetweenSameCoordinatesIsZero() {
        val coord = GeoCoordinate(37.7749, -122.4194)
        assertEquals(0.0, RFCalculator.distance(coord, coord))
    }

    @Test
    fun haversineDistanceIsAccurate() {
        val sanFrancisco = GeoCoordinate(37.7749, -122.4194)
        val losAngeles = GeoCoordinate(34.0522, -118.2437)
        assertTrue(abs(RFCalculator.distance(sanFrancisco, losAngeles) - 559_000) < 10_000)
    }

    @Test
    fun haversineDistanceIsSymmetric() {
        val coord1 = GeoCoordinate(37.7749, -122.4194)
        val coord2 = GeoCoordinate(34.0522, -118.2437)
        val distance1 = RFCalculator.distance(coord1, coord2)
        val distance2 = RFCalculator.distance(coord2, coord1)
        assertTrue(abs(distance1 - distance2) < 0.001)
    }

    @Test
    fun distanceAcrossDateLineIsCorrect() {
        val tokyo = GeoCoordinate(35.6762, 139.6503)
        val sanFrancisco = GeoCoordinate(37.7749, -122.4194)
        assertTrue(abs(RFCalculator.distance(tokyo, sanFrancisco) - 8_280_000) < 100_000)
    }

    @Test
    fun distanceReturnsNaNForAnUnusableCoordinate() {
        assertTrue(RFCalculator.distance(GeoCoordinate(91.0, 0.0), GeoCoordinate(0.0, 0.0)).isNaN())
    }

    @Test
    fun interpolateFollowsTheShortDateLineArc() {
        val west = GeoCoordinate(0.0, -170.0)
        val east = GeoCoordinate(0.0, 170.0)
        val middle = requireNotNull(RFCalculator.interpolateCoordinate(west, east, 0.5))
        assertTrue(abs(abs(middle.longitude) - 180.0) < 0.001)
        assertTrue(abs(middle.latitude) < 0.001)
    }

    @Test
    fun interpolateReturnsNullForAntipodes() {
        assertNull(RFCalculator.interpolateCoordinate(GeoCoordinate(0.0, 0.0), GeoCoordinate(0.0, 180.0), 0.5))
    }

    @Test
    fun shortDistanceIsAccurate() {
        val point1 = GeoCoordinate(37.7749, -122.4194)
        val point2 = GeoCoordinate(37.7839, -122.4194)
        assertTrue(abs(RFCalculator.distance(point1, point2) - 1000) < 100)
    }

    private fun obstructedProfile(
        base: Double,
        obstruction: Double,
        totalDistance: Double,
        count: Int,
    ): List<ElevationSample> {
        val midpoint = count / 2
        return (0 until count).map { i ->
            val fraction = i.toDouble() / (count - 1)
            val distanceFromMid = abs(i - midpoint)
            val peakFactor = maxOf(0.0, 1.0 - distanceFromMid.toDouble() / midpoint)
            ElevationSample(
                coordinate = GeoCoordinate(37.7749 + fraction * 0.01, -122.4194),
                elevation = base + obstruction * peakFactor,
                distanceFromAMeters = fraction * totalDistance,
            )
        }
    }

    @Test
    fun clearPathWithFlatTerrainReturnsClearStatus() {
        val result = RFCalculator.analyzePath(flatProfile(0.0, 6000.0, 21), 50.0, 50.0, 910.0, 1.0)
        assertEquals(ClearanceStatus.Clear, result.clearanceStatus)
        assertTrue(result.worstClearancePercent >= 80)
        assertTrue(result.obstructionPoints.isEmpty())
        assertEquals(6000.0, result.distanceMeters)
        assertEquals(6.0, result.distanceKm)
    }

    @Test
    fun clearPathHasOnlyFsplNoDiffractionLoss() {
        val result = RFCalculator.analyzePath(flatProfile(0.0, 6000.0, 21), 50.0, 50.0, 910.0, 1.0)
        assertTrue(abs(result.freeSpacePathLoss - 107.2) < 1.0)
        assertEquals(0.0, result.peakDiffractionLoss)
        assertEquals(result.freeSpacePathLoss, result.totalPathLoss)
    }

    @Test
    fun blockedPathWith100mMountainReturnsBlockedStatus() {
        val result = RFCalculator.analyzePath(obstructedProfile(0.0, 100.0, 6000.0, 21), 50.0, 50.0, 910.0, 1.0)
        assertEquals(ClearanceStatus.Blocked, result.clearanceStatus)
        assertTrue(result.worstClearancePercent < 0)
        assertTrue(result.obstructionPoints.isNotEmpty())
    }

    @Test
    fun blockedPathHasSignificantDiffractionLoss() {
        val result = RFCalculator.analyzePath(obstructedProfile(0.0, 100.0, 6000.0, 21), 50.0, 50.0, 910.0, 1.0)
        assertTrue(result.peakDiffractionLoss > 10)
        assertTrue(result.totalPathLoss > result.freeSpacePathLoss)
    }

    @Test
    fun partialObstructionPathReturnsPartialObstructionStatus() {
        val result = RFCalculator.analyzePath(obstructedProfile(0.0, 45.0, 6000.0, 21), 50.0, 50.0, 910.0, 1.0)
        assertEquals(ClearanceStatus.PartialObstruction, result.clearanceStatus)
        assertTrue(result.worstClearancePercent >= 0)
        assertTrue(result.worstClearancePercent < 60)
        assertTrue(result.obstructionPoints.isNotEmpty())
    }

    @Test
    fun emptyProfileReturnsBlockedStatus() {
        val result = RFCalculator.analyzePath(emptyList(), 50.0, 50.0, 910.0, 1.0)
        assertEquals(ClearanceStatus.Blocked, result.clearanceStatus)
        assertEquals(0.0, result.distanceMeters)
    }

    @Test
    fun singleSampleProfileReturnsBlockedStatus() {
        val sample = ElevationSample(GeoCoordinate(37.7749, -122.4194), 0.0, 0.0)
        val result = RFCalculator.analyzePath(listOf(sample), 50.0, 50.0, 910.0, 1.0)
        assertEquals(ClearanceStatus.Blocked, result.clearanceStatus)
    }

    @Test
    fun twoSamplesDoNotReportAClearance() {
        val samples = listOf(
            ElevationSample(GeoCoordinate(37.0, -122.0), 0.0, 0.0),
            ElevationSample(GeoCoordinate(37.1, -122.1), 0.0, 1000.0),
        )
        val result = RFCalculator.analyzePath(samples, 50.0, 50.0, 910.0, 1.0)
        assertFalse(result.isValid)
        assertEquals(0.0, result.distanceMeters)
        assertEquals(ClearanceStatus.Blocked, result.clearanceStatus)
    }

    @Test
    fun nonFiniteFrequencyDoesNotReportAClearance() {
        val result = RFCalculator.analyzePath(flatProfile(0.0, 6000.0, 21), 50.0, 50.0, Double.NaN, 1.0)
        assertFalse(result.isValid)
        assertEquals(0.0, result.distanceMeters)
    }

    @Test
    fun zeroTotalDistanceProfileReturnsBlockedStatus() {
        val samples = listOf(
            ElevationSample(GeoCoordinate(37.7749, -122.4194), 0.0, 0.0),
            ElevationSample(GeoCoordinate(37.7749, -122.4194), 0.0, 0.0),
        )
        val result = RFCalculator.analyzePath(samples, 50.0, 50.0, 910.0, 1.0)
        assertEquals(ClearanceStatus.Blocked, result.clearanceStatus)
        assertEquals(0.0, result.distanceMeters)
    }

    @Test
    fun asymmetricAntennaHeightsAreHandledCorrectly() {
        val result = RFCalculator.analyzePath(flatProfile(0.0, 6000.0, 21), 100.0, 20.0, 910.0, 1.0)
        assertEquals(ClearanceStatus.Clear, result.clearanceStatus)
        assertTrue(result.worstClearancePercent >= 80)
    }

    @Test
    fun customKFactorAffectsEarthBulge() {
        val profile = obstructedProfile(0.0, 40.0, 6000.0, 21)
        val conservative = RFCalculator.analyzePath(profile, 50.0, 50.0, 910.0, 0.25)
        val standard = RFCalculator.analyzePath(profile, 50.0, 50.0, 910.0, 1.33)
        assertTrue(standard.worstClearancePercent > conservative.worstClearancePercent)
    }

    @Test
    fun resultEchoesFrequency() {
        val profile = listOf(
            ElevationSample(GeoCoordinate(37.7749, -122.4194), 0.0, 0.0),
            ElevationSample(GeoCoordinate(37.7849, -122.4194), 0.0, 1000.0),
        )
        val result = RFCalculator.analyzePath(profile, 50.0, 50.0, 915.0, 1.33)
        assertEquals(915.0, result.frequencyMHz)
    }

    @Test
    fun resultEchoesKFactor() {
        val profile = listOf(
            ElevationSample(GeoCoordinate(37.7749, -122.4194), 0.0, 0.0),
            ElevationSample(GeoCoordinate(37.7849, -122.4194), 0.0, 1000.0),
        )
        val result = RFCalculator.analyzePath(profile, 50.0, 50.0, 906.0, 1.33)
        assertEquals(1.33, result.refractionK)
    }

    @Test
    fun analyzePathSegmentWorksWithSubList() {
        val samples = (0..10).map { i ->
            ElevationSample(GeoCoordinate(37.0 + i * 0.01, -122.0), 100.0, i * 1000.0)
        }
        val result = RFCalculator.analyzePathSegment(samples.subList(0, 6), 50.0, 50.0, 906.0, 1.0)
        assertEquals(5000.0, result.distanceMeters)
        assertEquals(ClearanceStatus.Clear, result.clearanceStatus)
    }

    @Test
    fun analyzePathSegmentHandlesOffsetSlice() {
        val samples = (0..10).map { i ->
            ElevationSample(GeoCoordinate(37.0 + i * 0.01, -122.0), 100.0, i * 1000.0)
        }
        val result = RFCalculator.analyzePathSegment(samples.subList(5, 11), 10.0, 10.0, 906.0, 1.0)
        assertEquals(5000.0, result.distanceMeters)
    }

    @Test
    fun sampleGreatCircleReturnsEndpointsAndMonotonicDistances() {
        val start = GeoCoordinate(37.7749, -122.4194)
        val end = GeoCoordinate(37.8049, -122.3894)
        val totalDistance = RFCalculator.distance(start, end)
        val samples = RFCalculator.sampleGreatCircle(start, end, 5)

        assertEquals(5, samples.size)
        assertEquals(start, samples.first().coordinate)
        assertEquals(0.0, samples.first().distanceMeters)
        assertEquals(end, samples.last().coordinate)
        assertEquals(totalDistance, samples.last().distanceMeters, 1e-6)
        assertEquals(totalDistance / 2.0, samples[2].distanceMeters, 1e-6)
        assertTrue(RFCalculator.sampleGreatCircle(start, end, 0).isEmpty())
        assertTrue(RFCalculator.sampleGreatCircle(GeoCoordinate(0.0, 0.0), GeoCoordinate(0.0, 180.0), 5).isEmpty())
    }

    @Test
    fun buildProfileSamplesReturnsTypedTerrainLosAndFresnelValues() {
        val profile = flatProfile(100.0, 6000.0, 5)
        val samples = FresnelZoneRenderer.buildProfileSamples(
            elevationProfile = profile,
            pointAHeight = 20.0,
            pointBHeight = 40.0,
            frequencyMHz = 910.0,
            refractionK = 4.0 / 3.0,
        )

        assertEquals(5, samples.size)
        assertEquals(0.0, samples.first().x)
        assertEquals(120.0, samples.first().yLos, 1e-9)
        assertEquals(0.0, samples.first().fresnelRadius)
        assertEquals(3000.0, samples[2].x)
        assertEquals(130.0, samples[2].yLos, 1e-9)
        assertTrue(samples[2].yTerrain > 100.0)
        assertTrue(abs(samples[2].fresnelRadius - 22.23) < 0.5)
        assertEquals(6000.0, samples.last().x)
        assertEquals(140.0, samples.last().yLos, 1e-9)
        assertTrue(FresnelZoneRenderer.buildProfileSamples(emptyList(), 20.0, 40.0, 910.0, 1.33).isEmpty())
    }

    @Test
    fun haversineMetersClampsAntipodalRoundingWithoutNaN() {
        val antipodalPairs = (1..89).map { degree ->
            val lat = degree + 0.1234567
            LatLng(lat, -122.4194) to LatLng(-lat, 57.5806)
        }
        val toRad = PI / 180.0
        var sawUnclampedOverflow = false
        val expectedHalfCircumference = 6_371_000.0 * PI

        for ((from, to) in antipodalPairs) {
            val lat1 = from.latitude * toRad
            val lat2 = to.latitude * toRad
            val dLat = (to.latitude - from.latitude) * toRad
            val dLon = (to.longitude - from.longitude) * toRad
            val rawA = sin(dLat / 2) * sin(dLat / 2) +
                cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
            if (rawA > 1.0) sawUnclampedOverflow = true

            val distance = haversineMeters(from, to)
            assertTrue(distance.isFinite(), "expected finite antipodal distance for $from -> $to, got $distance")
            assertEquals(expectedHalfCircumference, distance, 1.0)
        }

        assertTrue(sawUnclampedOverflow, "test corpus must exercise unclamped a > 1.0 IEEE-754 rounding")
    }
}
