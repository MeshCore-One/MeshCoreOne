package one.meshcore.map

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import one.meshcore.rf.GeoCoordinate
import one.meshcore.rf.RFCalculator
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

data class ElevationSample(val coordinate: LatLng, val elevation: Double, val distanceFromAMeters: Double)

sealed class ElevationServiceError : Exception() {
    data class NetworkError(val reason: String) : ElevationServiceError()

    data object InvalidResponse : ElevationServiceError()

    data class ApiError(val detail: String) : ElevationServiceError()

    data object NoData : ElevationServiceError()

    data object RateLimited : ElevationServiceError()
}

class ElevationService(private val httpClient: GeoHttpClient, private val json: Json = DEFAULT_JSON) {
    suspend fun fetchElevation(coordinate: LatLng): Double =
        fetchElevations(listOf(coordinate)).firstOrNull()?.elevation
            ?: throw ElevationServiceError.NoData

    suspend fun fetchElevations(path: List<LatLng>): List<ElevationSample> {
        if (path.isEmpty()) throw ElevationServiceError.NoData

        val coordinates =
            if (path.size > MAX_POINTS_PER_REQUEST) subsample(path, MAX_POINTS_PER_REQUEST) else path

        // POSIX six-digit formatting: a comma-decimal locale would corrupt the comma-joined query.
        val latitudes = coordinates.joinToString(",") { formatFixed6(it.latitude) }
        val upperLongitude = formatFixed6(LONGITUDE_BOUNDARY)
        val lowerLongitude = formatFixed6(-LONGITUDE_BOUNDARY)
        val longitudes = coordinates.joinToString(",") { coordinate ->
            val formatted = formatFixed6(coordinate.longitude)
            if (formatted == upperLongitude) lowerLongitude else formatted
        }
        val url = "$API_ENDPOINT?latitude=$latitudes&longitude=$longitudes"

        val body = performRequest(url)
        val elevations = parseElevations(body)
        if (elevations.size != coordinates.size || elevations.any { !it.isFinite() }) {
            throw ElevationServiceError.InvalidResponse
        }

        val start = coordinates[0]
        return coordinates.mapIndexed { index, coordinate ->
            ElevationSample(
                coordinate = coordinate,
                elevation = elevations[index],
                distanceFromAMeters = haversineMeters(start, coordinate),
            )
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun performRequest(url: String): String {
        fun fail(error: ElevationServiceError): Nothing = throw error
        repeat(MAX_RETRIES) { attempt ->
            val response = try {
                httpClient.get(url)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                fail(ElevationServiceError.NetworkError(error.message ?: error.toString()))
            }

            when (response.statusCode) {
                HTTP_TOO_MANY_REQUESTS -> delay(BASE_RETRY_DELAY * (1 shl attempt))
                HTTP_OK -> return response.body
                else -> fail(ElevationServiceError.ApiError("HTTP ${response.statusCode}"))
            }
        }
        fail(ElevationServiceError.RateLimited)
    }

    private fun parseElevations(body: String): List<Double> = try {
        json.decodeFromString<ElevationResponse>(body).elevation
    } catch (_: SerializationException) {
        throw ElevationServiceError.InvalidResponse
    }

    @Serializable
    private data class ElevationResponse(val elevation: List<Double>)

    companion object {
        private const val API_ENDPOINT = "https://api.open-meteo.com/v1/elevation"
        private const val MAX_POINTS_PER_REQUEST = 100
        private const val MAX_RETRIES = 3
        private val BASE_RETRY_DELAY: Duration = 500.milliseconds

        private const val HTTP_OK = 200
        private const val HTTP_TOO_MANY_REQUESTS = 429

        private const val THRESHOLD_UNDER_1KM = 1000.0
        private const val THRESHOLD_1_TO_5KM = 5000.0
        private const val THRESHOLD_5_TO_20KM = 20000.0
        private const val SAMPLE_COUNT_UNDER_1KM = 20
        private const val SAMPLE_COUNT_1_TO_5KM = 50
        private const val SAMPLE_COUNT_5_TO_20KM = 80
        private const val SAMPLE_COUNT_OVER_20KM = 100
        private const val LONGITUDE_BOUNDARY = 180.0

        private val DEFAULT_JSON = Json { ignoreUnknownKeys = true }

        fun sampleCoordinates(from: LatLng, to: LatLng, sampleCount: Int): List<LatLng> {
            val count = sampleCount.coerceIn(2, MAX_POINTS_PER_REQUEST)
            val start = GeoCoordinate(from.latitude, from.longitude)
            val end = GeoCoordinate(to.latitude, to.longitude)
            val samples = ArrayList<LatLng>(count)
            for (index in 0 until count) {
                val fraction = index.toDouble() / (count - 1)
                val coordinate = RFCalculator.interpolateCoordinate(start, end, fraction) ?: return emptyList()
                samples += LatLng(coordinate.latitude, coordinate.longitude)
            }
            return samples
        }

        fun optimalSampleCount(distanceMeters: Double): Int = when {
            distanceMeters < THRESHOLD_UNDER_1KM -> SAMPLE_COUNT_UNDER_1KM
            distanceMeters < THRESHOLD_1_TO_5KM -> SAMPLE_COUNT_1_TO_5KM
            distanceMeters < THRESHOLD_5_TO_20KM -> SAMPLE_COUNT_5_TO_20KM
            else -> SAMPLE_COUNT_OVER_20KM
        }

        private fun subsample(array: List<LatLng>, targetCount: Int): List<LatLng> {
            if (array.size <= targetCount || targetCount < 2) return array

            val result = ArrayList<LatLng>(targetCount)
            result.add(array[0])

            val middleCount = targetCount - 2
            if (middleCount > 0) {
                val step = (array.size - 2).toDouble() / (middleCount + 1)
                for (i in 1..middleCount) {
                    result.add(array[(i * step).toInt()])
                }
            }

            result.add(array[array.size - 1])
            return result
        }
    }
}
