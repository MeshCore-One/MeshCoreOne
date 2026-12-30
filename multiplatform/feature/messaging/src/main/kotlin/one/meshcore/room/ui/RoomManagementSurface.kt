package one.meshcore.room.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.battery.ui.BatteryCurveSection
import one.meshcore.cli.CliRemoteTarget
import one.meshcore.contact.ContactService
import one.meshcore.contact.UserLocation
import one.meshcore.core.resources.R
import one.meshcore.map.LocationService
import one.meshcore.map.ui.LocalMapColorSchemePreference
import one.meshcore.map.ui.LocalMapOffline
import one.meshcore.map.ui.rememberMapDisplayChrome
import one.meshcore.model.Uuid
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.remotenode.NodeAdminActions
import one.meshcore.remotenode.NodeSettingsController
import one.meshcore.remotenode.NodeSnapshotService
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.isAdmin
import one.meshcore.remotenode.ui.AdminManagementTab
import one.meshcore.remotenode.ui.AdminManagementTabRow
import one.meshcore.remotenode.ui.ApplyButton
import one.meshcore.remotenode.ui.LiveTelemetryReadout
import one.meshcore.remotenode.ui.NODE_SETTINGS_PASSWORD_KEYBOARD
import one.meshcore.remotenode.ui.NodeCliScreen
import one.meshcore.remotenode.ui.NodeCliViewModel
import one.meshcore.remotenode.ui.NodeHistoryDialogs
import one.meshcore.remotenode.ui.NodeHistoryKind
import one.meshcore.remotenode.ui.NodeLocationFixSheet
import one.meshcore.remotenode.ui.NodeStatusHeader
import one.meshcore.remotenode.ui.RemoteAdminWorkspaces
import one.meshcore.remotenode.ui.RemoteBehaviorSection
import one.meshcore.remotenode.ui.RemoteContactInfoSection
import one.meshcore.remotenode.ui.RemoteDeviceActionsSection
import one.meshcore.remotenode.ui.RemoteDeviceInfoSection
import one.meshcore.remotenode.ui.RemoteIdentitySection
import one.meshcore.remotenode.ui.RemoteMutation
import one.meshcore.remotenode.ui.RemoteRadioSection
import one.meshcore.remotenode.ui.RemoteSecuritySection
import one.meshcore.remotenode.ui.SectionErrorText
import one.meshcore.remotenode.ui.SettingsDisclosure
import one.meshcore.remotenode.ui.SettingsDisclosureBody
import one.meshcore.remotenode.ui.SettingsDisclosureFields
import one.meshcore.remotenode.ui.StatusHistoryLink
import one.meshcore.remotenode.ui.StatusSection
import one.meshcore.remotenode.ui.ViewLocationOnMapButton
import one.meshcore.remotenode.ui.nodeSettingsDoneKeyboardActions
import one.meshcore.remotenode.ui.previousVisitLabel
import one.meshcore.remotenode.ui.rememberNodeCliMessages
import one.meshcore.room.RoomAccessActions
import one.meshcore.room.RoomAdminService
import one.meshcore.room.RoomSettingsController
import one.meshcore.settings.ui.SettingsToggleRow
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.ui.AppOutlinedPasswordField
import one.meshcore.ui.LocalShellOverlayNavigator
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubStatusRow
import one.meshcore.ui.preferenceHubScroll
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.ExperimentalTime

@Composable
fun RoomManagementSurface(
    session: RoomMembershipDto,
    roomAdminService: () -> RoomAdminService?,
    modifier: Modifier = Modifier,
    locationService: LocationService? = null,
    isRadioReady: Boolean = true,
    isRadioConnected: () -> Boolean = { isRadioReady },
    nodeSnapshotService: () -> NodeSnapshotService? = { null },
    contactService: () -> ContactService? = { null },
    radioId: () -> Uuid? = { null },
    mapColorSchemePreference: AppColorSchemePreference = LocalMapColorSchemePreference.current,
    isOffline: Boolean = LocalMapOffline.current,
    userLocation: UserLocation? = null,
    mapDisplayPreferences: one.meshcore.map.MapDisplayPreferencesStore? = null,
    workspaces: RemoteAdminWorkspaces? = null,
    contactId: String? = null,
    onRebootDisconnect: (suspend () -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val admin = roomAdminService()
    val latestIsRadioConnected = rememberUpdatedState(isRadioConnected)
    val currentRoomAdminService by rememberUpdatedState(roomAdminService)
    val currentNodeSnapshotService by rememberUpdatedState(nodeSnapshotService)
    val currentContactService by rememberUpdatedState(contactService)
    val currentRadioId by rememberUpdatedState(radioId)
    val sessionId = session.id
    val adminService = { currentRoomAdminService() ?: throw RemoteNodeError.NotConnected }
    val send: suspend (String, Duration) -> String = { command, timeout ->
        adminService().sendCommand(sessionId, command, timeout)
    }
    val sendRaw: suspend (String, Duration) -> String = { command, timeout ->
        adminService().sendRawCommand(sessionId, command, timeout)
    }
    val adminActions = NodeAdminActions(
        fetchClock = { adminService().fetchClock(sessionId) },
        syncClock = { adminService().syncClock(sessionId) },
        forceAdvert = { adminService().forceAdvert(sessionId) },
        changeAdminPassword = { pwd -> adminService().changeAdminPassword(sessionId, pwd) },
        reboot = { adminService().reboot(sessionId) },
    )
    val roomAccessActions = RoomAccessActions(
        getGuestPassword = { adminService().getGuestPassword(sessionId) },
        setGuestPassword = { pwd -> adminService().setGuestPassword(sessionId, pwd) },
        getAllowReadOnly = { adminService().getAllowReadOnly(sessionId) },
        setAllowReadOnly = { allow -> adminService().setAllowReadOnly(sessionId, allow) },
    )
    val family = workspaces?.family(session)
    LaunchedEffect(workspaces, admin) { workspaces?.reattach() }
    var tab by remember(sessionId, session.radioID) { mutableStateOf(AdminManagementTab.SETTINGS) }

    Column(modifier = modifier.fillMaxWidth()) {
        if (session.isAdmin) {
            AdminManagementTabRow(selected = tab, onSelect = { tab = it })
        }
        when (tab) {
            AdminManagementTab.SETTINGS -> {
                val settingsViewModel = family?.roomSettings(onRebootDisconnect)
                    ?: remember(sessionId, session.radioID, admin) {
                        RoomSettingsViewModel(
                            scope = scope,
                            controller = RoomSettingsController(
                                helper = NodeSettingsController(send, sendRaw, adminActions),
                                roomAccessActions = roomAccessActions,
                            ),
                            roomAdminService = roomAdminService,
                            onRebootDisconnect = onRebootDisconnect,
                        )
                    }
                DisposableEffect(settingsViewModel) {
                    val mount = settingsViewModel.settingsShown()
                    onDispose {
                        settingsViewModel.settingsHidden(mount)
                        if (workspaces == null) settingsViewModel.cleanup()
                    }
                }
                RoomSettingsScreen(
                    viewModel = settingsViewModel,
                    locationService = locationService,
                    isRadioReady = isRadioReady,
                )
            }
            AdminManagementTab.CLI -> {
                val cliMessages = rememberNodeCliMessages()
                val currentCliMessages by rememberUpdatedState(cliMessages)
                val cliViewModel =
                    family?.cli(cliMessages) ?: remember(sessionId, session.radioID, session.name, admin) {
                        NodeCliViewModel(
                            scope = scope,
                            sessionName = session.name,
                            messages = { currentCliMessages },
                            dependencies = NodeCliViewModel.Dependencies(
                                repeaterAdminService = { null },
                                sessionId = { sessionId },
                                sendRawCommand = sendRaw,
                                remoteTarget = CliRemoteTarget.ROOM,
                            ),
                        )
                    }
                DisposableEffect(cliViewModel) {
                    onDispose { if (workspaces == null) cliViewModel.close() }
                }
                LaunchedEffect(cliViewModel, cliMessages) { cliViewModel.refreshLocalizedCopy() }
                NodeCliScreen(viewModel = cliViewModel)
            }
            AdminManagementTab.TELEMETRY -> {
                val statusViewModel =
                    family?.roomStatus() ?: remember(session.id, session.radioID, session.publicKey.contentHashCode()) {
                        RoomStatusViewModel(
                            scope = scope,
                            target = session.toRoomAdminTarget(),
                            dependencies = RoomStatusViewModel.Dependencies(
                                roomAdminService = { currentRoomAdminService() },
                                nodeSnapshotService = { currentNodeSnapshotService() },
                                contactService = { currentContactService() },
                                radioId = { currentRadioId() },
                                isRadioConnected = { latestIsRadioConnected.value() },
                            ),
                        )
                    }
                DisposableEffect(statusViewModel) {
                    onDispose { if (workspaces == null) statusViewModel.close() }
                }
                RoomStatusScreen(
                    viewModel = statusViewModel,
                    session = session,
                    isRadioReady = isRadioReady,
                    mapColorSchemePreference = mapColorSchemePreference,
                    isOffline = isOffline,
                    locationService = locationService,
                    userLocation = userLocation,
                    mapDisplayPreferences = mapDisplayPreferences,
                    contactId = contactId,
                )
            }
        }
    }
}

@Composable
internal fun RoomAccessSection(isRadioReady: Boolean, state: RoomSettingsUiState, viewModel: RoomSettingsViewModel) {
    val access = state.roomAccess
    val isApplying = state.isMutating(RemoteMutation.ROOM_ACCESS)
    SettingsDisclosure(
        expanded = access.load.expanded,
        onExpandedChange = viewModel::setRoomAccessExpanded,
        isRadioReady = isRadioReady,
        title = stringResource(R.string.remotenodes_remote_nodes_room_settings_room_settings_section),
        isLoading = access.load.isLoading,
        onReload = viewModel::loadRoomAccess,
        footer = stringResource(R.string.remotenodes_remote_nodes_room_settings_room_settings_footer),
    ) {
        SettingsDisclosureBody(
            isRadioReady = isRadioReady,
            isLoading = access.load.isLoading,
            loaded = access.load.loaded,
            sectionError = access.load.hasError,
            onReload = viewModel::loadRoomAccess,
            error = access.load.error,
        ) {
            val loadCopy = RoomAccessLoadCopy(
                loading = stringResource(R.string.remotenodes_remote_nodes_settings_loading),
                failed = stringResource(R.string.remotenodes_remote_nodes_settings_failed_to_load),
            )
            val passwordCaption = roomAccessFieldLoadCaption(
                valueLoaded = access.guestPassword != null,
                isLoading = access.load.isLoading,
                hasError = access.load.hasError,
                copy = loadCopy,
            )
            val readOnlyCaption = roomAccessFieldLoadCaption(
                valueLoaded = access.allowReadOnly != null,
                isLoading = access.load.isLoading,
                hasError = access.load.hasError,
                copy = loadCopy,
            )
            SettingsDisclosureFields {
                val focusManager = LocalFocusManager.current
                AppOutlinedPasswordField(
                    value = access.guestPassword.orEmpty(),
                    onValueChange = viewModel::setGuestPassword,
                    enabled = roomAccessFieldEnabled(
                        valueLoaded = access.guestPassword != null,
                        isApplying = isApplying,
                    ),
                    label = {
                        Text(stringResource(R.string.remotenodes_remote_nodes_room_settings_guest_password))
                    },
                    trailingIcon = passwordCaption?.let { caption ->
                        { Text(caption, style = MaterialTheme.typography.labelSmall) }
                    },
                    keyboardOptions = NODE_SETTINGS_PASSWORD_KEYBOARD,
                    onKeyboardAction = { focusManager.clearFocus() },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            SettingsToggleRow(
                label = stringResource(R.string.remotenodes_remote_nodes_room_settings_allow_read_only),
                supporting = stringResource(
                    R.string.remotenodes_remote_nodes_room_settings_allow_read_only_footer,
                ),
                checked = access.allowReadOnly == true,
                onCheckedChange = viewModel::setAllowReadOnly,
                enabled = roomAccessFieldEnabled(
                    valueLoaded = access.allowReadOnly != null,
                    isApplying = isApplying,
                ),
                valueDescription = readOnlyCaption,
            )
            if (readOnlyCaption != null) {
                PreferenceHubStatusRow(readOnlyCaption)
            }
            SettingsDisclosureFields {
                ApplyButton(
                    isRadioReady = isRadioReady,
                    label = stringResource(R.string.remotenodes_remote_nodes_room_settings_apply_room_settings),
                    enabled = access.modified && !isApplying,
                    isApplying = isApplying,
                    showSuccess = state.isFlashing(RemoteMutation.ROOM_ACCESS),
                    onClick = viewModel::applyRoomAccess,
                )
            }
        }
    }
}

@Composable
internal fun RoomRadioSection(isRadioReady: Boolean, state: RoomSettingsUiState, viewModel: RoomSettingsViewModel) {
    RemoteRadioSection(
        onExpandedChange = viewModel::setRadioExpanded,
        isRadioReady = isRadioReady,
        fields = state.radio,
        isApplying = state.isMutating(RemoteMutation.RADIO),
        syncBlocked = state.isBlockedByOtherMutation(RemoteMutation.RADIO),
        footer = roomRadioFooter(),
        restartWarning = R.string.remotenodes_remote_nodes_room_settings_radio_restart_warning,
        doneActions = nodeSettingsDoneKeyboardActions(LocalFocusManager.current),
        onReload = viewModel::loadRadio,
        onFrequencyChange = viewModel::setFrequencyText,
        onBandwidth = viewModel::setBandwidth,
        onSpreadingFactor = viewModel::setSpreadingFactor,
        onCodingRate = viewModel::setCodingRate,
        onApply = viewModel::applyRadio,
    )
}

@Composable
internal fun RoomBehaviorSection(isRadioReady: Boolean, state: RoomSettingsUiState, viewModel: RoomSettingsViewModel) {
    RemoteBehaviorSection(
        onExpandedChange = viewModel::setBehaviorExpanded,
        isRadioReady = isRadioReady,
        fields = state.behavior,
        isApplying = state.isMutating(RemoteMutation.BEHAVIOR),
        applySuccess = state.isFlashing(RemoteMutation.BEHAVIOR),
        syncBlocked = false,
        footer = stringResource(R.string.remotenodes_remote_nodes_room_settings_behavior_footer),
        doneActions = nodeSettingsDoneKeyboardActions(LocalFocusManager.current),
        onReload = viewModel::loadBehavior,
        onAdvertIntervalChange = viewModel::setAdvertIntervalText,
        onFloodAdvertIntervalChange = viewModel::setFloodAdvertIntervalText,
        onFloodMaxHopsChange = viewModel::setFloodMaxHopsText,
        onApply = viewModel::applyBehavior,
    )
}

@Composable
internal fun RoomIdentitySection(
    isRadioReady: Boolean,
    state: RoomSettingsUiState,
    viewModel: RoomSettingsViewModel,
    onPickLocation: () -> Unit,
) {
    RemoteIdentitySection(
        onExpandedChange = viewModel::setIdentityExpanded,
        isRadioReady = isRadioReady,
        fields = state.identity,
        isApplying = state.isMutating(RemoteMutation.IDENTITY),
        applySuccess = state.isFlashing(RemoteMutation.IDENTITY),
        syncBlocked = state.isBlockedByOtherMutation(RemoteMutation.IDENTITY),
        doneActions = nodeSettingsDoneKeyboardActions(LocalFocusManager.current),
        nameLabel = roomIdentityNameLabel(),
        onReload = viewModel::loadIdentity,
        onNameChange = viewModel::setName,
        onLatitudeChange = viewModel::setLatitudeText,
        onLongitudeChange = viewModel::setLongitudeText,
        onPickOnMap = onPickLocation,
        onApply = viewModel::applyIdentity,
    )
}

@Composable
internal fun RoomContactInfoSection(
    isRadioReady: Boolean,
    state: RoomSettingsUiState,
    viewModel: RoomSettingsViewModel,
) {
    RemoteContactInfoSection(
        onExpandedChange = viewModel::setContactInfoExpanded,
        isRadioReady = isRadioReady,
        fields = state.contactInfo,
        applyBanner = state.applyBanner,
        isApplying = state.isMutating(RemoteMutation.CONTACT_INFO),
        applySuccess = state.isFlashing(RemoteMutation.CONTACT_INFO),
        syncBlocked = state.isBlockedByOtherMutation(RemoteMutation.CONTACT_INFO),
        onReload = viewModel::loadContactInfo,
        onOwnerInfoChange = viewModel::setOwnerInfo,
        onApply = viewModel::applyContactInfo,
    )
}

@Composable
internal fun RoomSecuritySection(isRadioReady: Boolean, state: RoomSettingsUiState, viewModel: RoomSettingsViewModel) {
    RemoteSecuritySection(
        onExpandedChange = viewModel::setSecurityExpanded,
        isRadioReady = isRadioReady,
        fields = state.security,
        isChangingPassword = state.isMutating(RemoteMutation.PASSWORD),
        changePasswordSuccess = state.isFlashing(RemoteMutation.PASSWORD),
        syncBlocked = state.isBlockedByOtherMutation(RemoteMutation.PASSWORD),
        onNewPassword = viewModel::setNewPassword,
        onConfirmPassword = viewModel::setConfirmPassword,
        onChangePassword = viewModel::changePassword,
    )
}

@Composable
internal fun RoomDeviceInfoSection(
    isRadioReady: Boolean,
    state: RoomSettingsUiState,
    viewModel: RoomSettingsViewModel,
) {
    RemoteDeviceInfoSection(
        onExpandedChange = viewModel::setDeviceInfoExpanded,
        isRadioReady = isRadioReady,
        fields = state.deviceInfo,
        footer = roomDeviceInfoFooter(),
        onReload = viewModel::loadDeviceInfo,
    )
}

@Composable
internal fun RoomDeviceActionsSection(
    isRadioReady: Boolean,
    state: RoomSettingsUiState,
    viewModel: RoomSettingsViewModel,
) {
    RemoteDeviceActionsSection(
        onExpandedChange = viewModel::setDeviceActionsExpanded,
        isRadioReady = isRadioReady,
        expanded = state.deviceActionsExpanded,
        activeMutations = state.activeMutations,
        syncBlocked = state.isBlockedByOtherMutation(RemoteMutation.TIME_SYNC),
        onSendAdvert = viewModel::sendAdvert,
        onSyncTime = viewModel::syncTime,
        onReboot = { viewModel.setShowRebootConfirm(true) },
    )
}

@OptIn(ExperimentalTime::class)
@Composable
fun RoomStatusScreen(
    viewModel: RoomStatusViewModel,
    session: RoomMembershipDto,
    modifier: Modifier = Modifier,
    isRadioReady: Boolean = true,
    mapColorSchemePreference: AppColorSchemePreference = LocalMapColorSchemePreference.current,
    isOffline: Boolean = LocalMapOffline.current,
    locationService: LocationService? = null,
    userLocation: UserLocation? = null,
    mapDisplayPreferences: one.meshcore.map.MapDisplayPreferencesStore? = null,
    contactId: String? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val mapChrome = rememberMapDisplayChrome(mapDisplayPreferences)
    val overlayNavigator = LocalShellOverlayNavigator.current
    var showLocationFix by remember { mutableStateOf(false) }
    var showStatusHistory by remember { mutableStateOf(false) }
    var showTelemetryHistory by remember { mutableStateOf(false) }
    LaunchedEffect(viewModel, state.statusExpanded, state.telemetryExpanded) {
        if (state.statusExpanded || state.telemetryExpanded) viewModel.loadHistory()
    }

    val nowEpochSeconds = Clock.System.now().epochSeconds.toDouble()
    val historySnapshots = state.historySnapshots

    Box(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.preferenceHubScroll()) {
            NodeStatusHeader(
                target = session.toRoomAdminTarget(),
                modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding),
            )
            StatusSection(
                title = stringResource(R.string.remotenodes_remote_nodes_status_status_section),
                isLoading = state.isLoadingStatus,
                expanded = state.statusExpanded,
                onExpandedChange = viewModel::setStatusExpanded,
                isRadioReady = isRadioReady,
                onReload = { viewModel.requestStatus() },
            ) {
                val status = state.status
                when {
                    state.statusSectionError != null && status == null -> SectionErrorText(state.statusSectionError)
                    status != null -> {
                        RoomStatusRows(status, state.statusDeltas, state.ocvValues)
                        state.previousStatusSnapshot?.let { previous ->
                            PreferenceHubStatusRow(previousVisitLabel(previous.timestamp, nowEpochSeconds))
                        }
                        StatusHistoryLink(
                            onClick = {
                                if (overlayNavigator != null && contactId != null) {
                                    overlayNavigator.push(
                                        ShellOverlayRoute.TelemetryHistory(contactId, NodeHistoryKind.STATUS.name),
                                    )
                                } else {
                                    showStatusHistory = true
                                }
                            },
                        )
                    }
                }
            }
            StatusSection(
                title = stringResource(R.string.remotenodes_remote_nodes_status_telemetry),
                isLoading = state.isLoadingTelemetry,
                expanded = state.telemetryExpanded,
                onExpandedChange = viewModel::setTelemetryExpanded,
                isRadioReady = isRadioReady,
                onReload = { viewModel.requestTelemetry() },
                footer = stringResource(R.string.remotenodes_remote_nodes_status_telemetry_footer),
            ) {
                LiveTelemetryReadout(
                    isLoading = state.isLoadingTelemetry,
                    loaded = state.telemetryLoaded,
                    sectionError = state.telemetrySectionError,
                    points = state.telemetryDataPoints,
                    ocvValues = state.ocvValues,
                )
                val currentFix = state.currentLocationFix
                if (state.telemetryLoaded && currentFix != null) {
                    ViewLocationOnMapButton(
                        onClick = {
                            if (overlayNavigator != null) {
                                overlayNavigator.push(
                                    ShellOverlayRoute.NodeLocationFix(
                                        latitude = currentFix.latitude,
                                        longitude = currentFix.longitude,
                                        label = session.name,
                                    ),
                                )
                            } else {
                                showLocationFix = true
                            }
                        },
                    )
                }
                if (state.telemetryLoaded) {
                    StatusHistoryLink(
                        onClick = {
                            if (overlayNavigator != null && contactId != null) {
                                overlayNavigator.push(
                                    ShellOverlayRoute.TelemetryHistory(contactId, NodeHistoryKind.TELEMETRY.name),
                                )
                            } else {
                                showTelemetryHistory = true
                            }
                        },
                    )
                }
            }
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
        }
        val fix = state.currentLocationFix
        if (showLocationFix && fix != null) {
            NodeLocationFixSheet(
                fix = fix,
                label = session.name,
                colorSchemePreference = mapColorSchemePreference,
                isOffline = isOffline,
                locationService = locationService,
                userLocation = userLocation,
                onDismiss = { showLocationFix = false },
                mapChrome = mapChrome,
            )
        }
        NodeHistoryDialogs(
            showStatusHistory = showStatusHistory,
            showTelemetryHistory = showTelemetryHistory,
            onDismissStatus = { showStatusHistory = false },
            onDismissTelemetry = { showTelemetryHistory = false },
            snapshots = historySnapshots,
            nowEpochSeconds = nowEpochSeconds,
            ocvArray = state.ocvValues,
            neighborNameResolver = { null },
            mapColorSchemePreference = mapColorSchemePreference,
            mapStyle = mapChrome.style,
            isOffline = isOffline,
            locationService = locationService,
            userLocation = userLocation,
            mapChrome = mapChrome,
        )
    }
}

private fun RoomMembershipDto.toRoomAdminTarget(): RemoteAdminTargetDto = RemoteAdminTargetDto(
    id = id,
    radioID = radioID,
    publicKey = publicKey,
    name = name,
    role = one.meshcore.model.RemoteNodeRole.ROOM_SERVER,
    latitude = latitude,
    longitude = longitude,
    isConnected = isConnected,
    permissionLevel = permissionLevel,
    lastConnectedDate = lastConnectedDate,
)
