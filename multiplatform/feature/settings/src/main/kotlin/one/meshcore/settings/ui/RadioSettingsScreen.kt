package one.meshcore.settings.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.meshcore.backup.RegionSelection
import one.meshcore.backup.toPresetLocation
import one.meshcore.core.resources.R
import one.meshcore.map.LocationAuthorizationStatus
import one.meshcore.map.LocationService
import one.meshcore.map.isAuthorized
import one.meshcore.map.regionDisplayName
import one.meshcore.settings.DeviceOtherParamsSnapshot
import one.meshcore.settings.ManualRadioFormTexts
import one.meshcore.settings.ManualRadioParams
import one.meshcore.settings.ManualRadioParseResult
import one.meshcore.settings.PresetLocationHost
import one.meshcore.settings.PresetLocationSession
import one.meshcore.settings.RadioDeviceSnapshot
import one.meshcore.settings.RadioOptions
import one.meshcore.settings.RadioPreset
import one.meshcore.settings.RadioPresets
import one.meshcore.settings.RadioRegion
import one.meshcore.settings.advancedRadioSettingsModified
import one.meshcore.settings.advancedSettingsCanApply
import one.meshcore.settings.detailLine
import one.meshcore.settings.formatThousandths
import one.meshcore.settings.parseManualRadioParams
import one.meshcore.settings.toFormTexts
import one.meshcore.trace.RoutingHashWidth
import one.meshcore.ui.ActivityUiHost
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubSegmentedRadioRow
import one.meshcore.ui.PreferenceHubSegmentedScope
import one.meshcore.ui.PreferenceHubSegmentedSection
import one.meshcore.ui.PreferenceHubValueRow
import one.meshcore.ui.preferenceHubCardAction
import one.meshcore.ui.preferenceHubEdgeFill
import one.meshcore.ui.preferenceHubScroll
import one.meshcore.ui.preferenceHubSegmentedColors
import one.meshcore.ui.radioConnectionHint
import kotlin.math.roundToLong

@Composable
internal fun RadioSettingsScreen(
    viewModel: RadioSettingsViewModel,
    uiBridge: ActivityUiHost = LocalActivityUiHost.current,
    onOpenPresetLocation: () -> Unit = {},
    onMaxRetriesExceeded: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val hubSnapshot by viewModel.deviceSnapshots.collectAsStateWithLifecycle()
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val snapshot = hubSnapshot.radio
    val region = hubSnapshot.region
    val onApplyPreset = viewModel.applyRadioPreset
    val onEnableRepeatMode = viewModel.enableClientRepeat
    val onDisableRepeatMode = viewModel.disableClientRepeat
    val onApplyRepeatPreset = viewModel.applyRepeatPreset
    val isDeviceConnected = connectionState.isReady
    val otherParams = hubSnapshot.otherParams
    val otherParamsProvider = { viewModel.deviceSnapshots.value.otherParams }
    val onSetPathHashWidth = viewModel.setPathHashWidth
    val onApplyManualParams = viewModel.applyManualRadioParams
    val locationService = viewModel.locationService
    val onSetRegionSelection = viewModel.setRegionSelection
    val resolveRegion = viewModel.resolveRegion
    val onOpenAppSettings: () -> Unit = uiBridge::openAppSettings
    val settingsErrorText = rememberSettingsErrorText()
    val scope = rememberCoroutineScope()
    var radioWriteInFlight by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var localSnapshot by remember(snapshot) { mutableStateOf(snapshot) }
    var localOtherParams by remember(otherParams) { mutableStateOf(otherParams) }
    val retryAlert = rememberRetryAlertState()
    var localRegion by remember { mutableStateOf(region) }
    LaunchedEffect(region) { localRegion = region }

    val repeatEnabled = localSnapshot?.clientRepeat == true
    val regionPreset = localSnapshot?.let {
        RadioPresets.resolvedPreset(it, preferredID = it.appliedRadioPresetID, region = localRegion)
    }
    val currentPreset = if (repeatEnabled) {
        localSnapshot?.let { RadioPresets.matchingRepeatPreset(it.frequencyKHz) }
    } else {
        regionPreset
    }
    val selectable = remember(localRegion, regionPreset?.id) {
        RadioPresets.visiblePresets(localRegion?.toPresetLocation(), regionPreset?.id)
    }
    val byRegion = remember(selectable) { selectable.groupBy { it.region } }
    val byRepeatSection = remember { RadioPresets.repeatPresets.groupBy { it.repeatSectionHeader } }

    val snap = localSnapshot
    if (snap == null) {
        SettingsNoDeviceEmpty(modifier.preferenceHubEdgeFill())
        return
    }

    Column(modifier.preferenceHubScroll()) {
        RadioLocationBlock(
            repeatEnabled = repeatEnabled,
            localRegion = localRegion,
            onRegionChange = { localRegion = it },
            locationService = locationService,
            onSetRegionSelection = onSetRegionSelection,
            resolveRegion = resolveRegion,
            onOpenPresetLocation = onOpenPresetLocation,
            onOpenAppSettings = onOpenAppSettings,
        )
        PreferenceHubSegmentedGroup(
            modifier = Modifier.padding(
                top = if (!repeatEnabled) PreferenceHubSectionGap else 0.dp,
            ),
            title = currentPreset?.name ?: stringResource(R.string.settings_battery_curve_custom),
            titleEnabled = isDeviceConnected && !radioWriteInFlight,
        ) {
            currentParamLines(snap)
        }

        if (radioWriteInFlight) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubHorizontalPadding, vertical = 8.dp),
            )
        }

        RadioPresetSections(
            repeatEnabled = repeatEnabled,
            byRepeatSection = byRepeatSection,
            byRegion = byRegion,
            currentPresetId = currentPreset?.id,
            isDeviceConnected = isDeviceConnected,
            radioWriteInFlight = radioWriteInFlight,
            onSelect = { preset ->
                launchRadioPresetApply(
                    scope,
                    RadioPresetWrite(
                        preset = preset,
                        repeatEnabled = repeatEnabled,
                        inFlight = radioWriteInFlight,
                        snapshot = snap,
                        onApplyPreset = onApplyPreset,
                        onApplyRepeatPreset = onApplyRepeatPreset,
                        otherParamsProvider = otherParamsProvider,
                        onInFlight = { radioWriteInFlight = it },
                        onError = { errorMessage = it },
                        onSnapshot = { localSnapshot = it },
                        onOtherParams = { localOtherParams = it },
                        settingsErrorText = settingsErrorText,
                        retryAlert = retryAlert,
                        onMaxRetriesExceeded = onMaxRetriesExceeded,
                    ),
                )
            },
        )
        RadioRepeatModeRow(
            supported = snap.supportsClientRepeat,
            clientRepeat = snap.clientRepeat,
            radioWriteInFlight = radioWriteInFlight,
            isDeviceConnected = isDeviceConnected,
            currentSnapshot = { localSnapshot },
            latestSnapshot = { viewModel.deviceSnapshots.value.radio },
            onEnableRepeatMode = onEnableRepeatMode,
            onDisableRepeatMode = onDisableRepeatMode,
            onInFlight = { radioWriteInFlight = it },
            onError = { errorMessage = it },
            onSnapshot = { localSnapshot = it },
            settingsErrorText = settingsErrorText,
            retryAlert = retryAlert,
            onMaxRetriesExceeded = onMaxRetriesExceeded,
        )
        PreferenceHubFooter(
            stringResource(R.string.settings_radio_footer),
        )
        val selectedRegion = localRegion
        if (selectedRegion != null) {
            PreferenceHubFooter(
                stringResource(
                    R.string.settings_radio_region_footer,
                    regionDisplayName(selectedRegion),
                ),
            )
        }
        PreferenceHubFooter(
            stringResource(R.string.settings_radio_regulations_footer),
        )

        val pathHashParams = localOtherParams
        if (pathHashParams != null && pathHashParams.supportsPathHashMode) {
            PathHashModeSection(
                snapshot = pathHashParams,
                enabled = isDeviceConnected && !radioWriteInFlight,
                onSetPathHashWidth = onSetPathHashWidth,
                onMaxRetriesExceeded = onMaxRetriesExceeded,
                onWriteInFlight = { radioWriteInFlight = it },
                modifier = Modifier.padding(top = PreferenceHubSectionGap),
            )
        }

        AdvancedRadioSection(
            snapshot = snap,
            isDeviceConnected = isDeviceConnected,
            radioWriteInFlight = radioWriteInFlight,
            onRadioWriteInFlightChange = { radioWriteInFlight = it },
            onApply = { params ->
                onApplyManualParams(params)
                localSnapshot = radioSnapshotAfterManualApply(snap, params)
            },
            onMaxRetriesExceeded = onMaxRetriesExceeded,
            modifier = Modifier.padding(top = PreferenceHubSectionGap),
        )
    }

    SettingsWriteFeedback(retryAlert, errorMessage) { errorMessage = null }
}

internal fun radioSnapshotAfterManualApply(snap: RadioDeviceSnapshot, params: ManualRadioParams): RadioDeviceSnapshot {
    val frequencyKHz = (params.frequencyMHz * KHZ_PER_MHZ).roundToLong()
    val bandwidthHz = (params.bandwidthKHz * HZ_PER_KHZ).roundToLong()
    val clientRepeat = params.clientRepeat ?: snap.clientRepeat
    return snap.copy(
        frequencyKHz = frequencyKHz,
        bandwidthHz = bandwidthHz,
        spreadingFactor = params.spreadingFactor,
        codingRate = params.codingRate,
        txPower = params.txPower ?: snap.txPower,
        clientRepeat = clientRepeat,
        appliedRadioPresetID = RadioPresets.retainedAppliedPresetID(
            rf = RadioPresets.RadioPresetRf(
                frequencyKHz = frequencyKHz,
                bandwidthHz = bandwidthHz,
                spreadingFactor = params.spreadingFactor,
                codingRate = params.codingRate,
            ),
            preferredID = snap.appliedRadioPresetID,
            clientRepeat = clientRepeat,
        ),
    )
}

internal fun radioSnapshotAfterRepeatToggle(snapshot: RadioDeviceSnapshot?, enabled: Boolean): RadioDeviceSnapshot? {
    val snap = snapshot ?: return null
    if (snap.clientRepeat == enabled) return snap
    return if (enabled) {
        val repeatFreq = RadioPresets.nearestRepeatPreset(snap.frequencyKHz)?.frequencyKHz ?: snap.frequencyKHz
        snap.copy(
            frequencyKHz = repeatFreq,
            clientRepeat = true,
            preRepeatFrequencyKHz = snap.preRepeatFrequencyKHz ?: snap.frequencyKHz,
        )
    } else {
        snap.copy(
            frequencyKHz = snap.preRepeatFrequencyKHz ?: snap.frequencyKHz,
            clientRepeat = false,
        )
    }
}

private fun PreferenceHubSegmentedScope.currentParamLines(snapshot: RadioDeviceSnapshot) {
    val freqMHz = snapshot.frequencyKHz / KHZ_PER_MHZ
    val bwKHz = snapshot.bandwidthHz / HZ_PER_KHZ
    row {
        PreferenceHubValueRow(
            stringResource(R.string.settings_advanced_radio_frequency),
            formatThousandths(freqMHz),
            besideLabel = true,
        )
    }
    row {
        PreferenceHubValueRow(
            stringResource(R.string.settings_advanced_radio_bandwidth),
            formatThousandths(bwKHz),
            besideLabel = true,
        )
    }
    row {
        PreferenceHubValueRow(
            stringResource(R.string.settings_advanced_radio_spreading_factor),
            snapshot.spreadingFactor.toString(),
            besideLabel = true,
        )
    }
    row {
        PreferenceHubValueRow(
            stringResource(R.string.settings_advanced_radio_coding_rate),
            snapshot.codingRate.toString(),
            besideLabel = true,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun PresetRow(
    preset: RadioPreset,
    selected: Boolean,
    enabled: Boolean,
    isRadioReady: Boolean,
    shapes: ListItemShapes,
    onSelect: () -> Unit,
) {
    SegmentedListItem(
        selected = selected,
        onClick = onSelect,
        enabled = enabled,
        shapes = shapes,
        colors = preferenceHubSegmentedColors(),
        leadingContent = {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
                modifier = Modifier.clearAndSetSemantics { },
            )
        },
        supportingContent = {
            Text(
                text = preset.detailLine(),
                style = MaterialTheme.typography.bodySmall,
            )
        },
        modifier = Modifier
            .fillMaxWidth()
            .radioConnectionHint(isRadioReady)
            .semantics { role = Role.RadioButton },
    ) {
        Text(text = preset.name)
    }
}

private const val KHZ_PER_MHZ = 1000.0
private const val HZ_PER_KHZ = 1000.0

@Composable
internal fun RadioLocationBlock(
    repeatEnabled: Boolean,
    localRegion: RegionSelection?,
    onRegionChange: (RegionSelection) -> Unit,
    locationService: LocationService?,
    onSetRegionSelection: suspend (RegionSelection) -> Unit,
    resolveRegion: suspend () -> RegionSelection?,
    onOpenPresetLocation: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val locationSession = remember { PresetLocationSession() }
    val isResolvingLocation by locationSession.isResolving.collectAsStateWithLifecycle()
    val locationError by locationSession.errorMessage.collectAsStateWithLifecycle()
    val showOpenSettings by locationSession.showOpenSettingsAlert.collectAsStateWithLifecycle()
    val idleAuth = remember {
        kotlinx.coroutines.flow.MutableStateFlow(LocationAuthorizationStatus.NOT_DETERMINED)
    }
    val authStatus by (locationService?.authorizationStatus ?: idleAuth).collectAsStateWithLifecycle()
    val locationAuthorized = authStatus.isAuthorized
    val lookupMissMessage = stringResource(R.string.settings_radio_preset_location_use_my_location_failure)
    val locationHost = locationService?.let { service ->
        PresetLocationHost(
            locationService = service,
            current = { localRegion },
            setSelection = { next ->
                if (next != null) {
                    onRegionChange(next)
                    scope.launch { onSetRegionSelection(next) }
                }
            },
            resolve = resolveRegion,
            lookupMissMessage = lookupMissMessage,
        )
    }
    LaunchedEffect(locationAuthorized, localRegion?.source, locationService) {
        locationService?.refreshAuthorization()
        val host = locationHost ?: return@LaunchedEffect
        locationSession.resolveOnAppear(host)
    }
    if (!repeatEnabled) {
        PresetLocationSection(
            selection = localRegion,
            authorized = locationAuthorized,
            isResolving = isResolvingLocation,
            onSelectionChange = { next -> locationHost?.setSelection?.invoke(next) },
            onUseMyLocation = {
                locationHost?.let { host -> scope.launch { locationSession.useMyLocation(host) } }
            },
            onOpenLocationPage = onOpenPresetLocation,
        )
    }
    PresetLocationSessionAlerts(
        errorMessage = locationError,
        showOpenSettingsAlert = showOpenSettings,
        onDismissError = locationSession::clearError,
        onDismissOpenSettings = locationSession::dismissOpenSettingsAlert,
        onOpenAppSettings = onOpenAppSettings,
    )
}

@Composable
internal fun RadioRepeatModeRow(
    supported: Boolean,
    clientRepeat: Boolean,
    radioWriteInFlight: Boolean,
    isDeviceConnected: Boolean,
    currentSnapshot: () -> RadioDeviceSnapshot?,
    latestSnapshot: () -> RadioDeviceSnapshot? = { null },
    onEnableRepeatMode: suspend () -> Unit,
    onDisableRepeatMode: suspend () -> Unit,
    onInFlight: (Boolean) -> Unit,
    onError: (String?) -> Unit,
    onSnapshot: (RadioDeviceSnapshot?) -> Unit,
    settingsErrorText: (Throwable) -> String,
    retryAlert: RetryAlertState,
    onMaxRetriesExceeded: () -> Unit,
) {
    if (!supported) return
    var showRepeatConfirm by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val writeHost = remember(retryAlert, onError, settingsErrorText, onMaxRetriesExceeded) {
        SettingsWriteHost(retryAlert, onError, settingsErrorText, onMaxRetriesExceeded)
    }
    fun writeRepeat(enabled: Boolean) {
        scope.launchSettingsWrite(
            callbacks = writeHost,
            inFlight = radioWriteInFlight,
            onBusy = onInFlight,
            onRetry = { writeRepeat(enabled) },
        ) {
            if (enabled) onEnableRepeatMode() else onDisableRepeatMode()
            val refreshed = latestSnapshot()?.takeIf { it.clientRepeat == enabled }
            onSnapshot(refreshed ?: radioSnapshotAfterRepeatToggle(currentSnapshot(), enabled))
        }
    }
    PreferenceHubSegmentedGroup(
        modifier = Modifier.padding(top = PreferenceHubSectionGap),
    ) {
        row {
            SettingsToggleRow(
                label = stringResource(R.string.settings_radio_repeat_mode),
                checked = clientRepeat,
                onCheckedChange = { newValue ->
                    if (newValue) {
                        showRepeatConfirm = true
                    } else {
                        writeRepeat(false)
                    }
                },
                supporting = stringResource(R.string.settings_radio_repeat_mode_footer),
                enabled = !radioWriteInFlight,
                isRadioReady = isDeviceConnected,
                accessibilityHint = stringResource(R.string.settings_radio_repeat_mode_accessibility_hint),
                modifier = Modifier.radioConnectionHint(isDeviceConnected),
            )
        }
    }
    if (showRepeatConfirm) {
        ConfirmAlertDialog(
            title = stringResource(R.string.settings_radio_repeat_mode_confirm_title),
            message = stringResource(R.string.settings_radio_repeat_mode_confirm_message),
            confirmLabel = stringResource(R.string.settings_radio_repeat_mode_confirm_enable),
            dismissLabel = stringResource(R.string.localizable_common_cancel),
            onConfirm = {
                showRepeatConfirm = false
                writeRepeat(true)
            },
            onDismiss = { showRepeatConfirm = false },
        )
    }
}

@Composable
internal fun RadioPresetSections(
    repeatEnabled: Boolean,
    byRepeatSection: Map<String?, List<RadioPreset>>,
    byRegion: Map<RadioRegion, List<RadioPreset>>,
    currentPresetId: String?,
    isDeviceConnected: Boolean,
    radioWriteInFlight: Boolean,
    onSelect: (RadioPreset) -> Unit,
) {
    val enabled = isDeviceConnected && !radioWriteInFlight
    if (repeatEnabled) {
        for ((header, presets) in byRepeatSection) {
            PresetSection(
                title = header,
                presets = presets,
                currentPresetId = currentPresetId,
                enabled = enabled,
                isDeviceConnected = isDeviceConnected,
                onSelect = onSelect,
            )
        }
    } else {
        for (regionEntry in RadioRegion.entries) {
            val presets = byRegion[regionEntry].orEmpty()
            if (presets.isEmpty()) continue
            PresetSection(
                title = regionEntry.displayName,
                presets = presets,
                currentPresetId = currentPresetId,
                enabled = enabled,
                isDeviceConnected = isDeviceConnected,
                onSelect = onSelect,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun PresetSection(
    title: String?,
    presets: List<RadioPreset>,
    currentPresetId: String?,
    enabled: Boolean,
    isDeviceConnected: Boolean,
    onSelect: (RadioPreset) -> Unit,
) {
    PreferenceHubSegmentedSection(
        modifier = Modifier.padding(top = PreferenceHubSectionGap),
        title = title,
        titleEnabled = enabled,
        contentModifier = Modifier.selectableGroup(),
    ) {
        presets.forEachIndexed { index, preset ->
            PresetRow(
                preset = preset,
                selected = currentPresetId == preset.id,
                enabled = enabled,
                isRadioReady = isDeviceConnected,
                shapes = ListItemDefaults.segmentedShapes(index = index, count = presets.size),
                onSelect = { if (currentPresetId != preset.id) onSelect(preset) },
            )
        }
    }
}

@Composable
fun RadioPresetListItem(preset: RadioPreset, selected: Boolean, enabled: Boolean, modifier: Modifier = Modifier) {
    val headlineColor = presetContentColor(enabled, MaterialTheme.colorScheme.onSurface)
    val detailColor = presetContentColor(enabled, MaterialTheme.colorScheme.onSurfaceVariant)
    ListItem(
        supportingContent = {
            Text(
                text = preset.detailLine(),
                style = MaterialTheme.typography.bodySmall,
                color = detailColor,
            )
        },
        leadingContent = {
            RadioButton(selected = selected, onClick = null, enabled = enabled)
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = modifier,
    ) { Text(text = preset.name, color = headlineColor) }
}

private fun presetContentColor(enabled: Boolean, color: Color): Color = if (enabled) {
    color
} else {
    color.copy(alpha = DISABLED_CONTENT_ALPHA)
}

@Immutable
internal data class RadioPresetWrite(
    val preset: RadioPreset,
    val repeatEnabled: Boolean,
    val inFlight: Boolean,
    val snapshot: RadioDeviceSnapshot,
    val onApplyPreset: suspend (RadioPreset) -> Unit,
    val onApplyRepeatPreset: suspend (RadioPreset) -> Unit,
    val otherParamsProvider: () -> DeviceOtherParamsSnapshot?,
    val onInFlight: (Boolean) -> Unit,
    override val onError: (String?) -> Unit,
    val onSnapshot: (RadioDeviceSnapshot) -> Unit,
    val onOtherParams: (DeviceOtherParamsSnapshot?) -> Unit,
    override val settingsErrorText: (Throwable) -> String,
    override val retryAlert: RetryAlertState,
    override val onMaxRetriesExceeded: () -> Unit,
) : SettingsWriteCallbacks

internal fun launchRadioPresetApply(scope: CoroutineScope, request: RadioPresetWrite) {
    if (request.inFlight) return
    request.onInFlight(true)
    request.onError(null)
    scope.launchRetryableSettingsWrite(
        report = request.settingsWriteReport { launchRadioPresetApply(scope, request) },
        onFinished = { request.onInFlight(false) },
    ) {
        if (request.repeatEnabled) {
            request.onApplyRepeatPreset(request.preset)
            request.onSnapshot(request.snapshot.copy(frequencyKHz = request.preset.frequencyKHz))
        } else {
            request.onApplyPreset(request.preset)
            request.onSnapshot(
                request.snapshot.copy(
                    frequencyKHz = request.preset.frequencyKHz,
                    bandwidthHz = request.preset.bandwidthHz,
                    spreadingFactor = request.preset.spreadingFactor,
                    codingRate = request.preset.codingRate,
                    appliedRadioPresetID = request.preset.id,
                ),
            )
            request.onOtherParams(request.otherParamsProvider())
        }
    }
}

@Composable
internal fun PathHashModeSection(
    snapshot: DeviceOtherParamsSnapshot,
    enabled: Boolean,
    onSetPathHashWidth: suspend (width: RoutingHashWidth) -> Unit,
    onMaxRetriesExceeded: () -> Unit,
    onWriteInFlight: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val retryAlert = rememberRetryAlertState()
    val settingsErrorText = rememberSettingsErrorText()
    val scope = rememberCoroutineScope()
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var isSaving by remember { mutableStateOf(false) }
    var localWidth by remember(snapshot.pathHashMode) {
        mutableStateOf(RoutingHashWidth.fromWireMode(snapshot.pathHashMode) ?: RoutingHashWidth.ONE_BYTE)
    }

    val writeHost = remember(retryAlert, settingsErrorText, onMaxRetriesExceeded) {
        SettingsWriteHost(retryAlert, { errorMessage = it }, settingsErrorText, onMaxRetriesExceeded)
    }

    fun save(width: RoutingHashWidth) {
        scope.launchSettingsWrite(
            callbacks = writeHost,
            onBusy = { busy ->
                isSaving = busy
                onWriteInFlight(busy)
            },
            onRetry = { save(width) },
        ) {
            onSetPathHashWidth(width)
            localWidth = width
        }
    }

    Column(modifier.fillMaxWidth()) {
        val choicesEnabled = enabled && !isSaving
        PreferenceHubSegmentedGroup(
            title = stringResource(R.string.settings_path_hash_mode_header),
            contentModifier = Modifier.selectableGroup(),
        ) {
            row {
                Text(
                    text = stringResource(R.string.settings_path_hash_mode_label),
                    style = MaterialTheme.typography.bodyLarge,
                    color = hashChoiceColor(choicesEnabled),
                    modifier = Modifier.padding(PreferenceHubCardPadding),
                )
            }
            RoutingHashWidth.entries.forEach { option ->
                item { shapes ->
                    PreferenceHubSegmentedRadioRow(
                        label = pathHashModeLabel(option),
                        selected = localWidth == option,
                        shapes = shapes,
                        enabled = choicesEnabled,
                        modifier = Modifier.radioConnectionHint(enabled),
                        onSelect = { if (localWidth != option) save(option) },
                    )
                }
            }
        }
        PreferenceHubFooter(
            stringResource(R.string.settings_path_hash_mode_footer),
        )
    }
    SettingsWriteFeedback(retryAlert, errorMessage) { errorMessage = null }
}

@Composable
private fun hashChoiceColor(enabled: Boolean) = if (enabled) {
    MaterialTheme.colorScheme.onSurface
} else {
    MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
}

@Composable
private fun pathHashModeLabel(width: RoutingHashWidth): String = when (width) {
    RoutingHashWidth.ONE_BYTE -> stringResource(R.string.settings_path_hash_mode_one_byte)
    RoutingHashWidth.TWO_BYTE -> stringResource(R.string.settings_path_hash_mode_two_bytes)
    RoutingHashWidth.THREE_BYTE -> stringResource(R.string.settings_path_hash_mode_three_bytes)
}

@Composable
internal fun AdvancedRadioSection(
    snapshot: RadioDeviceSnapshot,
    isDeviceConnected: Boolean,
    radioWriteInFlight: Boolean,
    onRadioWriteInFlightChange: (Boolean) -> Unit,
    onApply: suspend (ManualRadioParams) -> Unit,
    onMaxRetriesExceeded: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val settingsErrorText = rememberSettingsErrorText()
    val scope = rememberCoroutineScope()
    val seeded = remember(snapshot) { snapshot.toFormTexts() }
    var frequencyText by remember(seeded) { mutableStateOf(seeded.frequencyMHz) }
    var bandwidthText by remember(seeded) { mutableStateOf(seeded.bandwidthKHz) }
    var sfText by remember(seeded) { mutableStateOf(seeded.spreadingFactor) }
    var crText by remember(seeded) { mutableStateOf(seeded.codingRate) }
    var txText by remember(seeded) { mutableStateOf(seeded.txPower) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var appliedOk by remember { mutableStateOf(false) }
    val invalidInputMessage = stringResource(R.string.settings_advanced_radio_invalid_input)
    val retryAlert = rememberRetryAlertState()
    val repeatEnabled = snapshot.clientRepeat
    val frequencyEnabled = !radioWriteInFlight && !repeatEnabled

    val writeHost = remember(retryAlert, settingsErrorText, onMaxRetriesExceeded) {
        SettingsWriteHost(retryAlert, { errorMessage = it }, settingsErrorText, onMaxRetriesExceeded)
    }

    fun applyManualParams(params: ManualRadioParams) {
        scope.launchAppliedSettingsWrite(
            callbacks = writeHost,
            onBusy = onRadioWriteInFlightChange,
            onApplied = { appliedOk = it },
            retry = { applyManualParams(params) },
        ) {
            onApply(params)
        }
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PreferenceHubCard(
            title = stringResource(R.string.settings_advanced_radio_header),
        ) {
            AppOutlinedTextField(
                value = frequencyText,
                onValueChange = {
                    frequencyText = it
                    appliedOk = false
                },
                label = { Text(stringResource(R.string.settings_advanced_radio_frequency)) },
                placeholder = { Text(stringResource(R.string.settings_advanced_radio_frequency_placeholder)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubCardPadding),
                enabled = frequencyEnabled,
            )
            LoRaModulationPickers(
                copy = LoRaModulationCopy.LOCAL_RADIO,
                bandwidthSelectedLabel = RadioOptions.formatBandwidthKHz(
                    bandwidthText.toDoubleOrNull() ?: RadioOptions.bandwidthsKHz.first(),
                ),
                spreadingFactorText = sfText,
                codingRateText = crText,
                enabled = !radioWriteInFlight,
                onBandwidth = {
                    bandwidthText = it.toString()
                    appliedOk = false
                },
                onSpreadingFactor = {
                    sfText = it.toString()
                    appliedOk = false
                },
                onCodingRate = {
                    crText = it.toString()
                    appliedOk = false
                },
            )
            AppOutlinedTextField(
                value = txText,
                onValueChange = {
                    txText = it
                    appliedOk = false
                },
                label = { Text(stringResource(R.string.settings_advanced_radio_tx_power)) },
                placeholder = { Text(stringResource(R.string.settings_advanced_radio_tx_power_placeholder)) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubCardPadding),
                enabled = !radioWriteInFlight,
            )

            Button(
                onClick = {
                    val parsed = parseManualRadioParams(
                        texts = ManualRadioFormTexts(
                            frequencyMHz = frequencyText,
                            bandwidthKHz = bandwidthText,
                            spreadingFactor = sfText,
                            codingRate = crText,
                            txPower = txText,
                        ),
                        maxTxPower = snapshot.maxTxPower,
                        clientRepeat = null,
                    )
                    when (parsed) {
                        ManualRadioParseResult.Invalid -> {
                            errorMessage = invalidInputMessage
                            appliedOk = false
                        }
                        is ManualRadioParseResult.Ok -> applyManualParams(parsed.params)
                    }
                },
                enabled = advancedSettingsCanApply(
                    isDeviceConnected = isDeviceConnected,
                    settingsModified = advancedRadioSettingsModified(
                        current = ManualRadioFormTexts(
                            frequencyMHz = frequencyText,
                            bandwidthKHz = bandwidthText,
                            spreadingFactor = sfText,
                            codingRate = crText,
                            txPower = txText,
                        ),
                        seeded = seeded,
                        clientRepeat = snapshot.clientRepeat,
                        snapshotClientRepeat = snapshot.clientRepeat,
                        supportsClientRepeat = snapshot.supportsClientRepeat,
                    ),
                    isApplying = radioWriteInFlight,
                    showSuccess = appliedOk,
                ),
                modifier = Modifier
                    .preferenceHubCardAction()
                    .radioConnectionHint(isDeviceConnected),
            ) {
                AdvancedApplyButtonLabel(
                    isApplying = radioWriteInFlight,
                    label = stringResource(R.string.settings_advanced_radio_apply),
                )
            }
        }
        PreferenceHubFooter(
            stringResource(R.string.settings_advanced_radio_footer),
        )
        if (repeatEnabled) {
            PreferenceHubFooter(
                stringResource(R.string.settings_advanced_radio_frequency_repeat_mode_footer),
            )
        }
    }

    SettingsWriteFeedback(retryAlert, errorMessage) { errorMessage = null }
}

@Composable
internal fun AdvancedApplyButtonLabel(isApplying: Boolean, label: String) {
    if (isApplying) {
        FilledButtonProgress()
    }
    Text(label)
}
