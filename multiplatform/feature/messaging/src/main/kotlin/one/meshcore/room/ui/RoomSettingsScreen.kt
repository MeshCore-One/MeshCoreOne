package one.meshcore.room.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.chat.ConversationListStore
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.core.resources.R
import one.meshcore.map.LocationService
import one.meshcore.meshcore.StatusResponse
import one.meshcore.model.Uuid
import one.meshcore.remotenode.isAdmin
import one.meshcore.remotenode.ui.DismissibleApplyBanner
import one.meshcore.remotenode.ui.NodeStatusFormat
import one.meshcore.remotenode.ui.RemoteRebootConfirmDialog
import one.meshcore.remotenode.ui.RemoteSettingsLocationHost
import one.meshcore.remotenode.ui.StatusMetricDeltas
import one.meshcore.remotenode.ui.StatusRows
import one.meshcore.room.RoomAdminService
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.ShellCoverScaffold
import one.meshcore.ui.preferenceHubScroll

@Composable
fun RoomSettingsScreen(
    viewModel: RoomSettingsViewModel,
    modifier: Modifier = Modifier,
    locationService: LocationService? = null,
    isRadioReady: Boolean = true,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    RemoteSettingsLocationHost(
        loadKey = viewModel,
        onLoad = viewModel::loadOpenSections,
        latitudeText = state.identity.latitudeText,
        longitudeText = state.identity.longitudeText,
        locationService = locationService,
        isRadioReady = isRadioReady,
        onSave = viewModel::setLocationFromPicker,
        modifier = modifier,
    ) { openLocationPicker ->
        Column(modifier = modifier.preferenceHubScroll()) {
            DismissibleApplyBanner(state.applyBanner, viewModel::clearApplyBanner)

            RoomAccessSection(isRadioReady = isRadioReady, state = state, viewModel = viewModel)
            RoomRadioSection(isRadioReady = isRadioReady, state = state, viewModel = viewModel)
            RoomBehaviorSection(isRadioReady = isRadioReady, state = state, viewModel = viewModel)
            RoomIdentitySection(
                isRadioReady = isRadioReady,
                state = state,
                viewModel = viewModel,
                onPickLocation = openLocationPicker,
            )
            RoomContactInfoSection(isRadioReady = isRadioReady, state = state, viewModel = viewModel)
            RoomSecuritySection(isRadioReady = isRadioReady, state = state, viewModel = viewModel)
            RoomDeviceInfoSection(isRadioReady = isRadioReady, state = state, viewModel = viewModel)
            RoomDeviceActionsSection(isRadioReady = isRadioReady, state = state, viewModel = viewModel)
        }

        if (state.showRebootConfirm) {
            RemoteRebootConfirmDialog(
                isRadioReady = isRadioReady,
                title = R.string.remotenodes_remote_nodes_room_settings_reboot_confirm_title,
                message = R.string.remotenodes_remote_nodes_room_settings_reboot_message,
                onConfirm = viewModel::confirmReboot,
                onDismiss = { viewModel.setShowRebootConfirm(false) },
            )
        }
    }
}

@StringRes internal fun roomIdentityNameLabel(): Int = R.string.remotenodes_remote_nodes_name

@StringRes internal fun roomRadioFooter(): Int = R.string.remotenodes_remote_nodes_settings_radio_footer

@StringRes internal fun roomDeviceInfoFooter(): Int = R.string.remotenodes_remote_nodes_settings_device_info_footer

internal fun roomAccessFieldEnabled(valueLoaded: Boolean, isApplying: Boolean): Boolean = valueLoaded && !isApplying

internal fun roomAccessFieldLoadCaption(
    valueLoaded: Boolean,
    isLoading: Boolean,
    hasError: Boolean,
    copy: RoomAccessLoadCopy,
): String? = when {
    valueLoaded -> null
    isLoading -> copy.loading
    hasError -> copy.failed
    else -> copy.dash
}

@Composable
internal fun RoomStatusRows(status: StatusResponse, deltas: StatusMetricDeltas, ocvValues: List<Int>) {
    StatusRows(
        status = status,
        deltas = deltas,
        ocvValues = ocvValues,
        batteryLeadsWithVoltage = true,
    )
    val postsReceived = status.roomServerPostedCount?.let { NodeStatusFormat.count(it.toLong()) } ?: EM_DASH
    ListItem(
        trailingContent = {
            Text(
                text = postsReceived,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_room_status_posts_received))
    }
    val postsPushed = status.roomServerPostPushCount?.let { NodeStatusFormat.count(it.toLong()) } ?: EM_DASH
    ListItem(
        trailingContent = {
            Text(
                text = postsPushed,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.remotenodes_remote_nodes_room_status_posts_pushed))
    }
}

private const val EM_DASH = "—"

@Composable
internal fun RoomDetailInfoOverlays(
    showInfo: Boolean,
    onDismissInfo: () -> Unit,
    onOpenStatus: (String) -> Unit,
    onOpenSettings: (String) -> Unit,
    currentSession: () -> RemoteNodeSessionDto,
    conversationListStore: () -> ConversationListStore?,
    onConversationsChanged: suspend () -> Unit,
    updateBadge: suspend () -> Unit,
    connectionState: StateFlow<RadioConnectionState>,
    roomAdminService: () -> RoomAdminService?,
    contactService: () -> ContactService?,
    radioId: () -> Uuid?,
    scope: CoroutineScope,
) {
    if (!showInfo) return
    val current = currentSession()
    ShellCoverDialog(
        onDismiss = onDismissInfo,
        title = stringResource(R.string.remotenodes_remote_nodes_room_info_title),
    ) { padding ->
        RoomInfoSheetBody(
            session = current,
            onOpenStatus = onOpenStatus,
            onOpenSettings = onOpenSettings,
            conversationListStore = conversationListStore,
            onConversationsChanged = onConversationsChanged,
            updateBadge = updateBadge,
            connectionState = connectionState,
            roomAdminService = roomAdminService,
            contactService = contactService,
            radioId = radioId,
            scope = scope,
            modifier = Modifier.padding(padding),
        )
    }
}

@Composable
fun RoomInfoOverlayHost(
    session: RemoteNodeSessionDto,
    onDismiss: () -> Unit,
    onOpenStatus: (String) -> Unit,
    onOpenSettings: (String) -> Unit,
    conversationListStore: () -> ConversationListStore?,
    onConversationsChanged: suspend () -> Unit,
    updateBadge: suspend () -> Unit,
    connectionState: StateFlow<RadioConnectionState>,
    roomAdminService: () -> RoomAdminService?,
    contactService: () -> ContactService?,
    radioId: () -> Uuid?,
    scope: CoroutineScope,
    contactStore: () -> ContactStore? = { contactService()?.store },
) {
    ShellCoverScaffold(
        onDismiss = onDismiss,
        title = stringResource(R.string.remotenodes_remote_nodes_room_info_title),
    ) { padding ->
        RoomInfoSheetBody(
            session = session,
            onOpenStatus = onOpenStatus,
            onOpenSettings = onOpenSettings,
            conversationListStore = conversationListStore,
            onConversationsChanged = onConversationsChanged,
            updateBadge = updateBadge,
            connectionState = connectionState,
            roomAdminService = roomAdminService,
            contactService = contactService,
            radioId = radioId,
            scope = scope,
            modifier = Modifier.padding(padding),
            contactStore = contactStore,
        )
    }
}

@Composable
private fun RoomInfoSheetBody(
    session: RemoteNodeSessionDto,
    onOpenStatus: (String) -> Unit,
    onOpenSettings: (String) -> Unit,
    conversationListStore: () -> ConversationListStore?,
    onConversationsChanged: suspend () -> Unit,
    updateBadge: suspend () -> Unit,
    connectionState: StateFlow<RadioConnectionState>,
    roomAdminService: () -> RoomAdminService?,
    contactService: () -> ContactService?,
    radioId: () -> Uuid?,
    scope: CoroutineScope,
    modifier: Modifier = Modifier,
    contactStore: () -> ContactStore? = { contactService()?.store },
) {
    val adminReady = session.isConnected && roomAdminService() != null
    RoomInfoSheet(
        session = session,
        onPinnedChange = { pin ->
            val listStore = conversationListStore() ?: return@RoomInfoSheet
            listStore.setSessionPinned(session.id, pin)
            scope.launch { onConversationsChanged() }
        },
        onNotificationLevelChange = { level ->
            conversationListStore()?.setSessionNotificationLevel(session.id, level)
            scope.launch {
                onConversationsChanged()
                updateBadge()
            }
        },
        isRadioReady = { connectionState.value.isReady },
        onOpenStatus = {
            scope.launch {
                resolveRoomContact(radioId, contactStore, session)?.let { contact ->
                    onOpenStatus(contact.id.value)
                }
            }
            Unit
        }.takeIf { adminReady },
        onOpenSettings = {
            scope.launch {
                resolveRoomContact(radioId, contactStore, session)?.let { contact ->
                    onOpenSettings(contact.id.value)
                }
            }
            Unit
        }.takeIf { adminReady && session.isAdmin },
        modifier = modifier,
    )
}

internal suspend fun resolveRoomContact(
    radioId: () -> Uuid?,
    contactStore: () -> ContactStore?,
    session: RemoteNodeSessionDto,
): ContactDto? {
    val radio = radioId() ?: return null
    return loadRoomAuthContact(
        fetchSession = { session },
        fetchContact = { current -> contactStore()?.fetchContact(radio, current.publicKey) },
    )
}
