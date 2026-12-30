@file:OptIn(ExperimentalMaterial3Api::class)

package one.meshcore.remotenode.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.battery.OCVPreset
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.chat.ui.TimestampFormatter
import one.meshcore.contact.UserLocation
import one.meshcore.core.resources.R
import one.meshcore.map.LocationService
import one.meshcore.map.MapStyleSelection
import one.meshcore.map.boundingRegion
import one.meshcore.map.ui.FramedStatusMap
import one.meshcore.map.ui.LocalMapColorSchemePreference
import one.meshcore.map.ui.LocalMapOffline
import one.meshcore.map.ui.MapDisplayChrome
import one.meshcore.map.ui.MapLibreHost
import one.meshcore.map.ui.rememberNetworkOnlyStyleGate
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.remotenode.ChannelGroup
import one.meshcore.remotenode.HistoryTimeRange
import one.meshcore.remotenode.LPPDataPoint
import one.meshcore.remotenode.LPPDisplay
import one.meshcore.remotenode.LPPSensorType
import one.meshcore.remotenode.LocalizedLengthSymbols
import one.meshcore.remotenode.LocationPathMapBuilder
import one.meshcore.remotenode.LocationReportFormat
import one.meshcore.remotenode.MeasurementSystem
import one.meshcore.remotenode.NodeLocationReport
import one.meshcore.remotenode.RadioMetricCharts
import one.meshcore.remotenode.RadioMetricSeries
import one.meshcore.remotenode.RadioPacketOverlay
import one.meshcore.remotenode.Recency
import one.meshcore.remotenode.RecencyUnit
import one.meshcore.remotenode.TelemetryLocale
import one.meshcore.remotenode.TelemetryOverview
import one.meshcore.remotenode.groupedByChannel
import one.meshcore.remotenode.hasMultipleChannels
import one.meshcore.remotenode.isMcuTemperatureAt
import one.meshcore.remotenode.localizedUnitSymbol
import one.meshcore.remotenode.locationReports
import one.meshcore.remotenode.neighborSnrCharts
import one.meshcore.remotenode.validCoordinate
import one.meshcore.remotenode.voltageOcvPercent
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubStatusRow
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons

private val SECTION_SPACING = 12.dp
private val CONTENT_PADDING = 16.dp

enum class NodeHistoryKind {
    STATUS,

    TELEMETRY,

    OVERVIEW,
}

@Composable
fun TelemetryOverviewScreen(
    snapshots: List<NodeStatusSnapshotDto>,
    nowEpochSeconds: Double,
    modifier: Modifier = Modifier,
    ocvArray: List<Int> = OCVPreset.LI_ION.ocvArray,
    neighborNameResolver: (ByteArray) -> String? = { null },
    mapColorSchemePreference: AppColorSchemePreference = LocalMapColorSchemePreference.current,
    mapStyle: MapStyleSelection = MapStyleSelection.STANDARD,
    isOffline: Boolean = LocalMapOffline.current,
    locationService: LocationService? = null,
    userLocation: UserLocation? = null,
    mapChrome: MapDisplayChrome? = null,
    kind: NodeHistoryKind = NodeHistoryKind.OVERVIEW,
    showNeighbors: Boolean = true,
    hasAnyHistory: Boolean = snapshots.isNotEmpty(),
    selectedRange: HistoryTimeRange? = null,
    onRangeChange: ((HistoryTimeRange) -> Unit)? = null,
) {
    var localRange by remember { mutableStateOf(HistoryTimeRange.DEFAULT) }
    val range = selectedRange ?: localRange
    val setRange: (HistoryTimeRange) -> Unit = { next ->
        if (selectedRange == null) localRange = next
        onRangeChange?.invoke(next)
    }
    var radioExpanded by remember { mutableStateOf(true) }
    var sensorsExpanded by remember(showNeighbors) { mutableStateOf(!showNeighbors) }
    var neighborsExpanded by remember { mutableStateOf(false) }
    val filtered = remember(snapshots, range, nowEpochSeconds) {
        range.filter(snapshots, nowEpochSeconds)
    }
    val telemetryLocale = LPPDisplay.currentTelemetryLocale()
    val lengthSymbols = LPPDisplay.currentLengthSymbols()
    val radioSeries = remember(filtered, ocvArray) { RadioMetricCharts.singleSeries(filtered, ocvArray) }
    val packetOverlays = remember(filtered) { RadioMetricCharts.packetOverlays(filtered) }
    val sensorGroups = remember(filtered, telemetryLocale) {
        ChannelGroup.groups(filtered, telemetryLocale)
    }
    val neighborCharts = remember(filtered, neighborNameResolver) {
        neighborSnrCharts(filtered, neighborNameResolver)
    }
    val hasRadio = remember(filtered) { TelemetryOverview.hasRadioData(filtered) }
    val hasSensors = remember(filtered) { TelemetryOverview.hasTelemetryData(filtered) }
    val hasNeighbors = remember(filtered) { TelemetryOverview.hasNeighborData(filtered) }

    if (!hasAnyHistory && snapshots.isEmpty()) {
        Column(
            modifier
                .fillMaxSize()
                .padding(CONTENT_PADDING),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                painter = painterResource(TELEMETRY_HISTORY_EMPTY_ICON),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(bottom = 12.dp)
                    .size(EMPTY_STATE_ICON_SIZE),
            )
            Text(
                text = emptyTitle(kind),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.remotenodes_remote_nodes_history_no_snapshots_message),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val scrubScroll = remember { ChartScrubScrollState() }
    CompositionLocalProvider(LocalChartScrubScrollState provides scrubScroll) {
        Column(
            modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState(), enabled = !scrubScroll.isScrubbing)
                .padding(vertical = CONTENT_PADDING),
            verticalArrangement = Arrangement.spacedBy(SECTION_SPACING),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = CONTENT_PADDING),
                verticalArrangement = Arrangement.spacedBy(SECTION_SPACING),
            ) {
                TimeRangeChips(range = range, onSelect = setRange)
            }

            when (kind) {
                NodeHistoryKind.STATUS -> {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = CONTENT_PADDING),
                        verticalArrangement = Arrangement.spacedBy(SECTION_SPACING),
                    ) {
                        RadioSectionContent(radioSeries, packetOverlays)
                    }
                    PreferenceHubFooter(
                        stringResource(R.string.remotenodes_remote_nodes_history_retention_notice),
                    )
                }
                NodeHistoryKind.TELEMETRY -> {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = CONTENT_PADDING),
                        verticalArrangement = Arrangement.spacedBy(SECTION_SPACING),
                    ) {
                        SensorsSectionContent(sensorGroups, ocvArray, telemetryLocale, lengthSymbols)
                    }
                    LocationHistorySection(
                        snapshots = filtered,
                        nowEpochSeconds = nowEpochSeconds,
                        colorSchemePreference = mapColorSchemePreference,
                        mapStyle = mapStyle,
                        isOffline = isOffline,
                        locationService = locationService,
                        userLocation = userLocation,
                        mapChrome = mapChrome,
                        showsFullPath = false,
                        modifier = Modifier.padding(top = PreferenceHubSectionGap),
                    )
                }
                NodeHistoryKind.OVERVIEW -> {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = CONTENT_PADDING),
                        verticalArrangement = Arrangement.spacedBy(SECTION_SPACING),
                    ) {
                        if (hasRadio) {
                            HistoryDisclosure(
                                title = stringResource(R.string.remotenodes_remote_nodes_history_radio_section),
                                expanded = radioExpanded,
                                onToggle = { radioExpanded = !radioExpanded },
                            )
                            if (radioExpanded) {
                                RadioSectionContent(radioSeries, packetOverlays)
                            }
                        }

                        if (hasSensors) {
                            HistoryDisclosure(
                                title = stringResource(R.string.remotenodes_remote_nodes_history_sensors_section),
                                expanded = sensorsExpanded,
                                onToggle = { sensorsExpanded = !sensorsExpanded },
                            )
                            if (sensorsExpanded) {
                                SensorsSectionContent(sensorGroups, ocvArray, telemetryLocale, lengthSymbols)
                            }
                        } else {
                            NotCapturedNote(
                                stringResource(R.string.remotenodes_remote_nodes_history_sensors_section),
                            )
                        }
                    }

                    LocationHistorySection(
                        snapshots = filtered,
                        nowEpochSeconds = nowEpochSeconds,
                        colorSchemePreference = mapColorSchemePreference,
                        mapStyle = mapStyle,
                        isOffline = isOffline,
                        locationService = locationService,
                        userLocation = userLocation,
                        mapChrome = mapChrome,
                        showsFullPath = true,
                        modifier = Modifier.padding(top = PreferenceHubSectionGap),
                    )

                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = CONTENT_PADDING),
                        verticalArrangement = Arrangement.spacedBy(SECTION_SPACING),
                    ) {
                        if (TelemetryOverview.showsNeighborCharts(showNeighbors, hasNeighbors)) {
                            HistoryDisclosure(
                                title = stringResource(R.string.remotenodes_remote_nodes_history_neighbors_section),
                                expanded = neighborsExpanded,
                                onToggle = { neighborsExpanded = !neighborsExpanded },
                            )
                            if (neighborsExpanded) {
                                neighborCharts.forEach { chart ->
                                    key(chart.prefix.toUppercaseHex()) {
                                        MetricChartView(
                                            title = chart.name,
                                            points = chart.points,
                                            unit = RadioMetricCharts.UNIT_DB,
                                            lineColor = TelemetrySeriesRole.PRIMARY.color(),
                                        )
                                    }
                                }
                            }
                        } else if (TelemetryOverview.showsNeighborsNotCaptured(showNeighbors, hasNeighbors)) {
                            NotCapturedNote(
                                stringResource(R.string.remotenodes_remote_nodes_history_neighbors_section),
                            )
                        }
                    }

                    PreferenceHubFooter(
                        stringResource(R.string.remotenodes_remote_nodes_history_retention_notice),
                    )
                }
            }
        }
    }
}

@Composable
internal fun TimeRangeChips(range: HistoryTimeRange, onSelect: (HistoryTimeRange) -> Unit) {
    one.meshcore.ui.ConnectedToggleGroup(
        items = HistoryTimeRange.entries,
        selected = range,
        onSelect = onSelect,
        modifier = Modifier.fillMaxWidth(),
        label = { timeRangeLabel(it) },
    )
}

@Composable
internal fun timeRangeLabel(range: HistoryTimeRange): String = when (range) {
    HistoryTimeRange.WEEK -> stringResource(R.string.remotenodes_remote_nodes_history_week)
    HistoryTimeRange.MONTH -> stringResource(R.string.remotenodes_remote_nodes_history_month)
    HistoryTimeRange.THREE_MONTHS -> stringResource(R.string.remotenodes_remote_nodes_history_three_months)
    HistoryTimeRange.ALL -> stringResource(R.string.remotenodes_remote_nodes_history_all)
}

@Composable
private fun emptyTitle(kind: NodeHistoryKind): String = when (kind) {
    NodeHistoryKind.TELEMETRY -> stringResource(R.string.remotenodes_remote_nodes_status_telemetry)
    NodeHistoryKind.STATUS -> stringResource(R.string.remotenodes_remote_nodes_history_title)
    NodeHistoryKind.OVERVIEW -> stringResource(R.string.remotenodes_remote_nodes_history_overview_title)
}

@Composable
private fun RadioSectionContent(series: List<RadioMetricSeries>, overlays: List<RadioPacketOverlay>) {
    val directLabel = stringResource(R.string.remotenodes_remote_nodes_history_direct)
    val floodLabel = stringResource(R.string.remotenodes_remote_nodes_history_flood)
    series.forEach { item ->
        key(item.key) {
            MetricChartView(
                title = radioSeriesTitle(item.key),
                points = item.points,
                unit = item.unit,
                yAxisDomain = item.yAxisDomain,
                lineColor = radioMetricSeriesTint(item.key),
            )
        }
    }
    if (overlays.isNotEmpty()) {
        HistorySectionCaption(
            stringResource(R.string.remotenodes_remote_nodes_history_packets),
        )
        overlays.forEach { overlay ->
            key(overlay.key) {
                MetricChartView(
                    title = radioSeriesTitle(overlay.key),
                    points = overlay.direct,
                    unit = RadioMetricCharts.UNIT_COUNT,
                    secondaryPoints = overlay.flood,
                    primaryLabel = directLabel,
                    secondaryLabel = floodLabel,
                    lineColor = TELEMETRY_PACKET_DIRECT_ROLE.color(),
                    secondaryLineColor = TELEMETRY_PACKET_FLOOD_ROLE.color(),
                    yAxisDomain = overlay.yAxisDomain,
                )
            }
        }
    }
}

@Composable
private fun SensorsSectionContent(
    groups: List<ChannelGroup>,
    ocvArray: List<Int>,
    locale: TelemetryLocale,
    symbols: LocalizedLengthSymbols,
) {
    if (groups.isEmpty()) {
        Text(
            text = stringResource(R.string.remotenodes_remote_nodes_status_no_telemetry_data),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    groups.forEach { channel ->
        key(channel.channel) {
            val charts: @Composable () -> Unit = {
                channel.charts.forEach { chart ->
                    key(chart.key) {
                        MetricChartView(
                            title = if (chart.isMcuTemperature) {
                                stringResource(R.string.remotenodes_remote_nodes_status_sensor_mcu_temperature)
                            } else {
                                chart.sensorType?.let { stringResource(LPPDisplay.sensorTypeResource(it)) }
                                    ?: chart.title
                            },
                            points = chart.points,
                            unit = chart.sensorType?.localizedUnitSymbol(locale, symbols).orEmpty(),
                            yAxisDomain = RadioMetricCharts.sensorYAxisDomain(
                                chart.sensorType,
                                chart.points,
                                ocvArray,
                            ),
                            lineColor = chart.sensorType?.chartTint() ?: TelemetrySeriesRole.PRIMARY_CONTAINER.color(),
                        )
                    }
                }
            }
            if (groups.size > 1) {
                HistorySectionCaption(
                    stringResource(R.string.remotenodes_remote_nodes_status_telemetry) +
                        ", ${channel.channel}",
                )
            }
            charts()
        }
    }
}

@Composable
private fun HistoryDisclosure(title: String, expanded: Boolean, onToggle: () -> Unit) {
    val description = stringResource(
        if (expanded) {
            R.string.android_chats_message_action_expanded
        } else {
            R.string.android_chats_message_action_collapsed
        },
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = DISCLOSURE_MIN_TOUCH_TARGET_DP.dp)
            .semantics(mergeDescendants = true) { stateDescription = description }
            .clickable(role = Role.Button) { onToggle() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Icon(
            painter = painterResource(if (expanded) AppIcons.KeyboardArrowUp else AppIcons.ExpandMore),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun HistorySectionCaption(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun NotCapturedNote(sectionName: String) {
    val template = stringResource(R.string.remotenodes_remote_nodes_history_section_not_captured)
    Text(
        text = formatTemplate(template, listOf(sectionName)),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun radioSeriesTitle(key: String): String = when (key) {
    RadioMetricCharts.KEY_BATTERY -> stringResource(R.string.remotenodes_remote_nodes_history_battery)
    RadioMetricCharts.KEY_SNR -> stringResource(R.string.remotenodes_remote_nodes_history_snr)
    RadioMetricCharts.KEY_RSSI -> stringResource(R.string.remotenodes_remote_nodes_history_rssi)
    RadioMetricCharts.KEY_NOISE_FLOOR -> stringResource(R.string.remotenodes_remote_nodes_history_noise_floor)
    RadioMetricCharts.KEY_PACKETS_SENT -> stringResource(R.string.remotenodes_remote_nodes_history_packets_sent)
    RadioMetricCharts.KEY_PACKETS_RECEIVED ->
        stringResource(R.string.remotenodes_remote_nodes_history_packets_received)
    RadioMetricCharts.KEY_DUPLICATES -> stringResource(R.string.remotenodes_remote_nodes_history_duplicates)
    RadioMetricCharts.KEY_RECEIVE_ERRORS -> stringResource(R.string.remotenodes_remote_nodes_history_receive_errors)
    RadioMetricCharts.KEY_POSTS_RECEIVED ->
        stringResource(R.string.remotenodes_remote_nodes_room_status_posts_received)
    RadioMetricCharts.KEY_POSTS_PUSHED ->
        stringResource(R.string.remotenodes_remote_nodes_room_status_posts_pushed)
    else -> key
}

private const val DISCLOSURE_MIN_TOUCH_TARGET_DP = 48

internal val TELEMETRY_HISTORY_EMPTY_ICON get() = AppIcons.ShowChart

@Composable
fun telemetrySectionErrorMessage(error: NodeSectionError): String = when (error) {
    NodeSectionError.Timeout ->
        stringResource(R.string.remotenodes_remote_nodes_status_telemetry_timed_out)
    NodeSectionError.Failed ->
        stringResource(R.string.remotenodes_remote_nodes_status_request_timed_out)
    is NodeSectionError.Message -> error.text
}

@Composable
fun LiveTelemetryReadout(
    isLoading: Boolean,
    loaded: Boolean,
    sectionError: NodeSectionError?,
    points: List<LPPDataPoint>,
    ocvValues: List<Int>,
) {
    when {
        isLoading && !loaded -> {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = TELEMETRY_SPINNER_VERTICAL_PADDING),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(TELEMETRY_SPINNER_SIZE))
            }
        }
        sectionError != null && !loaded -> PreferenceHubStatusRow(
            text = telemetrySectionErrorMessage(sectionError),
            color = MaterialTheme.colorScheme.error,
        )
        loaded && points.isEmpty() -> PreferenceHubStatusRow(
            stringResource(R.string.remotenodes_remote_nodes_status_no_sensor_data),
        )
        loaded -> TelemetrySensorRows(points = points, ocvValues = ocvValues)
        else -> PreferenceHubStatusRow(
            stringResource(R.string.remotenodes_remote_nodes_status_no_telemetry_data),
        )
    }
}

@Composable
internal fun TelemetrySensorRows(points: List<LPPDataPoint>, ocvValues: List<Int>) {
    if (points.hasMultipleChannels()) {
        points.groupedByChannel().forEach { (channel, channelPoints) ->
            TelemetryChannelHeading(channel)
            channelPoints.forEachIndexed { index, point ->
                TelemetrySensorRow(point, ocvValues, isMcuTemperatureAt(index, channelPoints))
            }
        }
    } else {
        points.forEachIndexed { index, point ->
            TelemetrySensorRow(point, ocvValues, isMcuTemperatureAt(index, points))
        }
    }
}

@Composable
private fun TelemetryChannelHeading(channel: Int) {
    Text(
        text = stringResource(
            R.string.remotenodes_remote_nodes_status_channel,
            channel,
        ),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = PreferenceHubCardPadding,
                end = PreferenceHubCardPadding,
                top = TELEMETRY_CHANNEL_HEADING_SPACING,
            ),
    )
}

@Composable
private fun TelemetrySensorRow(point: LPPDataPoint, ocvValues: List<Int>, isMcuTemperature: Boolean) {
    val voltagePercent = voltageOcvPercent(point, ocvValues)
    ListItem(
        trailingContent = {
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(TELEMETRY_VOLTAGE_CAPTION_GAP),
            ) {
                Text(
                    text = LPPDisplay.formattedValue(
                        point,
                        LPPDisplay.currentTelemetryLocale(),
                        LPPDisplay.currentLengthSymbols(),
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (voltagePercent != null) {
                    Text(
                        text = "$voltagePercent$PERCENT_UNIT",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = if (isMcuTemperature) {
                stringResource(R.string.remotenodes_remote_nodes_status_sensor_mcu_temperature)
            } else {
                LPPDisplay.typeLabel(point)
            },
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

private const val PERCENT_UNIT = "%"
private val TELEMETRY_VOLTAGE_CAPTION_GAP = 2.dp
private val TELEMETRY_SPINNER_SIZE = 28.dp
private val TELEMETRY_SPINNER_VERTICAL_PADDING = 16.dp
private val TELEMETRY_CHANNEL_HEADING_SPACING = 6.dp

internal val TELEMETRY_PACKET_DIRECT_ROLE = TelemetrySeriesRole.PRIMARY

internal val TELEMETRY_PACKET_FLOOD_ROLE = TelemetrySeriesRole.TERTIARY

internal fun radioMetricSeriesRole(key: String): TelemetrySeriesRole = when (key) {
    RadioMetricCharts.KEY_BATTERY -> TelemetrySeriesRole.TERTIARY
    RadioMetricCharts.KEY_SNR -> TelemetrySeriesRole.PRIMARY
    RadioMetricCharts.KEY_RSSI -> TelemetrySeriesRole.SECONDARY
    RadioMetricCharts.KEY_NOISE_FLOOR -> TelemetrySeriesRole.PRIMARY_CONTAINER
    RadioMetricCharts.KEY_RECEIVE_ERRORS -> TelemetrySeriesRole.ERROR
    RadioMetricCharts.KEY_POSTS_RECEIVED -> TelemetrySeriesRole.SECONDARY
    RadioMetricCharts.KEY_POSTS_PUSHED -> TelemetrySeriesRole.PRIMARY_CONTAINER
    else -> TelemetrySeriesRole.PRIMARY
}

internal fun LPPSensorType.chartRole(): TelemetrySeriesRole = when (this) {
    LPPSensorType.VOLTAGE, LPPSensorType.ENERGY -> TelemetrySeriesRole.TERTIARY
    LPPSensorType.TEMPERATURE -> TelemetrySeriesRole.ERROR
    LPPSensorType.HUMIDITY -> TelemetrySeriesRole.TERTIARY
    LPPSensorType.BAROMETER -> TelemetrySeriesRole.SECONDARY
    LPPSensorType.ILLUMINANCE -> TelemetrySeriesRole.TERTIARY
    LPPSensorType.CURRENT -> TelemetrySeriesRole.TERTIARY
    LPPSensorType.POWER -> TelemetrySeriesRole.SECONDARY
    LPPSensorType.FREQUENCY -> TelemetrySeriesRole.PRIMARY
    LPPSensorType.ALTITUDE, LPPSensorType.DISTANCE -> TelemetrySeriesRole.PRIMARY
    LPPSensorType.DIRECTION -> TelemetrySeriesRole.PRIMARY_CONTAINER
    else -> TelemetrySeriesRole.PRIMARY_CONTAINER
}

@Composable
internal fun TelemetrySeriesRole.color(): Color {
    val scheme = MaterialTheme.colorScheme
    return when (this) {
        TelemetrySeriesRole.PRIMARY -> scheme.primary
        TelemetrySeriesRole.SECONDARY -> scheme.secondary
        TelemetrySeriesRole.TERTIARY -> scheme.tertiary
        TelemetrySeriesRole.ERROR -> scheme.error
        TelemetrySeriesRole.PRIMARY_CONTAINER -> scheme.primaryContainer
    }
}

@Composable
internal fun radioMetricSeriesTint(key: String): Color = radioMetricSeriesRole(key).color()

@Composable
internal fun LPPSensorType.chartTint(): Color = chartRole().color()

internal enum class TelemetrySeriesRole {
    PRIMARY,
    SECONDARY,
    TERTIARY,
    ERROR,
    PRIMARY_CONTAINER,
}

private val PREVIEW_HEIGHT = 200.dp
private val TICK_SIZE = 9.dp
private val LOCATION_REPORT_DETAIL_GAP = 2.dp

@Composable
fun LocationHistorySection(
    snapshots: List<NodeStatusSnapshotDto>,
    nowEpochSeconds: Double,
    colorSchemePreference: AppColorSchemePreference,
    modifier: Modifier = Modifier,
    isOffline: Boolean = LocalMapOffline.current,
    locationService: LocationService? = null,
    userLocation: UserLocation? = null,
    mapStyle: MapStyleSelection = MapStyleSelection.STANDARD,
    mapChrome: MapDisplayChrome? = null,
    showsFullPath: Boolean = true,
) {
    val reports = remember(snapshots) { locationReports(snapshots) }
    var sheetRequest by remember { mutableStateOf<LocationMapRequest?>(null) }
    val sectionLabel = stringResource(R.string.remotenodes_remote_nodes_history_location_section)

    if (reports.isEmpty()) {
        PreferenceHubCard(
            title = sectionLabel,
            modifier = modifier,
        ) {
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = formatTemplate(
                        stringResource(R.string.remotenodes_remote_nodes_history_section_not_captured),
                        listOf(sectionLabel),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    } else {
        PreferenceHubSegmentedGroup(
            title = sectionLabel,
            modifier = modifier,
        ) {
            row(key = "preview") {
                LocationMapPreview(
                    snapshots = snapshots,
                    colorSchemePreference = colorSchemePreference,
                    mapStyle = mapStyle,
                    isOffline = isOffline,
                    showsFullPath = showsFullPath,
                    onExpand = { sheetRequest = LocationMapRequest(null) },
                )
            }
            reports.forEachIndexed { index, snapshot ->
                row(key = snapshot.id) {
                    LocationReportRow(
                        snapshot = snapshot,
                        isLatest = index == 0,
                        nowEpochSeconds = nowEpochSeconds,
                        onClick = { sheetRequest = LocationMapRequest(snapshot.id) },
                    )
                }
            }
        }
    }

    sheetRequest?.let { request ->
        NodeLocationMapSheet(
            snapshots = snapshots,
            nowEpochSeconds = nowEpochSeconds,
            colorSchemePreference = colorSchemePreference,
            mapStyle = mapStyle,
            mapChrome = mapChrome,
            initialSnapshotId = request.initialSnapshotId,
            isOffline = isOffline,
            locationService = locationService,
            userLocation = userLocation,
            onDismiss = { sheetRequest = null },
        )
    }
}

private data class LocationMapRequest(val initialSnapshotId: Uuid?)

@Composable
private fun LocationMapPreview(
    snapshots: List<NodeStatusSnapshotDto>,
    colorSchemePreference: AppColorSchemePreference,
    mapStyle: MapStyleSelection,
    isOffline: Boolean,
    showsFullPath: Boolean,
    onExpand: () -> Unit,
) {
    val path = remember(snapshots, showsFullPath) {
        LocationPathMapBuilder.preview(snapshots, showsFullPath)
    }
    val region = remember(path) { path.points.map { it.coordinate }.boundingRegion() }
    val expandLabel = stringResource(R.string.remotenodes_remote_nodes_status_accessibility_view_location_on_map)
    Box(
        Modifier
            .fillMaxWidth()
            .height(PREVIEW_HEIGHT)
            .clip(MaterialTheme.shapes.medium),
    ) {
        MapLibreHost(
            points = path.points,
            lines = path.lines,
            style = mapStyle,
            initialCamera = region,
            cameraTarget = region,
            colorSchemePreference = colorSchemePreference,
            isOffline = isOffline,
            interactive = false,
            modifier = Modifier.fillMaxSize(),
        )
        SmallFloatingActionButton(
            onClick = onExpand,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp)
                .semantics { contentDescription = expandLabel },
        ) {
            Icon(painter = painterResource(AppIcons.Map), contentDescription = null)
        }
    }
}

@Composable
internal fun LocationReportRow(
    snapshot: NodeStatusSnapshotDto,
    isLatest: Boolean,
    nowEpochSeconds: Double,
    onClick: () -> Unit,
) {
    val emphasis = if (isLatest) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
    val tickColor = if (isLatest) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val system = LPPDisplay.currentMeasurementSystem()
    val symbols = LPPDisplay.currentLengthSymbols()
    ListItem(
        leadingContent = {
            Box(
                Modifier
                    .size(TICK_SIZE)
                    .background(tickColor, CircleShape),
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(LOCATION_REPORT_DETAIL_GAP)) {
            Text(
                text = recencyText(snapshot.timestamp, nowEpochSeconds),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isLatest) FontWeight.SemiBold else FontWeight.Normal,
                color = emphasis,
            )
            Text(
                text = reportDetailLine(snapshot, system, symbols, formatter = LocalTimestampFormatter.current),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NodeLocationMapSheet(
    snapshots: List<NodeStatusSnapshotDto>,
    nowEpochSeconds: Double,
    colorSchemePreference: AppColorSchemePreference,
    initialSnapshotId: Uuid?,
    isOffline: Boolean,
    locationService: LocationService?,
    userLocation: UserLocation?,
    onDismiss: () -> Unit,
    mapStyle: MapStyleSelection = MapStyleSelection.STANDARD,
    mapChrome: MapDisplayChrome? = null,
) {
    val path = remember(snapshots) { LocationPathMapBuilder.build(snapshots, decimatePins = false) }
    val region = remember(path) { path.points.map { it.coordinate }.boundingRegion() }
    var selected by remember(initialSnapshotId, path) {
        mutableStateOf(path.reports.values.firstOrNull { it.snapshotId == initialSnapshotId })
    }
    val chrome = mapChrome
    val (styleDisabled, styleDisabledReason) = rememberNetworkOnlyStyleGate(isNetworkAvailable = !isOffline)
    ShellCoverDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.remotenodes_remote_nodes_status_location_map_title),
    ) { innerPadding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            FramedStatusMap(
                points = path.points,
                lines = path.lines,
                region = region,
                cameraResetKey = path,
                colorSchemePreference = colorSchemePreference,
                isOffline = isOffline,
                locationService = locationService,
                userLocation = userLocation,
                chrome = chrome,
                fallbackStyle = mapStyle,
                styleDisabled = styleDisabled,
                styleDisabledReason = styleDisabledReason,
                onPointClick = { id -> selected = path.reports[id] },
            )
            selected?.let { report ->
                LocationReportCallout(
                    report = report,
                    nowEpochSeconds = nowEpochSeconds,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp),
                )
            }
        }
    }
}

@Composable
private fun LocationReportCallout(report: NodeLocationReport, nowEpochSeconds: Double, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.small,
        tonalElevation = 3.dp,
        modifier = modifier,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = recencyText(report.timestampSeconds, nowEpochSeconds),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = calloutDetailLine(
                    report,
                    LPPDisplay.currentMeasurementSystem(),
                    LPPDisplay.currentLengthSymbols(),
                    formatter = LocalTimestampFormatter.current,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

internal fun reportDetailLine(
    snapshot: NodeStatusSnapshotDto,
    system: MeasurementSystem = MeasurementSystem.METRIC,
    symbols: LocalizedLengthSymbols = LocalizedLengthSymbols.LATIN,
    formatter: TimestampFormatter,
): String = buildString {
    append(LocationReportFormat.absoluteTime(snapshot.timestamp, formatter))
    snapshot.validCoordinate()?.let { coordinate ->
        append(LocationReportFormat.SEPARATOR)
        append(LocationReportFormat.coordinates(coordinate.latitude, coordinate.longitude))
    }
    snapshot.altitude?.let {
        append(LocationReportFormat.SEPARATOR)
        append(LocationReportFormat.altitude(it, system, symbols))
    }
}

internal fun calloutDetailLine(
    report: NodeLocationReport,
    system: MeasurementSystem = MeasurementSystem.METRIC,
    symbols: LocalizedLengthSymbols = LocalizedLengthSymbols.LATIN,
    formatter: TimestampFormatter,
): String = buildString {
    append(LocationReportFormat.absoluteTime(report.timestampSeconds, formatter))
    report.altitude?.let {
        append(LocationReportFormat.SEPARATOR)
        append(LocationReportFormat.altitude(it, system, symbols))
    }
}

@Composable
private fun recencyText(timestampSeconds: Double, nowEpochSeconds: Double): String =
    recencyLabel(LocationReportFormat.relativeRecency(nowEpochSeconds - timestampSeconds))

@Composable
private fun recencyLabel(recency: Recency): String {
    val resource = when (recency.unit) {
        RecencyUnit.SECONDS -> R.string.remotenodes_remote_nodes_status_seconds_ago
        RecencyUnit.MINUTES -> R.string.remotenodes_remote_nodes_status_minutes_ago
        RecencyUnit.HOURS -> R.string.remotenodes_remote_nodes_status_hours_ago
        RecencyUnit.DAYS -> R.string.android_remotenodes_remote_nodes_history_days_ago
    }
    return stringResource(resource, recency.value)
}
