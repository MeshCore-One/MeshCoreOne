package one.meshcore.settings.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.CoroutineScope
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.core.resources.R
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.prefs.PreferencesStore
import one.meshcore.settings.DeviceOtherParamsSnapshot
import one.meshcore.settings.NodesAutoAddDraft
import one.meshcore.settings.TelemetrySettingsSummary
import one.meshcore.ui.ConnectedToggleGroup
import one.meshcore.ui.LocalShellOverlayNavigator
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubSegmentedSection
import one.meshcore.ui.ShellCoverScaffold
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubEdgeFill
import one.meshcore.ui.preferenceHubScroll
import one.meshcore.ui.preferenceHubSegmentedColors
import one.meshcore.ui.radioConnectionHint

@Composable
internal fun AdvancedSettingsScreen(
    viewModel: AdvancedSettingsViewModel,
    onOpenTelemetry: (() -> Unit)? = null,
    onOpenRemoteCLIContacts: (() -> Unit)? = null,
    onOpenConfigExport: (() -> Unit)? = null,
    onOpenConfigImport: (() -> Unit)? = null,
    onOpenRegionManagement: (() -> Unit)? = null,
    onLeaveAfterDestructive: () -> Unit = {},
    onMaxRetriesExceeded: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val settingsSnapshot by viewModel.settingsState.collectAsStateWithLifecycle()
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val transportType by viewModel.transportType.collectAsStateWithLifecycle()
    val snapshot = settingsSnapshot.device.radio
    val nodesAutoAdd = settingsSnapshot.device.nodesAutoAdd
    val onApplyNodesAutoAdd = viewModel.applyNodesAutoAdd
    val otherParams = settingsSnapshot.device.otherParams
    val onSetMultiAcks = viewModel.setMultiAcks
    val isDeviceConnected = connectionState.isReady
    val staleCleanupThresholdDays = settingsSnapshot.staleCleanupThresholdDays
    val onStaleCleanupThresholdChange = viewModel.onStaleCleanupThresholdChange
    val lastStaleCleanupSeconds = settingsSnapshot.lastStaleCleanupSeconds
    val nowSeconds = viewModel.nowSeconds
    val deviceOcvSnapshot = settingsSnapshot.device.ocv
    val onSaveDeviceOcv = viewModel.updateDeviceOcv
    val publishedRegions = rememberPublishedKnownRegions(viewModel.knownRegions, viewModel.knownRegionsUpdates)
    val defaultFloodScopeName = settingsSnapshot.defaultFloodScopeName
    val onApplyDefaultFloodScope = viewModel.applyDefaultFloodScope
    val onDiscoverRegions = viewModel.discoverAndAddKnownRegions
    val regionDiscoverMessage = viewModel.regionDiscoverMessage
    val onReboot = viewModel.rebootDevice
    val onPowerOff = viewModel.powerOffDevice.takeIf { snapshot?.supportsRadioCli == true }
    val onImportPrivateKey = viewModel.onImportPrivateKey
    val onForgetKeepData = viewModel.onForgetKeepData
    val onForgetDeleteData = viewModel.onForgetDeleteData
    val onFactoryReset = viewModel.onFactoryReset
    val unfavoritedCount = viewModel.unfavoritedCount
    val onRemoveUnfavorited = viewModel.onRemoveUnfavorited
    val overlayNavigator = LocalShellOverlayNavigator.current
    val importWorkspace = viewModel.nodeConfigImportWorkspace
    val configImportApplying = if (importWorkspace != null) {
        importWorkspace.confirmedStateFlow.collectAsStateWithLifecycle().value?.isApplying == true
    } else {
        false
    }
    var identitySheet by remember { mutableStateOf<DeviceIdentitySheet?>(null) }

    val openIdentity = identitySheet
    if (openIdentity != null && onImportPrivateKey != null && overlayNavigator == null) {
        DeviceIdentitySheetHost(
            sheet = openIdentity,
            onImportPrivateKey = onImportPrivateKey,
            onGenerateIdentity = viewModel.onGenerateIdentity,
            onDismiss = { identitySheet = null },
            actionScope = viewModel.destructiveScope,
        )
        return
    }

    if (snapshot == null && nodesAutoAdd == null) {
        SettingsNoDeviceEmpty(modifier.preferenceHubEdgeFill())
        return
    }

    Column(
        modifier.preferenceHubScroll(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PreferenceHubFooter(
            stringResource(R.string.android_settings_advanced_settings_footer),
        )

        if (onOpenRegionManagement != null && snapshot?.supportsDefaultFloodScope == true) {
            DefaultFloodScopeSection(
                knownRegions = { publishedRegions },
                currentScopeName = defaultFloodScopeName,
                enabled = isDeviceConnected,
                onApply = onApplyDefaultFloodScope,
                onDiscover = onDiscoverRegions,
                discoverMessage = regionDiscoverMessage,
                onManageRegions = onOpenRegionManagement,
                onMaxRetriesExceeded = onMaxRetriesExceeded,
                modifier = Modifier.padding(top = 24.dp),
            )
        }

        if (nodesAutoAdd != null) {
            NodesAutoAddSection(
                snapshot = nodesAutoAdd,
                isDeviceConnected = isDeviceConnected,
                onApply = onApplyNodesAutoAdd,
                onMaxRetriesExceeded = onMaxRetriesExceeded,
            )
        }

        StaleNodeCleanupSection(
            thresholdDays = staleCleanupThresholdDays,
            isDeviceConnected = isDeviceConnected,
            onThresholdChange = onStaleCleanupThresholdChange,
            lastRunSeconds = lastStaleCleanupSeconds,
            nowSeconds = nowSeconds,
            modifier = Modifier.padding(top = 24.dp),
        )

        val dmSendPreferences = viewModel.dmSendPreferences
        if (otherParams != null) {
            AdvancedOtherParamsSections(
                snapshot = otherParams,
                enabled = isDeviceConnected,
                onSetMultiAcks = onSetMultiAcks,
                onOpenTelemetry = onOpenTelemetry,
                dmSendPreferences = dmSendPreferences,
                onPathFallbackChanged = viewModel.onPathFallbackChanged,
                onOpenRemoteCLIContacts = onOpenRemoteCLIContacts.takeIf { snapshot?.supportsRadioCli == true },
                onMaxRetriesExceeded = onMaxRetriesExceeded,
                modifier = Modifier.padding(top = 24.dp),
            )
        } else if (dmSendPreferences != null) {
            LocalFloodPreferenceSections(
                preferences = dmSendPreferences,
                onPathFallbackChanged = viewModel.onPathFallbackChanged,
                modifier = Modifier.padding(top = 24.dp),
            )
        }

        if (onSaveDeviceOcv != null) {
            DeviceBatteryCurveSection(
                deviceOcvSnapshot = { settingsSnapshot.device.ocv },
                isDeviceConnected = isDeviceConnected,
                onSave = onSaveDeviceOcv,
                modifier = Modifier.padding(top = 24.dp),
            )
        }

        AdvancedConfigTransferSection(
            isDeviceConnected = isDeviceConnected,
            onOpenConfigExport = onOpenConfigExport,
            onOpenConfigImport = onOpenConfigImport,
        )

        if (onReboot != null) {
            DeviceActionsSection(
                isDeviceConnected = isDeviceConnected,
                onReboot = onReboot,
                onPowerOff = onPowerOff,
                modifier = Modifier.padding(top = 24.dp),
            )
        }

        if (onImportPrivateKey != null) {
            DeviceIdentityEntrySection(
                isDeviceConnected = isDeviceConnected,
                isConfigImportApplying = configImportApplying,
                onImport = {
                    if (overlayNavigator != null) {
                        overlayNavigator.push(ShellOverlayRoute.DeviceIdentity(DeviceIdentitySheet.IMPORT.name))
                    } else {
                        identitySheet = DeviceIdentitySheet.IMPORT
                    }
                },
                onRegenerate = {
                    if (overlayNavigator != null) {
                        overlayNavigator.push(ShellOverlayRoute.DeviceIdentity(DeviceIdentitySheet.REGENERATE.name))
                    } else {
                        identitySheet = DeviceIdentitySheet.REGENERATE
                    }
                },
                modifier = Modifier.padding(top = 24.dp),
            )
        }

        DangerZoneSettingsScreen(
            isDeviceConnected = isDeviceConnected,
            transportType = transportType,
            canDropOsBond = viewModel.canDropOsBond,
            onForgetKeepData = onForgetKeepData,
            onForgetDeleteData = onForgetDeleteData,
            onFactoryReset = onFactoryReset,
            onLeaveAfterDestructive = onLeaveAfterDestructive,
            unfavoritedCount = unfavoritedCount,
            onRemoveUnfavorited = onRemoveUnfavorited,
            commitScope = viewModel.destructiveScope,
            embedded = true,
            modifier = Modifier.padding(top = 24.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AdvancedConfigTransferSection(
    isDeviceConnected: Boolean,
    onOpenConfigExport: (() -> Unit)?,
    onOpenConfigImport: (() -> Unit)?,
) {
    val exportTitle = stringResource(R.string.settings_config_export_export)
    val importTitle = stringResource(R.string.settings_config_import_import_config)
    val rows = buildList {
        if (onOpenConfigExport != null) {
            add(ConfigTransferItem(exportTitle, ADVANCED_CONFIG_EXPORT_ICON, onOpenConfigExport))
        }
        if (onOpenConfigImport != null) {
            add(ConfigTransferItem(importTitle, ADVANCED_CONFIG_IMPORT_ICON, onOpenConfigImport))
        }
    }
    if (rows.isEmpty()) return
    PreferenceHubSegmentedSection(
        modifier = Modifier.padding(top = 24.dp),
        title = stringResource(R.string.settings_config_export_section_title),
    ) {
        rows.forEachIndexed { index, row ->
            ConfigTransferRow(
                title = row.title,
                icon = row.icon,
                enabled = isDeviceConnected,
                shapes = ListItemDefaults.segmentedShapes(index = index, count = rows.size),
                onClick = row.onClick,
            )
        }
    }
    PreferenceHubFooter(
        stringResource(R.string.settings_config_export_section_footer),
    )
}

private data class ConfigTransferItem(val title: String, @param:DrawableRes val icon: Int, val onClick: () -> Unit)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ConfigTransferRow(
    title: String,
    @DrawableRes icon: Int,
    enabled: Boolean,
    shapes: ListItemShapes,
    onClick: () -> Unit,
) {
    SegmentedListItem(
        onClick = onClick,
        enabled = enabled,
        shapes = shapes,
        colors = preferenceHubSegmentedColors(),
        leadingContent = {
            Icon(painter = painterResource(icon), contentDescription = null)
        },
        modifier = Modifier
            .fillMaxWidth()
            .radioConnectionHint(enabled),
    ) {
        Text(text = title)
    }
}

internal val ADVANCED_CONFIG_EXPORT_ICON get() = AppIcons.Share

internal val ADVANCED_CONFIG_IMPORT_ICON get() = AppIcons.CloudDownload

@Composable
fun AdvancedOtherParamsSections(
    snapshot: DeviceOtherParamsSnapshot,
    enabled: Boolean,
    onSetMultiAcks: suspend (Int) -> Unit,
    onOpenTelemetry: (() -> Unit)?,
    onOpenRemoteCLIContacts: (() -> Unit)? = null,
    dmSendPreferences: PreferencesStore? = null,
    onPathFallbackChanged: (suspend (Boolean) -> Unit)? = null,
    onMaxRetriesExceeded: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var local by remember(snapshot) { mutableStateOf(snapshot) }
    val retryAlert = rememberRetryAlertState()

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TelemetrySettingsSection(
            snapshot = local,
            onOpenTelemetry = onOpenTelemetry,
        )

        if (onOpenRemoteCLIContacts != null) {
            RemoteCLISettingsSection(enabled = enabled, onOpenContacts = onOpenRemoteCLIContacts)
        }

        if (dmSendPreferences != null) DirectMessageAttemptSection(dmSendPreferences)

        AcknowledgmentsSection(
            snapshot = local,
            titled = dmSendPreferences == null,
            enabled = enabled,
            retryAlert = retryAlert,
            onSet = { wire ->
                onSetMultiAcks(wire)
                local = local.copy(multiAcks = wire)
            },
            onMaxRetriesExceeded = onMaxRetriesExceeded,
        )

        if (dmSendPreferences != null) {
            PathFallbackSection(dmSendPreferences, onChanged = onPathFallbackChanged)
        }
    }

    RetryAlert(retryAlert)
}

@Composable
private fun SectionFooter(text: String) {
    PreferenceHubFooter(text)
}

@Composable
private fun TelemetrySettingsSection(snapshot: DeviceOtherParamsSnapshot, onOpenTelemetry: (() -> Unit)?) {
    val summaryText = TelemetrySettingsSummary.from(snapshot.telemetryModes).localizedText()
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.settings_telemetry_header),
    ) {
        row {
            ListItem(
                supportingContent = {
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                trailingContent = if (onOpenTelemetry != null) {
                    {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                painter = painterResource(AppIcons.ChevronRight),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    null
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (onOpenTelemetry != null) {
                            Modifier.clickable(onClick = onOpenTelemetry)
                        } else {
                            Modifier
                        },
                    ),
            ) {
                Text(stringResource(R.string.settings_telemetry_open))
            }
        }
    }
}

@Composable
private fun AcknowledgmentsSection(
    snapshot: DeviceOtherParamsSnapshot,
    titled: Boolean,
    enabled: Boolean,
    retryAlert: RetryAlertState,
    onSet: suspend (wire: Int) -> Unit,
    onMaxRetriesExceeded: () -> Unit,
) {
    val settingsErrorText = rememberSettingsErrorText()
    val scope = rememberCoroutineScope()
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var isSaving by remember { mutableStateOf(false) }

    val selected = snapshot.multiAcks + 1

    val writeHost = remember(retryAlert, settingsErrorText, onMaxRetriesExceeded) {
        SettingsWriteHost(retryAlert, { errorMessage = it }, settingsErrorText, onMaxRetriesExceeded)
    }

    fun save(display: Int) {
        val wire = display - 1
        scope.launchSettingsWrite(
            callbacks = writeHost,
            onBusy = { isSaving = it },
            onRetry = { save(display) },
        ) {
            onSet(wire)
        }
    }

    PreferenceHubCard(
        title = if (titled) stringResource(R.string.settings_direct_messages_header) else null,
    ) {
        Column(Modifier.padding(PreferenceHubCardPadding)) {
            acknowledgmentLabel(
                text = stringResource(R.string.settings_direct_messages_acknowledgments),
                enabled = enabled && !isSaving,
            )
            ConnectedToggleGroup(
                items = DM_ACK_OPTIONS,
                selected = selected,
                onSelect = { option -> if (selected != option) save(option) },
                enabled = enabled && !isSaving,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .radioConnectionHint(enabled),
                label = { it.toString() },
            )
        }
    }
    SectionFooter(stringResource(R.string.settings_direct_messages_footer))
    errorMessage?.let { message ->
        ThreadErrorDialog(message = message, onDismiss = { errorMessage = null })
    }
}

private val DM_ACK_OPTIONS = listOf(1, 2)

@Composable
private fun acknowledgmentLabel(text: String, enabled: Boolean) {
    if (enabled) {
        Text(text = text, style = MaterialTheme.typography.bodyLarge)
    } else {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA),
        )
    }
}

internal data class NodesAutoAddApply(
    val draft: NodesAutoAddDraft,
    val onApply: suspend (NodesAutoAddDraft) -> Unit,
    val onApplying: (Boolean) -> Unit,
    override val onError: (String?) -> Unit,
    val onApplied: (Boolean) -> Unit,
    override val settingsErrorText: (Throwable) -> String,
    override val retryAlert: RetryAlertState,
    override val onMaxRetriesExceeded: () -> Unit,
) : SettingsWriteCallbacks

internal fun launchNodesAutoAdd(scope: CoroutineScope, request: NodesAutoAddApply) {
    scope.launchAppliedSettingsWrite(
        callbacks = request,
        onBusy = request.onApplying,
        onApplied = request.onApplied,
        retry = { launchNodesAutoAdd(scope, request) },
    ) {
        request.onApply(request.draft)
    }
}

@Composable
fun RegionManagementOverlayHost(onDismiss: () -> Unit) {
    val advancedVm: AdvancedSettingsViewModel = metroViewModel()
    val knownRegions = rememberPublishedKnownRegions(advancedVm.knownRegions, advancedVm.knownRegionsUpdates)
    ShellCoverScaffold(onDismiss = onDismiss, title = null) { _ ->
        RegionManagementScreen(
            knownRegions = knownRegions,
            onBack = onDismiss,
            onRemoveRegion = advancedVm.removeKnownRegion,
            onAddRegion = advancedVm.addKnownRegion,
            onDiscover = advancedVm.discoverAndAddKnownRegions,
            discoverMessage = advancedVm.regionDiscoverMessage,
            showAppBar = true,
        )
    }
}
