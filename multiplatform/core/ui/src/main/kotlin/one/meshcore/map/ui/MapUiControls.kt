package one.meshcore.map.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalFloatingToolbar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.UiComposable
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import one.meshcore.contact.UserLocation
import one.meshcore.core.resources.R
import one.meshcore.map.CENTER_ON_USER_SPAN_DEG
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.MapFilterHost
import one.meshcore.map.MapFilterState
import one.meshcore.map.MapLine
import one.meshcore.map.MapPoint
import one.meshcore.map.MapStyleDisabledReason
import one.meshcore.map.MapStyleGate
import one.meshcore.map.MapStyleSelection
import one.meshcore.map.MetricSnrBadgeFormatter
import one.meshcore.map.SnrBadgeFormatter
import one.meshcore.map.localeUsesMetric
import one.meshcore.map.locateTapCoordinate
import one.meshcore.map.mapScaleBarModel
import one.meshcore.map.mapStyleFromRaw
import one.meshcore.map.mapsAppearancePreference
import one.meshcore.map.userLocateCameraRegion
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.LPPDisplay
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.menu.McMenuSectionHeader

@Composable
@UiComposable
fun <T> BoxScope.FramedStatusMap(
    points: List<MapPoint>,
    lines: List<MapLine>,
    region: MapCameraRegion?,
    cameraResetKey: T,
    colorSchemePreference: AppColorSchemePreference,
    isOffline: Boolean,
    locationService: LocationService?,
    userLocation: UserLocation?,
    chrome: MapDisplayChrome?,
    fallbackStyle: MapStyleSelection,
    styleDisabled: (MapStyleSelection) -> Boolean,
    styleDisabledReason: (MapStyleSelection) -> String?,
    onPointClick: ((String) -> Unit)? = null,
    externalCameraTarget: MapCameraRegion? = null,
    externalCameraTargetVersion: Int = 0,
    onCameraIdle: ((MapCameraRegion) -> Unit)? = null,
    onCenterAllTapped: (() -> Unit)? = null,
    betweenLocateAndCenter:
    @UiComposable
    @Composable () -> Unit = {},
) {
    var cameraTarget by remember(cameraResetKey) { mutableStateOf(region) }
    var cameraTargetVersion by remember { mutableIntStateOf(0) }
    LaunchedEffect(externalCameraTarget, externalCameraTargetVersion) {
        if (externalCameraTarget != null && externalCameraTargetVersion > 0) {
            cameraTarget = externalCameraTarget
            cameraTargetVersion += 1
        }
    }
    MapLibreHost(
        points = points,
        lines = lines,
        style = chrome?.style ?: fallbackStyle,
        initialCamera = region,
        cameraTarget = cameraTarget,
        cameraTargetVersion = cameraTargetVersion,
        colorSchemePreference = colorSchemePreference,
        isOffline = isOffline,
        showLabels = chrome?.showLabels ?: true,
        showsGrid = chrome?.showGrid ?: false,
        clusteringEnabled = chrome?.clusteringEnabled ?: true,
        northLocked = chrome?.northLocked ?: false,
        showsUserLocation = true,
        showsScale = true,
        onCameraIdle = onCameraIdle,
        onPointClick = onPointClick,
        modifier = Modifier.fillMaxSize(),
    )
    MapCornerControls(
        onCenterAll = {
            region?.let { framed ->
                cameraTarget = framed
                cameraTargetVersion += 1
                onCenterAllTapped?.invoke()
            }
        },
        centerAllEnabled = region != null,
        locationService = locationService,
        knownLocation = {
            userLocation?.let { LatLng(it.latitude, it.longitude) }
        },
        onFrameUser = { framed ->
            cameraTarget = framed
            cameraTargetVersion += 1
        },
        chrome = chrome,
        styleDisabled = styleDisabled,
        styleDisabledReason = styleDisabledReason,
        betweenLocateAndCenter = betweenLocateAndCenter,
    )
}

private val MAP_CORNER_INSET = 8.dp
private val MAP_CORNER_GAP = 8.dp

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BoxScope.MapCornerControls(
    onCenterAll: () -> Unit,
    centerAllEnabled: Boolean,
    locationService: LocationService?,
    knownLocation: () -> LatLng?,
    onFrameUser: (MapCameraRegion) -> Unit,
    chrome: MapDisplayChrome?,
    styleDisabled: (MapStyleSelection) -> Boolean,
    styleDisabledReason: (MapStyleSelection) -> String?,
    betweenLocateAndCenter:
    @UiComposable
    @Composable () -> Unit = {},
) {
    Column(
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .padding(MAP_CORNER_INSET),
        verticalArrangement = Arrangement.spacedBy(MAP_CORNER_GAP),
        horizontalAlignment = Alignment.End,
    ) {
        MapLocateButton(
            locationService = locationService,
            knownLocation = knownLocation,
            onFrame = onFrameUser,
        )
        VerticalFloatingToolbar(
            expanded = true,
            colors = FloatingToolbarDefaults.standardFloatingToolbarColors(
                toolbarContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            ),
        ) {
            betweenLocateAndCenter()
            IconButton(
                onClick = onCenterAll,
                enabled = centerAllEnabled,
            ) {
                Icon(
                    painter = painterResource(AppIcons.LocationOn),
                    contentDescription = stringResource(R.string.map_controls_center_all),
                )
            }
            if (chrome != null) {
                MapOptionsMenu(
                    chrome = chrome,
                    styleDisabled = styleDisabled,
                    styleDisabledReason = styleDisabledReason,
                    asToolbarAction = true,
                )
            }
        }
    }
}

@Composable
fun MapScaleBar(region: MapCameraRegion?, modifier: Modifier = Modifier) {
    val model = region?.let {
        mapScaleBarModel(it, localeUsesMetric(LocalLocale.current.region), LPPDisplay.currentLengthSymbols())
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        if (model == null) return@BoxWithConstraints
        val lineWidth = maxWidth * model.fractionOfViewport
        Column(
            Modifier
                .padding(SCALE_BAR_INSET)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = SCALE_BAR_SCRIM_ALPHA))
                .padding(horizontal = 6.dp, vertical = 4.dp)
                .semantics { contentDescription = model.label },
        ) {
            Text(
                text = model.label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Box(
                Modifier
                    .width(lineWidth)
                    .height(SCALE_BAR_THICKNESS)
                    .background(MaterialTheme.colorScheme.onSurface),
            )
        }
    }
}

private val SCALE_BAR_INSET = 12.dp
private val SCALE_BAR_THICKNESS = 3.dp
private const val SCALE_BAR_SCRIM_ALPHA = 0.88f

class MapTabVisibility(visible: Boolean) {
    var visible by mutableStateOf(visible)

    fun ifVisible(action: () -> Unit) {
        if (visible) action()
    }
}

val LocalMapTabVisibility = staticCompositionLocalOf { MapTabVisibility(visible = true) }

@Composable
fun rememberSavedMapStyle(preferences: PreferencesStore?): MapStyleSelection {
    var style by remember { mutableStateOf(MapStyleSelection.STANDARD) }
    LaunchedEffect(preferences) {
        val prefs = preferences ?: return@LaunchedEffect
        style = mapStyleFromRaw(prefs.getString(PersistenceKeys.MAP_STYLE_SELECTION))
    }
    return style
}

@Composable
fun MapFilterButton(
    host: MapFilterHost,
    filter: MapFilterState,
    onFilterChange: (MapFilterState) -> Unit,
    modifier: Modifier = Modifier,
    onAdvancedFilters: (() -> Unit)? = null,
    asToolbarAction: Boolean = false,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val filterActive = !filter.seedEquals(host)
    val filterActiveLabel = stringResource(R.string.map_controls_filter_active)
    val iconModifier = if (filterActive) {
        Modifier.semantics { stateDescription = filterActiveLabel }
    } else {
        Modifier
    }
    Box(modifier) {
        if (asToolbarAction) {
            IconButton(
                onClick = { menuOpen = true },
                colors = if (filterActive) {
                    IconButtonDefaults.iconButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                } else {
                    IconButtonDefaults.iconButtonColors()
                },
            ) {
                Icon(
                    painter = painterResource(AppIcons.FilterList),
                    contentDescription = stringResource(R.string.map_controls_filter),
                    modifier = iconModifier,
                )
            }
        } else {
            SmallFloatingActionButton(
                onClick = { menuOpen = true },
                containerColor = if (filterActive) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                },
                contentColor = if (filterActive) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            ) {
                Icon(
                    painter = painterResource(AppIcons.FilterList),
                    contentDescription = stringResource(R.string.map_controls_filter),
                    modifier = iconModifier,
                )
            }
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            McMenuSectionHeader(text = stringResource(R.string.map_controls_filter))
            McMenuItem(
                text = stringResource(R.string.contacts_segment_favorites),
                leadingIcon = AppIcons.Star,
                selected = filter.favoritesOnly,
                onClick = { onFilterChange(filter.setFavoritesOnly(!filter.favoritesOnly)) },
            )
            McMenuItem(
                text = stringResource(R.string.map_callout_discovered),
                leadingIcon = AppIcons.Nodes,
                selected = filter.showDiscovered,
                enabled = !filter.favoritesOnly,
                onClick = { onFilterChange(filter.setShowDiscovered(!filter.showDiscovered)) },
            )
            if (host.includesTypes) {
                HorizontalDivider()
                McMenuItem(
                    text = stringResource(R.string.map_controls_contacts_and_sensors),
                    selected = filter.showChat,
                    enabled = !filter.favoritesOnly,
                    onClick = {
                        onFilterChange(filter.setShowChat(!filter.showChat, host))
                    },
                )
                McMenuItem(
                    text = stringResource(R.string.contacts_segment_repeaters),
                    selected = filter.showRepeater,
                    enabled = !filter.favoritesOnly,
                    onClick = {
                        onFilterChange(filter.setShowRepeater(!filter.showRepeater, host))
                    },
                )
                McMenuItem(
                    text = stringResource(R.string.contacts_segment_rooms),
                    selected = filter.showRoom,
                    enabled = !filter.favoritesOnly,
                    onClick = {
                        onFilterChange(filter.setShowRoom(!filter.showRoom, host))
                    },
                )
            }
            if (host.includesAdvanced && onAdvancedFilters != null) {
                HorizontalDivider()
                McMenuItem(
                    text = stringResource(R.string.map_filters_title),
                    leadingIcon = AppIcons.FilterList,
                    onClick = {
                        menuOpen = false
                        onAdvancedFilters()
                    },
                )
            }
        }
    }
}

@Composable
fun rememberMapDisplayChrome(
    store: MapDisplayPreferencesStore?,
    preferences: PreferencesStore? = null,
): MapDisplayChrome {
    val savedStyle = rememberSavedMapStyle(preferences)
    val style = store?.mapStyle?.collectAsStateWithLifecycle()?.value ?: savedStyle
    val showLabels = store?.mapShowLabels?.collectAsStateWithLifecycle()?.value
        ?: PersistenceKeys.DEFAULT_MAP_SHOW_LABELS
    val showGrid = store?.mapShowGrid?.collectAsStateWithLifecycle()?.value
        ?: PersistenceKeys.DEFAULT_MAP_SHOW_GRID
    val clusteringEnabled = store?.mapClusteringEnabled?.collectAsStateWithLifecycle()?.value
        ?: PersistenceKeys.DEFAULT_MAP_CLUSTERING_ENABLED
    val northLocked = store?.mapNorthLocked?.collectAsStateWithLifecycle()?.value
        ?: PersistenceKeys.DEFAULT_MAP_NORTH_LOCKED
    val colorScheme = mapsAppearancePreference(
        store?.mapColorScheme?.collectAsStateWithLifecycle()?.value ?: LocalMapColorSchemePreference.current,
    )
    return MapDisplayChrome(
        style = style,
        showLabels = showLabels,
        showGrid = showGrid,
        clusteringEnabled = clusteringEnabled,
        northLocked = northLocked,
        colorScheme = colorScheme,
        setStyle = { next -> store?.setMapStyle(next) },
        toggleLabels = { store?.setMapShowLabels(!showLabels) },
        toggleGrid = { store?.setMapShowGrid(!showGrid) },
        toggleClustering = { store?.setMapClusteringEnabled(!clusteringEnabled) },
        toggleNorthLock = { store?.setMapNorthLocked(!northLocked) },
    )
}

@Composable
fun MapOptionsMenu(
    chrome: MapDisplayChrome,
    styleDisabled: (MapStyleSelection) -> Boolean,
    styleDisabledReason: (MapStyleSelection) -> String?,
    modifier: Modifier = Modifier,
    asToolbarAction: Boolean = false,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Box(modifier) {
        if (asToolbarAction) {
            androidx.compose.material3.IconButton(onClick = { menuOpen = true }) {
                Icon(
                    painter = painterResource(AppIcons.Layers),
                    contentDescription = stringResource(R.string.map_style_accessibility_label),
                )
            }
        } else {
            SmallFloatingActionButton(
                onClick = { menuOpen = true },
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Icon(
                    painter = painterResource(AppIcons.Layers),
                    contentDescription = stringResource(R.string.map_style_accessibility_label),
                )
            }
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            McMenuSectionHeader(text = stringResource(R.string.map_controls_map_options))
            MapStyleSelection.entries.forEach { style ->
                val reason = styleDisabledReason(style)
                McMenuItem(
                    text = mapStyleSelectionLabel(style),
                    leadingIcon = AppIcons.Layers,
                    selected = style == chrome.style,
                    enabled = !styleDisabled(style),
                    modifier = if (reason != null) {
                        Modifier.semantics { stateDescription = reason }
                    } else {
                        Modifier
                    },
                    onClick = {
                        menuOpen = false
                        chrome.setStyle(style)
                    },
                )
            }
            HorizontalDivider()
            McMenuItem(
                text = stringResource(R.string.map_controls_show_labels),
                selected = chrome.showLabels,
                onClick = { chrome.toggleLabels() },
            )
            McMenuItem(
                text = stringResource(R.string.map_controls_grid),
                selected = chrome.showGrid,
                onClick = { chrome.toggleGrid() },
            )
            McMenuItem(
                text = stringResource(R.string.map_controls_cluster_nodes),
                selected = chrome.clusteringEnabled,
                onClick = { chrome.toggleClustering() },
            )
            McMenuItem(
                text = stringResource(R.string.map_controls_lock_north),
                selected = chrome.northLocked,
                onClick = { chrome.toggleNorthLock() },
            )
        }
    }
}

@Composable
fun mapStyleSelectionLabel(style: MapStyleSelection): String = when (style) {
    MapStyleSelection.STANDARD -> stringResource(R.string.map_style_standard)
    MapStyleSelection.SATELLITE -> stringResource(R.string.map_style_satellite)
    MapStyleSelection.TOPO -> stringResource(R.string.map_style_topo)
}

@Composable
fun rememberNetworkOnlyStyleGate(
    isNetworkAvailable: Boolean,
): Pair<
    (MapStyleSelection) -> Boolean,
    (MapStyleSelection) -> String?,
    > {
    val requiresNetworkHint = stringResource(R.string.map_style_requires_network)
    val noOfflineCoverageHint = stringResource(R.string.map_style_no_offline_coverage)
    return remember(isNetworkAvailable, requiresNetworkHint, noOfflineCoverageHint) {
        val disabled: (MapStyleSelection) -> Boolean = { style ->
            MapStyleGate.isDisabled(style, isNetworkAvailable, hasOfflineCoverage = true)
        }
        val reason: (MapStyleSelection) -> String? = { style ->
            when (MapStyleGate.disabledReason(style, isNetworkAvailable, hasOfflineCoverage = true)) {
                MapStyleDisabledReason.REQUIRES_NETWORK -> requiresNetworkHint
                MapStyleDisabledReason.NO_OFFLINE_COVERAGE -> noOfflineCoverageHint
                null -> null
            }
        }
        disabled to reason
    }
}

@Composable
fun PathDistanceBanner(
    hopCount: Int,
    totalPathDistanceMeters: Double?,
    modifier: Modifier = Modifier,
    isDistanceIncomplete: Boolean = false,
    showsHopCount: Boolean = true,
    formatter: SnrBadgeFormatter = rememberSnrBadgeFormatter(),
) {
    val hopsLabel = if (showsHopCount) {
        stringResource(R.string.contacts_trace_map_hops, hopCount)
    } else {
        null
    }
    val distanceLabel = totalPathDistanceMeters?.let(formatter::formatDistance)
    val incompleteLabel = if (isDistanceIncomplete) {
        stringResource(R.string.chats_path_distance_incomplete)
    } else {
        null
    }
    val spoken = joinPathDistanceBanner(hopsLabel, distanceLabel, incompleteLabel)
    var showExplanation by remember { mutableStateOf(false) }
    Surface(
        modifier = modifier
            .padding(horizontal = HORIZONTAL_PADDING, vertical = VERTICAL_PADDING)
            .semantics(mergeDescendants = true) { contentDescription = spoken },
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.extraSmall,
    ) {
        Row {
            Text(
                text = joinPathDistanceBanner(hopsLabel, distanceLabel),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(horizontal = CHIP_H_PADDING, vertical = CHIP_V_PADDING),
            )
            if (isDistanceIncomplete) {
                IconButton(onClick = { showExplanation = true }) {
                    Icon(painter = painterResource(AppIcons.Info), contentDescription = incompleteLabel)
                }
            }
        }
    }
    if (showExplanation) {
        AcknowledgedAlertDialog(
            title = stringResource(R.string.chats_path_distance_incomplete_title),
            message = stringResource(R.string.chats_path_distance_incomplete_explanation),
            confirmLabel = stringResource(R.string.localizable_common_ok),
            onDismiss = { showExplanation = false },
        )
    }
}

internal fun snrBadgeUnitResource() = R.string.remotenodes_remote_nodes_status_snr_badge_unit

@Composable
fun rememberSnrBadgeFormatter(): SnrBadgeFormatter {
    val unit = stringResource(snrBadgeUnitResource())
    val system = LPPDisplay.currentMeasurementSystem()
    val symbols = LPPDisplay.currentLengthSymbols()
    return remember(unit, system, symbols) {
        MetricSnrBadgeFormatter(snrUnit = unit, system = system, symbols = symbols)
    }
}

fun tracePathBannerHopCount(hopCountIncludingEndpoints: Int): Int =
    hopCountIncludingEndpoints - TRACE_BANNER_ENDPOINT_COUNT

fun joinPathDistanceBanner(hopsLabel: String?, formattedDistance: String?, incompleteLabel: String? = null): String =
    listOfNotNull(hopsLabel, formattedDistance, incompleteLabel).joinToString(", ")

private val HORIZONTAL_PADDING = 16.dp
private val VERTICAL_PADDING = 8.dp
private val CHIP_H_PADDING = 12.dp
private val CHIP_V_PADDING = 6.dp
private const val TRACE_BANNER_ENDPOINT_COUNT = 2

private val ACTIVE_FILTER_GAP = 8.dp

data class MapDisplayChrome(
    val style: MapStyleSelection,
    val showLabels: Boolean,
    val showGrid: Boolean = PersistenceKeys.DEFAULT_MAP_SHOW_GRID,
    val clusteringEnabled: Boolean,
    val northLocked: Boolean,
    val colorScheme: AppColorSchemePreference,
    val setStyle: (MapStyleSelection) -> Unit,
    val toggleLabels: () -> Unit,
    val toggleGrid: () -> Unit = {},
    val toggleClustering: () -> Unit,
    val toggleNorthLock: () -> Unit,
)

val LocalMapColorSchemePreference = staticCompositionLocalOf { AppColorSchemePreference.SYSTEM }
val LocalMapOffline = staticCompositionLocalOf { false }

@Composable
fun MapLocateButton(
    locationService: LocationService?,
    knownLocation: () -> LatLng?,
    onFrame: (MapCameraRegion) -> Unit,
    modifier: Modifier = Modifier,
    freshFixOnly: Boolean = false,
    spanDeg: Double = CENTER_ON_USER_SPAN_DEG,
) {
    val scope = rememberCoroutineScope()
    SmallFloatingActionButton(
        onClick = {
            scope.launch {
                val coordinate = locateTapCoordinate(
                    known = knownLocation(),
                    locationService = locationService,
                    freshFixOnly = freshFixOnly,
                ) ?: return@launch
                onFrame(userLocateCameraRegion(coordinate, spanDeg))
            }
        },
        containerColor = FloatingActionButtonDefaults.containerColor,
        modifier = modifier,
    ) {
        Icon(
            painter = painterResource(AppIcons.MyLocation),
            contentDescription = stringResource(R.string.map_controls_center_on_my_location),
        )
    }
}

data class MapOutboundPathCopy(val label: String, val value: String)

data class MapOutboundPathLabels(
    val routingLabel: String,
    val floodValue: String,
    val pathLengthLabel: String,
    val hopSingular: String,
    val hopsTemplate: String,
    val hopCountLabel: String? = null,
)
