package one.meshcore.navigation

import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ChatConstants
import one.meshcore.chat.ChatScrollDeliveryMode
import one.meshcore.chat.ChatScrollRequest
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.displayName
import one.meshcore.crypto.sha256
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toLowercaseHex
import one.meshcore.model.toUppercaseHex
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.ConversationTarget

fun NavigationCoordinator.openDirectNotification(open: NotificationConversationOpen): Boolean {
    val direct = ConversationKey(open.conversationKey).target() as? ConversationTarget.Direct ?: return false
    navigateToChat(
        contact = ContactRef.ById(direct.contactID),
        scrollToMessageId = open.messageId?.let(Uuid::parseOrNull),
    )
    return true
}

fun NavigationCoordinator.navigateToChat(
    contact: ContactRef,
    scrollToMessageId: Uuid? = null,
    displayTitle: String? = null,
    deliveryMode: ChatScrollDeliveryMode = ChatScrollDeliveryMode.EDGE_FALLBACK,
    highlightTokens: List<String> = emptyList(),
) {
    openChatRoute(
        ChatRoute.Direct(contact, displayTitle = displayTitle),
        scrollToMessageId = scrollToMessageId,
        deliveryMode = deliveryMode,
        highlightTokens = highlightTokens,
    )
}

fun NavigationCoordinator.navigateToChat(
    contactId: Uuid,
    scrollToMessageId: Uuid? = null,
    displayTitle: String? = null,
    deliveryMode: ChatScrollDeliveryMode = ChatScrollDeliveryMode.EDGE_FALLBACK,
    highlightTokens: List<String> = emptyList(),
) = navigateToChat(
    contact = ContactRef.ById(contactId),
    scrollToMessageId = scrollToMessageId,
    displayTitle = displayTitle,
    deliveryMode = deliveryMode,
    highlightTokens = highlightTokens,
)

fun NavigationCoordinator.navigateToNewChat(contact: ContactRef, displayTitle: String? = null) {
    openChatRoute(ChatRoute.Direct(contact, displayTitle = displayTitle), scrollToMessageId = null)
}

fun NavigationCoordinator.navigateToNewChat(contactId: Uuid, displayTitle: String? = null) =
    navigateToNewChat(contact = ContactRef.ById(contactId), displayTitle = displayTitle)

fun NavigationCoordinator.navigateToChannel(
    channel: ChannelRef,
    scrollToMessageId: Uuid? = null,
    displayTitle: String? = null,
    deliveryMode: ChatScrollDeliveryMode = ChatScrollDeliveryMode.EDGE_FALLBACK,
    highlightTokens: List<String> = emptyList(),
) {
    openChatRoute(
        ChatRoute.Channel(channel, displayTitle = displayTitle),
        scrollToMessageId = scrollToMessageId,
        deliveryMode = deliveryMode,
        highlightTokens = highlightTokens,
    )
}

fun NavigationCoordinator.navigateToChannel(
    channelId: Uuid,
    scrollToMessageId: Uuid? = null,
    displayTitle: String? = null,
    deliveryMode: ChatScrollDeliveryMode = ChatScrollDeliveryMode.EDGE_FALLBACK,
    highlightTokens: List<String> = emptyList(),
) = navigateToChannel(
    channel = ChannelRef.ById(channelId),
    scrollToMessageId = scrollToMessageId,
    displayTitle = displayTitle,
    deliveryMode = deliveryMode,
    highlightTokens = highlightTokens,
)

fun NavigationCoordinator.navigateToRoom(
    sessionId: String,
    displayTitle: String? = null,
    isConnected: Boolean = true,
    scrollToMessageId: Uuid? = null,
    allowDisconnectedHistory: Boolean = false,
    highlightTokens: List<String> = emptyList(),
) {
    if (!isConnected && !allowDisconnectedHistory) {
        replaceConversationIntents()
        setSelectedTab(AppTab.CHATS)
        presentDisconnectedRoom(sessionId)
        return
    }
    openChatRoute(
        ChatRoute.Room(sessionId, displayTitle = displayTitle, isConnected = isConnected),
        scrollToMessageId = scrollToMessageId,
        deliveryMode = ChatScrollDeliveryMode.EDGE_FALLBACK,
        highlightTokens = highlightTokens,
    )
}

fun NavigationCoordinator.clearChatRouteIfMatching(matches: (ChatRoute) -> Boolean) {
    val current = chatsSelectedRoute.value ?: return
    if (matches(current)) pop(AppTab.CHATS)
}

private fun NavigationCoordinator.openChatRoute(
    route: ChatRoute,
    scrollToMessageId: Uuid?,
    deliveryMode: ChatScrollDeliveryMode = ChatScrollDeliveryMode.EDGE_FALLBACK,
    highlightTokens: List<String> = emptyList(),
) {
    replaceConversationIntents()
    pendingScrollState.value = scrollToMessageId?.let {
        ChatScrollRequest(
            requestID = Uuid.random(),
            conversationID = route.conversationId,
            messageID = it,
            deliveryMode = deliveryMode,
            highlightTokens = highlightTokens,
        )
    }
    val key = NavKey.ChatDetail(route)
    dropChatsContactInfoIfPresent()
    val stack = backStackOf(AppTab.CHATS)
    when {
        (stack.lastOrNull() as? NavKey.ChatDetail)?.route?.conversationId == route.conversationId -> {
            updateBackStacks { it + (AppTab.CHATS to (stack.dropLast(1) + key)) }
        }
        stack.isEmpty() -> replaceTop(AppTab.CHATS, key)
        else -> pushChatDetail(key)
    }
    setSelectedTab(AppTab.CHATS)
}

private fun NavigationCoordinator.pushChatDetail(key: NavKey.ChatDetail) {
    val stack = backStackOf(AppTab.CHATS)
    val base = if (stack.size >= NavigationCoordinator.MAX_CHAT_BACK_STACK_DEPTH) {
        stack.drop(stack.size - NavigationCoordinator.MAX_CHAT_BACK_STACK_DEPTH + 1)
    } else {
        stack
    }
    updateBackStacks { it + (AppTab.CHATS to (base + key)) }
}

internal fun NavigationCoordinator.replaceConversationIntents() {
    pendingScrollState.value = null
    removeModal { it is ShellOverlayRoute.RoomAuth }
}

fun NavigationCoordinator.consumePendingScrollRequest(requestID: Uuid): Boolean {
    if (pendingScrollState.value?.requestID != requestID) return false
    pendingScrollState.value = null
    return true
}

fun NavigationCoordinator.clearSelectedContactIfMatching(contact: ContactRef) {
    val nodesStack = backStackOf(AppTab.NODES)
    val newNodes = nodesStack.filterNot { it.matchesContact(contact) }
    if (newNodes.size != nodesStack.size) {
        updateBackStacks { current ->
            if (newNodes.isEmpty()) current - AppTab.NODES else current + (AppTab.NODES to newNodes)
        }
    }

    val chatsStack = backStackOf(AppTab.CHATS)
    val newChats = chatsStack.filterNot { it.matchesContact(contact) }
    if (newChats.size != chatsStack.size) {
        updateBackStacks { current ->
            if (newChats.isEmpty()) current - AppTab.CHATS else current + (AppTab.CHATS to newChats)
        }
    }
}

fun NavigationCoordinator.clearSelectedContactIfMatching(contactId: Uuid) =
    clearSelectedContactIfMatching(ContactRef.ById(contactId))

private fun sameContact(a: ContactRef, b: ContactRef): Boolean = a.routeKey == b.routeKey

private fun NavKey.matchesContact(contact: ContactRef): Boolean = when (this) {
    is NavKey.ContactDetail -> sameContact(this.contact, contact)
    is NavKey.SavedHistory -> sameContact(this.contact, contact)
    else -> false
}

fun NavigationCoordinator.navigateToDiscovery() {
    replaceTop(AppTab.NODES, NavKey.Discovery)
    setSelectedTab(AppTab.NODES)
}

fun NavigationCoordinator.navigateToBlockedContacts() {
    replaceTop(AppTab.NODES, NavKey.BlockedContacts)
    setSelectedTab(AppTab.NODES)
}

fun NavigationCoordinator.navigateToWatchlist() {
    replaceTop(AppTab.NODES, NavKey.Watchlist)
    setSelectedTab(AppTab.NODES)
}

fun NavigationCoordinator.navigateToContacts() {
    popToRoot(AppTab.NODES)
    setSelectedTab(AppTab.NODES)
}

fun NavigationCoordinator.navigateToContactDetail(contact: ContactRef) {
    if (nodesShowingBlocked.value || nodesShowingWatchlist.value) {
        val current = backStackOf(AppTab.NODES).filterNot { it is NavKey.SavedHistory }
        val next = if (current.lastOrNull() is NavKey.ContactDetail) {
            current.dropLast(1) + NavKey.ContactDetail(contact)
        } else {
            current + NavKey.ContactDetail(contact)
        }
        updateBackStacks { it + (AppTab.NODES to next) }
    } else {
        replaceTop(AppTab.NODES, NavKey.ContactDetail(contact))
    }
    setSelectedTab(AppTab.NODES)
}

fun NavigationCoordinator.navigateToContactDetail(contactId: Uuid) = navigateToContactDetail(ContactRef.ById(contactId))

fun NavigationCoordinator.navigateToContactDetailFromChat(contact: ContactRef) {
    val stack = backStackOf(AppTab.CHATS)
    val top = stack.lastOrNull()
    if (top is NavKey.ContactDetail && sameContact(top.contact, contact) && top.fromDirectChat) {
        return
    }
    push(AppTab.CHATS, NavKey.ContactDetail(contact, fromDirectChat = true))
}

fun NavigationCoordinator.navigateToContactDetailFromChat(contactId: Uuid) =
    navigateToContactDetailFromChat(ContactRef.ById(contactId))

fun NavigationCoordinator.showSavedHistory(contact: ContactRef) {
    val tab = selectedTab.value
    val chatTop = backStackOf(AppTab.CHATS).lastOrNull()
    if (tab == AppTab.CHATS && chatTop is NavKey.ContactDetail && chatTop.fromDirectChat) {
        if (sameContact(chatTop.contact, contact)) {
            push(AppTab.CHATS, NavKey.SavedHistory(contact, fromDirectChat = true))
        }
        return
    }
    val nodesStack = backStackOf(AppTab.NODES)
    if (nodesStack.lastOrNull() is NavKey.SavedHistory) return
    if (nodesStack.none { it is NavKey.ContactDetail && sameContact(it.contact, contact) }) {
        push(AppTab.NODES, NavKey.ContactDetail(contact))
    }
    push(AppTab.NODES, NavKey.SavedHistory(contact, fromDirectChat = false))
}

fun NavigationCoordinator.showSavedHistory(contactId: Uuid) = showSavedHistory(ContactRef.ById(contactId))

fun NavigationCoordinator.dismissSavedHistory() {
    val tab = selectedTab.value
    if (backStackOf(tab).lastOrNull() is NavKey.SavedHistory) {
        pop(tab)
    } else if (backStackOf(AppTab.NODES).lastOrNull() is NavKey.SavedHistory) {
        pop(AppTab.NODES)
    }
}

fun NavigationCoordinator.navigateToMap(latitude: Double, longitude: Double) {
    droppedMapPinState.value = MapFocusRequest(latitude, longitude)
    pendingMapFocusState.value = MapFocusRequest(latitude, longitude)
    val fromTab = selectedTab.value
    if (fromTab != AppTab.MAP) {
        mapReturnTabIndex = fromTab.index
        replaceTop(AppTab.MAP, NavKey.MapFocus)
    }
    setSelectedTab(AppTab.MAP)
}

data class NotificationConversationOpen(val conversationKey: String, val messageId: String? = null)

class PendingConversationOpen<T> {
    private var pending: T? = null
    private var sink: ((T) -> Unit)? = null

    fun submit(payload: T) {
        pending = payload
        drainIfReady()
    }

    fun markReady(sink: (T) -> Unit) {
        this.sink = sink
        drainIfReady()
    }

    private fun drainIfReady() {
        val activeSink = sink ?: return
        val payload = pending ?: return
        pending = null
        activeSink(payload)
    }
}

typealias PendingExternalUrl = PendingConversationOpen<String>

sealed interface SendMessageShortcutOutcome {
    data object Queued : SendMessageShortcutOutcome

    data object MustForeground : SendMessageShortcutOutcome

    data object InvalidRecipient : SendMessageShortcutOutcome

    data object MessageTooLong : SendMessageShortcutOutcome
}

data class ShortcutEnqueue(
    val request: MeshCoreDeepLink.SendMessage,
    val radioReady: Boolean,
    val currentRadioId: Uuid?,
    val fetchContact: suspend (Uuid) -> ContactDto?,
    val fetchChannel: suspend (Uuid) -> ChannelDto?,
    val enqueueDm: suspend (ContactDto) -> Unit,
    val enqueueChannel: suspend (ChannelDto) -> Unit,
    val localNodeName: String? = null,
)

suspend fun enqueueSendMessageShortcut(enqueue: ShortcutEnqueue): SendMessageShortcutOutcome {
    if (!enqueue.radioReady || enqueue.currentRadioId == null) return SendMessageShortcutOutcome.MustForeground
    return enqueueShortcutForKind(enqueue)
}

private suspend fun enqueueShortcutForKind(enqueue: ShortcutEnqueue): SendMessageShortcutOutcome {
    val targetId = Uuid.normalized(enqueue.request.targetId)
    return when (enqueue.request.kind) {
        MeshCoreDeepLink.SendMessage.Kind.CONTACT -> enqueueContactShortcut(enqueue, targetId)
        MeshCoreDeepLink.SendMessage.Kind.CHANNEL -> enqueueChannelShortcut(enqueue, targetId)
    }
}

private suspend fun enqueueContactShortcut(enqueue: ShortcutEnqueue, targetId: Uuid): SendMessageShortcutOutcome {
    val contact = enqueue.fetchContact(targetId) ?: return SendMessageShortcutOutcome.InvalidRecipient
    if (contact.typeRawValue != ContactType.CHAT.raw) return SendMessageShortcutOutcome.InvalidRecipient
    if (contact.radioID != enqueue.currentRadioId) return SendMessageShortcutOutcome.MustForeground
    enqueue.enqueueDm(contact)
    return SendMessageShortcutOutcome.Queued
}

private suspend fun enqueueChannelShortcut(enqueue: ShortcutEnqueue, targetId: Uuid): SendMessageShortcutOutcome {
    val channel = enqueue.fetchChannel(targetId) ?: return SendMessageShortcutOutcome.InvalidRecipient
    if (channel.radioID != enqueue.currentRadioId) return SendMessageShortcutOutcome.MustForeground
    if (channel.slotIndex == null) return SendMessageShortcutOutcome.InvalidRecipient
    val budget = channelShortcutBudgetBytes(enqueue.localNodeName)
    if (enqueue.request.text.encodeToByteArray().size > budget) return SendMessageShortcutOutcome.MessageTooLong
    enqueue.enqueueChannel(channel)
    return SendMessageShortcutOutcome.Queued
}

fun isSendMessageRadioReady(state: RadioConnectionState, hasServices: Boolean): Boolean =
    hasServices && state.isConnected

fun sendMessageShortcutDialog(outcome: SendMessageShortcutOutcome): SendMessageShortcutDialog = when (outcome) {
    SendMessageShortcutOutcome.Queued -> SendMessageShortcutDialog.None
    SendMessageShortcutOutcome.MessageTooLong -> SendMessageShortcutDialog.TooLong
    SendMessageShortcutOutcome.InvalidRecipient -> SendMessageShortcutDialog.InvalidRecipient
    SendMessageShortcutOutcome.MustForeground -> SendMessageShortcutDialog.NotConnected
}

internal fun channelShortcutBudgetBytes(nodeName: String?): Int = ChatConstants.maxChannelMessageLength(nodeName)

data class MessageTarget(val id: String, val kind: MessageTargetKind, val displayName: String, val subtitle: String)

fun channelSecretDigestHex(radioId: Uuid, secret: ByteArray): String {
    val radioBytes = radioId.rfc4122Bytes()
    val domain = CHANNEL_DIGEST_DOMAIN.encodeToByteArray()
    val input = ByteArray(domain.size + radioBytes.size + secret.size)
    domain.copyInto(input)
    radioBytes.copyInto(input, destinationOffset = domain.size)
    secret.copyInto(input, destinationOffset = domain.size + radioBytes.size)
    return sha256(input).copyOf(CHANNEL_DIGEST_BYTE_COUNT).toLowercaseHex()
}

fun MessageTarget(dto: ContactDto): MessageTarget = MessageTarget(
    id = formatCompositeId(dto.radioID, MessageTargetKind.CONTACT, dto.publicKey.toLowercaseHex()),
    kind = MessageTargetKind.CONTACT,
    displayName = dto.displayName,
    subtitle = dto.publicKey.copyOf(CONTACT_PUBLIC_KEY_PREFIX_BYTES).toLowercaseHex(),
)

fun MessageTarget(dto: ChannelDto): MessageTarget = MessageTarget(
    id = formatCompositeId(
        dto.radioID,
        MessageTargetKind.CHANNEL,
        channelSecretDigestHex(dto.radioID, dto.secret),
    ),
    kind = MessageTargetKind.CHANNEL,
    displayName = dto.name,
    subtitle = "",
)

fun chatContacts(contacts: List<ContactDto>): List<ContactDto> =
    contacts.filter { it.typeRawValue == ContactType.CHAT.raw && !it.isVirtualLocalCli }

data class SendMessageShortcutSpec(
    val shortcutId: String,
    val displayName: String,
    val kind: MessageTargetKind,
    val rowId: String,
    val url: String,
)

const val MAX_SEND_MESSAGE_SHORTCUTS: Int = 10

const val SEND_MESSAGE_SHORTCUT_ID_PREFIX: String = "send-target-"

fun sendMessageShortcutSpecs(
    contacts: List<ContactDto>,
    channels: List<ChannelDto>,
    maxCount: Int = MAX_SEND_MESSAGE_SHORTCUTS,
): List<SendMessageShortcutSpec> {
    val chat = chatContacts(contacts)
    val slottedChannels = channels.filter { it.isSlotted }
    return buildMessageTargets(chat, slottedChannels).take(maxCount).mapNotNull { target ->
        val rowId = when (target.kind) {
            MessageTargetKind.CONTACT -> chat.firstOrNull { MessageTarget(it).id == target.id }?.id?.value
            MessageTargetKind.CHANNEL -> slottedChannels.firstOrNull { MessageTarget(it).id == target.id }?.id?.value
        } ?: return@mapNotNull null
        SendMessageShortcutSpec(
            shortcutId = SEND_MESSAGE_SHORTCUT_ID_PREFIX + rowId,
            displayName = target.displayName,
            kind = target.kind,
            rowId = rowId,
            url = "meshcore://send?kind=${target.kind.raw}&id=$rowId&name=${target.displayName.encodeSendQuery()}",
        )
    }
}

private fun String.encodeSendQuery(): String = buildString {
    for (byte in this@encodeSendQuery.encodeToByteArray()) {
        val unsigned = byte.toInt() and BYTE_MASK
        val ascii = unsigned.toChar()
        when {
            ascii.isLetterOrDigit() || ascii == '-' || ascii == '_' || ascii == '.' || ascii == '~' -> append(ascii)
            unsigned == SPACE_BYTE -> append("%20")
            else -> append('%').append(byteArrayOf(byte).toUppercaseHex())
        }
    }
}

private const val CHANNEL_DIGEST_BYTE_COUNT = 16
private const val CHANNEL_DIGEST_DOMAIN = "MC1.ChannelEntity.id.v1"
private const val CONTACT_PUBLIC_KEY_PREFIX_BYTES = 6
private const val BYTE_MASK = 0xFF
private const val SPACE_BYTE = 0x20
