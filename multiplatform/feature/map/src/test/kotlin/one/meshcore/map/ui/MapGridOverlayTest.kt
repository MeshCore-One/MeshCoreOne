package one.meshcore.map.ui

import one.meshcore.map.MaidenheadGrid
import one.meshcore.map.MaidenheadGridBuilder
import one.meshcore.map.MaidenheadLocator
import one.meshcore.map.MapStyleSelection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MapGridOverlayTest {
    @Test
    fun paletteUsesDarkBasemapOnlyForOnlineDarkStandardStyle() {
        assertTrue(MapStyleSelection.STANDARD.usesDarkBasemap(isDarkMode = true, isOffline = false))
        assertFalse(MapStyleSelection.STANDARD.usesDarkBasemap(isDarkMode = true, isOffline = true))
        assertFalse(MapStyleSelection.STANDARD.usesDarkBasemap(isDarkMode = false, isOffline = false))
        assertFalse(MapStyleSelection.SATELLITE.usesDarkBasemap(isDarkMode = true, isOffline = false))
        assertFalse(MapStyleSelection.TOPO.usesDarkBasemap(isDarkMode = true, isOffline = false))

        val normalLight = GridPalette(isDarkBasemap = false, isHighContrast = false)
        val highContrastLight = GridPalette(isDarkBasemap = false, isHighContrast = true)
        assertTrue(highContrastLight.strokeOpacity > normalLight.strokeOpacity)

        val normalDark = GridPalette(isDarkBasemap = true, isHighContrast = false)
        val highContrastDark = GridPalette(isDarkBasemap = true, isHighContrast = true)
        assertTrue(highContrastDark.strokeOpacity > normalDark.strokeOpacity)
        assertTrue(normalDark.casingColor != normalLight.casingColor)
    }

    @Test
    fun fullSpanParallelsSubdivideAt90DegreeSteps() {
        val fullParallel = MaidenheadGrid.Line(
            startLatitude = 40.0,
            startLongitude = -180.0,
            endLatitude = 40.0,
            endLongitude = 180.0,
        )
        val coords = gridLineCoordinates(fullParallel)
        assertEquals(
            listOf(
                40.0 to -180.0,
                40.0 to -90.0,
                40.0 to 0.0,
                40.0 to 90.0,
                40.0 to 180.0,
            ),
            coords,
        )

        val shortSegment = MaidenheadGrid.Line(
            startLatitude = 40.0,
            startLongitude = -124.0,
            endLatitude = 40.0,
            endLongitude = -122.0,
        )
        assertEquals(listOf(40.0 to -124.0, 40.0 to -122.0), gridLineCoordinates(shortSegment))
    }

    @Test
    fun gridLineCoordinatesAndLabelsClampAndFilterToMercatorLimits() {
        val meridian = MaidenheadGrid.Line(
            startLatitude = -90.0,
            startLongitude = -120.0,
            endLatitude = 90.0,
            endLongitude = -120.0,
        )
        val coords = gridLineCoordinates(meridian)
        assertEquals(-85.051129, coords.first().first, 1e-6)
        assertEquals(85.051129, coords.last().first, 1e-6)

        val grid = MaidenheadGrid(
            precision = MaidenheadLocator.Precision.FIELD,
            lines = listOf(meridian),
            labels = listOf(
                MaidenheadGrid.Label(latitude = 86.0, longitude = -120.0, text = "CR"),
                MaidenheadGrid.Label(latitude = 45.0, longitude = -120.0, text = "DN"),
            ),
            coveredSouth = -90.0,
            coveredNorth = 90.0,
            coveredLongitudeRanges = listOf(MaidenheadGrid.LongitudeRange(-180.0, 180.0)),
            labelStride = MaidenheadGrid.LabelStride(1, 1),
        )
        val features = gridFeatureCollection(grid).features().orEmpty()
        assertEquals(2, features.size)
        val lineFeature = features.first { it.getStringProperty("kind") == "line" }
        assertTrue(lineFeature.geometry() is LineString)
        val labelFeatures = features.filter { it.getStringProperty("kind") == "label" }
        assertEquals(1, labelFeatures.size)
        assertEquals("DN", labelFeatures.single().getStringProperty("text"))
        assertTrue(labelFeatures.single().geometry() is Point)
    }

    @Test
    fun featureCollectionBuildsAllLinesAndLabelsForCityViewport() {
        val grid = assertNotNull(
            MaidenheadGridBuilder.build(
                south = 47.5,
                north = 47.75,
                west = -122.5,
                east = -122.25,
                dpPerLongitudeDegree = 1000.0,
                dpPerLatitudeDegree = 1000.0,
            ),
        )
        val features = gridFeatureCollection(grid).features().orEmpty()
        val lineCount = features.count { it.getStringProperty("kind") == "line" }
        val labelCount = features.count { it.getStringProperty("kind") == "label" }
        assertEquals(grid.lines.size, lineCount)
        assertEquals(grid.labels.size, labelCount)
    }
}
