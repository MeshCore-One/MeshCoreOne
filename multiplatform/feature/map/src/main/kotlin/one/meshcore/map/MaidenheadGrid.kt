package one.meshcore.map

data class MaidenheadGrid(
    val precision: MaidenheadLocator.Precision,
    val lines: List<Line>,
    val labels: List<Label>,
    val coveredSouth: Double,
    val coveredNorth: Double,
    val coveredLongitudeRanges: List<LongitudeRange>,
    val labelStride: LabelStride?,
) {
    data class Line(
        val startLatitude: Double,
        val startLongitude: Double,
        val endLatitude: Double,
        val endLongitude: Double,
    )

    data class Label(val latitude: Double, val longitude: Double, val text: String)

    data class LongitudeRange(val west: Double, val east: Double)

    data class LabelStride(val column: Int, val row: Int)

    fun covers(south: Double, north: Double, longitudeRanges: List<LongitudeRange>): Boolean {
        if (south < coveredSouth || north > coveredNorth) return false
        if (longitudeRanges.size != coveredLongitudeRanges.size) return false
        return longitudeRanges.zip(coveredLongitudeRanges).all { (seen, covered) ->
            seen.west >= covered.west && seen.east <= covered.east
        }
    }
}
