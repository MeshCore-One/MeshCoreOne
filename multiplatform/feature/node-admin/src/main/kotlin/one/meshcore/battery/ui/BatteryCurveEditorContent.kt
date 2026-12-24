package one.meshcore.battery.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import one.meshcore.battery.BatteryOcvGrid
import one.meshcore.battery.OCVPreset
import one.meshcore.battery.batteryCurveVertices
import one.meshcore.battery.batteryCurveXTicks
import one.meshcore.battery.batteryCurveYDomain
import one.meshcore.battery.batteryCurveYFraction
import one.meshcore.battery.batteryCurveYTickHundredths
import one.meshcore.battery.batteryPercentLabel
import one.meshcore.battery.batteryVoltLabel
import one.meshcore.core.resources.R
import one.meshcore.remotenode.ui.NodeSectionError
import one.meshcore.remotenode.ui.NodeStatusViewModel
import one.meshcore.remotenode.ui.StatusSection
import one.meshcore.settings.ui.DISABLED_CONTENT_ALPHA
import one.meshcore.settings.ui.gatedContentColor
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.CHART_GRID_ALPHA
import one.meshcore.ui.ChartAxisFrame
import one.meshcore.ui.ChartAxisTick
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubStatusRow
import one.meshcore.ui.drawChartGrid
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.radioConnectionHint

private val SECTION_GAP = 8.dp

@Composable
private fun batteryPresetHeadline(label: String, enabled: Boolean) {
    if (enabled) {
        Text(label)
    } else {
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BatteryCurveEditorContent(
    availablePresets: List<OCVPreset>,
    selectedPreset: OCVPreset,
    values: List<Int>,
    enabled: Boolean,
    onSelectPreset: (OCVPreset) -> Unit,
    onCommitValues: (List<Int>) -> Unit,
    modifier: Modifier = Modifier,
    errorMessage: String? = null,
) {
    val presets = remember(availablePresets) { availablePresets }
    var valuesExpanded by remember { mutableStateOf(false) }
    val valuesDescription = stringResource(
        if (valuesExpanded) {
            R.string.android_chats_message_action_expanded
        } else {
            R.string.android_chats_message_action_collapsed
        },
    )

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(SECTION_GAP),
    ) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.fillMaxWidth(),
        ) {
            batteryPresetHeadline(
                stringResource(R.string.settings_battery_curve_preset),
                enabled,
            )
        }
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PreferenceHubCardPadding),
            horizontalArrangement = Arrangement.spacedBy(SECTION_GAP),
            verticalArrangement = Arrangement.spacedBy(SECTION_GAP),
        ) {
            presets.forEach { preset ->
                val selected = selectedPreset == preset
                FilterChip(
                    selected = selected,
                    onClick = { onSelectPreset(preset) },
                    enabled = enabled,
                    label = { Text(preset.displayName) },
                    leadingIcon = if (selected) {
                        {
                            Icon(
                                painter = painterResource(AppIcons.Check),
                                contentDescription = null,
                                modifier = Modifier.size(FilterChipDefaults.IconSize),
                            )
                        }
                    } else {
                        null
                    },
                )
            }
        }
        if (selectedPreset == OCVPreset.CUSTOM) {
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                batteryPresetHeadline(
                    stringResource(R.string.settings_battery_curve_custom),
                    enabled,
                )
            }
        }
        BatteryCurveChart(
            ocvArray = values,
            accessibilityLabel = stringResource(R.string.settings_chart_accessibility),
            modifier = Modifier.padding(horizontal = PreferenceHubCardPadding),
        )
        ListItem(
            trailingContent = {
                Icon(
                    painter = painterResource(if (valuesExpanded) AppIcons.KeyboardArrowUp else AppIcons.ExpandMore),
                    contentDescription = null,
                    tint = if (enabled) {
                        LocalContentColor.current
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
                    },
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) { stateDescription = valuesDescription }
                .clickable(enabled = enabled, role = Role.Button) { valuesExpanded = !valuesExpanded },
        ) {
            batteryPresetHeadline(
                stringResource(R.string.settings_battery_curve_edit_values),
                enabled,
            )
        }
        if (valuesExpanded) {
            VoltageFieldsGrid(
                committedValues = values,
                enabled = enabled,
                onCommit = onCommitValues,
                modifier = Modifier.padding(horizontal = PreferenceHubCardPadding),
            )
        }
        errorMessage?.let { msg ->
            PreferenceHubStatusRow(text = msg, color = MaterialTheme.colorScheme.error)
        }
    }
}

private const val CHART_HEIGHT_DP = 150
private val STROKE_WIDTH_DP = 2.dp
private val POINT_RADIUS_DP = 2.5.dp
private const val FILL_ALPHA = 0.18f
private const val HUNDREDTHS_PER_VOLT = 100.0

@Composable
fun BatteryCurveChart(ocvArray: List<Int>, accessibilityLabel: String, modifier: Modifier = Modifier) {
    if (ocvArray.size != OCVPreset.POINT_COUNT) return
    val lineColor = MaterialTheme.colorScheme.primary
    val fillColor = lineColor.copy(alpha = FILL_ALPHA)
    val axisColor = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = axisColor.copy(alpha = CHART_GRID_ALPHA)
    val density = LocalDensity.current
    val strokeStyle = remember(density) {
        Stroke(width = with(density) { STROKE_WIDTH_DP.toPx() }, cap = StrokeCap.Round)
    }
    val linePath = remember { Path() }
    val areaPath = remember { Path() }
    val vertices = remember(ocvArray) { batteryCurveVertices(ocvArray) }
    val domain = remember(ocvArray) { batteryCurveYDomain(ocvArray) }
    val hundredths = remember(ocvArray) { batteryCurveYTickHundredths(ocvArray) }
    val xTicks = remember {
        batteryCurveXTicks().map { fraction ->
            ChartAxisTick(fraction = fraction.toFloat(), label = batteryPercentLabel(fraction))
        }
    }
    val xFractions = remember(xTicks) { xTicks.map { it.fraction } }
    val yFractions = remember(hundredths, domain) {
        hundredths.map { batteryCurveYFraction(it / HUNDREDTHS_PER_VOLT, domain).toFloat() }
    }
    val pointRadiusPx = with(density) { POINT_RADIUS_DP.toPx() }
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.settings_chart_voltage),
            style = MaterialTheme.typography.labelSmall,
            color = axisColor,
        )
        ChartAxisFrame(
            yLabelsTopToBottom = hundredths.asReversed().map { batteryVoltLabel(it) },
            xTicks = xTicks,
            plotHeight = CHART_HEIGHT_DP.dp,
            axisColor = axisColor,
        ) {
            Canvas(Modifier.fillMaxSize().semantics { contentDescription = accessibilityLabel }) {
                drawChartGrid(
                    xFractions = xFractions,
                    yFractions = yFractions,
                    color = gridColor,
                )
                if (vertices.size < 2) return@Canvas
                val firstX = (vertices[0].xFraction * size.width).toFloat()
                val firstY = (size.height - vertices[0].yFraction * size.height).toFloat()
                var lastX = firstX
                linePath.reset()
                linePath.moveTo(firstX, firstY)
                for (index in 1 until vertices.size) {
                    val vx = (vertices[index].xFraction * size.width).toFloat()
                    val vy = (size.height - vertices[index].yFraction * size.height).toFloat()
                    linePath.lineTo(vx, vy)
                    lastX = vx
                }
                areaPath.reset()
                areaPath.addPath(linePath)
                areaPath.lineTo(lastX, size.height)
                areaPath.lineTo(firstX, size.height)
                areaPath.close()
                clipRect {
                    drawPath(areaPath, color = fillColor)
                    drawPath(path = linePath, color = lineColor, style = strokeStyle)
                    for (index in vertices.indices) {
                        val vx = (vertices[index].xFraction * size.width).toFloat()
                        val vy = (size.height - vertices[index].yFraction * size.height).toFloat()
                        drawCircle(color = lineColor, radius = pointRadiusPx, center = Offset(vx, vy))
                    }
                }
            }
        }
        Text(
            text = stringResource(R.string.settings_chart_percent),
            style = MaterialTheme.typography.labelSmall,
            color = axisColor,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private const val GRID_COLUMNS = 2
private const val FIELD_HORIZONTAL_GAPS = 2
private val FIELD_MIN_WIDTH = 120.dp
private val GRID_GAP = 8.dp
private val FIELD_GAP = 4.dp
private val CURSOR_CLEARANCE = 4.dp

@Composable
fun VoltageFieldsGrid(
    committedValues: List<Int>,
    enabled: Boolean,
    onCommit: (List<Int>) -> Unit,
    modifier: Modifier = Modifier,
) {
    var draftTexts by remember {
        mutableStateOf(committedValues.map { it.toString() })
    }
    LaunchedEffect(committedValues) {
        draftTexts = committedValues.map { it.toString() }
    }

    val draftInts = draftTexts.map { it.toIntOrNull() }
    val displayValues = List(OCVPreset.POINT_COUNT) { index ->
        draftInts.getOrNull(index) ?: committedValues.getOrElse(index) { 0 }
    }

    val minimumCellWidth = minimumVoltageCellWidth()
    BoxWithConstraints(modifier.fillMaxWidth().padding(vertical = GRID_GAP)) {
        val columns = if ((maxWidth - GRID_GAP) / GRID_COLUMNS >= minimumCellWidth) GRID_COLUMNS else 1
        val cellWidth = (maxWidth - GRID_GAP * (columns - 1)) / columns
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(GRID_GAP),
            verticalArrangement = Arrangement.spacedBy(GRID_GAP),
            maxItemsInEachRow = columns,
        ) {
            repeat(OCVPreset.POINT_COUNT) { index ->
                key(index) {
                    VoltageField(
                        index = index,
                        text = draftTexts.getOrElse(index) { "" },
                        hasError = BatteryOcvGrid.fieldHasError(index, displayValues),
                        enabled = enabled,
                        onTextChange = { next ->
                            draftTexts = draftTexts.toMutableList().also {
                                while (it.size < OCVPreset.POINT_COUNT) it.add("")
                                it[index] = next.filter { ch -> ch.isDigit() }
                            }
                        },
                        onCommitField = {
                            val parsed = draftTexts.mapIndexed { i, text ->
                                text.toIntOrNull() ?: committedValues.getOrElse(i) { 0 }
                            }
                            if (parsed != committedValues) onCommit(parsed)
                        },
                        modifier = Modifier.width(cellWidth),
                    )
                }
            }
        }
    }
}

@Composable
private fun minimumVoltageCellWidth(): Dp {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall
    val valueStyle = MaterialTheme.typography.bodyLarge
    val unit = stringResource(R.string.settings_battery_curve_m_v)
    return remember(measurer, density, direction, labelStyle, valueStyle, unit) {
        val percentWidth = (0 until OCVPreset.POINT_COUNT).maxOf {
            measurer.measure("${BatteryOcvGrid.percentAtIndex(it)}%", labelStyle).size.width
        }
        val unitWidth = measurer.measure(unit, labelStyle).size.width
        val digitCount = OCVPreset.VALID_MILLIVOLT_RANGE.last.toString().length
        val valueWidth = ('0'..'9').maxOf {
            measurer.measure(it.toString().repeat(digitCount), valueStyle).size.width
        }
        val contentPadding = OutlinedTextFieldDefaults.contentPaddingWithoutLabel()
        val fieldWidth = with(density) { (percentWidth + unitWidth + valueWidth).toDp() } +
            contentPadding.calculateLeftPadding(direction) + contentPadding.calculateRightPadding(direction) +
            FIELD_GAP * FIELD_HORIZONTAL_GAPS + CURSOR_CLEARANCE
        maxOf(FIELD_MIN_WIDTH, fieldWidth)
    }
}

@Composable
private fun VoltageField(
    index: Int,
    text: String,
    hasError: Boolean,
    enabled: Boolean,
    onTextChange: (String) -> Unit,
    onCommitField: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val percent = BatteryOcvGrid.percentAtIndex(index)
    val percentLabel = "$percent%"
    val a11yLabel = stringResource(
        R.string.settings_battery_curve_accessibility_voltage_label,
        percent,
    )
    val a11yValue = stringResource(
        R.string.settings_battery_curve_accessibility_voltage_value,
        text.toIntOrNull() ?: 0,
    )
    val a11yHint = stringResource(R.string.settings_battery_curve_accessibility_voltage_hint)
    val mvUnit = stringResource(R.string.settings_battery_curve_m_v)
    val captionInk = gatedContentColor(enabled, MaterialTheme.colorScheme.onSurfaceVariant)
    var focused by remember { mutableStateOf(false) }
    var textWhenFocused by remember { mutableStateOf<String?>(null) }
    var fieldSize by remember { mutableStateOf(IntSize.Zero) }
    val intoView = remember { BringIntoViewRequester() }
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    LaunchedEffect(focused, imeInsets, density, fieldSize) {
        if (!focused || fieldSize == IntSize.Zero) return@LaunchedEffect
        snapshotFlow { imeInsets.getBottom(density) }
            .distinctUntilChanged()
            .collectLatest {
                withFrameNanos { }
                intoView.bringIntoView()
            }
    }

    Row(
        modifier = modifier.bringIntoViewRequester(intoView).onSizeChanged { fieldSize = it },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(FIELD_GAP),
    ) {
        Text(
            text = percentLabel,
            style = MaterialTheme.typography.labelSmall,
            color = captionInk,
        )
        AppOutlinedTextField(
            value = text,
            onValueChange = onTextChange,
            enabled = enabled,
            singleLine = true,
            isError = hasError,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier
                .weight(1f)
                .onFocusChanged { state ->
                    if (state.isFocused) {
                        focused = true
                        textWhenFocused = text
                    } else if (focused) {
                        focused = false
                        if (textWhenFocused != text) {
                            onCommitField()
                        }
                        textWhenFocused = null
                    }
                }
                .semantics {
                    contentDescription = "$a11yLabel. $a11yValue. $a11yHint"
                },
        )
        Text(
            text = mvUnit,
            style = MaterialTheme.typography.labelSmall,
            color = captionInk,
        )
    }
}

@Composable
fun BatteryCurveSection(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    isSavingOcv: Boolean,
    ocvError: NodeSectionError?,
    selectedPreset: OCVPreset,
    values: List<Int>,
    isRadioReady: Boolean,
    onSelectPreset: (OCVPreset) -> Unit,
    onCommitValues: (List<Int>) -> Unit,
) {
    StatusSection(
        expanded = expanded,
        onExpandedChange = onExpandedChange,
        title = stringResource(R.string.remotenodes_remote_nodes_status_battery_curve),
        isLoading = isSavingOcv,
        footer = stringResource(R.string.remotenodes_remote_nodes_status_battery_curve_footer),
    ) {
        BatteryCurveEditorContent(
            availablePresets = OCVPreset.nodePresets,
            selectedPreset = selectedPreset,
            values = values,
            enabled = isRadioReady && !isSavingOcv,
            onSelectPreset = onSelectPreset,
            onCommitValues = onCommitValues,
            errorMessage = if (ocvError == null) null else ocvErrorText(ocvError),
            modifier = Modifier.radioConnectionHint(isRadioReady),
        )
    }
}

@Composable
private fun ocvErrorText(error: NodeSectionError): String {
    val message = (error as? NodeSectionError.Message)?.text
    return when {
        message == NodeStatusViewModel.OCV_LOAD_FAILED_KEY ->
            stringResource(R.string.remotenodes_remote_nodes_status_ocv_load_failed)
        message == NodeStatusViewModel.OCV_SAVE_NO_CONTACT_KEY ->
            stringResource(R.string.remotenodes_remote_nodes_status_ocv_save_no_contact)
        message == NodeStatusViewModel.OCV_SAVE_FAILED_KEY ->
            stringResource(R.string.remotenodes_remote_nodes_status_ocv_save_failed, "")
        message?.startsWith("out_of_range:") == true -> {
            val percent = message.removePrefix("out_of_range:").toIntOrNull() ?: 0
            stringResource(
                R.string.settings_battery_curve_validation_out_of_range,
                percent,
            )
        }
        message == "not_descending" ->
            stringResource(R.string.settings_battery_curve_validation_not_descending)
        message != null ->
            stringResource(R.string.remotenodes_remote_nodes_status_ocv_save_failed, message)
        else -> stringResource(R.string.remotenodes_remote_nodes_status_request_timed_out)
    }
}
