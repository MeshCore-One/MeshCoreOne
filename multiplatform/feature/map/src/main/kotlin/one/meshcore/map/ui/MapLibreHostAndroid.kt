package one.meshcore.map.ui

import android.content.Context
import android.graphics.PointF
import android.graphics.RectF
import android.view.Gravity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import one.meshcore.map.AppliedMapContent
import one.meshcore.map.CoordinateBounds
import one.meshcore.map.LineStyle
import one.meshcore.map.MAP_LABEL_ENGLISH
import one.meshcore.map.MaidenheadGrid
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapClustering
import one.meshcore.map.MapContent
import one.meshcore.map.MapContentApplyAction
import one.meshcore.map.MapLibreRuntime
import one.meshcore.map.MapLine
import one.meshcore.map.MapPinIcon
import one.meshcore.map.MapPinPalette
import one.meshcore.map.MapPinShape
import one.meshcore.map.MapPoint
import one.meshcore.map.MapStyleSelection
import one.meshcore.map.MapTileUrls
import one.meshcore.map.OFFLINE_SELECTION_PADDING_DP
import one.meshcore.map.PinStyle
import one.meshcore.map.android.locationAuthorizationStatus
import one.meshcore.map.basemapStyleUrl
import one.meshcore.map.canFrameInitialCamera
import one.meshcore.map.currentPaddedSelection
import one.meshcore.map.featureProperties
import one.meshcore.map.isAuthorized
import one.meshcore.map.isLiveTrail
import one.meshcore.map.isValid
import one.meshcore.map.localizedMapLabel
import one.meshcore.map.mapContentApplyAction
import one.meshcore.map.mapLabelLanguageCode
import one.meshcore.map.mapLabelTextFrom
import one.meshcore.map.mapLinePaint
import one.meshcore.map.mapPinHopBadge
import one.meshcore.map.mapPinIconName
import one.meshcore.map.nameFields
import one.meshcore.map.normalizedWorldLongitude
import one.meshcore.map.partitionByClusterable
import one.meshcore.map.rasterMaxZoom
import one.meshcore.map.resolveMapIsDark
import one.meshcore.theme.LocalUseDarkTheme
import one.meshcore.ui.LocalHighContrast
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.ImageContent
import org.maplibre.android.maps.ImageStretches
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.Layer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.PropertyValue
import org.maplibre.android.style.layers.RasterLayer
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.style.sources.RasterSource
import org.maplibre.android.style.sources.TileSet
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import kotlin.math.hypot
import android.graphics.Color as AndroidColor
import one.meshcore.map.LatLng as MeshLatLng

internal const val SOURCE_ID = "mc1-contacts"
internal const val LAYER_ID = "mc1-contacts-circles"
internal const val ICON_LAYER_ID = "mc1-contacts-icons"
internal const val LABEL_LAYER_ID = "mc1-contacts-labels"
internal const val BADGE_LAYER_ID = "mc1-contacts-badges"
internal const val CLUSTER_CIRCLE_LAYER_ID = "mc1-contacts-cluster-circles"
internal const val CLUSTER_LABEL_LAYER_ID = "mc1-contacts-cluster-labels"
internal const val FIXED_SOURCE_ID = "mc1-contacts-fixed"
internal const val FIXED_LAYER_ID = "mc1-contacts-fixed-circles"
internal const val FIXED_ICON_LAYER_ID = "mc1-contacts-fixed-icons"
internal const val FIXED_LABEL_LAYER_ID = "mc1-contacts-fixed-labels"
internal const val FIXED_BADGE_LAYER_ID = "mc1-contacts-fixed-badges"
internal const val LINE_SOURCE_ID = "mc1-lines"
internal const val LINE_LAYER_PREFIX = "mc1-lines"

internal const val PROP_ID = "id"
internal const val PROP_PIN_STYLE = "pinStyle"
internal const val PROP_LINE_STYLE = "lineStyle"
internal const val PROP_LINE_COLOR = "lineColor"
internal const val PROP_ICON = "icon"
internal const val PROP_ANCHOR = "anchor"
internal const val PROP_LABEL = "label"
internal const val PROP_LABEL_SPRITE = "labelSprite"

// Both renderers read these attribute names, so the wire shape stays the same.
internal const val PROP_HOP_INDEX = "hopIndex"
internal const val PROP_BADGE_TEXT = "badgeText"
internal const val PROP_SEGMENT_OPACITY = "segmentOpacity"

internal const val PROP_POINT_COUNT = "point_count"
internal const val CIRCLE_RADIUS = 8f
internal const val CIRCLE_STROKE_WIDTH = 2f
internal const val CLUSTER_CIRCLE_OPACITY = 1f
internal const val CLUSTER_STROKE_WIDTH = 2f
private const val COLOR_CHANNEL_MAX = 255

internal const val CLUSTER_STROKE_ALPHA = 204
internal const val CLUSTER_LABEL_TEXT_SIZE = 14f
internal const val DENSITY_EPSILON = 0.01f
internal const val PILL_CORNER_FRACTION = 0.4f

internal const val MAP_FONT_NAME = "Noto Sans Regular"

internal const val LOS_ENDPOINT_A = "A"
internal const val LOS_ENDPOINT_B = "B"

internal const val ICON_PILL = "mc1-pill-bg"

internal const val PIN_STYLE_IMAGE_PREFIX = "mc1-pin-"

internal const val LABEL_SPRITE_PREFIX = "label-"

internal fun labelSpriteName(label: String): String = LABEL_SPRITE_PREFIX + label

internal const val LABEL_LIFT_PX = -46f

internal const val LABEL_SORT_KEY_DEFAULT = 0f

internal const val BADGE_TEXT_SIZE = 11f
internal const val BADGE_FIT_PADDING_VERTICAL = 2f
internal const val BADGE_FIT_PADDING_HORIZONTAL = 8f

internal const val LINE_CASING_OPACITY = 0.8f

internal val LOCATION_DOT_PALETTE_LIGHT = intArrayOf(0xA19687, 0xB68F68, 0xD17A47, 0xE76740, 0xF55E47)
internal val LOCATION_DOT_PALETTE_DARK = intArrayOf(0xB1A695, 0xC59E77, 0xD8885A, 0xED7C5A, 0xF87662)

internal const val BOUNDS_PADDING_PX = 80
internal const val SINGLE_POINT_ZOOM = 12.0
internal const val SATELLITE_SOURCE_ID = "mc1-satellite-tiles"
internal const val SATELLITE_LAYER_ID = "mc1-satellite-layer"
internal const val TOPO_SOURCE_ID = "mc1-topo-tiles"
internal const val TOPO_LAYER_ID = "mc1-topo-layer"
internal const val RASTER_TILE_SIZE = 256
internal const val TILEJSON_VERSION = "2.1.0"

internal const val ESRI_ATTRIBUTION = "<a href=\"https://www.esri.com\">Esri</a>"
internal const val OPEN_TOPO_MAP_ATTRIBUTION = "<a href=\"https://opentopomap.org\">OpenTopoMap</a>"

object AndroidMapLibreHostRenderer : MapLibreHostRenderer {
    @Composable
    override fun Host(config: MapHostConfig, modifier: Modifier) =
        AndroidMapLibreHost(config = config, modifier = modifier)
}

@Composable
fun AndroidMapLibreHost(config: MapHostConfig, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val bottomOverlayClearancePx = with(LocalDensity.current) { config.bottomOverlayClearance.roundToPx() }
    val latestOnCameraIdle by rememberUpdatedState(config.onCameraIdle)
    val latestOnPointClick by rememberUpdatedState(config.onPointClick)
    val latestOnMapClick by rememberUpdatedState(config.onMapClick)
    val latestOnMapLongPress by rememberUpdatedState(config.onMapLongPress)
    val latestOnStyleLoadingChange by rememberUpdatedState(config.onStyleLoadingChange)
    val latestOfflineSelectionReporter by rememberUpdatedState(LocalOfflineMapSelectionReporter.current)
    val latestProjectionSink by rememberUpdatedState(LocalMapProjectionSink.current)
    val latestOnLineClick by rememberUpdatedState(LocalMapLineClickHandler.current)
    val pitchEnabled = LocalMapPitchEnabled.current
    val hostState = remember(context) {
        MapLibreHostState(
            onCameraIdle = { latestOnCameraIdle?.invoke(it) },
            onPointClick = { latestOnPointClick?.invoke(it) },
            onMapClick = { latestOnMapClick?.invoke(it) },
            onMapLongPress = { latestOnMapLongPress?.invoke(it) },
        )
    }

    val mapView = remember(context) {
        MapLibreRuntime.initialize(context.applicationContext)
        MapView(context).apply {
            onCreate(null)
            addOnCanRemoveUnusedStyleImageListener { imageId ->
                MapPinLayers.canRemoveUnusedStyleImage(imageId)
            }
            addOnDidFailLoadingMapListener { hostState.onStyleLoadFailed() }
        }
    }
    BindMapViewLifecycle(mapView, hostState)
    val chromeDark = LocalUseDarkTheme.current
    val highContrast = LocalHighContrast.current
    val basemapDark = resolveMapIsDark(config.colorSchemePreference, chromeDark)
    val gridPalette = GridPalette(
        isDarkBasemap = config.style.usesDarkBasemap(isDarkMode = basemapDark, isOffline = config.isOffline),
        isHighContrast = highContrast,
    )
    val styleUrl = basemapStyleUrl(
        style = config.style,
        preference = config.colorSchemePreference,
        systemDark = chromeDark,
        isOffline = config.isOffline,
    )
    hostState.isDarkBasemap = basemapDark
    AndroidView(
        factory = { mapView },
        modifier = modifier.fillMaxSize(),
        update = { view ->
            if (hostState.isMapDestroyed) return@AndroidView
            hostState.offlineSelectionReporter = latestOfflineSelectionReporter
            hostState.projectionSink = latestProjectionSink
            hostState.onLineClick = { latestOnLineClick?.invoke(it) }
            hostState.currentShowsGrid = config.showsGrid
            hostState.currentGridPalette = gridPalette
            val applyUpdate: (MapLibreMap) -> Unit = { map ->
                if (!hostState.isMapDestroyed) {
                    hostState.bindOfflineSelection(map, view)
                    hostState.bindProjectionObserver(map, view)
                    hostState.ensureMap(map)
                    hostState.applyGestures(map, config.interactive, pitchEnabled)
                    hostState.applyChrome(
                        map,
                        config.interactive,
                        view.resources.displayMetrics.density,
                        bottomOverlayClearancePx,
                    )
                    hostState.applyNorthLock(map, config.interactive, config.northLocked)
                    hostState.applyStyleAndPoints(
                        map = map,
                        content = MapContent(styleUrl = styleUrl, points = config.points, lines = config.lines),
                        pass = StyleLoadPass(
                            initialCamera = config.initialCamera,
                            showLabels = config.showLabels,
                            showsUserLocation = config.showsUserLocation,
                            context = context,
                            onStyleLoadingChange = { latestOnStyleLoadingChange?.invoke(it) },
                        ),
                    )
                    hostState.applyCameraTarget(map, config.cameraTarget, config.cameraTargetVersion)
                    hostState.applyShowsUserLocation(map, context, config.showsUserLocation)
                    hostState.updateLabelVisibility(map, config.showLabels)
                    if (hostState.mapStyleSelection != config.style) {
                        hostState.mapStyleSelection = config.style
                        hostState.updateRasterVisibility(map)
                    }
                    hostState.syncGrid(map)
                    hostState.publishOfflineSelection(map, view)
                }
            }
            val readyMap = hostState.boundMap
            if (readyMap != null) {
                applyUpdate(readyMap)
            } else {
                hostState.pendingUpdate = applyUpdate
                if (!hostState.mapAsyncRequested) {
                    hostState.mapAsyncRequested = true
                    view.getMapAsync { map ->
                        if (hostState.isMapDestroyed) return@getMapAsync
                        hostState.boundMap = map
                        val pending = hostState.pendingUpdate
                        hostState.pendingUpdate = null
                        pending?.invoke(map)
                    }
                }
            }
        },
    )
}

internal data class PinLayerIds(
    val sourceId: String,
    val circleLayerId: String,
    val iconLayerId: String,
    val labelLayerId: String,
    val badgeLayerId: String,
)

internal data class StyleLoadPass(
    val initialCamera: MapCameraRegion?,
    val showLabels: Boolean,
    val showsUserLocation: Boolean,
    val context: Context,
    val onStyleLoadingChange: (Boolean) -> Unit,
)

internal class MapLibreHostState(
    val onCameraIdle: (MapCameraRegion) -> Unit,
    val onPointClick: (String) -> Unit,
    val onMapClick: (MeshLatLng) -> Unit,
    val onMapLongPress: (MeshLatLng) -> Unit,
) {
    internal var mapLifecycleState = Lifecycle.State.CREATED
    internal val isMapStarted get() = mapLifecycleState.isAtLeast(Lifecycle.State.STARTED)
    internal val isMapDestroyed get() = mapLifecycleState == Lifecycle.State.DESTROYED
    internal var boundMap: MapLibreMap? = null
    internal var mapAsyncRequested = false
    internal var pendingUpdate: ((MapLibreMap) -> Unit)? = null
    internal var mapBound = false

    internal var currentContent = MapContent(styleUrl = "", points = emptyList(), lines = emptyList())
    internal var appliedContent = AppliedMapContent()
    internal var appliedContentStyle: Style? = null

    internal var currentPass: StyleLoadPass? = null
    internal var lastCameraTarget: MapCameraRegion? = null
    internal var lastCameraTargetVersion = 0
    internal var iconsRegisteredForStyle: Style? = null
    internal var lastGesturesInteractive: Boolean? = null
    internal var lastPitchEnabled: Boolean? = null
    internal var lastChromeInteractive: Boolean? = null
    internal var lastChromeDensity: Float = Float.NaN
    internal var lastBottomOverlayClearancePx: Int = Int.MIN_VALUE
    internal var lastNorthLockInteractive: Boolean? = null
    internal var lastNorthLocked: Boolean? = null
    internal var lastAppliedLabelsStyle: Style? = null
    internal var lastAppliedShowLabels: Boolean? = null

    internal val registeredHopIcons = mutableSetOf<String>()

    internal val registeredLabelIcons = mutableSetOf<String>()
    internal var pinSprites = MapPinSprites(density = 1f)
    internal var locationComponentStyle: Style? = null

    var isDarkBasemap = false
    internal var hasFramed = false
    internal var userGestureMove = false
    internal var programmaticMove = false
    var mapStyleSelection: MapStyleSelection = MapStyleSelection.STANDARD

    var offlineSelectionReporter: ((CoordinateBounds?) -> Unit)? = null
    var offlineSelectionBound = false
    var lastOfflineSelection: CoordinateBounds? = null

    var projectionSink: ((MapProjectionHandle?, Long) -> Unit)? = null
    var onLineClick: ((String) -> Unit)? = null
    var projectionBound = false
    var projectionRevision = 0L

    internal var currentShowsGrid = false
    internal var currentGridPalette = GridPalette(isDarkBasemap = false, isHighContrast = false)
    internal var gridPad: MaidenheadGrid? = null
    internal var gridAppliedForStyle: Style? = null
    internal var lastAppliedShowsGrid: Boolean? = null
    internal var lastAppliedGridPalette: GridPalette? = null
}

internal fun MapLibreHostState.bindProjectionObserver(map: MapLibreMap, view: MapView) {
    if (projectionBound) return
    projectionBound = true
    val handle = object : MapProjectionHandle {
        override fun project(latLng: MeshLatLng): Offset? {
            if (!latLng.isValid) return null
            val pt = map.projection.toScreenLocation(LatLng(latLng.latitude, latLng.longitude))
            if (!pt.x.isFinite() || !pt.y.isFinite()) return null
            return Offset(pt.x, pt.y)
        }

        override val bearingDegrees: Double
            get() = map.cameraPosition.bearing
    }
    val emit = {
        val sink = projectionSink
        if (sink != null) {
            projectionRevision += 1L
            sink(handle, projectionRevision)
        }
    }
    map.addOnCameraMoveListener { emit() }
    map.addOnCameraIdleListener { emit() }
    view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> emit() }
    emit()
}

internal fun hasLocationPermission(context: Context): Boolean = context.locationAuthorizationStatus().isAuthorized

internal fun regionFromVisibleBounds(map: MapLibreMap): MapCameraRegion? {
    val bounds = map.projection.visibleRegion.latLngBounds
    val center = bounds.center
    val spanLat = bounds.latitudeSpan
    val spanLon = bounds.longitudeSpan
    if (!isPositiveFiniteSpan(spanLat, spanLon)) return null
    return MapCameraRegion(
        center = MeshLatLng(center.latitude, center.longitude).normalizedWorldLongitude(),
        spanLatDeg = spanLat,
        spanLonDeg = spanLon,
    )
}

private fun isPositiveFiniteSpan(spanLat: Double, spanLon: Double): Boolean {
    val latOk = spanLat.isFinite() && spanLat > 0.0
    val lonOk = spanLon.isFinite() && spanLon > 0.0
    return latOk && lonOk
}

internal fun dpToPx(dp: Int, density: Float): Int = (dp * density).toInt()

internal object MapPinLayers {
    fun visibility(visible: Boolean): PropertyValue<String> = PropertyFactory.visibility(
        if (visible) Property.VISIBLE else Property.NONE,
    )

    fun canRemoveUnusedStyleImage(name: String): Boolean = name != ICON_PILL &&
        !name.startsWith(PIN_STYLE_IMAGE_PREFIX)

    fun addClusterLayers(style: Style) {
        val isCluster = Expression.has(PROP_POINT_COUNT)
        style.addLayer(
            CircleLayer(CLUSTER_CIRCLE_LAYER_ID, SOURCE_ID).withFilter(isCluster).withProperties(
                PropertyFactory.circleRadius(clusterRadiusExpression()),
                PropertyFactory.circleColor(MapPinPalette.BLUE.toAndroidColor()),
                PropertyFactory.circleOpacity(CLUSTER_CIRCLE_OPACITY),
                PropertyFactory.circleStrokeWidth(CLUSTER_STROKE_WIDTH),
                PropertyFactory.circleStrokeColor(
                    AndroidColor.argb(
                        CLUSTER_STROKE_ALPHA,
                        COLOR_CHANNEL_MAX,
                        COLOR_CHANNEL_MAX,
                        COLOR_CHANNEL_MAX,
                    ),
                ),
            ),
        )
        style.addLayer(
            SymbolLayer(CLUSTER_LABEL_LAYER_ID, SOURCE_ID).withFilter(isCluster).withProperties(
                PropertyFactory.textField(Expression.toString(Expression.get(PROP_POINT_COUNT))),
                PropertyFactory.textFont(arrayOf(MAP_FONT_NAME)),
                PropertyFactory.textSize(CLUSTER_LABEL_TEXT_SIZE),
                PropertyFactory.textColor(AndroidColor.WHITE),
                PropertyFactory.textAllowOverlap(true),
                PropertyFactory.textIgnorePlacement(true),
            ),
        )
    }

    @Suppress("ArrayPrimitive")
    fun addPinLayers(style: Style, ids: PinLayerIds, filter: Expression?) {
        val circles = CircleLayer(ids.circleLayerId, ids.sourceId).withProperties(
            PropertyFactory.circleRadius(circleRadiusExpression()),
            PropertyFactory.circleColor(pinStyleColorExpression()),
            PropertyFactory.circleStrokeWidth(CIRCLE_STROKE_WIDTH),
            PropertyFactory.circleStrokeColor(AndroidColor.WHITE),
        )
        val icons = SymbolLayer(ids.iconLayerId, ids.sourceId).withProperties(
            PropertyFactory.iconImage(Expression.get(PROP_ICON)),
            PropertyFactory.iconAnchor(Expression.get(PROP_ANCHOR)),
            PropertyFactory.iconAllowOverlap(true),
            PropertyFactory.iconIgnorePlacement(true),
        )
        val labels = SymbolLayer(ids.labelLayerId, ids.sourceId).withProperties(
            PropertyFactory.iconImage(Expression.get(PROP_LABEL_SPRITE)),
            PropertyFactory.iconAnchor(Property.ICON_ANCHOR_BOTTOM),
            PropertyFactory.iconOffset(arrayOf(0f, LABEL_LIFT_PX)),
            PropertyFactory.iconAllowOverlap(true),
            PropertyFactory.iconIgnorePlacement(true),
            PropertyFactory.symbolSortKey(hopSortKeyExpression()),
        )
        val badges = badgeLayer(ids)
        val sprite = Expression.has(PROP_LABEL_SPRITE)
        labels.setFilter(if (filter != null) Expression.all(filter, sprite) else sprite)
        if (filter != null) {
            circles.setFilter(filter)
            icons.setFilter(filter)
            badges.setFilter(Expression.all(filter, Expression.has(PROP_BADGE_TEXT)))
        }
        style.addLayer(circles)
        style.addLayer(icons)
        style.addLayer(labels)
        style.addLayer(badges)
    }

    @Suppress("ArrayPrimitive")
    private fun badgeLayer(ids: PinLayerIds): SymbolLayer = SymbolLayer(ids.badgeLayerId, ids.sourceId)
        .withFilter(Expression.has(PROP_BADGE_TEXT))
        .withProperties(
            PropertyFactory.textField(Expression.get(PROP_BADGE_TEXT)),
            PropertyFactory.textFont(arrayOf(MAP_FONT_NAME)),
            PropertyFactory.textSize(BADGE_TEXT_SIZE),
            PropertyFactory.textColor(AndroidColor.BLACK),
            PropertyFactory.textAllowOverlap(true),
            PropertyFactory.textIgnorePlacement(true),
            PropertyFactory.iconImage(ICON_PILL),
            PropertyFactory.iconTextFit(Property.ICON_TEXT_FIT_BOTH),
            PropertyFactory.iconTextFitPadding(
                arrayOf(
                    BADGE_FIT_PADDING_VERTICAL,
                    BADGE_FIT_PADDING_HORIZONTAL,
                    BADGE_FIT_PADDING_VERTICAL,
                    BADGE_FIT_PADDING_HORIZONTAL,
                ),
            ),
            PropertyFactory.iconAllowOverlap(true),
            PropertyFactory.iconIgnorePlacement(true),
        )

    private fun hopSortKeyExpression(): Expression = Expression.switchCase(
        Expression.has(PROP_HOP_INDEX),
        Expression.toNumber(Expression.get(PROP_HOP_INDEX)),
        Expression.literal(LABEL_SORT_KEY_DEFAULT),
    )

    private fun clusterRadiusExpression(): Expression {
        val steps = MapClustering.CIRCLE_RADIUS_STEPS
        check(steps.size == MapClustering.CIRCLE_RADIUS_STOP_COUNT)
        val base = steps.first()
        val grown = steps.drop(1)
        val low = grown[0]
        val mid = grown[1]
        val high = grown[2]
        return Expression.step(
            Expression.get(PROP_POINT_COUNT),
            Expression.literal(base.radiusPx),
            Expression.literal(low.pointCount),
            Expression.literal(low.radiusPx),
            Expression.literal(mid.pointCount),
            Expression.literal(mid.radiusPx),
            Expression.literal(high.pointCount),
            Expression.literal(high.radiusPx),
        )
    }

    private fun circleRadiusExpression(): Expression = Expression.switchCase(
        Expression.neq(Expression.get(PROP_ICON), Expression.literal("")),
        Expression.literal(0f),
        Expression.literal(CIRCLE_RADIUS),
    )

    private fun pinStyleColorExpression(): Expression = Expression.match(
        Expression.get(PROP_PIN_STYLE),
        Expression.literal(PinStyle.DROPPED_PIN.rawValue),
        Expression.color(MapLibreChrome.SECONDARY.toAndroidColor()),
        Expression.literal(PinStyle.CONTACT_REPEATER.rawValue),
        Expression.color(MapLibreChrome.TERTIARY.toAndroidColor()),
        Expression.literal(PinStyle.REPEATER.rawValue),
        Expression.color(MapLibreChrome.TERTIARY.toAndroidColor()),
        Expression.literal(PinStyle.REPEATER_RING_BLUE.rawValue),
        Expression.color(MapLibreChrome.SECONDARY.toAndroidColor()),
        Expression.literal(PinStyle.REPEATER_RING_GREEN.rawValue),
        Expression.color(MapLibreChrome.SECONDARY.toAndroidColor()),
        Expression.literal(PinStyle.POINT_A.rawValue),
        Expression.color(MapLibreChrome.PRIMARY.toAndroidColor()),
        Expression.literal(PinStyle.POINT_B.rawValue),
        Expression.color(MapLibreChrome.TERTIARY.toAndroidColor()),
        Expression.literal(PinStyle.CROSSHAIR.rawValue),
        Expression.color(MapLibreChrome.SECONDARY.toAndroidColor()),
        Expression.literal(PinStyle.OBSTRUCTION.rawValue),
        Expression.color(MapLibreChrome.ERROR.toAndroidColor()),
        Expression.literal(PinStyle.CONTACT_ROOM.rawValue),
        Expression.color(MapLibreChrome.SECONDARY.toAndroidColor()),
        Expression.literal(PinStyle.CONTACT_SENSOR.rawValue),
        Expression.color(MapLibreChrome.MUTED.toAndroidColor()),
        Expression.literal(PinStyle.CONTACT_CHAT.rawValue),
        Expression.color(MapLibreChrome.PRIMARY.toAndroidColor()),
        Expression.color(MapLibreChrome.PRIMARY.toAndroidColor()),
    )

    fun lineStyleColorExpression(): Expression = Expression.match(
        Expression.get(PROP_LINE_STYLE),
        Expression.literal(LineStyle.TRACE_GOOD.rawValue),
        Expression.color(MapLibreChrome.PRIMARY.toAndroidColor()),
        Expression.literal(LineStyle.TRACE_MEDIUM.rawValue),
        Expression.color(MapLibreChrome.TERTIARY.toAndroidColor()),
        Expression.literal(LineStyle.TRACE_WEAK.rawValue),
        Expression.color(MapLibreChrome.ERROR.toAndroidColor()),
        Expression.literal(LineStyle.TRACE_UNTRACED.rawValue),
        Expression.color(MapLibreChrome.MUTED.toAndroidColor()),
        Expression.literal(LineStyle.LOS.rawValue),
        Expression.color(MapLibreChrome.PRIMARY.toAndroidColor()),
        Expression.literal(LineStyle.MESSAGE_PATH.rawValue),
        Expression.color(MapLibreChrome.PRIMARY.toAndroidColor()),
        Expression.color(MapLibreChrome.PRIMARY.toAndroidColor()),
    )
}

internal fun MapLibreHostState.ensureMap(map: MapLibreMap) {
    if (mapBound) return
    mapBound = true
    map.addOnMapClickListener { latLng ->
        val screen = map.projection.toScreenLocation(latLng)
        if (expandClusterAt(map, screen)) return@addOnMapClickListener true
        val features = map.queryRenderedFeatures(
            screen,
            LAYER_ID,
            ICON_LAYER_ID,
            LABEL_LAYER_ID,
            FIXED_LAYER_ID,
            FIXED_ICON_LAYER_ID,
            FIXED_LABEL_LAYER_ID,
        )
        val directId = features.firstOrNull()?.getStringProperty(PROP_ID)
        if (directId != null) {
            onPointClick(directId)
            return@addOnMapClickListener true
        }
        val radiusPx = EXPANDED_HIT_RADIUS_DP * pinSprites.density
        val hitRect = RectF(screen.x - radiusPx, screen.y - radiusPx, screen.x + radiusPx, screen.y + radiusPx)
        val dotId = nearestExpandedTargetPointId(map, screen, hitRect, radiusPx)
        if (dotId != null) {
            onPointClick(dotId)
            return@addOnMapClickListener true
        }
        val lineHandler = onLineClick
        if (lineHandler != null) {
            val lineId = tappedLineId(map, hitRect)
            if (lineId != null) {
                lineHandler(lineId)
                return@addOnMapClickListener true
            }
        }
        onMapClick(MeshLatLng(latLng.latitude, latLng.longitude).normalizedWorldLongitude())
        true
    }
    map.addOnMapLongClickListener { latLng ->
        onMapLongPress(MeshLatLng(latLng.latitude, latLng.longitude).normalizedWorldLongitude())
        true
    }
    map.addOnCameraMoveStartedListener { reason ->
        if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
            // A no-op programmatic move never reaches idle; the user's gesture supersedes its pending flag.
            programmaticMove = false
            userGestureMove = true
        }
    }
    map.addOnCameraIdleListener {
        syncGrid(map)
        if (programmaticMove) {
            programmaticMove = false
            return@addOnCameraIdleListener
        }
        if (!userGestureMove) return@addOnCameraIdleListener
        userGestureMove = false
        regionFromVisibleBounds(map)?.let(onCameraIdle)
    }
}

private fun MapLibreHostState.expandClusterAt(map: MapLibreMap, screen: PointF): Boolean {
    val half = MapClustering.CLUSTER_HIT_HALF_EDGE_PX.toFloat()
    val hitRect = RectF(screen.x - half, screen.y - half, screen.x + half, screen.y + half)
    val cluster = map.queryRenderedFeatures(hitRect, CLUSTER_CIRCLE_LAYER_ID)
        .firstOrNull { it.hasProperty(PROP_POINT_COUNT) } ?: return false
    val source = map.style?.getSourceAs<GeoJsonSource>(SOURCE_ID)
    val center = cluster.geometry() as? Point
    val zoom = source?.let { MapClustering.expansionZoom(it.getClusterExpansionZoom(cluster)) }
    if (center != null && zoom != null) {
        programmaticMove = true
        map.animateCamera(
            CameraUpdateFactory.newLatLngZoom(LatLng(center.latitude(), center.longitude()), zoom),
        )
    }
    return true
}

internal fun MapLibreHostState.applyGestures(map: MapLibreMap, interactive: Boolean, pitchEnabled: Boolean = true) {
    if (lastGesturesInteractive == interactive && lastPitchEnabled == pitchEnabled) return
    lastGesturesInteractive = interactive
    lastPitchEnabled = pitchEnabled
    lastNorthLockInteractive = null
    lastNorthLocked = null
    map.uiSettings.setAllGesturesEnabled(interactive)
    if (interactive) {
        map.uiSettings.isTiltGesturesEnabled = pitchEnabled
    }
}

private fun nearestExpandedTargetPointId(
    map: MapLibreMap,
    screen: PointF,
    hitRect: RectF,
    maxDistancePx: Float,
): String? {
    val candidates = map.queryRenderedFeatures(
        hitRect,
        ICON_LAYER_ID,
        FIXED_ICON_LAYER_ID,
        LAYER_ID,
        FIXED_LAYER_ID,
    )
    return candidates.asSequence()
        .mapNotNull { feature -> expandedHitCandidate(map, feature, screen, maxDistancePx) }
        .minByOrNull { it.second }
        ?.first
}

private fun expandedHitCandidate(
    map: MapLibreMap,
    feature: Feature,
    screen: PointF,
    maxDistancePx: Float,
): Pair<String, Float>? {
    val style = feature.getStringProperty(PROP_PIN_STYLE) ?: return null
    val id = feature.getStringProperty(PROP_ID)?.takeIf { style in EXPANDED_DOT_STYLES } ?: return null
    val geometry = feature.geometry() as? Point ?: return null
    val featureScreen = map.projection.toScreenLocation(LatLng(geometry.latitude(), geometry.longitude()))
    val distance = hypot(featureScreen.x - screen.x, featureScreen.y - screen.y)
    return if (distance <= maxDistancePx) id to distance else null
}

private fun tappedLineId(map: MapLibreMap, hitRect: RectF): String? {
    val lineLayers = LineStyle.entries.map { "$LINE_LAYER_PREFIX-${it.rawValue}" }.toTypedArray()
    val features: List<Feature> = map.queryRenderedFeatures(hitRect, *lineLayers)
    return features.firstNotNullOfOrNull { feature ->
        feature.getStringProperty(PROP_ID)?.takeIf { it.isNotEmpty() }
    }
}

private const val EXPANDED_HIT_RADIUS_DP = 22f
private val EXPANDED_DOT_STYLES = setOf(
    PinStyle.LOCATION_FIX.rawValue,
    PinStyle.REPEATER_DOT.rawValue,
    PinStyle.REPEATER_DOT_SELECTED.rawValue,
)

internal fun MapLibreHostState.applyChrome(
    map: MapLibreMap,
    interactive: Boolean,
    density: Float,
    bottomOverlayClearancePx: Int,
) {
    if (
        lastChromeInteractive == interactive &&
        lastChromeDensity == density &&
        lastBottomOverlayClearancePx == bottomOverlayClearancePx
    ) {
        return
    }
    lastChromeInteractive = interactive
    lastChromeDensity = density
    lastBottomOverlayClearancePx = bottomOverlayClearancePx
    if (kotlin.math.abs(pinSprites.density - density) > DENSITY_EPSILON) {
        pinSprites = MapPinSprites(density)
        iconsRegisteredForStyle = null
        registeredHopIcons.clear()
        registeredLabelIcons.clear()
    }
    val settings = map.uiSettings
    settings.isCompassEnabled = interactive
    settings.compassGravity = Gravity.TOP or Gravity.END
    val compass = dpToPx(MapLibreChrome.COMPASS_MARGIN_DP, density)
    settings.setCompassMargins(compass, compass, compass, compass)
    settings.setCompassFadeFacingNorth(true)
    val bottomPx = maxOf(dpToPx(MapLibreChrome.ATTRIBUTION_MARGIN_BOTTOM_DP, density), bottomOverlayClearancePx)
    settings.setLogoMargins(
        settings.logoMarginLeft,
        settings.logoMarginTop,
        settings.logoMarginRight,
        bottomPx,
    )
    settings.setAttributionMargins(
        settings.attributionMarginLeft,
        settings.attributionMarginTop,
        settings.attributionMarginRight,
        bottomPx,
    )
}

internal fun MapLibreHostState.applyNorthLock(map: MapLibreMap, interactive: Boolean, northLocked: Boolean) {
    if (!interactive) return
    if (lastNorthLockInteractive != interactive || lastNorthLocked != northLocked) {
        lastNorthLockInteractive = interactive
        lastNorthLocked = northLocked
        map.uiSettings.isRotateGesturesEnabled = !northLocked
    }
    if (northLocked && map.cameraPosition.bearing != 0.0) {
        map.animateCamera(CameraUpdateFactory.bearingTo(0.0))
    }
}

internal fun MapLibreHostState.ensurePinIcons(style: Style) {
    if (iconsRegisteredForStyle === style) return
    style.addImage(MapPinIcon.CHAT, pinSprites.shapeBitmap(MapPinShape.CHAT_TEARDROP))
    style.addImage(MapPinIcon.REPEATER, pinSprites.shapeBitmap(MapPinShape.REPEATER_DIAMOND))
    style.addImage(MapPinIcon.ROOM, pinSprites.shapeBitmap(MapPinShape.ROOM_HEXAGON))
    style.addImage(MapPinIcon.SENSOR, pinSprites.shapeBitmap(MapPinShape.SENSOR))
    style.addImage(MapPinIcon.DROPPED, pinSprites.shapeBitmap(MapPinShape.DROPPED_PIN))
    style.addImage(
        MapPinIcon.REPEATER_RING_BLUE,
        pinSprites.ringedRepeaterBitmap(
            MapPinPalette.BLUE.toAndroidColor(),
        ),
    )
    style.addImage(
        MapPinIcon.REPEATER_RING_GREEN,
        pinSprites.ringedRepeaterBitmap(
            MapPinPalette.GREEN.toAndroidColor(),
        ),
    )
    style.addImage(MapPinIcon.REPEATER_RING_WHITE, pinSprites.hopPinBitmap(badge = null, ringed = true))
    style.addImage(
        MapPinIcon.POINT_A,
        pinSprites.letterPinBitmap(
            MapPinPalette.BLUE.toAndroidColor(),
            LOS_ENDPOINT_A,
        ),
    )
    style.addImage(
        MapPinIcon.POINT_B,
        pinSprites.letterPinBitmap(
            MapPinPalette.GREEN.toAndroidColor(),
            LOS_ENDPOINT_B,
        ),
    )
    style.addImage(MapPinIcon.CROSSHAIR, pinSprites.crosshairBitmap())
    style.addImage(MapPinIcon.OBSTRUCTION, pinSprites.obstructionBitmap())
    style.addImage(MapPinIcon.REPEATER_DOT, pinSprites.repeaterDotBitmap(selected = false))
    style.addImage(MapPinIcon.REPEATER_DOT_SELECTED, pinSprites.repeaterDotBitmap(selected = true))
    style.addImage(MapPinIcon.RADIO_DOT, pinSprites.radioDotBitmap())
    // A badge point must draw no marker of its own; a transparent sprite also zeroes its circle
    // radius, which is what keeps the midpoint pill from also dropping a phantom pin.
    style.addImage(MapPinIcon.BADGE, pinSprites.transparentBitmap())
    addPillImage(style)
    addLocationFixImages(style)
    registeredHopIcons.clear()
    registeredLabelIcons.clear()
    iconsRegisteredForStyle = style
}

private fun MapLibreHostState.addLocationFixImages(style: Style) {
    val palette = if (isDarkBasemap) LOCATION_DOT_PALETTE_DARK else LOCATION_DOT_PALETTE_LIGHT
    for (bucket in 0 until MapPinIcon.RECENCY_BUCKET_COUNT) {
        style.addImage(
            "${MapPinIcon.LOCATION_FIX_PREFIX}$bucket",
            pinSprites.locationDotBitmap(palette[bucket], isDarkBasemap),
        )
    }
    style.addImage(
        MapPinIcon.LOCATION_LATEST,
        pinSprites.heroPinBitmap(),
    )
}

internal fun MapLibreHostState.ensureHopIcons(style: Style, points: List<MapPoint>) {
    for (point in points) {
        val badge = mapPinHopBadge(point.pinStyle, point.hopIndex) ?: continue
        registerHopIcon(style, point, badge)
    }
}

internal fun MapLibreHostState.ensureLabelIcons(style: Style, points: List<MapPoint>) {
    val activeNames = HashSet<String>(points.size)
    for (point in points) {
        val label = point.label?.takeIf { it.isNotEmpty() } ?: continue
        val name = labelSpriteName(label)
        activeNames.add(name)
        if (registeredLabelIcons.add(name)) {
            style.addImage(name, pinSprites.labelBitmap(label))
        }
    }
    val iterator = registeredLabelIcons.iterator()
    while (iterator.hasNext()) {
        val stale = iterator.next()
        if (stale !in activeNames) {
            style.removeImage(stale)
            iterator.remove()
        }
    }
}

private fun MapLibreHostState.registerHopIcon(style: Style, point: MapPoint, badge: Int) {
    val name = mapPinIconName(point.pinStyle, point.hopIndex)
    if (!registeredHopIcons.add(name)) return
    val ringed = point.pinStyle == PinStyle.REPEATER_RING_WHITE
    style.addImage(name, pinSprites.hopPinBitmap(badge, ringed = ringed))
}

private fun MapLibreHostState.addPillImage(style: Style) {
    val bitmap = pinSprites.pillBitmap()
    val size = bitmap.width.toFloat()
    val corner = size * PILL_CORNER_FRACTION
    val stretch = listOf(ImageStretches(corner, size - corner))
    style.addImage(
        ICON_PILL,
        bitmap,
        stretch,
        stretch,
        ImageContent(corner, corner, size - corner, size - corner),
    )
}

internal fun MapLibreHostState.applyLines(style: Style, lines: List<MapLine>) {
    val features =
        lines.mapNotNull { line ->
            if (line.coordinates.size < 2) return@mapNotNull null
            val positions =
                line.coordinates.map { c ->
                    Point.fromLngLat(c.longitude, c.latitude)
                }
            val properties = line.featureProperties()
            Feature.fromGeometry(LineString.fromLngLats(positions)).also { feature ->
                feature.addStringProperty(PROP_ID, properties.id)
                feature.addStringProperty(PROP_LINE_STYLE, properties.lineStyle)
                feature.addNumberProperty(PROP_SEGMENT_OPACITY, properties.opacity)
                properties.colorHex?.let { feature.addStringProperty(PROP_LINE_COLOR, it) }
            }
        }
    val collection = FeatureCollection.fromFeatures(features)
    val existing = style.getSource(LINE_SOURCE_ID) as? GeoJsonSource
    if (existing != null) {
        existing.setGeoJson(collection)
    } else {
        style.addSource(GeoJsonSource(LINE_SOURCE_ID, collection))
        addLineStyleLayers(style)
    }
}

private fun MapLibreHostState.addLineStyleLayers(style: Style) {
    val styleColor = MapPinLayers.lineStyleColorExpression()
    val liveTrailColor = Expression.coalesce(
        Expression.toColor(Expression.get(PROP_LINE_COLOR)),
        Expression.color(MapPinPalette.SENSOR.toAndroidColor()),
    )
    val segmentOpacity = Expression.get(PROP_SEGMENT_OPACITY)
    for (lineStyle in LineStyle.entries) {
        val paint = lineStyle.mapLinePaint()
        val filter = Expression.eq(
            Expression.get(PROP_LINE_STYLE),
            Expression.literal(lineStyle.rawValue),
        )
        if (paint.casingWidth > 0f) {
            style.addLayer(
                LineLayer("$LINE_LAYER_PREFIX-${lineStyle.rawValue}-casing", LINE_SOURCE_ID)
                    .withFilter(filter)
                    .withLinePaint(
                        width = paint.casingWidth,
                        color = Expression.color(AndroidColor.WHITE),
                        opacity = Expression.literal(LINE_CASING_OPACITY),
                        dash = paint.casingDash,
                    ),
            )
        }
        style.addLayer(
            LineLayer("$LINE_LAYER_PREFIX-${lineStyle.rawValue}", LINE_SOURCE_ID)
                .withFilter(filter)
                .withLinePaint(
                    width = paint.width,
                    color = if (lineStyle.isLiveTrail) liveTrailColor else styleColor,
                    opacity = segmentOpacity,
                    dash = paint.dash,
                ),
        )
    }
}

private fun LineLayer.withLinePaint(
    width: Float,
    color: Expression,
    opacity: Expression,
    dash: List<Float>?,
): LineLayer {
    val widthProp = PropertyFactory.lineWidth(width)
    val colorProp = PropertyFactory.lineColor(color)
    val opacityProp = PropertyFactory.lineOpacity(opacity)
    val join = PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
    val cap = PropertyFactory.lineCap(Property.LINE_CAP_ROUND)
    return if (dash == null) {
        withProperties(widthProp, colorProp, opacityProp, join, cap)
    } else {
        withProperties(
            widthProp,
            colorProp,
            opacityProp,
            join,
            cap,
            PropertyFactory.lineDasharray(dash.toTypedArray()),
        )
    }
}

internal fun MapLibreHostState.applyPoints(style: Style, points: List<MapPoint>) {
    ensurePinIcons(style)
    ensureHopIcons(style, points)
    ensureLabelIcons(style, points)
    val partition = points.partitionByClusterable()
    applyClusterablePoints(style, partition.clusterable)
    applyFixedPoints(style, partition.fixed)
}

private fun MapLibreHostState.applyClusterablePoints(style: Style, points: List<MapPoint>) {
    val collection = pointFeatures(points)
    val existing = style.getSource(SOURCE_ID) as? GeoJsonSource
    if (existing != null) {
        existing.setGeoJson(collection)
        return
    }
    style.addSource(
        GeoJsonSource(
            SOURCE_ID,
            collection,
            GeoJsonOptions()
                .withCluster(true)
                .withClusterRadius(MapClustering.CLUSTER_RADIUS_PX)
                .withClusterMaxZoom(MapClustering.MAX_ZOOM_FOR_CLUSTERING),
        ),
    )
    MapPinLayers.addClusterLayers(style)
    MapPinLayers.addPinLayers(
        style = style,
        ids = PinLayerIds(
            sourceId = SOURCE_ID,
            circleLayerId = LAYER_ID,
            iconLayerId = ICON_LAYER_ID,
            labelLayerId = LABEL_LAYER_ID,
            badgeLayerId = BADGE_LAYER_ID,
        ),
        filter = Expression.not(Expression.has(PROP_POINT_COUNT)),
    )
}

private fun MapLibreHostState.applyFixedPoints(style: Style, points: List<MapPoint>) {
    val collection = pointFeatures(points)
    val existing = style.getSource(FIXED_SOURCE_ID) as? GeoJsonSource
    if (existing != null) {
        existing.setGeoJson(collection)
        return
    }
    style.addSource(GeoJsonSource(FIXED_SOURCE_ID, collection))
    MapPinLayers.addPinLayers(
        style = style,
        ids = PinLayerIds(
            sourceId = FIXED_SOURCE_ID,
            circleLayerId = FIXED_LAYER_ID,
            iconLayerId = FIXED_ICON_LAYER_ID,
            labelLayerId = FIXED_LABEL_LAYER_ID,
            badgeLayerId = FIXED_BADGE_LAYER_ID,
        ),
        filter = null,
    )
}

private fun MapLibreHostState.pointFeatures(points: List<MapPoint>): FeatureCollection {
    val features = points.map { point ->
        val properties = point.featureProperties()
        Feature.fromGeometry(
            Point.fromLngLat(point.coordinate.longitude, point.coordinate.latitude),
        ).also { feature ->
            feature.addStringProperty(PROP_ID, properties.id)
            feature.addStringProperty(PROP_PIN_STYLE, properties.pinStyle)
            feature.addStringProperty(PROP_ICON, properties.icon)
            feature.addStringProperty(PROP_ANCHOR, properties.anchor)
            feature.addStringProperty(PROP_LABEL, properties.label)
            if (properties.label.isNotEmpty()) {
                feature.addStringProperty(PROP_LABEL_SPRITE, labelSpriteName(properties.label))
            }
            properties.hopIndex?.let { feature.addNumberProperty(PROP_HOP_INDEX, it) }
            properties.badgeText?.let { feature.addStringProperty(PROP_BADGE_TEXT, it) }
        }
    }
    return FeatureCollection.fromFeatures(features)
}

internal fun MapLibreHostState.updateRasterVisibility(map: MapLibreMap) {
    map.style?.let { updateRasterVisibility(it) }
}

internal fun MapLibreHostState.setupRasterSources(style: Style) {
    if (style.getSource(SATELLITE_SOURCE_ID) == null) {
        val tiles = TileSet(TILEJSON_VERSION, MapTileUrls.ESRI_WORLD_IMAGERY)
        tiles.attribution = ESRI_ATTRIBUTION
        // Pinned to the provider's deepest level so MapLibre overzooms instead of requesting tiles
        // that do not exist and leaving the imagery blank.
        MapStyleSelection.SATELLITE.rasterMaxZoom()?.let { tiles.maxZoom = it.toFloat() }
        style.addSource(RasterSource(SATELLITE_SOURCE_ID, tiles, RASTER_TILE_SIZE))
        style.addLayer(
            RasterLayer(SATELLITE_LAYER_ID, SATELLITE_SOURCE_ID).withProperties(MapPinLayers.visibility(false)),
        )
    }
    if (style.getSource(TOPO_SOURCE_ID) == null) {
        val tiles = TileSet(
            TILEJSON_VERSION,
            MapTileUrls.OPEN_TOPO_MAP_A,
            MapTileUrls.OPEN_TOPO_MAP_B,
            MapTileUrls.OPEN_TOPO_MAP_C,
        )
        tiles.attribution = OPEN_TOPO_MAP_ATTRIBUTION
        MapStyleSelection.TOPO.rasterMaxZoom()?.let { tiles.maxZoom = it.toFloat() }
        style.addSource(RasterSource(TOPO_SOURCE_ID, tiles, RASTER_TILE_SIZE))
        style.addLayer(RasterLayer(TOPO_LAYER_ID, TOPO_SOURCE_ID).withProperties(MapPinLayers.visibility(false)))
    }
}

internal fun MapLibreHostState.updateRasterVisibility(style: Style) {
    style.getLayer(SATELLITE_LAYER_ID)
        ?.setProperties(MapPinLayers.visibility(mapStyleSelection == MapStyleSelection.SATELLITE))
    style.getLayer(TOPO_LAYER_ID)
        ?.setProperties(MapPinLayers.visibility(mapStyleSelection == MapStyleSelection.TOPO))
}

internal fun MapLibreHostState.applyStyleAndPoints(map: MapLibreMap, content: MapContent, pass: StyleLoadPass) {
    currentContent = content
    currentPass = pass
    val action = mapContentApplyAction(
        requested = content,
        applied = appliedContent,
        hasLiveStyle = map.style != null,
        hasFramed = hasFramed,
    )
    when (action) {
        MapContentApplyAction.SKIP, MapContentApplyAction.AWAIT_STYLE -> Unit
        MapContentApplyAction.LOAD_STYLE -> loadStyle(map, pass)
        MapContentApplyAction.APPLY_CONTENT -> {
            map.style?.let { applyContent(it, content) }
            frameInitialIfNeeded(map, content.points, pass.initialCamera)
        }
    }
}

private fun MapLibreHostState.loadStyle(map: MapLibreMap, pass: StyleLoadPass) {
    // Only the URL is recorded here, so the next recomposition does not restart a slow load; the
    // points and lines are recorded by applyContent, once a style exists to hold them.
    appliedContent = appliedContent.copy(styleUrl = currentContent.styleUrl)
    pass.onStyleLoadingChange(true)
    map.setStyle(Style.Builder().fromUri(currentContent.styleUrl)) { loaded ->
        if (isMapDestroyed) return@setStyle
        // Labels or location may have changed while the style downloaded; reapply the latest pass.
        val latest = currentPass ?: pass
        localizeOpenMapTilesLabels(loaded, mapLabelLocaleTag(latest.context))
        // Contacts usually arrive from the database while the remote style is still downloading, so
        // the completion applies the latest staged content, never the list captured when it started.
        val content = currentContent
        // Raster first: MapLibre addLayer appends at the top, so satellite and topo sit under the pins.
        setupRasterSources(loaded)
        applyContent(loaded, content)
        updateRasterVisibility(loaded)
        syncGrid(map, loaded)
        applyShowsUserLocation(map, latest.context, latest.showsUserLocation)
        updateLabelVisibility(loaded, latest.showLabels)
        frameInitialIfNeeded(map, content.points, latest.initialCamera)
        latest.onStyleLoadingChange(false)
    }
}

internal fun MapLibreHostState.onStyleLoadFailed() {
    if (isMapDestroyed) return
    appliedContent = appliedContent.copy(styleUrl = null)
    currentPass?.onStyleLoadingChange(false)
}

private fun MapLibreHostState.applyContent(style: Style, content: MapContent) {
    val sameStyle = appliedContentStyle === style
    if (!sameStyle || content.lines != appliedContent.lines) {
        applyLines(style, content.lines)
    }
    if (!sameStyle || content.points != appliedContent.points) {
        applyPoints(style, content.points)
    }
    appliedContentStyle = style
    appliedContent = AppliedMapContent(
        styleUrl = content.styleUrl,
        points = content.points,
        lines = content.lines,
    )
}

private fun MapLibreHostState.frameInitialIfNeeded(
    map: MapLibreMap,
    points: List<MapPoint>,
    initialCamera: MapCameraRegion?,
) {
    if (hasFramed) return
    // Latch only on a pass that had something to frame. Pins routinely arrive from the database
    // after the style loads, and claiming the empty pass framed leaves the map on the world view.
    if (!canFrameInitialCamera(initialCamera, points)) return
    frameInitial(map, points, initialCamera)
    hasFramed = true
}

internal fun mapLabelLocaleTag(context: Context): String {
    val locales = context.resources.configuration.locales
    if (locales.isEmpty) return java.util.Locale.getDefault().toLanguageTag()
    return locales[0].toLanguageTag()
}

internal fun localizeOpenMapTilesLabels(style: Style, localeTag: String) {
    if (mapLabelLanguageCode(localeTag) == MAP_LABEL_ENGLISH) return
    for (layer in style.layers) {
        localizeSymbolLabel(layer, localeTag)
    }
}

private fun localizeSymbolLabel(layer: Layer, localeTag: String) {
    val symbol = layer as? SymbolLayer ?: return
    val keys = replacementKeys(symbol, localeTag) ?: return
    symbol.setProperties(PropertyFactory.textField(nameCoalesce(keys)))
}

private fun replacementKeys(symbol: SymbolLayer, localeTag: String): List<String>? {
    val expression = symbol.textField.takeIf { it.isExpression }?.expression ?: return null
    val parsed = mapLabelTextFrom(expression.toArray())
    val localized = parsed?.let { localizedMapLabel(symbol.sourceId, it, localeTag) }
    val changed = localized?.takeIf { it != parsed }
    return changed?.nameFields()?.takeIf { it.isNotEmpty() }
}

private const val GERMAN_NAME_FIELD_COUNT = 3
private const val LEGACY_GERMAN_INDEX = 1

private fun nameCoalesce(keys: List<String>): Expression {
    val language = Expression.get(keys.first())
    val local = Expression.get(keys.last())
    return if (keys.size == GERMAN_NAME_FIELD_COUNT) {
        Expression.coalesce(language, Expression.get(keys[LEGACY_GERMAN_INDEX]), local)
    } else {
        Expression.coalesce(language, local)
    }
}

internal fun MapLibreHostState.bindOfflineSelection(map: MapLibreMap, view: MapView) {
    if (offlineSelectionBound) return
    offlineSelectionBound = true
    val report = { publishOfflineSelection(map, view) }
    map.addOnCameraMoveListener { report() }
    map.addOnCameraIdleListener { report() }
    view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> report() }
}

internal fun MapLibreHostState.publishOfflineSelection(map: MapLibreMap, view: MapView) {
    val reporter = offlineSelectionReporter ?: return
    val next = currentPaddedSelection(
        widthPx = view.width.toFloat(),
        heightPx = view.height.toFloat(),
        paddingPx = OFFLINE_SELECTION_PADDING_DP * view.resources.displayMetrics.density,
        project = { x, y ->
            val point = map.projection.fromScreenLocation(PointF(x, y))
            MeshLatLng(point.latitude, point.longitude).normalizedWorldLongitude()
        },
        last = lastOfflineSelection,
    )
    if (next == lastOfflineSelection) return
    lastOfflineSelection = next
    reporter(next)
}
