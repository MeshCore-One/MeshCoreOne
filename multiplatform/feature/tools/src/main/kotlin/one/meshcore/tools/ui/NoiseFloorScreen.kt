package one.meshcore.tools.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.remotenode.ui.metricChartPlotX
import one.meshcore.remotenode.ui.metricChartPlotY
import one.meshcore.tools.NOISE_CHART_Y_MAX_DBM
import one.meshcore.tools.NOISE_CHART_Y_MIN_DBM
import one.meshcore.tools.NoiseFloorPaneKind
import one.meshcore.tools.NoiseFloorQuality
import one.meshcore.tools.NoiseFloorReading
import one.meshcore.tools.NoiseFloorTrend
import one.meshcore.tools.NoiseFloorViewModel
import one.meshcore.tools.currentReadingAccessibilityLabel
import one.meshcore.tools.noiseFloorChartSummary
import one.meshcore.tools.noiseFloorPaneKind
import one.meshcore.tools.noiseFloorStatistics
import one.meshcore.tools.noiseFloorTrend
import one.meshcore.ui.CHART_GRID_ALPHA
import one.meshcore.ui.ChartAxisFrame
import one.meshcore.ui.ChartAxisTick
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubStatusRow
import one.meshcore.ui.PreferenceHubTopPadding
import one.meshcore.ui.drawChartGrid
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.tint
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Composable
fun NoiseFloorScreen(
    fetchReading: (suspend () -> NoiseFloorReading?)?,
    sessionOwner: Any?,
    radioId: Uuid?,
    modifier: Modifier = Modifier,
    workspace: NoiseFloorViewModel? = null,
) {
    val scope = rememberCoroutineScope()
    val currentFetch by rememberUpdatedState(fetchReading)
    val currentOwner by rememberUpdatedState(sessionOwner)
    val currentRadio by rememberUpdatedState(radioId)
    val model = workspace ?: remember {
        NoiseFloorViewModel(
            parentScope = scope,
            dependencies = NoiseFloorViewModel.Dependencies(
                fetchReading = { currentFetch },
                sessionOwner = { currentOwner },
                radioId = { currentRadio },
            ),
        )
    }
    val unableToReadLabel = stringResource(R.string.tools_noise_floor_error_unable_to_read)
    val disconnectedLabel = stringResource(R.string.tools_noise_floor_error_disconnected)
    val messages = remember(disconnectedLabel, unableToReadLabel) {
        NoiseFloorViewModel.Messages(disconnectedLabel, unableToReadLabel)
    }
    LaunchedEffect(model, messages) { model.updateMessages(messages) }
    DisposableEffect(model, workspace) {
        onDispose { if (workspace == null) model.close() }
    }
    LifecycleResumeEffect(model, fetchReading, sessionOwner to radioId) {
        val mount = model.shown(messages)
        onPauseOrDispose { model.hidden(mount) }
    }
    val state by model.state.collectAsStateWithLifecycle()
    val readings = state.readings
    val errorMessage = state.errorMessage
    val current = readings.lastOrNull()

    when (
        noiseFloorPaneKind(
            hasFetcher = fetchReading != null,
            hasReading = current != null,
            errorMessage = errorMessage,
        )
    ) {
        NoiseFloorPaneKind.DISCONNECTED -> {
            NoiseFloorEmptyPane(
                icon = AppIcons.CellTowerOff,
                title = stringResource(R.string.tools_rx_log_not_connected),
                description = stringResource(R.string.tools_noise_floor_not_connected_description),
                modifier = modifier,
            )
        }
        NoiseFloorPaneKind.COLLECTING -> {
            NoiseFloorEmptyPane(
                icon = AppIcons.CellTower,
                title = stringResource(R.string.tools_noise_floor_collecting_data),
                description = stringResource(R.string.tools_noise_floor_collecting_data_description),
                modifier = modifier,
            )
        }
        NoiseFloorPaneKind.ERROR -> {
            NoiseFloorEmptyPane(
                icon = AppIcons.CellTower,
                title = stringResource(R.string.tools_noise_floor_error_unable_to_read),
                description = errorMessage ?: stringResource(R.string.tools_noise_floor_error_unable_to_read),
                modifier = modifier,
            )
        }
        NoiseFloorPaneKind.CONTENT -> NoiseFloorContent(
            readings = readings,
            chartStartEpochMs = requireNotNull(state.chartStartEpochMs),
            reading = requireNotNull(current),
            errorMessage = errorMessage,
            modifier = modifier,
        )
    }
}

@Composable
internal fun NoiseFloorContent(
    readings: List<NoiseFloorReading>,
    chartStartEpochMs: Long,
    reading: NoiseFloorReading,
    errorMessage: String?,
    modifier: Modifier,
) {
    val stats = noiseFloorStatistics(readings)
    val quality = NoiseFloorQuality.from(reading.noiseFloor)
    val trend = noiseFloorTrend(readings)
    val dbm = stringResource(R.string.tools_noise_floor_d_bm)
    val db = stringResource(R.string.tools_noise_floor_d_b)
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(top = PreferenceHubTopPadding, bottom = PreferenceHubSectionGap),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        errorMessage?.let { message ->
            PreferenceHubCard {
                ListItem(
                    leadingContent = {
                        Icon(
                            painter = painterResource(AppIcons.Warning),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
        if (readings.size >= 2) {
            Box(Modifier.fillMaxWidth().padding(horizontal = PreferenceHubHorizontalPadding)) {
                NoiseFloorChartCanvas(readings, chartStartEpochMs, chartAccessibilityLabel(readings))
            }
        }
        val qualityText = qualityLabel(quality)
        val readingLabel = currentReadingAccessibilityLabel(
            noiseFloor = reading.noiseFloor,
            dbm = dbm,
            qualityLabel = qualityText,
            noReading = stringResource(R.string.tools_noise_floor_no_reading),
        )
        Column(
            modifier = Modifier
                .padding(horizontal = PreferenceHubHorizontalPadding)
                .clearAndSetSemantics {
                    contentDescription = readingLabel
                    liveRegion = LiveRegionMode.Polite
                },
        ) {
            Text(
                text = noiseFloorCurrentValueText(reading.noiseFloor),
                style = MaterialTheme.typography.displaySmall,
            )
            Text(
                text = dbm,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (noiseFloorQualityShowsBadge(quality)) {
                val tint = noiseFloorBadgeColor(quality)
                Text(
                    text = qualityText,
                    style = MaterialTheme.typography.labelLarge,
                    color = tint,
                )
            }
        }
        PreferenceHubSegmentedGroup(
            title = stringResource(R.string.tools_noise_floor_statistics),
        ) {
            stats?.let { s ->
                row(key = "min") {
                    ListItem(
                        trailingContent = {
                            Text(
                                text = "${s.min} $dbm",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.tools_noise_floor_minimum),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                row(key = "avg") {
                    ListItem(
                        trailingContent = {
                            Text(
                                text = "${formatOneDecimalSigned(s.average)} $dbm",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.tools_noise_floor_average),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                row(key = "max") {
                    ListItem(
                        trailingContent = {
                            Text(
                                text = "${s.max} $dbm",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.tools_noise_floor_maximum),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            row(key = "last_rssi") {
                ListItem(
                    trailingContent = {
                        Text(
                            text = "${reading.lastRssi} $dbm",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.tools_noise_floor_last_rssi),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            row(key = "last_snr") {
                ListItem(
                    trailingContent = {
                        Text(
                            text = "${formatOneDecimalSigned(reading.lastSnr)} $db",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.tools_noise_floor_last_snr),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            row(key = "trend") {
                PreferenceHubStatusRow(trendLabel(trend))
            }
        }
    }
}

@Composable
internal fun NoiseFloorEmptyPane(
    @DrawableRes icon: Int,
    title: String,
    description: String,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = PreferenceHubHorizontalPadding, vertical = PreferenceHubSectionGap),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
            )
            Text(text = title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun qualityLabel(quality: NoiseFloorQuality): String = when (quality) {
    NoiseFloorQuality.EXCELLENT -> stringResource(R.string.tools_noise_floor_quality_excellent)
    NoiseFloorQuality.GOOD -> stringResource(R.string.tools_noise_floor_quality_good)
    NoiseFloorQuality.FAIR -> stringResource(R.string.tools_noise_floor_quality_fair)
    NoiseFloorQuality.POOR -> stringResource(R.string.tools_noise_floor_quality_poor)
    NoiseFloorQuality.UNKNOWN -> stringResource(R.string.tools_noise_floor_quality_unknown)
}

@Composable
internal fun chartAccessibilityLabel(readings: List<NoiseFloorReading>): String {
    val summary = noiseFloorChartSummary(readings)
        ?: return stringResource(R.string.tools_noise_floor_chart_accessibility_empty)
    return stringResource(
        R.string.tools_noise_floor_chart_accessibility,
        summary.count,
        summary.min,
        summary.max,
        summary.average,
        trendLabel(summary.trend),
    )
}

@Composable
private fun trendLabel(trend: NoiseFloorTrend): String = when (trend) {
    NoiseFloorTrend.STABLE -> stringResource(R.string.tools_noise_floor_trend_stable)
    NoiseFloorTrend.INCREASING -> stringResource(R.string.tools_noise_floor_trend_increasing)
    NoiseFloorTrend.DECREASING -> stringResource(R.string.tools_noise_floor_trend_decreasing)
}

internal fun noiseFloorCurrentValueText(noiseFloor: Int): String = noiseFloor.toString()

@Composable
private fun noiseFloorBadgeColor(quality: NoiseFloorQuality): Color = noiseFloorQualityBadgeTint(quality).tint()

@Composable
internal fun NoiseFloorChartCanvas(readings: List<NoiseFloorReading>, startEpochMs: Long, label: String) {
    val points = remember(readings, startEpochMs) { noiseFloorChartSeries(readings, startEpochMs) }
    val domain = noiseFloorChartMinuteDomain(readings, startEpochMs)
    val xAxis = remember(domain) { noiseFloorChartTimeAxis(domain) }
    val seriesColor = MaterialTheme.colorScheme.primary
    val axisColor = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = CHART_GRID_ALPHA)
    val labelStyle = MaterialTheme.typography.labelSmall
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val minuteUnit = stringResource(R.string.remotenodes_remote_nodes_settings_min)

    val ticks = remember(xAxis) { xAxis.tickValues() }
    val tickLabels = remember(ticks) { ticks.map { it.roundToLong().toString() } }
    val widestLabel = remember(tickLabels, labelStyle, textMeasurer) {
        tickLabels.maxOfOrNull { textMeasurer.measure(it, labelStyle).size.width } ?: 0
    }
    var plotWidth by remember { mutableIntStateOf(0) }
    val requiredWidth = widestLabel + with(density) { LABEL_GAP.dp.toPx() }
    val stride = noiseFloorChartLabelStride(xAxis, ticks, requiredWidth, plotWidth)

    val xTicks = remember(ticks, xAxis, stride) {
        ticks.mapIndexedNotNull { index, tick ->
            if (index % stride == 0) {
                ChartAxisTick(
                    fraction = xAxis.computeOffset(tick),
                    label = tickLabels[index],
                )
            } else {
                null
            }
        }
    }
    val xGridFractions = remember(ticks, xAxis) { ticks.map { xAxis.computeOffset(it) } }
    val yTicks = remember { generateYValues(NOISE_CHART_Y_MAX_DBM, NOISE_CHART_Y_MIN_DBM, DBM_TICK_INCREMENT) }
    val yLabels = remember(yTicks) { yTicks.map { it.roundToInt().toString() } }
    val yGridFractions = remember(yTicks) {
        val span = (NOISE_CHART_Y_MAX_DBM - NOISE_CHART_Y_MIN_DBM).takeIf { it > 0.0 } ?: 1.0
        yTicks.map { ((it - NOISE_CHART_Y_MIN_DBM) / span).toFloat() }
    }
    val linePath = remember { Path() }
    val areaPath = remember { Path() }
    val lineStrokePx = with(density) { SERIES_WIDTH.dp.toPx() }
    val pointRadiusPx = with(density) { (POINT_DIAMETER.dp / 2f).toPx() }
    val lineStrokeStyle = remember(lineStrokePx) { Stroke(width = lineStrokePx) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(end = with(density) { widestLabel.toDp() } / LABEL_EDGE_DIVISOR)
            .clearAndSetSemantics { contentDescription = label },
    ) {
        ChartAxisFrame(
            yLabelsTopToBottom = yLabels,
            xTicks = xTicks,
            plotHeight = CHART_HEIGHT.dp,
            axisColor = axisColor,
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { plotWidth = it.width },
            ) {
                drawChartGrid(
                    xFractions = xGridFractions,
                    yFractions = yGridFractions,
                    color = gridColor,
                )
                if (points.isEmpty() || size.width <= 0f || size.height <= 0f) return@Canvas
                clipRect {
                    drawNoiseFloorSeries(
                        points = points,
                        domain = domain,
                        seriesColor = seriesColor,
                        linePath = linePath,
                        areaPath = areaPath,
                        lineStrokeStyle = lineStrokeStyle,
                        pointRadiusPx = pointRadiusPx,
                    )
                }
            }
        }
        Text(
            text = minuteUnit,
            color = axisColor,
            style = labelStyle,
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .padding(top = TITLE_TOP_GAP.dp),
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawNoiseFloorSeries(
    points: List<NoiseFloorChartPoint>,
    domain: ClosedFloatingPointRange<Double>,
    seriesColor: androidx.compose.ui.graphics.Color,
    linePath: Path,
    areaPath: Path,
    lineStrokeStyle: Stroke,
    pointRadiusPx: Float,
) {
    linePath.reset()
    areaPath.reset()
    var firstX = 0f
    var lastX = 0f
    points.forEachIndexed { index, point ->
        val x = metricChartPlotX(point.x, domain.start, domain.endInclusive, size.width)
        val y = metricChartPlotY(point.y, NOISE_CHART_Y_MIN_DBM, NOISE_CHART_Y_MAX_DBM, size.height)
        if (index == 0) {
            firstX = x
            linePath.moveTo(x, y)
            areaPath.moveTo(x, size.height)
            areaPath.lineTo(x, y)
        } else {
            linePath.lineTo(x, y)
            areaPath.lineTo(x, y)
        }
        lastX = x
    }
    if (points.size >= 2) {
        areaPath.lineTo(lastX, size.height)
        areaPath.lineTo(firstX, size.height)
        areaPath.close()
        drawPath(areaPath, color = seriesColor.copy(alpha = AREA_ALPHA))
        drawPath(linePath, color = seriesColor, style = lineStrokeStyle)
    }
    points.forEach { point ->
        val x = metricChartPlotX(point.x, domain.start, domain.endInclusive, size.width)
        val y = metricChartPlotY(point.y, NOISE_CHART_Y_MIN_DBM, NOISE_CHART_Y_MAX_DBM, size.height)
        drawCircle(color = seriesColor, radius = pointRadiusPx, center = Offset(x, y))
    }
}

private fun generateYValues(max: Double, min: Double, step: Double): List<Double> {
    if (step <= 0.0 || max < min) return emptyList()
    val values = mutableListOf<Double>()
    var current = max
    while (current >= min - TICK_EPSILON) {
        values.add(current)
        current -= step
    }
    return values
}

private const val CHART_HEIGHT = 180
private const val LABEL_GAP = 4
private const val TITLE_TOP_GAP = 4
private const val LABEL_EDGE_DIVISOR = 2f
private const val DBM_TICK_INCREMENT = 10.0
private const val TICK_EPSILON = 1e-6
private const val SERIES_WIDTH = 1.5f
private const val POINT_DIAMETER = 5
private const val AREA_ALPHA = 0.1f
