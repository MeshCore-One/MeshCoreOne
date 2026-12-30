package one.meshcore.room.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.avatar.AvatarCategory
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.battery.OCVPreset
import one.meshcore.chat.ChatShareLogic
import one.meshcore.chat.text.LinkTarget
import one.meshcore.chat.text.MessageTextLinkifier
import one.meshcore.chat.translation.MessageTranslationPhase
import one.meshcore.chat.ui.ActionInfoRow
import one.meshcore.chat.ui.ChatInputBar
import one.meshcore.chat.ui.ChatSearchFindBar
import one.meshcore.chat.ui.ChatSearchResultsSheet
import one.meshcore.chat.ui.IncomingAvatarGutter
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.chat.ui.MeshSeqDetailRows
import one.meshcore.chat.ui.MessageBubblePrimaryContent
import one.meshcore.chat.ui.MessageDetailClock
import one.meshcore.chat.ui.MessageDetailsCard
import one.meshcore.chat.ui.NearBottomReporter
import one.meshcore.chat.ui.NearTopPaginationTrigger
import one.meshcore.chat.ui.QuickMessagesPickerSheet
import one.meshcore.chat.ui.SEND_AGAIN_ICON
import one.meshcore.chat.ui.SEND_DM_ICON
import one.meshcore.chat.ui.ScrollToBottomAffordance
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.chat.ui.TranslationOfferConfig
import one.meshcore.chat.ui.chatMonthDayClockLabel
import one.meshcore.chat.ui.formatMessageDetailDateTime
import one.meshcore.chat.ui.formattedTextLinkActions
import one.meshcore.chat.ui.isAccessibilityDynamicType
import one.meshcore.chat.ui.messageBubbleLongPress
import one.meshcore.chat.ui.platformImeNestedScroll
import one.meshcore.chat.ui.rememberResolvedTranslationPhase
import one.meshcore.chat.ui.rememberSearchFocusScaleAndBorder
import one.meshcore.chat.ui.resolveMessageSpokenBody
import one.meshcore.chat.ui.searchFocusScale
import one.meshcore.chat.ui.senderIdentityColor
import one.meshcore.chat.ui.senderNameAboveBubbleBottomDp
import one.meshcore.chat.ui.senderNameAboveBubbleStartDp
import one.meshcore.contact.ui.NodeAvatar
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.mcoimg.MCOImageContent
import one.meshcore.mecp.MECPCatalog
import one.meshcore.mecp.currentMecpLanguage
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.meshseq.MeshSeqContent
import one.meshcore.meshseq.MeshSeqPlaybackScope
import one.meshcore.model.BroadcastDeliveryStatus
import one.meshcore.model.RoomMessageStatus
import one.meshcore.model.Uuid
import one.meshcore.quickreplies.QuickRepliesStore
import one.meshcore.room.RoomMessageAction
import one.meshcore.room.RoomMessageActionAvailability
import one.meshcore.room.RoomMessageActionDetails
import one.meshcore.room.authorDisplayName
import one.meshcore.theme.LocalAppTheme
import one.meshcore.theme.LocalUseDarkTheme
import one.meshcore.ui.ExpressiveSheetContent
import one.meshcore.ui.LocalHighContrast
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.isRoomReconnected
import one.meshcore.ui.menu.LocalActionSheetDismiss
import one.meshcore.ui.menu.McActionSheetItem
import one.meshcore.ui.menu.McActionSheetSectionHeader
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.meshseq.LocalMeshSeqPlayback
import one.meshcore.ui.meshseq.accessibilitySummary
import one.meshcore.ui.rememberAccessibilityAnnouncer
import one.meshcore.ui.rememberReduceMotion

private val SCREEN_PADDING = 12.dp
private val ROOM_STATUS_BANNER_GAP = 2.dp

private val EMPTY_ROOM_AVATAR_SIZE = 80.dp
private val EMPTY_ROOM_SPACING = 16.dp

@Composable
fun RoomConversationScreen(
    viewModel: RoomConversationViewModel,
    onConnect: () -> Unit,
    modifier: Modifier = Modifier,
    onMessageLongPress: (RoomMessageDto) -> Unit = {},
    onLinkTap: (LinkTarget) -> Unit = {},
    localNodeName: String? = null,
    radioReady: Boolean = true,
    translationPhase: (Uuid) -> MessageTranslationPhase? = { null },
    translationOffer: TranslationOfferConfig = TranslationOfferConfig(),
    onTranslate: (RoomMessageDto) -> Unit = {},
    quickRepliesStore: QuickRepliesStore? = null,
    effectiveRegionName: String? = null,
    battery: BatteryInfo? = null,
    batteryOcvArray: List<Int> = OCVPreset.LI_ION.ocvArray,
    nodeCoordinate: () -> LatLng? = { null },
    locationService: LocationService? = null,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val searchState by viewModel.searchState.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    var showQuickMessagesPicker by remember { mutableStateOf(false) }
    val playbackController = LocalMeshSeqPlayback.current
    val playbackScope = remember(viewModel.currentSession.id) {
        MeshSeqPlaybackScope.Room(viewModel.currentSession.id)
    }

    DisposableEffect(playbackScope, playbackController) {
        onDispose { playbackController?.stopIfScopeMatches(playbackScope) }
    }

    RoomReconnectionAnnouncer(state.isConnected)

    Column(modifier = modifier.fillMaxSize()) {
        when {
            state.isLoading && !state.hasLoadedOnce -> {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            state.hasLoadedOnce && state.messages.isEmpty() -> {
                Box(Modifier.weight(1f).fillMaxWidth().padding(SCREEN_PADDING), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(EMPTY_ROOM_SPACING),
                    ) {
                        NodeAvatar(AvatarCategory.ROOM, EMPTY_ROOM_AVATAR_SIZE)
                        Text(
                            state.sessionName,
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Text(
                            stringResource(R.string.remotenodes_remote_nodes_room_no_messages_yet),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (state.canPost) {
                            Text(
                                stringResource(R.string.remotenodes_remote_nodes_room_be_first_to_post),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            else -> {
                val bookends = remember(state.messages) {
                    RoomConversationViewModel.incomingBookends(state.messages)
                }
                val reversedMessages = remember(state.messages) { state.messages.asReversed() }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(
                        state = listState,
                        reverseLayout = true,
                        modifier = Modifier.fillMaxSize().platformImeNestedScroll(),
                        contentPadding = PaddingValues(SCREEN_PADDING),
                    ) {
                        itemsIndexed(
                            items = reversedMessages,
                            key = { _, message -> message.id.value },
                            contentType = { _, _ -> "room-message" },
                        ) { reversedIndex, message ->
                            val index = state.messages.lastIndex - reversedIndex
                            val rowOnRetry = remember(message.id, viewModel) { { viewModel.retry(message.id) } }
                            val rowOnLongPress = remember(message, onMessageLongPress) {
                                { onMessageLongPress(message) }
                            }
                            val rowOnTranslate = remember(message, onTranslate) { { onTranslate(message) } }
                            RoomMessageRow(
                                message = message,
                                prebaked = state.prebakedMessages[message.id],
                                playbackScope = playbackScope,
                                showTimestamp = RoomConversationViewModel.shouldShowTimestamp(index, state.messages),
                                showSenderName = bookends.nameIDs.contains(message.id),
                                showAvatar = bookends.avatarIDs.contains(message.id),
                                onRetry = rowOnRetry,
                                onLongPress = rowOnLongPress,
                                onLinkTap = onLinkTap,
                                localNodeName = localNodeName,
                                translationPhase = if (message.isFromSelf) {
                                    null
                                } else {
                                    translationPhase(message.id)
                                },
                                translationOffer = translationOffer,
                                onTranslate = rowOnTranslate,
                                searchTokens = searchState.highlight.tokensFor(message.id),
                                isSearchFocused = searchState.highlight.isFocused(message.id),
                                searchPulseCount = searchState.highlight.focusPulseCount,
                            )
                        }
                    }
                    NearBottomReporter(listState, viewModel::setNearBottom)
                    NearTopPaginationTrigger(
                        listState = listState,
                        hasMore = state.hasMoreOlder,
                        isLoadingOlder = state.isLoadingOlder,
                        onNearTop = viewModel::loadOlderMessages,
                    )
                    val reduceMotion = rememberReduceMotion()
                    LaunchedEffect(state.scrollToBottomVersion) {
                        if (state.scrollToBottomVersion > 0) {
                            if (reduceMotion) {
                                listState.scrollToItem(0)
                            } else {
                                listState.animateScrollToItem(0)
                            }
                        }
                    }
                    LaunchedEffect(state.scrollToMessageVersion) {
                        val targetId = state.scrollToMessageTargetId ?: return@LaunchedEffect
                        if (state.scrollToMessageVersion > 0) {
                            val chronoIndex = state.messages.indexOfFirst { it.id == targetId }
                            if (chronoIndex >= 0) {
                                val reversedIndex = state.messages.lastIndex - chronoIndex
                                if (reduceMotion) {
                                    listState.scrollToItem(reversedIndex)
                                } else {
                                    listState.animateScrollToItem(reversedIndex)
                                }
                            }
                        }
                    }
                    ScrollToBottomAffordance(
                        unreadCount = state.unreadWhileScrolledUp,
                        onClick = viewModel::requestScrollToBottom,
                        isVisible = !state.isAtBottom,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(SCREEN_PADDING),
                    )
                }
            }
        }

        when {
            searchState.isActive -> {
                ChatSearchFindBar(
                    state = searchState,
                    onQueryChange = viewModel::updateSearchQuery,
                    onStepOlder = viewModel::stepOlderSearchMatch,
                    onStepNewer = viewModel::stepNewerSearchMatch,
                    onOpenResultsSheet = { viewModel.setSearchResultsSheetShowing(true) },
                    onDismiss = viewModel::dismissSearch,
                )
            }
            !state.isConnected -> {
                Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
                    RoomStatusBanner(
                        title = stringResource(R.string.remotenodes_remote_nodes_room_disconnected_banner),
                        hint = stringResource(R.string.remotenodes_remote_nodes_room_disconnected_hint),
                        emphasize = true,
                        onAction = onConnect,
                    )
                }
            }
            state.canPost -> {
                ChatInputBar(
                    state = state.composer,
                    isReady = radioReady,
                    isEncrypted = false,
                    placeholder = stringResource(R.string.remotenodes_remote_nodes_room_public_message),
                    onTextChange = viewModel::setComposingText,
                    onSend = viewModel::send,
                    onFocus = viewModel::requestPinToBottom,
                    modifier = Modifier.fillMaxWidth(),
                    leading = if (quickRepliesStore != null) {
                        {
                            RoomQuickMessagesLeading(
                                onOpenQuickMessages = { showQuickMessagesPicker = true },
                            )
                        }
                    } else {
                        null
                    },
                )
            }
            else -> {
                Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
                    RoomStatusBanner(
                        title = stringResource(R.string.remotenodes_remote_nodes_room_view_only_banner),
                        hint = stringResource(R.string.remotenodes_remote_nodes_room_view_only_hint),
                        emphasize = false,
                        onAction = onConnect,
                    )
                }
            }
        }
    }
    state.errorMessage?.let { message ->
        ThreadErrorDialog(message = message, onDismiss = viewModel::clearError)
    }
    if (searchState.isShowingResultsSheet) {
        ChatSearchResultsSheet(
            hits = searchState.hits,
            currentHitIndex = searchState.currentHitIndex,
            tokens = searchState.highlight.tokens,
            onSelectHit = viewModel::selectSearchHit,
            onDismiss = { viewModel.setSearchResultsSheetShowing(false) },
        )
    }
    if (showQuickMessagesPicker && quickRepliesStore != null) {
        QuickMessagesPickerSheet(
            store = quickRepliesStore,
            effectiveRegionName = effectiveRegionName,
            isRadioConnected = radioReady,
            battery = battery,
            batteryOcvArray = batteryOcvArray,
            nodeCoordinate = nodeCoordinate(),
            locationService = locationService,
            onInsert = { text ->
                viewModel.setComposingText(ChatShareLogic.appendSharedText(state.composingText, text))
            },
            onDismiss = { showQuickMessagesPicker = false },
        )
    }
}

@Composable
private fun RoomQuickMessagesLeading(onOpenQuickMessages: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val shareLabel = stringResource(R.string.chats_input_share_button_accessibility_label)
    Box {
        FilledTonalIconButton(
            onClick = { expanded = true },
            modifier = Modifier.semantics { contentDescription = shareLabel },
        ) {
            Icon(
                painter = painterResource(AppIcons.Add),
                contentDescription = null,
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            McMenuItem(
                text = stringResource(R.string.chats_quick_reply_quick_messages_menu),
                leadingIcon = AppIcons.Chat,
                onClick = {
                    expanded = false
                    onOpenQuickMessages()
                },
            )
        }
    }
}

@Composable
private fun RoomReconnectionAnnouncer(isConnected: Boolean) {
    val announcer = rememberAccessibilityAnnouncer()
    val message = stringResource(R.string.remotenodes_remote_nodes_room_reconnected)
    val previous = remember { mutableStateOf(isConnected) }
    LaunchedEffect(isConnected) {
        val was = previous.value
        previous.value = isConnected
        if (isRoomReconnected(was, isConnected)) announcer.announce(message)
    }
}

@Composable
internal fun RoomStatusBanner(title: String, hint: String, emphasize: Boolean, onAction: () -> Unit) {
    val spokenLabel = title
    val spokenHint = hint
    val container = if (emphasize) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val onContainer = if (emphasize) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val titleColor = if (emphasize) {
        onContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    val supporting = if (emphasize) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    ListItem(
        supportingContent = { Text(hint, color = supporting) },
        leadingContent = {
            Icon(
                painter = painterResource(if (emphasize) ROOM_STATUS_DISCONNECTED_ICON else ROOM_STATUS_VIEW_ONLY_ICON),
                contentDescription = null,
                tint = titleColor,
            )
        },
        colors = ListItemDefaults.colors(containerColor = container),
        modifier = Modifier
            .fillMaxWidth()
            .padding(SCREEN_PADDING)
            .clickable(onClick = onAction)
            .semantics(mergeDescendants = true) {
                contentDescription = spokenLabel
                stateDescription = spokenHint
                role = Role.Button
            },
    ) {
        Column {
            Text(title, color = titleColor)
            Spacer(Modifier.height(ROOM_STATUS_BANNER_GAP))
        }
    }
}

internal val ROOM_STATUS_DISCONNECTED_ICON get() = AppIcons.Warning

internal val ROOM_STATUS_VIEW_ONLY_ICON get() = AppIcons.Visibility

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RoomMessageActionsSheet(
    message: RoomMessageDto,
    session: RoomMembershipDto,
    onAction: (RoomMessageAction) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    replyWithQuote: Boolean = false,
    translateLabel: String? = null,
    quickReplyStrip: (@Composable () -> Unit)? = null,
) {
    val availability = RoomMessageActionAvailability.of(message, session)
    val accessibilitySize = isAccessibilityDynamicType(LocalDensity.current.fontScale)
    McModalBottomSheet(
        onDismiss = onDismiss,
        modifier = modifier,
    ) { sheetDismiss ->
        CompositionLocalProvider(LocalActionSheetDismiss provides sheetDismiss) {
            ExpressiveSheetContent(modifier = Modifier.fillMaxWidth()) {
                if (quickReplyStrip != null && !accessibilitySize) {
                    quickReplyStrip()
                }
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(bottom = 16.dp),
                ) {
                    if (quickReplyStrip != null && accessibilitySize) {
                        quickReplyStrip()
                    }
                    for (action in availability.availableActions) {
                        val label = when (action) {
                            RoomMessageAction.COPY -> stringResource(R.string.chats_message_action_copy)
                            RoomMessageAction.TRANSLATE ->
                                translateLabel ?: stringResource(R.string.chats_message_action_translate)
                            RoomMessageAction.REPLY ->
                                stringResource(
                                    if (replyWithQuote) {
                                        R.string.chats_message_action_reply
                                    } else {
                                        R.string.chats_message_action_mention
                                    },
                                )
                            RoomMessageAction.SEND_DM -> stringResource(R.string.chats_message_action_send_dm)
                            RoomMessageAction.SEND_AGAIN -> stringResource(R.string.chats_message_action_send_again)
                        }
                        McActionSheetItem(
                            text = label,
                            leadingIcon = action.icon(),
                            onClick = { onAction(action) },
                        )
                    }
                    RoomMessageDetailsSection(message)
                }
            }
        }
    }
}

@Composable
internal fun RoomMessageDetailsSection(message: RoomMessageDto) {
    McActionSheetSectionHeader(stringResource(R.string.chats_message_action_details))
    MessageDetailsCard {
        for (line in RoomMessageActionDetails.lines(message)) {
            if (line is RoomMessageActionDetails.Line.MeshSeq) {
                MeshSeqDetailRows(summary = line.summary, isChannelDatagram = null)
                continue
            }
            val text = when (line) {
                is RoomMessageActionDetails.Line.Sent ->
                    "${stringResource(R.string.chats_message_detail_label_sent)}: " +
                        formatMessageDetailDateTime(
                            line.epochSeconds,
                            formatter = LocalTimestampFormatter.current,
                            clock = MessageDetailClock.WITH_SECONDS,
                        )
                is RoomMessageActionDetails.Line.Received ->
                    "${stringResource(R.string.chats_message_detail_label_received)}: " +
                        formatMessageDetailDateTime(
                            line.epochSeconds,
                            formatter = LocalTimestampFormatter.current,
                            clock = MessageDetailClock.WITH_SECONDS,
                        )
                is RoomMessageActionDetails.Line.Status ->
                    "${stringResource(R.string.chats_message_detail_label_status)}: " +
                        roomMessageStatusLabel(line.status)
                is RoomMessageActionDetails.Line.RoundTrip ->
                    "${stringResource(R.string.chats_message_detail_label_round_trip)}: " +
                        stringResource(
                            R.string.chats_message_detail_value_round_trip_ms,
                            line.milliseconds.toInt(),
                        )
                is RoomMessageActionDetails.Line.Mecp ->
                    "${stringResource(R.string.chats_message_detail_label_mecp)}: ${line.storedText}"
                is RoomMessageActionDetails.Line.MeshSeq -> ""
            }
            ActionInfoRow(text = text)
        }
    }
}

@Composable
private fun roomMessageStatusLabel(status: RoomMessageStatus): String =
    stringResource(roomOutgoingStatusCaption(status))

@DrawableRes
private fun RoomMessageAction.icon(): Int = when (this) {
    RoomMessageAction.COPY -> AppIcons.ContentCopy
    RoomMessageAction.TRANSLATE -> AppIcons.Translate
    RoomMessageAction.REPLY -> AppIcons.Reply
    RoomMessageAction.SEND_DM -> SEND_DM_ICON
    RoomMessageAction.SEND_AGAIN -> SEND_AGAIN_ICON
}

private val ROOM_MESSAGE_BOX_HORIZONTAL = 12.dp
private val ROOM_MESSAGE_BOX_VERTICAL = 8.dp
private val ROOM_BUBBLE_STATUS_GAP = 2.dp
private val ROOM_BUBBLE_TRANSLATION_GAP = 2.dp
private val ROOM_RETRY_ICON_GAP = 2.dp
private const val STATUS_GLYPH_DP = 12
internal const val ROOM_MESSAGE_BUBBLE_TAG = "roomMessageBubble"
internal const val ROOM_RETRY_ICON_TAG = "roomRetryIcon"

private const val ROOM_BUBBLE_STACK_SPACING_DP = 0

@Composable
internal fun RoomMessageRow(
    message: RoomMessageDto,
    showTimestamp: Boolean,
    showSenderName: Boolean,
    showAvatar: Boolean,
    onRetry: () -> Unit,
    onLongPress: () -> Unit,
    onLinkTap: (LinkTarget) -> Unit,
    localNodeName: String?,
    translationPhase: MessageTranslationPhase?,
    translationOffer: TranslationOfferConfig = TranslationOfferConfig(),
    onTranslate: () -> Unit,
    prebaked: RoomMessagePrebaked? = null,
    playbackScope: MeshSeqPlaybackScope? = null,
    searchTokens: List<String> = emptyList(),
    isSearchFocused: Boolean = false,
    searchPulseCount: Int = 0,
) {
    val outgoing = message.isFromSelf
    val status = message.status
    val decoded = remember(message.text, message.hasInlineMedia, prebaked) {
        resolveRoomMessageMedia(message, prebaked)
    }
    val mcoImage = decoded.mcoImage
    val meshSeqContents = decoded.meshSeqContents
    val isPureMeshSeq = decoded.isPureMeshSeq
    val proseText = decoded.proseText
    val mecpLanguage = currentMecpLanguage()
    val presented = remember(proseText, mecpLanguage) {
        MECPCatalog.presentedReading(proseText, mecpLanguage)
    }
    val nonTextReplacement = mcoImage != null || presented.reading != null || isPureMeshSeq || decoded.isPendingMedia
    val resolvedPhase = rememberResolvedTranslationPhase(
        text = proseText,
        canOffer = !outgoing && !nonTextReplacement && proseText.isNotBlank(),
        explicitPhase = translationPhase,
        offer = translationOffer,
    )
    val visiblePhase = if (nonTextReplacement) null else resolvedPhase
    val formatted = remember(proseText, localNodeName, presented.reading, mcoImage, isPureMeshSeq) {
        if (nonTextReplacement || proseText.isBlank()) {
            null
        } else {
            MessageTextLinkifier.linkify(proseText, localNodeName).formatted
        }
    }
    val linkActions = formattedTextLinkActions(formatted, onLinkTap)
    val author = message.authorDisplayName
    val resources = LocalResources.current
    val meshSeqSpoken = remember(meshSeqContents, resources) {
        meshSeqContents.takeIf { it.isNotEmpty() }?.joinToString(", ") { it.accessibilitySummary(resources) }
    }
    val spokenStatus = status.takeIf { outgoing && it.isOutgoing }?.let { stringResource(it.roomStatusLabel()) }
    val spokenBody = resolveMessageSpokenBody(
        mcoImage = mcoImage,
        readingDisplay = presented.display.takeIf { presented.reading != null },
        meshSeqSpoken = meshSeqSpoken,
        proseText = proseText,
    )
    val spokenLabel = roomMessageAccessibilityLabel(
        author = author,
        outgoing = outgoing,
        body = spokenBody,
        status = spokenStatus,
    )
    val messageActions = roomMessageCustomActions(
        input = RoomMessageActionInput(
            phase = visiblePhase,
            outgoing = outgoing,
            status = status,
            translateLabel = stringResource(R.string.chats_message_action_translate),
            showOriginalLabel = stringResource(R.string.chats_message_action_show_original),
            retryLabel = stringResource(R.string.chats_message_action_retry),
        ),
        linkActions = linkActions,
        onTranslate = onTranslate,
        onRetry = onRetry,
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = roomSameClusterTopPaddingDp(showTimestamp).dp),
        horizontalAlignment = roomMessageHorizontalAlignment(outgoing),
    ) {
        if (showTimestamp) {
            Text(
                text = chatMonthDayClockLabel(message.timestamp, formatter = LocalTimestampFormatter.current),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 2.dp),
            )
        }
        if (roomMessageShowsAuthor(outgoing, showSenderName, author)) {
            Text(
                text = author,
                style = MaterialTheme.typography.labelMedium,
                color = senderIdentityColor(
                    name = author,
                    theme = LocalAppTheme.current,
                    useDark = LocalUseDarkTheme.current,
                    highContrast = LocalHighContrast.current,
                ),
                modifier = Modifier.padding(
                    start = senderNameAboveBubbleStartDp(reserveAvatarColumn = true).dp,
                    bottom = senderNameAboveBubbleBottomDp(ROOM_BUBBLE_STACK_SPACING_DP).dp,
                ),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = roomMessageHorizontalArrangement(outgoing),
            verticalAlignment = Alignment.Bottom,
        ) {
            if (!outgoing) {
                IncomingAvatarGutter(showAvatar = showAvatar, name = author)
            }
            Column(
                horizontalAlignment = roomMessageHorizontalAlignment(outgoing),
                verticalArrangement = Arrangement.spacedBy(ROOM_BUBBLE_STATUS_GAP),
                modifier = Modifier.semantics(mergeDescendants = true) {
                    contentDescription = spokenLabel
                    customActions = messageActions
                },
            ) {
                val (focusScale, focusBorder) = rememberSearchFocusScaleAndBorder(
                    isFocused = isSearchFocused,
                    pulseCount = searchPulseCount,
                )
                Surface(
                    color = roomBubbleColor(roomBubbleTone(outgoing, status)),
                    shape = MaterialTheme.shapes.medium,
                    border = focusBorder,
                    modifier = Modifier
                        .searchFocusScale(focusScale)
                        .testTag(ROOM_MESSAGE_BUBBLE_TAG)
                        .messageBubbleLongPress(
                            onLongPress = onLongPress,
                            role = Role.Button,
                        ),
                ) {
                    Column(
                        modifier = Modifier.padding(
                            horizontal = ROOM_MESSAGE_BOX_HORIZONTAL,
                            vertical = ROOM_MESSAGE_BOX_VERTICAL,
                        ),
                        verticalArrangement = Arrangement.spacedBy(ROOM_BUBBLE_TRANSLATION_GAP),
                    ) {
                        val resolvedScope = playbackScope ?: MeshSeqPlaybackScope.Room(message.roomMembershipID)
                        val bodyRaw = proseText.takeIf { mcoImage == null && !nonTextReplacement && it.isNotBlank() }
                        MessageBubblePrimaryContent(
                            messageId = message.id,
                            outgoing = outgoing,
                            translationPhase = visiblePhase,
                            mcoImage = mcoImage,
                            reading = presented.reading.takeIf { mcoImage == null },
                            formattedText = formatted,
                            rawText = bodyRaw,
                            meshSeqs = meshSeqContents,
                            playbackScope = resolvedScope,
                            onTranslate = onTranslate,
                            onLinkTap = onLinkTap,
                            searchTokens = searchTokens,
                        )
                    }
                }
                status?.takeIf { outgoing }?.let {
                    RoomOutgoingStatusRow(status = it, spokenStatus = spokenStatus.orEmpty(), onRetry = onRetry)
                }
            }
        }
    }
}

@Composable
private fun RoomOutgoingStatusRow(status: RoomMessageStatus, spokenStatus: String, onRetry: () -> Unit) {
    val retry = stringResource(R.string.chats_message_status_retry)
    val retryHint = stringResource(R.string.remotenodes_remote_nodes_room_message_retry_hint)
    Row(
        modifier = Modifier
            .padding(end = 4.dp)
            .semantics(mergeDescendants = true) { contentDescription = spokenStatus },
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (roomOutgoingShowsRetry(status)) {
            RoomRetryControl(label = retry, hint = retryHint, onRetry = onRetry)
        }
        Text(
            text = stringResource(roomOutgoingStatusCaption(status)),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (roomOutgoingShowsFailedGlyph(status)) {
            Icon(
                painter = painterResource(AppIcons.Warning),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(STATUS_GLYPH_DP.dp),
            )
        }
    }
}

@Composable
private fun RoomRetryControl(label: String, hint: String, onRetry: () -> Unit) {
    Row(
        modifier = Modifier
            .semantics {
                role = Role.Button
                contentDescription = label
                onClick(label = hint, action = null)
            }
            .clickable(onClick = onRetry),
        horizontalArrangement = Arrangement.spacedBy(ROOM_RETRY_ICON_GAP),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(AppIcons.Refresh),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(STATUS_GLYPH_DP.dp).testTag(ROOM_RETRY_ICON_TAG),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@StringRes
internal fun RoomMessageStatus.roomStatusLabel(): Int = when (this) {
    RoomMessageStatus.Received -> R.string.chats_message_status_sent
    is RoomMessageStatus.Outgoing -> when (delivery) {
        BroadcastDeliveryStatus.FAILED -> R.string.remotenodes_remote_nodes_room_message_status_failed_label
        BroadcastDeliveryStatus.PENDING -> R.string.remotenodes_remote_nodes_room_message_status_sending_label
        BroadcastDeliveryStatus.SENT -> R.string.chats_message_status_sent
    }
}

internal enum class RoomBubbleTone {
    FAILED,
    OUTGOING,
    INCOMING,
}

internal data class RoomMessageActionInput(
    val phase: MessageTranslationPhase?,
    val outgoing: Boolean,
    val status: RoomMessageStatus?,
    val translateLabel: String,
    val showOriginalLabel: String,
    val retryLabel: String,
)

internal fun roomMessageHorizontalAlignment(outgoing: Boolean): Alignment.Horizontal =
    if (outgoing) Alignment.End else Alignment.Start

internal fun roomMessageHorizontalArrangement(outgoing: Boolean): Arrangement.Horizontal =
    if (outgoing) Arrangement.End else Arrangement.Start

internal fun roomMessageShowsAuthor(outgoing: Boolean, showSenderName: Boolean, author: String): Boolean =
    !outgoing && showSenderName && author.isNotEmpty()

internal fun roomMessageCustomActions(
    input: RoomMessageActionInput,
    linkActions: List<CustomAccessibilityAction>,
    onTranslate: () -> Unit,
    onRetry: () -> Unit,
): List<CustomAccessibilityAction> = buildList {
    when (input.phase) {
        MessageTranslationPhase.Offer ->
            add(
                CustomAccessibilityAction(input.translateLabel) {
                    onTranslate()
                    true
                },
            )
        else -> Unit
    }
    if (input.outgoing && input.status?.hasFailed == true) {
        add(
            CustomAccessibilityAction(input.retryLabel) {
                onRetry()
                true
            },
        )
    }
    addAll(linkActions)
}

internal fun roomBubbleTone(outgoing: Boolean, status: RoomMessageStatus?): RoomBubbleTone = when {
    outgoing && status?.hasFailed == true -> RoomBubbleTone.FAILED
    outgoing -> RoomBubbleTone.OUTGOING
    else -> RoomBubbleTone.INCOMING
}

@Composable
internal fun roomBubbleColor(tone: RoomBubbleTone): Color = when (tone) {
    RoomBubbleTone.FAILED -> MaterialTheme.colorScheme.errorContainer
    RoomBubbleTone.OUTGOING -> MaterialTheme.colorScheme.primaryContainer
    RoomBubbleTone.INCOMING -> MaterialTheme.colorScheme.surfaceContainerHigh
}

internal enum class RoomTranslateActionLabel {
    TRANSLATE,
}

internal fun roomTranslateActionLabel(): RoomTranslateActionLabel = RoomTranslateActionLabel.TRANSLATE

@Composable
internal fun roomTranslateActionText(): String = stringResource(
    when (roomTranslateActionLabel()) {
        RoomTranslateActionLabel.TRANSLATE -> R.string.chats_message_action_translate
    },
)

internal fun roomDetailSubtitle(connected: Boolean, permissionLabel: String, disconnectedLabel: String): String =
    if (connected) permissionLabel else disconnectedLabel

internal fun applyRoomLinkTap(messageSelected: Boolean, target: LinkTarget, open: (LinkTarget) -> Unit) {
    if (!messageSelected) open(target)
}

private data class RoomMessageDecodedMedia(
    val mcoImage: MCOImageContent?,
    val meshSeqContents: List<MeshSeqContent>,
    val isPureMeshSeq: Boolean,
    val proseText: String,
    val isPendingMedia: Boolean,
)

private fun resolveRoomMessageMedia(message: RoomMessageDto, prebaked: RoomMessagePrebaked?): RoomMessageDecodedMedia {
    val text = message.text
    if (!message.hasInlineMedia) {
        return RoomMessageDecodedMedia(
            mcoImage = null,
            meshSeqContents = emptyList(),
            isPureMeshSeq = false,
            proseText = text,
            isPendingMedia = false,
        )
    }
    val matchesPrebaked = prebaked != null &&
        prebaked.sourceText == text &&
        prebaked.hasInlineMedia == message.hasInlineMedia
    if (matchesPrebaked) {
        val mcoImage = prebaked.mcoImage
        val parsedMeshSeq = if (mcoImage != null) null else prebaked.parsedMeshSeq
        return RoomMessageDecodedMedia(
            mcoImage = mcoImage,
            meshSeqContents = parsedMeshSeq?.contents.orEmpty(),
            isPureMeshSeq = parsedMeshSeq?.isPureSequenceMessage == true,
            proseText = parsedMeshSeq?.proseText ?: text,
            isPendingMedia = false,
        )
    }
    // Never decode MCOimg or MeshSeq payloads synchronously on Main; RoomConversationViewModel prebakes off-thread.
    val pendingMedia = MCOImageCodec.hasMCOImagePrefix(text) || text.contains(MeshSeqCodec.TEXT_PREFIX)
    return RoomMessageDecodedMedia(
        mcoImage = null,
        meshSeqContents = emptyList(),
        isPureMeshSeq = false,
        proseText = if (pendingMedia) "" else text,
        isPendingMedia = pendingMedia,
    )
}
