package one.meshcore.map

import one.meshcore.remotenode.FixedRoundingMode
import one.meshcore.remotenode.LPPSensorType
import one.meshcore.remotenode.LocalizedLengthSymbols
import one.meshcore.remotenode.MeasurementSystem
import one.meshcore.remotenode.formatFixed
import java.text.Normalizer
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

fun foldDiacritics(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
    .replace(COMBINING_MARKS, "")

fun String.containsIgnoringCaseAndDiacritics(query: String): Boolean =
    foldDiacritics(lowercase()).contains(foldDiacritics(query.lowercase()))

fun String.startsWithIgnoringCaseAndDiacritics(prefix: String): Boolean =
    foldDiacritics(lowercase()).startsWith(foldDiacritics(prefix.lowercase()))

private val COMBINING_MARKS = Regex("\\p{Mn}+")

fun haversineMeters(from: LatLng, to: LatLng): Double {
    val lat1 = from.latitude * DEGREES_TO_RADIANS
    val lat2 = to.latitude * DEGREES_TO_RADIANS
    val deltaLat = (to.latitude - from.latitude) * DEGREES_TO_RADIANS
    val deltaLon = (to.longitude - from.longitude) * DEGREES_TO_RADIANS
    val a = (
        sin(deltaLat / 2) * sin(deltaLat / 2) +
            cos(lat1) * cos(lat2) * sin(deltaLon / 2) * sin(deltaLon / 2)
        ).coerceIn(0.0, 1.0)
    return EARTH_RADIUS_METERS * 2 * atan2(sqrt(a), sqrt(1 - a))
}

fun totalDistanceMeters(coordinates: List<LatLng>): Double? {
    if (coordinates.size < MIN_POINTS_FOR_PATH_DISTANCE) return null
    return coordinates.zipWithNext { from, to -> haversineMeters(from, to) }.sum()
}

private const val DEGREES_TO_RADIANS = PI / 180.0
private const val EARTH_RADIUS_METERS = 6_371_000.0
private const val MIN_POINTS_FOR_PATH_DISTANCE = 2

interface GeoHttpClient {
    suspend fun get(url: String): GeoHttpResponse
}

data class GeoHttpResponse(val statusCode: Int, val body: String)

fun formatRoadDistanceMeters(
    meters: Double,
    system: MeasurementSystem,
    symbols: LocalizedLengthSymbols = LocalizedLengthSymbols.LATIN,
): String = when {
    system == MeasurementSystem.IMPERIAL && meters / METERS_PER_MILE >= ROAD_MILES_MIN -> {
        "${formatFixed(meters / METERS_PER_MILE, 1)} ${symbols.mile}"
    }
    system == MeasurementSystem.IMPERIAL -> {
        val converted = LPPSensorType.ALTITUDE.convertedValue(meters, system)
        val digits = LPPSensorType.ALTITUDE.convertedFractionLength(system)
        "${formatFixed(converted, digits)} ${symbols.foot}"
    }
    meters >= METERS_PER_KM -> "${formatFixed(meters / METERS_PER_KM, 1)} ${symbols.kilometer}"
    else -> "${meters.toLong()} ${symbols.meter}"
}

private const val METERS_PER_MILE = 1609.344
private const val METERS_PER_KM = 1000.0
private const val ROAD_MILES_MIN = 0.1

fun formatFixedFraction(value: Double, fractionDigits: Int): String = formatFixed(
    value = value,
    fractionDigits = fractionDigits,
    rounding = FixedRoundingMode.HALF_AWAY_FROM_ZERO,
    preserveNegativeZero = true,
)

fun formatFixed6(value: Double): String = formatFixedFraction(value, FIXED_6_FRACTION_DIGITS)

fun formatCoordinatePair(latitude: Double, longitude: Double): String =
    "${formatFixed6(latitude)}, ${formatFixed6(longitude)}"

fun formatRounded5(value: Double): String {
    val scaled = round(value * ROUNDED_5_SCALE) / ROUNDED_5_SCALE
    return scaled.toString()
}

private const val FIXED_6_FRACTION_DIGITS = 6
private const val ROUNDED_5_SCALE = 100_000.0

data class LatLng(val latitude: Double, val longitude: Double)

fun LatLng.normalizedWorldLongitude(): LatLng {
    if (longitude in MIN_LONGITUDE..MAX_LONGITUDE) return this
    val wrapped = ((longitude - MIN_LONGITUDE) % LONGITUDE_CIRCLE_DEG + LONGITUDE_CIRCLE_DEG) %
        LONGITUDE_CIRCLE_DEG + MIN_LONGITUDE
    return copy(longitude = wrapped)
}

val LatLng.isValid: Boolean
    get() = latitude in MIN_LATITUDE..MAX_LATITUDE && longitude in MIN_LONGITUDE..MAX_LONGITUDE

fun hasUsableCoordinate(latitude: Double, longitude: Double): Boolean {
    if (latitude == 0.0 && longitude == 0.0) return false
    return LatLng(latitude, longitude).isValid
}

const val MIN_LATITUDE = -90.0
const val MAX_LATITUDE = 90.0
const val MIN_LONGITUDE = -180.0
const val MAX_LONGITUDE = 180.0
private const val LONGITUDE_CIRCLE_DEG = 360.0

const val LATITUDE_LIMIT = 90.0

private val IMPERIAL_SCALE_REGIONS = setOf("US", "LR", "MM", "GB")

fun localeUsesMetric(region: String): Boolean = region.uppercase() !in IMPERIAL_SCALE_REGIONS
