package one.meshcore.settings.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import one.meshcore.backup.RegionSelection
import one.meshcore.backup.toPresetLocation
import one.meshcore.backup.toRegionSelection
import one.meshcore.chat.translation.platformPreferredLanguage
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.RegionalAreas
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import one.meshcore.map.countryDisplayName
import one.meshcore.map.regionDisplayName
import one.meshcore.map.subdivisionDisplayName
import one.meshcore.map.ui.LocationPickerScreen
import one.meshcore.model.PresetLocation
import one.meshcore.settings.DeviceGpsState
import one.meshcore.settings.GpsSource
import one.meshcore.settings.LocationSettingsSnapshot
import one.meshcore.settings.PresetLocationHost
import one.meshcore.settings.PresetLocationPolicy
import one.meshcore.settings.PresetLocationSession
import one.meshcore.ui.ActivityUiHost
import one.meshcore.ui.AppSearchField
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.ConnectedToggleGroup
import one.meshcore.ui.ExpressiveSheetContent
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.OnboardingPermission
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.pickerSheetSizeModifier
import one.meshcore.ui.preferenceHubScroll
import one.meshcore.ui.radioConnectionHint

@Composable
internal fun LocationSettingsScreen(
    viewModel: LocationSettingsViewModel,
    uiBridge: ActivityUiHost = LocalActivityUiHost.current,
    onMaxRetriesExceeded: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val isDeviceConnected = connectionState.isReady
    val radioId = viewModel.currentRadioId()?.value
    val settingsErrorText = rememberSettingsErrorText()
    var showPicker by remember { mutableStateOf(false) }

    LaunchedEffect(radioId, viewModel) {
        viewModel.loadPreferences()
    }
    LaunchedEffect(uiState.autoUpdateLocation, uiState.gpsSource, uiState.deviceGps.isEnabled, viewModel) {
        viewModel.pollDeviceGpsWhileNeeded()
    }

    if (
        LocationPickerCover(
            visible = showPicker,
            snapshot = uiState.snapshot,
            locationService = viewModel.locationService,
            isRadioReady = isDeviceConnected,
            onSave = viewModel::persistManualCoordinate,
            onCancel = { showPicker = false },
            modifier = modifier.fillMaxSize(),
        )
    ) {
        return
    }

    val snap = uiState.snapshot
    if (snap == null) {
        SettingsNoDeviceEmpty(modifier.fillMaxSize().padding(PreferenceHubCardPadding))
        return
    }

    LocationSettingsBody(
        snap = snap,
        autoUpdateLocation = uiState.autoUpdateLocation,
        gpsSource = uiState.gpsSource,
        deviceGps = uiState.deviceGps,
        isSaving = uiState.isSaving,
        isDeviceConnected = isDeviceConnected,
        onOpenPicker = { showPicker = true },
        onShareChange = { enabled -> viewModel.writeAdvertPolicy(share = enabled) },
        onAutoUpdateChange = { enabled ->
            viewModel.handleAutoUpdateChange(enabled) {
                uiBridge.permissions.request(OnboardingPermission.LOCATION)
            }
        },
        onGpsSourceChange = { source ->
            viewModel.handleGpsSourceChange(source) {
                uiBridge.permissions.request(OnboardingPermission.LOCATION)
            }
        },
        onDeviceGpsToggle = viewModel::handleDeviceGpsToggle,
        modifier = modifier,
    )
    LocationDeniedAlert(
        visible = uiState.showLocationDeniedAlert,
        onDismiss = viewModel::dismissLocationDeniedAlert,
        onOpenSettings = uiBridge::openAppSettings,
    )
    uiState.retryPrompt?.let { prompt ->
        RetryDialog(
            message = settingsErrorText(prompt.error),
            maxed = prompt.isMaxRetriesExceeded,
            onRetry = viewModel::retryPendingWrite,
            onCancel = viewModel::dismissRetry,
            onAcknowledgeMax = { viewModel.acknowledgeMaxRetries(onMaxRetriesExceeded) },
        )
    }
    uiState.error?.let { error ->
        ThreadErrorDialog(message = settingsErrorText(error), onDismiss = viewModel::dismissError)
    }
}

@Composable
internal fun LocationPickerCover(
    visible: Boolean,
    snapshot: LocationSettingsSnapshot?,
    locationService: LocationService?,
    isRadioReady: Boolean,
    onSave: suspend (LatLng) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier,
): Boolean {
    if (!visible) return false
    val initial = snapshot?.takeIf { it.hasLocation }?.let { LatLng(it.latitude, it.longitude) }
    LocationPickerScreen(
        initial = initial,
        locationService = locationService,
        onSave = onSave,
        onCancel = onCancel,
        isRadioReady = isRadioReady,
        modifier = modifier,
    )
    return true
}

@Composable
internal fun LocationSettingsBody(
    snap: LocationSettingsSnapshot,
    autoUpdateLocation: Boolean,
    gpsSource: GpsSource,
    deviceGps: DeviceGpsState,
    isSaving: Boolean,
    isDeviceConnected: Boolean,
    onOpenPicker: () -> Unit,
    onShareChange: (Boolean) -> Unit,
    onAutoUpdateChange: (Boolean) -> Unit,
    onGpsSourceChange: (GpsSource) -> Unit,
    onDeviceGpsToggle: (Boolean) -> Unit,
    modifier: Modifier,
) {
    Column(modifier.preferenceHubScroll()) {
        LocationCoordinateCard(
            snap = snap,
            isSaving = isSaving,
            isDeviceConnected = isDeviceConnected,
            autoUpdateLocation = autoUpdateLocation,
            onOpenPicker = onOpenPicker,
        )

        PreferenceHubSegmentedGroup(modifier = Modifier.padding(top = PreferenceHubSectionGap)) {
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_node_share_location_publicly),
                    checked = snap.shareLocationPublicly,
                    enabled = !isSaving,
                    isRadioReady = isDeviceConnected,
                    onCheckedChange = onShareChange,
                    leadingIcon = AppIcons.LocationOn,
                )
            }
            row {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_location_auto_update),
                    checked = autoUpdateLocation,
                    enabled = !isSaving,
                    isRadioReady = isDeviceConnected,
                    onCheckedChange = onAutoUpdateChange,
                    leadingIcon = AppIcons.MyLocation,
                )
            }
            if (autoUpdateLocation) {
                row {
                    GpsSourceRow(
                        source = gpsSource,
                        deviceHasGps = deviceGps.isSupported,
                        enabled = isDeviceConnected && !isSaving,
                        onSelect = onGpsSourceChange,
                    )
                }
            }
        }
        PreferenceHubFooter(stringResource(R.string.settings_location_footer))

        if (deviceGps.isSupported) {
            PreferenceHubSegmentedGroup(
                modifier = Modifier.padding(top = PreferenceHubSectionGap),
                title = stringResource(R.string.settings_location_device_gps_header),
            ) {
                row {
                    SettingsToggleRow(
                        label = stringResource(R.string.settings_location_device_gps_toggle),
                        checked = deviceGps.isEnabled,
                        enabled = !isSaving,
                        isRadioReady = isDeviceConnected,
                        onCheckedChange = onDeviceGpsToggle,
                        leadingIcon = AppIcons.MyLocation,
                    )
                }
            }
            PreferenceHubFooter(stringResource(R.string.settings_location_device_gps_footer))
        }
    }
}

@Composable
private fun LocationCoordinateCard(
    snap: LocationSettingsSnapshot,
    isSaving: Boolean,
    isDeviceConnected: Boolean,
    autoUpdateLocation: Boolean,
    onOpenPicker: () -> Unit,
) {
    PreferenceHubSegmentedGroup {
        row {
            val figure = if (snap.hasLocation) {
                R.string.settings_node_location_set
            } else {
                R.string.settings_node_location_not_set
            }
            val rowEnabled = isDeviceConnected && !isSaving && !autoUpdateLocation
            val headlineColor = locationContentColor(rowEnabled, MaterialTheme.colorScheme.onSurface)
            val figureColor = locationContentColor(rowEnabled, MaterialTheme.colorScheme.onSurfaceVariant)
            ListItem(
                leadingContent = {
                    if (rowEnabled) {
                        Icon(painter = painterResource(AppIcons.Place), contentDescription = null)
                    } else {
                        Icon(painter = painterResource(AppIcons.Place), contentDescription = null, tint = headlineColor)
                    }
                },
                trailingContent = {
                    Text(
                        text = stringResource(figure),
                        style = MaterialTheme.typography.bodyMedium,
                        color = figureColor,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier
                    .clickable(enabled = rowEnabled, onClick = onOpenPicker)
                    .radioConnectionHint(isDeviceConnected),
            ) {
                Text(
                    text = stringResource(R.string.settings_node_set_location),
                    color = headlineColor,
                )
            }
        }
    }
}

private fun locationContentColor(enabled: Boolean, color: Color): Color = if (enabled) {
    color
} else {
    color.copy(alpha = DISABLED_CONTENT_ALPHA)
}

@Composable
internal fun LocationDeniedAlert(visible: Boolean, onDismiss: () -> Unit, onOpenSettings: () -> Unit) {
    if (!visible) return
    ConfirmAlertDialog(
        title = stringResource(R.string.onboarding_permissions_location_alert_title),
        message = stringResource(R.string.onboarding_permissions_location_alert_message),
        confirmLabel = stringResource(R.string.onboarding_permissions_location_alert_open_settings),
        dismissLabel = stringResource(R.string.localizable_common_cancel),
        onConfirm = {
            onDismiss()
            onOpenSettings()
        },
        onDismiss = onDismiss,
    )
}

@Composable
private fun GpsSourceRow(source: GpsSource, deviceHasGps: Boolean, enabled: Boolean, onSelect: (GpsSource) -> Unit) {
    if (!deviceHasGps) {
        ListItem(
            trailingContent = {
                Text(
                    text = stringResource(R.string.settings_location_gps_source_phone),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.settings_location_gps_source)) }
        return
    }
    Text(
        text = stringResource(R.string.settings_location_gps_source),
        style = MaterialTheme.typography.labelLarge,
        color = gatedContentColor(enabled, MaterialTheme.colorScheme.onSurfaceVariant),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PreferenceHubCardPadding)
            .padding(bottom = 8.dp),
    )
    ConnectedToggleGroup(
        items = GpsSource.entries,
        selected = source,
        onSelect = onSelect,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PreferenceHubCardPadding)
            .padding(bottom = PreferenceHubCardPadding),
        label = { option ->
            when (option) {
                GpsSource.PHONE -> stringResource(R.string.settings_location_gps_source_phone)
                GpsSource.DEVICE -> stringResource(R.string.settings_location_gps_source_device)
            }
        },
    )
}

@Composable
internal fun PresetLocationSection(
    selection: RegionSelection?,
    authorized: Boolean,
    isResolving: Boolean,
    onSelectionChange: (RegionSelection?) -> Unit,
    onUseMyLocation: () -> Unit,
    onOpenLocationPage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val expanded = PresetLocationPolicy.shouldExpandOnRadio(authorized, selection)
    val footer = stringResource(R.string.settings_radio_preset_location_footer)
    Column(modifier.fillMaxWidth()) {
        if (expanded) {
            PreferenceHubCard {
                RegionPickerRows(selection = selection, onSelectionChange = onSelectionChange)
                PresetLocationUseMyLocationButton(
                    isResolving = isResolving,
                    locatingLabel = stringResource(R.string.settings_radio_preset_location_use_my_location_locating),
                    actionLabel = stringResource(R.string.onboarding_region_use_my_location),
                    onClick = onUseMyLocation,
                    modifier = Modifier.padding(horizontal = PreferenceHubCardPadding),
                )
            }
        } else {
            val detail = if (selection != null) {
                regionDisplayName(selection)
            } else {
                stringResource(R.string.settings_radio_preset_location_not_set)
            }
            PreferenceHubSegmentedGroup {
                row {
                    ListItem(
                        trailingContent = {
                            Text(
                                text = detail,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenLocationPage),
                    ) { Text(stringResource(R.string.settings_radio_preset_location)) }
                }
            }
        }
        PreferenceHubFooter(footer)
    }
}

@Composable
fun PresetLocationScreen(
    location: PresetLocation?,
    isResolving: Boolean,
    onLocationChange: (PresetLocation?) -> Unit,
    onUseMyLocation: () -> Unit,
    modifier: Modifier = Modifier,
) = PresetLocationScreen(
    selection = location?.toRegionSelection(),
    isResolving = isResolving,
    onSelectionChange = { onLocationChange(it?.toPresetLocation()) },
    onUseMyLocation = onUseMyLocation,
    modifier = modifier,
)

@Composable
fun PresetLocationScreen(
    selection: RegionSelection?,
    isResolving: Boolean,
    onSelectionChange: (RegionSelection?) -> Unit,
    onUseMyLocation: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.preferenceHubScroll()) {
        PreferenceHubCard {
            RegionPickerRows(selection = selection, onSelectionChange = onSelectionChange)
            PresetLocationUseMyLocationButton(
                isResolving = isResolving,
                locatingLabel = stringResource(R.string.settings_radio_preset_location_use_my_location_locating),
                actionLabel = stringResource(R.string.onboarding_region_use_my_location),
                onClick = onUseMyLocation,
                modifier = Modifier.padding(horizontal = PreferenceHubCardPadding),
            )
        }
        PreferenceHubFooter(
            stringResource(R.string.settings_radio_preset_location_footer),
        )
    }
}

@Composable
internal fun PresetLocationSessionAlerts(
    errorMessage: String?,
    showOpenSettingsAlert: Boolean,
    onDismissError: () -> Unit,
    onDismissOpenSettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    errorMessage?.let { message ->
        ThreadErrorDialog(message = message, onDismiss = onDismissError)
    }
    if (showOpenSettingsAlert) {
        ConfirmAlertDialog(
            title = stringResource(R.string.onboarding_permissions_location_alert_title),
            message = stringResource(R.string.settings_radio_preset_location_denied),
            confirmLabel = stringResource(R.string.onboarding_permissions_location_alert_open_settings),
            dismissLabel = stringResource(R.string.localizable_common_cancel),
            onConfirm = {
                onDismissOpenSettings()
                onOpenAppSettings()
            },
            onDismiss = onDismissOpenSettings,
        )
    }
}

@Composable
internal fun PresetLocationDestination(
    region: RegionSelection?,
    locationService: LocationService?,
    onSetRegionSelection: suspend (RegionSelection) -> Unit,
    resolveRegion: suspend () -> RegionSelection?,
    onOpenAppSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var localRegion by remember { mutableStateOf(region) }
    LaunchedEffect(region) { localRegion = region }
    val session = remember { PresetLocationSession() }
    val isResolving by session.isResolving.collectAsStateWithLifecycle()
    val errorMessage by session.errorMessage.collectAsStateWithLifecycle()
    val showOpenSettings by session.showOpenSettingsAlert.collectAsStateWithLifecycle()
    val lookupMissMessage = stringResource(R.string.settings_radio_preset_location_use_my_location_failure)

    fun locationHost(): PresetLocationHost? {
        val service = locationService ?: return null
        return PresetLocationHost(
            locationService = service,
            current = { localRegion },
            setSelection = { next ->
                if (next != null) {
                    localRegion = next
                    scope.launch { onSetRegionSelection(next) }
                }
            },
            resolve = resolveRegion,
            lookupMissMessage = lookupMissMessage,
        )
    }

    LaunchedEffect(locationService, localRegion?.toPresetLocation()?.source) {
        locationService?.refreshAuthorization()
        val host = locationHost() ?: return@LaunchedEffect
        session.resolveOnAppear(host)
    }

    PresetLocationScreen(
        location = localRegion?.toPresetLocation(),
        isResolving = isResolving,
        onLocationChange = { next ->
            val converted = next?.toRegionSelection()
            if (converted != null) {
                localRegion = converted
                scope.launch { onSetRegionSelection(converted) }
            }
        },
        onUseMyLocation = {
            locationHost()?.let { host ->
                scope.launch { session.useMyLocation(host) }
            }
        },
        modifier = modifier,
    )
    PresetLocationSessionAlerts(
        errorMessage = errorMessage,
        showOpenSettingsAlert = showOpenSettings,
        onDismissError = session::clearError,
        onDismissOpenSettings = session::dismissOpenSettingsAlert,
        onOpenAppSettings = onOpenAppSettings,
    )
}

@Composable
fun RegionPickerRows(
    selection: RegionSelection?,
    onSelectionChange: (RegionSelection?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val notSet = stringResource(R.string.settings_radio_preset_location_not_set)
    val countryId = selection?.countryCode
    var sheet by remember { mutableStateOf<RegionPickerSheet?>(null) }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        RegionPickerRow(
            label = stringResource(R.string.onboarding_region_country),
            value = countryId?.let { countryDisplayName(it) } ?: notSet,
            onClick = { sheet = RegionPickerSheet.COUNTRY },
        )
        if (RegionalAreas.showsSubdivisionPicker(countryId)) {
            RegionPickerRow(
                label = administrativeAreaTitle(countryId),
                value = selection?.administrativeAreaCode?.let { subdivisionDisplayName(it) } ?: notSet,
                onClick = { sheet = RegionPickerSheet.SUBDIVISION },
            )
        }
    }

    when (sheet) {
        RegionPickerSheet.COUNTRY -> CountryPickerSheet(
            selectedCountry = countryId,
            onSelect = { id ->
                RegionSelection.afterChoosingCountry(newCountry = id, current = selection)
                    ?.let(onSelectionChange)
                sheet = null
            },
            onDismiss = { sheet = null },
        )
        RegionPickerSheet.SUBDIVISION -> SubdivisionPickerSheet(
            country = countryId,
            selectedSubdivision = selection?.administrativeAreaCode,
            onSelect = { id ->
                RegionSelection.afterChoosingSubdivision(newSubdivision = id, current = selection)
                    ?.let(onSelectionChange)
                sheet = null
            },
            onDismiss = { sheet = null },
        )
        null -> Unit
    }
}

@Composable
private fun administrativeAreaTitle(countryCode: String?): String =
    when (RegionalAreas.administrativeAreaKind(countryCode)) {
        RegionalAreas.AdministrativeAreaKind.PROVINCE ->
            stringResource(R.string.onboarding_region_province)
        RegionalAreas.AdministrativeAreaKind.STATE ->
            stringResource(R.string.onboarding_region_state)
    }

@Composable
private fun RegionPickerRow(label: String, value: String, onClick: () -> Unit) {
    ListItem(
        trailingContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(REGION_FIGURE_GAP),
            ) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Icon(
                    painter = painterResource(AppIcons.ExpandMore),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick, role = Role.Button),
    ) { Text(label) }
}

@Composable
private fun CountryPickerSheet(selectedCountry: String?, onSelect: (String) -> Unit, onDismiss: () -> Unit) {
    val countries = remember { RegionalAreas.countriesSortedByLocalizedName(platformPreferredLanguage()) }
    val options = countries.map { it.id to countryDisplayName(it.id) }
    RegionSearchSheet(
        title = stringResource(R.string.onboarding_region_country),
        selectedId = selectedCountry,
        options = options,
        onSelect = onSelect,
        onDismiss = onDismiss,
    )
}

@Composable
private fun SubdivisionPickerSheet(
    country: String?,
    selectedSubdivision: String?,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val options = RegionalAreas.subdivisions(country)
        .map { it.id to subdivisionDisplayName(it.id) }
        .sortedBy { it.second }
    RegionSearchSheet(
        title = administrativeAreaTitle(country),
        selectedId = selectedSubdivision,
        options = options,
        onSelect = onSelect,
        onDismiss = onDismiss,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RegionSearchSheet(
    title: String,
    selectedId: String?,
    options: List<Pair<String, String>>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val filtered = remember(options, search) {
        filteredRegionPickerOptions(options, search)
    }
    McModalBottomSheet(onDismiss = onDismiss) {
        ExpressiveSheetContent(modifier = pickerSheetSizeModifier(SHEET_HEIGHT_FRACTION)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            AppSearchField(
                value = search,
                onValueChange = { search = it },
                placeholder = stringResource(R.string.android_localizable_common_search),
            )
            if (filtered.isEmpty()) {
                Box(
                    Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.contacts_list_empty_search_title),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(24.dp),
                    )
                }
            } else {
                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    items(
                        items = filtered,
                        key = { it.first },
                        contentType = { "timezone-option" },
                    ) { (id, label) ->
                        ListItem(
                            leadingContent = {
                                RadioButton(selected = id == selectedId, onClick = null)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = id == selectedId,
                                    role = Role.RadioButton,
                                    onClick = { onSelect(id) },
                                ),
                        ) { Text(label) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PresetLocationUseMyLocationButton(
    isResolving: Boolean,
    locatingLabel: String,
    actionLabel: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = !isResolving,
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Text(if (isResolving) locatingLabel else actionLabel)
    }
}

internal fun filteredRegionPickerOptions(
    options: List<Pair<String, String>>,
    search: String,
): List<Pair<String, String>> {
    if (search.isEmpty()) return options
    return options.filter { it.second.containsIgnoringCaseAndDiacritics(search) }
}

private enum class RegionPickerSheet { COUNTRY, SUBDIVISION }

private val REGION_FIGURE_GAP = 4.dp

private const val SHEET_HEIGHT_FRACTION = 0.85f
