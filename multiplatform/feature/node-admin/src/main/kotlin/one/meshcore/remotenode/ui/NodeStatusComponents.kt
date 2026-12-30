package one.meshcore.remotenode.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import one.meshcore.backup.ContactDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.battery.BatteryOcv
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.chat.ui.chatMonthDayLabel
import one.meshcore.contact.ContactService
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.UserLocation
import one.meshcore.contact.collectContactUiReloads
import one.meshcore.contact.getContact
import one.meshcore.contact.pathHopCount
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.MapPoint
import one.meshcore.map.MapStyleSelection
import one.meshcore.map.PinStyle
import one.meshcore.map.boundingRegion
import one.meshcore.map.ui.FramedStatusMap
import one.meshcore.map.ui.rememberNetworkOnlyStyleGate
import one.meshcore.meshcore.StatusResponse
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.remotenode.NodeLocationFix
import one.meshcore.runExceptionFallback
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.ui.LocalShellOverlayNavigator
import one.meshcore.ui.PossibleMatchMarker
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubStatusRow
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubCardAction
import kotlin.math.abs
import kotlin.math.roundToInt

internal fun showsStatusGuestMode(permissionLevel: RoomPermissionLevel): Boolean =
    permissionLevel == RoomPermissionLevel.GUEST

@Composable
fun NodeStatusHeader(target: RemoteAdminTargetDto, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(LABEL_SPACING),
    ) {
        Text(target.name, style = MaterialTheme.typography.titleMedium)
        if (showsStatusGuestMode(target.permissionLevel)) {
            Text(
                text = stringResource(R.string.remotenodes_remote_nodes_status_guest_mode),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun ClockDriftWarning(driftSeconds: Double) {
    val magnitude = formatDriftMagnitude(abs(driftSeconds))
    val text = if (driftSeconds > 0) {
        stringResource(R.string.remotenodes_remote_nodes_status_clock_ahead, magnitude)
    } else {
        stringResource(R.string.remotenodes_remote_nodes_status_clock_behind, magnitude)
    }
    ListItem(
        leadingContent = {
            Icon(
                painter = painterResource(CLOCK_DRIFT_WARNING_ICON),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
        )
    }
}

internal val CLOCK_DRIFT_WARNING_ICON get() = AppIcons.AccessTime

@Composable
private fun formatDriftMagnitude(seconds: Double): String {
    val day = stringResource(R.string.android_relative_age_days)
    val hour = stringResource(R.string.android_relative_age_hours)
    val minute = stringResource(R.string.android_relative_age_minutes)
    val second = stringResource(R.string.android_relative_age_seconds)
    return NodeStatusFormat.driftMagnitudeUnits(seconds).joinToString(" ") { part ->
        val template = when (part.unit) {
            DriftUnit.DAYS -> day
            DriftUnit.HOURS -> hour
            DriftUnit.MINUTES -> minute
            DriftUnit.SECONDS -> second
        }
        formatTemplate(template, listOf(part.count))
    }
}

internal const val CLOCK_DRIFT_WARNING_THRESHOLD_SECONDS = 300.0

private val LABEL_SPACING = 6.dp

@Composable
fun StatusSection(
    title: String,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    isLoading: Boolean,
    onReload: (() -> Unit)? = null,
    reloadAccessibilityLabel: String? = null,
    reloadEnabled: Boolean = true,
    isRadioReady: Boolean = true,
    footer: String? = null,
    figure: String? = null,
    pinnedContent: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        PreferenceHubCard {
            RemoteSectionHeader(
                title = title,
                expanded = expanded,
                onExpandedChange = onExpandedChange,
                isLoading = isLoading,
                onReload = onReload,
                reloadAccessibilityLabel = reloadAccessibilityLabel,
                reloadEnabled = reloadEnabled,
                isRadioReady = isRadioReady,
                figure = figure,
            )
            pinnedContent?.invoke()
            if (expanded) content()
        }
        if (expanded && footer != null) {
            PreferenceHubFooter(footer)
        }
    }
}

@Composable
fun SectionErrorText(error: NodeSectionError?) {
    val text = when (error) {
        NodeSectionError.Timeout, NodeSectionError.Failed ->
            stringResource(R.string.remotenodes_remote_nodes_status_request_timed_out)
        is NodeSectionError.Message -> error.text
        null -> return
    }
    PreferenceHubStatusRow(text = text, color = MaterialTheme.colorScheme.error)
}

@Composable
fun OwnerInfoSection(viewModel: NodeStatusViewModel, state: NodeStatusState, isRadioReady: Boolean) {
    StatusSection(
        expanded = state.ownerInfoExpanded,
        onExpandedChange = viewModel::setOwnerInfoExpanded,
        title = stringResource(R.string.remotenodes_remote_nodes_status_owner_info),
        isLoading = state.isLoadingOwnerInfo,
        onReload = { viewModel.requestOwnerInfo() },
        reloadAccessibilityLabel = stringResource(
            R.string.remotenodes_remote_nodes_status_accessibility_reload_owner_info,
        ),
        isRadioReady = isRadioReady,
        footer = stringResource(R.string.remotenodes_remote_nodes_status_owner_info_footer),
    ) {
        val ownerInfo = state.ownerInfo
        when {
            state.ownerInfoSectionError != null -> SectionErrorText(state.ownerInfoSectionError)
            !ownerInfo.isNullOrEmpty() -> ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(ownerInfo, style = MaterialTheme.typography.bodyMedium)
            }
            state.ownerInfoLoaded -> PreferenceHubStatusRow(
                stringResource(R.string.remotenodes_remote_nodes_status_no_owner_info),
            )
        }
        if (state.ownerInfoSectionError == null) {
            state.firmwareVersion?.let { firmware ->
                ListItem(
                    trailingContent = {
                        Text(
                            text = firmware,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = stringResource(R.string.remotenodes_remote_nodes_settings_firmware))
                }
            }
        }
    }
}

@Composable
fun LiveTelemetrySection(
    viewModel: NodeStatusViewModel,
    state: NodeStatusState,
    sessionName: String,
    mapColorSchemePreference: AppColorSchemePreference,
    isOffline: Boolean,
    locationService: LocationService?,
    userLocation: UserLocation?,
    isRadioReady: Boolean,
    mapChrome: one.meshcore.map.ui.MapDisplayChrome,
    onOpenHistory: () -> Unit,
) {
    var showLocationFix by remember { mutableStateOf(false) }
    val overlayNavigator = LocalShellOverlayNavigator.current
    StatusSection(
        expanded = state.telemetryExpanded,
        onExpandedChange = viewModel::setTelemetryExpanded,
        title = stringResource(R.string.remotenodes_remote_nodes_status_telemetry),
        isLoading = state.isLoadingTelemetry,
        onReload = { viewModel.requestTelemetry() },
        reloadAccessibilityLabel = stringResource(
            R.string.remotenodes_remote_nodes_status_accessibility_reload_telemetry,
        ),
        isRadioReady = isRadioReady,
        footer = stringResource(R.string.remotenodes_remote_nodes_status_telemetry_footer),
    ) {
        LiveTelemetryReadout(
            isLoading = state.isLoadingTelemetry,
            loaded = state.telemetryLoaded,
            sectionError = state.telemetrySectionError,
            points = state.telemetryDataPoints,
            ocvValues = state.ocvValues,
        )
        val currentFix = state.currentLocationFix
        if (state.telemetryLoaded && currentFix != null) {
            ViewLocationOnMapButton(
                onClick = {
                    if (overlayNavigator != null) {
                        overlayNavigator.push(
                            ShellOverlayRoute.NodeLocationFix(currentFix.latitude, currentFix.longitude, sessionName),
                        )
                    } else {
                        showLocationFix = true
                    }
                },
            )
        }
        if (state.telemetryLoaded) {
            StatusHistoryLink(onClick = onOpenHistory)
        }
    }

    val fix = state.currentLocationFix
    if (showLocationFix && fix != null) {
        NodeLocationFixSheet(
            fix = fix,
            label = sessionName,
            colorSchemePreference = mapColorSchemePreference,
            isOffline = isOffline,
            locationService = locationService,
            userLocation = userLocation,
            onDismiss = { showLocationFix = false },
            mapChrome = mapChrome,
        )
    }
}

@Immutable
internal data class ResolvedNodePath(
    val summary: String,
    val hops: List<NodeRoutePathLogic.ResolvedPathHop>,
    val summarySpoken: String,
)

@Composable
internal fun rememberResolvedNodePath(
    contact: ContactDto,
    contacts: List<ContactDto>,
    discovered: List<DiscoveredNodeRecord>,
    userLocation: UserLocation?,
): ResolvedNodePath {
    val floodLabel = stringResource(R.string.remotenodes_remote_nodes_auth_no_route_set)
    val directLabel = stringResource(R.string.contacts_route_direct)
    val unknownHop = stringResource(R.string.remotenodes_remote_nodes_auth_path_hop_unknown)
    val summary = NodeRoutePathLogic.summaryText(contact, floodLabel, directLabel)
    val hops = remember(contact, contacts, discovered, userLocation, unknownHop) {
        NodeRoutePathLogic.resolveHops(contact, contacts, unknownHop, discovered, userLocation)
    }
    val summarySpoken = nodePathSummaryAccessibilityLabel(
        pathHopCount = contact.pathHopCount,
        pathDisplay = summary,
        directLabel = stringResource(R.string.contacts_detail_route_direct),
        prefixTemplate = stringResource(R.string.contacts_detail_route_prefix),
    )
    return ResolvedNodePath(summary, hops, summarySpoken)
}

@Composable
internal fun ResolvedPathHopLine(
    hop: NodeRoutePathLogic.ResolvedPathHop,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(RESOLVED_HOP_LINE_SPACING),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = hop.hex,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(hop.resolution.displayName, style = MaterialTheme.typography.bodyMedium)
        if (hop.resolution.matchKind == NodeNameMatchKind.FALLBACK) {
            PossibleMatchMarker()
        }
    }
}

private val RESOLVED_HOP_LINE_SPACING = 6.dp

suspend fun refreshRoutePathContact(
    current: ContactDto,
    radioID: Uuid,
    publicKey: ByteArray,
    fetch: suspend (Uuid, ByteArray) -> ContactDto?,
): ContactDto = runExceptionFallback({ current }) {
    fetch(radioID, publicKey) ?: current
}

@Composable
fun rememberLiveRoutePathContact(
    seed: ContactDto,
    target: RemoteAdminTargetDto,
    contactService: () -> ContactService?,
    invalidations: Flow<Unit> = emptyFlow(),
    enabled: Boolean = true,
): ContactDto {
    val publicKeyHash = target.publicKey.contentHashCode()
    val currentContactService = contactService()
    var live by remember(
        target.id,
        target.radioID,
        publicKeyHash,
        seed.id,
        seed.lastModified,
        currentContactService,
    ) {
        mutableStateOf(seed)
    }
    LaunchedEffect(
        enabled,
        target.id,
        target.radioID,
        publicKeyHash,
        seed.id,
        seed.lastModified,
        currentContactService,
    ) {
        if (!enabled) return@LaunchedEffect
        live = seed
        suspend fun reload() {
            live = refreshRoutePathContact(
                current = live,
                radioID = target.radioID,
                publicKey = target.publicKey,
            ) { radio, key -> currentContactService?.getContact(radio, key) }
        }
        reload()
        collectContactUiReloads(currentContactService, invalidations) { reload() }
    }
    return live
}

@Composable
fun previousVisitLabel(previousTimestamp: Double, nowEpochSeconds: Double): String =
    when (val caption = NodeStatusFormat.previousVisitCaption(previousTimestamp, nowEpochSeconds)) {
        is PreviousVisitCaption.MinutesAgo -> stringResource(
            R.string.remotenodes_remote_nodes_history_vs_minutes_ago,
            caption.minutes,
        )
        is PreviousVisitCaption.HoursAgo -> stringResource(
            R.string.remotenodes_remote_nodes_history_vs_hours_ago,
            caption.hours,
        )
        is PreviousVisitCaption.CalendarDate -> stringResource(
            R.string.remotenodes_remote_nodes_history_vs_date,
            chatMonthDayLabel(caption.epochSeconds, formatter = LocalTimestampFormatter.current),
        )
    }

@Composable
fun StatusHistoryLink(onClick: () -> Unit) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Text(stringResource(R.string.remotenodes_remote_nodes_history_title))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NodeHistoryDialog(
    snapshots: List<NodeStatusSnapshotDto>,
    nowEpochSeconds: Double,
    ocvArray: List<Int>,
    neighborNameResolver: (ByteArray) -> String?,
    mapColorSchemePreference: AppColorSchemePreference,
    mapStyle: MapStyleSelection,
    isOffline: Boolean,
    locationService: LocationService?,
    userLocation: UserLocation?,
    mapChrome: one.meshcore.map.ui.MapDisplayChrome?,
    onDismiss: () -> Unit,
    kind: NodeHistoryKind,
    hasAnyHistory: Boolean = snapshots.isNotEmpty(),
    selectedRange: one.meshcore.remotenode.HistoryTimeRange? = null,
    onRangeChange: ((one.meshcore.remotenode.HistoryTimeRange) -> Unit)? = null,
) {
    val title = when (kind) {
        NodeHistoryKind.TELEMETRY -> stringResource(R.string.remotenodes_remote_nodes_status_telemetry)
        NodeHistoryKind.STATUS, NodeHistoryKind.OVERVIEW ->
            stringResource(R.string.remotenodes_remote_nodes_history_title)
    }
    ShellCoverDialog(onDismiss = onDismiss, title = title) { innerPadding ->
        TelemetryOverviewScreen(
            snapshots = snapshots,
            nowEpochSeconds = nowEpochSeconds,
            ocvArray = ocvArray,
            neighborNameResolver = neighborNameResolver,
            mapColorSchemePreference = mapColorSchemePreference,
            mapStyle = mapStyle,
            isOffline = isOffline,
            locationService = locationService,
            userLocation = userLocation,
            mapChrome = mapChrome,
            kind = kind,
            hasAnyHistory = hasAnyHistory,
            selectedRange = selectedRange,
            onRangeChange = onRangeChange,
            modifier = Modifier.padding(innerPadding),
        )
    }
}

@Composable
fun NodeHistoryDialogs(
    showStatusHistory: Boolean,
    showTelemetryHistory: Boolean,
    onDismissStatus: () -> Unit,
    onDismissTelemetry: () -> Unit,
    snapshots: List<NodeStatusSnapshotDto>,
    nowEpochSeconds: Double,
    ocvArray: List<Int>,
    neighborNameResolver: (ByteArray) -> String?,
    mapColorSchemePreference: AppColorSchemePreference,
    mapStyle: MapStyleSelection,
    isOffline: Boolean,
    locationService: LocationService?,
    userLocation: UserLocation?,
    mapChrome: one.meshcore.map.ui.MapDisplayChrome?,
    hasAnyHistory: Boolean = snapshots.isNotEmpty(),
    selectedRange: one.meshcore.remotenode.HistoryTimeRange? = null,
    onRangeChange: ((one.meshcore.remotenode.HistoryTimeRange) -> Unit)? = null,
) {
    @Composable
    fun Shown(show: Boolean, kind: NodeHistoryKind, onDismiss: () -> Unit) {
        if (!show) return
        NodeHistoryDialog(
            snapshots = snapshots,
            nowEpochSeconds = nowEpochSeconds,
            ocvArray = ocvArray,
            neighborNameResolver = neighborNameResolver,
            mapColorSchemePreference = mapColorSchemePreference,
            mapStyle = mapStyle,
            isOffline = isOffline,
            locationService = locationService,
            userLocation = userLocation,
            mapChrome = mapChrome,
            hasAnyHistory = hasAnyHistory,
            selectedRange = selectedRange,
            onRangeChange = onRangeChange,
            onDismiss = onDismiss,
            kind = kind,
        )
    }
    Shown(showStatusHistory, NodeHistoryKind.STATUS, onDismissStatus)
    Shown(showTelemetryHistory, NodeHistoryKind.TELEMETRY, onDismissTelemetry)
}

@Composable
fun ViewLocationOnMapButton(onClick: () -> Unit) {
    StatusMapButton(
        text = stringResource(R.string.remotenodes_remote_nodes_status_view_on_map),
        spokenLabel = stringResource(R.string.remotenodes_remote_nodes_status_accessibility_view_location_on_map),
        onClick = onClick,
    )
}

@Composable
internal fun StatusMapButton(text: String, spokenLabel: String, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        modifier = Modifier
            .preferenceHubCardAction()
            .semantics { contentDescription = spokenLabel },
    ) {
        Icon(
            painter = painterResource(AppIcons.Map),
            contentDescription = null,
            modifier = Modifier.size(SPINNER_SIZE).padding(end = 4.dp),
        )
        Text(text)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NodeLocationFixSheet(
    fix: NodeLocationFix,
    label: String,
    colorSchemePreference: AppColorSchemePreference,
    isOffline: Boolean,
    locationService: LocationService?,
    userLocation: UserLocation?,
    onDismiss: () -> Unit,
    mapStyle: MapStyleSelection = MapStyleSelection.STANDARD,
    mapChrome: one.meshcore.map.ui.MapDisplayChrome? = null,
) {
    ShellCoverDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.remotenodes_remote_nodes_status_location_map_title),
    ) { innerPadding ->
        NodeLocationFixContent(
            fix = fix,
            label = label,
            colorSchemePreference = colorSchemePreference,
            isOffline = isOffline,
            locationService = locationService,
            userLocation = userLocation,
            mapStyle = mapStyle,
            mapChrome = mapChrome,
            modifier = Modifier.padding(innerPadding),
        )
    }
}

@Composable
fun NodeLocationFixContent(
    fix: NodeLocationFix,
    label: String,
    colorSchemePreference: AppColorSchemePreference,
    isOffline: Boolean,
    locationService: LocationService?,
    userLocation: UserLocation?,
    mapStyle: MapStyleSelection = MapStyleSelection.STANDARD,
    mapChrome: one.meshcore.map.ui.MapDisplayChrome? = null,
    modifier: Modifier = Modifier,
) {
    val chrome = mapChrome
    val (styleDisabled, styleDisabledReason) = rememberNetworkOnlyStyleGate(isNetworkAvailable = !isOffline)
    val coordinate = LatLng(fix.latitude, fix.longitude)
    val region = remember(coordinate) { listOf(coordinate).boundingRegion() }
    val points = remember(coordinate, label) {
        listOf(
            MapPoint(
                id = "telemetry-location-fix",
                coordinate = coordinate,
                pinStyle = PinStyle.LOCATION_FIX_LATEST,
                label = label,
                isClusterable = false,
            ),
        )
    }
    Box(
        modifier.fillMaxSize(),
    ) {
        FramedStatusMap(
            points = points,
            lines = emptyList(),
            region = region,
            cameraResetKey = region,
            colorSchemePreference = colorSchemePreference,
            isOffline = isOffline,
            locationService = locationService,
            userLocation = userLocation,
            chrome = chrome,
            fallbackStyle = mapStyle,
            styleDisabled = styleDisabled,
            styleDisabledReason = styleDisabledReason,
        )
    }
}

private val SPINNER_SIZE = 16.dp

val NodeStatusState.needsHistory: Boolean
    get() = statusExpanded || telemetryExpanded || neighborsExpanded

@Composable
fun StatusCountersSection(
    viewModel: NodeStatusViewModel,
    state: NodeStatusState,
    nowEpochSeconds: Double,
    isRadioReady: Boolean,
    onOpenHistory: () -> Unit,
) {
    StatusSection(
        expanded = state.statusExpanded,
        onExpandedChange = viewModel::setStatusExpanded,
        title = stringResource(R.string.remotenodes_remote_nodes_status_status_section),
        isLoading = state.isLoadingStatus,
        onReload = { viewModel.requestStatus() },
        reloadAccessibilityLabel = stringResource(
            R.string.remotenodes_remote_nodes_status_accessibility_reload_status,
        ),
        isRadioReady = isRadioReady,
    ) {
        val status = state.status
        when {
            state.statusSectionError != null && status == null ->
                SectionErrorText(state.statusSectionError)
            status != null -> {
                StatusRows(status = status, deltas = state.statusDeltas, ocvValues = state.ocvValues)
                state.previousStatusSnapshot?.let { previous ->
                    PreferenceHubStatusRow(previousVisitLabel(previous.timestamp, nowEpochSeconds))
                }
                StatusHistoryLink(onClick = onOpenHistory)
            }
        }
    }
}

@Composable
fun StatusRows(
    status: StatusResponse,
    deltas: StatusMetricDeltas,
    ocvValues: List<Int>,
    batteryLeadsWithVoltage: Boolean = false,
) {
    val percent = BatteryOcv.percentage(status.battery, ocvValues)
    val voltage = "${NodeStatusFormat.voltage(status.battery)}$VOLT_UNIT"
    val percentText = "$percent$PERCENT_UNIT"
    val batteryFigure = if (batteryLeadsWithVoltage) "$voltage ($percentText)" else "$percentText ($voltage)"
    ListItem(
        trailingContent = {
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(METRIC_TREND_GAP),
            ) {
                Text(
                    text = batteryFigure,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                deltas.batteryVolts?.let { delta ->
                    StatusDeltaView(
                        delta = delta,
                        higherIsBetter = true,
                        unit = VOLT_UNIT,
                        fractionDigits = 3,
                    )
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_status_battery))
    }
    ListItem(
        trailingContent = {
            Text(
                text = uptimeText(status.uptime),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_status_uptime))
    }
    ListItem(
        trailingContent = {
            Text(
                text = airtimeText(status),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_status_airtime))
    }
    ListItem(
        trailingContent = {
            Text(
                text = airtimePercentText(status),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_status_airtime_percent))
    }
    ListItem(
        trailingContent = {
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(METRIC_TREND_GAP),
            ) {
                Text(
                    text = "${status.lastRSSI}$DBM_UNIT",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                deltas.rssi?.let { delta ->
                    StatusDeltaView(
                        delta = delta,
                        higherIsBetter = true,
                        unit = DBM_UNIT,
                        fractionDigits = 0,
                    )
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_status_last_rssi))
    }
    ListItem(
        trailingContent = {
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(METRIC_TREND_GAP),
            ) {
                Text(
                    text = "${NodeStatusFormat.oneDecimal(status.lastSNR)}$DB_UNIT",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                deltas.snr?.let { delta ->
                    StatusDeltaView(
                        delta = delta,
                        higherIsBetter = true,
                        unit = DB_UNIT,
                        fractionDigits = 1,
                    )
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_status_last_snr))
    }
    ListItem(
        trailingContent = {
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(METRIC_TREND_GAP),
            ) {
                Text(
                    text = "${status.noiseFloor}$DBM_UNIT",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                deltas.noiseFloor?.let { delta ->
                    StatusDeltaView(
                        delta = delta,
                        higherIsBetter = false,
                        unit = DBM_UNIT,
                        fractionDigits = 0,
                    )
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_status_noise_floor))
    }

    Text(
        text = stringResource(R.string.remotenodes_remote_nodes_status_packets),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(
            start = PreferenceHubCardPadding,
            end = PreferenceHubCardPadding,
            top = LABEL_SPACING,
        ),
    )
    ListItem(
        trailingContent = {
            Text(
                text = NodeStatusFormat.count(status.packetsSent),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_status_packets_sent))
    }
    ListItem(
        trailingContent = {
            Text(
                text = NodeStatusFormat.count(status.packetsReceived),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_status_packets_received))
    }
    ListItem(
        trailingContent = {
            Text(
                text = NodeStatusFormat.count(status.sentDirect),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_status_sent_direct))
    }
    ListItem(
        trailingContent = {
            Text(
                text = NodeStatusFormat.count(status.sentFlood),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_status_sent_flood))
    }
    ListItem(
        trailingContent = {
            Text(
                text = NodeStatusFormat.count(status.receivedDirect),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_status_received_direct))
    }
    ListItem(
        trailingContent = {
            Text(
                text = NodeStatusFormat.count(status.receivedFlood),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_status_received_flood))
    }
    ListItem(
        trailingContent = {
            Text(
                text = NodeStatusFormat.count(
                    status.directDuplicates.toLong() + status.floodDuplicates.toLong(),
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_status_duplicates))
    }
    if (status.receiveErrors > 0L) {
        ListItem(
            trailingContent = {
                Text(
                    text = NodeStatusFormat.count(status.receiveErrors),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(text = stringResource(R.string.remotenodes_remote_nodes_status_receive_errors))
        }
    }
}

@Composable
private fun uptimeText(seconds: Long): String {
    val parts = NodeStatusFormat.uptimeComponents(seconds)
    return when {
        parts.days > 0 -> pluralStringResource(
            R.plurals.android_remotenodes_status_uptime_days,
            parts.days,
            parts.days,
            parts.hours,
            parts.minutes,
        )
        parts.hours > 0 -> stringResource(
            R.string.remotenodes_remote_nodes_status_uptime_hours,
            parts.hours,
            parts.minutes,
        )
        else -> stringResource(R.string.remotenodes_remote_nodes_status_uptime_minutes, parts.minutes)
    }
}

@Composable
private fun airtimeText(status: StatusResponse): String =
    "$TX_PREFIX ${uptimeText(status.airtime)} / $RX_PREFIX ${uptimeText(status.rxAirtime)}"

@Composable
private fun airtimePercentText(status: StatusResponse): String {
    val percents = NodeStatusFormat.airtimePercents(status) ?: return EM_DASH
    return "$TX_PREFIX ${NodeStatusFormat.oneDecimal(percents.tx)}$PERCENT_UNIT / " +
        "$RX_PREFIX ${NodeStatusFormat.oneDecimal(percents.rx)}$PERCENT_UNIT"
}

private const val VOLT_UNIT = " V"
private const val DBM_UNIT = " dBm"
private const val DB_UNIT = " dB"
private const val PERCENT_UNIT = "%"
private const val TX_PREFIX = "TX"
private const val RX_PREFIX = "RX"
private const val EM_DASH = "—"

private val METRIC_TREND_GAP = 2.dp

internal enum class StatusDeltaTint { MUTED, GREEN, ORANGE }

internal fun statusDeltaTint(delta: Double, higherIsBetter: Boolean): StatusDeltaTint {
    if (abs(delta) < STATUS_DELTA_MUTED_ABS) return StatusDeltaTint.MUTED
    val isImprovement = if (higherIsBetter) delta > 0 else delta < 0
    return if (isImprovement) StatusDeltaTint.GREEN else StatusDeltaTint.ORANGE
}

@Composable
internal fun StatusDeltaView(delta: Double, higherIsBetter: Boolean, unit: String, fractionDigits: Int) {
    if (!NodeStatusDeltas.isVisible(delta)) return
    val isImprovement = if (higherIsBetter) delta > 0 else delta < 0
    val color = when (statusDeltaTint(delta, higherIsBetter)) {
        StatusDeltaTint.MUTED -> MaterialTheme.colorScheme.onSurfaceVariant
        StatusDeltaTint.GREEN -> MaterialTheme.colorScheme.primary
        StatusDeltaTint.ORANGE -> MaterialTheme.colorScheme.tertiary
    }
    val magnitude = when (fractionDigits) {
        0 -> abs(delta).roundToInt().toString()
        1 -> NodeStatusFormat.oneDecimal(abs(delta))
        else -> NodeStatusFormat.voltage((abs(delta) * 1000).roundToInt())
    }
    val spoken = stringResource(
        R.string.remotenodes_remote_nodes_history_a11y_delta_description,
        stringResource(
            if (isImprovement) {
                R.string.remotenodes_remote_nodes_history_a11y_improved
            } else {
                R.string.remotenodes_remote_nodes_history_a11y_degraded
            },
        ),
        stringResource(
            if (delta > 0) {
                R.string.remotenodes_remote_nodes_history_a11y_increased
            } else {
                R.string.remotenodes_remote_nodes_history_a11y_decreased
            },
        ),
        magnitude,
        unit,
    )
    Row(
        horizontalArrangement = Arrangement.spacedBy(STATUS_DELTA_ICON_GAP),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.semantics { contentDescription = spoken },
    ) {
        Icon(
            painter = painterResource(if (delta > 0) AppIcons.KeyboardArrowUp else AppIcons.KeyboardArrowDown),
            contentDescription = null,
            tint = color,
            modifier = Modifier
                .size(STATUS_DELTA_TREND_ICON_SIZE)
                .testTag(STATUS_DELTA_ARROW_TAG),
        )
        Text(
            text = "$magnitude$unit",
            style = MaterialTheme.typography.labelSmall,
            color = color,
        )
    }
}

private const val STATUS_DELTA_MUTED_ABS = 0.01

private val STATUS_DELTA_TREND_ICON_SIZE = 16.dp
private val STATUS_DELTA_ICON_GAP = 2.dp

internal const val STATUS_DELTA_ARROW_TAG = "statusDeltaArrow"
