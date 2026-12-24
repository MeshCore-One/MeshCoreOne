package one.meshcore.tools.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import one.meshcore.core.resources.R
import one.meshcore.remotenode.LPPDisplay
import one.meshcore.rf.ClearanceStatus
import one.meshcore.rf.FresnelBand
import one.meshcore.rf.LineOfSightShareLabels
import one.meshcore.rf.PathAnalysisResult
import one.meshcore.rf.ProfileSample
import one.meshcore.rf.RelayPathAnalysisResult
import one.meshcore.rf.SegmentAnalysisResult
import one.meshcore.rf.fresnelBandOutlines
import one.meshcore.settings.ui.RadioOptionPicker
import one.meshcore.settings.ui.gatedContentColor
import one.meshcore.tools.ADDITIONAL_HEIGHT_MAX_M
import one.meshcore.tools.ADDITIONAL_HEIGHT_MIN_M
import one.meshcore.tools.LineOfSightViewModel
import one.meshcore.tools.LosNumericDraft
import one.meshcore.tools.LosPointId
import one.meshcore.tools.LosSelectedPoint
import one.meshcore.tools.PATH_FRACTION_MAX
import one.meshcore.tools.PATH_FRACTION_MIN
import one.meshcore.tools.RefractionPreset
import one.meshcore.tools.addRepeater
import one.meshcore.tools.additionalHeightStepMeters
import one.meshcore.tools.clearRepeater
import one.meshcore.tools.formatFrequencyMHz
import one.meshcore.tools.formatKFactor
import one.meshcore.tools.formatLosDistanceMeters
import one.meshcore.tools.formatLosHeightMeters
import one.meshcore.tools.interpolateProfileAtFraction
import one.meshcore.tools.parseLosNumber
import one.meshcore.tools.pathFractionFromChartX
import one.meshcore.tools.setFrequencyMHz
import one.meshcore.tools.setRefractionK
import one.meshcore.tools.terrainDistanceTickLabel
import one.meshcore.tools.terrainElevationTickLabel
import one.meshcore.tools.terrainNiceStep
import one.meshcore.tools.terrainProfileEndpointSamples
import one.meshcore.tools.terrainTickValues
import one.meshcore.tools.updateRepeaterHeight
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.PathHopChipRow
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.SignalChromeRole
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.onTint
import one.meshcore.ui.tint
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun PointSummaryRow(
    title: String,
    markerLabel: String,
    markerRole: SignalChromeRole,
    point: LosSelectedPoint?,
    shareText: (String) -> Unit,
    isEditing: Boolean,
    onToggleEdit: () -> Unit,
    onClear: () -> Unit,
    onRelocate: () -> Unit,
    relocateEnabled: Boolean,
    onHeight: (Double) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        ListItem(
            supportingContent = if (point == null) {
                null
            } else {
                {
                    Column {
                        Spacer(Modifier.height(LOS_POINT_NAME_GAP))
                        ElevationReadout(
                            groundElevation = point.groundElevation,
                            totalHeight = point.totalHeight,
                            elevationFetchFailed = point.elevationFetchFailed,
                        )
                    }
                }
            },
            leadingContent = {
                LosPointMarker(
                    label = markerLabel,
                    role = markerRole,
                    filled = point != null,
                    contentDescription = title,
                )
            },
            trailingContent = if (point == null) {
                null
            } else {
                {
                    PointActionButtons(
                        pointLabel = title,
                        coordinate = point.coordinate,
                        shareText = shareText,
                        isEditing = isEditing,
                        relocateEnabled = relocateEnabled,
                        onRelocate = onRelocate,
                        onToggleEdit = onToggleEdit,
                        onClear = onClear,
                    )
                }
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (point == null) {
                Text(
                    text = stringResource(R.string.tools_line_of_sight_not_selected),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    text = point.displayName(stringResource(R.string.tools_line_of_sight_dropped_pin)),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (point != null && isEditing) {
            AdditionalHeightStepper(
                meters = point.additionalHeight,
                groundElevation = point.groundElevation,
                elevationFetchFailed = point.elevationFetchFailed,
                onChange = onHeight,
            )
        }
    }
}

@Composable
internal fun LosPointMarker(label: String, role: SignalChromeRole, filled: Boolean, contentDescription: String) {
    val scheme = MaterialTheme.colorScheme
    val fill = if (filled) role.tint() else losPointMarkerEmptyFill(scheme.onSurface)
    Box(
        modifier = Modifier
            .size(LOS_POINT_MARKER_DP.dp)
            .clip(CircleShape)
            .background(fill)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = losPointMarkerLabelColor(filled, role.onTint(), scheme.onSurface),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
internal fun ElevationReadout(groundElevation: Double?, totalHeight: Double?, elevationFetchFailed: Boolean = false) {
    val system = LPPDisplay.currentMeasurementSystem()
    val symbols = LPPDisplay.currentLengthSymbols()
    if (groundElevation == null) {
        if (elevationFetchFailed) {
            Text(
                text = stringResource(R.string.tools_line_of_sight_no_data),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            return
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(
                modifier = Modifier.size(LOS_ELEVATION_PROGRESS_DP.dp),
                strokeWidth = LOS_ELEVATION_PROGRESS_STROKE_DP.dp,
            )
            Spacer(Modifier.width(LOS_ELEVATION_PROGRESS_GAP))
            Text(
                text = stringResource(R.string.tools_line_of_sight_loading_elevation),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    val meters = totalHeight ?: return
    Text(
        text = formatLosHeightMeters(meters, system, symbols),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun AdditionalHeightStepper(
    meters: Double,
    groundElevation: Double?,
    onChange: (Double) -> Unit,
    elevationFetchFailed: Boolean = false,
) {
    val system = LPPDisplay.currentMeasurementSystem()
    val symbols = LPPDisplay.currentLengthSymbols()
    ListItem(
        trailingContent = {
            if (groundElevation == null) {
                if (elevationFetchFailed) {
                    Text(
                        text = stringResource(R.string.tools_line_of_sight_no_data),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    CircularProgressIndicator(
                        modifier = Modifier.size(LOS_ELEVATION_PROGRESS_DP.dp),
                        strokeWidth = LOS_ELEVATION_PROGRESS_STROKE_DP.dp,
                    )
                }
            } else {
                Text(
                    text = formatLosHeightMeters(groundElevation, system, symbols),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = stringResource(R.string.tools_line_of_sight_ground_elevation),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    val label = stringResource(R.string.tools_line_of_sight_additional_height)
    val step = additionalHeightStepMeters(system)
    val canDecrease = meters > ADDITIONAL_HEIGHT_MIN_M
    val canIncrease = meters < ADDITIONAL_HEIGHT_MAX_M
    ListItem(
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIconButton(
                    icon = AppIcons.Remove,
                    contentDescription = label,
                    onClick = { onChange(meters - step) },
                    enabled = canDecrease,
                    tint = gatedContentColor(canDecrease, LocalContentColor.current),
                )
                Text(
                    text = formatLosHeightMeters(meters, system, symbols),
                    style = MaterialTheme.typography.bodyMedium,
                )
                AppIconButton(
                    icon = AppIcons.Add,
                    contentDescription = label,
                    onClick = { onChange(meters + step) },
                    enabled = canIncrease,
                    tint = gatedContentColor(canIncrease, LocalContentColor.current),
                )
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (groundElevation != null) {
        ListItem(
            trailingContent = {
                Text(
                    text = formatLosHeightMeters(groundElevation + meters, system, symbols),
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.tools_line_of_sight_total_height)) }
    }
}

private const val LOS_POINT_MARKER_DP = 24
private const val LOS_ELEVATION_PROGRESS_DP = 16
private const val LOS_ELEVATION_PROGRESS_STROKE_DP = 2
private val LOS_ELEVATION_PROGRESS_GAP = 4.dp
internal val LOS_POINT_NAME_GAP = 2.dp
internal const val LOS_POINT_MARKER_EMPTY_FILL_ALPHA = 0.12f

internal fun losPointMarkerEmptyFill(onSurface: Color) = onSurface.copy(alpha = LOS_POINT_MARKER_EMPTY_FILL_ALPHA)

internal fun losPointMarkerLabelColor(filled: Boolean, onFill: Color, onSurface: Color): Color =
    if (filled) onFill else onSurface

@Composable
internal fun clearanceLabel(status: ClearanceStatus): String = when (status) {
    ClearanceStatus.Clear -> stringResource(R.string.tools_line_of_sight_status_clear)
    ClearanceStatus.Marginal -> stringResource(R.string.tools_line_of_sight_status_marginal)
    ClearanceStatus.PartialObstruction ->
        stringResource(R.string.tools_line_of_sight_status_partial_obstruction)
    ClearanceStatus.Blocked -> stringResource(R.string.tools_line_of_sight_status_blocked)
}

@Composable
internal fun clearanceLabels(): Map<ClearanceStatus, String> = mapOf(
    ClearanceStatus.Clear to stringResource(R.string.tools_line_of_sight_status_clear),
    ClearanceStatus.Marginal to stringResource(R.string.tools_line_of_sight_status_marginal),
    ClearanceStatus.PartialObstruction to stringResource(R.string.tools_line_of_sight_status_partial_obstruction),
    ClearanceStatus.Blocked to stringResource(R.string.tools_line_of_sight_status_blocked),
)

@Composable
internal fun lineOfSightShareLabels(): LineOfSightShareLabels = LineOfSightShareLabels(
    title = stringResource(R.string.tools_line_of_sight),
    distance = stringResource(R.string.tools_line_of_sight_distance),
    clearance = stringResource(R.string.tools_line_of_sight_clearance),
    freeSpaceLoss = stringResource(R.string.tools_line_of_sight_free_space_loss),
    diffractionLoss = stringResource(R.string.tools_line_of_sight_diffraction_loss),
    totalLoss = stringResource(R.string.tools_line_of_sight_total),
    frequency = stringResource(R.string.tools_line_of_sight_frequency),
    refraction = stringResource(R.string.tools_line_of_sight_refraction),
)

@Composable
internal fun formatLosDistance(meters: Double): String =
    formatLosDistanceMeters(meters, LPPDisplay.currentMeasurementSystem(), LPPDisplay.currentLengthSymbols())

internal fun formatDb(value: Double): String {
    val rounded = (value * ONE_DECIMAL_SCALE).toLong() / ONE_DECIMAL_SCALE
    return "$rounded dB"
}

internal fun formatDiffractionLossDisplay(loss: Double): String? {
    if (kotlin.math.abs(loss) < DIFFRACTION_LOSS_VISIBLE_DB) return null
    return "+ ${formatDb(loss)}"
}

internal fun formatClearancePercent(percent: Double): Int = percent.roundToInt().coerceIn(0, FULL_CLEARANCE_PERCENT)

private const val DIFFRACTION_LOSS_VISIBLE_DB = 0.1

private const val FULL_CLEARANCE_PERCENT = 100

private const val ONE_DECIMAL_SCALE = 10.0

@Composable
internal fun ResultsCard(analysis: PathAnalysisResult) {
    var expanded by remember { mutableStateOf(false) }
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.tools_line_of_sight_results),
    ) {
        row {
            ClearanceStatusHeader(
                status = analysis.clearanceStatus,
                clearancePercent = analysis.worstClearancePercent,
                expanded = expanded,
                onToggle = { expanded = !expanded },
            )
        }
        row {
            DistanceLossSummary(
                distanceMeters = analysis.distanceMeters,
                totalPathLoss = analysis.totalPathLoss,
            )
        }
    }
    if (expanded) {
        PreferenceHubSegmentedGroup(
            title = stringResource(R.string.tools_line_of_sight_path_loss_breakdown),
        ) {
            row {
                ListItem(
                    trailingContent = {
                        Text(
                            text = formatDb(analysis.freeSpacePathLoss),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.tools_line_of_sight_free_space_loss),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            formatDiffractionLossDisplay(analysis.peakDiffractionLoss)?.let { diffraction ->
                row(key = "diffraction") {
                    ListItem(
                        trailingContent = {
                            Text(
                                text = diffraction,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.tools_line_of_sight_diffraction_loss),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            row {
                ListItem(
                    trailingContent = {
                        Text(
                            text = formatDb(analysis.totalPathLoss),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = stringResource(R.string.tools_line_of_sight_total))
                }
            }
        }
        PreferenceHubSegmentedGroup(
            title = stringResource(R.string.tools_line_of_sight_clearance),
        ) {
            row {
                ListItem(
                    trailingContent = {
                        Text(
                            text = "${formatClearancePercent(analysis.worstClearancePercent)}%",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.tools_line_of_sight_worst_clearance_short),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            row {
                ListItem(
                    trailingContent = {
                        Text(
                            text = analysis.obstructionPoints.size.toString(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.tools_line_of_sight_obstructions_found),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Row(
            modifier = Modifier.padding(horizontal = PreferenceHubCardPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ASSUMPTIONS_ICON_GAP_DP.dp),
        ) {
            Icon(
                painter = painterResource(AppIcons.Info),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(ASSUMPTIONS_ICON_DP.dp)
                    .semantics { this[SemanticsProperties.Role] = Role.Image },
            )
            Text(
                text = stringResource(
                    R.string.tools_line_of_sight_assumptions,
                    formatFrequencyMHz(analysis.frequencyMHz),
                    formatKFactor(analysis.refractionK),
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun RelayResultsCard(result: RelayPathAnalysisResult) {
    var expanded by remember { mutableStateOf(false) }
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.tools_line_of_sight_results),
    ) {
        row {
            ClearanceStatusHeader(
                status = result.overallStatus,
                clearancePercent = minOf(
                    result.segmentAR.worstClearancePercent,
                    result.segmentRB.worstClearancePercent,
                ),
                expanded = expanded,
                onToggle = { expanded = !expanded },
            )
        }
        row { SegmentRow(result.segmentAR) }
        row { SegmentRow(result.segmentRB) }
        row {
            Text(
                text = stringResource(R.string.tools_line_of_sight_total) +
                    RELAY_TOTAL_SEPARATOR +
                    formatLosDistance(result.totalDistanceMeters),
                modifier = Modifier.padding(horizontal = PreferenceHubCardPadding, vertical = RELAY_LEG_GAP_DP.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
    if (expanded) {
        SegmentDetail(result.segmentAR)
        SegmentDetail(result.segmentRB)
    }
}

@Composable
private fun SegmentDetail(segment: SegmentAnalysisResult) {
    PreferenceHubSegmentedGroup {
        row {
            PathHopChipRow(
                listOf(segment.startLabel, segment.endLabel),
                modifier = Modifier.padding(horizontal = PreferenceHubCardPadding, vertical = 8.dp),
            )
        }
        row {
            ListItem(
                trailingContent = {
                    Text(
                        text = clearanceLabel(segment.clearanceStatus),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.tools_line_of_sight_status),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        row {
            ListItem(
                trailingContent = {
                    Text(
                        text = formatLosDistance(segment.distanceMeters),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.tools_line_of_sight_distance),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        row {
            ListItem(
                trailingContent = {
                    Text(
                        text = "${formatClearancePercent(segment.worstClearancePercent)}%",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.tools_line_of_sight_worst_clearance_short),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DistanceLossSummary(distanceMeters: Double, totalPathLoss: Double) {
    ListItem(
        supportingContent = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = formatLosDistance(distanceMeters),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = formatDb(totalPathLoss) +
                        SUMMARY_LOSS_GAP +
                        stringResource(R.string.tools_line_of_sight_loss),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.tools_line_of_sight_distance))
    }
}

@Composable
private fun ClearanceStatusHeader(
    status: ClearanceStatus,
    clearancePercent: Double,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val description = stringResource(
        if (expanded) {
            R.string.android_chats_message_action_expanded
        } else {
            R.string.android_chats_message_action_collapsed
        },
    )
    ListItem(
        supportingContent = if (status == ClearanceStatus.Blocked) {
            {
                Text(text = stringResource(R.string.tools_line_of_sight_status_blocked_subtitle))
            }
        } else {
            null
        },
        trailingContent = {
            Icon(
                painter = painterResource(if (expanded) AppIcons.KeyboardArrowUp else AppIcons.ExpandMore),
                contentDescription = null,
            )
        },
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { stateDescription = description }
            .clickable(role = Role.Button) { onToggle() },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CLEARANCE_STATUS_GAP_DP.dp),
        ) {
            Icon(
                painter = painterResource(status.statusIcon()),
                contentDescription = null,
                tint = status.statusTint(),
                modifier = Modifier.size(CLEARANCE_STATUS_ICON_DP.dp),
            )
            Text(text = clearanceLabel(status))
            if (status != ClearanceStatus.Blocked) {
                Text(
                    text = CLEARANCE_STATUS_SEPARATOR,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = clearancePercentText(clearancePercent),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

internal fun ClearanceStatus.statusIcon() = when (this) {
    ClearanceStatus.Clear -> AppIcons.CheckCircle
    ClearanceStatus.Marginal, ClearanceStatus.PartialObstruction -> AppIcons.Warning
    ClearanceStatus.Blocked -> AppIcons.Block
}

internal fun ClearanceStatus.signalChromeRole(): SignalChromeRole = when (this) {
    ClearanceStatus.Clear -> SignalChromeRole.PRIMARY
    ClearanceStatus.Marginal, ClearanceStatus.PartialObstruction -> SignalChromeRole.TERTIARY
    ClearanceStatus.Blocked -> SignalChromeRole.ERROR
}

@Composable
private fun ClearanceStatus.statusTint(): Color = signalChromeRole().tint()

@Composable
private fun SegmentRow(segment: SegmentAnalysisResult) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PreferenceHubCardPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(RELAY_LEG_GAP_DP.dp),
    ) {
        PathHopChipRow(listOf(segment.startLabel, segment.endLabel))
        Text(
            text = clearanceLabel(segment.clearanceStatus),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = formatLosDistance(segment.distanceMeters),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun clearancePercentText(percent: Double): String = formatTemplate(
    stringResource(R.string.tools_line_of_sight_clearance_percent),
    listOf("${formatClearancePercent(percent)}%"),
)

private const val SUMMARY_LOSS_GAP = " "
private const val RELAY_LEG_GAP_DP = 8
private const val RELAY_TOTAL_SEPARATOR = ": "
private const val CLEARANCE_STATUS_ICON_DP = 20
private const val CLEARANCE_STATUS_GAP_DP = 6
private const val CLEARANCE_STATUS_SEPARATOR = "·"
private const val ASSUMPTIONS_ICON_GAP_DP = 6
private const val ASSUMPTIONS_ICON_DP = 18

@Composable
internal fun AnalyzeLosButton(isAnalyzing: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = !isAnalyzing,
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (isAnalyzing) {
            FilledButtonProgress()
            Text(stringResource(R.string.tools_line_of_sight_analyzing))
        } else {
            Icon(
                painter = painterResource(LOS_ANALYZE_ICON),
                contentDescription = null,
                modifier = Modifier.size(LOS_ANALYZE_ICON_DP.dp),
            )
            Spacer(Modifier.size(LOS_ANALYZE_ICON_GAP.dp))
            Text(stringResource(R.string.tools_line_of_sight_analyze))
        }
    }
}

@Composable
internal fun RfSettingsSection(viewModel: LineOfSightViewModel) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    PreferenceHubCard {
        val rfTitle = stringResource(R.string.tools_line_of_sight_rf_settings)
        var expanded by remember { mutableStateOf(false) }
        val description = stringResource(
            if (expanded) {
                R.string.android_chats_message_action_expanded
            } else {
                R.string.android_chats_message_action_collapsed
            },
        )
        ListItem(
            leadingContent = {
                Icon(
                    painter = painterResource(LOS_RF_SETTINGS_ICON),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(LOS_SECTION_ICON_DP.dp),
                )
            },
            trailingContent = {
                Icon(
                    painter = painterResource(if (expanded) AppIcons.KeyboardArrowUp else AppIcons.ExpandMore),
                    contentDescription = null,
                )
            },
            modifier = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) {
                    contentDescription = rfTitle
                    stateDescription = description
                }
                .clickable(role = Role.Button) { expanded = !expanded },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        ) { Text(rfTitle) }
        if (expanded) {
            Column(
                Modifier.padding(PreferenceHubCardPadding),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                var frequency by remember { mutableStateOf(LosNumericDraft.forValue(uiState.frequencyMHz)) }
                var frequencyFocused by remember { mutableStateOf(false) }
                val focusManager = LocalFocusManager.current
                val commitFrequency = {
                    viewModel.setFrequencyMHz(frequency.committed)
                    focusManager.clearFocus()
                }
                LaunchedEffect(uiState.frequencyMHz) { frequency = frequency.synced(uiState.frequencyMHz) }
                AppOutlinedTextField(
                    value = frequency.text,
                    onValueChange = { typed ->
                        val next = frequency.typed(typed) { it > 0 }
                        parseLosNumber(typed)?.takeIf { it > 0 }?.let(viewModel::setFrequencyMHz)
                        frequency = next
                    },
                    label = { Text(stringResource(R.string.tools_line_of_sight_frequency)) },
                    leadingIcon = {
                        Icon(
                            painter = painterResource(LOS_FREQUENCY_ICON),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    suffix = {
                        Text(stringResource(R.string.tools_line_of_sight_mhz))
                    },
                    trailingIcon = if (frequencyFocused) {
                        {
                            AppIconButton(
                                icon = LOS_FREQUENCY_COMMIT_ICON,
                                contentDescription = stringResource(R.string.localizable_common_save),
                                onClick = commitFrequency,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    } else {
                        null
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Decimal,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { commitFrequency() }),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { frequencyFocused = it.isFocused },
                )
                val selected = RefractionPreset.forKFactor(uiState.refractionK)
                val refractionLabel = stringResource(R.string.tools_line_of_sight_refraction)
                val presetLabels = mapOf(
                    RefractionPreset.NONE to stringResource(R.string.tools_line_of_sight_refraction_none),
                    RefractionPreset.STANDARD to stringResource(R.string.tools_line_of_sight_refraction_standard),
                    RefractionPreset.DUCTING to stringResource(R.string.tools_line_of_sight_refraction_ducting),
                )
                RadioOptionPicker(
                    label = refractionLabel,
                    selected = selected,
                    selectedLabel = presetLabels.getValue(selected),
                    selectedAccessibilityLabel = presetLabels.getValue(selected),
                    accessibilityHint = refractionLabel,
                    options = RefractionPreset.entries,
                    optionLabel = { presetLabels.getValue(it) },
                    optionAccessibilityLabel = { presetLabels.getValue(it) },
                    enabled = true,
                    onSelect = { viewModel.setRefractionK(it.kFactor) },
                    leadingIcon = LOS_REFRACTION_ICON,
                    labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun RepeaterSection(
    viewModel: LineOfSightViewModel,
    shareText: (String) -> Unit,
    showDragHint: Boolean,
    isEditing: Boolean,
    onToggleEdit: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val repeater = uiState.repeaterPoint
    if (repeater == null) {
        ListItem(
            leadingContent = {
                LosPointMarker(
                    label = TERRAIN_REPEATER_LABEL,
                    role = LOS_REPEATER_ROLE,
                    filled = true,
                    contentDescription = stringResource(R.string.tools_line_of_sight_repeater),
                )
            },
            trailingContent = {
                Icon(
                    painter = painterResource(LOS_ADD_REPEATER_ICON),
                    contentDescription = null,
                    tint = LOS_REPEATER_ROLE.tint(),
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    enabled = uiState.shouldShowRepeaterPlaceholder,
                    onClick = { viewModel.addRepeater() },
                ),
        ) { Text(stringResource(R.string.tools_line_of_sight_add_repeater)) }
    } else {
        Column(Modifier.fillMaxWidth()) {
            ListItem(
                supportingContent = {
                    Column {
                        Spacer(Modifier.height(LOS_POINT_NAME_GAP))
                        ElevationReadout(
                            groundElevation = repeater.groundElevation,
                            totalHeight = repeater.groundElevation?.let { it + repeater.additionalHeight },
                            elevationFetchFailed = repeater.elevationFetchFailed,
                        )
                    }
                },
                leadingContent = {
                    LosPointMarker(
                        label = TERRAIN_REPEATER_LABEL,
                        role = LOS_REPEATER_ROLE,
                        filled = true,
                        contentDescription = stringResource(R.string.tools_line_of_sight_repeater),
                    )
                },
                trailingContent = {
                    PointActionButtons(
                        pointLabel = stringResource(R.string.tools_line_of_sight_repeater_location),
                        coordinate = repeater.coordinate,
                        shareText = shareText,
                        isEditing = isEditing,
                        relocateEnabled = uiState.relocatingPoint == null ||
                            uiState.relocatingPoint == LosPointId.REPEATER,
                        onRelocate = {
                            viewModel.relocatingPoint =
                                if (uiState.relocatingPoint == LosPointId.REPEATER) {
                                    null
                                } else {
                                    LosPointId.REPEATER
                                }
                        },
                        onToggleEdit = onToggleEdit,
                        onClear = { viewModel.clearRepeater() },
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.tools_line_of_sight_repeater),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (showDragHint && repeater.isOnPath) {
                Text(
                    text = stringResource(R.string.tools_line_of_sight_drag_to_adjust),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            if (isEditing) {
                AdditionalHeightStepper(
                    meters = repeater.additionalHeight,
                    groundElevation = repeater.groundElevation,
                    onChange = { viewModel.updateRepeaterHeight(it) },
                    elevationFetchFailed = repeater.elevationFetchFailed,
                )
            }
        }
    }
}

internal val LOS_RF_SETTINGS_ICON get() = AppIcons.CellTower

internal val LOS_REFRACTION_ICON get() = AppIcons.Public

internal val LOS_ADD_REPEATER_ICON get() = AppIcons.AddCircle

internal val LOS_ANALYZE_ICON get() = AppIcons.GraphicEq
private const val LOS_ANALYZE_ICON_DP = 18
private const val LOS_ANALYZE_ICON_GAP = 8

internal val LOS_FREQUENCY_ICON get() = AppIcons.CellTower

internal val LOS_FREQUENCY_COMMIT_ICON get() = AppIcons.CheckCircle

@Composable
internal fun FresnelTerrainChart(
    samples: List<ProfileSample>,
    terrainColor: Color,
    losColor: Color,
    fresnelColor: Color,
    obstructedColor: Color,
    repeaterPathFraction: Double? = null,
    junctionDistanceMeters: Double? = null,
    onRepeaterDrag: ((Double) -> Unit)? = null,
    showDragHint: Boolean = false,
) {
    if (samples.size < 2) {
        LosEmptyState()
        return
    }
    val maxDist = (samples.last().x - samples.first().x).coerceAtLeast(1.0)
    val originX = samples.first().x
    val minE = samples.minOf { minOf(it.yTerrain, it.yBottom) } - ELEV_PAD_M
    val maxE = samples.maxOf { maxOf(it.yTerrain, it.yTop) } + ELEV_PAD_M
    val elevSpan = (maxE - minE).coerceAtLeast(1.0)
    val dragHint = stringResource(R.string.tools_line_of_sight_drag_to_adjust)
    val junctionColor = MaterialTheme.colorScheme.onSurface.copy(alpha = JUNCTION_SEPARATOR_ALPHA)
    val endpointAColor = LOS_ENDPOINT_A_ROLE.tint()
    val endpointBColor = LOS_ENDPOINT_B_ROLE.tint()
    val repeaterColor = LOS_REPEATER_ROLE.tint()
    val endpointAOn = LOS_ENDPOINT_A_ROLE.onTint()
    val endpointBOn = LOS_ENDPOINT_B_ROLE.onTint()
    val repeaterOn = LOS_REPEATER_ROLE.onTint()
    val axisLabelColor = MaterialTheme.colorScheme.onSurfaceVariant
    val terrainFillColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val gridLineColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = GRID_LINE_ALPHA)
    val yStep = terrainNiceStep(elevSpan, TERRAIN_Y_TARGET_DIVISIONS)
    val xStep = terrainNiceStep(maxDist, TERRAIN_X_TARGET_DIVISIONS)
    val yTicks = remember(minE, maxE, yStep) { terrainTickValues(minE, maxE, yStep) }
    val xTicks = remember(originX, maxDist, xStep) { terrainTickValues(originX, originX + maxDist, xStep) }
    val fresnelOutlines = remember(samples) { fresnelBandOutlines(samples) }
    val obstructedSamples = remember(samples) { obstructedProfileSamples(samples) }
    val textMeasurer = rememberTextMeasurer()
    val endpointLabelStyle = remember(endpointAOn) {
        TextStyle(color = endpointAOn, fontSize = ENDPOINT_LABEL_SP.sp, fontWeight = FontWeight.Bold)
    }
    val endpointBLabelStyle = remember(endpointBOn) {
        TextStyle(color = endpointBOn, fontSize = ENDPOINT_LABEL_SP.sp, fontWeight = FontWeight.Bold)
    }
    val repeaterLabelStyle = remember(repeaterOn) {
        TextStyle(color = repeaterOn, fontSize = REPEATER_LABEL_SP.sp, fontWeight = FontWeight.Bold)
    }
    val axisLabelStyle = remember(axisLabelColor) {
        TextStyle(color = axisLabelColor, fontSize = AXIS_LABEL_SP.sp)
    }
    val labelA = remember(textMeasurer, endpointLabelStyle) {
        textMeasurer.measure(TERRAIN_ENDPOINT_A, endpointLabelStyle)
    }
    val labelB = remember(textMeasurer, endpointBLabelStyle) {
        textMeasurer.measure(TERRAIN_ENDPOINT_B, endpointBLabelStyle)
    }
    val labelR = remember(textMeasurer, repeaterLabelStyle) {
        textMeasurer.measure(TERRAIN_REPEATER_LABEL, repeaterLabelStyle)
    }
    val yTickLayouts = remember(textMeasurer, axisLabelStyle, yTicks) {
        yTicks.mapIndexed { index, y ->
            textMeasurer.measure(terrainElevationTickLabel(y, index == yTicks.lastIndex), axisLabelStyle)
        }
    }
    val xTickLayouts = remember(textMeasurer, axisLabelStyle, xTicks, xStep) {
        xTicks.mapIndexed { index, x ->
            textMeasurer.measure(terrainDistanceTickLabel(x, xStep, index == xTicks.lastIndex), axisLabelStyle)
        }
    }
    val density = LocalDensity.current
    val gridPathEffect = remember(density) {
        with(density) { PathEffect.dashPathEffect(floatArrayOf(GRID_DASH_ON.dp.toPx(), GRID_DASH_OFF.dp.toPx())) }
    }
    val junctionPathEffect = remember(density) {
        with(density) {
            PathEffect.dashPathEffect(floatArrayOf(JUNCTION_DASH_ON.dp.toPx(), JUNCTION_DASH_OFF.dp.toPx()))
        }
    }
    val terrainStroke = remember(density) {
        Stroke(width = with(density) { TERRAIN_STROKE_DP.toPx() })
    }
    val losStroke = remember(density) {
        Stroke(width = with(density) { LOS_STROKE_DP.toPx() })
    }
    val fresnelBandPath = remember { Path() }
    val terrainPath = remember { Path() }
    val terrainFillPath = remember { Path() }
    val losPath = remember { Path() }
    val currentOnRepeaterDrag by rememberUpdatedState(onRepeaterDrag)
    val dragModifier = if (onRepeaterDrag != null) {
        Modifier
            .pointerInput(Unit) {
                detectDragGestures { change, _ ->
                    val padL = CHART_PAD_LEADING_DP.dp.toPx()
                    val plotW = size.width - padL - CHART_PAD_TRAILING_DP.dp.toPx()
                    change.consume()
                    currentOnRepeaterDrag?.invoke(pathFractionFromChartX(change.position.x - padL, plotW))
                }
            }
            .semantics { contentDescription = dragHint }
    } else {
        Modifier
    }

    Box(
        Modifier
            .fillMaxWidth()
            .height(PROFILE_HEIGHT_DP.dp),
    ) {
        Canvas(Modifier.fillMaxSize().then(dragModifier)) {
            val padL = CHART_PAD_LEADING_DP.dp.toPx()
            val padT = CHART_PAD_TOP_DP.dp.toPx()
            val padR = CHART_PAD_TRAILING_DP.dp.toPx()
            val padB = CHART_PAD_BOTTOM_DP.dp.toPx()
            val plotW = (size.width - padL - padR).coerceAtLeast(1f)
            val plotH = (size.height - padT - padB).coerceAtLeast(1f)
            val gridStrokePx = GRID_STROKE_DP.toPx()
            val yLabelGapPx = AXIS_Y_LABEL_GAP_DP.toPx()
            val xLabelGapPx = AXIS_X_LABEL_GAP_DP.toPx()
            val obstructedStrokePx = OBSTRUCTED_STROKE_DP.toPx()
            val repeaterStemStrokePx = REPEATER_STEM_STROKE_DP.toPx()
            val junctionStrokePx = JUNCTION_SEPARATOR_STROKE_DP.toPx()
            fun xAt(x: Double): Float = padL + ((x - originX) / maxDist * plotW).toFloat()
            fun yAt(e: Double): Float = padT + plotH - ((e - minE) / elevSpan * plotH).toFloat()

            yTicks.forEachIndexed { index, y ->
                val gy = yAt(y)
                drawLine(
                    color = gridLineColor,
                    start = Offset(padL, gy),
                    end = Offset(padL + plotW, gy),
                    strokeWidth = gridStrokePx,
                    pathEffect = gridPathEffect,
                )
                val layout = yTickLayouts[index]
                drawText(
                    layout,
                    topLeft = Offset(
                        padL - yLabelGapPx - layout.size.width,
                        gy - layout.size.height / 2f,
                    ),
                )
            }
            val plotBottom = padT + plotH
            xTicks.forEachIndexed { index, x ->
                val layout = xTickLayouts[index]
                drawText(
                    layout,
                    topLeft = Offset(
                        xAt(x) - layout.size.width / 2f,
                        plotBottom + xLabelGapPx,
                    ),
                )
            }

            fresnelOutlines.forEach { outline ->
                val vertices = outline.vertices
                if (vertices.isNotEmpty()) {
                    fresnelBandPath.reset()
                    fresnelBandPath.moveTo(xAt(vertices[0].x), yAt(vertices[0].elevation))
                    for (index in 1 until vertices.size) {
                        val vertex = vertices[index]
                        fresnelBandPath.lineTo(xAt(vertex.x), yAt(vertex.elevation))
                    }
                    fresnelBandPath.close()
                    drawPath(fresnelBandPath, color = fresnelColor.copy(alpha = outline.band.fillAlpha))
                }
            }

            obstructedSamples.forEach { sample ->
                val x = xAt(sample.x)
                drawLine(
                    color = obstructedColor,
                    start = Offset(x, yAt(sample.yTerrain)),
                    end = Offset(x, yAt(sample.yBottom60)),
                    strokeWidth = obstructedStrokePx,
                )
            }

            terrainPath.reset()
            losPath.reset()
            terrainPath.moveTo(xAt(samples[0].x), yAt(samples[0].yTerrain))
            losPath.moveTo(xAt(samples[0].x), yAt(samples[0].yLos))
            for (index in 1 until samples.size) {
                val sample = samples[index]
                val sx = xAt(sample.x)
                terrainPath.lineTo(sx, yAt(sample.yTerrain))
                losPath.lineTo(sx, yAt(sample.yLos))
            }
            terrainFillPath.reset()
            terrainFillPath.addPath(terrainPath)
            terrainFillPath.lineTo(xAt(samples.last().x), plotBottom)
            terrainFillPath.lineTo(xAt(samples.first().x), plotBottom)
            terrainFillPath.close()
            drawPath(terrainFillPath, color = terrainFillColor)
            drawPath(terrainPath, color = terrainColor, style = terrainStroke)
            drawPath(losPath, color = losColor, style = losStroke)

            terrainProfileEndpointSamples(samples)?.let { (sampleA, sampleB) ->
                val endpointRadius = ENDPOINT_MARKER_RADIUS_DP.dp.toPx()
                val centerA = Offset(xAt(sampleA.x), yAt(sampleA.yLos))
                val centerB = Offset(xAt(sampleB.x), yAt(sampleB.yLos))
                drawCircle(endpointAColor, radius = endpointRadius, center = centerA)
                drawCircle(endpointBColor, radius = endpointRadius, center = centerB)
                drawText(labelA, topLeft = centeredTextTopLeft(centerA, labelA.size.width, labelA.size.height))
                drawText(labelB, topLeft = centeredTextTopLeft(centerB, labelB.size.width, labelB.size.height))
            }

            if (junctionDistanceMeters != null) {
                val jx = xAt(junctionDistanceMeters)
                drawLine(
                    color = junctionColor,
                    start = Offset(jx, padT),
                    end = Offset(jx, plotBottom),
                    strokeWidth = junctionStrokePx,
                    pathEffect = junctionPathEffect,
                )
            }

            if (repeaterPathFraction != null) {
                val sample = interpolateProfileAtFraction(samples, repeaterPathFraction) ?: return@Canvas
                val mx = xAt(sample.x)
                drawLine(
                    color = repeaterColor,
                    start = Offset(mx, yAt(sample.yTerrain)),
                    end = Offset(mx, yAt(sample.yLos)),
                    strokeWidth = repeaterStemStrokePx,
                )
                val repeaterY = yAt(sample.yLos)
                val repeaterCenter = Offset(mx, repeaterY)
                drawCircle(
                    color = repeaterColor,
                    radius = REPEATER_MARKER_RADIUS_DP.dp.toPx(),
                    center = repeaterCenter,
                )
                drawText(
                    labelR,
                    topLeft = centeredTextTopLeft(repeaterCenter, labelR.size.width, labelR.size.height),
                )
            }
        }
    }
    fresnelRepeaterSlider(onRepeaterDrag, repeaterPathFraction)?.let { slider ->
        val repeaterPosition = stringResource(R.string.android_tools_line_of_sight_repeater_position)
        val minFraction = PATH_FRACTION_MIN.toFloat()
        val maxFraction = PATH_FRACTION_MAX.toFloat()
        val clampedFraction = slider.fraction.toFloat().coerceIn(minFraction, maxFraction)
        var pendingFraction by remember { mutableStateOf<Float?>(null) }
        val latestOnDrag by rememberUpdatedState(slider.onDrag)
        LaunchedEffect(pendingFraction) {
            val target = pendingFraction ?: return@LaunchedEffect
            delay(REPEATER_SLIDER_DEBOUNCE_MS)
            latestOnDrag(target.toDouble())
            pendingFraction = null
        }
        Slider(
            value = pendingFraction ?: clampedFraction,
            onValueChange = { next ->
                pendingFraction = next.coerceIn(minFraction, maxFraction)
            },
            onValueChangeFinished = {
                pendingFraction?.let { target ->
                    pendingFraction = null
                    latestOnDrag(target.toDouble())
                }
            },
            valueRange = minFraction..maxFraction,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = repeaterPosition },
        )
        if (showDragHint) {
            Text(
                text = dragHint,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
    Text(
        text = stringResource(R.string.tools_line_of_sight_elevation_attribution),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private val FresnelBand.fillAlpha: Float
    get() = when (this) {
        FresnelBand.OUTER -> 0.25f
        FresnelBand.INNER -> 0.5f
    }

private fun centeredTextTopLeft(center: Offset, width: Int, height: Int): Offset = Offset(
    center.x - width / 2f,
    center.y - height / 2f,
)

private const val PROFILE_HEIGHT_DP = 200

private const val CHART_PAD_TOP_DP = 24
private const val CHART_PAD_LEADING_DP = 45
private const val CHART_PAD_BOTTOM_DP = 28
private const val REPEATER_SLIDER_DEBOUNCE_MS = 50L
private const val CHART_PAD_TRAILING_DP = 16
private const val TERRAIN_Y_TARGET_DIVISIONS = 4
private const val TERRAIN_X_TARGET_DIVISIONS = 5
private const val AXIS_LABEL_SP = 9
private val AXIS_Y_LABEL_GAP_DP = 8.dp
private val AXIS_X_LABEL_GAP_DP = 10.dp
internal const val FRESNEL_OBSTRUCTED_ALPHA = 0.7f
private val GRID_STROKE_DP = 0.5.dp
private const val GRID_DASH_ON = 4f
private const val GRID_DASH_OFF = 4f
private const val GRID_LINE_ALPHA = 0.45f
private val OBSTRUCTED_STROKE_DP = 2.dp
private val TERRAIN_STROKE_DP = 3.dp
private val LOS_STROKE_DP = 3.dp
private val REPEATER_STEM_STROKE_DP = 2.dp
private const val REPEATER_MARKER_RADIUS_DP = 16
private const val ENDPOINT_MARKER_RADIUS_DP = 6
private const val ENDPOINT_LABEL_SP = 8
private const val REPEATER_LABEL_SP = 11
internal const val TERRAIN_ENDPOINT_A = "A"
internal const val TERRAIN_ENDPOINT_B = "B"
internal const val TERRAIN_REPEATER_LABEL = "R"
internal val LOS_ENDPOINT_A_ROLE = SignalChromeRole.PRIMARY
internal val LOS_ENDPOINT_B_ROLE = SignalChromeRole.TERTIARY
internal val LOS_REPEATER_ROLE = SignalChromeRole.SECONDARY
internal val LOS_FRESNEL_CLEAR_ROLE = SignalChromeRole.TERTIARY
internal val LOS_FRESNEL_OBSTRUCTED_ROLE = SignalChromeRole.ERROR
private const val JUNCTION_SEPARATOR_ALPHA = 0.35f
private val JUNCTION_SEPARATOR_STROKE_DP = 1.5.dp
private const val JUNCTION_DASH_ON = 6f
private const val JUNCTION_DASH_OFF = 4f
private const val ELEV_PAD_M = 5.0

@Composable
private fun LosEmptyState() {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(LOS_EMPTY_STATE_GAP, Alignment.CenterVertically),
        modifier = Modifier
            .fillMaxWidth()
            .height(PROFILE_HEIGHT_DP.dp)
            .padding(LOS_EMPTY_STATE_PADDING),
    ) {
        Icon(
            painter = painterResource(LOS_EMPTY_CHART_ICON),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(LOS_EMPTY_CHART_ICON_DP.dp),
        )
        Text(
            text = stringResource(R.string.tools_line_of_sight_no_data),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Text(
            text = stringResource(R.string.tools_line_of_sight_select_two_points),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

private val LOS_EMPTY_STATE_GAP = 8.dp
private val LOS_EMPTY_STATE_PADDING = 24.dp
internal val LOS_SECTION_ICON_GAP = 6.dp
internal const val LOS_SECTION_ICON_DP = 18
private const val LOS_EMPTY_CHART_ICON_DP = 48

internal val LOS_EMPTY_CHART_ICON get() = AppIcons.ShowChart

@Composable
internal fun IndirectRouteCaption(offPath: Boolean) {
    if (!offPath) return
    Text(
        text = stringResource(R.string.tools_line_of_sight_indirect_route),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun TerrainProfileHeader(title: String, refractionK: Double) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PreferenceHubCardPadding, vertical = TERRAIN_HEADER_VERTICAL_PADDING),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(LOS_SECTION_ICON_GAP),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.weight(1f))
        Icon(
            painter = painterResource(LOS_EARTH_CURVATURE_ICON),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(LOS_SECTION_ICON_DP.dp),
        )
        Text(
            text = stringResource(
                R.string.tools_line_of_sight_earth_curvature,
                formatKFactor(refractionK),
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun TerrainProfileLegend(showRepeater: Boolean = false) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(LEGEND_ITEM_GAP),
    ) {
        LegendItem(MaterialTheme.colorScheme.outline, stringResource(R.string.tools_line_of_sight_legend_terrain))
        LegendItem(MaterialTheme.colorScheme.onSurface, stringResource(R.string.tools_line_of_sight_legend_los))
        LegendItem(
            LOS_FRESNEL_CLEAR_ROLE.tint().copy(alpha = FRESNEL_OUTER_ALPHA),
            stringResource(R.string.tools_line_of_sight_legend_clear),
        )
        LegendItem(
            LOS_FRESNEL_OBSTRUCTED_ROLE.tint().copy(alpha = FRESNEL_OBSTRUCTED_ALPHA),
            stringResource(R.string.tools_line_of_sight_legend_obstructed),
        )
        if (showRepeater) {
            LegendItem(LOS_REPEATER_ROLE.tint(), stringResource(R.string.tools_line_of_sight_repeater))
        }
    }
}

@Composable
private fun LegendItem(color: Color, label: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(LEGEND_SWATCH_GAP),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(LEGEND_SWATCH_SIZE).clip(CircleShape).background(color))
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private val TERRAIN_HEADER_VERTICAL_PADDING = 8.dp
private val LEGEND_ITEM_GAP = 16.dp
private val LEGEND_SWATCH_GAP = 4.dp
private val LEGEND_SWATCH_SIZE = 8.dp
private const val FRESNEL_OUTER_ALPHA = 0.25f

internal val LOS_EARTH_CURVATURE_ICON get() = AppIcons.Public
