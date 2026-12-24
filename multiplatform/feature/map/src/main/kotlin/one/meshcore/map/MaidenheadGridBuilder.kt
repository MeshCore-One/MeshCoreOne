package one.meshcore.map

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

object MaidenheadGridBuilder {
    sealed interface Update {
        data object Unchanged : Update

        data class Replace(val grid: MaidenheadGrid) : Update

        data object Invalid : Update
    }

    const val MAX_LABEL_COUNT = 400
    const val SUBSQUARE_SLOT_WIDTH_DP = 48.0
    const val SQUARE_SLOT_WIDTH_DP = 32.0
    const val FIELD_SLOT_WIDTH_DP = 20.0
    const val SLOT_HEIGHT_DP = 18.0

    private const val MIN_LATITUDE = -90.0
    private const val MAX_LATITUDE = 90.0
    private const val MIN_LONGITUDE = -180.0
    private const val MAX_LONGITUDE = 180.0
    private const val FULL_LONGITUDE_SPAN = 360.0
    private const val INDEX_EPSILON = 1e-8
    private const val STRIDE_EPSILON = 1e-9
    private const val MERIDIAN_EPSILON = 1e-9
    private const val CELL_CENTER_OFFSET = 0.5

    fun longitudeRanges(west: Double, east: Double): List<MaidenheadGrid.LongitudeRange>? {
        if (!west.isFinite() || !east.isFinite()) return null
        var adjustedEast = east
        var span = adjustedEast - west
        if (span == 0.0) return null
        if (span < 0.0) {
            span += FULL_LONGITUDE_SPAN
            adjustedEast += FULL_LONGITUDE_SPAN
            if (span < 0.0) return null
        }
        if (span >= FULL_LONGITUDE_SPAN) {
            return listOf(MaidenheadGrid.LongitudeRange(west = MIN_LONGITUDE, east = MAX_LONGITUDE))
        }

        val shifts = floor((west - MIN_LONGITUDE) / FULL_LONGITUDE_SPAN)
        val normalizedWest = west - shifts * FULL_LONGITUDE_SPAN
        val normalizedEast = adjustedEast - shifts * FULL_LONGITUDE_SPAN
        return if (normalizedEast <= MAX_LONGITUDE) {
            listOf(MaidenheadGrid.LongitudeRange(west = normalizedWest, east = normalizedEast))
        } else {
            listOf(
                MaidenheadGrid.LongitudeRange(west = normalizedWest, east = MAX_LONGITUDE),
                MaidenheadGrid.LongitudeRange(west = MIN_LONGITUDE, east = normalizedEast - FULL_LONGITUDE_SPAN),
            )
        }
    }

    fun build(
        south: Double,
        north: Double,
        west: Double,
        east: Double,
        dpPerLongitudeDegree: Double,
        dpPerLatitudeDegree: Double,
    ): MaidenheadGrid? = plan(
        south = south,
        north = north,
        west = west,
        east = east,
        dpPerLongitudeDegree = dpPerLongitudeDegree,
        dpPerLatitudeDegree = dpPerLatitudeDegree,
    )?.let(::materialize)

    fun update(
        previous: MaidenheadGrid?,
        south: Double,
        north: Double,
        west: Double,
        east: Double,
        dpPerLongitudeDegree: Double,
        dpPerLatitudeDegree: Double,
    ): Update {
        val planned = plan(
            south = south,
            north = north,
            west = west,
            east = east,
            dpPerLongitudeDegree = dpPerLongitudeDegree,
            dpPerLatitudeDegree = dpPerLatitudeDegree,
        ) ?: return Update.Invalid
        if (canReusePrevious(previous = previous, south = south, north = north, planned = planned)) {
            return Update.Unchanged
        }
        return Update.Replace(materialize(planned))
    }

    private fun canReusePrevious(previous: MaidenheadGrid?, south: Double, north: Double, planned: Plan): Boolean {
        if (previous == null) return false
        if (previous.precision != planned.precision || previous.labelStride != planned.labelStride) return false
        return previous.covers(south = south, north = north, longitudeRanges = planned.visibleRanges)
    }

    private data class CellBlock(val rowStart: Int, val rowEnd: Int, val columns: List<IntRange>) {
        val cellCount: Int
            get() {
                val rows = rowEnd - rowStart
                return columns.sumOf { range -> rows * (range.last - range.first + 1).coerceAtLeast(0) }
            }
    }

    private data class Plan(
        val precision: MaidenheadLocator.Precision,
        val block: CellBlock,
        val visibleRanges: List<MaidenheadGrid.LongitudeRange>,
        val labelStride: MaidenheadGrid.LabelStride?,
    )

    private fun plan(
        south: Double,
        north: Double,
        west: Double,
        east: Double,
        dpPerLongitudeDegree: Double,
        dpPerLatitudeDegree: Double,
    ): Plan? {
        if (!areValidCoordinates(south, north, west, east) || south >= north) {
            return null
        }
        val visibleRanges = longitudeRanges(west = west, east = east) ?: return null

        for (precision in MaidenheadLocator.Precision.entries.reversed()) {
            val candidate = block(precision = precision, south = south, north = north, ranges = visibleRanges)
            val fits = candidate.cellCount > 0 && candidate.cellCount <= MAX_LABEL_COUNT
            val fieldAlwaysFits = precision == MaidenheadLocator.Precision.FIELD && candidate.cellCount > 0
            if (fits || fieldAlwaysFits) {
                return Plan(
                    precision = precision,
                    block = candidate,
                    visibleRanges = visibleRanges,
                    labelStride = labelStride(
                        precision = precision,
                        dpPerLongitudeDegree = dpPerLongitudeDegree,
                        dpPerLatitudeDegree = dpPerLatitudeDegree,
                    ),
                )
            }
        }
        return null
    }

    private fun labelStride(
        precision: MaidenheadLocator.Precision,
        dpPerLongitudeDegree: Double,
        dpPerLatitudeDegree: Double,
    ): MaidenheadGrid.LabelStride? {
        if (!isPositiveFinite(dpPerLongitudeDegree) || !isPositiveFinite(dpPerLatitudeDegree)) {
            return null
        }
        val column = nameStride(
            slotDp = slotWidthDp(precision),
            cellDp = dpPerLongitudeDegree * precision.longitudeDegrees,
        )
        val row = nameStride(
            slotDp = SLOT_HEIGHT_DP,
            cellDp = dpPerLatitudeDegree * precision.latitudeDegrees,
        )
        if (column <= 0 || row <= 0) return null
        return MaidenheadGrid.LabelStride(column = column, row = row)
    }

    private fun block(
        precision: MaidenheadLocator.Precision,
        south: Double,
        north: Double,
        ranges: List<MaidenheadGrid.LongitudeRange>,
    ): CellBlock {
        val latStep = precision.latitudeDegrees
        val lonStep = precision.longitudeDegrees
        val axisCount = precision.axisCellCount
        val paddedSouth = max(MIN_LATITUDE, south - latStep)
        val paddedNorth = min(MAX_LATITUDE, north + latStep)
        val rows = indexRange(paddedSouth, paddedNorth, origin = MIN_LATITUDE, step = latStep, axisCount = axisCount)
        var columns = ranges.map { range ->
            val paddedWest = max(MIN_LONGITUDE, range.west - lonStep)
            val paddedEast = min(MAX_LONGITUDE, range.east + lonStep)
            indexRange(paddedWest, paddedEast, origin = MIN_LONGITUDE, step = lonStep, axisCount = axisCount)
        }
        if (columns.size == 2 && columns[0].first <= columns[1].last + 1) {
            columns = listOf(0 until axisCount)
        }
        return CellBlock(rowStart = rows.first, rowEnd = rows.last + 1, columns = columns)
    }

    private fun indexRange(
        lowerBoundValue: Double,
        upperBoundValue: Double,
        origin: Double,
        step: Double,
        axisCount: Int,
    ): IntRange {
        val lower = floor((lowerBoundValue - origin) / step + INDEX_EPSILON).toInt().coerceIn(0, axisCount)
        val upper = ceil((upperBoundValue - origin) / step - INDEX_EPSILON).toInt().coerceIn(0, axisCount)
        return lower until max(lower, upper)
    }

    private fun materialize(plan: Plan): MaidenheadGrid {
        val precision = plan.precision
        val candidate = plan.block
        val latStep = precision.latitudeDegrees
        val lonStep = precision.longitudeDegrees

        val lines = mutableListOf<MaidenheadGrid.Line>()
        val labels = mutableListOf<MaidenheadGrid.Label>()
        val coveredLongitudeRanges = mutableListOf<MaidenheadGrid.LongitudeRange>()
        var emittedMeridian = false
        val southEdge = MIN_LATITUDE + candidate.rowStart * latStep
        val northEdge = MIN_LATITUDE + candidate.rowEnd * latStep

        for (column in candidate.columns.filterNot { it.isEmpty() }) {
            val colStart = column.first
            val colEnd = column.last + 1
            val westEdge = MIN_LONGITUDE + colStart * lonStep
            val eastEdge = MIN_LONGITUDE + colEnd * lonStep
            coveredLongitudeRanges += MaidenheadGrid.LongitudeRange(west = westEdge, east = eastEdge)

            for (index in colStart..colEnd) {
                val longitude = MIN_LONGITUDE + index * lonStep
                if (isDateLine(longitude)) {
                    if (!emittedMeridian) {
                        emittedMeridian = true
                        lines += MaidenheadGrid.Line(
                            startLatitude = southEdge,
                            startLongitude = MIN_LONGITUDE,
                            endLatitude = northEdge,
                            endLongitude = MIN_LONGITUDE,
                        )
                    }
                } else {
                    lines += MaidenheadGrid.Line(
                        startLatitude = southEdge,
                        startLongitude = longitude,
                        endLatitude = northEdge,
                        endLongitude = longitude,
                    )
                }
            }

            for (row in candidate.rowStart..candidate.rowEnd) {
                val latitude = MIN_LATITUDE + row * latStep
                lines += MaidenheadGrid.Line(
                    startLatitude = latitude,
                    startLongitude = westEdge,
                    endLatitude = latitude,
                    endLongitude = eastEdge,
                )
            }

            plan.labelStride?.let { stride ->
                emitLabelsForColumnBlock(
                    plan = plan,
                    stride = stride,
                    colRange = colStart until colEnd,
                    labels = labels,
                )
            }
        }

        return MaidenheadGrid(
            precision = precision,
            lines = lines,
            labels = labels,
            coveredSouth = southEdge,
            coveredNorth = northEdge,
            coveredLongitudeRanges = coveredLongitudeRanges,
            labelStride = plan.labelStride,
        )
    }

    private fun emitLabelsForColumnBlock(
        plan: Plan,
        stride: MaidenheadGrid.LabelStride,
        colRange: IntRange,
        labels: MutableList<MaidenheadGrid.Label>,
    ) {
        val precision = plan.precision
        val latStep = precision.latitudeDegrees
        val lonStep = precision.longitudeDegrees
        val rowRange = plan.block.rowStart until plan.block.rowEnd
        for (col in colRange) {
            if (col % stride.column != 0) continue
            for (row in rowRange) {
                if (row % stride.row != 0) continue
                val latitude = MIN_LATITUDE + (row + CELL_CENTER_OFFSET) * latStep
                val longitude = MIN_LONGITUDE + (col + CELL_CENTER_OFFSET) * lonStep
                val text = MaidenheadLocator.encode(
                    latitude = latitude,
                    longitude = longitude,
                    precision = precision,
                )
                if (text != null) {
                    labels += MaidenheadGrid.Label(latitude = latitude, longitude = longitude, text = text)
                }
            }
        }
    }

    private fun areValidCoordinates(south: Double, north: Double, west: Double, east: Double): Boolean {
        val latFinite = south.isFinite() && north.isFinite()
        val lonFinite = west.isFinite() && east.isFinite()
        return latFinite && lonFinite
    }

    private fun isPositiveFinite(value: Double): Boolean = value.isFinite() && value > 0.0

    private fun slotWidthDp(precision: MaidenheadLocator.Precision): Double = when (precision) {
        MaidenheadLocator.Precision.SUBSQUARE -> SUBSQUARE_SLOT_WIDTH_DP
        MaidenheadLocator.Precision.SQUARE -> SQUARE_SLOT_WIDTH_DP
        MaidenheadLocator.Precision.FIELD -> FIELD_SLOT_WIDTH_DP
    }

    private fun nameStride(slotDp: Double, cellDp: Double): Int {
        if (!cellDp.isFinite() || cellDp <= 0.0) return 0
        return max(1, ceil(slotDp / cellDp - STRIDE_EPSILON).toInt())
    }

    private fun isDateLine(longitude: Double): Boolean = abs(abs(longitude) - MAX_LONGITUDE) < MERIDIAN_EPSILON
}
