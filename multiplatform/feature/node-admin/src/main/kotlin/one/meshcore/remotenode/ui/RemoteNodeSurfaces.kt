package one.meshcore.remotenode.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.battery.ui.BatteryCurveSection
import one.meshcore.chat.pathdetail.loadContacts
import one.meshcore.chat.pathdetail.loadDiscoveredNodes
import one.meshcore.cli.toCliRemoteTarget
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.collectContactUiReloads
import one.meshcore.core.resources.R
import one.meshcore.map.ui.rememberMapDisplayChrome
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.remotenode.HistoryTimeRange
import one.meshcore.remotenode.NodeSnapshotService
import one.meshcore.remotenode.NodeStatusSnapshotHistory
import one.meshcore.remotenode.RepeaterAdminService
import one.meshcore.remotenode.isAdmin
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.LocalShellOverlayNavigator
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.preferenceHubScroll
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
@Composable
fun NodeManagementSurface(
    target: RemoteAdminTargetDto,
    routePathContact: ContactDto,
    modifier: Modifier = Modifier,
    repeaterAdminService: (() -> RepeaterAdminService?)? = null,
    nodeSnapshotService: (() -> NodeSnapshotService?)? = null,
    contactListInvalidations: Flow<Unit>? = null,
    isRadioConnected: (() -> Boolean)? = null,
    workspaces: RemoteAdminWorkspaces? = null,
    surfaceViewModel: RepeaterSurfaceViewModel = assistedMetroViewModel(),
) {
    val resolvedRepeaterAdminService = repeaterAdminService ?: surfaceViewModel.repeaterAdminService
    val resolvedNodeSnapshotService = nodeSnapshotService ?: surfaceViewModel.nodeSnapshotService
    val resolvedContactListInvalidations = contactListInvalidations ?: surfaceViewModel.contactListInvalidations
    val resolvedIsRadioConnected = isRadioConnected ?: surfaceViewModel::isRadioConnected
    val resolvedWorkspaces = workspaces ?: surfaceViewModel.workspaces
    val contactService = surfaceViewModel.contactService
    val contactStore = surfaceViewModel.contactStore
    val radioId = surfaceViewModel.radioId
    val userLocation = surfaceViewModel.userLocation
    val locationService = surfaceViewModel.locationService
    val connectionState by surfaceViewModel.connectionState.collectAsStateWithLifecycle()
    val isRadioReady = connectionState.isReady
    val scope = rememberCoroutineScope()
    val targetId = target.id
    val publicKeyHash = target.publicKey.contentHashCode()
    val currentRepeaterAdminService by rememberUpdatedState(resolvedRepeaterAdminService)
    val currentNodeSnapshotService by rememberUpdatedState(resolvedNodeSnapshotService)
    val currentSurface by rememberUpdatedState(surfaceViewModel)
    val currentIsRadioConnected by rememberUpdatedState(resolvedIsRadioConnected)
    val currentAdminService = resolvedRepeaterAdminService()
    val currentSnapshotService = resolvedNodeSnapshotService()
    val family = resolvedWorkspaces?.family(target)
    LaunchedEffect(resolvedWorkspaces, currentAdminService) { resolvedWorkspaces?.reattach() }
    var tab by remember(targetId, target.radioID) {
        mutableStateOf(surfaceViewModel.selectedTab(target))
    }
    val settingsViewModel = rememberNodeSettingsViewModel(
        visible = tab == AdminManagementTab.SETTINGS,
        target = target,
        admin = currentAdminService,
        family = family,
    ) {
        NodeSettingsViewModel(
            scope = scope,
            sessionId = targetId,
            dependencies = NodeSettingsViewModel.Dependencies(
                repeaterAdminService = { currentRepeaterAdminService() },
            ),
        )
    }
    val settingsState = settingsViewModel?.state?.collectAsStateWithLifecycle()?.value
    val routeExpanded = settingsState?.routePathExpanded == true
    val liveRouteContact = rememberLiveRoutePathContact(
        seed = routePathContact,
        target = target,
        contactService = contactService,
        invalidations = resolvedContactListInvalidations,
        enabled = routeExpanded,
    )
    val discoveredNodeStore = surfaceViewModel.discoveredNodeStore
    val currentContactService = contactService()
    val currentContactStore = contactStore()
    val currentDiscoveredNodeStore = discoveredNodeStore()
    val currentRadioId = radioId()
    var routeContacts by remember(targetId, target.radioID, currentContactStore, currentRadioId) {
        mutableStateOf<List<ContactDto>>(emptyList())
    }
    var routeDiscovered by remember(
        targetId,
        target.radioID,
        currentDiscoveredNodeStore,
        currentRadioId,
    ) {
        mutableStateOf<List<DiscoveredNodeRecord>>(emptyList())
    }
    LaunchedEffect(
        routeExpanded,
        targetId,
        target.radioID,
        currentContactService,
        currentContactStore,
        currentDiscoveredNodeStore,
        currentRadioId,
        resolvedContactListInvalidations,
    ) {
        if (!routeExpanded) return@LaunchedEffect
        suspend fun reload() {
            routeContacts = loadContacts(currentContactStore, currentRadioId)
            routeDiscovered = loadDiscoveredNodes(currentRadioId) { id ->
                currentDiscoveredNodeStore?.list(id).orEmpty()
            }
        }
        reload()
        collectContactUiReloads(currentContactService, resolvedContactListInvalidations) { reload() }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        if (target.isAdmin) {
            AdminManagementTabRow(
                selected = tab,
                onSelect = { selected ->
                    tab = selected
                    surfaceViewModel.selectTab(target, selected)
                },
            )
        }
        when (tab) {
            AdminManagementTab.SETTINGS -> {
                val settingsViewModel = requireNotNull(settingsViewModel)
                DisposableEffect(settingsViewModel) {
                    val mount = settingsViewModel.settingsShown()
                    onDispose {
                        settingsViewModel.settingsHidden(mount)
                        if (resolvedWorkspaces == null) settingsViewModel.cleanup()
                    }
                }
                NodeSettingsScreen(
                    viewModel = settingsViewModel,
                    routePathContact = liveRouteContact,
                    routePathContacts = routeContacts,
                    routePathDiscovered = routeDiscovered,
                    userLocation = userLocation(),
                    locationService = locationService,
                    isRadioReady = isRadioReady,
                )
            }
            AdminManagementTab.CLI -> {
                val cliMessages = rememberNodeCliMessages()
                val currentCliMessages by rememberUpdatedState(cliMessages)
                val cliViewModel = family?.cli(cliMessages) ?: remember(targetId, target.radioID, target.name) {
                    NodeCliViewModel(
                        scope = scope,
                        sessionName = target.name,
                        messages = { currentCliMessages },
                        dependencies = NodeCliViewModel.Dependencies(
                            repeaterAdminService = { currentRepeaterAdminService() },
                            sessionId = { targetId },
                            remoteTarget = target.role.toCliRemoteTarget(),
                        ),
                    )
                }
                DisposableEffect(cliViewModel) {
                    onDispose { if (resolvedWorkspaces == null) cliViewModel.close() }
                }
                LaunchedEffect(cliViewModel, cliMessages) { cliViewModel.refreshLocalizedCopy() }
                NodeCliScreen(viewModel = cliViewModel)
            }
            AdminManagementTab.TELEMETRY -> {
                val statusViewModel = family?.repeaterStatus() ?: remember(targetId, target.radioID, publicKeyHash) {
                    NodeStatusViewModel(
                        scope = scope,
                        target = target,
                        dependencies = NodeStatusViewModel.Dependencies(
                            repeaterAdminService = { currentRepeaterAdminService() },
                            nodeSnapshotService = { currentNodeSnapshotService() },
                            contactService = { currentSurface.contactService() },
                            radioId = { currentSurface.radioId() },
                            isRadioConnected = { currentIsRadioConnected() },
                        ).withDeviceHashSize { currentSurface.deviceHashSize() },
                    )
                }
                DisposableEffect(statusViewModel) {
                    onDispose { if (resolvedWorkspaces == null) statusViewModel.close() }
                }
                val statusState by statusViewModel.state.collectAsStateWithLifecycle()
                var historyRange by remember(targetId, target.radioID, publicKeyHash) {
                    mutableStateOf(HistoryTimeRange.DEFAULT)
                }
                var loadedHistoryRange by remember(targetId, target.radioID, publicKeyHash) {
                    mutableStateOf(HistoryTimeRange.DEFAULT)
                }
                var liveHistory by remember(
                    targetId,
                    target.radioID,
                    publicKeyHash,
                    currentSnapshotService,
                ) {
                    mutableStateOf(NodeStatusSnapshotHistory(emptyList(), hasAnyHistory = false))
                }
                LaunchedEffect(
                    targetId,
                    publicKeyHash,
                    currentSnapshotService,
                    loadedHistoryRange,
                    statusState.statusExpanded,
                    statusState.telemetryExpanded,
                    statusState.neighborsExpanded,
                    statusState.snapshotVersion,
                    statusState.statusLoaded,
                    statusState.neighborsLoaded,
                ) {
                    if (!statusState.needsHistory) {
                        return@LaunchedEffect
                    }
                    val since = loadedHistoryRange.startEpochSeconds(Clock.System.now().epochSeconds.toDouble())
                    liveHistory = currentSnapshotService?.fetchSnapshotHistory(target.publicKey, since = since)
                        ?: NodeStatusSnapshotHistory(emptyList(), hasAnyHistory = false)
                }
                NodeStatusScreen(
                    viewModel = statusViewModel,
                    target = target,
                    telemetrySnapshots = liveHistory.snapshots,
                    routePathContact = routePathContact,
                    surfaceViewModel = surfaceViewModel,
                    hasAnyHistory = liveHistory.hasAnyHistory,
                    selectedHistoryRange = historyRange,
                    onHistoryRangeChange = { next ->
                        historyRange = next
                        if (next.ordinal > loadedHistoryRange.ordinal) {
                            loadedHistoryRange = next
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun rememberNodeSettingsViewModel(
    visible: Boolean,
    target: RemoteAdminTargetDto,
    admin: RepeaterAdminService?,
    family: RemoteAdminFamily?,
    create: () -> NodeSettingsViewModel,
): NodeSettingsViewModel? {
    if (!visible) return null
    return family?.repeaterSettings() ?: remember(target.id, target.radioID, admin, calculation = create)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalTime::class)
@Composable
fun NodeStatusScreen(
    viewModel: NodeStatusViewModel,
    target: RemoteAdminTargetDto,
    telemetrySnapshots: List<NodeStatusSnapshotDto> = emptyList(),
    nowEpochSeconds: Double = 0.0,
    modifier: Modifier = Modifier,
    routePathContact: ContactDto? = null,
    surfaceViewModel: RepeaterSurfaceViewModel = assistedMetroViewModel(),
    contactId: String? = null,
    hasAnyHistory: Boolean = telemetrySnapshots.isNotEmpty(),
    selectedHistoryRange: HistoryTimeRange? = null,
    onHistoryRangeChange: ((HistoryTimeRange) -> Unit)? = null,
) {
    val contactService = surfaceViewModel.contactService
    val contactStore = surfaceViewModel.contactStore
    val radioId = surfaceViewModel.radioId
    val discoveredNodeStore = surfaceViewModel.discoveredNodeStore
    val userLocation = surfaceViewModel.userLocation
    val mapColorSchemePreference by surfaceViewModel.mapColorSchemePreference.collectAsStateWithLifecycle()
    val isOffline by surfaceViewModel.isOffline.collectAsStateWithLifecycle()
    val locationService = surfaceViewModel.locationService
    val connection by surfaceViewModel.connectionState.collectAsStateWithLifecycle()
    val isRadioReady = connection.isReady
    val preferences = surfaceViewModel.preferences
    val mapDisplayPreferences = surfaceViewModel.mapDisplayPreferences
    val state by viewModel.state.collectAsStateWithLifecycle()
    val liveRouteContact = routePathContact?.let {
        rememberLiveRoutePathContact(it, target, contactService, enabled = state.routePathExpanded)
    }
    val mapChrome = rememberMapDisplayChrome(mapDisplayPreferences, preferences)
    DisposableEffect(viewModel) {
        onDispose { viewModel.pauseDiscoveryPolls() }
    }
    val keyDisplayByteCount = state.neighborKeyDisplayByteCount
    val unknownNeighborLabel = stringResource(R.string.remotenodes_remote_nodes_status_unknown)
    val overlayNavigator = LocalShellOverlayNavigator.current
    var showNeighborsMap by remember { mutableStateOf(false) }
    var showStatusHistory by remember { mutableStateOf(false) }
    var showTelemetryHistory by remember { mutableStateOf(false) }
    var chartNeighbor by remember { mutableStateOf<NeighborChartTarget?>(null) }
    val currentContactService = contactService()
    val currentContactStore = contactStore()
    val currentDiscoveredNodeStore = discoveredNodeStore()
    val currentRadioId = radioId()
    var mapContacts by remember(currentContactStore, currentRadioId) {
        mutableStateOf<List<ContactDto>>(emptyList())
    }
    var nameContacts by remember(currentContactStore, currentRadioId) {
        mutableStateOf<List<ContactDto>>(emptyList())
    }
    var nameDiscovered by remember(currentDiscoveredNodeStore, currentRadioId) {
        mutableStateOf<List<DiscoveredNodeRecord>>(emptyList())
    }
    val scope = rememberCoroutineScope()
    val resolvedNow = if (nowEpochSeconds > 0.0) {
        nowEpochSeconds
    } else {
        Clock.System.now().epochSeconds.toDouble()
    }
    val historySnapshots = telemetrySnapshots

    val needsNames = state.neighborsExpanded ||
        state.routePathExpanded ||
        showNeighborsMap ||
        chartNeighbor != null ||
        showStatusHistory ||
        showTelemetryHistory
    LaunchedEffect(
        needsNames,
        state.neighborsLoaded,
        state.neighbors,
        currentContactService,
        currentContactStore,
        currentDiscoveredNodeStore,
        currentRadioId,
    ) {
        if (!needsNames) return@LaunchedEffect
        suspend fun reload() {
            nameContacts = loadContacts(currentContactStore, currentRadioId)
            nameDiscovered = loadDiscoveredNodes(currentRadioId) { id ->
                currentDiscoveredNodeStore?.list(id).orEmpty()
            }
        }
        reload()
        collectContactUiReloads(currentContactService) { reload() }
    }

    Box(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.preferenceHubScroll()) {
            NodeStatusHeader(
                target = target,
                modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding),
            )
            StatusCountersSection(
                viewModel = viewModel,
                state = state,
                nowEpochSeconds = resolvedNow,
                isRadioReady = isRadioReady,
                onOpenHistory = {
                    if (overlayNavigator != null && contactId != null) {
                        overlayNavigator.push(
                            ShellOverlayRoute.TelemetryHistory(contactId, NodeHistoryKind.STATUS.name),
                        )
                    } else {
                        showStatusHistory = true
                    }
                },
            )
            LiveTelemetrySection(
                viewModel = viewModel,
                state = state,
                sessionName = target.name,
                mapColorSchemePreference = mapColorSchemePreference,
                isOffline = isOffline,
                locationService = locationService,
                userLocation = userLocation(),
                isRadioReady = isRadioReady,
                mapChrome = mapChrome,
                onOpenHistory = {
                    if (overlayNavigator != null && contactId != null) {
                        overlayNavigator.push(
                            ShellOverlayRoute.TelemetryHistory(contactId, NodeHistoryKind.TELEMETRY.name),
                        )
                    } else {
                        showTelemetryHistory = true
                    }
                },
            )
            NeighborsSection(
                viewModel = viewModel,
                state = state,
                target = target,
                contacts = nameContacts,
                discovered = nameDiscovered,
                userLocation = userLocation(),
                keyDisplayByteCount = keyDisplayByteCount,
                onOpenMap = {
                    scope.launch {
                        val radio = radioId()
                        mapContacts = loadContacts(contactStore(), radio).ifEmpty { nameContacts }
                        showNeighborsMap = true
                    }
                },
                onOpenNeighborChart = { neighbor, resolution ->
                    val name = NeighborPrefixResolver.neighborRowDisplayName(
                        resolution,
                        unknownNeighborLabel,
                    )
                    if (overlayNavigator != null && contactId != null) {
                        overlayNavigator.push(
                            ShellOverlayRoute.NeighborSnrChart(
                                contactId = contactId,
                                neighborName = name,
                                prefixHex = neighbor.publicKeyPrefix.toUppercaseHex(),
                            ),
                        )
                    } else {
                        chartNeighbor = NeighborChartTarget(
                            name = name,
                            prefix = neighbor.publicKeyPrefix.toByteArray(),
                        )
                    }
                },
                isRadioReady = isRadioReady,
            )
            OwnerInfoSection(viewModel = viewModel, state = state, isRadioReady = isRadioReady)
            BatteryCurveSection(
                expanded = state.batteryCurveExpanded,
                onExpandedChange = viewModel::setBatteryCurveExpanded,
                isSavingOcv = state.isSavingOcv,
                ocvError = state.ocvError,
                selectedPreset = state.ocvPreset,
                values = state.ocvValues,
                isRadioReady = isRadioReady,
                onSelectPreset = viewModel::selectOcvPreset,
                onCommitValues = viewModel::commitOcvValues,
            )
            liveRouteContact?.let { contact ->
                NodeRoutePathSection(
                    expanded = state.routePathExpanded,
                    onExpandedChange = viewModel::setRoutePathExpanded,
                    contact = contact,
                    contacts = nameContacts,
                    discovered = nameDiscovered,
                    userLocation = userLocation(),
                )
            }
        }

        if (showNeighborsMap) {
            NeighborsMapSheet(
                target = target,
                neighbors = state.neighbors,
                contacts = mapContacts,
                discovered = nameDiscovered,
                userLocation = userLocation(),
                keyDisplayByteCount = keyDisplayByteCount,
                colorSchemePreference = mapColorSchemePreference,
                isOffline = isOffline,
                locationService = locationService,
                preferences = preferences,
                onDismiss = { showNeighborsMap = false },
                mapChrome = mapChrome,
            )
        }

        chartNeighbor?.let { target ->
            NeighborSnrChartSheet(
                name = target.name,
                prefix = target.prefix,
                snapshots = historySnapshots,
                nowEpochSeconds = resolvedNow,
                onDismiss = { chartNeighbor = null },
                selectedRange = selectedHistoryRange,
                onRangeChange = onHistoryRangeChange,
            )
        }

        NodeHistoryDialogs(
            showStatusHistory = showStatusHistory,
            showTelemetryHistory = showTelemetryHistory,
            onDismissStatus = { showStatusHistory = false },
            onDismissTelemetry = { showTelemetryHistory = false },
            snapshots = historySnapshots,
            nowEpochSeconds = resolvedNow,
            ocvArray = state.ocvValues,
            neighborNameResolver = { prefix ->
                NeighborPrefixResolver.resolve(prefix, nameContacts, nameDiscovered, userLocation()).displayName
            },
            mapColorSchemePreference = mapColorSchemePreference,
            mapStyle = mapChrome.style,
            isOffline = isOffline,
            locationService = locationService,
            userLocation = userLocation(),
            mapChrome = mapChrome,
            hasAnyHistory = hasAnyHistory,
            selectedRange = selectedHistoryRange,
            onRangeChange = onHistoryRangeChange,
        )
    }
}

internal val SENSOR_MANAGEMENT_TABS = listOf(AdminManagementTab.SETTINGS, AdminManagementTab.CLI)

@Composable
fun SensorSettingsScreen(
    viewModel: SensorSettingsViewModel,
    cliViewModel: NodeCliViewModel,
    isSessionAuthorized: Boolean,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val authorized = isSessionAuthorized && !state.sessionEnded
    var tab by remember { mutableStateOf(AdminManagementTab.SETTINGS) }
    LaunchedEffect(authorized) { if (authorized) viewModel.loadIfNeeded() }
    Column(modifier.fillMaxSize()) {
        AdminManagementTabRow(selected = tab, onSelect = { tab = it }, tabs = SENSOR_MANAGEMENT_TABS)
        when (tab) {
            AdminManagementTab.CLI -> NodeCliScreen(viewModel = cliViewModel)
            else -> SensorSettingsForm(state = state, viewModel = viewModel, authorized = authorized)
        }
    }
    state.errorMessage?.let { message ->
        AcknowledgedAlertDialog(
            title = stringResource(R.string.settings_alert_error_title),
            message = message,
            confirmLabel = stringResource(R.string.localizable_common_ok),
            onDismiss = viewModel::dismissError,
        )
    }
}

@Composable
private fun SensorSettingsForm(state: SensorSettingsState, viewModel: SensorSettingsViewModel, authorized: Boolean) {
    var confirmReboot by remember { mutableStateOf(false) }
    val canSend = viewModel.canSend(state)
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.isMutating) CenteredProgress()
        if (state.requiresReload) {
            SensorNotice(stringResource(R.string.localizable_error_remote_node_sensor_outcome_unknown))
        }
        state.status?.let { SensorNotice(stringResource(it.messageResource())) }
        if (!authorized) SensorNotice(stringResource(R.string.remotenodes_remote_nodes_sensor_admin_required))
        PreferenceHubCard(title = null) {
            when {
                state.isLoading -> CenteredProgress()
                state.hasLoaded && state.settings.isEmpty() ->
                    SensorNotice(stringResource(R.string.remotenodes_remote_nodes_sensor_empty))
            }
            for (setting in state.settings) {
                SensorSettingRow(
                    key = setting.key,
                    draft = state.drafts[setting.key].orEmpty(),
                    canSave = viewModel.canSave(setting.key, state),
                    onDraftChange = { viewModel.setDraft(setting.key, it) },
                    onSave = { viewModel.save(setting.key) },
                )
            }
            TextButton(
                onClick = viewModel::reload,
                enabled = canSend,
                modifier = Modifier.padding(horizontal = 8.dp),
            ) { Text(stringResource(R.string.remotenodes_remote_nodes_sensor_reload)) }
        }
        PreferenceHubFooter(stringResource(R.string.remotenodes_remote_nodes_sensor_runtime_only))
        OutlinedButton(
            onClick = { confirmReboot = true },
            enabled = canSend,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        ) { Text(stringResource(R.string.remotenodes_remote_nodes_settings_reboot)) }
    }
    if (confirmReboot) {
        ConfirmAlertDialog(
            title = stringResource(R.string.remotenodes_remote_nodes_settings_reboot),
            message = stringResource(R.string.remotenodes_remote_nodes_sensor_reboot_confirmation),
            confirmLabel = stringResource(R.string.remotenodes_remote_nodes_settings_reboot),
            dismissLabel = stringResource(R.string.contacts_common_cancel),
            confirmColor = MaterialTheme.colorScheme.error,
            onConfirm = {
                confirmReboot = false
                viewModel.reboot()
            },
            onDismiss = { confirmReboot = false },
        )
    }
}

@Composable
private fun SensorSettingRow(
    key: String,
    draft: String,
    canSave: Boolean,
    onDraftChange: (String) -> Unit,
    onSave: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(text = key, style = MaterialTheme.typography.titleSmall)
        AppOutlinedTextField(
            value = draft,
            onValueChange = onDraftChange,
            label = { Text(stringResource(R.string.remotenodes_remote_nodes_sensor_value)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = key },
        )
        Button(onClick = onSave, enabled = canSave) {
            Text(stringResource(R.string.remotenodes_remote_nodes_sensor_save))
        }
    }
}

@Composable
private fun SensorNotice(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@Composable
private fun CenteredProgress() {
    Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
}

private fun SensorSettingsStatus.messageResource() = when (this) {
    SensorSettingsStatus.SAVED -> R.string.remotenodes_remote_nodes_sensor_saved
    SensorSettingsStatus.REBOOT_SENT -> R.string.remotenodes_remote_nodes_sensor_reboot_sent
    SensorSettingsStatus.POWER_OFF_SENT -> R.string.remotenodes_remote_nodes_node_cli_power_off_sent
}
