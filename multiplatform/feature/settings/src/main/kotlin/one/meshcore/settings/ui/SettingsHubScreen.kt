package one.meshcore.settings.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import one.meshcore.backup.RegionSelection
import one.meshcore.billing.SideloadDistribution
import one.meshcore.chat.translation.platformLanguageDisplayName
import one.meshcore.chat.translation.platformPreferredLanguage
import one.meshcore.connection.ConnectionSettingsSnapshot
import one.meshcore.connection.TransportType
import one.meshcore.core.resources.R
import one.meshcore.map.regionDisplayName
import one.meshcore.navigation.SettingsDestination
import one.meshcore.navigation.SettingsDestination.App
import one.meshcore.navigation.SettingsDestination.Device
import one.meshcore.navigation.SettingsDestination.Filtering
import one.meshcore.navigation.SettingsDestination.Preferences
import one.meshcore.quickreplies.ui.QuickRepliesSettingsContent
import one.meshcore.settings.DemoModeStore
import one.meshcore.settings.LocationSettingsSnapshot
import one.meshcore.settings.RadioDeviceSnapshot
import one.meshcore.settings.RadioPresets
import one.meshcore.settings.RadioWifiViewModel
import one.meshcore.theme.AppTheme
import one.meshcore.ui.ActivityUiHost
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.LocalPreferenceHubContentPadding
import one.meshcore.ui.LocalShellContentRole
import one.meshcore.ui.OnboardingPermission
import one.meshcore.ui.PlaceholderPane
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubList
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedSection
import one.meshcore.ui.ShellContentRole
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubEdgeFill
import one.meshcore.ui.preferenceHubSegmentedColors

@Composable
fun SettingsHubListScreen(
    selected: SettingsDestination?,
    onSelect: (SettingsDestination?) -> Unit,
    onConnectDevice: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: SettingsHubScreenViewModel = metroViewModel(),
) {
    val contentRole = LocalShellContentRole.current
    val hubListState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    SettingsHubList(
        viewModel = viewModel,
        selected = if (contentRole == ShellContentRole.WideList) selected else null,
        onSelect = onSelect,
        listState = hubListState,
        onConnectDevice = onConnectDevice,
        modifier = modifier,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsHubDetailScreen(
    selected: SettingsDestination,
    onSelect: (SettingsDestination?) -> Unit,
    onShareMyContact: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    viewModel: SettingsHubScreenViewModel = metroViewModel(),
) {
    val snapshot by viewModel.settingsState.collectAsStateWithLifecycle()
    val connectionStateSnapshot by viewModel.connectionState.collectAsStateWithLifecycle()
    val isDeviceConnected = connectionStateSnapshot.isReady
    val contentRole = LocalShellContentRole.current
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    var addingTextRule by rememberSaveable(selected) { mutableStateOf(false) }
    val filteringViewModel = if (selected == SettingsDestination.Filtering.BlocksAndFilters) {
        metroViewModel<FilteringSettingsViewModel>()
    } else {
        null
    }

    if (addingTextRule) {
        filteringViewModel?.textRulesStore?.let { store ->
            NewTextRuleDialog(store, onDismiss = { addingTextRule = false })
        }
    }

    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        contentWindowInsets = WindowInsets.safeDrawing.exclude(WindowInsets.ime),
        topBar = {
            val hideBack = contentRole == ShellContentRole.WideDetail &&
                selected.backParent(isDeviceConnected) == null
            AppNestedTopBar(
                title = destinationTitle(selected, snapshot.connection),
                onBack = if (hideBack) {
                    null
                } else {
                    { onSelect(selected.backParent(isDeviceConnected)) }
                },
                scrollBehavior = scrollBehavior,
                actions = {
                    filteringViewModel?.textRulesStore?.let { store ->
                        TextRulesAddAction(store) { addingTextRule = true }
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            Modifier
                .consumeWindowInsets(innerPadding)
                .imePadding(),
        ) {
            SettingsHubDetail(
                selected = selected,
                innerPadding = innerPadding,
                onSelect = onSelect,
                onShareMyContact = onShareMyContact,
            )
        }
    }
}

private val DEVICE_DESTINATIONS = listOf(
    Device.DeviceInfo,
    Device.Radio,
    Device.Location,
    Device.Connection,
    Device.Advanced,
)

private val APP_DESTINATIONS = listOf(
    Preferences.Notifications,
    Preferences.Chats,
    Filtering.BlocksAndFilters,
    Preferences.Appearance,
    Preferences.Language,
    Preferences.Maps,
    App.Backup,
)

internal fun settingsHubAppDestinations(
    billingEnabled: Boolean = SideloadDistribution.BILLING_ENABLED,
): List<SettingsDestination> = if (billingEnabled) APP_DESTINATIONS else APP_DESTINATIONS.filter { it != App.Support }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SettingsHubList(
    viewModel: SettingsHubScreenViewModel,
    selected: SettingsDestination?,
    onSelect: (SettingsDestination?) -> Unit,
    listState: LazyListState,
    onConnectDevice: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val uiBridge = LocalActivityUiHost.current
    val snapshot by viewModel.settingsState.collectAsStateWithLifecycle()
    val connState by viewModel.connectionState.collectAsStateWithLifecycle()
    val isDeviceConnected = connState.isReady
    val nodeName by viewModel.localNodeName.collectAsStateWithLifecycle()
    val fallbackThemeId = remember { MutableStateFlow(AppTheme.DEFAULT_ID) }
    val selectedThemeId by (viewModel.appearancePreferences?.selectedThemeId ?: fallbackThemeId)
        .collectAsStateWithLifecycle()
    val demoModeStore = viewModel.demoModeStore
    val demoUnlockedFallback = remember { MutableStateFlow(false) }
    val demoUnlocked by (demoModeStore?.isUnlocked ?: demoUnlockedFallback).collectAsStateWithLifecycle()
    val emptyOwned = remember { MutableStateFlow(emptySet<String>()) }
    val emptyTipped = remember { MutableStateFlow(false) }
    val ownedProducts by (viewModel.entitlementStore?.ownedProducts ?: emptyOwned).collectAsStateWithLifecycle()
    val hasTipped by (viewModel.entitlementStore?.hasTipped ?: emptyTipped).collectAsStateWithLifecycle()
    val hasSupported = viewModel.entitlementStore?.hasSupported(ownedProducts, hasTipped) == true
    val radioSnapshot = snapshot.radio
    val locationSettingsSnapshot = snapshot.location
    val connectionSettingsSnapshot = snapshot.connection
    val region = snapshot.region

    PreferenceHubList(
        title = stringResource(R.string.settings_title),
        listState = listState,
        modifier = modifier,
    ) {
        item(key = "support-section", contentType = "support-section") {
            SupportHubSection(
                billingEnabled = viewModel.billingEnabled,
                hasSupported = hasSupported,
                selected = selected == App.Support,
                onSelectSupport = { onSelect(App.Support) },
                onOpenExternalUrl = uiBridge::openExternalUrl,
            )
        }
        item(key = "device-section", contentType = "device-section") {
            if (isDeviceConnected) {
                PreferenceHubSegmentedSection(
                    modifier = Modifier.padding(top = PreferenceHubSectionGap),
                    title = stringResource(R.string.settings_my_device_header),
                ) {
                    DEVICE_DESTINATIONS.forEachIndexed { index, dest ->
                        DestinationRow(
                            dest = dest,
                            shapes = ListItemDefaults.segmentedShapes(index = index, count = DEVICE_DESTINATIONS.size),
                            enabled = true,
                            selected = selected == dest,
                            onSelect = onSelect,
                            nodeName = nodeName,
                            radioSnapshot = radioSnapshot,
                            locationSettingsSnapshot = locationSettingsSnapshot,
                            connectionSettingsSnapshot = connectionSettingsSnapshot,
                            selectedThemeId = selectedThemeId,
                            region = region,
                        )
                    }
                }
            } else {
                PreferenceHubSegmentedSection(
                    modifier = Modifier.padding(top = PreferenceHubSectionGap),
                    title = stringResource(R.string.settings_device_header),
                ) {
                    ConnectDeviceRow(
                        onConnectDevice = onConnectDevice,
                        shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
                    )
                }
            }
        }
        item(key = "app-section", contentType = "app-section") {
            val appDestinations = settingsHubAppDestinations(viewModel.billingEnabled)
            PreferenceHubSegmentedSection(
                modifier = Modifier.padding(top = PreferenceHubSectionGap),
                title = stringResource(R.string.settings_app_settings_header),
            ) {
                appDestinations.forEachIndexed { index, dest ->
                    DestinationRow(
                        dest = dest,
                        shapes = ListItemDefaults.segmentedShapes(index = index, count = appDestinations.size),
                        enabled = true,
                        selected = selected == dest,
                        onSelect = onSelect,
                        nodeName = nodeName,
                        radioSnapshot = radioSnapshot,
                        locationSettingsSnapshot = locationSettingsSnapshot,
                        connectionSettingsSnapshot = connectionSettingsSnapshot,
                        selectedThemeId = selectedThemeId,
                    )
                }
            }
        }
        item(key = "about-section", contentType = "about-section") {
            AboutSection(
                onOpenUrl = uiBridge::openExternalUrl,
                onOpenFeedback = { onSelect(App.Feedback) },
                appVersion = viewModel.appVersionName,
                appBuild = viewModel.appBuildNumber,
                modifier = Modifier.padding(top = PreferenceHubSectionGap),
            )
        }
        if (demoModeStore != null && demoUnlocked) {
            item(key = "demo-section", contentType = "demo-section") {
                SettingsHubDemoModeSection(
                    demoMode = demoModeStore,
                    modifier = Modifier.padding(top = PreferenceHubSectionGap),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SupportHubSection(
    billingEnabled: Boolean,
    hasSupported: Boolean,
    selected: Boolean,
    onSelectSupport: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val subtitleRes = settingsHubSupportSubtitleResource(
        billingEnabled = billingEnabled,
        hasSupported = hasSupported,
    )
    val isSelected = billingEnabled && selected
    PreferenceHubSegmentedSection {
        SegmentedListItem(
            selected = isSelected,
            onClick = {
                if (billingEnabled) {
                    onSelectSupport()
                } else {
                    onOpenExternalUrl(SideloadDistribution.SPONSORS_URL)
                }
            },
            shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
            colors = preferenceHubSegmentedColors(),
            leadingContent = {
                Icon(
                    painter = painterResource(AppIcons.FavoriteBorder),
                    contentDescription = null,
                    tint = if (isSelected) LocalContentColor.current else MaterialTheme.colorScheme.primary,
                )
            },
            supportingContent = {
                Text(
                    text = stringResource(subtitleRes),
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            trailingContent = if (!billingEnabled) {
                {
                    Icon(
                        painter = painterResource(AppIcons.Link),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                null
            },
        ) {
            Text(stringResource(R.string.settings_support_title))
        }
    }
}

@StringRes
internal fun settingsHubSupportSubtitleResource(billingEnabled: Boolean, hasSupported: Boolean): Int = when {
    !billingEnabled -> R.string.settings_support_row_sideload_subtitle
    hasSupported -> R.string.settings_support_row_supporter_subtitle
    else -> R.string.settings_support_row_subtitle
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ConnectDeviceRow(onConnectDevice: () -> Unit, shapes: ListItemShapes) {
    SegmentedListItem(
        onClick = onConnectDevice,
        shapes = shapes,
        colors = preferenceHubSegmentedColors(),
        supportingContent = {
            Text(
                text = stringResource(R.string.settings_device_no_device_connected),
                style = MaterialTheme.typography.bodySmall,
            )
        },
        leadingContent = {
            Icon(
                painter = painterResource(AppIcons.CellTower),
                contentDescription = null,
            )
        },
    ) {
        Text(stringResource(R.string.settings_device_connect))
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DestinationRow(
    dest: SettingsDestination,
    shapes: ListItemShapes,
    enabled: Boolean,
    selected: Boolean = false,
    onSelect: (SettingsDestination?) -> Unit,
    nodeName: String? = null,
    radioSnapshot: RadioDeviceSnapshot? = null,
    locationSettingsSnapshot: LocationSettingsSnapshot? = null,
    connectionSettingsSnapshot: ConnectionSettingsSnapshot? = null,
    selectedThemeId: String = AppTheme.DEFAULT_ID,
    region: RegionSelection? = null,
) {
    val detail = destinationSupporting(
        dest,
        enabled,
        nodeName = nodeName,
        radioSnapshot = radioSnapshot,
        locationSettingsSnapshot = locationSettingsSnapshot,
        selectedThemeId = selectedThemeId,
        region = region,
    )
    SegmentedListItem(
        selected = selected,
        onClick = { onSelect(dest) },
        shapes = shapes,
        enabled = enabled,
        colors = preferenceHubSegmentedColors(),
        supportingContent = if (detail.isBlank()) {
            null
        } else {
            {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        leadingContent = {
            Icon(
                painter = painterResource(settingsHubDestinationIcon(dest, connectionSettingsSnapshot)),
                contentDescription = null,
            )
        },
    ) {
        Text(text = destinationTitle(dest, connectionSettingsSnapshot))
    }
}

@Composable
internal fun destinationTitle(
    dest: SettingsDestination,
    connectionSettingsSnapshot: ConnectionSettingsSnapshot? = null,
): String = stringResource(settingsHubTitleResource(dest, connectionSettingsSnapshot?.transportType))

@Composable
private fun destinationSupporting(
    dest: SettingsDestination,
    enabled: Boolean,
    nodeName: String? = null,
    radioSnapshot: RadioDeviceSnapshot? = null,
    locationSettingsSnapshot: LocationSettingsSnapshot? = null,
    selectedThemeId: String = AppTheme.DEFAULT_ID,
    region: RegionSelection? = null,
): String {
    val line = settingsHubSupportingLine(
        dest,
        SettingsHubSupportingContext(
            enabled = enabled,
            nodeName = nodeName,
            radioSnapshot = radioSnapshot,
            locationSettingsSnapshot = locationSettingsSnapshot,
            region = region,
            regionName = region?.let { regionDisplayName(it) },
            appearanceName = appearanceThemeDisplayName(selectedThemeId),
            languageName = platformLanguageDisplayName(
                code = platformPreferredLanguage(),
                inLocale = LocalLocale.current.language,
            ),
        ),
    )
    return when (line) {
        is SettingsHubSupporting.Resource -> stringResource(line.resource)
        is SettingsHubSupporting.Text -> line.value
    }
}

@DrawableRes
internal fun connectionHubIcon(transportType: TransportType?): Int = when (transportType) {
    TransportType.WIFI -> AppIcons.Wifi
    TransportType.BLUETOOTH -> AppIcons.Bluetooth
    null -> AppIcons.Sync
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SettingsHubDemoModeSection(demoMode: DemoModeStore, modifier: Modifier = Modifier) {
    val unlocked by demoMode.isUnlocked.collectAsStateWithLifecycle()
    val enabled by demoMode.isEnabled.collectAsStateWithLifecycle()
    if (!unlocked) return
    Column(modifier) {
        PreferenceHubSegmentedSection(title = stringResource(R.string.settings_demo_mode_header)) {
            Surface(
                shape = ListItemDefaults.segmentedShapes(index = 0, count = 1).shape,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                SettingsToggleRow(
                    label = stringResource(R.string.settings_demo_mode_enabled),
                    checked = enabled,
                    onCheckedChange = { demoMode.setEnabled(it) },
                )
            }
        }
        PreferenceHubFooter(stringResource(R.string.settings_demo_mode_footer))
    }
}

private const val DISABLED_ALPHA = 0.38f

@Composable
internal fun SettingsHubDetail(
    selected: SettingsDestination,
    innerPadding: PaddingValues,
    onSelect: (SettingsDestination?) -> Unit,
    onShareMyContact: (() -> Unit)? = null,
) {
    val uiBridge = LocalActivityUiHost.current
    when (selected) {
        Device.DeviceInfo,
        Device.PublicKey,
        -> SettingsHubDetailDeviceInfo(selected, innerPadding, onSelect, onShareMyContact)
        Device.Radio,
        Device.PresetLocation,
        -> SettingsHubDetailRadio(selected, uiBridge, innerPadding, onSelect)
        Device.Location -> SettingsHubDetailLocation(uiBridge, innerPadding, onSelect)
        Device.Connection,
        Device.BluetoothLink,
        Device.WifiLink,
        -> SettingsHubDetailConnection(selected, uiBridge, innerPadding, onSelect)
        Device.Advanced,
        Device.RegionManagement,
        Device.ConfigExport,
        Device.ConfigImport,
        Device.Telemetry,
        is Device.TelemetrySharing,
        Device.RemoteCliContacts,
        Device.DangerZone,
        -> SettingsHubDetailAdvanced(selected, uiBridge, innerPadding, onSelect)
        is Preferences -> SettingsHubDetailPreferences(selected, uiBridge, innerPadding, onSelect)
        Filtering.BlockedContacts -> {
            val filteringVm: FilteringSettingsViewModel = metroViewModel()
            BlockedContactsScreen(
                onBack = { onSelect(Filtering.BlocksAndFilters) },
                onContactTap = { filteringVm.onBlockedContactTap(it.id.value) },
                showAppBar = false,
                contentPadding = innerPadding,
            )
        }
        Filtering.BlockedChannelSenders -> BlockedChannelSendersScreen(
            onBack = { onSelect(Filtering.BlocksAndFilters) },
            showAppBar = false,
            contentPadding = innerPadding,
        )
        is Filtering -> {
            val filteringVm: FilteringSettingsViewModel = metroViewModel()
            SettingsHubDetailTextRules(selected, filteringVm.textRulesStore, innerPadding, onSelect)
        }
        is App -> SettingsHubDetailApp(selected, uiBridge, innerPadding)
    }
}

@Composable
private fun SettingsHubDetailDeviceInfo(
    selected: SettingsDestination,
    innerPadding: PaddingValues,
    onSelect: (SettingsDestination?) -> Unit,
    onShareMyContact: (() -> Unit)?,
) {
    val deviceInfoVm: DeviceInfoSettingsViewModel = metroViewModel()
    CompositionLocalProvider(LocalPreferenceHubContentPadding provides innerPadding) {
        when (selected) {
            Device.DeviceInfo -> {
                val telemetryVm: DeviceInfoTelemetryScreenViewModel = assistedMetroViewModel()
                DeviceInfoSettingsScreen(
                    viewModel = deviceInfoVm,
                    telemetryViewModel = telemetryVm,
                    onShareMyContact = onShareMyContact,
                    onOpenPublicKey = { onSelect(Device.PublicKey) },
                    onMaxRetriesExceeded = { onSelect(selected.backParent) },
                )
            }
            Device.PublicKey -> {
                val key = deviceInfoVm.selfPublicKey()
                if (key != null) {
                    PublicKeyScreen(publicKey = key)
                } else {
                    SettingsNoDeviceEmpty(Modifier.preferenceHubEdgeFill())
                }
            }
            else -> error("Unhandled device info destination: $selected")
        }
    }
}

@Composable
private fun SettingsHubDetailRadio(
    selected: SettingsDestination,
    uiBridge: ActivityUiHost,
    innerPadding: PaddingValues,
    onSelect: (SettingsDestination?) -> Unit,
) {
    val radioVm: RadioSettingsViewModel = metroViewModel()
    val deviceSnapshots by radioVm.deviceSnapshots.collectAsStateWithLifecycle()
    CompositionLocalProvider(LocalPreferenceHubContentPadding provides innerPadding) {
        when (selected) {
            Device.Radio -> RadioSettingsScreen(
                viewModel = radioVm,
                onOpenPresetLocation = { onSelect(Device.PresetLocation) },
                onMaxRetriesExceeded = { onSelect(selected.backParent) },
            )
            Device.PresetLocation -> PresetLocationDestination(
                region = deviceSnapshots.region,
                locationService = radioVm.locationService,
                onSetRegionSelection = radioVm.setRegionSelection,
                resolveRegion = radioVm.resolveRegion,
                onOpenAppSettings = uiBridge::openAppSettings,
            )
            else -> error("Unhandled radio destination: $selected")
        }
    }
}

@Composable
private fun SettingsHubDetailLocation(
    uiBridge: ActivityUiHost,
    innerPadding: PaddingValues,
    onSelect: (SettingsDestination?) -> Unit,
) {
    val locationVm: LocationSettingsViewModel = metroViewModel()
    CompositionLocalProvider(LocalPreferenceHubContentPadding provides innerPadding) {
        LocationSettingsScreen(
            viewModel = locationVm,
            uiBridge = uiBridge,
            onMaxRetriesExceeded = { onSelect(Device.Location.backParent) },
        )
    }
}

@Composable
private fun SettingsHubDetailConnection(
    selected: SettingsDestination,
    uiBridge: ActivityUiHost,
    innerPadding: PaddingValues,
    onSelect: (SettingsDestination?) -> Unit,
) {
    val connectionVm: ConnectionSettingsViewModel = metroViewModel()
    val radioWifiVm: RadioWifiViewModel = metroViewModel()
    val deviceSnapshots by connectionVm.deviceSnapshots.collectAsStateWithLifecycle()
    CompositionLocalProvider(LocalPreferenceHubContentPadding provides innerPadding) {
        when (selected) {
            Device.Connection -> ConnectionSettingsScreen(
                snapshot = deviceSnapshots.connection,
                connectionState = connectionVm.connectionState,
                onOpenBatteryOptimization = uiBridge::openBatteryOptimizationSettings,
                onOpenLinkInfo = { onSelect(connectionLinkInfoDestination(it)) },
                onSwitchLink = connectionVm.beginConnectionLinkSwitch,
                radioWifiViewModel = radioWifiVm,
                activeSwitch = connectionVm.activeLinkSwitch,
            )
            Device.BluetoothLink -> ConnectionBluetoothLinkScreen(
                snapshot = deviceSnapshots.connection,
                connectionState = connectionVm.connectionState,
                onSaveBlePin = connectionVm.setBlePin,
            )
            Device.WifiLink -> ConnectionWifiLinkScreen(
                snapshot = deviceSnapshots.connection,
                onSaveWifi = connectionVm.updateWifiEndpoint,
                radioWifiViewModel = radioWifiVm,
            )
            else -> error("Unhandled connection destination: $selected")
        }
    }
    if (selected == Device.Connection || selected == Device.WifiLink) {
        RadioWifiDialogHost(radioWifiVm)
    }
}

@Composable
private fun SettingsHubDetailAdvanced(
    selected: SettingsDestination,
    uiBridge: ActivityUiHost,
    innerPadding: PaddingValues,
    onSelect: (SettingsDestination?) -> Unit,
) {
    val advancedVm: AdvancedSettingsViewModel = metroViewModel()
    val connState by advancedVm.connectionState.collectAsStateWithLifecycle()
    val isDeviceConnected = connState.isReady
    val scope = rememberCoroutineScope()
    val publishedRegions = rememberPublishedKnownRegions(advancedVm.knownRegions, advancedVm.knownRegionsUpdates)
    when (selected) {
        Device.Advanced -> CompositionLocalProvider(LocalPreferenceHubContentPadding provides innerPadding) {
            AdvancedSettingsScreen(
                viewModel = advancedVm,
                onOpenTelemetry = { onSelect(Device.Telemetry) },
                onOpenRemoteCLIContacts = { onSelect(Device.RemoteCliContacts) },
                onOpenConfigExport = { onSelect(Device.ConfigExport) },
                onOpenConfigImport = { onSelect(Device.ConfigImport) },
                onOpenRegionManagement = { onSelect(Device.RegionManagement) },
                onLeaveAfterDestructive = { onSelect(null) },
                onMaxRetriesExceeded = { onSelect(selected.backParent) },
            )
        }
        Device.RegionManagement -> RegionManagementScreen(
            knownRegions = publishedRegions,
            onBack = { onSelect(Device.Advanced) },
            onRemoveRegion = advancedVm.removeKnownRegion,
            onAddRegion = advancedVm.addKnownRegion,
            onDiscover = advancedVm.discoverAndAddKnownRegions,
            discoverMessage = advancedVm.regionDiscoverMessage,
            modifier = Modifier.padding(innerPadding),
            showAppBar = false,
        )
        Device.ConfigExport -> NodeConfigExportScreen(
            nodeConfigService = advancedVm.nodeConfigService,
            deviceNodeName = { advancedVm.localNodeName.value },
            onShareJson = { json, filename ->
                scope.launch { uiBridge.shareNodeConfigJson(json, filename) }
            },
            exportTimestamp = uiBridge::exportTimestamp,
            modifier = Modifier.padding(innerPadding),
        )
        Device.ConfigImport -> NodeConfigImportScreen(
            nodeConfigService = advancedVm.nodeConfigService,
            radioId = advancedVm.currentRadioId,
            deviceNodeName = { advancedVm.localNodeName.value },
            pickJsonFile = uiBridge::pickNodeConfigJsonText,
            onImportApplied = { advancedVm.refreshDeviceSettings?.invoke() },
            onDone = { onSelect(selected.backParent(isDeviceConnected)) },
            workspace = advancedVm.nodeConfigImportWorkspace,
            modifier = Modifier.padding(innerPadding),
        )
        Device.RemoteCliContacts -> RemoteCLIContactsPickerScreen(
            contactService = advancedVm.contactService,
            radioId = advancedVm.currentRadioId,
            connectionReady = isDeviceConnected,
            isRadioConnected = { advancedVm.connectionState.value.isConnected },
            modifier = Modifier.padding(innerPadding),
        )
        Device.Telemetry -> CompositionLocalProvider(LocalPreferenceHubContentPadding provides innerPadding) {
            TelemetrySettingsScreen(
                viewModel = advancedVm,
                onOpenContactSharing = { contactId ->
                    onSelect(Device.TelemetrySharing(contactId.value))
                },
                onMaxRetriesExceeded = { onSelect(selected.backParent) },
            )
        }
        is Device.TelemetrySharing -> CompositionLocalProvider(LocalPreferenceHubContentPadding provides innerPadding) {
            TelemetrySharingScreen(
                contactId = selected.contactId,
                viewModel = advancedVm,
            )
        }
        Device.DangerZone -> CompositionLocalProvider(LocalPreferenceHubContentPadding provides innerPadding) {
            val transportType by advancedVm.transportType.collectAsStateWithLifecycle()
            DangerZoneSettingsScreen(
                isDeviceConnected = isDeviceConnected,
                transportType = transportType,
                canDropOsBond = advancedVm.canDropOsBond,
                onForgetKeepData = advancedVm.onForgetKeepData,
                onForgetDeleteData = advancedVm.onForgetDeleteData,
                onFactoryReset = advancedVm.onFactoryReset,
                onLeaveAfterDestructive = { onSelect(null) },
                unfavoritedCount = advancedVm.unfavoritedCount,
                onRemoveUnfavorited = advancedVm.onRemoveUnfavorited,
                commitScope = advancedVm.destructiveScope,
            )
        }
        else -> error("Unhandled advanced settings destination: $selected")
    }
}

@Composable
private fun SettingsHubDetailPreferences(
    selected: Preferences,
    uiBridge: ActivityUiHost,
    innerPadding: PaddingValues,
    onSelect: (SettingsDestination?) -> Unit,
) {
    if (selected == Preferences.OfflineMaps) {
        val offlineMapsViewModel: OfflineMapsScreenViewModel = assistedMetroViewModel()
        val downloadError by offlineMapsViewModel.downloadError.collectAsStateWithLifecycle()
        val offline by offlineMapsViewModel.isOffline.collectAsStateWithLifecycle()
        OfflineMapsSettingsScreen(
            registry = offlineMapsViewModel.registry,
            mapDisplayPreferences = offlineMapsViewModel.mapDisplayPreferences,
            onStartDownload = offlineMapsViewModel::startDownload,
            onDeletePack = offlineMapsViewModel::deletePack,
            onPausePack = offlineMapsViewModel::pausePack,
            onResumePack = offlineMapsViewModel::resumePack,
            onRegistryChanged = offlineMapsViewModel::onRegistryChanged,
            nowEpochSeconds = offlineMapsViewModel::nowEpochSeconds,
            loadMapCameraRegion = offlineMapsViewModel::loadMapCameraRegion,
            availableBytes = offlineMapsViewModel::availableBytes,
            databaseSizeBytes = offlineMapsViewModel::databaseSizeBytes,
            isNetworkAvailable = { !offline },
            downloadError = downloadError,
            onDownloadErrorShown = offlineMapsViewModel::onDownloadErrorShown,
            modifier = Modifier.padding(innerPadding),
        )
        return
    }
    val prefsVm: PreferencesSettingsViewModel = metroViewModel()
    val radioCleanup by prefsVm.radioCleanup.collectAsStateWithLifecycle()
    CompositionLocalProvider(LocalPreferenceHubContentPadding provides innerPadding) {
        when (selected) {
            Preferences.Chats -> SettingsHubStorePage(
                store = prefsVm.chatDisplayPreferences,
                selected = selected,
                innerPadding = innerPadding,
            ) { store ->
                ChatSettingsScreen(
                    store = store,
                    radioCleanup = radioCleanup,
                    onRetryRadioCleanup = prefsVm.onRetryRadioCleanup,
                    onOpenQuickReplies = { onSelect(Preferences.QuickReplies) },
                )
            }
            Preferences.QuickReplies -> SettingsHubStorePage(
                store = prefsVm.quickRepliesStore,
                selected = selected,
                innerPadding = innerPadding,
            ) { store ->
                QuickRepliesSettingsContent(store = store)
            }
            Preferences.Language -> SettingsHubStorePage(
                store = prefsVm.translationTargetPreferences,
                selected = selected,
                innerPadding = innerPadding,
            ) { store ->
                LanguageSettingsScreen(
                    store = store,
                    onOpenAppLanguage = uiBridge::openAppLanguageSettings,
                )
            }
            Preferences.Appearance -> SettingsHubStorePage(
                store = prefsVm.appearancePreferences,
                selected = selected,
                innerPadding = innerPadding,
            ) { store ->
                AppearanceSettingsScreen(
                    store = store,
                    entitlements = prefsVm.entitlementStore,
                    onPurchaseMoreThemes = purchaseMoreThemesAction(prefsVm.billingEnabled, onSelect),
                    billingEnabled = prefsVm.billingEnabled,
                )
            }
            Preferences.Notifications -> SettingsHubStorePage(
                store = prefsVm.notificationPreferences,
                selected = selected,
                innerPadding = innerPadding,
            ) { store ->
                NotificationSettingsScreen(
                    preferences = store,
                    isNotificationsAuthorized = prefsVm.isNotificationsAuthorized,
                    isNotificationPermissionDetermined = {
                        OnboardingPermission.NOTIFICATIONS in uiBridge.permissions.state.value.determined
                    },
                    onRequestNotificationPermission = {
                        uiBridge.permissions.request(OnboardingPermission.NOTIFICATIONS)
                    },
                    onOpenSystemNotificationSettings = uiBridge::openSystemNotificationSettings,
                    permissionState = uiBridge.permissions.state,
                    onSetLowBatteryThreshold = prefsVm::setLowBatteryThreshold,
                )
            }
            Preferences.Maps -> SettingsHubStorePage(
                store = prefsVm.mapDisplayPreferences,
                selected = selected,
                innerPadding = innerPadding,
            ) { store ->
                MapsSettingsScreen(
                    store = store,
                    onOpenOfflineMaps = { onSelect(Preferences.OfflineMaps) },
                )
            }
            Preferences.OfflineMaps -> Unit
        }
    }
}

@Composable
private fun SettingsHubDetailApp(selected: App, uiBridge: ActivityUiHost, innerPadding: PaddingValues) {
    if (selected == App.Backup) {
        CompositionLocalProvider(LocalPreferenceHubContentPadding provides innerPadding) {
            val backupViewModel: BackupSettingsScreenViewModel = metroViewModel()
            val deviceState by backupViewModel.connectionState.collectAsStateWithLifecycle()
            BackupSettingsScreen(
                isRadioConnected = deviceState.isRadioLinked,
                onExportConfirmed = { backupViewModel.exportBackup(uiBridge::saveBackupDocument) },
                onImportFile = uiBridge::pickStagedBackup,
                onImportConfirmed = backupViewModel::importBackup,
                workspace = backupViewModel.workspace,
            )
        }
        return
    }
    val supportVm: AppSupportFeedbackViewModel = metroViewModel()
    CompositionLocalProvider(LocalPreferenceHubContentPadding provides innerPadding) {
        when (selected) {
            App.Support -> if (supportVm.billingEnabled) {
                SupportSettingsScreen(
                    demoMode = supportVm.demoModeStore,
                    billing = supportVm.billingClient(),
                    entitlements = supportVm.entitlementStore,
                    reconciler = supportVm.entitlementReconciler(),
                    appearancePreferences = supportVm.appearancePreferences,
                    onContactSupport = { uiBridge.openExternalUrl(SUPPORT_CONTACT_MAILTO) },
                    onRequestRefund = { uiBridge.openExternalUrl(THEME_BUNDLE_REFUND_URL) },
                )
            } else {
                SideloadDonationScreen(onOpenUrl = uiBridge::openExternalUrl)
            }
            App.Feedback -> FeedbackSettingsScreen(
                onOpenUrl = uiBridge::openExternalUrl,
                onExportLogs = supportVm.exportDebugLogs,
                onClearLogs = supportVm.clearDebugLogs,
                onShareExport = uiBridge::shareDebugLogs,
                collectionEnabled = supportVm.debugLogCollectionEnabled(),
                hasPendingCrashLogs = supportVm.hasPendingCrashLogs,
                onEnableCollection = supportVm.enableDebugLogCollection,
                onDisableCollection = supportVm.disableDebugLogCollection,
            )
            App.Diagnostics -> DiagnosticsSettingsScreen(
                onExportLogs = supportVm.exportDebugLogs,
                onClearLogs = supportVm.clearDebugLogs,
                onShareExport = uiBridge::shareDebugLogs,
                collectionEnabled = supportVm.debugLogCollectionEnabled(),
                hasPendingCrashLogs = supportVm.hasPendingCrashLogs,
                onEnableCollection = supportVm.enableDebugLogCollection,
                onDisableCollection = supportVm.disableDebugLogCollection,
            )
            App.Backup -> Unit
        }
    }
}

private fun purchaseMoreThemesAction(
    billingEnabled: Boolean,
    onSelect: (SettingsDestination?) -> Unit,
): (() -> Unit)? = if (billingEnabled) {
    { onSelect(App.Support) }
} else {
    null
}

@Composable
internal fun <T : Any> SettingsHubStorePage(
    store: T?,
    selected: SettingsDestination,
    innerPadding: PaddingValues,
    content: @Composable (T) -> Unit,
) {
    if (store != null) {
        content(store)
    } else {
        PlaceholderPane(
            title = stringResource(settingsHubTitleResource(selected)),
            subtitle = stringResource(R.string.settings_select_setting),
            modifier = Modifier.padding(innerPadding),
        )
    }
}

internal sealed interface SettingsHubSupporting {
    data class Resource(val resource: Int) : SettingsHubSupporting
    data class Text(val value: String) : SettingsHubSupporting
}

@Immutable
internal data class SettingsHubSupportingContext(
    val enabled: Boolean,
    val nodeName: String? = null,
    val radioSnapshot: RadioDeviceSnapshot? = null,
    val locationSettingsSnapshot: LocationSettingsSnapshot? = null,
    val region: RegionSelection? = null,
    val regionName: String? = null,
    val appearanceName: String = "",
    val languageName: String = "",
)

internal fun settingsHubSupportingLine(
    dest: SettingsDestination,
    context: SettingsHubSupportingContext,
): SettingsHubSupporting {
    if (!context.enabled) {
        return SettingsHubSupporting.Resource(R.string.android_settings_hub_requires_radio)
    }
    return when (dest) {
        is Device -> deviceSupportingLine(dest, context)
        is Preferences -> preferencesSupportingLine(dest, context)
        is Filtering -> SettingsHubSupporting.Resource(R.string.settings_blocking_header)
        is App -> appSupportingLine(dest)
    }
}

private fun deviceSupportingLine(dest: Device, context: SettingsHubSupportingContext): SettingsHubSupporting =
    when (dest) {
        Device.DeviceInfo -> deviceInfoSupporting(context.nodeName)
        Device.PublicKey -> SettingsHubSupporting.Resource(R.string.settings_public_key_title)
        Device.Radio -> radioSupporting(context)
        Device.PresetLocation -> presetLocationSupporting(context.regionName)
        Device.Location -> locationSupporting(context.locationSettingsSnapshot)
        Device.Connection -> SettingsHubSupporting.Resource(R.string.android_settings_hub_connection_subtitle)
        Device.BluetoothLink -> SettingsHubSupporting.Resource(R.string.settings_connection_link_bluetooth_info)
        Device.WifiLink -> SettingsHubSupporting.Resource(R.string.settings_connection_link_wifi_info)
        Device.Advanced -> SettingsHubSupporting.Resource(R.string.android_settings_hub_advanced_subtitle)
        Device.ConfigExport,
        Device.ConfigImport,
        -> SettingsHubSupporting.Resource(R.string.settings_config_export_section_footer)
        Device.RegionManagement -> SettingsHubSupporting.Resource(
            R.string.settings_default_flood_scope_footer,
        )
        Device.Telemetry -> SettingsHubSupporting.Resource(
            R.string.settings_telemetry_header,
        )
        is Device.TelemetrySharing -> SettingsHubSupporting.Resource(
            R.string.settings_telemetry_sharing_title,
        )
        Device.RemoteCliContacts -> SettingsHubSupporting.Resource(
            R.string.settings_remote_cli_footer,
        )
        Device.DangerZone -> SettingsHubSupporting.Resource(R.string.android_settings_hub_danger_subtitle)
    }

private fun preferencesSupportingLine(
    dest: Preferences,
    context: SettingsHubSupportingContext,
): SettingsHubSupporting = when (dest) {
    Preferences.Notifications -> SettingsHubSupporting.Resource(R.string.android_settings_hub_notifications_subtitle)
    Preferences.Chats -> SettingsHubSupporting.Resource(R.string.android_settings_hub_chats_subtitle)
    Preferences.QuickReplies -> SettingsHubSupporting.Resource(R.string.settings_quick_replies_title)
    Preferences.Language -> SettingsHubSupporting.Text(context.languageName)
    Preferences.Appearance -> SettingsHubSupporting.Text(context.appearanceName)
    Preferences.Maps -> SettingsHubSupporting.Resource(R.string.android_settings_hub_maps_subtitle)
    Preferences.OfflineMaps -> SettingsHubSupporting.Resource(R.string.android_settings_hub_offline_maps_subtitle)
}

private fun appSupportingLine(dest: App): SettingsHubSupporting = when (dest) {
    App.Backup -> SettingsHubSupporting.Resource(R.string.android_settings_hub_backup_subtitle)
    App.Support -> SettingsHubSupporting.Resource(R.string.android_settings_hub_support_subtitle)
    App.Feedback -> SettingsHubSupporting.Resource(R.string.settings_feedback_header_body)
    App.Diagnostics -> SettingsHubSupporting.Resource(R.string.android_settings_hub_diagnostics_subtitle)
}

private fun deviceInfoSupporting(nodeName: String?): SettingsHubSupporting {
    val name = nodeName?.takeIf { it.isNotBlank() }
    return if (name == null) {
        SettingsHubSupporting.Resource(R.string.android_settings_hub_device_info_subtitle)
    } else {
        SettingsHubSupporting.Text(name)
    }
}

private fun radioSupporting(context: SettingsHubSupportingContext): SettingsHubSupporting {
    val snapshot = context.radioSnapshot
    val name = snapshot?.let { RadioPresets.matchingDisplayedPreset(it, region = context.region)?.name }
    return when {
        snapshot == null ->
            SettingsHubSupporting.Resource(R.string.android_settings_hub_radio_subtitle)
        name == null -> SettingsHubSupporting.Resource(R.string.settings_battery_curve_custom)
        else -> SettingsHubSupporting.Text(name)
    }
}

private fun presetLocationSupporting(regionName: String?): SettingsHubSupporting = if (regionName == null) {
    SettingsHubSupporting.Resource(R.string.settings_radio_preset_location_not_set)
} else {
    SettingsHubSupporting.Text(regionName)
}

private fun locationSupporting(snapshot: LocationSettingsSnapshot?): SettingsHubSupporting = when {
    snapshot == null ->
        SettingsHubSupporting.Resource(R.string.android_settings_hub_location_subtitle)
    snapshot.shareLocationPublicly ->
        SettingsHubSupporting.Resource(R.string.settings_location_sharing_publicly)
    else -> SettingsHubSupporting.Resource(R.string.settings_location_not_sharing)
}
