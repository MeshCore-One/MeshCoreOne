@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package one.meshcore.map.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import one.meshcore.backup.ContactDto
import one.meshcore.contact.DEFAULT_HASH_SIZE
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.contact.hasLocation
import one.meshcore.contact.idPrefixHex
import one.meshcore.contact.relativeAgeLabel
import one.meshcore.contact.ui.kindLabel
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.MaidenheadLocator
import one.meshcore.map.MapDuration
import one.meshcore.map.MapDurationUnit
import one.meshcore.map.MapFilterHost
import one.meshcore.map.MapFilterState
import one.meshcore.map.MapHopRange
import one.meshcore.map.MapLastHeardRange
import one.meshcore.map.activeAdvancedDimensions
import one.meshcore.map.formatCoordinatePair
import one.meshcore.map.formatFixed6
import one.meshcore.map.resetAdvanced
import one.meshcore.model.ContactType
import one.meshcore.model.toUppercaseHex
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.ExpressiveSheetContent
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.icons.CloseIconButton
import one.meshcore.ui.menu.McActionSheet
import one.meshcore.ui.menu.McActionSheetDivider
import one.meshcore.ui.menu.McActionSheetHeader
import one.meshcore.ui.menu.McActionSheetItem
import one.meshcore.ui.menu.McMenuRole

@Composable
fun DiscoveredNodeCalloutSheet(
    node: DiscoveredNodeRecord,
    isAdding: Boolean,
    hashSize: Int = DEFAULT_HASH_SIZE,
    onDismiss: () -> Unit,
    onDetails: () -> Unit,
    onAdd: () -> Unit,
) {
    val discoveredLabel = stringResource(R.string.map_callout_discovered)
    val discoveredA11y = stringResource(R.string.map_pin_accessibility_discovered)
    val kind = node.contactType.kindLabel()
    val actionHint = node.name
    McActionSheet(
        onDismiss = onDismiss,
        title = node.name,
    ) {
        McActionSheetHeader {
            Text(
                text = "$kind, $discoveredLabel",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics {
                    contentDescription = discoveredCalloutHeadlineContentDescription(
                        discoveredLabel = discoveredLabel,
                        name = node.name,
                    )
                },
            )
            Text(
                text = node.idPrefixHex(hashSize),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics {
                    contentDescription = "$kind, $discoveredA11y"
                },
            )
        }
        McActionSheetItem(
            text = stringResource(R.string.map_callout_details),
            leadingIcon = AppIcons.Info,
            stateDescription = actionHint,
            onClick = onDetails,
        )
        McActionSheetItem(
            text = stringResource(R.string.map_callout_add),
            leadingIcon = AppIcons.PersonAdd,
            stateDescription = actionHint,
            enabled = !isAdding,
            onClick = onAdd,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiscoveredNodeDetailSheet(
    node: DiscoveredNodeRecord,
    isAdding: Boolean,
    nowEpochSeconds: Long,
    onDismiss: () -> Unit,
    onAdd: () -> Unit,
) {
    McModalBottomSheet(onDismiss = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(top = 8.dp, bottom = 24.dp),
        ) {
            Text(
                text = stringResource(R.string.map_discovered_detail_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding, vertical = 8.dp),
            )
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PreferenceHubSegmentedGroup(
                    title = stringResource(R.string.map_detail_section_contact_info),
                ) {
                    row {
                        val nameFigure = node.name
                        ListItem(
                            trailingContent = {
                                Text(
                                    text = nameFigure,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(text = stringResource(R.string.map_detail_name))
                        }
                    }
                    row {
                        val typeLabel = node.contactType.kindLabel()
                        ListItem(
                            trailingContent = {
                                Text(
                                    text = typeLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(text = stringResource(R.string.map_detail_type))
                        }
                    }
                    row {
                        val discoveredFigure = stringResource(R.string.map_pin_accessibility_discovered)
                        ListItem(
                            trailingContent = {
                                Text(
                                    text = discoveredFigure,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(text = stringResource(R.string.map_callout_discovered))
                        }
                    }
                    row {
                        val lastAdvertFigure = relativeAgeLabel(node.lastHeardEpochSeconds, nowEpochSeconds)
                        ListItem(
                            trailingContent = {
                                Text(
                                    text = lastAdvertFigure,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(text = stringResource(R.string.map_detail_last_advert))
                        }
                    }
                    row {
                        ListItem(
                            supportingContent = {
                                Text(
                                    text = node.publicKey.toUppercaseHex(),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(R.string.map_detail_public_key),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (node.hasLocation) {
                    PreferenceHubSegmentedGroup(
                        title = stringResource(R.string.map_detail_section_location),
                    ) {
                        row {
                            val latitudeFigure = formatFixed6(node.latitude)
                            ListItem(
                                trailingContent = {
                                    Text(
                                        text = latitudeFigure,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(text = stringResource(R.string.map_detail_latitude))
                            }
                        }
                        row {
                            val longitudeFigure = formatFixed6(node.longitude)
                            ListItem(
                                trailingContent = {
                                    Text(
                                        text = longitudeFigure,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(text = stringResource(R.string.map_detail_longitude))
                            }
                        }
                        MaidenheadLocator.encode(
                            node.latitude,
                            node.longitude,
                            MaidenheadLocator.Precision.SUBSQUARE,
                        )?.let { square ->
                            row {
                                MaidenheadGridSquareRow(square = square)
                            }
                        }
                    }
                }
            }
            Button(
                onClick = onAdd,
                enabled = !isAdding,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubHorizontalPadding),
            ) {
                Text(stringResource(R.string.map_discovered_detail_add))
            }
        }
    }
}

@Composable
private fun kindLabel(contactType: ContactType): String = when (contactType) {
    ContactType.CHAT -> stringResource(R.string.map_callout_node_kind_contact)
    ContactType.REPEATER -> stringResource(R.string.map_callout_node_kind_repeater)
    ContactType.ROOM -> stringResource(R.string.map_callout_node_kind_room)
    ContactType.SENSOR -> stringResource(R.string.map_callout_node_kind_sensor)
}

@Composable
internal fun ContactCalloutSheet(
    contact: ContactDto,
    hashSize: Int,
    onDismiss: () -> Unit,
    onDetails: () -> Unit,
    onMessage: () -> Unit,
) {
    val kindLabel = kindLabel(contact.contactType)
    McActionSheet(
        onDismiss = onDismiss,
        title = contact.displayName,
    ) {
        McActionSheetHeader {
            Text(
                text = kindLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = contact.idPrefixHex(hashSize),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { hideFromAccessibility() },
            )
        }
        McActionSheetItem(
            text = stringResource(R.string.map_callout_details),
            leadingIcon = AppIcons.Info,
            onClick = onDetails,
        )
        if (contact.contactType == ContactType.CHAT) {
            McActionSheetItem(
                text = stringResource(R.string.map_callout_message),
                leadingIcon = AppIcons.Chat,
                onClick = onMessage,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DroppedPinCalloutSheet(
    coordinate: LatLng,
    onDismiss: () -> Unit,
    onCopy: () -> Unit,
    onOpenInMaps: () -> Unit,
    onClear: () -> Unit,
) {
    val coords = formatCoordinatePair(coordinate.latitude, coordinate.longitude)
    McActionSheet(
        onDismiss = onDismiss,
        title = stringResource(R.string.tools_line_of_sight_dropped_pin),
    ) {
        McActionSheetHeader {
            Text(
                text = coords,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        McActionSheetItem(
            text = stringResource(R.string.tools_line_of_sight_copy_coordinates),
            leadingIcon = AppIcons.ContentCopy,
            onClick = onCopy,
        )
        McActionSheetItem(
            text = stringResource(R.string.contacts_detail_open_in_maps),
            leadingIcon = AppIcons.Map,
            onClick = onOpenInMaps,
        )
        McActionSheetDivider()
        McActionSheetItem(
            text = stringResource(R.string.contacts_trace_map_clear),
            leadingIcon = AppIcons.Delete,
            role = McMenuRole.Destructive,
            onClick = onClear,
        )
    }
}

private val FILTER_SHEET_PADDING = 16.dp
private val FILTER_SECTION_GAP = 12.dp
private val FILTER_PRESET_GAP = 8.dp

@Composable
internal fun MapAdvancedFiltersSheet(
    filter: MapFilterState,
    onChange: (MapFilterState) -> Unit,
    onDismiss: () -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val dismiss = {
        focusManager.clearFocus()
        onDismiss()
    }
    McModalBottomSheet(onDismiss = dismiss) { sheetDismiss ->
        ExpressiveSheetContent(Modifier.fillMaxWidth().imePadding()) {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(
                    rememberScrollState(),
                ).padding(FILTER_SHEET_PADDING),
                verticalArrangement = Arrangement.spacedBy(FILTER_SECTION_GAP),
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.map_filters_title), style = MaterialTheme.typography.titleLarge)
                    CloseIconButton(
                        onClick = sheetDismiss::dismiss,
                        contentDescription = stringResource(R.string.android_localizable_common_close),
                    )
                }
                TextButton(
                    onClick = {
                        focusManager.clearFocus()
                        onChange(filter.resetAdvanced())
                    },
                    enabled = filter.activeAdvancedDimensions(MapFilterHost.MAIN_MAP).isNotEmpty(),
                ) { Text(stringResource(R.string.map_filters_reset)) }
                MapLastHeardFields(filter.lastHeard) { onChange(filter.copy(lastHeard = it)) }
                HorizontalDivider()
                MapHopFields(filter.hops) { onChange(filter.copy(hops = it)) }
            }
        }
    }
}

@Composable
private fun MapLastHeardFields(range: MapLastHeardRange, onChange: (MapLastHeardRange) -> Unit) {
    Text(stringResource(R.string.map_filters_last_heard_header), style = MaterialTheme.typography.titleMedium)
    MapFilterPresets(MapLastHeardRange.PRESETS, range, label = {
        it.maxAge?.compactLabel() ?: stringResource(R.string.map_filters_last_heard_any_time)
    }, onChange)
    MapDurationBoundField(stringResource(R.string.map_filters_minimum), range.minAge) {
        onChange(range.withMinAge(it))
    }
    MapDurationBoundField(stringResource(R.string.map_filters_maximum), range.maxAge) {
        onChange(range.withMaxAge(it))
    }
    Text(range.label(summary = true), style = MaterialTheme.typography.bodyMedium)
    Text(
        stringResource(R.string.map_filters_last_heard_explanation),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun MapHopFields(range: MapHopRange, onChange: (MapHopRange) -> Unit) {
    Text(stringResource(R.string.map_filters_hops_header), style = MaterialTheme.typography.titleMedium)
    MapFilterPresets(MapHopRange.PRESETS, range, { it.presetLabel() }, onChange)
    MapIntegerBoundField(
        label = stringResource(R.string.map_filters_minimum),
        value = range.min,
        range = MapHopRange.HOP_DOMAIN,
        onCommit = { onChange(range.withMin(it ?: MapHopRange.HOP_DOMAIN.first)) },
        modifier = Modifier.fillMaxWidth(),
    )
    MapIntegerBoundField(
        label = stringResource(R.string.map_filters_maximum),
        value = range.max,
        range = MapHopRange.HOP_DOMAIN,
        onCommit = { onChange(range.withMax(it)) },
        modifier = Modifier.fillMaxWidth(),
    )
    Text(range.label(summary = true), style = MaterialTheme.typography.bodyMedium)
    Text(
        stringResource(R.string.map_filters_hops_explanation),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun <T> MapFilterPresets(
    values: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onChange: (T) -> Unit,
) {
    val presetsLabel = stringResource(R.string.map_filters_presets)
    val focusManager = LocalFocusManager.current
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).semantics {
            contentDescription =
                presetsLabel
        },
        horizontalArrangement = Arrangement.spacedBy(FILTER_PRESET_GAP),
    ) {
        values.forEach { preset ->
            FilterChip(
                selected = preset == selected,
                onClick = {
                    focusManager.clearFocus()
                    onChange(preset)
                },
                label = { Text(label(preset)) },
            )
        }
    }
}

private val BOUND_FIELD_GAP = 8.dp

@Composable
internal fun MapIntegerBoundField(
    label: String,
    value: Int?,
    range: IntRange,
    onCommit: (Int?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var text by remember(value) { mutableStateOf(value?.toString().orEmpty()) }
    var focused by remember { mutableStateOf(false) }
    val commit by rememberUpdatedState(onCommit)
    val currentText by rememberUpdatedState(text)
    val focusManager = LocalFocusManager.current
    val commitText = {
        val parsed = text.toIntOrNull()?.coerceIn(range)
        commit(parsed)
        text = parsed?.toString().orEmpty()
    }
    DisposableEffect(Unit) {
        onDispose {
            if (focused) commit(currentText.toIntOrNull()?.coerceIn(range))
        }
    }
    AppOutlinedTextField(
        value = text,
        onValueChange = { next -> text = mapBoundDigits(next, range) },
        label = { Text(label) },
        placeholder = { Text(stringResource(R.string.map_filters_no_limit)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = {
            commitText()
            focusManager.clearFocus()
        }),
        singleLine = true,
        modifier = modifier.onFocusChanged {
            if (focused && !it.isFocused) commitText()
            focused = it.isFocused
        },
    )
}

internal fun mapBoundDigits(text: String, range: IntRange): String =
    text.filter { it in '0'..'9' }.take(range.last.toString().length)

@Composable
internal fun MapDurationBoundField(label: String, value: MapDuration?, onCommit: (MapDuration?) -> Unit) {
    var unit by remember { mutableStateOf(value?.unit ?: MapDurationUnit.HOURS) }
    LaunchedEffect(value?.unit) { value?.unit?.let { unit = it } }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(BOUND_FIELD_GAP),
    ) {
        MapIntegerBoundField(
            label = label,
            value = value?.value,
            range = MapDuration.VALUE_RANGE,
            onCommit = { onCommit(it?.let { number -> MapDuration(number, unit) }) },
            modifier = Modifier.weight(1f),
        )
        MapDurationUnitPicker(unit) { next ->
            unit = next
            value?.let { onCommit(MapDuration(it.value, next)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MapDurationUnitPicker(unit: MapDurationUnit, onChange: (MapDurationUnit) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val unitLabel = stringResource(R.string.map_filters_last_heard_unit_label)
    val selectedLabel = unit.label()
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = !expanded },
    ) {
        AppOutlinedTextField(
            value = selectedLabel,
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .width(UNIT_PICKER_WIDTH)
                .semantics { contentDescription = "$unitLabel: $selectedLabel" },
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            MapDurationUnit.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label()) },
                    onClick = {
                        expanded = false
                        onChange(option)
                    },
                )
            }
        }
    }
}

private val UNIT_PICKER_WIDTH = 136.dp

@Composable
internal fun MapDurationUnit.label(): String = stringResource(
    when (this) {
        MapDurationUnit.MINUTES -> R.string.map_filters_last_heard_unit_minutes
        MapDurationUnit.HOURS -> R.string.map_filters_last_heard_unit_hours
        MapDurationUnit.DAYS -> R.string.map_filters_last_heard_unit_days
    },
)

@Composable
internal fun MapDuration.compactLabel(): String = stringResource(
    when (unit) {
        MapDurationUnit.MINUTES -> R.string.android_relative_age_minutes
        MapDurationUnit.HOURS -> R.string.android_relative_age_hours
        MapDurationUnit.DAYS -> R.string.android_relative_age_days
    },
    value,
)

@Composable
internal fun MapLastHeardRange.label(summary: Boolean = false): String {
    val lower = minAge
    val upper = maxAge
    return when {
        lower != null && upper != null -> stringResource(
            if (summary) {
                R.string.map_filters_last_heard_summary_between
            } else {
                R.string.map_filters_last_heard_chip_between
            },
            lower.compactLabel(),
            upper.compactLabel(),
        )
        lower != null -> stringResource(
            if (summary) {
                R.string.map_filters_last_heard_summary_older_than
            } else {
                R.string.map_filters_last_heard_chip_older_than
            },
            lower.compactLabel(),
        )
        upper != null -> stringResource(
            if (summary) {
                R.string.map_filters_last_heard_summary_within
            } else {
                R.string.map_filters_last_heard_chip_within
            },
            upper.compactLabel(),
        )
        else -> stringResource(
            if (summary) R.string.map_filters_last_heard_summary_any else R.string.map_filters_last_heard_any_time,
        )
    }
}

@Composable
internal fun MapHopRange.label(summary: Boolean = false): String {
    val upper = max
    return when {
        this == MapHopRange.DIRECT -> stringResource(
            if (summary) R.string.map_filters_hops_summary_direct else R.string.map_filters_hops_chip_direct,
        )
        upper == min -> stringResource(
            if (summary) R.string.map_filters_hops_summary_exactly else R.string.map_filters_hops_chip_exactly,
            min,
        )
        min == MapHopRange.HOP_DOMAIN.first && upper != null -> stringResource(
            if (summary) R.string.map_filters_hops_summary_at_most else R.string.map_filters_hops_chip_at_most,
            upper,
        )
        upper != null -> stringResource(
            if (summary) R.string.map_filters_hops_summary_between else R.string.map_filters_hops_chip_between,
            min,
            upper,
        )
        isActive -> stringResource(
            if (summary) R.string.map_filters_hops_summary_at_least else R.string.map_filters_hops_chip_at_least,
            min,
        )
        else -> stringResource(
            if (summary) R.string.map_filters_hops_summary_any else R.string.map_filters_hops_any,
        )
    }
}

@Composable
internal fun MapHopRange.presetLabel(): String = when {
    this == MapHopRange.DIRECT -> stringResource(R.string.map_filters_hops_direct)
    max != null -> stringResource(R.string.map_filters_hops_up_to, requireNotNull(max))
    else -> stringResource(R.string.map_filters_hops_any)
}
