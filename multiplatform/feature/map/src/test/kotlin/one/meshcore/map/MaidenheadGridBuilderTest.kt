package one.meshcore.map

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MaidenheadGridBuilderTest {
    private fun buildGrid(
        south: Double,
        north: Double,
        west: Double,
        east: Double,
        widthDp: Double = 4000.0,
        heightDp: Double = 4000.0,
    ): MaidenheadGrid? {
        val (perLon, perLat) = scale(south, north, west, east, widthDp, heightDp)
        return MaidenheadGridBuilder.build(
            south = south,
            north = north,
            west = west,
            east = east,
            dpPerLongitudeDegree = perLon,
            dpPerLatitudeDegree = perLat,
        )
    }

    private fun updateGrid(
        previous: MaidenheadGrid?,
        south: Double,
        north: Double,
        west: Double,
        east: Double,
        widthDp: Double = 4000.0,
        heightDp: Double = 4000.0,
    ): MaidenheadGridBuilder.Update {
        val (perLon, perLat) = scale(south, north, west, east, widthDp, heightDp)
        return MaidenheadGridBuilder.update(
            previous = previous,
            south = south,
            north = north,
            west = west,
            east = east,
            dpPerLongitudeDegree = perLon,
            dpPerLatitudeDegree = perLat,
        )
    }

    private fun scale(
        south: Double,
        north: Double,
        west: Double,
        east: Double,
        widthDp: Double,
        heightDp: Double,
    ): Pair<Double, Double> {
        val lonSpan = MaidenheadGridBuilder.longitudeRanges(west, east)?.sumOf { it.east - it.west } ?: 0.0
        val latSpan = north - south
        val dpPerLon = if (widthDp > 0 && lonSpan > 0) widthDp / lonSpan else 0.0
        val dpPerLat = if (heightDp > 0 && latSpan > 0) heightDp / latSpan else 0.0
        return dpPerLon to dpPerLat
    }

    private fun assertLabelsMatchEncode(grid: MaidenheadGrid) {
        grid.labels.forEach { label ->
            assertEquals(
                MaidenheadLocator.encode(label.latitude, label.longitude, grid.precision),
                label.text,
            )
        }
    }

    private fun assertUniqueLinesAndLabels(grid: MaidenheadGrid) {
        val seenLines = HashSet<String>()
        grid.lines.forEach { line ->
            val key = "%.8f,%.8f,%.8f,%.8f".format(
                line.startLatitude,
                line.startLongitude,
                line.endLatitude,
                line.endLongitude,
            )
            assertTrue(seenLines.add(key), "Duplicate line $key")
        }
        val seenLabels = HashSet<String>()
        grid.labels.forEach { label ->
            val key = "%.8f,%.8f,%s".format(label.latitude, label.longitude, label.text)
            assertTrue(seenLabels.add(key), "Duplicate label $key")
        }
    }

    private fun assertNoSegmentCrossesDateLine(grid: MaidenheadGrid) {
        grid.lines.forEach { line ->
            val west = minOf(line.startLongitude, line.endLongitude)
            val east = maxOf(line.startLongitude, line.endLongitude)
            assertFalse(west < 0.0 && east > 0.0 && (east - west) > 180.0)
        }
    }

    @Test
    fun pacificNorthwestUsesFourCharacters() {
        val grid = assertNotNull(buildGrid(45.0, 51.0, -125.0, -117.0))
        assertEquals(MaidenheadLocator.Precision.SQUARE, grid.precision)
        assertEquals(56, grid.labels.size)
        assertEquals(17, grid.lines.size)
        assertEquals(MaidenheadGrid.LabelStride(column = 1, row = 1), grid.labelStride)
        assertEquals(44.0, grid.coveredSouth)
        assertEquals(52.0, grid.coveredNorth)
        assertEquals(listOf(MaidenheadGrid.LongitudeRange(west = -128.0, east = -114.0)), grid.coveredLongitudeRanges)
        assertLabelsMatchEncode(grid)
    }

    @Test
    fun cityViewUsesSixCharacters() {
        val grid = assertNotNull(buildGrid(47.5, 47.75, -122.5, -122.25))
        assertEquals(MaidenheadLocator.Precision.SUBSQUARE, grid.precision)
        assertEquals(40, grid.labels.size)
        assertEquals(15, grid.lines.size)
        assertLabelsMatchEncode(grid)
    }

    @Test
    fun narrowCityViewStridesLabelsOnGlobalIndices() {
        val first = assertNotNull(buildGrid(47.5, 47.75, -122.5, -122.25, widthDp = 100.0, heightDp = 200.0))
        assertEquals(MaidenheadLocator.Precision.SUBSQUARE, first.precision)
        assertEquals(MaidenheadGrid.LabelStride(column = 2, row = 1), first.labelStride)
        assertEquals(16, first.labels.size)
        assertEquals(15, first.lines.size)
        assertLabelsMatchEncode(first)

        val step = MaidenheadLocator.Precision.SUBSQUARE.longitudeDegrees
        val shifted = assertNotNull(
            buildGrid(47.5, 47.75, -122.5 + step, -122.25 + step, widthDp = 100.0, heightDp = 200.0),
        )
        assertEquals(2, shifted.labelStride?.column)
        val firstNames = first.labels.map { it.text }.toSet()
        val shiftedNames = shifted.labels.map { it.text }.toSet()
        assertEquals(16, firstNames.intersect(shiftedNames).size)
    }

    @Test
    fun nonPositiveScaleKeepsLinesAndDropsNames() {
        val grid = assertNotNull(buildGrid(47.5, 47.75, -122.5, -122.25, widthDp = 0.0, heightDp = 200.0))
        assertEquals(MaidenheadLocator.Precision.SUBSQUARE, grid.precision)
        assertNull(grid.labelStride)
        assertTrue(grid.labels.isEmpty())
        assertEquals(15, grid.lines.size)
    }

    @Test
    fun invalidInputsReturnNullAndUpdateReportsInvalid() {
        val invalidCandidates = listOf(
            buildGrid(Double.NaN, 1.0, 0.0, 1.0),
            buildGrid(1.0, 1.0, 0.0, 1.0),
            buildGrid(2.0, 1.0, 0.0, 1.0),
            buildGrid(0.0, 1.0, 5.0, 5.0),
            buildGrid(0.0, 1.0, 400.0, 0.0),
            buildGrid(0.0, 1.0, Double.POSITIVE_INFINITY, 10.0),
        )
        invalidCandidates.forEach { assertNull(it) }
        assertEquals(MaidenheadGridBuilder.Update.Invalid, updateGrid(null, Double.NaN, 1.0, 0.0, 1.0))
    }

    @Test
    fun nonIntegerViewportDrawsFullSouthAndWestBufferWithNoBlankStrip() {
        val first = assertNotNull(buildGrid(45.001, 50.999, -123.99, -117.5))
        assertEquals(MaidenheadLocator.Precision.SQUARE, first.precision)
        assertEquals(44.0, first.coveredSouth)
        assertEquals(52.0, first.coveredNorth)
        assertEquals(listOf(MaidenheadGrid.LongitudeRange(west = -126.0, east = -114.0)), first.coveredLongitudeRanges)

        assertEquals(MaidenheadGridBuilder.Update.Unchanged, updateGrid(first, 44.5, 50.5, -125.5, -118.0))

        val pannedPast = assertIs<MaidenheadGridBuilder.Update.Replace>(
            updateGrid(first, 43.9, 50.5, -125.5, -118.0),
        )
        assertEquals(42.0, pannedPast.grid.coveredSouth)
    }

    @Test
    fun strideChangeReplacesShape() {
        val wide = assertNotNull(buildGrid(45.0, 51.0, -125.0, -117.0))
        val narrow = assertIs<MaidenheadGridBuilder.Update.Replace>(
            updateGrid(wide, 45.0, 51.0, -125.0, -117.0, widthDp = 100.0, heightDp = 4000.0),
        )
        assertEquals(2, narrow.grid.labelStride?.column)
        assertEquals(wide.precision, narrow.grid.precision)
    }

    @Test
    fun shortViewportStridesRowsAndTallerOneReplacesShape() {
        val short = assertNotNull(buildGrid(47.5, 47.75, -122.5, -122.25, widthDp = 4000.0, heightDp = 80.0))
        assertEquals(MaidenheadLocator.Precision.SUBSQUARE, short.precision)
        assertEquals(MaidenheadGrid.LabelStride(column = 1, row = 2), short.labelStride)
        assertEquals(20, short.labels.size)
        assertLabelsMatchEncode(short)

        val tall = assertIs<MaidenheadGridBuilder.Update.Replace>(
            updateGrid(short, 47.5, 47.75, -122.5, -122.25, widthDp = 4000.0, heightDp = 200.0),
        )
        assertEquals(1, tall.grid.labelStride?.row)
    }

    @Test
    fun zoomingToFinerPrecisionReplacesShape() {
        val continent = assertNotNull(buildGrid(20.0, 50.0, -100.0, -60.0))
        assertEquals(MaidenheadLocator.Precision.FIELD, continent.precision)
        val city = assertIs<MaidenheadGridBuilder.Update.Replace>(
            updateGrid(continent, 30.1, 30.3, -80.2, -80.0),
        )
        assertEquals(MaidenheadLocator.Precision.SUBSQUARE, city.grid.precision)
        assertTrue(city.grid.coveredSouth >= continent.coveredSouth)
        assertTrue(city.grid.coveredNorth <= continent.coveredNorth)
    }

    @Test
    fun northWestAndEastOverflowReplaceShape() {
        val first = assertNotNull(buildGrid(45.0, 51.0, -125.0, -117.0))
        assertIs<MaidenheadGridBuilder.Update.Replace>(updateGrid(first, 45.0, 52.1, -125.0, -117.0))
        assertIs<MaidenheadGridBuilder.Update.Replace>(updateGrid(first, 45.0, 51.0, -129.0, -117.0))
        assertIs<MaidenheadGridBuilder.Update.Replace>(updateGrid(first, 45.0, 51.0, -125.0, -113.0))
    }

    @Test
    fun dateLineViewportReplacesShapeOnlyOutsideBothCoveredRanges() {
        val first = assertNotNull(buildGrid(45.0, 51.0, 170.0, -170.0))
        assertEquals(2, first.coveredLongitudeRanges.size)
        assertEquals(MaidenheadGridBuilder.Update.Unchanged, updateGrid(first, 46.0, 50.0, 172.0, -172.0))
        assertIs<MaidenheadGridBuilder.Update.Replace>(updateGrid(first, 46.0, 50.0, 167.0, -172.0))
    }

    @Test
    fun wideWrappedDateLineDrawsEachMeridianAndLabelOnce() {
        val grid = assertNotNull(buildGrid(20.0, 50.0, 175.0, 170.0))
        assertEquals(MaidenheadLocator.Precision.FIELD, grid.precision)
        assertEquals(listOf(MaidenheadGrid.LongitudeRange(west = -180.0, east = 180.0)), grid.coveredLongitudeRanges)
        assertEquals(90, grid.labels.size)
        assertEquals(24, grid.lines.size)
        assertUniqueLinesAndLabels(grid)
        assertLabelsMatchEncode(grid)
    }

    @Test
    fun positiveUnwrappedLongitudePast180DrawsBothSidesOfDateLine() {
        val grid = assertNotNull(buildGrid(45.0, 51.0, 170.0, 190.0))
        assertEquals(MaidenheadLocator.Precision.SQUARE, grid.precision)
        assertEquals(96, grid.labels.size)
        assertEquals(31, grid.lines.size)
        assertTrue(grid.labels.any { it.longitude > 0.0 })
        assertTrue(grid.labels.any { it.longitude < 0.0 })
        assertNoSegmentCrossesDateLine(grid)
        assertUniqueLinesAndLabels(grid)
        assertLabelsMatchEncode(grid)
    }

    @Test
    fun invalidUpdateDoesNotReplaceDrawnGrid() {
        val first = assertNotNull(buildGrid(45.0, 51.0, -125.0, -117.0))
        assertEquals(MaidenheadGridBuilder.Update.Invalid, updateGrid(first, Double.NaN, 1.0, 0.0, 1.0))
        assertTrue(abs(first.coveredNorth - 52.0) < 1e-9)
    }
}
