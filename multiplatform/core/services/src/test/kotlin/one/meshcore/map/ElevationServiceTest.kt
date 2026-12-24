package one.meshcore.map

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ElevationServiceTest {
    private val pointA = LatLng(37.7749, -122.4194)
    private val pointB = LatLng(37.8049, -122.3894)

    private fun service(responder: suspend (String) -> GeoHttpResponse) = ElevationService(FakeGeoHttpClient(responder))

    @Test
    fun optimalSampleCountAppliesDistanceThresholds() {
        assertEquals(20, ElevationService.optimalSampleCount(0.0))
        assertEquals(20, ElevationService.optimalSampleCount(999.0))
        assertEquals(50, ElevationService.optimalSampleCount(1000.0))
        assertEquals(50, ElevationService.optimalSampleCount(4999.0))
        assertEquals(80, ElevationService.optimalSampleCount(5000.0))
        assertEquals(80, ElevationService.optimalSampleCount(19999.0))
        assertEquals(100, ElevationService.optimalSampleCount(20000.0))
        assertEquals(100, ElevationService.optimalSampleCount(1_000_000.0))
    }

    @Test
    fun sampleCoordinatesKeepsEndpointsAndCount() {
        val samples = ElevationService.sampleCoordinates(pointA, pointB, 10)

        assertEquals(pointA, samples.first())
        assertEquals(pointB, samples.last())
        assertEquals(10, samples.size)
    }

    @Test
    fun sampleCoordinatesClampsCountTo2Through100() {
        assertEquals(2, ElevationService.sampleCoordinates(pointA, pointB, 1).size)
        assertEquals(2, ElevationService.sampleCoordinates(pointA, pointB, 0).size)
        assertEquals(100, ElevationService.sampleCoordinates(pointA, pointB, 150).size)
    }

    @Test
    fun sampleCoordinatesFollowTheShortDateLineArc() {
        val samples = ElevationService.sampleCoordinates(LatLng(0.0, -170.0), LatLng(0.0, 170.0), 3)
        assertEquals(3, samples.size)
        assertTrue(abs(abs(samples[1].longitude) - 180.0) < 0.001)
    }

    @Test
    fun sampleCoordinatesAreEmptyForAntipodes() {
        assertEquals(emptyList(), ElevationService.sampleCoordinates(LatLng(0.0, 0.0), LatLng(0.0, 180.0), 5))
    }

    @Test
    fun fetchElevationsRewritesLongitude180() = runTest {
        var requested = ""
        val elevations = service { url ->
            requested = url
            GeoHttpResponse(HTTP_OK, """{"elevation":[4.0]}""")
        }.fetchElevations(listOf(LatLng(0.0, 180.0)))

        assertEquals(1, elevations.size)
        assertTrue(requested.contains("longitude=-180.000000"))
    }

    @Test
    fun sampleCoordinatesAreEvenlyDistributed() {
        val samples = ElevationService.sampleCoordinates(pointA, pointB, 5)
        val latStep = (pointB.latitude - pointA.latitude) / 4
        val lonStep = (pointB.longitude - pointA.longitude) / 4

        for (i in 0 until 5) {
            assertTrue(abs(samples[i].latitude - (pointA.latitude + i * latStep)) < TOLERANCE)
            assertTrue(abs(samples[i].longitude - (pointA.longitude + i * lonStep)) < TOLERANCE)
        }
    }

    @Test
    fun errorCasesCarryTheirDetail() {
        assertEquals("boom", (ElevationServiceError.NetworkError("boom")).reason)
        assertEquals("HTTP 500", (ElevationServiceError.ApiError("HTTP 500")).detail)
    }

    @Test
    fun cumulativeSampleDistanceMatchesTheTotal() {
        val total = haversineMeters(pointA, pointB)
        val samples = ElevationService.sampleCoordinates(pointA, pointB, 5)

        var cumulative = 0.0
        for (i in 1 until samples.size) {
            cumulative += haversineMeters(samples[i - 1], samples[i])
        }

        assertTrue(abs(cumulative - total) < 1.0, "cumulative $cumulative should match total $total")
    }

    @Test
    fun fetchElevationsParsesTheResponseAndMeasuresDistanceFromStart() = runTest {
        val elevations = service { GeoHttpResponse(HTTP_OK, """{"elevation":[10.0,20.0]}""") }
            .fetchElevations(listOf(pointA, pointB))

        assertEquals(2, elevations.size)
        assertEquals(10.0, elevations[0].elevation)
        assertEquals(0.0, elevations[0].distanceFromAMeters)
        assertEquals(20.0, elevations[1].elevation)
        assertTrue(elevations[1].distanceFromAMeters > 0.0)
    }

    @Test
    fun elevationQueryUsesDotDecimalSeparators() = runTest {
        val client = FakeGeoHttpClient { GeoHttpResponse(HTTP_OK, """{"elevation":[10.0]}""") }
        ElevationService(client).fetchElevations(listOf(LatLng(37.7749, -122.4194)))

        val url = client.requestedUrls.single()
        assertTrue(url.contains("latitude=37.774900"), url)
        assertTrue(url.contains("longitude=-122.419400"), url)
    }

    @Test
    fun countMismatchIsAnInvalidResponse() = runTest {
        assertFailsWith<ElevationServiceError.InvalidResponse> {
            service { GeoHttpResponse(HTTP_OK, """{"elevation":[10.0]}""") }
                .fetchElevations(listOf(pointA, pointB))
        }
    }

    @Test
    fun nonFiniteElevationIsAnInvalidResponse() = runTest {
        val lenientJson = Json {
            ignoreUnknownKeys = true
            allowSpecialFloatingPointValues = true
        }
        val svc = ElevationService(
            FakeGeoHttpClient { GeoHttpResponse(HTTP_OK, """{"elevation":[10.0, NaN]}""") },
            json = lenientJson,
        )
        assertFailsWith<ElevationServiceError.InvalidResponse> {
            svc.fetchElevations(listOf(pointA, pointB))
        }
    }

    @Test
    fun malformedBodyIsAnInvalidResponse() = runTest {
        assertFailsWith<ElevationServiceError.InvalidResponse> {
            service { GeoHttpResponse(HTTP_OK, "not json") }.fetchElevation(pointA)
        }
    }

    @Test
    fun rateLimitIsRetriedThenSucceeds() = runTest {
        var calls = 0
        val client = FakeGeoHttpClient {
            calls++
            if (calls == 1) {
                GeoHttpResponse(HTTP_TOO_MANY_REQUESTS, "")
            } else {
                GeoHttpResponse(HTTP_OK, """{"elevation":[5.0]}""")
            }
        }

        val elevation = ElevationService(client).fetchElevation(pointA)

        assertEquals(5.0, elevation)
        assertEquals(2, client.requestedUrls.size)
    }

    @Test
    fun persistentRateLimitThrowsAfterRetries() = runTest {
        val client = FakeGeoHttpClient { GeoHttpResponse(HTTP_TOO_MANY_REQUESTS, "") }

        assertFailsWith<ElevationServiceError.RateLimited> {
            ElevationService(client).fetchElevation(pointA)
        }
        assertEquals(3, client.requestedUrls.size)
    }

    @Test
    fun transportFailureIsANetworkError() = runTest {
        assertFailsWith<ElevationServiceError.NetworkError> {
            service { throw IllegalStateException("socket closed") }.fetchElevation(pointA)
        }
    }

    @Test
    fun nonRateLimitStatusIsAnApiError() = runTest {
        assertFailsWith<ElevationServiceError.ApiError> {
            service { GeoHttpResponse(HTTP_SERVER_ERROR, "") }.fetchElevation(pointA)
        }
    }

    private companion object {
        const val TOLERANCE = 0.0001
        const val HTTP_OK = 200
        const val HTTP_TOO_MANY_REQUESTS = 429
        const val HTTP_SERVER_ERROR = 500
    }
}
