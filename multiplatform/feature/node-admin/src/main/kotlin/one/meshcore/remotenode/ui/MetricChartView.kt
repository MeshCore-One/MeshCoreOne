package one.meshcore.remotenode.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.PaintingStyle
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.nativePaint
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import one.meshcore.chart.linearAxisTicks
import one.meshcore.chart.niceAxisStep
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.chat.ui.TimestampFormatter
import one.meshcore.chat.ui.chatMonthDayLabel
import one.meshcore.core.resources.R
import one.meshcore.remotenode.LocationReportFormat
import one.meshcore.remotenode.TelemetryChartPoint
import one.meshcore.ui.rememberAppHaptics
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sqrt

@Composable
fun MetricChartView(
    title: String,
    points: List<TelemetryChartPoint>,
    unit: String,
    modifier: Modifier = Modifier,
    lineColor: Color = MaterialTheme.colorScheme.primary,
    secondaryPoints: List<TelemetryChartPoint> = emptyList(),
    secondaryLineColor: Color = MaterialTheme.colorScheme.tertiary,
    secondaryLabel: String? = null,
    primaryLabel: String? = null,
    yAxisDomain: ClosedRange<Double>? = null,
) {
    val token = remember { Any() }
    val scrollState = LocalChartScrubScrollState.current
    val selectedTime = remember { mutableStateOf<Double?>(null) }
    val currentPrimary = rememberUpdatedState(points)
    val currentSecondary = rememberUpdatedState(secondaryPoints)
    val selection = remember {
        derivedStateOf(structuralEqualityPolicy<MetricChartScrub?>()) {
            selectedTime.value?.let { metricChartScrubAt(it, currentPrimary.value, currentSecondary.value) }
        }
    }
    val domains = remember(points, secondaryPoints, yAxisDomain) {
        metricChartDomains(points, secondaryPoints, yAxisDomain)
    }
    val currentDomains = rememberUpdatedState(domains)
    val onSelectTime = remember<(Double?) -> Unit>(token, scrollState) {
        { timestamp ->
            selectedTime.value = timestamp
            if (timestamp == null) {
                scrollState?.release(token)
            } else {
                scrollState?.acquire(token)
            }
        }
    }
    DisposableEffect(token, scrollState) {
        onDispose { scrollState?.release(token) }
    }
    val lastText = remember { mutableStateOf("") }
    val caption = lastValueCaption(
        primary = points.lastOrNull()?.value,
        secondary = secondaryPoints.lastOrNull()?.value,
        unit = unit,
        primaryLabel = primaryLabel,
        secondaryLabel = secondaryLabel,
    )
    SideEffect { lastText.value = caption }
    val showPrimaryLegend = primaryLabel != null && points.isNotEmpty()
    val showSecondaryLegend = secondaryLabel != null && secondaryPoints.isNotEmpty()
    val hasEnoughData = metricChartHasEnoughData(points.size, secondaryPoints.size)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ChartHeader(
            title = title,
            lastText = lastText,
            selection = selection,
            unit = unit,
            lineColor = lineColor,
            secondaryLineColor = secondaryLineColor,
            primaryLabel = primaryLabel,
            secondaryLabel = secondaryLabel,
        )
        if (!hasEnoughData) {
            MetricChartEmptyState(
                value = metricChartEmptyStateValue(
                    primaryFirst = points.firstOrNull()?.value,
                    secondaryFirst = secondaryPoints.firstOrNull()?.value,
                ),
                unit = unit,
            )
        } else if (domains != null) {
            MetricChartPlotContent(
                title = title,
                primaryState = currentPrimary,
                secondaryState = currentSecondary,
                domainsState = currentDomains,
                selection = selection,
                lineColor = lineColor,
                secondaryLineColor = secondaryLineColor,
                onSelectTime = onSelectTime,
            )
            if (showPrimaryLegend || showSecondaryLegend) {
                ChartLegend(
                    primaryLabel = if (showPrimaryLegend) primaryLabel else null,
                    secondaryLabel = if (showSecondaryLegend) secondaryLabel else null,
                    lineColor = lineColor,
                    secondaryLineColor = secondaryLineColor,
                )
            }
        }
    }
}

fun formatScrubTimestamp(epochSeconds: Double, formatter: TimestampFormatter): String =
    LocationReportFormat.absoluteTime(epochSeconds, formatter)

internal fun metricChartHasEnoughData(primaryCount: Int, secondaryCount: Int): Boolean =
    primaryCount >= 2 || secondaryCount >= 2

internal fun metricChartEmptyStateValue(primaryFirst: Double?, secondaryFirst: Double?): Double? {
    val values = listOfNotNull(primaryFirst, secondaryFirst)
    return if (values.isEmpty()) null else values.sum()
}

private const val VALUE_SCALE = 100.0
private const val VALUE_DECIMALS = 2
private const val EMPTY_STATE_HEIGHT_DP = 80
private const val HEADER_HORIZONTAL_PADDING_DP = 16
private const val HEADER_VERTICAL_PADDING_DP = 8

@Composable
internal fun ChartHeader(
    title: String,
    lastText: State<String>,
    selection: State<MetricChartScrub?>,
    unit: String,
    lineColor: Color,
    secondaryLineColor: Color,
    primaryLabel: String?,
    secondaryLabel: String?,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer()
            .padding(
                horizontal = HEADER_HORIZONTAL_PADDING_DP.dp,
                vertical = HEADER_VERTICAL_PADDING_DP.dp,
            ),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        ChartReadout(
            lastText = lastText,
            selection = selection,
            unit = unit,
            lineColor = lineColor,
            secondaryLineColor = secondaryLineColor,
            primaryLabel = primaryLabel,
            secondaryLabel = secondaryLabel,
        )
    }
}

@Composable
private fun ChartReadout(
    lastText: State<String>,
    selection: State<MetricChartScrub?>,
    unit: String,
    lineColor: Color,
    secondaryLineColor: Color,
    primaryLabel: String?,
    secondaryLabel: String?,
) {
    val caption = lastText.value
    val selected = selection.value
    if (selected != null) {
        Column {
            selected.primary?.let {
                Text(
                    text = selectedValueCaption(primaryLabel, it.value, unit),
                    color = lineColor,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            selected.secondary?.let {
                Text(
                    text = selectedValueCaption(secondaryLabel, it.value, unit),
                    color = secondaryLineColor,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                text = formatScrubTimestamp(
                    selected.snappedTimestamp,
                    formatter = LocalTimestampFormatter.current,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    } else if (caption.isNotEmpty()) {
        Text(
            text = caption,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun selectedValueCaption(label: String?, value: Double, unit: String): String =
    listOfNotNull(label, formatValue(value) + unitSuffix(unit)).joinToString(" ")

@Composable
internal fun ChartLegend(primaryLabel: String?, secondaryLabel: String?, lineColor: Color, secondaryLineColor: Color) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (primaryLabel != null) {
            Text(primaryLabel, style = MaterialTheme.typography.labelSmall, color = lineColor)
        }
        if (secondaryLabel != null) {
            Text(secondaryLabel, style = MaterialTheme.typography.labelSmall, color = secondaryLineColor)
        }
    }
}

internal fun lastValueCaption(
    primary: Double?,
    secondary: Double?,
    unit: String,
    primaryLabel: String?,
    secondaryLabel: String?,
): String = when {
    primary != null && secondary != null && primaryLabel != null && secondaryLabel != null ->
        "$primaryLabel ${formatValue(primary)}, $secondaryLabel ${formatValue(secondary)}" +
            unitSuffix(unit)
    primary != null -> formatValue(primary) + unitSuffix(unit)
    secondary != null -> formatValue(secondary) + unitSuffix(unit)
    else -> ""
}

fun formatValue(value: Double): String {
    val rounded = round(value * VALUE_SCALE) / VALUE_SCALE
    return if (rounded == rounded.toLong().toDouble()) {
        rounded.toLong().toString()
    } else {
        val s = rounded.toString()
        val dot = s.indexOf('.')
        if (dot < 0) s else s.take(minOf(s.length, dot + 1 + VALUE_DECIMALS)).trimEnd('0').trimEnd('.')
    }
}

internal fun unitSuffix(unit: String): String = if (unit.isEmpty()) "" else " $unit"

@Composable
internal fun MetricChartEmptyState(value: Double?, unit: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = EMPTY_STATE_HEIGHT_DP.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (value != null) {
            Text(
                text = formatValue(value) + unitSuffix(unit),
                style = MaterialTheme.typography.titleMedium,
            )
        }
        Text(
            text = stringResource(R.string.remotenodes_remote_nodes_history_check_back),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private data class LinearChartAxis(val domain: ClosedFloatingPointRange<Double>) {
    fun computeOffset(value: Double): Float {
        val span = domain.endInclusive - domain.start
        if (span <= 0.0) return 0f
        return ((value - domain.start) / span).toFloat().coerceIn(0f, 1f)
    }

    fun offsetToValue(fraction: Float): Double {
        val span = domain.endInclusive - domain.start
        return domain.start + span * fraction.coerceIn(0f, 1f)
    }

    fun computeTicks(axisLength: Dp, minimumSpacing: Dp): List<Double> {
        if (axisLength <= 0.dp || minimumSpacing <= 0.dp) return emptyList()
        val span = domain.endInclusive - domain.start
        if (span <= 0.0) return listOf(domain.start)
        val maxTicks = (axisLength.value / minimumSpacing.value).toInt().coerceAtLeast(2)
        val step = niceAxisStep(range = span, targetDivisions = (maxTicks - 1).coerceAtLeast(1))
        return linearAxisTicks(
            lower = domain.start,
            upper = domain.endInclusive,
            step = step,
            epsilon = TICK_EPSILON,
            maxTicks = maxTicks + 3,
        ).ifEmpty { listOf(domain.start, domain.endInclusive) }
    }

    private companion object {
        const val TICK_EPSILON = 1e-9
    }
}

@Composable
internal fun MetricChartPlotContent(
    title: String,
    primaryState: State<List<TelemetryChartPoint>>,
    secondaryState: State<List<TelemetryChartPoint>>,
    domainsState: State<MetricChartDomains?>,
    selection: State<MetricChartScrub?>,
    lineColor: Color,
    secondaryLineColor: Color,
    onSelectTime: (Double?) -> Unit,
) {
    val formatter = LocalTimestampFormatter.current
    val xAxisState = remember {
        derivedStateOf(structuralEqualityPolicy<LinearChartAxis?>()) {
            domainsState.value?.time?.let(::LinearChartAxis)
        }
    }
    val yAxisState = remember {
        derivedStateOf(structuralEqualityPolicy<LinearChartAxis?>()) {
            domainsState.value?.value?.let(::LinearChartAxis)
        }
    }
    val axisColor = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val labelStyle = MaterialTheme.typography.labelSmall
    val density = LocalDensity.current
    val plotWidthPxState = remember { mutableIntStateOf(0) }
    val xTicksState = remember(density) {
        derivedStateOf(structuralEqualityPolicy()) {
            val axis = xAxisState.value ?: return@derivedStateOf emptyList()
            val plotWidth = with(density) { plotWidthPxState.intValue.toDp() }
            axis.computeTicks(plotWidth, TIME_TICK_SPACING.dp)
        }
    }
    val yTicksState = remember {
        derivedStateOf(structuralEqualityPolicy()) {
            val axis = yAxisState.value ?: return@derivedStateOf emptyList()
            axis.computeTicks(CHART_HEIGHT.dp, VALUE_TICK_SPACING.dp)
        }
    }
    val primaryBuffer = remember { CoordinateBuffer() }
    val secondaryBuffer = remember { CoordinateBuffer() }
    val primaryLineBuffer = remember { CoordinateBuffer() }
    val secondaryLineBuffer = remember { CoordinateBuffer() }
    val primaryLinePaint = remember { fillLinePaint() }
    val secondaryLinePaint = remember { fillLinePaint() }
    val pointDiameterPx = with(density) { POINT_DIAMETER.dp.roundToPx().toFloat() }
    val primaryPaint = remember(lineColor, pointDiameterPx) {
        strokePointPaint(lineColor, pointDiameterPx)
    }
    val secondaryPaint = remember(secondaryLineColor, pointDiameterPx) {
        strokePointPaint(secondaryLineColor, pointDiameterPx)
    }
    val scrubPathEffect = remember(density) {
        val dashPx = with(density) { RULE_DASH_DP.toPx() }
        PathEffect.dashPathEffect(floatArrayOf(dashPx, dashPx))
    }
    val accessibilitySummaryState = remember {
        derivedStateOf { computeAccessibilitySummary(primaryState.value) }
    }
    val currentOnSelect by rememberUpdatedState(onSelectTime)
    val haptics = rememberAppHaptics()
    val currentHaptics by rememberUpdatedState(haptics)
    val platformConfiguration = LocalViewConfiguration.current
    val scrubConfiguration = remember(platformConfiguration) {
        object : ViewConfiguration by platformConfiguration {
            override val longPressTimeoutMillis: Long = CHART_HOLD_MILLIS
        }
    }
    DisposableEffect(Unit) {
        onDispose { currentOnSelect(null) }
    }
    CompositionLocalProvider(LocalViewConfiguration provides scrubConfiguration) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            AxisLabelColumn(yTicksState, yAxisState, axisColor, labelStyle, ::formatValue)
            Column(Modifier.weight(1f)) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(CHART_HEIGHT.dp)
                        .onSizeChanged { plotWidthPxState.intValue = it.width }
                        .semantics {
                            contentDescription = title
                            accessibilitySummaryState.value?.let { summary ->
                                stateDescription = summary
                            }
                        }
                        .pointerInput(Unit) {
                            fun select(x: Float) {
                                if (size.width > 0) {
                                    xAxisState.value?.offsetToValue((x / size.width).coerceIn(0f, 1f))
                                        ?.let(currentOnSelect)
                                }
                            }
                            detectDragGesturesAfterLongPress(
                                onDragStart = {
                                    currentHaptics.tap()
                                    select(it.x)
                                },
                                onDrag = { change, _ ->
                                    change.consume()
                                    select(change.position.x)
                                },
                                onDragEnd = { currentOnSelect(null) },
                                onDragCancel = { currentOnSelect(null) },
                            )
                        },
                ) {
                    Canvas(Modifier.fillMaxSize().graphicsLayer()) {
                        val activeDomains = domainsState.value ?: return@Canvas
                        val xRange = activeDomains.time
                        val yRange = activeDomains.value
                        fun xOf(value: Double) = metricChartPlotX(value, xRange.start, xRange.endInclusive, size.width)
                        fun yOf(value: Double) = metricChartPlotY(value, yRange.start, yRange.endInclusive, size.height)
                        val gridStroke = GRID_WIDTH.dp.toPx()
                        for (tick in xTicksState.value) {
                            val x = xOf(tick)
                            drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = gridStroke)
                        }
                        for (tick in yTicksState.value) {
                            val y = yOf(tick)
                            drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = gridStroke)
                        }
                        val activePrimary = primaryState.value
                        val activeSecondary = secondaryState.value
                        drawSeries(
                            activePrimary,
                            lineColor,
                            if (activeSecondary.isEmpty()) SINGLE_SERIES_ALPHA else MULTI_SERIES_ALPHA,
                            primaryBuffer.ensure(activePrimary.size * POINT_COORDINATE_COUNT),
                            primaryLineBuffer,
                            activeDomains,
                            primaryPaint,
                            primaryLinePaint,
                        )
                        drawSeries(
                            activeSecondary,
                            secondaryLineColor,
                            MULTI_SERIES_ALPHA,
                            secondaryBuffer.ensure(activeSecondary.size * POINT_COORDINATE_COUNT),
                            secondaryLineBuffer,
                            activeDomains,
                            secondaryPaint,
                            secondaryLinePaint,
                        )
                    }
                    Canvas(Modifier.fillMaxSize().graphicsLayer()) {
                        selection.value?.let { activeScrub ->
                            val xRange = (domainsState.value ?: return@Canvas).time
                            val x = metricChartPlotX(
                                activeScrub.snappedTimestamp,
                                xRange.start,
                                xRange.endInclusive,
                                size.width,
                            )
                            drawLine(
                                color = axisColor,
                                start = Offset(x, 0f),
                                end = Offset(x, size.height),
                                strokeWidth = RULE_WIDTH.dp.toPx(),
                                pathEffect = scrubPathEffect,
                                alpha = RULE_ALPHA,
                            )
                        }
                    }
                }
                AxisLabelRow(xTicksState, formatter, xAxisState, axisColor, labelStyle)
            }
        }
    }
}

private class CoordinateBuffer {
    var array = FloatArray(0)
        private set

    fun ensure(size: Int): FloatArray {
        if (array.size < size) array = FloatArray(size)
        return array
    }
}

private fun strokePointPaint(color: Color, strokeWidth: Float): Paint = Paint().apply {
    this.color = color
    style = PaintingStyle.Stroke
    this.strokeWidth = strokeWidth
    strokeCap = StrokeCap.Round
}

private fun fillLinePaint(): android.graphics.Paint =
    android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.FILL
    }

private fun computeAccessibilitySummary(points: List<TelemetryChartPoint>): String? {
    if (points.isEmpty()) return null
    var minValue = points[0].value
    var maxValue = points[0].value
    for (index in 1 until points.size) {
        val value = points[index].value
        if (value < minValue) minValue = value
        if (value > maxValue) maxValue = value
    }
    val min = formatValue(minValue)
    val max = formatValue(maxValue)
    val latest = formatValue(points[points.lastIndex].value)
    return "$min–$max, $latest"
}

@Composable
private fun AxisLabelColumn(
    ticksState: State<List<Double>>,
    axisState: State<LinearChartAxis?>,
    color: Color,
    style: TextStyle,
    label: (Double) -> String,
) {
    val ticks = ticksState.value
    Layout(
        modifier = Modifier.height(CHART_HEIGHT.dp).padding(end = LABEL_GAP.dp),
        content = {
            ticks.forEach { tick ->
                Text(label(tick), style = style, color = color, maxLines = 1)
            }
        },
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val placeables = measurables.map { it.measure(loose) }
        val width = placeables.maxOfOrNull { it.width } ?: 0
        val height = constraints.maxHeight
        layout(width, height) {
            val axis = axisState.value ?: return@layout
            placeables.forEachIndexed { index, placeable ->
                val fraction = axis.computeOffset(ticks[index])
                val y = ((1f - fraction) * height - placeable.height / 2f).roundToInt()
                    .coerceIn(0, (height - placeable.height).coerceAtLeast(0))
                placeable.placeRelative(width - placeable.width, y)
            }
        }
    }
}

@Composable
private fun AxisLabelRow(
    ticksState: State<List<Double>>,
    formatter: TimestampFormatter,
    axisState: State<LinearChartAxis?>,
    color: Color,
    style: TextStyle,
) {
    val ticks = ticksState.value
    if (ticks.isEmpty()) return
    val labels = remember(ticks, formatter) {
        ticks.map { chatMonthDayLabel(it, formatter = formatter) }
    }
    Layout(
        modifier = Modifier.fillMaxWidth().padding(top = LABEL_GAP.dp),
        content = {
            labels.forEach { text ->
                Text(text, style = style, color = color, maxLines = 1, softWrap = false)
            }
        },
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val placeables = measurables.map { it.measure(loose) }
        val width = constraints.maxWidth
        val spacing = LABEL_GAP.dp.roundToPx()
        val height = placeables.maxOfOrNull { it.height } ?: 0
        layout(width, height) {
            val axis = axisState.value ?: return@layout
            var lastEnd = -spacing
            placeables.forEachIndexed { index, placeable ->
                val fraction = axis.computeOffset(ticks[index])
                val x = (fraction * width - placeable.width / 2f).roundToInt()
                    .coerceIn(0, (width - placeable.width).coerceAtLeast(0))
                if (x >= lastEnd + spacing) {
                    placeable.placeRelative(x, 0)
                    lastEnd = x + placeable.width
                }
            }
        }
    }
}

private const val FLOATS_PER_STRIP_POINT = 4
private const val LINE_DIRECTION_EPSILON = 0.001f

@Suppress("LongParameterList")
private fun DrawScope.drawSeries(
    points: List<TelemetryChartPoint>,
    color: Color,
    lineAlpha: Float,
    coordinates: FloatArray,
    lineBuffer: CoordinateBuffer,
    domains: MetricChartDomains,
    paint: Paint,
    linePaint: android.graphics.Paint,
) {
    if (points.isEmpty()) return
    val halfDiameter = paint.strokeWidth / POINT_CENTER_DIVISOR
    val width = size.width
    val height = size.height
    val timeStart = domains.time.start
    val timeSpan = domains.time.endInclusive - timeStart
    val safeTimeSpan = if (timeSpan == 0.0) 1.0 else timeSpan
    val valueStart = domains.value.start
    val valueSpan = domains.value.endInclusive - valueStart
    val safeValueSpan = if (valueSpan == 0.0) 1.0 else valueSpan
    for (index in points.indices) {
        val point = points[index]
        val x = ((point.timestampSeconds - timeStart) / safeTimeSpan * width).toFloat()
        val y = (height - (point.value - valueStart) / safeValueSpan * height).toFloat()
        val slot = index * POINT_COORDINATE_COUNT
        coordinates[slot] = (x - halfDiameter).toInt() + halfDiameter
        coordinates[slot + POINT_Y_OFFSET] = (y - halfDiameter).toInt() + halfDiameter
    }
    if (points.size >= 2) {
        val stripFloats = points.size * FLOATS_PER_STRIP_POINT
        val strip = lineBuffer.ensure(stripFloats)
        writeSeriesLineStrip(coordinates, points.size, SERIES_WIDTH.dp.toPx(), strip)
        linePaint.color = color.copy(alpha = lineAlpha).toArgb()
        drawContext.canvas.nativeCanvas.drawVertices(
            android.graphics.Canvas.VertexMode.TRIANGLE_STRIP,
            stripFloats,
            strip,
            0,
            null,
            0,
            null,
            0,
            null,
            0,
            0,
            linePaint,
        )
    }
    drawMetricChartPoints(coordinates, points.size, paint)
}

private fun writeSeriesLineStrip(coordinates: FloatArray, pointCount: Int, strokeWidth: Float, out: FloatArray) {
    val half = strokeWidth / POINT_CENTER_DIVISOR
    var lastNormalX = 0f
    var lastNormalY = -half
    var outIndex = 0
    for (index in 0 until pointCount) {
        val slot = index * POINT_COORDINATE_COUNT
        val currentX = coordinates[slot]
        val currentY = coordinates[slot + POINT_Y_OFFSET]
        val directionX: Float
        val directionY: Float
        when (index) {
            0 -> {
                directionX = coordinates[POINT_COORDINATE_COUNT] - currentX
                directionY = coordinates[POINT_COORDINATE_COUNT + POINT_Y_OFFSET] - currentY
            }
            pointCount - 1 -> {
                val previous = (index - 1) * POINT_COORDINATE_COUNT
                directionX = currentX - coordinates[previous]
                directionY = currentY - coordinates[previous + POINT_Y_OFFSET]
            }
            else -> {
                val previous = (index - 1) * POINT_COORDINATE_COUNT
                val next = (index + 1) * POINT_COORDINATE_COUNT
                directionX = coordinates[next] - coordinates[previous]
                directionY = coordinates[next + POINT_Y_OFFSET] - coordinates[previous + POINT_Y_OFFSET]
            }
        }
        val length = sqrt(directionX * directionX + directionY * directionY)
        val normalX: Float
        val normalY: Float
        if (length < LINE_DIRECTION_EPSILON) {
            normalX = lastNormalX
            normalY = lastNormalY
        } else {
            normalX = -directionY / length * half
            normalY = directionX / length * half
            lastNormalX = normalX
            lastNormalY = normalY
        }
        out[outIndex++] = currentX + normalX
        out[outIndex++] = currentY + normalY
        out[outIndex++] = currentX - normalX
        out[outIndex++] = currentY - normalY
    }
}

fun metricChartPlotX(value: Double, start: Double, end: Double, width: Float): Float {
    val span = end - start
    val safeSpan = if (span == 0.0) 1.0 else span
    return ((value - start) / safeSpan * width).toFloat()
}

fun metricChartPlotY(value: Double, start: Double, end: Double, height: Float): Float {
    val span = end - start
    val safeSpan = if (span == 0.0) 1.0 else span
    return (height - (value - start) / safeSpan * height).toFloat()
}

internal fun writeMetricChartCenter(coordinates: FloatArray, slot: Int, x: Float, y: Float, diameterPx: Float) {
    val halfDiameter = diameterPx / POINT_CENTER_DIVISOR
    coordinates[slot] = (x - halfDiameter).toInt() + halfDiameter
    coordinates[slot + POINT_Y_OFFSET] = (y - halfDiameter).toInt() + halfDiameter
}

internal const val CHART_HOLD_MILLIS = 250L
private const val CHART_HEIGHT = 180
private const val TIME_TICK_SPACING = 80
private const val VALUE_TICK_SPACING = 48
private const val GRID_WIDTH = 0.5f
private const val RULE_WIDTH = 1
private val RULE_DASH_DP = 4.dp
private const val RULE_ALPHA = 0.3f
private const val SERIES_WIDTH = 2.5f
internal const val POINT_DIAMETER = 5
internal const val POINT_COORDINATE_COUNT = 2
internal const val POINT_Y_OFFSET = 1
internal const val POINT_CENTER_DIVISOR = 2f
internal const val SINGLE_SERIES_ALPHA = 0.5f
private const val MULTI_SERIES_ALPHA = 1f

private const val LABEL_GAP = 4

internal data class MetricChartScale(
    val timeStart: Double,
    val timeEnd: Double,
    val valueMin: Double,
    val valueMax: Double,
)

internal fun metricChartScale(
    primary: List<TelemetryChartPoint>,
    secondary: List<TelemetryChartPoint>,
    valueDomain: ClosedRange<Double>?,
): MetricChartScale? {
    val extremes = ScaleExtremes()
    val trackValues = valueDomain == null
    extremes.include(primary, trackValues)
    extremes.include(secondary, trackValues)
    if (extremes.count == 0) return null
    return MetricChartScale(
        timeStart = extremes.timeStart,
        timeEnd = extremes.timeEnd,
        valueMin = valueDomain?.start ?: extremes.valueMin,
        valueMax = valueDomain?.endInclusive ?: extremes.valueMax,
    )
}

private class ScaleExtremes {
    var timeStart = Double.POSITIVE_INFINITY
    var timeEnd = Double.NEGATIVE_INFINITY
    var valueMin = Double.POSITIVE_INFINITY
    var valueMax = Double.NEGATIVE_INFINITY
    var count = 0

    fun include(points: List<TelemetryChartPoint>, trackValues: Boolean) {
        for (index in points.indices) {
            val point = points[index]
            count += 1
            val time = point.timestampSeconds
            if (time < timeStart) timeStart = time
            if (time > timeEnd) timeEnd = time
            if (!trackValues) continue
            val value = point.value
            if (value < valueMin) valueMin = value
            if (value > valueMax) valueMax = value
        }
    }
}

internal data class MetricChartScrub(
    val snappedTimestamp: Double,
    val primary: TelemetryChartPoint?,
    val secondary: TelemetryChartPoint?,
)

internal fun metricChartScrubAt(
    touchTime: Double,
    primary: List<TelemetryChartPoint>,
    secondary: List<TelemetryChartPoint>,
): MetricChartScrub? {
    val primaryPick = nearestAt(primary, touchTime)
    val secondaryPick = nearestAt(secondary, touchTime)
    val snapped = when {
        primaryPick == null -> secondaryPick?.timestampSeconds
        secondaryPick == null -> primaryPick.timestampSeconds
        abs(primaryPick.timestampSeconds - touchTime) <= abs(secondaryPick.timestampSeconds - touchTime) ->
            primaryPick.timestampSeconds
        else -> secondaryPick.timestampSeconds
    } ?: return null
    return MetricChartScrub(
        snappedTimestamp = snapped,
        primary = if (snapped == primaryPick?.timestampSeconds) primaryPick else nearestAt(primary, snapped),
        secondary = if (snapped == secondaryPick?.timestampSeconds) secondaryPick else nearestAt(secondary, snapped),
    )
}

private fun nearestAt(points: List<TelemetryChartPoint>, timestamp: Double): TelemetryChartPoint? {
    if (points.isEmpty()) return null
    var best = points[0]
    var bestDelta = abs(best.timestampSeconds - timestamp)
    for (index in 1 until points.size) {
        val candidate = points[index]
        val delta = abs(candidate.timestampSeconds - timestamp)
        if (delta < bestDelta) {
            best = candidate
            bestDelta = delta
        }
    }
    return best
}

@Stable
internal class ChartScrubScrollState {
    private var owners by mutableStateOf<Set<Any>>(emptySet())

    val isScrubbing: Boolean
        get() = owners.isNotEmpty()

    fun acquire(token: Any) {
        owners = owners + token
    }

    fun release(token: Any) {
        owners = owners - token
    }
}

internal val LocalChartScrubScrollState = staticCompositionLocalOf<ChartScrubScrollState?> { null }

internal data class MetricChartDomains(
    val time: ClosedFloatingPointRange<Double>,
    val value: ClosedFloatingPointRange<Double>,
)

internal fun metricChartDomains(
    primary: List<TelemetryChartPoint>,
    secondary: List<TelemetryChartPoint>,
    valueDomain: ClosedRange<Double>?,
): MetricChartDomains? {
    val scale = metricChartScale(primary, secondary, valueDomain) ?: return null
    return MetricChartDomains(
        time = expandedChartDomain(scale.timeStart, scale.timeEnd, COLLAPSED_TIME_PADDING_SECONDS),
        value = expandedChartDomain(
            scale.valueMin,
            scale.valueMax,
            maxOf(COLLAPSED_VALUE_PADDING, abs(scale.valueMin) * COLLAPSED_DOMAIN_PADDING_FRACTION),
        ),
    )
}

private fun expandedChartDomain(start: Double, end: Double, padding: Double): ClosedFloatingPointRange<Double> {
    if (end > start) return start..end
    return (start - padding)..(start + padding)
}

private const val COLLAPSED_TIME_PADDING_SECONDS = 1.0
private const val COLLAPSED_VALUE_PADDING = 1.0
private const val COLLAPSED_DOMAIN_PADDING_FRACTION = 0.05

internal fun DrawScope.drawMetricChartPoints(coordinates: FloatArray, pointCount: Int, paint: Paint) {
    drawContext.canvas.nativeCanvas.drawPoints(
        coordinates,
        0,
        pointCount * FLOATS_PER_POINT,
        paint.nativePaint,
    )
}

private const val FLOATS_PER_POINT = 2
