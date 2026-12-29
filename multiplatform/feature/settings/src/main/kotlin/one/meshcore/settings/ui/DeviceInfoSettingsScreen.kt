package one.meshcore.settings.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.battery.BatteryDisplay
import one.meshcore.battery.BatteryOcv
import one.meshcore.battery.OCVPreset
import one.meshcore.battery.OcvCurveError
import one.meshcore.battery.OcvEditorState
import one.meshcore.battery.ui.BatteryCurveEditorContent
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.core.resources.R
import one.meshcore.map.LocationService
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.ui.LocalMapColorSchemePreference
import one.meshcore.map.ui.LocalMapOffline
import one.meshcore.map.ui.MapDisplayChrome
import one.meshcore.map.ui.rememberMapDisplayChrome
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.remotenode.ui.LiveTelemetryReadout
import one.meshcore.remotenode.ui.NodeLocationFixSheet
import one.meshcore.remotenode.ui.RemoteSectionHeader
import one.meshcore.remotenode.ui.StatusHistoryLink
import one.meshcore.remotenode.ui.TelemetryOverviewScreen
import one.meshcore.remotenode.ui.ViewLocationOnMapButton
import one.meshcore.remotenode.ui.telemetrySectionErrorMessage
import one.meshcore.runReportingException
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.LocalPreferenceHubContentPadding
import one.meshcore.ui.LocalShellOverlayNavigator
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubSegmentedScope
import one.meshcore.ui.PreferenceHubStatusRow
import one.meshcore.ui.PreferenceHubValueRow
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.ShellCoverScaffold
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubEdgeFill
import one.meshcore.ui.preferenceHubScroll
import one.meshcore.ui.radioConnectionHint
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DeviceInfoSettingsScreen(
    viewModel: DeviceInfoSettingsViewModel,
    telemetryViewModel: DeviceInfoTelemetryScreenViewModel? = null,
    onShareMyContact: (() -> Unit)? = null,
    onOpenPublicKey: (() -> Unit)? = null,
    onMaxRetriesExceeded: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val connectionState = viewModel.connectionState
    val battery = viewModel.battery
    val batteryOcvArray = viewModel.batteryOcvArray
    val localNodeName = viewModel.localNodeName
    val selfPublicKey = viewModel.selfPublicKey
    val snapshot by viewModel.deviceSnapshots.collectAsStateWithLifecycle()
    val radioSnapshot: () -> one.meshcore.settings.RadioDeviceSnapshot? = { snapshot.radio }
    val onSetNodeName = viewModel.setNodeName
    val onShareContact = onShareMyContact
    val onRefreshBattery = viewModel.refreshBattery
    val state by connectionState.collectAsStateWithLifecycle()
    val batteryInfo by battery.collectAsStateWithLifecycle()
    val ocvArray by batteryOcvArray.collectAsStateWithLifecycle()
    val nodeName by localNodeName.collectAsStateWithLifecycle()
    val ready = state.isReady
    val scope = rememberCoroutineScope()
    var refreshingBattery by remember { mutableStateOf(false) }
    LaunchedEffect(ready) {
        if (ready) onRefreshBattery()
    }

    val contentPadding = LocalPreferenceHubContentPadding.current

    if (!state.isConnected) {
        SettingsNoDeviceEmpty(modifier.preferenceHubEdgeFill(contentPadding))
        return
    }

    val layoutDirection = LocalLayoutDirection.current
    val scrollPadding = PaddingValues(
        start = contentPadding.calculateStartPadding(layoutDirection),
        end = contentPadding.calculateEndPadding(layoutDirection),
        bottom = contentPadding.calculateBottomPadding(),
    )

    PullToRefreshBox(
        isRefreshing = refreshingBattery,
        onRefresh = {
            scope.launch {
                refreshingBattery = true
                try {
                    onRefreshBattery()
                } finally {
                    refreshingBattery = false
                }
            }
        },
        modifier = modifier.fillMaxSize().padding(top = contentPadding.calculateTopPadding()),
    ) {
        Column(Modifier.preferenceHubScroll(scrollPadding)) {
            val displayName = nodeName?.takeIf { it.isNotEmpty() }
                ?: stringResource(R.string.settings_device_no_device_connected)
            val manufacturer = radioSnapshot()?.manufacturerName?.takeIf { it.isNotEmpty() }
                ?: stringResource(R.string.settings_device_info_default_manufacturer)

            PreferenceHubSegmentedGroup(title = stringResource(R.string.settings_device_header)) {
                row { DeviceIdentityHeader(nodeName = displayName, manufacturer = manufacturer) }
            }

            PreferenceHubSegmentedGroup(
                modifier = Modifier.padding(top = PreferenceHubSectionGap),
                title = stringResource(R.string.settings_node_header),
            ) {
                row {
                    NodeNameRow(
                        nodeName = displayName,
                        onSetNodeName = onSetNodeName.takeIf { ready },
                        onMaxRetriesExceeded = onMaxRetriesExceeded,
                    )
                }
                row {
                    PublicKeyRow(
                        enabled = onOpenPublicKey != null && selfPublicKey() != null,
                        onOpen = { onOpenPublicKey?.invoke() },
                    )
                }
            }
            if (onShareContact != null) {
                OutlinedButton(
                    onClick = onShareContact,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = PreferenceHubHorizontalPadding,
                            end = PreferenceHubHorizontalPadding,
                            top = PreferenceHubCardPadding,
                        ),
                ) {
                    Icon(
                        painter = painterResource(AppIcons.Share),
                        contentDescription = null,
                        modifier = Modifier.padding(end = 8.dp).size(18.dp),
                    )
                    Text(stringResource(R.string.settings_device_info_share_contact))
                }
            }
            PreferenceHubFooter(stringResource(R.string.settings_node_footer))

            telemetryViewModel?.telemetryDependencies?.let { dependencies ->
                DeviceInfoTelemetrySection(
                    dependencies = dependencies,
                    nodeName = displayName,
                    ocvValues = ocvArray,
                    mapDisplayPreferences = viewModel.mapDisplayPreferences,
                    locationService = viewModel.locationService,
                    telemetryViewModel = telemetryViewModel,
                    modifier = Modifier.padding(top = PreferenceHubSectionGap),
                )
            }

            DevicePowerStorageSection(
                batteryInfo = batteryInfo,
                ocvArray = ocvArray,
                modifier = Modifier.padding(top = PreferenceHubSectionGap),
            )

            radioSnapshot()?.let { radio ->
                val unknown = stringResource(R.string.settings_device_info_unknown)
                PreferenceHubSegmentedGroup(
                    modifier = Modifier.padding(top = PreferenceHubSectionGap),
                    title = stringResource(R.string.settings_device_info_firmware_header),
                ) {
                    row {
                        val firmwareFigure = radio.firmwareVersionString.ifEmpty {
                            stringResource(
                                R.string.settings_device_info_firmware_version_format,
                                radio.firmwareVersion,
                            )
                        }
                        PreferenceHubValueRow(
                            label = stringResource(R.string.settings_device_info_firmware_version),
                            value = firmwareFigure,
                            icon = AppIcons.Memory,
                            besideLabel = true,
                        )
                    }
                    row {
                        PreferenceHubValueRow(
                            label = stringResource(R.string.settings_device_info_build_date),
                            value = radio.buildDate.ifEmpty { unknown },
                            icon = AppIcons.CalendarMonth,
                            besideLabel = true,
                        )
                    }
                    row {
                        PreferenceHubValueRow(
                            label = stringResource(R.string.settings_device_info_manufacturer),
                            value = radio.manufacturerName.ifEmpty { unknown },
                            icon = AppIcons.Business,
                            besideLabel = true,
                        )
                    }
                }
                PreferenceHubSegmentedGroup(
                    modifier = Modifier.padding(top = PreferenceHubSectionGap),
                    title = stringResource(R.string.settings_device_info_capabilities_header),
                ) {
                    row {
                        PreferenceHubValueRow(
                            label = stringResource(R.string.settings_device_info_max_nodes),
                            value = radio.maxContacts.toString(),
                            icon = AppIcons.Group,
                            besideLabel = true,
                        )
                    }
                    row {
                        PreferenceHubValueRow(
                            label = stringResource(R.string.settings_device_info_max_channels),
                            value = radio.maxChannels.toString(),
                            icon = AppIcons.Groups,
                            besideLabel = true,
                        )
                    }
                    row {
                        PreferenceHubValueRow(
                            label = stringResource(R.string.settings_device_info_max_tx_power),
                            value = stringResource(R.string.settings_device_info_tx_power_format, radio.maxTxPower),
                            icon = AppIcons.Bolt,
                            besideLabel = true,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun DeviceInfoTelemetrySection(
    dependencies: DeviceInfoTelemetryDependencies,
    nodeName: String,
    ocvValues: List<Int>,
    mapDisplayPreferences: MapDisplayPreferencesStore?,
    locationService: LocationService?,
    telemetryViewModel: DeviceInfoTelemetryScreenViewModel? = null,
    modifier: Modifier = Modifier,
) {
    val target = dependencies.scopeProvider() ?: return
    val model = if (telemetryViewModel != null) {
        remember(telemetryViewModel, target) {
            telemetryViewModel.bindTarget(target)
            telemetryViewModel
        }
    } else {
        val local = remember(target) {
            DeviceInfoTelemetryScreenViewModel(
                telemetryDependencies = dependencies,
            ).apply { bindTarget(target) }
        }
        DisposableEffect(local) { onDispose(local::close) }
        local
    }
    val state by model.state.collectAsStateWithLifecycle()
    val overlayNavigator = LocalShellOverlayNavigator.current
    var showHistory by remember(target) { mutableStateOf(false) }
    var showMap by remember(target) { mutableStateOf(false) }
    val mapChrome = rememberMapDisplayChrome(mapDisplayPreferences)

    PreferenceHubCard(
        modifier = modifier,
        title = stringResource(R.string.settings_device_info_telemetry_header),
    ) {
        RemoteSectionHeader(
            title = stringResource(R.string.remotenodes_remote_nodes_status_telemetry),
            expanded = state.expanded,
            onExpandedChange = model::setExpanded,
            isLoading = state.isLoading,
            onReload = model::requestTelemetry,
            reloadAccessibilityLabel = stringResource(
                R.string.remotenodes_remote_nodes_status_accessibility_reload_telemetry,
            ),
            isRadioReady = true,
        )
        if (state.expanded) {
            state.sectionError?.let { error ->
                PreferenceHubStatusRow(telemetrySectionErrorMessage(error), color = MaterialTheme.colorScheme.error)
                if (state.loaded) {
                    Text(
                        stringResource(R.string.settings_device_info_last_successful_reading),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(horizontal = PreferenceHubCardPadding).semantics { heading() },
                    )
                }
            }
            if (state.sectionError == null || state.loaded) {
                LiveTelemetryReadout(
                    isLoading = state.isLoading,
                    loaded = state.loaded && !state.isLoading,
                    sectionError = null,
                    points = state.dataPoints,
                    ocvValues = ocvValues,
                )
            }
            val currentFix = state.currentLocationFix
            if (!state.isLoading && currentFix != null) {
                ViewLocationOnMapButton(
                    onClick = {
                        if (overlayNavigator != null) {
                            overlayNavigator.push(
                                ShellOverlayRoute.NodeLocationFix(
                                    latitude = currentFix.latitude,
                                    longitude = currentFix.longitude,
                                    label = nodeName,
                                ),
                            )
                        } else {
                            showMap = true
                        }
                    },
                )
            }
        }
        StatusHistoryLink(
            onClick = {
                if (overlayNavigator != null) {
                    overlayNavigator.push(ShellOverlayRoute.DeviceTelemetryHistory)
                } else {
                    showHistory = true
                }
            },
        )
    }
    PreferenceHubFooter(stringResource(R.string.remotenodes_remote_nodes_status_telemetry_footer))
    if (showHistory) {
        DeviceInfoTelemetryHistory(
            model = model,
            ocvValues = ocvValues,
            mapChrome = mapChrome,
            locationService = locationService,
            onDismiss = { showHistory = false },
        )
    }
    val fix = state.currentLocationFix
    if (showMap && fix != null) {
        NodeLocationFixSheet(
            fix = fix,
            label = nodeName,
            colorSchemePreference = LocalMapColorSchemePreference.current,
            isOffline = LocalMapOffline.current,
            locationService = locationService,
            userLocation = null,
            onDismiss = { showMap = false },
            mapChrome = mapChrome,
        )
    }
}

@Composable
internal fun DeviceInfoTelemetryHistory(
    model: DeviceInfoTelemetryScreenViewModel,
    ocvValues: List<Int>,
    mapChrome: MapDisplayChrome,
    locationService: LocationService?,
    onDismiss: () -> Unit,
) {
    ShellCoverDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.remotenodes_remote_nodes_history_title),
    ) { padding ->
        DeviceInfoTelemetryHistoryContent(
            model = model,
            ocvValues = ocvValues,
            mapChrome = mapChrome,
            locationService = locationService,
            modifier = Modifier.padding(padding),
        )
    }
}

@Composable
fun DeviceTelemetryHistoryOverlayHost(onDismiss: () -> Unit) {
    val deviceInfoVm: DeviceInfoSettingsViewModel = metroViewModel()
    val telemetryVm: DeviceInfoTelemetryScreenViewModel = assistedMetroViewModel()
    val ocvValues by deviceInfoVm.batteryOcvArray.collectAsStateWithLifecycle()
    val mapChrome = rememberMapDisplayChrome(deviceInfoVm.mapDisplayPreferences)
    val target = telemetryVm.telemetryDependencies.scopeProvider()
    if (target == null) {
        ShellCoverScaffold(
            onDismiss = onDismiss,
            title = stringResource(R.string.remotenodes_remote_nodes_history_title),
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding))
        }
        return
    }
    val model = remember(telemetryVm, target) {
        telemetryVm.bindTarget(target)
        telemetryVm
    }
    ShellCoverScaffold(
        onDismiss = onDismiss,
        title = stringResource(R.string.remotenodes_remote_nodes_history_title),
    ) { padding ->
        DeviceInfoTelemetryHistoryContent(
            model = model,
            ocvValues = ocvValues,
            mapChrome = mapChrome,
            locationService = deviceInfoVm.locationService,
            modifier = Modifier.padding(padding),
        )
    }
}

@OptIn(ExperimentalTime::class)
@Composable
private fun DeviceInfoTelemetryHistoryContent(
    model: DeviceInfoTelemetryScreenViewModel,
    ocvValues: List<Int>,
    mapChrome: MapDisplayChrome,
    locationService: LocationService?,
    modifier: Modifier = Modifier,
) {
    var snapshots by remember(model) { mutableStateOf<List<NodeStatusSnapshotDto>?>(null) }
    var errorMessage by remember(model) { mutableStateOf<String?>(null) }
    val failedToLoad = stringResource(R.string.localizable_common_error_failed_to_load)
    val now = remember { Clock.System.now().epochSeconds.toDouble() }
    LaunchedEffect(model) {
        runReportingException(onFailure = { errorMessage = failedToLoad }) {
            snapshots = model.fetchHistory()
        }
    }
    val loaded = snapshots
    if (loaded == null) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val error = errorMessage
            if (error == null) CircularProgressIndicator() else Text(error, color = MaterialTheme.colorScheme.error)
        }
    } else {
        TelemetryOverviewScreen(
            snapshots = loaded,
            nowEpochSeconds = now,
            ocvArray = ocvValues,
            showNeighbors = false,
            locationService = locationService,
            mapChrome = mapChrome,
            mapStyle = mapChrome.style,
            modifier = modifier,
        )
    }
}

@Composable
internal fun DeviceActionsSection(
    isDeviceConnected: Boolean,
    onReboot: suspend () -> Unit,
    modifier: Modifier = Modifier,
    onPowerOff: (suspend () -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val settingsErrorText = rememberSettingsErrorText()
    var isRebooting by remember { mutableStateOf(false) }
    var isPoweringOff by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf<DeviceAction?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val actionsEnabled = isDeviceConnected && !isRebooting && !isPoweringOff
    PreferenceHubSegmentedGroup(
        modifier = modifier,
        title = stringResource(R.string.settings_device_actions_header),
    ) {
        row {
            DeviceActionRow(
                text = stringResource(
                    if (isRebooting) {
                        R.string.settings_device_actions_rebooting
                    } else {
                        R.string.settings_device_actions_reboot_device
                    },
                ),
                icon = AppIcons.Refresh,
                enabled = actionsEnabled,
                isDeviceConnected = isDeviceConnected,
                onClick = { confirming = DeviceAction.REBOOT },
            )
        }
        if (onPowerOff != null) {
            row {
                DeviceActionRow(
                    text = stringResource(R.string.settings_device_actions_power_off),
                    icon = AppIcons.Bolt,
                    enabled = actionsEnabled,
                    isDeviceConnected = isDeviceConnected,
                    destructive = true,
                    onClick = { confirming = DeviceAction.POWER_OFF },
                )
            }
        }
    }

    confirming?.let { action ->
        val confirm = { run: suspend () -> Unit, busy: (Boolean) -> Unit ->
            confirming = null
            launchDeviceReboot(
                scope,
                DeviceRebootRequest(
                    onReboot = run,
                    onRebooting = busy,
                    onError = { errorMessage = it },
                    settingsErrorText = settingsErrorText,
                ),
            )
        }
        val powerOff = action == DeviceAction.POWER_OFF
        ConfirmAlertDialog(
            title = stringResource(
                if (powerOff) {
                    R.string.settings_device_actions_alert_power_off_title
                } else {
                    R.string.settings_device_actions_alert_reboot_title
                },
            ),
            message = stringResource(
                if (powerOff) {
                    R.string.settings_device_actions_alert_power_off_message
                } else {
                    R.string.settings_device_actions_alert_reboot_message
                },
            ),
            confirmLabel = stringResource(
                if (powerOff) {
                    R.string.settings_device_actions_alert_power_off_confirm
                } else {
                    R.string.settings_device_actions_alert_reboot_confirm
                },
            ),
            dismissLabel = stringResource(R.string.localizable_common_cancel),
            onConfirm = {
                if (powerOff && onPowerOff != null) {
                    confirm(onPowerOff) { isPoweringOff = it }
                } else {
                    confirm(onReboot) { isRebooting = it }
                }
            },
            onDismiss = { confirming = null },
            confirmButtonColors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
        )
    }
    errorMessage?.let { message ->
        ThreadErrorDialog(message = message, onDismiss = { errorMessage = null })
    }
}

private enum class DeviceAction { REBOOT, POWER_OFF }

@Composable
private fun DeviceActionRow(
    text: String,
    @DrawableRes icon: Int,
    enabled: Boolean,
    isDeviceConnected: Boolean,
    onClick: () -> Unit,
    destructive: Boolean = false,
) {
    val baseColor = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    val color = if (enabled) baseColor else baseColor.copy(alpha = DISABLED_CONTENT_ALPHA)
    ListItem(
        leadingContent = { Icon(painter = painterResource(icon), contentDescription = null, tint = color) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .radioConnectionHint(isDeviceConnected)
            .clickable(enabled = enabled, onClick = onClick),
    ) { Text(text = text, color = color) }
}

@Composable
internal fun DeviceBatteryCurveSection(
    deviceOcvSnapshot: () -> OcvEditorState?,
    isDeviceConnected: Boolean,
    onSave: suspend (OCVPreset, List<Int>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val seeded = deviceOcvSnapshot()
    var selectedPreset by remember(seeded) {
        mutableStateOf(seeded?.preset ?: OCVPreset.LI_ION)
    }
    var ocvValues by remember(seeded) {
        mutableStateOf(seeded?.values ?: OCVPreset.LI_ION.ocvArray)
    }
    var isSaving by remember { mutableStateOf(false) }
    var ocvError by remember { mutableStateOf<OcvCurveError?>(null) }
    val enabled = isDeviceConnected && !isSaving

    fun persist(preset: OCVPreset, values: List<Int>) {
        launchBatteryCurveSave(
            scope,
            BatteryCurveSave(
                preset = preset,
                values = values,
                onSave = onSave,
                onSaving = { isSaving = it },
                onError = { ocvError = it },
            ),
        )
    }

    Column(modifier.fillMaxWidth()) {
        PreferenceHubCard(
            title = stringResource(R.string.settings_battery_curve_header),
        ) {
            BatteryCurveEditorContent(
                availablePresets = OCVPreset.selectablePresets,
                selectedPreset = selectedPreset,
                values = ocvValues,
                enabled = enabled,
                onSelectPreset = { preset ->
                    if (preset == OCVPreset.CUSTOM) return@BatteryCurveEditorContent
                    selectedPreset = preset
                    ocvValues = preset.ocvArray
                    ocvError = null
                    persist(preset, preset.ocvArray)
                },
                onCommitValues = { values ->
                    val matchesNamedPreset =
                        selectedPreset != OCVPreset.CUSTOM && values == selectedPreset.ocvArray
                    if (matchesNamedPreset) return@BatteryCurveEditorContent
                    val validation = BatteryOcv.validationError(values)
                    if (validation != null) {
                        ocvError = validation
                        return@BatteryCurveEditorContent
                    }
                    selectedPreset = OCVPreset.CUSTOM
                    ocvValues = values
                    ocvError = null
                    persist(OCVPreset.CUSTOM, values)
                },
                errorMessage = advancedOcvErrorText(ocvError),
            )
        }
        PreferenceHubFooter(
            stringResource(R.string.settings_battery_curve_footer),
        )
    }
}

@Composable
private fun advancedOcvErrorText(error: OcvCurveError?): String? = when (error) {
    null -> null
    is OcvCurveError.OutOfRange ->
        stringResource(R.string.settings_battery_curve_validation_out_of_range, error.percent)
    OcvCurveError.NotDescending ->
        stringResource(R.string.settings_battery_curve_validation_not_descending)
    OcvCurveError.SaveFailed ->
        stringResource(R.string.settings_alert_retry_unable_to_save)
    OcvCurveError.LoadFailed ->
        stringResource(R.string.remotenodes_remote_nodes_status_ocv_load_failed)
    OcvCurveError.SaveNoContact ->
        stringResource(R.string.remotenodes_remote_nodes_status_ocv_save_no_contact)
}

private val StorageBarShape = RoundedCornerShape(4.dp)
private const val STORAGE_WARNING_RATIO = 0.7f
private const val STORAGE_CRITICAL_RATIO = 0.9f
private val StorageBarHeight = 8.dp
private val StorageLoadingIndicatorSize = 24.dp

@Composable
internal fun DevicePowerStorageSection(batteryInfo: BatteryInfo?, ocvArray: List<Int>, modifier: Modifier = Modifier) {
    PreferenceHubSegmentedGroup(
        modifier = modifier,
        title = stringResource(R.string.settings_device_info_power_storage_header),
    ) {
        devicePowerStorageBody(batteryInfo = batteryInfo, ocvArray = ocvArray)
    }
}

private fun PreferenceHubSegmentedScope.devicePowerStorageBody(batteryInfo: BatteryInfo?, ocvArray: List<Int>) {
    if (batteryInfo == null) {
        row {
            ListItem(
                leadingContent = {
                    Icon(
                        painter = painterResource(AppIcons.BatteryFull),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                trailingContent = {
                    CircularProgressIndicator(modifier = Modifier.size(StorageLoadingIndicatorSize))
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.settings_device_info_battery_and_storage)) }
        }
        return
    }
    row {
        val batteryFigure =
            "${BatteryDisplay.percentText(batteryInfo, ocvArray)} (${BatteryDisplay.voltageText(batteryInfo)})"
        ListItem(
            trailingContent = {
                Text(
                    text = batteryFigure,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            leadingContent = {
                Icon(painter = painterResource(AppIcons.BatteryFull), contentDescription = null)
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.settings_device_info_battery))
        }
    }
    row {
        Column(modifier = Modifier.fillMaxWidth().padding(bottom = PreferenceHubCardPadding)) {
            val used = batteryInfo.usedStorageKB ?: 0L
            val total = batteryInfo.totalStorageKB ?: 0L
            val storageFigure = formatStorage(used, total)
            ListItem(
                trailingContent = {
                    Text(
                        text = storageFigure,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                leadingContent = {
                    Icon(painter = painterResource(AppIcons.Storage), contentDescription = null)
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.settings_device_info_storage_used))
            }
            StorageBar(
                used = used,
                total = total,
                modifier = Modifier.padding(horizontal = PreferenceHubCardPadding),
            )
        }
    }
}

@Composable
internal fun StorageBar(used: Long, total: Long, modifier: Modifier = Modifier) {
    val ratio = if (total > 0) (used.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
    val fill = when {
        ratio < STORAGE_WARNING_RATIO -> MaterialTheme.colorScheme.primary
        ratio < STORAGE_CRITICAL_RATIO -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.error
    }
    Box(
        modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 4.dp)
            .height(StorageBarHeight)
            .clip(StorageBarShape)
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)),
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(ratio)
                .background(fill),
        )
    }
}

internal data class DeviceRebootRequest(
    val onReboot: suspend () -> Unit,
    val onRebooting: (Boolean) -> Unit,
    val onError: (String?) -> Unit,
    val settingsErrorText: (Throwable) -> String,
)

@Suppress("TooGenericExceptionCaught")
internal fun launchDeviceReboot(scope: CoroutineScope, request: DeviceRebootRequest) {
    request.onRebooting(true)
    request.onError(null)
    scope.launch {
        try {
            request.onReboot()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            request.onError(request.settingsErrorText(error))
        } finally {
            request.onRebooting(false)
        }
    }
}

internal data class BatteryCurveSave(
    val preset: OCVPreset,
    val values: List<Int>,
    val onSave: suspend (OCVPreset, List<Int>) -> Unit,
    val onSaving: (Boolean) -> Unit,
    val onError: (OcvCurveError?) -> Unit,
)

internal fun launchBatteryCurveSave(scope: CoroutineScope, request: BatteryCurveSave) {
    request.onSaving(true)
    request.onError(null)
    scope.launch {
        try {
            request.onSave(request.preset, request.values)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            request.onError(OcvCurveError.SaveFailed)
        } finally {
            request.onSaving(false)
        }
    }
}
