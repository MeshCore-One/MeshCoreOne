@file:OptIn(ExperimentalTime::class)

package one.meshcore.contact.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import one.meshcore.avatar.AvatarCategory
import one.meshcore.avatar.AvatarCropGeometry
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactDetailLogic
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.contact.hasLocation
import one.meshcore.contact.isFloodRouted
import one.meshcore.contact.mapsGeoUri
import one.meshcore.contact.pingAnnouncement
import one.meshcore.contact.showsRemoteCli
import one.meshcore.contact.supportsWatchlist
import one.meshcore.core.resources.R
import one.meshcore.map.ui.LocalMapColorSchemePreference
import one.meshcore.map.ui.MapLibreHost
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.pathedit.PathDiscoveryResult
import one.meshcore.pathedit.PathEditError
import one.meshcore.pathedit.PathEditState
import one.meshcore.pathedit.PathManagementViewModel
import one.meshcore.pathedit.cancelDiscovery
import one.meshcore.pathedit.clearError
import one.meshcore.pathedit.dismissDiscoveryResult
import one.meshcore.pathedit.loadContacts
import one.meshcore.pathedit.ui.text
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.IMAGE_OVERLAY_CONTENT_COLOR
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.LocalShellContentRole
import one.meshcore.ui.LocalShellOverlayNavigator
import one.meshcore.ui.PlaceholderPane
import one.meshcore.ui.ShellContentRole
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.ShellCoverScaffold
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.menu.McMenuRole
import one.meshcore.ui.radioConnectionHint
import one.meshcore.ui.rememberAccessibilityAnnouncer
import one.meshcore.ui.rememberMinuteTickSeconds
import kotlin.time.ExperimentalTime

internal val SECTION_HORIZONTAL = 16.dp
internal val SECTION_GAP = 8.dp
internal const val DISABLED_ALPHA = 0.38f

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactDetailScreen(
    contactId: String,
    onBack: () -> Unit,
    onSendMessage: (ContactDto) -> Unit,
    onEditPath: (ContactDto) -> Unit,
    onShare: (ContactDto) -> Unit,
    onShowTelemetry: ((ContactDto) -> Unit)? = null,
    onShowSavedHistory: ((ContactDto) -> Unit)? = null,
    onJoinRoom: ((ContactDto) -> Unit)? = null,
    onManagement: ((ContactDto) -> Unit)? = null,
    onRemoteCli: ((ContactDto) -> Unit)? = null,
    onDeleted: () -> Unit = onBack,
    onMessagesCleared: () -> Unit = onBack,
    showFromDirectChat: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val viewModel: ContactDetailScreenViewModel = assistedMetroViewModel<
        ContactDetailScreenViewModel,
        ContactDetailScreenViewModel.Factory,
        >(key = "contact-detail:$contactId") { extras ->
        create(contactId, extras.createSavedStateHandle())
    }
    val uiBridge = LocalActivityUiHost.current
    val overlayNavigator = LocalShellOverlayNavigator.current
    val contactErrorText = rememberContactServiceErrorText()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    val currentContactService = viewModel.contactService()
    val currentContactStore = viewModel.contactStore()
    val currentRadioId = viewModel.currentRadioId
    val listInvalidations = viewModel.listInvalidations

    LaunchedEffect(viewModel) {
        viewModel.collectLiveInputs()
    }
    LaunchedEffect(viewModel, contactId, currentRadioId, currentContactService, currentContactStore) {
        viewModel.syncRadio(currentRadioId)
        viewModel.reload(currentContactStore)
    }
    LaunchedEffect(
        viewModel,
        contactId,
        currentRadioId,
        currentContactService,
        currentContactStore,
        listInvalidations,
    ) {
        listInvalidations?.collect { viewModel.reload() }
    }

    val errors = ContactDetailErrors(
        servicesUnavailable = stringResource(R.string.contacts_detail_error_services_unavailable),
        errorOccurred = stringResource(R.string.contacts_common_error_occurred),
        shareUnavailable = stringResource(R.string.contacts_detail_share_contact_unavailable),
        avatarInvalidImage = stringResource(R.string.contacts_detail_avatar_invalid_image),
        contactErrorText = contactErrorText,
    )
    val pingSuccessAnnouncement = stringResource(R.string.contacts_detail_ping_success_announcement)
    val pingFailureAnnouncement = stringResource(R.string.contacts_detail_ping_failure_announcement)
    val pingAnnouncer = rememberAccessibilityAnnouncer()

    LaunchedEffect(uiState.pingResult) {
        val result = uiState.pingResult ?: return@LaunchedEffect
        pingAnnouncer.announce(
            pingAnnouncement(
                result = result,
                successTemplate = pingSuccessAnnouncement,
                failureMessage = pingFailureAnnouncement,
            ),
        )
    }

    var pendingCrop by remember(contactId, currentRadioId) {
        mutableStateOf<Pair<ByteArray, ImageBitmap>?>(null)
    }
    val loaded = uiState.contact
    val pathViewModel = viewModel.pathViewModel
    val pathState = pathViewModel?.state?.collectAsStateWithLifecycle()?.value
    ContactDetailPathEffects(
        pathViewModel = pathViewModel,
        discoveryResult = pathState?.discoveryResult,
        radioId = loaded?.radioID,
        reload = { viewModel.reload() },
    )

    ContactDetailConfirmDialogs(
        loaded = loaded,
        showBlockConfirm = uiState.showBlockConfirm,
        showDeleteConfirm = uiState.showDeleteConfirm,
        showClearConfirm = uiState.showClearConfirm,
        onDismissBlock = { viewModel.setShowBlockConfirm(false) },
        onBlock = { contact -> viewModel.blockContact(contact, errors) },
        onDismissDelete = { viewModel.setShowDeleteConfirm(false) },
        onDelete = { contact -> viewModel.deleteContact(contact, errors, onDeleted) },
        onDismissClear = { viewModel.setShowClearConfirm(false) },
        onClear = { contact -> viewModel.clearMessages(contact, errors, onMessagesCleared) },
        errorMessage = uiState.errorMessage,
        onDismissError = { viewModel.setErrorMessage(null) },
    )
    ContactDetailSessionDialogs(
        loaded = loaded,
        showFullMap = uiState.showFullMap,
        isOffline = uiState.isOffline,
        onDismissMap = { viewModel.setShowFullMap(false) },
        cropRequest = pendingCrop,
        onCancelCrop = { pendingCrop = null },
        onCrop = { croppedContactId, source, geometry ->
            pendingCrop = null
            viewModel.saveAvatarCrop(croppedContactId, source, geometry, errors)
        },
        pathViewModel = pathViewModel,
        pathError = pathState?.errorMessage,
        showDiscoveryResult = pathState?.showDiscoveryResult == true,
        discoveryResult = pathState?.discoveryResult,
    )

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val hideBack = LocalShellContentRole.current == ShellContentRole.WideDetail && !showFromDirectChat

    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        contentWindowInsets = WindowInsets.safeDrawing.exclude(WindowInsets.ime),
        topBar = {
            AppNestedTopBar(
                title = loaded?.displayName ?: stringResource(R.string.contacts_detail_info),
                onBack = if (hideBack) null else onBack,
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .consumeWindowInsets(innerPadding)
                .imePadding(),
        ) {
            when {
                loaded != null -> ContactDetailBody(
                    contact = loaded,
                    uiState = uiState,
                    pathState = pathState,
                    showFromDirectChat = showFromDirectChat,
                    errors = errors,
                    viewModel = viewModel,
                    navigation = ContactDetailNavigation(
                        onSendMessage = { onSendMessage(loaded) },
                        onEditPath = { onEditPath(loaded) },
                        onShare = { onShare(loaded) },
                        onShowTelemetry = callbackWith(loaded, onShowTelemetry),
                        onShowSavedHistory = callbackWith(loaded, onShowSavedHistory),
                        onRemoteCli = callbackWith(loaded, onRemoteCli),
                        onJoinRoom = callbackWith(loaded, onJoinRoom),
                        onManagement = callbackWith(loaded, onManagement),
                        onOpenInMaps = {
                            uiBridge.openExternalUrl(
                                mapsGeoUri(loaded.latitude, loaded.longitude, loaded.displayName),
                            )
                        },
                        onExpandMap = {
                            if (overlayNavigator != null) {
                                overlayNavigator.push(ShellOverlayRoute.ContactMap(loaded.id.value))
                            } else {
                                viewModel.setShowFullMap(true)
                            }
                        },
                    ),
                    onPendingCrop = { pendingCrop = it },
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(innerPadding),
                )
                uiState.loadFailed -> PlaceholderPane(
                    title = stringResource(R.string.contacts_common_error),
                    subtitle = stringResource(R.string.contacts_detail_error_services_unavailable),
                    icon = AppIcons.Warning,
                    modifier = Modifier.padding(innerPadding),
                )
                else -> Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
        }
    }
}

@Suppress("LongParameterList")
@Composable
internal fun ContactDetailBody(
    contact: ContactDto,
    uiState: ContactDetailUiState,
    pathState: PathEditState?,
    showFromDirectChat: Boolean,
    errors: ContactDetailErrors,
    viewModel: ContactDetailScreenViewModel,
    navigation: ContactDetailNavigation,
    onPendingCrop: (Pair<ByteArray, ImageBitmap>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var nicknameDraft by remember(contact.id, contact.nickname) {
        mutableStateOf(contact.nickname.orEmpty())
    }
    var isEditingNickname by remember(contact.id) { mutableStateOf(false) }
    val radioHint = if (!uiState.isRadioReady) {
        stringResource(R.string.localizable_accessibility_requires_radio_connection)
    } else {
        null
    }
    val type = contact.contactType
    val typeLabel = type.kindLabel()
    val actionFlags = remember(type, contact.isBlocked, contact.isVirtualLocalCli, showFromDirectChat) {
        ContactDetailLogic.actionFlags(type, contact.isBlocked, showFromDirectChat).let { flags ->
            if (contact.isVirtualLocalCli) flags.copy(block = false) else flags
        }
    }
    val enablement = ContactDetailLogic.actionEnablement(
        isRadioReady = uiState.isRadioReady,
        busy = ContactDetailLogic.ActionBusyState(
            isPinging = uiState.isPinging,
            pathBusy = pathCommandBusy(uiState.pathBusy, pathState?.isSettingPath == true),
            isDiscoveringPath = pathState?.isDiscovering == true,
            isFloodRouted = contact.isFloodRouted,
            shareAdvertBusy = uiState.shareAdvertBusy,
            shareAdvertSuccess = uiState.shareAdvertSuccess,
        ),
    )
    val nowSeconds by rememberMinuteTickSeconds()

    Column(
        modifier = modifier.padding(bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(SECTION_GAP),
    ) {
        ProfileHeader(
            contact = contact,
            typeLabel = typeLabel,
            isSavingAvatar = uiState.isSavingAvatar,
            onAvatarPicked = { picked ->
                scope.launchAvatarPick(
                    isSaving = uiState.isSavingAvatar,
                    picked = picked,
                    onPending = onPendingCrop,
                    onInvalid = { viewModel.setErrorMessage(errors.avatarInvalidImage) },
                )
            },
            onAvatarRemoved = { viewModel.removeAvatar(contact.id, errors) },
        )
        if (actionFlags.sendMessage) {
            Button(
                onClick = navigation.onSendMessage,
                enabled = enablement.sendMessage,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SECTION_HORIZONTAL)
                    .radioConnectionHint(uiState.isRadioReady, radioHint.orEmpty()),
            ) {
                Icon(
                    painter = painterResource(AppIcons.Chat),
                    contentDescription = null,
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .size(18.dp),
                )
                Text(stringResource(R.string.contacts_detail_send_message))
            }
        }
        ContactDetailUtilitySection(
            contact = contact,
            actionFlags = actionFlags,
            enablement = enablement,
            radioHint = radioHint,
            onJoinRoom = navigation.onJoinRoom,
            onShowTelemetry = navigation.onShowTelemetry,
            onShowSavedHistory = navigation.onShowSavedHistory,
            onRemoteCli = navigation.onRemoteCli.takeIf { contact.showsRemoteCli(viewModel.localRadioSupportsCli) },
            onManagement = navigation.onManagement,
            onToggleFavorite = { viewModel.toggleFavorite(contact, errors) },
            isVContact = uiState.isVContact,
            onToggleWatchlist = if (contact.supportsWatchlist() && (!uiState.isVContact || contact.isMyNode)) {
                { viewModel.toggleWatchlist(contact, errors) }
            } else {
                null
            },
            onShare = navigation.onShare,
            shareAdvertBusy = uiState.shareAdvertBusy,
            shareAdvertSuccess = uiState.shareAdvertSuccess,
            shareAdvertError = uiState.shareAdvertStatus,
            onShareViaAdvert = { viewModel.shareViaAdvert(contact, errors) },
            onPing = if (type != ContactType.SENSOR) {
                { viewModel.pingContact(contact) }
            } else {
                null
            },
            isPinging = uiState.isPinging,
            pingResult = uiState.pingResult,
        )
        ContactDetailInfoSection(
            contact = contact,
            isEditingNickname = isEditingNickname,
            nicknameDraft = nicknameDraft,
            onNicknameDraft = { nicknameDraft = it },
            onStartEdit = {
                nicknameDraft = contact.nickname.orEmpty()
                isEditingNickname = true
            },
            onCancelEdit = {
                nicknameDraft = contact.nickname.orEmpty()
                isEditingNickname = false
            },
            onSaveNickname = {
                if (!uiState.isSavingNickname) {
                    viewModel.saveNickname(contact, nicknameDraft, errors) { isEditingNickname = false }
                }
            },
            isSavingNickname = uiState.isSavingNickname,
            nowSeconds = nowSeconds,
        )
        ContactDetailLocationSection(
            contact = contact,
            isOffline = uiState.isOffline,
            onExpandMap = navigation.onExpandMap,
            onOpenInMaps = navigation.onOpenInMaps,
        )
        ContactDetailPathSection(
            contact = contact,
            inboundHopCount = uiState.inboundHopCount,
            resolveHopName = { hash -> resolvedHopName(pathState, hash) },
            isDiscoveringPath = pathState?.isDiscovering == true,
            discoverySecondsRemaining = pathState?.discoverySecondsRemaining,
            onCancelDiscovery = cancelDiscoveryAction(viewModel.pathViewModel),
            enablement = enablement,
            onDiscoverPath = { viewModel.discoverPath(contact, errors) },
            onResetPath = { viewModel.resetPath(contact, errors) },
            onEditPath = navigation.onEditPath,
            radioHint = radioHint,
            pathStatus = uiState.pathStatus,
        )
        ContactDetailTechnicalSection(contact = contact, typeLabel = typeLabel)
        ContactDetailDangerSection(
            actionFlags = actionFlags,
            isBlocked = contact.isBlocked,
            allowDelete = uiState.allowDelete,
            typeLabel = typeLabel,
            enablement = enablement,
            radioHint = radioHint,
            isClearingMessages = uiState.isClearingMessages,
            onRequestBlock = {
                blockedContactToggle(
                    isBlocked = contact.isBlocked,
                    unblock = { viewModel.unblockContact(contact, errors) },
                    confirm = { viewModel.setShowBlockConfirm(true) },
                )
            },
            onClearMessages = { viewModel.setShowClearConfirm(true) },
            onDelete = { viewModel.setShowDeleteConfirm(true) },
        )
    }
}

private val DETAIL_AVATAR_SIZE = 96.dp
private val CONTACT_STATUS_TAG_ICON = 18.dp
private val AVATAR_EDIT_BADGE_SIZE = 28.dp
private val AVATAR_EDIT_BADGE_PADDING = 5.dp
private const val SAVING_SCRIM_ALPHA = 0.4f

@Composable
private fun EditableContactAvatar(
    contact: ContactDto,
    isSaving: Boolean,
    onAvatarPicked: (ByteArray) -> Unit,
    onAvatarRemoved: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val picker = LocalAvatarImagePicker.current
    picker.DeliverPendingPick(contactId = contact.id.value, onPicked = onAvatarPicked)
    val hasAvatar = !contact.avatarCacheKey.isNullOrEmpty() || contact.avatarImageData?.isNotEmpty() == true
    val canEdit = picker.isSupported || picker.isFilePickerSupported || hasAvatar
    val savingAnnouncement = stringResource(R.string.contacts_detail_avatar_saving_announcement)
    val chooseSource = stringResource(R.string.contacts_detail_avatar_choose_source)
    val spoken = editableContactAvatarContentDescription(
        displayName = contact.displayName,
        actionLabel = if (isSaving) savingAnnouncement else chooseSource,
    )
    Box(contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .size(DETAIL_AVATAR_SIZE)
                .then(if (canEdit && !isSaving) Modifier.clickable { menuOpen = true } else Modifier)
                .then(
                    if (canEdit || isSaving) {
                        Modifier.semantics(mergeDescendants = true) { contentDescription = spoken }
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            ContactAvatar(contact, DETAIL_AVATAR_SIZE)
            if (isSaving) {
                Box(
                    modifier = Modifier
                        .size(DETAIL_AVATAR_SIZE)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = SAVING_SCRIM_ALPHA)),
                    contentAlignment = Alignment.Center,
                ) {
                    ContactAvatarSavingIndicator()
                }
            } else if (canEdit) {
                Icon(
                    painter = painterResource(AppIcons.Edit),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(AVATAR_EDIT_BADGE_SIZE)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                        .padding(AVATAR_EDIT_BADGE_PADDING),
                )
            }
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            if (picker.isSupported) {
                McMenuItem(
                    text = stringResource(R.string.contacts_detail_avatar_choose_photo),
                    leadingIcon = AppIcons.AccountCircle,
                    onClick = {
                        menuOpen = false
                        picker.launch(contact.id.value, onAvatarPicked)
                    },
                )
            }
            if (picker.isFilePickerSupported) {
                McMenuItem(
                    text = stringResource(R.string.contacts_detail_avatar_choose_file),
                    leadingIcon = AppIcons.Archive,
                    onClick = {
                        menuOpen = false
                        picker.launchFromFiles(contact.id.value, onAvatarPicked)
                    },
                )
            }
            if (hasAvatar) {
                McMenuItem(
                    text = stringResource(R.string.contacts_detail_avatar_remove_photo),
                    leadingIcon = AppIcons.Delete,
                    role = McMenuRole.Destructive,
                    onClick = {
                        menuOpen = false
                        onAvatarRemoved()
                    },
                )
            }
        }
    }
}

@Composable
internal fun ProfileHeader(
    contact: ContactDto,
    typeLabel: String,
    isSavingAvatar: Boolean,
    onAvatarPicked: (ByteArray) -> Unit,
    onAvatarRemoved: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SECTION_HORIZONTAL, vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        shape = MaterialTheme.shapes.extraLarge,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 24.dp, horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (contact.contactType) {
                ContactType.CHAT -> EditableContactAvatar(
                    contact = contact,
                    isSaving = isSavingAvatar,
                    onAvatarPicked = onAvatarPicked,
                    onAvatarRemoved = onAvatarRemoved,
                )
                ContactType.REPEATER -> NodeAvatar(AvatarCategory.REPEATER, DETAIL_AVATAR_SIZE)
                ContactType.ROOM -> NodeAvatar(AvatarCategory.ROOM, DETAIL_AVATAR_SIZE)
                ContactType.SENSOR -> SensorAvatar(DETAIL_AVATAR_SIZE)
            }
            Text(
                text = contact.displayName,
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ContactStatusBadge(label = typeLabel)
                if (contact.isBlocked) {
                    ContactStatusBadge(
                        label = stringResource(R.string.contacts_detail_blocked),
                        icon = AppIcons.FrontHand,
                        contentColor = MaterialTheme.colorScheme.error,
                    )
                }
                if (contact.hasLocation) {
                    ContactStatusBadge(
                        label = stringResource(R.string.contacts_detail_has_location),
                        icon = AppIcons.LocationOn,
                        contentColor = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ContactAvatarSavingIndicator() {
    CircularProgressIndicator(
        modifier = Modifier
            .size(ButtonDefaults.IconSize)
            .alpha(DISABLED_ALPHA),
        color = IMAGE_OVERLAY_CONTENT_COLOR,
        strokeWidth = 2.dp,
    )
}

@Composable
private fun ContactStatusBadge(
    label: String,
    @DrawableRes icon: Int? = null,
    contentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (icon != null) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(CONTACT_STATUS_TAG_ICON),
            )
        }
        Text(text = label, style = MaterialTheme.typography.labelMedium, color = contentColor)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ContactDetailConfirmDialogs(
    loaded: ContactDto?,
    showBlockConfirm: Boolean,
    showDeleteConfirm: Boolean,
    showClearConfirm: Boolean,
    onDismissBlock: () -> Unit,
    onBlock: (ContactDto) -> Unit,
    onDismissDelete: () -> Unit,
    onDelete: (ContactDto) -> Unit,
    onDismissClear: () -> Unit,
    onClear: (ContactDto) -> Unit,
    errorMessage: String?,
    onDismissError: () -> Unit,
) {
    if (loaded != null && showBlockConfirm) {
        ConfirmAlertDialog(
            title = stringResource(R.string.contacts_detail_alert_block_title),
            message = stringResource(R.string.contacts_detail_alert_block_message, loaded.displayName),
            confirmLabel = stringResource(R.string.contacts_action_block),
            dismissLabel = stringResource(R.string.contacts_common_cancel),
            onConfirm = {
                onDismissBlock()
                onBlock(loaded)
            },
            onDismiss = onDismissBlock,
        )
    }
    if (loaded != null && showDeleteConfirm) {
        val typeLabel = loaded.contactType.kindLabel()
        ConfirmAlertDialog(
            title = stringResource(R.string.contacts_detail_alert_delete_title, typeLabel),
            message = stringResource(R.string.contacts_detail_alert_delete_message, loaded.displayName),
            confirmLabel = stringResource(R.string.contacts_common_delete),
            dismissLabel = stringResource(R.string.contacts_common_cancel),
            onConfirm = {
                onDismissDelete()
                onDelete(loaded)
            },
            onDismiss = onDismissDelete,
        )
    }
    if (loaded != null && showClearConfirm) {
        ConfirmAlertDialog(
            title = stringResource(R.string.contacts_detail_alert_clear_messages_title),
            message = stringResource(
                R.string.contacts_detail_alert_clear_messages_message,
                loaded.displayName,
            ),
            confirmLabel = stringResource(R.string.contacts_detail_clear_messages),
            dismissLabel = stringResource(R.string.contacts_common_cancel),
            onConfirm = {
                onDismissClear()
                onClear(loaded)
            },
            onDismiss = onDismissClear,
        )
    }
    errorMessage?.let { message ->
        AcknowledgedAlertDialog(
            title = stringResource(R.string.contacts_common_error),
            message = message,
            confirmLabel = stringResource(R.string.contacts_common_ok),
            onDismiss = onDismissError,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ContactDetailSessionDialogs(
    loaded: ContactDto?,
    showFullMap: Boolean,
    isOffline: Boolean,
    onDismissMap: () -> Unit,
    cropRequest: Pair<ByteArray, ImageBitmap>?,
    onCancelCrop: () -> Unit,
    onCrop: (contactId: Uuid, source: ByteArray, geometry: AvatarCropGeometry) -> Unit,
    pathViewModel: PathManagementViewModel?,
    pathError: PathEditError?,
    showDiscoveryResult: Boolean,
    discoveryResult: PathDiscoveryResult?,
) {
    if (loaded != null && showFullMap) {
        ContactFullMapDialog(contact = loaded, isOffline = isOffline, onDismiss = onDismissMap)
    }
    if (loaded != null && cropRequest != null) {
        val contact = loaded
        val request = cropRequest
        AvatarCropDialog(
            image = request.second,
            onCancel = onCancelCrop,
            onComplete = { geometry -> onCrop(contact.id, request.first, geometry) },
        )
    }
    if (pathViewModel != null && pathError != null) {
        AcknowledgedAlertDialog(
            title = stringResource(R.string.contacts_detail_alert_path_error),
            message = pathError.text(),
            confirmLabel = stringResource(R.string.contacts_common_ok),
            onDismiss = { pathViewModel.clearError() },
        )
    }
    if (pathViewModel != null && showDiscoveryResult) {
        AlertDialog(
            onDismissRequest = { pathViewModel.dismissDiscoveryResult() },
            title = { Text(stringResource(R.string.contacts_detail_alert_path_discovery)) },
            text = { if (discoveryResult != null) Text(discoveryResult.text()) },
            confirmButton = {
                TextButton(onClick = { pathViewModel.dismissDiscoveryResult() }) {
                    Text(stringResource(R.string.contacts_common_ok))
                }
            },
        )
    }
}

@Composable
internal fun ContactDetailPathEffects(
    pathViewModel: PathManagementViewModel?,
    discoveryResult: PathDiscoveryResult?,
    radioId: Uuid?,
    reload: suspend () -> Unit,
) {
    if (pathViewModel != null) {
        LaunchedEffect(discoveryResult) {
            if (discoveryResult != null) reload()
        }
        DisposableEffect(pathViewModel) {
            onDispose { pathViewModel.cancelDiscovery() }
        }
    }
    LaunchedEffect(pathViewModel, radioId) {
        val id = radioId ?: return@LaunchedEffect
        pathViewModel?.loadContacts(id)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ContactFullMapDialog(contact: ContactDto, isOffline: Boolean, onDismiss: () -> Unit) {
    ShellCoverDialog(onDismiss = onDismiss, title = contact.displayName) { innerPadding ->
        ContactFullMapContent(
            contact = contact,
            isOffline = isOffline,
            modifier = Modifier.padding(innerPadding),
        )
    }
}

@Composable
fun ContactFullMapOverlayHost(contact: ContactDto, isOffline: Boolean, onDismiss: () -> Unit) {
    ShellCoverScaffold(onDismiss = onDismiss, title = contact.displayName) { innerPadding ->
        ContactFullMapContent(
            contact = contact,
            isOffline = isOffline,
            modifier = Modifier.padding(innerPadding),
        )
    }
}

@Composable
private fun ContactFullMapContent(contact: ContactDto, isOffline: Boolean, modifier: Modifier = Modifier) {
    val point = remember(contact.id, contact.latitude, contact.longitude) {
        ContactDetailLogic.miniMapPoint(contact)
    } ?: return
    val camera = remember(contact.latitude, contact.longitude) {
        ContactDetailLogic.miniMapCamera(contact.latitude, contact.longitude)
    }
    val mapAppearance = LocalMapColorSchemePreference.current
    MapLibreHost(
        points = listOf(point),
        modifier = modifier.fillMaxSize(),
        colorSchemePreference = mapAppearance,
        initialCamera = camera,
        isOffline = isOffline,
        showsUserLocation = true,
        showsScale = true,
    )
}
