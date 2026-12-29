package one.meshcore.chat.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.chat.MessageActionAvailability
import one.meshcore.chat.MessageFragment
import one.meshcore.chat.MessageItem
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.chat.RegionScopeSemantics
import one.meshcore.chat.SendDMViewModel
import one.meshcore.chat.isFloodRouted
import one.meshcore.chat.launchAfterMessageActionsDismiss
import one.meshcore.chat.messageActionsAvailability
import one.meshcore.chat.pathHops
import one.meshcore.chat.pathdetail.MessagePathArrivals
import one.meshcore.chat.pathdetail.PathHopRow
import one.meshcore.chat.pathdetail.PathHopType
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.quickreplies.QuickReplyRouting
import one.meshcore.quickreplies.QuickReplyToken
import one.meshcore.quickreplies.ui.QuickRepliesSettingsSheet
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.meshseq.LocalMeshSeqPlayback
import one.meshcore.ui.rememberReduceMotion
import java.time.Instant

@Composable
fun ScrollToBottomAffordance(
    unreadCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isVisible: Boolean = true,
) {
    val reduceMotion = rememberReduceMotion()
    val spec = if (reduceMotion) {
        snap()
    } else {
        tween<Float>(SCROLL_TO_BOTTOM_ANIM_MS)
    }
    AnimatedVisibility(
        visible = isVisible,
        modifier = modifier,
        enter = if (reduceMotion) {
            fadeIn(spec)
        } else {
            fadeIn(spec) + scaleIn(spec, initialScale = SCROLL_TO_BOTTOM_HIDDEN_SCALE)
        },
        exit = if (reduceMotion) {
            fadeOut(spec)
        } else {
            fadeOut(spec) + scaleOut(spec, targetScale = SCROLL_TO_BOTTOM_HIDDEN_SCALE)
        },
    ) {
        val label = stringResource(R.string.chats_scroll_button_scroll_to_bottom_accessibility_label)
        val value =
            stringResource(R.string.chats_scroll_button_scroll_to_bottom_accessibility_value, unreadCount)
        val overflow = stringResource(R.string.chats_scroll_button_badge_overflow)
        BadgedBox(
            modifier = Modifier.semantics {
                contentDescription = label
                if (unreadCount > 0) stateDescription = value
            },
            badge = {
                if (unreadCount > 0) {
                    Badge { Text(if (unreadCount > BADGE_MAX) overflow else unreadCount.toString()) }
                }
            },
        ) {
            FilledTonalIconButton(onClick = onClick) {
                Icon(
                    painter = painterResource(AppIcons.ExpandMore),
                    contentDescription = label,
                )
            }
        }
    }
}

@Composable
fun ThreadErrorBanner(message: String, onDismiss: () -> Unit) {
    val hint = stringResource(R.string.chats_error_banner_dismiss_accessibility_hint)
    val closeLabel = stringResource(R.string.android_localizable_common_close)
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .semantics {
                contentDescription = message
                stateDescription = hint
            },
        shape = MaterialTheme.shapes.medium,
        color = colors.errorContainer,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(AppIcons.Warning),
                contentDescription = null,
                tint = colors.onErrorContainer,
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onDismiss) {
                Icon(
                    painter = painterResource(AppIcons.Close),
                    contentDescription = closeLabel,
                    tint = colors.onErrorContainer,
                )
            }
        }
    }
}

private const val BADGE_MAX = 99

internal const val SCROLL_TO_BOTTOM_ANIM_MS = 200

internal const val SCROLL_TO_BOTTOM_HIDDEN_SCALE = 0.5f

internal data class ReactionDetailsRequest(val item: MessageItem, val initialEmoji: String? = null)

internal class ThreadOverlayState {
    var selected by mutableStateOf<MessageItem?>(null)
    var blockSenderItem by mutableStateOf<MessageItem?>(null)
    var sendDmItem by mutableStateOf<MessageItem?>(null)
    var emojiPickerItem by mutableStateOf<MessageItem?>(null)
    var pathMapDisplay by mutableStateOf<MessagePathPresentation?>(null)
    var reactionsRequest by mutableStateOf<ReactionDetailsRequest?>(null)

    fun select(item: MessageItem?) {
        selected = item
        if (item != null) pathMapDisplay = null
    }
}

@Composable
internal fun ThreadOverlays(
    overlays: ThreadOverlayState,
    selected: MessageItem?,
    clipboardCopy: (String) -> Unit,
    actions: ChatThreadActions,
    dependencies: ChatThreadScreenDependencies,
    youLabel: String,
    errorMessage: String?,
    sendErrorMessage: String?,
    isNetworkOffline: Boolean,
    channel: ChannelDto? = null,
    contact: ContactDto? = null,
) {
    val reactionsRequest = overlays.reactionsRequest
    val reactionStore = dependencies.reactionStore()
    ThreadMessageActionsOverlay(
        overlays = overlays,
        selected = selected,
        clipboardCopy = copyMessage@{ clipboardCopy(it) },
        actions = actions,
        dependencies = dependencies,
        youLabel = youLabel,
        isNetworkOffline = isNetworkOffline,
        channel = channel,
        contact = contact,
    )
    ThreadPathMapOverlay(
        overlays = overlays,
        dependencies = dependencies,
        isNetworkOffline = isNetworkOffline,
    )
    ThreadSendDmOverlay(
        overlays = overlays,
        dependencies = dependencies,
    )
    reactionsRequest?.let { request ->
        ReactionDetailsSheet(
            messageId = request.item.id,
            reactionStore = reactionStore,
            onDismiss = { overlays.reactionsRequest = null },
            initialEmoji = request.initialEmoji,
        )
    }
    ThreadBlockSenderOverlay(
        overlays = overlays,
        dependencies = dependencies,
    )
    overlays.emojiPickerItem?.let { item ->
        val frequentEmojis = dependencies.frequentEmojisFlow?.collectAsStateWithLifecycle()?.value
            ?: dependencies.frequentEmojis
        EmojiPickerSheet(
            loadCatalog = dependencies.loadEmojiCatalog,
            onSelect = { emoji -> dependencies.onReact(item, emoji) },
            frequent = frequentEmojis,
            onDismiss = { overlays.emojiPickerItem = null },
        )
    }
    ThreadErrorDialogs(
        errorMessage = errorMessage,
        sendErrorMessage = sendErrorMessage,
        onClearError = actions.onClearError,
        onClearSendError = actions.onClearSendError,
    )
}

private data class ThreadActionCallbackInputs(
    val item: MessageItem,
    val actions: ChatThreadActions,
    val overlayScope: CoroutineScope,
    val inlinePathDisplay: () -> MessagePathPresentation?,
    val loadInlinePath: suspend () -> MessagePathPresentation,
    val onSelectedChange: (MessageItem?) -> Unit,
    val onBlockSenderItemChange: (MessageItem?) -> Unit,
    val onSendDmItemChange: (MessageItem?) -> Unit,
    val onPathMapDisplayChange: (MessagePathPresentation?) -> Unit,
)

private data class ThreadMessageActionCallbacks(
    val onReply: (() -> Unit)?,
    val onSendAgain: (() -> Unit)?,
    val onBlockSender: (() -> Unit)?,
    val onSendDm: (() -> Unit)?,
    val onOpenPathMap: ((Uuid?) -> Unit)?,
)

private fun threadMessageActionCallbacks(
    availability: MessageActionAvailability,
    inputs: ThreadActionCallbackInputs,
): ThreadMessageActionCallbacks {
    val direct = directMessageActionCallbacks(availability, inputs)
    val path = pathMessageActionCallbacks(availability, inputs)
    return direct.copy(onOpenPathMap = path.onOpenPathMap)
}

private fun directMessageActionCallbacks(
    availability: MessageActionAvailability,
    inputs: ThreadActionCallbackInputs,
): ThreadMessageActionCallbacks {
    val item = inputs.item
    return ThreadMessageActionCallbacks(
        onReply = if (availability.canReply) {
            {
                inputs.actions.onReply(item.id)
                inputs.onSelectedChange(null)
            }
        } else {
            null
        },
        onSendAgain = if (availability.canSendAgain) {
            {
                inputs.actions.onSendAgain(item.id)
                inputs.onSelectedChange(null)
            }
        } else {
            null
        },
        onBlockSender = if (availability.canBlockSender) {
            {
                inputs.onSelectedChange(null)
                inputs.overlayScope.launchAfterMessageActionsDismiss { inputs.onBlockSenderItemChange(item) }
            }
        } else {
            null
        },
        onSendDm = if (availability.canSendDM) {
            {
                inputs.onSelectedChange(null)
                inputs.overlayScope.launchAfterMessageActionsDismiss { inputs.onSendDmItemChange(item) }
            }
        } else {
            null
        },
        onOpenPathMap = null,
    )
}

private fun pathMessageActionCallbacks(
    availability: MessageActionAvailability,
    inputs: ThreadActionCallbackInputs,
): ThreadMessageActionCallbacks = ThreadMessageActionCallbacks(
    onReply = null,
    onSendAgain = null,
    onBlockSender = null,
    onSendDm = null,
    onOpenPathMap = if (availability.showsPathArrivals) {
        { preferredArrivalID ->
            val snapshot = inputs.inlinePathDisplay()
            inputs.onSelectedChange(null)
            inputs.overlayScope.launchAfterMessageActionsDismiss {
                inputs.onPathMapDisplayChange(
                    (snapshot ?: inputs.loadInlinePath()).copy(initialSelectionID = preferredArrivalID),
                )
            }
        }
    } else {
        null
    },
)

@Composable
internal fun ThreadMessageActionsOverlay(
    overlays: ThreadOverlayState,
    selected: MessageItem?,
    clipboardCopy: (String) -> Unit,
    actions: ChatThreadActions,
    dependencies: ChatThreadScreenDependencies,
    youLabel: String,
    isNetworkOffline: Boolean,
    channel: ChannelDto? = null,
    contact: ContactDto? = null,
) {
    val onSelectedChange: (MessageItem?) -> Unit = overlays::select
    val onBlockSenderItemChange: (MessageItem?) -> Unit = { overlays.blockSenderItem = it }
    val onSendDmItemChange: (MessageItem?) -> Unit = { overlays.sendDmItem = it }
    val onPathMapDisplayChange: (MessagePathPresentation?) -> Unit = { overlays.pathMapDisplay = it }
    val overlayScope = rememberCoroutineScope()
    val unknownHopLabel = stringResource(R.string.chats_path_hop_unknown)
    selected?.let { item ->
        var messageDetails by remember(item.id) { mutableStateOf<MessageDto?>(null) }
        var inlinePathDisplay by remember(item.id) { mutableStateOf<MessagePathPresentation?>(null) }
        var pathDetailsRequested by remember(item.id) { mutableStateOf(false) }
        var extrasLoadFailed by remember(item.id) { mutableStateOf(false) }
        var showQuickRepliesSettings by remember(item.id) { mutableStateOf(false) }
        val quickRepliesStore = dependencies.quickRepliesStore
        val quickRepliesState = quickRepliesStore?.state?.collectAsStateWithLifecycle()?.value
        val isReadOnlyChannel = channel != null && !channel.isSlotted
        val showQuickReplyStrip = !isReadOnlyChannel &&
            !item.envelope.isOutgoing &&
            quickRepliesState?.messageReplyTemplates?.isNotEmpty() == true
        val needsHopNames = showQuickReplyStrip &&
            quickRepliesState.messageReplyTokens.hasHopNameToken()
        LaunchedEffect(item.id, item.actionAvailability.canViewPath) {
            messageDetails = dependencies.fetchMessage(item.id)
        }
        val baseAvailability = messageActionsAvailability(item.actionAvailability, messageDetails)
        val availability = if (isReadOnlyChannel) {
            baseAvailability.copy(canReply = false, canSendAgain = false, canReact = false)
        } else {
            baseAvailability
        }
        suspend fun loadInlinePath(): MessagePathPresentation = loadThreadPathPresentation(
            fetches = ThreadPathFetches(
                messageId = item.id,
                fetchMessage = dependencies.fetchMessage,
                fetchRepeats = dependencies.fetchRepeats,
                contactService = dependencies.contactService(),
                contactStore = dependencies.contactStore(),
                radioId = dependencies.radioId(),
                fetchDiscoveredRepeaters = dependencies.fetchDiscoveredRepeaters,
            ),
            place = ThreadPathPlace(
                userLocation = dependencies.userLocation(),
                nodeCoordinate = dependencies.nodeCoordinate(),
                currentLocation = dependencies.locationService()?.currentLocation?.value,
                localNodeName = dependencies.localNodeName(),
                youLabel = youLabel,
                unknownHopLabel = unknownHopLabel,
            ),
        )
        LaunchedEffect(
            item.id,
            pathDetailsRequested,
            needsHopNames,
            availability.showsPathArrivals,
            dependencies.contactStore(),
            dependencies.radioId(),
        ) {
            if ((pathDetailsRequested || needsHopNames) && availability.showsPathArrivals) {
                inlinePathDisplay = loadInlinePath().also { extrasLoadFailed = it.extrasLoadFailed }
            }
        }
        if (extrasLoadFailed) {
            ThreadErrorDialog(
                message = stringResource(R.string.chats_path_extras_load_failed),
                onDismiss = { extrasLoadFailed = false },
                onRetry = {
                    overlayScope.launch {
                        inlinePathDisplay = loadInlinePath().also { extrasLoadFailed = it.extrasLoadFailed }
                    }
                },
            )
        }
        val playbackController = LocalMeshSeqPlayback.current
        val callbacks = threadMessageActionCallbacks(
            availability = availability,
            inputs = ThreadActionCallbackInputs(
                item = item,
                actions = actions,
                overlayScope = overlayScope,
                inlinePathDisplay = { inlinePathDisplay },
                loadInlinePath = { loadInlinePath() },
                onSelectedChange = onSelectedChange,
                onBlockSenderItemChange = onBlockSenderItemChange,
                onSendDmItemChange = onSendDmItemChange,
                onPathMapDisplayChange = onPathMapDisplayChange,
            ),
        )
        val recentEmojis = dependencies.recentEmojisFlow?.collectAsStateWithLifecycle()?.value
            ?: dependencies.recentEmojis
        val activeRegionName = remember(channel, dependencies.defaultFloodScopeName) {
            effectiveConversationRegionName(channel, dependencies.defaultFloodScopeName)
        }
        val wireSenderName = when {
            contact != null -> contact.name
            channel != null -> messageDetails?.senderNodeName
            else -> item.envelope.senderName.takeIf { it.isNotBlank() }
        }
        MessageActionsSheet(
            messageDetails = messageDetails,
            pathPresentation = inlinePathDisplay,
            isNetworkOffline = isNetworkOffline,
            item = item,
            replyWithQuote = dependencies.replyWithQuote,
            onPathDetailsExpand = { pathDetailsRequested = true },
            quickReplyStrip = if (showQuickReplyStrip) {
                { selectedArrivalID ->
                    ThreadQuickReplyStrip(
                        quickRepliesState = quickRepliesState,
                        selectedArrivalId = selectedArrivalID,
                        messageDetails = messageDetails,
                        item = item,
                        inlinePathDisplay = inlinePathDisplay,
                        wireSenderName = wireSenderName,
                        activeRegionName = activeRegionName,
                        dependencies = dependencies,
                        onSelect = { text ->
                            actions.onQuickReply(text)
                            onSelectedChange(null)
                        },
                        onCustomize = { showQuickRepliesSettings = true },
                    )
                }
            } else {
                null
            },
            onCopy = {
                clipboardCopy(rawText(item).ifEmpty { messageDetails?.text.orEmpty() })
            },
            onTranslate = { dependencies.onSheetTranslate(item) },
            translateLabel = stringResource(R.string.chats_message_action_translate),
            onDelete = {
                playbackController?.stopIfMessageMatches(item.id)
                actions.onDelete(item.id)
            },
            onDismiss = { onSelectedChange(null) },
            onReply = callbacks.onReply,
            onSendAgain = callbacks.onSendAgain,
            onBlockSender = callbacks.onBlockSender,
            onSendDm = callbacks.onSendDm,
            onOpenPathMap = callbacks.onOpenPathMap,
            recentEmojis = recentEmojis,
            onReact = if (availability.canReact) {
                { emoji -> dependencies.onReact(item, emoji) }
            } else {
                null
            },
            onOpenEmojiPicker = if (availability.canReact) {
                {
                    overlayScope.launchAfterMessageActionsDismiss {
                        overlays.emojiPickerItem = item
                    }
                }
            } else {
                null
            },
        )
        if (showQuickRepliesSettings && quickRepliesStore != null) {
            QuickRepliesSettingsSheet(
                store = quickRepliesStore,
                onDismiss = { showQuickRepliesSettings = false },
            )
        }
    }
}

private const val SECONDS_TO_MILLIS = 1_000.0

private fun Set<QuickReplyToken>.hasHopNameToken(): Boolean =
    QuickReplyToken.FIRST_HOP_NAME in this || QuickReplyToken.LAST_HOP_NAME in this

@Composable
private fun ThreadQuickReplyStrip(
    quickRepliesState: one.meshcore.quickreplies.QuickRepliesState,
    selectedArrivalId: Uuid?,
    messageDetails: MessageDto?,
    item: MessageItem,
    inlinePathDisplay: MessagePathPresentation?,
    wireSenderName: String?,
    activeRegionName: String?,
    dependencies: ChatThreadScreenDependencies,
    onSelect: (String) -> Unit,
    onCustomize: () -> Unit,
) {
    val arrivals = inlinePathDisplay?.arrivals.orEmpty()
    val selectedArrival = if (arrivals.isNotEmpty()) {
        MessagePathArrivals.selectedArrival(selectedArrivalId, arrivals.map { it.arrival })
    } else {
        null
    }
    val selectedArrivalIndex = if (arrivals.size > 1 && selectedArrival != null) {
        arrivals.indexOfFirst { it.arrival.id == selectedArrival.id }.takeIf { it > 0 }
    } else {
        null
    }
    val arrivalCount = if (arrivals.isNotEmpty()) {
        arrivals.size
    } else {
        messageDetails?.let(MessagePathArrivals::arrivalCount)
    }
    val routing = remember(
        messageDetails,
        item,
        selectedArrival,
        inlinePathDisplay,
        arrivalCount,
        wireSenderName,
    ) {
        buildThreadQuickReplyRouting(
            ThreadQuickReplyInput(
                message = messageDetails,
                item = item,
                selectedArrival = selectedArrival,
                inlinePathDisplay = inlinePathDisplay,
                arrivalCount = arrivalCount,
                wireSenderName = wireSenderName,
            ),
        )
    }
    val regionName = remember(messageDetails, activeRegionName) {
        val messageRegion = messageDetails?.let {
            RegionScopeSemantics.chipLabel(
                RegionScopeSemantics.coalesce(it.regionScope, it.regionScopeMatches),
            )
        }
        messageRegion ?: activeRegionName?.trim()?.takeIf { it.isNotEmpty() }
    }
    val environmentInputs = remember(dependencies, regionName) {
        QuickReplyOverlayEnvironmentInputs(
            isRadioConnected = dependencies.isRadioConnected,
            battery = dependencies.battery,
            batteryOcvArray = dependencies.batteryOcvArray,
            regionName = regionName,
            nodeCoordinate = dependencies.nodeCoordinate,
            locationService = dependencies.locationService(),
        )
    }
    QuickReplyOverlayStrip(
        quickRepliesState = quickRepliesState,
        routing = routing,
        environmentInputs = environmentInputs,
        selectedArrivalIndex = selectedArrivalIndex,
        onSelect = onSelect,
        onCustomize = onCustomize,
    )
}

private data class ThreadQuickReplyInput(
    val message: MessageDto?,
    val item: MessageItem,
    val selectedArrival: one.meshcore.chat.pathdetail.MessagePathArrival?,
    val inlinePathDisplay: MessagePathPresentation?,
    val arrivalCount: Int?,
    val wireSenderName: String?,
)

private fun buildThreadQuickReplyRouting(input: ThreadQuickReplyInput): QuickReplyRouting {
    val message = input.message
    val selectedArrival = input.selectedArrival
    val selectedDisplay = input.inlinePathDisplay?.displayFor(selectedArrival?.id)
    val intermediateHops = selectedDisplay?.rows?.filter { it.type is PathHopType.Intermediate }.orEmpty()
    val isFlood = message?.isFloodRouted == true
    val pathHops = when {
        selectedArrival != null -> selectedArrival.pathHops.map { it.hex }
        message != null -> message.pathHops.map { it.hex }
        else -> emptyList()
    }
    val isZeroHop = when {
        selectedArrival != null -> selectedArrival.isZeroHop
        message != null -> message.pathLength == 0 && pathHops.isEmpty()
        else -> false
    }
    val isPathUnavailable = when {
        !isFlood -> true
        selectedArrival != null -> selectedArrival.isPathUnavailable
        else -> message.pathNodes == null && !isZeroHop
    }
    val receivedEpochMs = when {
        selectedArrival != null -> (selectedArrival.receivedAt * SECONDS_TO_MILLIS).toLong()
        message != null -> (message.createdAt * SECONDS_TO_MILLIS).toLong()
        else -> null
    }
    return QuickReplyRouting(
        senderName = input.wireSenderName ?: input.item.envelope.senderName.takeIf { it.isNotBlank() },
        isFloodRouted = isFlood,
        pathHops = if (isFlood && !isPathUnavailable) pathHops else emptyList(),
        isZeroHop = isFlood && !isPathUnavailable && isZeroHop,
        isPathUnavailable = !isFlood || isPathUnavailable,
        snr = selectedArrival?.snr ?: message?.snr,
        rssi = selectedArrival?.rssi ?: message?.rssi,
        messageReceivedAt = receivedEpochMs?.let(Instant::ofEpochMilli),
        arrivalCount = input.arrivalCount?.takeIf { it > 0 },
        firstHopName = intermediateHops.firstOrNull()?.exactHopName(),
        lastHopName = intermediateHops.lastOrNull()?.exactHopName(),
    )
}

private fun PathHopRow.exactHopName(): String? = takeIf { it.matchKind == NodeNameMatchKind.EXACT }?.nodeName

private fun rawText(item: MessageItem): String = item.content.filterIsInstance<MessageFragment.Text>()
    .joinToString("\n") { it.payload.formattedText?.displayString ?: it.payload.raw }

@Composable
internal fun ThreadPathMapOverlay(
    overlays: ThreadOverlayState,
    dependencies: ChatThreadScreenDependencies,
    isNetworkOffline: Boolean,
) {
    overlays.pathMapDisplay?.let { display ->
        if (shouldPresentPathMap(actionsSheetOpen = overlays.selected != null, display = display.initialDisplay)) {
            MessagePathSheet(
                presentation = display,
                onDismiss = { overlays.pathMapDisplay = null },
                isOffline = isNetworkOffline,
                locationService = dependencies.locationService(),
                mapDisplayPreferences = dependencies.mapDisplayPreferences,
                knownLocation = {
                    dependencies.locationService()?.currentLocation?.value ?: dependencies.nodeCoordinate()
                },
            )
        }
    }
}

@Composable
internal fun ThreadSendDmOverlay(overlays: ThreadOverlayState, dependencies: ChatThreadScreenDependencies) {
    val currentContactService = dependencies.contactService()
    overlays.sendDmItem?.let { item ->
        val radio = dependencies.radioId()
        val senderName = item.envelope.senderName
        if (radio != null && senderName.isNotEmpty()) {
            val sendDmVm = remember(item.id) {
                SendDMViewModel(
                    SendDMViewModel.Dependencies(
                        contactService = dependencies.contactService,
                        contactStore = dependencies.contactStore,
                    ),
                )
            }
            SendDMSheet(
                viewModel = sendDmVm,
                serviceOwner = currentContactService,
                senderName = senderName,
                radioID = radio,
                unverifiedNickname = item.envelope.senderResolution.unverifiedNickname,
                onSelect = { contact ->
                    overlays.sendDmItem = null
                    dependencies.onOpenContactChat(contact.id.value)
                },
                onDismiss = { overlays.sendDmItem = null },
                userLocation = dependencies.userLocation(),
            )
        } else {
            overlays.sendDmItem = null
        }
    }
}

@Composable
internal fun ThreadBlockSenderOverlay(overlays: ThreadOverlayState, dependencies: ChatThreadScreenDependencies) {
    overlays.blockSenderItem?.let { item ->
        val radio = dependencies.radioId()
        val senderName = item.envelope.senderName
        if (radio != null && senderName.isNotEmpty()) {
            BlockSenderSheet(
                senderName = senderName,
                radioID = radio,
                onDismiss = { overlays.blockSenderItem = null },
                userLocation = dependencies.userLocation(),
                onBlocked = dependencies.onChannelSenderBlocked,
            )
        } else {
            overlays.blockSenderItem = null
        }
    }
}

@Composable
internal fun ThreadErrorDialogs(
    errorMessage: String?,
    sendErrorMessage: String?,
    onClearError: () -> Unit,
    onClearSendError: () -> Unit,
) {
    errorMessage?.let { ThreadErrorDialog(message = it, onDismiss = onClearError) }
    sendErrorMessage?.let {
        ThreadErrorDialog(
            message = it,
            onDismiss = onClearSendError,
            dialogTitle = stringResource(R.string.chats_alert_unable_to_send_title),
        )
    }
}
