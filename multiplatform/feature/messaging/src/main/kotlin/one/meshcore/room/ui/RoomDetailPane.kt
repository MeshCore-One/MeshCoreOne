package one.meshcore.room.ui

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import one.meshcore.avatar.AvatarCategory
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.backup.RoomPostAuthor
import one.meshcore.channel.ui.NotificationLevelRow
import one.meshcore.channel.ui.notificationLevelPickerHintRes
import one.meshcore.chat.ChatScrollRequest
import one.meshcore.chat.ChatShareLogic
import one.meshcore.chat.SendDMViewModel
import one.meshcore.chat.launchAfterMessageActionsDismiss
import one.meshcore.chat.text.LinkTarget
import one.meshcore.chat.text.MentionUtilities
import one.meshcore.chat.translation.TranslationTargetPreference
import one.meshcore.chat.translation.platformPreferredLanguage
import one.meshcore.chat.translation.presentMessageTranslation
import one.meshcore.chat.ui.DEFAULT_TRANSLATION_PREFS
import one.meshcore.chat.ui.PendingChatScroll
import one.meshcore.chat.ui.QuickReplyOverlayEnvironmentInputs
import one.meshcore.chat.ui.QuickReplyOverlayStrip
import one.meshcore.chat.ui.SendDMSheet
import one.meshcore.chat.ui.TranslationOfferConfig
import one.meshcore.chat.ui.forConversation
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.contact.UserLocation
import one.meshcore.contact.ui.NodeAvatar
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.mecp.MECPCatalog
import one.meshcore.mecp.currentMecpLanguage
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.model.BroadcastDeliveryStatus
import one.meshcore.model.NotificationLevel
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomMessageStatus
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.quickreplies.QuickRepliesStore
import one.meshcore.quickreplies.QuickReplyRouting
import one.meshcore.quickreplies.ui.QuickRepliesSettingsSheet
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.remotenode.isAdmin
import one.meshcore.remotenode.publicKeyHex
import one.meshcore.remotenode.ui.MESH_ERROR_RESOURCES
import one.meshcore.remotenode.ui.NodeAuthViewModel
import one.meshcore.remotenode.ui.NodeAuthenticationSheet
import one.meshcore.remotenode.ui.messageFormatArgs
import one.meshcore.remotenode.ui.messageResource
import one.meshcore.remotenode.ui.rememberNodeAuthErrorText
import one.meshcore.room.RoomMessageAction
import one.meshcore.room.RoomServerError
import one.meshcore.room.RoomServerService
import one.meshcore.room.authorDisplayName
import one.meshcore.runExceptionFallback
import one.meshcore.settings.ui.SettingsToggleRow
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.ButtonProgressIndicator
import one.meshcore.ui.FormErrorRow
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.LocalShellContentRole
import one.meshcore.ui.LocalShellOverlayNavigator
import one.meshcore.ui.PlaceholderPane
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubTopPadding
import one.meshcore.ui.ShellContentRole
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.THREAD_HEADER_AVATAR_DP
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.namedRelativeLabel
import one.meshcore.ui.plainTextClipEntry
import one.meshcore.ui.preferenceHubFormScroll
import one.meshcore.ui.rememberMappedErrorText
import one.meshcore.ui.rememberMinuteTickSeconds
import one.meshcore.ui.resolveMappedErrorText
import java.time.Instant

private val ROOM_REFRESH_INDICATOR_SIZE = 24.dp
private val EMPTY_SCROLL_REQUESTS = MutableStateFlow<ChatScrollRequest?>(null)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoomDetailPane(
    sessionId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    displayTitle: String? = null,
    pendingScroll: PendingChatScroll? = null,
    onOpenContactChat: (String) -> Unit = {},
    onLinkTap: (LinkTarget) -> Unit = {},
    onOpenStatus: (String) -> Unit = {},
    onOpenSettings: (String) -> Unit = {},
) {
    val viewModel = assistedMetroViewModel<RoomDetailScreenViewModel, RoomDetailScreenViewModel.Factory>(
        key = "room-detail:$sessionId",
    ) { extras ->
        create(sessionId, extras.createSavedStateHandle())
    }
    val platformUiBridge = LocalActivityUiHost.current
    val localNodeName by viewModel.localNodeName.collectAsStateWithLifecycle()
    val radioConnection by viewModel.connectionState.collectAsStateWithLifecycle()
    val radioReady = radioConnection.isReady
    val battery by viewModel.battery.collectAsStateWithLifecycle()
    val batteryOcvArray by viewModel.batteryOcvArray.collectAsStateWithLifecycle()
    val defaultFloodScopeName by viewModel.defaultFloodScopeName.collectAsStateWithLifecycle()
    val effectiveRegionName = defaultFloodScopeName?.trim()?.takeIf { it.isNotEmpty() }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val overlayNavigator = LocalShellOverlayNavigator.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val currentRoomServerService = viewModel.roomServerService()
    val currentContactService = viewModel.contactService()
    val currentConversationListStore = viewModel.conversationListStore()
    val currentRadioId = viewModel.radioId()

    LaunchedEffect(sessionId, currentRadioId) {
        viewModel.resetSessionForRadio()
    }
    LaunchedEffect(
        viewModel,
        sessionId,
        currentRoomServerService,
        currentConversationListStore,
        currentRadioId,
    ) {
        viewModel.loadSession(currentRoomServerService, currentConversationListStore, currentRadioId)
    }

    val live = uiState.session
    if (live == null) {
        RoomDetailLoadingScaffold(loadFailed = uiState.loadFailed, onBack = onBack, modifier = modifier)
        return
    }

    val roomConversationViewModel = assistedMetroViewModel<
        RoomConversationViewModel,
        RoomConversationViewModel.Factory,
        >(key = "room-conversation:${live.id.value}:${live.radioID.value}:${live.publicKey.contentHashCode()}") {
        create(live, trackActiveNotifications = true)
    }
    LaunchedEffect(roomConversationViewModel, live) { roomConversationViewModel.adoptSessionSnapshot(live) }
    LaunchedEffect(roomConversationViewModel, viewModel.connectionState) {
        roomConversationViewModel.bindServicesChanged(viewModel.connectionState)
    }
    LaunchedEffect(
        viewModel,
        sessionId,
        currentRoomServerService,
        currentConversationListStore,
        currentRadioId,
    ) {
        viewModel.conversationListInvalidations.collect {
            viewModel.refreshSessionIfMatches(currentRoomServerService, currentConversationListStore, currentRadioId)
        }
    }
    LaunchedEffect(uiState.showAuth, overlayNavigator, live.id.value) {
        if (uiState.showAuth && overlayNavigator != null) {
            viewModel.setShowAuth(false)
            overlayNavigator.push(ShellOverlayRoute.RoomAuth(live.id.value))
        }
    }
    val conversationState by roomConversationViewModel.state.collectAsStateWithLifecycle()
    val scopedPending = remember(pendingScroll, live.id.value) {
        pendingScroll?.forConversation("room:${live.id.value}")
    }
    val pendingRequest by (scopedPending?.requests ?: EMPTY_SCROLL_REQUESTS).collectAsStateWithLifecycle()
    LaunchedEffect(roomConversationViewModel, pendingRequest?.requestID, conversationState.hasLoadedOnce) {
        val request = pendingRequest
        val scoped = scopedPending
        if (request != null && scoped != null && conversationState.hasLoadedOnce) {
            roomConversationViewModel.deliverPendingScrollRequest(request, scoped::consume)
        }
    }
    val translationPrefsFlow = remember(viewModel.translationTargetPreferences) {
        viewModel.translationTargetPreferences?.state ?: DEFAULT_TRANSLATION_PREFS
    }
    val translationPrefs by translationPrefsFlow.collectAsStateWithLifecycle()
    val mecpLanguage = currentMecpLanguage()
    val preferredTranslationLanguage = remember(translationPrefs.languageRawValue) {
        TranslationTargetPreference(translationPrefs.languageRawValue)
            .resolvedLanguageCode(platformPreferredLanguage())
    }
    val translationOffer = remember(
        translationPrefs.translationOffersEnabled,
        preferredTranslationLanguage,
        viewModel.languageCache,
    ) {
        TranslationOfferConfig(
            enabled = translationPrefs.translationOffersEnabled,
            preferredLanguageCode = preferredTranslationLanguage,
            languageCache = viewModel.languageCache,
        )
    }

    LaunchedEffect(roomConversationViewModel, viewModel.appForeground) {
        viewModel.appForeground.collect { roomConversationViewModel.onEnterForeground() }
    }

    Scaffold(
        modifier = modifier,
        contentWindowInsets = WindowInsets(0),
        topBar = {
            AppNestedTopBar(
                title = displayTitle?.takeIf { it.isNotBlank() }
                    ?: conversationState.sessionName.ifEmpty { live.name },
                subtitle = roomDetailSubtitle(
                    connected = conversationState.isConnected,
                    permissionLabel = conversationState.permissionLevel.label(),
                    disconnectedLabel = stringResource(R.string.remotenodes_remote_nodes_room_disconnected),
                ),
                titleIcon = { NodeAvatar(AvatarCategory.ROOM, THREAD_HEADER_AVATAR_DP.dp) },
                onTitleTap = {
                    if (overlayNavigator != null) {
                        overlayNavigator.push(ShellOverlayRoute.RoomInfo(live.id.value))
                    } else {
                        viewModel.setShowInfo(true)
                    }
                },
                onBack = if (LocalShellContentRole.current == ShellContentRole.WideDetail) null else onBack,
                actions = {
                    AppIconButton(
                        icon = AppIcons.Search,
                        contentDescription = stringResource(R.string.chats_search_action),
                        onClick = roomConversationViewModel::activateSearch,
                    )
                    RoomRefreshButton(
                        isRefreshing = conversationState.isRefreshing,
                        radioReady = radioReady,
                        isConnected = conversationState.isConnected,
                        onClick = roomConversationViewModel::refreshMessages,
                    )
                },
            )
        },
    ) { padding ->
        RoomConversationScreen(
            viewModel = roomConversationViewModel,
            onConnect = {
                if (overlayNavigator != null) {
                    overlayNavigator.push(ShellOverlayRoute.RoomAuth(live.id.value))
                } else {
                    scope.launch { viewModel.openAuth(roomConversationViewModel.currentSession) }
                }
            },
            onMessageLongPress = viewModel::selectMessage,
            onLinkTap = { target ->
                applyRoomLinkTap(messageSelected = uiState.selectedMessage != null, target = target, open = onLinkTap)
            },
            localNodeName = localNodeName,
            radioReady = radioReady,
            translationPhase = { null },
            translationOffer = translationOffer,
            onTranslate = { item ->
                val prose = MeshSeqCodec.proseExcludingSequences(item.text)
                val presented = MECPCatalog.presentedReading(prose, mecpLanguage)
                presentMessageTranslation(
                    preferences = translationPrefs,
                    text = presented.display,
                    presentSystemTranslation = platformUiBridge::presentSystemTranslation,
                )
            },
            quickRepliesStore = viewModel.quickRepliesStore,
            effectiveRegionName = effectiveRegionName,
            battery = battery,
            batteryOcvArray = batteryOcvArray,
            nodeCoordinate = viewModel::nodeCoordinate,
            locationService = viewModel.locationService,
            modifier = Modifier.padding(padding),
        )
    }

    RoomDetailInfoOverlays(
        showInfo = uiState.showInfo,
        onDismissInfo = { viewModel.setShowInfo(false) },
        onOpenStatus = onOpenStatus,
        onOpenSettings = onOpenSettings,
        currentSession = { roomConversationViewModel.currentSession },
        conversationListStore = viewModel::conversationListStore,
        onConversationsChanged = { viewModel.onConversationsChanged() },
        updateBadge = { viewModel.updateBadge() },
        connectionState = viewModel.connectionState,
        roomAdminService = viewModel::roomAdminService,
        contactService = viewModel::contactService,
        radioId = viewModel::radioId,
        scope = scope,
    )

    uiState.selectedMessage?.let { message ->
        RoomMessageActionOverlay(
            message = message,
            session = roomConversationViewModel.currentSession,
            viewModel = roomConversationViewModel,
            onSendDm = { targetMessage ->
                viewModel.selectMessage(null)
                scope.launchAfterMessageActionsDismiss {
                    val directContactId = resolveRoomSendDmContactOrOpenSheet(
                        targetMessage = targetMessage,
                        radioId = currentRadioId,
                        contactStore = viewModel.contactStore(),
                        onShowSheet = viewModel::setSendDmRequest,
                    )
                    if (directContactId != null) {
                        onOpenContactChat(directContactId)
                    }
                }
            },
            replyWithQuote = viewModel::replyWithQuote,
            displayedText = message.text,
            copyText = { text -> scope.launch { clipboard.setClipEntry(plainTextClipEntry(text)) } },
            onTranslate = {
                val prose = MeshSeqCodec.proseExcludingSequences(message.text)
                val presented = MECPCatalog.presentedReading(prose, mecpLanguage)
                presentMessageTranslation(
                    preferences = translationPrefs,
                    text = presented.display,
                    presentSystemTranslation = platformUiBridge::presentSystemTranslation,
                )
            },
            translateLabel = roomTranslateActionText(),
            onDismiss = { viewModel.selectMessage(null) },
            quickRepliesStore = viewModel.quickRepliesStore,
            isRadioConnected = radioReady,
            battery = battery,
            batteryOcvArray = batteryOcvArray,
            effectiveRegionName = effectiveRegionName,
            nodeCoordinate = viewModel::nodeCoordinate,
            locationService = viewModel.locationService,
        )
    }

    LaunchedEffect(uiState.sendDmRequest, currentRadioId) {
        if (uiState.sendDmRequest != null && currentRadioId == null) viewModel.setSendDmRequest(null)
    }
    uiState.sendDmRequest?.let { request ->
        val radio = currentRadioId
        if (radio != null) {
            val sendDmVm = remember(request) {
                SendDMViewModel(
                    SendDMViewModel.Dependencies(
                        contactService = { viewModel.contactService() },
                        contactStore = { viewModel.contactStore() },
                    ),
                )
            }
            SendDMSheet(
                viewModel = sendDmVm,
                serviceOwner = currentContactService,
                senderName = request.senderName,
                radioID = radio,
                unverifiedNickname = null,
                publicKeyPrefix = request.publicKeyPrefix,
                onSelect = { contact ->
                    viewModel.setSendDmRequest(null)
                    onOpenContactChat(contact.id.value)
                },
                onDismiss = { viewModel.setSendDmRequest(null) },
            )
        }
    }

    if (uiState.showAuth && overlayNavigator == null) {
        RoomAuthOverlay(
            contact = uiState.authContact,
            roomServerService = viewModel::roomServerService,
            contactService = viewModel::contactService,
            radioId = viewModel::radioId,
            isRadioConnected = { radioConnection.isConnected },
            nodePasswordStore = viewModel::nodePasswordStore,
            discoveredNodeStore = viewModel::discoveredNodeStore,
            userLocation = viewModel::userLocation,
            onAuthenticated = { authenticated ->
                viewModel.onAuthenticated(authenticated)
                roomConversationViewModel.refreshSession()
            },
            onDismiss = { viewModel.setShowAuth(false) },
        )
    }
}

private suspend fun resolveRoomSendDmContactOrOpenSheet(
    targetMessage: RoomMessageDto,
    radioId: Uuid?,
    contactStore: ContactStore?,
    onShowSheet: (RoomSendDmRequest) -> Unit,
): String? {
    val prefix = (targetMessage.author as? RoomPostAuthor.Remote)?.prefix?.takeIf { it.isNotEmpty() }
    if (prefix == null || radioId == null || contactStore == null) {
        targetMessage.authorName?.let { name ->
            onShowSheet(RoomSendDmRequest(senderName = name))
        }
        return null
    }
    val match = contactStore.fetchContactByPrefix(radioId, prefix)
    if (match is one.meshcore.contact.PrefixMatch.Unique && !match.contact.isBlocked) {
        return match.contact.id.value
    }
    onShowSheet(RoomSendDmRequest(senderName = targetMessage.authorDisplayName, publicKeyPrefix = prefix))
    return null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RoomDetailLoadingScaffold(loadFailed: Boolean, onBack: () -> Unit, modifier: Modifier = Modifier) {
    Scaffold(
        modifier = modifier,
        topBar = {
            AppNestedTopBar(
                title = stringResource(R.string.remotenodes_remote_nodes_room_info_title),
                onBack = onBack,
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
            if (loadFailed) {
                PlaceholderPane(
                    title = stringResource(R.string.chats_room_auth_not_found_title),
                    subtitle = stringResource(R.string.localizable_error_room_server_session_not_found),
                    icon = ROOM_CONVERSATION_MISSING_ICON,
                )
            } else {
                CircularProgressIndicator()
            }
        }
    }
}

internal val ROOM_CONVERSATION_MISSING_ICON get() = AppIcons.Forum

internal val ROOM_CONVERSATION_AUTH_MISSING_ICON get() = AppIcons.Warning

@Composable
private fun RoomRefreshButton(isRefreshing: Boolean, radioReady: Boolean, isConnected: Boolean, onClick: () -> Unit) {
    val refreshLabel = stringResource(R.string.remotenodes_remote_nodes_status_refresh)
    AppIconButton(onClick = onClick, enabled = radioReady && isConnected && !isRefreshing) {
        if (isRefreshing) {
            ButtonProgressIndicator(
                size = ROOM_REFRESH_INDICATOR_SIZE,
                modifier = Modifier.semantics { contentDescription = refreshLabel },
            )
        } else {
            Icon(painter = painterResource(AppIcons.Refresh), contentDescription = refreshLabel)
        }
    }
}

@Composable
internal fun RoomMessageActionOverlay(
    message: RoomMessageDto,
    session: RoomMembershipDto,
    viewModel: RoomConversationViewModel,
    onSendDm: (RoomMessageDto) -> Unit,
    replyWithQuote: () -> Boolean,
    displayedText: String,
    copyText: (String) -> Unit,
    onTranslate: () -> Unit,
    translateLabel: String,
    onDismiss: () -> Unit,
    quickRepliesStore: QuickRepliesStore? = null,
    isRadioConnected: Boolean = false,
    battery: BatteryInfo? = null,
    batteryOcvArray: List<Int> = one.meshcore.battery.OCVPreset.LI_ION.ocvArray,
    effectiveRegionName: String? = null,
    nodeCoordinate: () -> LatLng? = { null },
    locationService: LocationService? = null,
) {
    var showQuickRepliesSettings by remember(message.id) { mutableStateOf(false) }
    val quickRepliesState = quickRepliesStore?.state?.collectAsStateWithLifecycle()?.value
    val showQuickReplyStrip = !message.isFromSelf &&
        quickRepliesState != null &&
        quickRepliesState.messageReplyTemplates.isNotEmpty()

    RoomMessageActionsSheet(
        message = message,
        session = session,
        replyWithQuote = replyWithQuote(),
        translateLabel = translateLabel,
        quickReplyStrip = if (showQuickReplyStrip) {
            {
                val routing = remember(message) {
                    QuickReplyRouting(
                        senderName = message.authorDisplayName.takeIf { it.isNotBlank() },
                        isFloodRouted = false,
                        pathHops = emptyList(),
                        isZeroHop = false,
                        isPathUnavailable = true,
                        snr = null,
                        messageReceivedAt = Instant.ofEpochMilli(
                            (message.createdAt * ROOM_SECONDS_TO_MILLIS).toLong(),
                        ),
                    )
                }
                val environmentInputs = remember(
                    isRadioConnected,
                    battery,
                    batteryOcvArray,
                    effectiveRegionName,
                    nodeCoordinate,
                    locationService,
                ) {
                    QuickReplyOverlayEnvironmentInputs(
                        isRadioConnected = isRadioConnected,
                        battery = battery,
                        batteryOcvArray = batteryOcvArray,
                        regionName = effectiveRegionName,
                        nodeCoordinate = nodeCoordinate,
                        locationService = locationService,
                    )
                }
                QuickReplyOverlayStrip(
                    quickRepliesState = quickRepliesState,
                    routing = routing,
                    environmentInputs = environmentInputs,
                    selectedArrivalIndex = null,
                    onSelect = { text ->
                        viewModel.setComposingText(
                            ChatShareLogic.appendSharedText(viewModel.state.value.composingText, text),
                        )
                        onDismiss()
                    },
                    onCustomize = { showQuickRepliesSettings = true },
                )
            }
        } else {
            null
        },
        onAction = { action ->
            dispatchRoomMessageAction(
                action,
                RoomMessageActionContext(
                    message = message,
                    viewModel = viewModel,
                    copyText = copyText,
                    onSendDm = onSendDm,
                    replyWithQuote = replyWithQuote(),
                    displayedText = displayedText,
                    onTranslate = onTranslate,
                ),
            )
            onDismiss()
        },
        onDismiss = onDismiss,
    )
    if (showQuickRepliesSettings && quickRepliesStore != null) {
        QuickRepliesSettingsSheet(
            store = quickRepliesStore,
            onDismiss = { showQuickRepliesSettings = false },
        )
    }
}

private const val ROOM_SECONDS_TO_MILLIS = 1_000.0

private fun dispatchRoomMessageAction(action: RoomMessageAction, context: RoomMessageActionContext) {
    val message = context.message
    val viewModel = context.viewModel
    when (action) {
        RoomMessageAction.COPY -> context.copyText(context.displayedText)
        RoomMessageAction.TRANSLATE -> context.onTranslate()
        RoomMessageAction.REPLY -> {
            val name = message.authorDisplayName
            if (name.isNotEmpty()) {
                viewModel.setComposingText(
                    roomReplyText(name, message.text, viewModel.state.value.composingText, context.replyWithQuote),
                )
                viewModel.requestComposerFocus()
            }
        }
        RoomMessageAction.SEND_AGAIN -> viewModel.sendText(message.text)
        RoomMessageAction.SEND_DM -> context.onSendDm(message)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RoomAuthOverlay(
    contact: ContactDto?,
    roomServerService: () -> RoomServerService?,
    contactService: () -> ContactService?,
    radioId: () -> Uuid?,
    isRadioConnected: () -> Boolean = { true },
    nodePasswordStore: () -> NodePasswordStore?,
    discoveredNodeStore: () -> DiscoveredNodeStore?,
    userLocation: () -> UserLocation?,
    onAuthenticated: (RoomMembershipDto) -> Unit,
    onDismiss: () -> Unit,
) {
    if (roomConversationAuthShowsNotFound(contact)) {
        ShellCoverDialog(
            onDismiss = onDismiss,
            title = stringResource(R.string.chats_room_auth_not_found_title),
        ) { innerPadding ->
            PlaceholderPane(
                title = stringResource(R.string.chats_room_auth_not_found_title),
                subtitle = stringResource(R.string.chats_room_auth_not_found_description),
                icon = ROOM_CONVERSATION_AUTH_MISSING_ICON,
                modifier = Modifier.padding(innerPadding),
            )
        }
        return
    }
    val authContact = contact ?: return
    val scope = rememberCoroutineScope()
    val nodeErrorText = rememberNodeAuthErrorText()
    val currentNodeErrorText = rememberUpdatedState(nodeErrorText)
    val authViewModel = remember(
        authContact.id,
        authContact.radioID,
        authContact.publicKey.contentHashCode(),
    ) {
        NodeAuthViewModel(
            scope = scope,
            contact = authContact,
            role = RemoteNodeRole.ROOM_SERVER,
            dependencies = roomConversationAuthDependencies(
                RoomAuthSources(
                    roomServerService = roomServerService,
                    contactService = contactService,
                    radioId = radioId,
                    isRadioConnected = isRadioConnected,
                    nodePasswordStore = nodePasswordStore,
                    errorText = { error -> currentNodeErrorText.value(error) },
                    discoveredNodeStore = discoveredNodeStore,
                    userLocation = userLocation,
                ),
            ),
        )
    }
    DisposableEffect(authViewModel) {
        onDispose(authViewModel::close)
    }
    ShellCoverDialog(onDismiss = onDismiss) { _ ->
        NodeAuthenticationSheet(
            viewModel = authViewModel,
            contact = authContact,
            role = RemoteNodeRole.ROOM_SERVER,
            hideNodeDetails = true,
            onSuccess = { authenticated ->
                if (authenticated is one.meshcore.remotenode.ui.AuthenticatedRemoteNode.Room) {
                    onAuthenticated(authenticated.membership)
                }
            },
            onDismiss = onDismiss,
        )
    }
}

internal data class RoomAuthSources(
    val roomServerService: () -> RoomServerService?,
    val contactService: () -> ContactService?,
    val radioId: () -> Uuid?,
    val isRadioConnected: () -> Boolean,
    val nodePasswordStore: () -> NodePasswordStore?,
    val errorText: (Throwable) -> String,
    val discoveredNodeStore: () -> DiscoveredNodeStore? = { null },
    val userLocation: () -> UserLocation? = { null },
)

internal fun roomConversationAuthDependencies(sources: RoomAuthSources): NodeAuthViewModel.Dependencies =
    NodeAuthViewModel.Dependencies(
        repeaterAdminService = { null },
        roomServerService = sources.roomServerService,
        passwordStore = sources.nodePasswordStore,
        contactService = sources.contactService,
        radioId = sources.radioId,
        isRadioConnected = sources.isRadioConnected,
        discoveredNodeStore = sources.discoveredNodeStore,
        errorText = sources.errorText,
        userLocation = sources.userLocation,
    )

private val ROOM_INFO_AVATAR_SIZE = 96.dp

val ROOM_NOTIFICATION_LEVELS: List<NotificationLevel> =
    listOf(NotificationLevel.MUTED, NotificationLevel.ALL)

@Composable
fun RoomInfoSheet(
    session: RoomMembershipDto,
    onPinnedChange: suspend (Boolean) -> Unit,
    onNotificationLevelChange: suspend (NotificationLevel) -> Unit,
    isRadioReady: () -> Boolean = { true },
    modifier: Modifier = Modifier,
    onOpenStatus: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    var notificationLevel by remember(session.id, session.radioID, session.notificationLevel) {
        mutableStateOf(session.notificationLevel)
    }
    val nowSeconds by rememberMinuteTickSeconds()

    Column(
        modifier
            .fillMaxSize()
            .padding(top = PreferenceHubTopPadding, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(
            modifier = preferenceHubFormScroll(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth(),
            ) {
                NodeAvatar(AvatarCategory.ROOM, ROOM_INFO_AVATAR_SIZE)
                Text(
                    session.name,
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(top = 12.dp),
                )
                Text(
                    stringResource(R.string.remotenodes_remote_nodes_auth_type_room),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            PreferenceHubSegmentedGroup(
                title = stringResource(R.string.chats_notification_level_label),
            ) {
                ROOM_NOTIFICATION_LEVELS.forEach { level ->
                    row(key = level) {
                        val levelHint = stringResource(notificationLevelPickerHintRes())
                        NotificationLevelRow(
                            level = level,
                            selected = level == notificationLevel,
                            levelHint = levelHint,
                            onClick = {
                                if (!isRadioReady()) return@NotificationLevelRow
                                val previous = notificationLevel
                                notificationLevel = level
                                scope.launch {
                                    if (!persistRoomInfoChange(isRadioReady()) {
                                            onNotificationLevelChange(level)
                                        }
                                    ) {
                                        notificationLevel = previous
                                    }
                                }
                            },
                        )
                    }
                }
            }

            PreferenceHubCard {
                RoomInfoPinPreference(session, onPinnedChange)
            }

            val canManage = session.isAdmin && onOpenSettings != null
            if (session.isConnected && (onOpenStatus != null || canManage)) {
                PreferenceHubSegmentedGroup {
                    if (onOpenStatus != null) {
                        row(key = "status") {
                            ListItem(
                                leadingContent = {
                                    Icon(painter = painterResource(AppIcons.ShowChart), contentDescription = null)
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenStatus),
                            ) { Text(stringResource(R.string.contacts_detail_telemetry)) }
                        }
                    }
                    if (session.isAdmin && onOpenSettings != null) {
                        row(key = "settings") {
                            ListItem(
                                leadingContent = {
                                    Icon(painter = painterResource(AppIcons.Settings), contentDescription = null)
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenSettings),
                            ) { Text(stringResource(R.string.contacts_detail_management)) }
                        }
                    }
                }
            }

            PreferenceHubSegmentedGroup(
                title = stringResource(R.string.remotenodes_remote_nodes_room_details),
            ) {
                row {
                    ListItem(
                        trailingContent = {
                            Text(
                                text = session.name,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = stringResource(R.string.remotenodes_remote_nodes_name))
                    }
                }
                row {
                    val permissionFigure = session.permissionLevel.label()
                    ListItem(
                        trailingContent = {
                            Text(
                                text = permissionFigure,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = stringResource(R.string.remotenodes_remote_nodes_room_permission))
                    }
                }
                if (session.isConnected) {
                    row(key = "connected") {
                        val statusFigure = stringResource(R.string.remotenodes_remote_nodes_room_connected)
                        ListItem(
                            trailingContent = {
                                Text(
                                    text = statusFigure,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(text = stringResource(R.string.remotenodes_remote_nodes_room_status))
                        }
                    }
                }
            }

            session.lastConnectedDate?.let { lastConnected ->
                PreferenceHubCard(
                    title = stringResource(R.string.remotenodes_remote_nodes_room_activity),
                ) {
                    val lastConnectedFigure = namedRelativeLabel(lastConnected.toLong(), nowSeconds)
                    ListItem(
                        trailingContent = {
                            Text(
                                text = lastConnectedFigure,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = stringResource(R.string.remotenodes_remote_nodes_room_last_connected))
                    }
                }
            }

            PreferenceHubCard(
                title = stringResource(R.string.remotenodes_remote_nodes_room_identification),
            ) {
                ListItem(
                    supportingContent = { Text(session.publicKeyHex) },
                    trailingContent = {
                        AppIconButton(
                            icon = AppIcons.ContentCopy,
                            contentDescription = stringResource(R.string.settings_public_key_copy),
                            onClick = {
                                scope.launch {
                                    clipboard.setClipEntry(plainTextClipEntry(session.publicKeyHex))
                                }
                            },
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.remotenodes_remote_nodes_room_public_key),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun RoomPermissionLevel.label(): String = stringResource(
    when (this) {
        RoomPermissionLevel.GUEST -> R.string.remotenodes_remote_nodes_permission_guest
        RoomPermissionLevel.READ_WRITE -> R.string.remotenodes_remote_nodes_permission_member
        RoomPermissionLevel.ADMIN -> R.string.remotenodes_remote_nodes_permission_admin
    },
)

internal data class RoomAccessLoadCopy(
    val loading: String,
    val failed: String,
    val dash: String = ROOM_ACCESS_UNLOADED_DASH,
)

internal const val ROOM_ACCESS_UNLOADED_DASH = "—"

internal fun roomConversationAuthShowsNotFound(contact: ContactDto?): Boolean = contact == null

internal fun roomReplyText(name: String, messageText: String, currentDraft: String, replyWithQuote: Boolean): String =
    if (replyWithQuote) {
        MentionUtilities.buildReplyText(name, messageText)
    } else {
        MentionUtilities.appendMention(name, currentDraft)
    }

@StringRes fun RoomServerError.messageResource(): Int = when (this) {
    is RoomServerError.NotConnected -> R.string.localizable_error_room_server_not_connected
    is RoomServerError.SessionNotFound -> R.string.localizable_error_room_server_session_not_found
    is RoomServerError.SendFailed -> R.string.localizable_error_room_server_send_failed
    is RoomServerError.PermissionDenied -> R.string.localizable_error_room_server_permission_denied
    is RoomServerError.InvalidResponse -> R.string.localizable_error_room_server_invalid_response
    is RoomServerError.SessionError -> error.messageResource()
}

fun RoomServerError.messageFormatArgs(): List<Any> = when (this) {
    is RoomServerError.SessionError -> error.messageFormatArgs()
    else -> emptyList()
}

private val ROOM_SERVER_ERROR_RESOURCES: Set<Int> = setOf(
    R.string.localizable_error_room_server_not_connected,
    R.string.localizable_error_room_server_session_not_found,
    R.string.localizable_error_room_server_send_failed,
    R.string.localizable_error_room_server_permission_denied,
    R.string.localizable_error_room_server_invalid_response,
) + MESH_ERROR_RESOURCES

@Composable
fun rememberRoomServerErrorText(): (Throwable) -> String? = rememberMappedErrorText(
    ROOM_SERVER_ERROR_RESOURCES,
    { it as? RoomServerError },
    RoomServerError::messageResource,
    RoomServerError::messageFormatArgs,
)

fun resolveRoomServerErrorText(context: Context, error: Throwable): String? = resolveMappedErrorText(
    context = context,
    error = error,
    select = { it as? RoomServerError },
    resource = RoomServerError::messageResource,
    args = RoomServerError::messageFormatArgs,
)

suspend fun loadRoomAuthContact(
    fetchSession: suspend () -> RoomMembershipDto?,
    fetchContact: suspend (RoomMembershipDto) -> ContactDto?,
): ContactDto? = runExceptionFallback({ null }) {
    val session = fetchSession() ?: return@runExceptionFallback null
    fetchContact(session)
}

suspend fun loadConnectedSession(fetch: suspend () -> RoomMembershipDto?): RoomMembershipDto? =
    runExceptionFallback({ null }, fetch)

private const val SAME_CLUSTER_PADDING_TOP_DP = 2

internal fun roomSameClusterTopPaddingDp(showTimestamp: Boolean): Int =
    if (showTimestamp) 0 else SAME_CLUSTER_PADDING_TOP_DP

suspend fun persistRoomInfoChange(isRadioReady: Boolean = true, persist: suspend () -> Unit): Boolean {
    if (!isRadioReady) return false
    return runExceptionFallback({ false }) {
        persist()
        true
    }
}

@Composable
internal fun RoomInfoPinPreference(session: RoomMembershipDto, onPinnedChange: suspend (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    var isPinned by remember(session.id, session.radioID, session.isPinned) { mutableStateOf(session.isPinned) }
    var isSavingPin by remember(session.id, session.radioID) { mutableStateOf(false) }
    var errorMessage by remember(session.id, session.radioID) { mutableStateOf<String?>(null) }
    val pinSaveFailed = stringResource(R.string.chats_error_pin_save_failed)

    SettingsToggleRow(
        label = stringResource(R.string.chats_row_pin),
        checked = isPinned,
        enabled = !isSavingPin,
        onCheckedChange = { next ->
            if (isSavingPin) return@SettingsToggleRow
            isSavingPin = true
            val previous = isPinned
            isPinned = next
            scope.launch {
                var saved = false
                try {
                    saved = persistRoomInfoChange { onPinnedChange(next) }
                    errorMessage = if (saved) null else pinSaveFailed
                } finally {
                    if (!saved) isPinned = previous
                    isSavingPin = false
                }
            }
        },
    )
    errorMessage?.let { FormErrorRow(it) }
}

internal data class RoomMessageActionContext(
    val message: RoomMessageDto,
    val viewModel: RoomConversationViewModel,
    val copyText: (String) -> Unit,
    val onSendDm: (RoomMessageDto) -> Unit,
    val replyWithQuote: Boolean,
    val displayedText: String,
    val onTranslate: () -> Unit,
)

internal fun roomMessageAccessibilityLabel(author: String, outgoing: Boolean, body: String, status: String?): String =
    if (outgoing) {
        if (status.isNullOrEmpty()) body else "$body, $status"
    } else {
        if (author.isEmpty()) body else "$author: $body"
    }

internal fun roomOutgoingShowsRetry(status: RoomMessageStatus): Boolean = status.hasFailed

internal fun roomOutgoingShowsFailedGlyph(status: RoomMessageStatus): Boolean = status.hasFailed

@StringRes internal fun roomOutgoingStatusCaption(status: RoomMessageStatus): Int = when (status) {
    RoomMessageStatus.Received -> R.string.chats_message_status_sent
    is RoomMessageStatus.Outgoing -> when (status.delivery) {
        BroadcastDeliveryStatus.PENDING -> R.string.chats_message_status_sending
        BroadcastDeliveryStatus.SENT -> R.string.chats_message_status_sent
        BroadcastDeliveryStatus.FAILED -> R.string.chats_message_status_failed
    }
}
