package one.meshcore.map.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import one.meshcore.map.CoordinateBounds
import one.meshcore.map.LatLng
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapLine
import one.meshcore.map.MapPoint
import one.meshcore.map.MapStyleSelection
import one.meshcore.theme.AppColorSchemePreference

@Immutable
data class MapHostConfig(
    val points: List<MapPoint>,
    val style: MapStyleSelection = MapStyleSelection.STANDARD,
    val initialCamera: MapCameraRegion? = null,
    val cameraTarget: MapCameraRegion? = null,
    val cameraTargetVersion: Int = 0,
    val lines: List<MapLine> = emptyList(),
    val colorSchemePreference: AppColorSchemePreference = AppColorSchemePreference.SYSTEM,
    val isOffline: Boolean = false,
    val interactive: Boolean = true,
    val showLabels: Boolean = true,
    val showsGrid: Boolean = false,
    val northLocked: Boolean = false,
    val showsUserLocation: Boolean = false,
    val bottomOverlayClearance: Dp = 0.dp,
    val onCameraIdle: ((MapCameraRegion) -> Unit)? = null,
    val onPointClick: ((String) -> Unit)? = null,
    val onMapClick: ((LatLng) -> Unit)? = null,
    val onMapLongPress: ((LatLng) -> Unit)? = null,
    val onStyleLoadingChange: ((Boolean) -> Unit)? = null,
)

interface MapLibreHostRenderer {
    @Composable
    fun Host(config: MapHostConfig, modifier: Modifier)
}

val LocalMapLibreHostRenderer = staticCompositionLocalOf<MapLibreHostRenderer?> { null }

val LocalOfflineMapSelectionReporter =
    staticCompositionLocalOf<((CoordinateBounds?) -> Unit)?> { null }

interface MapProjectionHandle {
    fun project(latLng: LatLng): Offset?

    val bearingDegrees: Double
}

val LocalMapProjectionSink =
    staticCompositionLocalOf<((MapProjectionHandle?, Long) -> Unit)?> { null }

val LocalMapLineClickHandler =
    staticCompositionLocalOf<((String) -> Unit)?> { null }

val LocalMapPitchEnabled = staticCompositionLocalOf { true }

@Suppress("LongParameterList")
@Composable
fun MapLibreHost(
    points: List<MapPoint>,
    modifier: Modifier = Modifier,
    style: MapStyleSelection = MapStyleSelection.STANDARD,
    initialCamera: MapCameraRegion? = null,
    cameraTarget: MapCameraRegion? = null,
    cameraTargetVersion: Int = 0,
    lines: List<MapLine> = emptyList(),
    colorSchemePreference: AppColorSchemePreference = LocalMapColorSchemePreference.current,
    isOffline: Boolean = LocalMapOffline.current,
    interactive: Boolean = true,
    showLabels: Boolean = true,
    showsGrid: Boolean = false,
    clusteringEnabled: Boolean = true,
    northLocked: Boolean = false,
    showsUserLocation: Boolean = false,
    showsScale: Boolean = false,
    onCameraIdle: ((MapCameraRegion) -> Unit)? = null,
    onPointClick: ((String) -> Unit)? = null,
    onMapClick: ((LatLng) -> Unit)? = null,
    onMapLongPress: ((LatLng) -> Unit)? = null,
    onStyleLoadingChange: ((Boolean) -> Unit)? = null,
) {
    var scaleRegion by remember(initialCamera) { mutableStateOf(initialCamera) }
    var scaleHeight by remember { mutableStateOf(0) }
    val density = LocalDensity.current
    val bottomOverlayClearance = if (showsScale && scaleHeight > 0) {
        with(density) { scaleHeight.toDp() } + SCALE_BAR_CHROME_GAP
    } else {
        0.dp
    }
    LaunchedEffect(showsScale, cameraTarget, cameraTargetVersion) {
        if (showsScale && cameraTarget != null) {
            scaleRegion = cameraTarget
        }
    }
    val reportedIdle: ((MapCameraRegion) -> Unit)? =
        if (!showsScale && onCameraIdle == null) {
            null
        } else {
            { region ->
                if (showsScale) scaleRegion = region
                onCameraIdle?.invoke(region)
            }
        }
    val renderedPoints = if (clusteringEnabled) points else points.map { it.copy(isClusterable = false) }
    val config = MapHostConfig(
        points = renderedPoints,
        style = style,
        initialCamera = initialCamera,
        cameraTarget = cameraTarget,
        cameraTargetVersion = cameraTargetVersion,
        lines = lines,
        colorSchemePreference = colorSchemePreference,
        isOffline = isOffline,
        interactive = interactive,
        showLabels = showLabels,
        showsGrid = showsGrid,
        northLocked = northLocked,
        showsUserLocation = showsUserLocation,
        bottomOverlayClearance = bottomOverlayClearance,
        onCameraIdle = reportedIdle,
        onPointClick = onPointClick,
        onMapClick = onMapClick,
        onMapLongPress = onMapLongPress,
        onStyleLoadingChange = onStyleLoadingChange,
    )
    Box(modifier) {
        LocalMapLibreHostRenderer.current?.Host(
            config = config,
            modifier = Modifier.fillMaxSize(),
        )
        if (showsScale) {
            MapScaleBar(
                region = scaleRegion,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .onSizeChanged { scaleHeight = it.height },
            )
        }
    }
}

private val SCALE_BAR_CHROME_GAP = 4.dp
