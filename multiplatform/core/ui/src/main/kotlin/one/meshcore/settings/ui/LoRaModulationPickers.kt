package one.meshcore.settings.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import one.meshcore.core.resources.R
import one.meshcore.settings.RadioOptions
import one.meshcore.ui.PreferenceHubSegmentedRadioRow
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons

@Composable
fun LoRaModulationPickers(
    copy: LoRaModulationCopy,
    bandwidthSelectedLabel: String,
    spreadingFactorText: String,
    codingRateText: String,
    enabled: Boolean,
    onBandwidth: (Double) -> Unit,
    onSpreadingFactor: (Int) -> Unit,
    onCodingRate: (Int) -> Unit,
) {
    val strings = loRaPickerStrings(copy)
    val selectedBandwidth = RadioOptions.bandwidthsKHz.firstOrNull {
        RadioOptions.formatBandwidthKHz(it) == bandwidthSelectedLabel
    }
    val selectedSpreadingFactor = spreadingFactorText.toIntOrNull()
    val selectedCodingRate = codingRateText.toIntOrNull()
    RadioOptionPicker(
        label = strings.bandwidthLabel,
        selected = selectedBandwidth,
        selectedLabel = bandwidthSelectedLabel,
        selectedAccessibilityLabel = formatTemplate(strings.bandwidthSpoken, listOf(bandwidthSelectedLabel)),
        accessibilityHint = strings.bandwidthHint,
        options = RadioOptions.bandwidthsKHz,
        optionLabel = { RadioOptions.formatBandwidthKHz(it) },
        optionAccessibilityLabel = {
            formatTemplate(strings.bandwidthSpoken, listOf(RadioOptions.formatBandwidthKHz(it)))
        },
        enabled = enabled,
        onSelect = onBandwidth,
    )
    RadioOptionPicker(
        label = strings.spreadingFactorLabel,
        selected = selectedSpreadingFactor,
        selectedLabel = spreadingFactorText,
        selectedAccessibilityLabel = formatTemplate(strings.spreadingFactorSpoken, listOf(spreadingFactorText)),
        accessibilityHint = strings.spreadingFactorHint,
        options = RadioOptions.spreadingFactors.toList(),
        optionLabel = { it.toString() },
        optionAccessibilityLabel = { formatTemplate(strings.spreadingFactorSpoken, listOf(it)) },
        enabled = enabled,
        onSelect = onSpreadingFactor,
    )
    RadioOptionPicker(
        label = strings.codingRateLabel,
        selected = selectedCodingRate,
        selectedLabel = codingRateText,
        selectedAccessibilityLabel = formatTemplate(strings.codingRateSpoken, listOf(codingRateText)),
        accessibilityHint = strings.codingRateHint,
        options = RadioOptions.codingRates.toList(),
        optionLabel = { it.toString() },
        optionAccessibilityLabel = { formatTemplate(strings.codingRateSpoken, listOf(it)) },
        enabled = enabled,
        onSelect = onCodingRate,
    )
}

private data class LoRaPickerStrings(
    val bandwidthLabel: String,
    val bandwidthSpoken: String,
    val bandwidthHint: String,
    val spreadingFactorLabel: String,
    val spreadingFactorSpoken: String,
    val spreadingFactorHint: String,
    val codingRateLabel: String,
    val codingRateSpoken: String,
    val codingRateHint: String,
)

@Composable
private fun loRaPickerStrings(copy: LoRaModulationCopy): LoRaPickerStrings = when (copy) {
    LoRaModulationCopy.REMOTE_NODE -> LoRaPickerStrings(
        bandwidthLabel = stringResource(R.string.remotenodes_remote_nodes_settings_bandwidth_k_hz),
        bandwidthSpoken = stringResource(R.string.remotenodes_remote_nodes_settings_accessibility_bandwidth_label),
        bandwidthHint = stringResource(R.string.remotenodes_remote_nodes_settings_bandwidth_hint),
        spreadingFactorLabel = stringResource(R.string.remotenodes_remote_nodes_settings_spreading_factor),
        spreadingFactorSpoken = stringResource(
            R.string.remotenodes_remote_nodes_settings_accessibility_spreading_factor_label,
        ),
        spreadingFactorHint = stringResource(R.string.remotenodes_remote_nodes_settings_spreading_factor_hint),
        codingRateLabel = stringResource(R.string.remotenodes_remote_nodes_settings_coding_rate),
        codingRateSpoken = stringResource(R.string.remotenodes_remote_nodes_settings_accessibility_coding_rate_label),
        codingRateHint = stringResource(R.string.remotenodes_remote_nodes_settings_coding_rate_hint),
    )
    LoRaModulationCopy.LOCAL_RADIO -> LoRaPickerStrings(
        bandwidthLabel = stringResource(R.string.settings_advanced_radio_bandwidth),
        bandwidthSpoken = stringResource(R.string.settings_advanced_radio_accessibility_bandwidth_label),
        bandwidthHint = stringResource(R.string.settings_advanced_radio_accessibility_bandwidth_hint),
        spreadingFactorLabel = stringResource(R.string.settings_advanced_radio_spreading_factor),
        spreadingFactorSpoken = stringResource(
            R.string.settings_advanced_radio_accessibility_spreading_factor_label,
        ),
        spreadingFactorHint = stringResource(R.string.settings_advanced_radio_accessibility_spreading_factor_hint),
        codingRateLabel = stringResource(R.string.settings_advanced_radio_coding_rate),
        codingRateSpoken = stringResource(R.string.settings_advanced_radio_accessibility_coding_rate_label),
        codingRateHint = stringResource(R.string.settings_advanced_radio_accessibility_coding_rate_hint),
    )
}

enum class LoRaModulationCopy {
    REMOTE_NODE,
    LOCAL_RADIO,
}

@Immutable
data class RegionDiscoverOutcome(val regionsToSelect: List<String>?, val statusMessage: String?)

suspend fun regionDiscoverOutcome(
    newRegions: List<String>,
    statusWhenEmpty: suspend () -> String?,
): RegionDiscoverOutcome {
    val regionsToSelect = newRegions.takeIf { it.isNotEmpty() }
    val statusMessage = if (regionsToSelect == null) statusWhenEmpty() else null
    return RegionDiscoverOutcome(regionsToSelect, statusMessage)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun <T> RadioOptionPicker(
    label: String,
    selected: T?,
    selectedLabel: String,
    selectedAccessibilityLabel: String,
    accessibilityHint: String,
    options: List<T>,
    optionLabel: (T) -> String,
    optionAccessibilityLabel: (T) -> String,
    enabled: Boolean,
    onSelect: (T) -> Unit,
    @DrawableRes leadingIcon: Int? = null,
    valueEnabled: Boolean = enabled,
    iconEnabled: Boolean = enabled,
    labelEnabled: Boolean = enabled,
    labelColor: Color? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        ListItem(
            trailingContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(PICKER_VALUE_ICON_GAP),
                ) {
                    Text(
                        text = selectedLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        color = gatedContentColor(valueEnabled, MaterialTheme.colorScheme.onSurfaceVariant),
                        modifier = Modifier.semantics { hideFromAccessibility() },
                    )
                    Icon(
                        painter = painterResource(AppIcons.ExpandMore),
                        contentDescription = null,
                        tint = gatedContentColor(iconEnabled, LocalContentColor.current),
                    )
                }
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled) { expanded = true }
                .semantics {
                    role = Role.DropdownList
                    contentDescription = "$label, $selectedAccessibilityLabel"
                    stateDescription = accessibilityHint
                },
        ) {
            if (leadingIcon == null) {
                pickerHeadline(label, labelEnabled, labelColor)
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(PICKER_LEADING_ICON_GAP),
                ) {
                    Icon(
                        painter = painterResource(leadingIcon),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(PICKER_LEADING_ICON_DP.dp),
                    )
                    pickerHeadline(label, labelEnabled, labelColor)
                }
            }
        }
        if (expanded) {
            AlertDialog(
                onDismissRequest = { expanded = false },
                title = { Text(label) },
                text = {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
                    ) {
                        options.forEachIndexed { index, option ->
                            val text = optionLabel(option)
                            val spoken = optionAccessibilityLabel(option)
                            PreferenceHubSegmentedRadioRow(
                                label = text,
                                selected = option == selected,
                                shapes = ListItemDefaults.segmentedShapes(index = index, count = options.size),
                                enabled = enabled,
                                accessibilityLabel = spoken,
                                onSelect = {
                                    expanded = false
                                    onSelect(option)
                                },
                            )
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { expanded = false }) {
                        Text(stringResource(R.string.localizable_common_cancel))
                    }
                },
            )
        }
    }
}

@Composable
private fun pickerHeadline(label: String, enabled: Boolean, labelColor: Color?) {
    val modifier = Modifier.semantics { hideFromAccessibility() }
    if (enabled) {
        if (labelColor == null) {
            Text(text = label, modifier = modifier)
        } else {
            Text(text = label, color = labelColor, modifier = modifier)
        }
    } else {
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA),
            modifier = modifier,
        )
    }
}

private val PICKER_LEADING_ICON_GAP = 8.dp
private val PICKER_VALUE_ICON_GAP = 8.dp
private const val PICKER_LEADING_ICON_DP = 18
