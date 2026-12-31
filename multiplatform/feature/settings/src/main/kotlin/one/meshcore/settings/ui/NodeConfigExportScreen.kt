package one.meshcore.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import one.meshcore.core.resources.R
import one.meshcore.settings.ConfigSections
import one.meshcore.settings.NodeConfigService
import one.meshcore.settings.nodeConfigExportBasename
import one.meshcore.settings.parseNodeConfigPreview
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.preferenceHubFill
import one.meshcore.ui.preferenceHubFormScroll
import one.meshcore.ui.rememberMeshBridgeErrorText

@Composable
fun NodeConfigExportScreen(
    nodeConfigService: () -> NodeConfigService?,
    deviceNodeName: () -> String?,
    onShareJson: (json: String, filename: String) -> Unit,
    exportTimestamp: () -> String,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var sections by remember { mutableStateOf(ConfigSections()) }
    var isExporting by remember { mutableStateOf(false) }
    var showPrivateKeyConfirm by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val bridgeErrorText = rememberMeshBridgeErrorText()
    val exportFailedMessage = stringResource(R.string.contacts_common_error_occurred)
    val service = nodeConfigService()
    if (service == null) {
        SettingsNoDeviceEmpty(modifier.preferenceHubFill())
        return
    }

    fun startExport(selected: ConfigSections) {
        launchNodeConfigExport(
            scope,
            NodeConfigExportWrite(
                inFlight = isExporting,
                hasSelection = selected.anySectionSelected,
                onExport = {
                    val json = service.exportConfigJson(selected)
                    val configName = runCatching { parseNodeConfigPreview(json).name }.getOrNull()
                    val basename = nodeConfigExportBasename(
                        deviceNodeName = deviceNodeName(),
                        configName = configName,
                        timestamp = exportTimestamp(),
                    )
                    onShareJson(json, "$basename.json")
                },
                onExporting = { isExporting = it },
                onError = { errorMessage = it },
                bridgeErrorText = bridgeErrorText,
                exportFailedMessage = exportFailedMessage,
            ),
        )
    }

    Column(modifier.preferenceHubFill()) {
        Column(preferenceHubFormScroll()) {
            PreferenceHubSegmentedGroup {
                row {
                    SettingsToggleRow(
                        label = stringResource(R.string.settings_config_export_select_all),
                        supporting = null,
                        checked = sections.allSelected,
                        enabled = !isExporting,
                        onCheckedChange = { on ->
                            sections = if (on) sections.selectAll() else sections.deselectAll()
                        },
                    )
                }
                row {
                    SettingsToggleRow(
                        label = stringResource(R.string.settings_config_export_node_identity),
                        supporting = stringResource(R.string.settings_config_export_node_identity_description),
                        checked = sections.nodeIdentity,
                        enabled = !isExporting,
                        onCheckedChange = { sections = sections.copy(nodeIdentity = it) },
                    )
                }
                row {
                    SettingsToggleRow(
                        label = stringResource(R.string.settings_config_export_radio_settings),
                        supporting = stringResource(R.string.settings_config_export_radio_settings_description),
                        checked = sections.radioSettings,
                        enabled = !isExporting,
                        onCheckedChange = { sections = sections.copy(radioSettings = it) },
                    )
                }
                row {
                    SettingsToggleRow(
                        label = stringResource(R.string.settings_config_export_position_settings),
                        supporting = stringResource(R.string.settings_config_export_position_settings_description),
                        checked = sections.positionSettings,
                        enabled = !isExporting,
                        onCheckedChange = { sections = sections.copy(positionSettings = it) },
                    )
                }
                row {
                    SettingsToggleRow(
                        label = stringResource(R.string.settings_config_export_other_settings),
                        supporting = stringResource(R.string.settings_config_export_other_settings_description),
                        checked = sections.otherSettings,
                        enabled = !isExporting,
                        onCheckedChange = { sections = sections.copy(otherSettings = it) },
                    )
                }
                row {
                    SettingsToggleRow(
                        label = stringResource(R.string.settings_config_export_channels),
                        supporting = stringResource(R.string.settings_config_export_channels_description),
                        checked = sections.channels,
                        enabled = !isExporting,
                        onCheckedChange = { sections = sections.copy(channels = it) },
                    )
                }
                row {
                    SettingsToggleRow(
                        label = stringResource(R.string.settings_config_export_contacts),
                        supporting = stringResource(R.string.settings_config_export_contacts_description),
                        checked = sections.contacts,
                        enabled = !isExporting,
                        onCheckedChange = { sections = sections.copy(contacts = it) },
                    )
                }
            }
        }
        NodeConfigExportButton(
            isExporting = isExporting,
            allSelected = sections.allSelected,
            enabled = !isExporting && sections.anySectionSelected,
            onClick = {
                val selected = sections
                if (requiresPrivateKeyExportConfirmation(selected)) {
                    showPrivateKeyConfirm = true
                } else {
                    startExport(selected)
                }
            },
        )
        errorMessage?.let { message ->
            NodeConfigErrorLabel(
                message,
                modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding),
            )
        }
    }

    if (showPrivateKeyConfirm) {
        val selected = sections
        ConfirmAlertDialog(
            title = stringResource(R.string.settings_backup_export_alert_title),
            message = "${stringResource(R.string.settings_config_export_node_identity)}: " +
                stringResource(R.string.settings_config_export_node_identity_description),
            confirmLabel = stringResource(R.string.settings_backup_export_alert_export),
            dismissLabel = stringResource(R.string.settings_backup_export_alert_cancel),
            onConfirm = {
                showPrivateKeyConfirm = false
                startExport(selected)
            },
            onDismiss = { showPrivateKeyConfirm = false },
            confirmEnabled = !isExporting,
        )
    }
}

internal fun requiresPrivateKeyExportConfirmation(sections: ConfigSections): Boolean = sections.nodeIdentity

@Composable
internal fun NodeConfigExportButton(isExporting: Boolean, allSelected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PreferenceHubHorizontalPadding)
            .padding(top = PreferenceHubSectionGap),
    ) {
        if (isExporting) {
            FilledButtonProgress()
        }
        Text(
            text = stringResource(
                if (allSelected) {
                    R.string.settings_config_export_export_full
                } else {
                    R.string.settings_config_export_export_selected
                },
            ),
        )
    }
}
