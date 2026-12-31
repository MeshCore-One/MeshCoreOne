package one.meshcore.map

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

    fun longitudeRanges(west: Double, east: Double): List<MaidenheadGrid.LongitudeRange>? =
        MaidenheadLocator.longitudeRanges(west = west, east = east)?.map {
            MaidenheadGrid.LongitudeRange(west = it.west, east = it.east)
        }

    fun build(
        south: Double,
        north: Double,
        west: Double,
        east: Double,
        dpPerLongitudeDegree: Double,
        dpPerLatitudeDegree: Double,
    ): MaidenheadGrid? = MaidenheadLocator.buildGrid(
        south = south,
        north = north,
        west = west,
        east = east,
        pointsPerLongitudeDegree = dpPerLongitudeDegree,
        pointsPerLatitudeDegree = dpPerLatitudeDegree,
    )?.let(::toGrid)

    fun update(
        previous: MaidenheadGrid?,
        south: Double,
        north: Double,
        west: Double,
        east: Double,
        dpPerLongitudeDegree: Double,
        dpPerLatitudeDegree: Double,
    ): Update {
        val visibleRanges = longitudeRanges(west = west, east = east) ?: return Update.Invalid
        val built = build(
            south = south,
            north = north,
            west = west,
            east = east,
            dpPerLongitudeDegree = dpPerLongitudeDegree,
            dpPerLatitudeDegree = dpPerLatitudeDegree,
        ) ?: return Update.Invalid
        if (
            previous != null &&
            previous.precision == built.precision &&
            previous.labelStride == built.labelStride
        ) {
            val coversVisible = previous.covers(
                south = south,
                north = north,
                longitudeRanges = visibleRanges,
            )
            if (coversVisible) return Update.Unchanged
        }
        return Update.Replace(built)
    }

    private fun toGrid(data: MaidenheadGridData): MaidenheadGrid = MaidenheadGrid(
        precision = data.precision,
        lines = data.lines.map {
            MaidenheadGrid.Line(
                startLatitude = it.startLatitude,
                startLongitude = it.startLongitude,
                endLatitude = it.endLatitude,
                endLongitude = it.endLongitude,
            )
        },
        labels = data.labels.map {
            MaidenheadGrid.Label(latitude = it.latitude, longitude = it.longitude, text = it.text)
        },
        coveredSouth = data.coveredSouth,
        coveredNorth = data.coveredNorth,
        coveredLongitudeRanges = data.coveredLongitudeRanges.map {
            MaidenheadGrid.LongitudeRange(west = it.west, east = it.east)
        },
        labelStride = data.labelStride?.let { MaidenheadGrid.LabelStride(column = it.column, row = it.row) },
    )
}
