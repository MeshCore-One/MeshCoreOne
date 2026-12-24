package one.meshcore.map.ui

import one.meshcore.map.LineStyle
import one.meshcore.map.MaidenheadGrid
import one.meshcore.map.MaidenheadGridBuilder
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import android.graphics.Color as AndroidColor

internal const val GRID_SOURCE_ID = "mc1-grid"
internal const val GRID_CASING_LAYER_ID = "mc1-grid-casing"
internal const val GRID_STROKE_LAYER_ID = "mc1-grid-stroke"
internal const val GRID_LABELS_LAYER_ID = "mc1-grid-labels"

internal data class GridPalette(val isDarkBasemap: Boolean, val isHighContrast: Boolean) {
    val casingColor: Int
        get() = if (isDarkBasemap) DARK_CASING_COLOR else AndroidColor.WHITE

    val casingOpacity: Float
        get() = if (isDarkBasemap) DARK_CASING_OPACITY else LIGHT_CASING_OPACITY

    val strokeColor: Int
        get() = if (isDarkBasemap) AndroidColor.WHITE else AndroidColor.BLACK

    val strokeOpacity: Float
        get() = when {
            isDarkBasemap && isHighContrast -> DARK_STROKE_HIGH_CONTRAST_OPACITY
            isDarkBasemap -> DARK_STROKE_OPACITY
            isHighContrast -> LIGHT_STROKE_HIGH_CONTRAST_OPACITY
            else -> LIGHT_STROKE_OPACITY
        }

    val labelColor: Int
        get() = when {
            isDarkBasemap && isHighContrast -> AndroidColor.WHITE
            isDarkBasemap -> DARK_LABEL_COLOR
            else -> AndroidColor.BLACK
        }

    val haloColor: Int
        get() = if (isDarkBasemap) DARK_HALO_COLOR else AndroidColor.WHITE

    private companion object {
        const val LIGHT_CASING_OPACITY = 0.8f
        const val LIGHT_STROKE_OPACITY = 0.55f
        const val LIGHT_STROKE_HIGH_CONTRAST_OPACITY = 0.8f

        val DARK_CASING_COLOR = AndroidColor.rgb(15, 15, 15)
        const val DARK_CASING_OPACITY = 0.75f
        const val DARK_STROKE_OPACITY = 0.4f
        const val DARK_STROKE_HIGH_CONTRAST_OPACITY = 0.7f
        val DARK_LABEL_COLOR = AndroidColor.argb(235, 235, 235, 235)
        val DARK_HALO_COLOR = AndroidColor.argb(230, 15, 15, 15)
    }
}

private object GridFeatureProps {
    const val KIND = "kind"
    const val LINE = "line"
    const val LABEL = "label"
    const val TEXT = "text"
}

private object GridProjection {
    const val MAX_MERCATOR_LATITUDE = 85.051129
    const val METERS_PER_LATITUDE_DEGREE = 111_320.0
    const val MIN_COSINE_LATITUDE = 0.01
    const val FULL_SPAN_DEGREES = 360.0
    const val FULL_SPAN_EPSILON = 1e-6
    const val SUBDIVISION_STEP_DEGREES = 90.0
    const val SEMICIRCLE_DEGREES = 180.0
}

private object GridPaint {
    const val CASING_WIDTH = 3.0f
    const val STROKE_WIDTH = 1.0f
    const val LABEL_FONT_SIZE = 12.0f
    const val HALO_WIDTH = 1.5f
    const val HALO_BLUR = 0.0f
}

private val GRID_LAYER_IDS = listOf(GRID_CASING_LAYER_ID, GRID_STROKE_LAYER_ID, GRID_LABELS_LAYER_ID)
private val GRID_ANCHOR_CANDIDATES = listOf(
    "$LINE_LAYER_PREFIX-${LineStyle.LOS.rawValue}-casing",
    CLUSTER_CIRCLE_LAYER_ID,
    LAYER_ID,
    FIXED_LAYER_ID,
)

internal fun MapLibreHostState.syncGrid(map: MapLibreMap, styleOverride: Style? = null) {
    val style = styleOverride ?: map.style ?: return
    if (gridAppliedForStyle !== style) {
        gridAppliedForStyle = style
        gridPad = null
        lastAppliedShowsGrid = null
        lastAppliedGridPalette = null
    }

    if (!currentShowsGrid) {
        if (style.getSource(GRID_SOURCE_ID) != null && lastAppliedShowsGrid != false) {
            setGridVisible(style, visible = false)
        }
        lastAppliedShowsGrid = false
        return
    }

    val bounds = map.projection.visibleRegion.latLngBounds
    val south = bounds.latitudeSouth
    val north = bounds.latitudeNorth
    val west = bounds.longitudeWest
    val east = bounds.longitudeEast
    val (dpPerLon, dpPerLat) = gridPointScale(map, centerLatitude = (south + north) / 2.0, density = pinSprites.density)

    val existing = style.getSourceAs<GeoJsonSource>(GRID_SOURCE_ID)
    if (existing != null) {
        if (lastAppliedShowsGrid != true) {
            setGridVisible(style, visible = true)
            lastAppliedShowsGrid = true
        }
        if (lastAppliedGridPalette != currentGridPalette) {
            applyGridPaint(style, currentGridPalette)
            lastAppliedGridPalette = currentGridPalette
        }
        val update = MaidenheadGridBuilder.update(
            previous = gridPad,
            south = south,
            north = north,
            west = west,
            east = east,
            dpPerLongitudeDegree = dpPerLon,
            dpPerLatitudeDegree = dpPerLat,
        )
        if (update is MaidenheadGridBuilder.Update.Replace) {
            existing.setGeoJson(gridFeatureCollection(update.grid))
            gridPad = update.grid
        }
        return
    }

    val grid = MaidenheadGridBuilder.build(
        south = south,
        north = north,
        west = west,
        east = east,
        dpPerLongitudeDegree = dpPerLon,
        dpPerLatitudeDegree = dpPerLat,
    ) ?: return

    style.addSource(GeoJsonSource(GRID_SOURCE_ID, gridFeatureCollection(grid)))
    val palette = currentGridPalette
    val layers = makeGridLayers(palette)
    insertGridLayersBelowOverlays(style, layers)
    gridPad = grid
    lastAppliedShowsGrid = true
    lastAppliedGridPalette = palette
}

private fun gridPointScale(map: MapLibreMap, centerLatitude: Double, density: Float): Pair<Double, Double> {
    if (!centerLatitude.isFinite() || density <= 0f) return 0.0 to 0.0
    val metersPerPixel = map.projection.getMetersPerPixelAtLatitude(centerLatitude)
    val metersPerDp = metersPerPixel * density.toDouble()
    if (!metersPerDp.isFinite() || metersPerDp <= 0.0) return 0.0 to 0.0
    val cosLat = max(
        cos(centerLatitude * PI / GridProjection.SEMICIRCLE_DEGREES),
        GridProjection.MIN_COSINE_LATITUDE,
    )
    val dpPerLat = GridProjection.METERS_PER_LATITUDE_DEGREE / metersPerDp
    val dpPerLon = (GridProjection.METERS_PER_LATITUDE_DEGREE * cosLat) / metersPerDp
    return dpPerLon to dpPerLat
}

private fun setGridVisible(style: Style, visible: Boolean) {
    val visibility = MapPinLayers.visibility(visible)
    for (id in GRID_LAYER_IDS) {
        style.getLayer(id)?.setProperties(visibility)
    }
}

private fun makeGridLayers(palette: GridPalette): List<org.maplibre.android.style.layers.Layer> {
    val lineFilter = Expression.eq(Expression.get(GridFeatureProps.KIND), Expression.literal(GridFeatureProps.LINE))
    val labelFilter = Expression.eq(Expression.get(GridFeatureProps.KIND), Expression.literal(GridFeatureProps.LABEL))

    val casing = LineLayer(GRID_CASING_LAYER_ID, GRID_SOURCE_ID)
        .withFilter(lineFilter)
        .withProperties(
            PropertyFactory.lineWidth(GridPaint.CASING_WIDTH),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
        )

    val stroke = LineLayer(GRID_STROKE_LAYER_ID, GRID_SOURCE_ID)
        .withFilter(lineFilter)
        .withProperties(
            PropertyFactory.lineWidth(GridPaint.STROKE_WIDTH),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
        )

    val labels = SymbolLayer(GRID_LABELS_LAYER_ID, GRID_SOURCE_ID)
        .withFilter(labelFilter)
        .withProperties(
            PropertyFactory.textField(Expression.get(GridFeatureProps.TEXT)),
            PropertyFactory.textFont(arrayOf(MAP_FONT_NAME)),
            PropertyFactory.textSize(GridPaint.LABEL_FONT_SIZE),
            PropertyFactory.textHaloWidth(GridPaint.HALO_WIDTH),
            PropertyFactory.textHaloBlur(GridPaint.HALO_BLUR),
            PropertyFactory.textAllowOverlap(true),
            PropertyFactory.textIgnorePlacement(true),
        )

    configureGridPaint(casing = casing, stroke = stroke, labels = labels, palette = palette)
    return listOf(casing, stroke, labels)
}

private fun insertGridLayersBelowOverlays(style: Style, layers: List<org.maplibre.android.style.layers.Layer>) {
    val anchorId = GRID_ANCHOR_CANDIDATES.firstOrNull { style.getLayer(it) != null }
    for (layer in layers) {
        if (anchorId != null) {
            style.addLayerBelow(layer, anchorId)
        } else {
            style.addLayer(layer)
        }
    }
}

private fun applyGridPaint(style: Style, palette: GridPalette) {
    val casing = style.getLayer(GRID_CASING_LAYER_ID) as? LineLayer ?: return
    val stroke = style.getLayer(GRID_STROKE_LAYER_ID) as? LineLayer ?: return
    val labels = style.getLayer(GRID_LABELS_LAYER_ID) as? SymbolLayer ?: return
    configureGridPaint(casing = casing, stroke = stroke, labels = labels, palette = palette)
}

private fun configureGridPaint(casing: LineLayer, stroke: LineLayer, labels: SymbolLayer, palette: GridPalette) {
    casing.setProperties(
        PropertyFactory.lineColor(palette.casingColor),
        PropertyFactory.lineOpacity(palette.casingOpacity),
    )
    stroke.setProperties(
        PropertyFactory.lineColor(palette.strokeColor),
        PropertyFactory.lineOpacity(palette.strokeOpacity),
    )
    labels.setProperties(
        PropertyFactory.textColor(palette.labelColor),
        PropertyFactory.textHaloColor(palette.haloColor),
    )
}

internal fun gridFeatureCollection(grid: MaidenheadGrid): FeatureCollection {
    val features = ArrayList<Feature>(grid.lines.size + grid.labels.size)
    for (line in grid.lines) {
        val points = gridLineCoordinates(line).map { (lat, lon) -> Point.fromLngLat(lon, lat) }
        val feature = Feature.fromGeometry(LineString.fromLngLats(points))
        feature.addStringProperty(GridFeatureProps.KIND, GridFeatureProps.LINE)
        features += feature
    }
    val limit = GridProjection.MAX_MERCATOR_LATITUDE
    for (label in grid.labels) {
        if (label.latitude !in -limit..limit) continue
        val feature = Feature.fromGeometry(Point.fromLngLat(label.longitude, label.latitude))
        feature.addStringProperty(GridFeatureProps.KIND, GridFeatureProps.LABEL)
        feature.addStringProperty(GridFeatureProps.TEXT, label.text)
        features += feature
    }
    return FeatureCollection.fromFeatures(features)
}

internal fun gridLineCoordinates(line: MaidenheadGrid.Line): List<Pair<Double, Double>> {
    val limit = GridProjection.MAX_MERCATOR_LATITUDE
    val startLat = line.startLatitude.coerceIn(-limit, limit)
    val endLat = line.endLatitude.coerceIn(-limit, limit)
    val start = startLat to line.startLongitude
    val end = endLat to line.endLongitude
    val span = line.endLongitude - line.startLongitude
    if (abs(span) < GridProjection.FULL_SPAN_DEGREES - GridProjection.FULL_SPAN_EPSILON) {
        return listOf(start, end)
    }

    val coords = mutableListOf(start)
    var longitude = line.startLongitude
    val step = if (span > 0.0) GridProjection.SUBDIVISION_STEP_DEGREES else -GridProjection.SUBDIVISION_STEP_DEGREES
    while (abs(line.endLongitude - longitude) > GridProjection.SUBDIVISION_STEP_DEGREES) {
        longitude += step
        coords += startLat to longitude
    }
    coords += end
    return coords
}
