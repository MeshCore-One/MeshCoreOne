package one.meshcore.map

import uniffi.mc1_codecs.MaidenheadPrecision
import uniffi.mc1_ffi.buildMaidenheadGrid
import uniffi.mc1_ffi.decodeMaidenhead
import uniffi.mc1_ffi.encodeMaidenhead
import uniffi.mc1_ffi.maidenheadLongitudeRanges
import uniffi.mc1_ffi.maidenheadSpelledOut

data class MaidenheadGridBounds(
    val south: Double,
    val north: Double,
    val west: Double,
    val east: Double,
    val centerLatitude: Double,
    val centerLongitude: Double,
    val precision: MaidenheadLocator.Precision,
)

data class MaidenheadGridLineData(
    val startLatitude: Double,
    val startLongitude: Double,
    val endLatitude: Double,
    val endLongitude: Double,
)

data class MaidenheadGridLabelData(val latitude: Double, val longitude: Double, val text: String)

data class MaidenheadLongitudeRangeData(val west: Double, val east: Double)

data class MaidenheadLabelStrideData(val column: Int, val row: Int)

data class MaidenheadGridData(
    val precision: MaidenheadLocator.Precision,
    val lines: List<MaidenheadGridLineData>,
    val labels: List<MaidenheadGridLabelData>,
    val coveredSouth: Double,
    val coveredNorth: Double,
    val coveredLongitudeRanges: List<MaidenheadLongitudeRangeData>,
    val labelStride: MaidenheadLabelStrideData?,
)

object MaidenheadLocator {
    private const val FIELD_LONGITUDE_SPAN = 20.0
    private const val FIELD_LATITUDE_SPAN = 10.0
    private const val SQUARE_LONGITUDE_SPAN = 2.0
    private const val SQUARE_LATITUDE_SPAN = 1.0
    private const val SUBSQUARE_LONGITUDE_SPAN = 5.0 / 60.0
    private const val SUBSQUARE_LATITUDE_SPAN = 2.5 / 60.0
    private const val EXTENDED_SQUARE_LONGITUDE_SPAN = SUBSQUARE_LONGITUDE_SPAN / 10.0
    private const val EXTENDED_SQUARE_LATITUDE_SPAN = SUBSQUARE_LATITUDE_SPAN / 10.0
    private const val FIELD_COUNT = 18
    private const val SQUARE_COUNT = 10
    private const val SUBSQUARES_PER_SQUARE = 24
    private const val EXTENDED_PER_SUBSQUARE = 10

    enum class Precision(val length: Int) {
        FIELD(2),
        SQUARE(4),
        SUBSQUARE(6),
        EXTENDED_SQUARE(8),
        ;

        val longitudeDegrees: Double
            get() = when (this) {
                FIELD -> FIELD_LONGITUDE_SPAN
                SQUARE -> SQUARE_LONGITUDE_SPAN
                SUBSQUARE -> SUBSQUARE_LONGITUDE_SPAN
                EXTENDED_SQUARE -> EXTENDED_SQUARE_LONGITUDE_SPAN
            }

        val latitudeDegrees: Double
            get() = when (this) {
                FIELD -> FIELD_LATITUDE_SPAN
                SQUARE -> SQUARE_LATITUDE_SPAN
                SUBSQUARE -> SUBSQUARE_LATITUDE_SPAN
                EXTENDED_SQUARE -> EXTENDED_SQUARE_LATITUDE_SPAN
            }

        val axisCellCount: Int
            get() = when (this) {
                FIELD -> FIELD_COUNT
                SQUARE -> FIELD_COUNT * SQUARE_COUNT
                SUBSQUARE -> FIELD_COUNT * SQUARE_COUNT * SUBSQUARES_PER_SQUARE
                EXTENDED_SQUARE -> FIELD_COUNT * SQUARE_COUNT * SUBSQUARES_PER_SQUARE * EXTENDED_PER_SUBSQUARE
            }

        internal fun toFfi(): MaidenheadPrecision = when (this) {
            FIELD -> MaidenheadPrecision.FIELD
            SQUARE -> MaidenheadPrecision.SQUARE
            SUBSQUARE -> MaidenheadPrecision.SUBSQUARE
            EXTENDED_SQUARE -> MaidenheadPrecision.EXTENDED_SQUARE
        }

        companion object {
            internal fun fromFfi(value: MaidenheadPrecision): Precision = when (value) {
                MaidenheadPrecision.FIELD -> FIELD
                MaidenheadPrecision.SQUARE -> SQUARE
                MaidenheadPrecision.SUBSQUARE -> SUBSQUARE
                MaidenheadPrecision.EXTENDED_SQUARE -> EXTENDED_SQUARE
            }
        }
    }

    fun encode(latitude: Double, longitude: Double, precision: Precision = Precision.SUBSQUARE): String? =
        encodeMaidenhead(latitude = latitude, longitude = longitude, precision = precision.toFfi())

    fun decode(locator: String): MaidenheadGridBounds? = decodeMaidenhead(locator)?.let { bounds ->
        MaidenheadGridBounds(
            south = bounds.south,
            north = bounds.north,
            west = bounds.west,
            east = bounds.east,
            centerLatitude = bounds.centerLatitude,
            centerLongitude = bounds.centerLongitude,
            precision = Precision.fromFfi(bounds.precision),
        )
    }

    fun spelledOutForAccessibility(square: String): String = maidenheadSpelledOut(square)

    fun longitudeRanges(west: Double, east: Double): List<MaidenheadLongitudeRangeData>? =
        maidenheadLongitudeRanges(west = west, east = east)?.map {
            MaidenheadLongitudeRangeData(west = it.west, east = it.east)
        }

    fun buildGrid(
        south: Double,
        north: Double,
        west: Double,
        east: Double,
        pointsPerLongitudeDegree: Double,
        pointsPerLatitudeDegree: Double,
    ): MaidenheadGridData? = buildMaidenheadGrid(
        south = south,
        north = north,
        west = west,
        east = east,
        pointsPerLongitudeDegree = pointsPerLongitudeDegree,
        pointsPerLatitudeDegree = pointsPerLatitudeDegree,
    )?.let { grid ->
        MaidenheadGridData(
            precision = Precision.fromFfi(grid.precision),
            lines = grid.lines.map {
                MaidenheadGridLineData(
                    startLatitude = it.startLatitude,
                    startLongitude = it.startLongitude,
                    endLatitude = it.endLatitude,
                    endLongitude = it.endLongitude,
                )
            },
            labels = grid.labels.map {
                MaidenheadGridLabelData(latitude = it.latitude, longitude = it.longitude, text = it.text)
            },
            coveredSouth = grid.coveredSouth,
            coveredNorth = grid.coveredNorth,
            coveredLongitudeRanges = grid.coveredLongitudeRanges.map {
                MaidenheadLongitudeRangeData(west = it.west, east = it.east)
            },
            labelStride = grid.labelStride?.let {
                MaidenheadLabelStrideData(column = it.column.toInt(), row = it.row.toInt())
            },
        )
    }
}
