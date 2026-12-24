package one.meshcore.map

import kotlin.math.floor

object MaidenheadLocator {
    private const val MIN_LATITUDE = -90.0
    private const val MAX_LATITUDE = 90.0
    private const val MIN_LONGITUDE = -180.0
    private const val MAX_LONGITUDE = 180.0
    private const val FIELD_LONGITUDE_SPAN = 20.0
    private const val FIELD_LATITUDE_SPAN = 10.0
    private const val SQUARE_LONGITUDE_SPAN = 2.0
    private const val SQUARE_LATITUDE_SPAN = 1.0
    private const val SUBSQUARE_LONGITUDE_SPAN = 5.0 / 60.0
    private const val SUBSQUARE_LATITUDE_SPAN = 2.5 / 60.0
    private const val LONGITUDE_TICKS_PER_DEGREE = 12.0
    private const val LATITUDE_TICKS_PER_DEGREE = 24.0
    private const val SUBSQUARES_PER_FIELD = 240
    private const val SUBSQUARES_PER_SQUARE = 24
    private const val MAX_SUBSQUARE_TICK = 4319
    private const val FIELD_COUNT = 18
    private const val SQUARE_COUNT = 10
    private const val TICK_EPSILON = 1e-11

    enum class Precision(val length: Int) {
        FIELD(2),
        SQUARE(4),
        SUBSQUARE(6),
        ;

        val longitudeDegrees: Double
            get() = when (this) {
                FIELD -> FIELD_LONGITUDE_SPAN
                SQUARE -> SQUARE_LONGITUDE_SPAN
                SUBSQUARE -> SUBSQUARE_LONGITUDE_SPAN
            }

        val latitudeDegrees: Double
            get() = when (this) {
                FIELD -> FIELD_LATITUDE_SPAN
                SQUARE -> SQUARE_LATITUDE_SPAN
                SUBSQUARE -> SUBSQUARE_LATITUDE_SPAN
            }

        val axisCellCount: Int
            get() = when (this) {
                FIELD -> FIELD_COUNT
                SQUARE -> FIELD_COUNT * SQUARE_COUNT
                SUBSQUARE -> FIELD_COUNT * SQUARE_COUNT * SUBSQUARES_PER_SQUARE
            }
    }

    fun encode(latitude: Double, longitude: Double, precision: Precision = Precision.SUBSQUARE): String? {
        if (!latitude.isFinite() || !longitude.isFinite()) return null
        if (latitude < MIN_LATITUDE || latitude > MAX_LATITUDE) return null
        if (longitude < MIN_LONGITUDE || longitude > MAX_LONGITUDE) return null

        val normalizedLon = if (longitude == MAX_LONGITUDE) MIN_LONGITUDE else longitude
        val lonTick = floor((normalizedLon - MIN_LONGITUDE) * LONGITUDE_TICKS_PER_DEGREE + TICK_EPSILON)
            .toInt()
            .coerceIn(0, MAX_SUBSQUARE_TICK)
        val latTick = floor((latitude - MIN_LATITUDE) * LATITUDE_TICKS_PER_DEGREE + TICK_EPSILON)
            .toInt()
            .coerceIn(0, MAX_SUBSQUARE_TICK)

        val fieldLon = lonTick / SUBSQUARES_PER_FIELD
        val fieldLat = latTick / SUBSQUARES_PER_FIELD
        val lonLetter = fieldLetter(fieldLon) ?: return null
        val latLetter = fieldLetter(fieldLat) ?: return null

        if (precision == Precision.FIELD) {
            return "$lonLetter$latLetter"
        }

        val lonRem = lonTick % SUBSQUARES_PER_FIELD
        val latRem = latTick % SUBSQUARES_PER_FIELD
        val squareLon = lonRem / SUBSQUARES_PER_SQUARE
        val squareLat = latRem / SUBSQUARES_PER_SQUARE
        if (precision == Precision.SQUARE) {
            return "$lonLetter$latLetter$squareLon$squareLat"
        }

        val subLonLetter = subsquareLetter(lonRem % SUBSQUARES_PER_SQUARE) ?: return null
        val subLatLetter = subsquareLetter(latRem % SUBSQUARES_PER_SQUARE) ?: return null
        return "$lonLetter$latLetter$squareLon$squareLat$subLonLetter$subLatLetter"
    }

    fun spelledOutForAccessibility(square: String): String = square.trim().asIterable().joinToString(" ")

    private fun fieldLetter(index: Int): Char? = if (index in 0 until FIELD_COUNT) ('A'.code + index).toChar() else null

    private fun subsquareLetter(index: Int): Char? =
        if (index in 0 until SUBSQUARES_PER_SQUARE) ('a'.code + index).toChar() else null
}
