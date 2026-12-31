package one.meshcore.chat.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.channel.ChannelService
import one.meshcore.chat.ChannelDeleteFailure
import one.meshcore.chat.ChannelPreviewKey
import one.meshcore.chat.Conversation
import one.meshcore.chat.ConversationListError
import one.meshcore.chat.ConversationListSnapshot
import one.meshcore.chat.ConversationListState
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.MessageStatusEvent
import one.meshcore.chat.ReadStateCounts
import one.meshcore.chat.filtered
import one.meshcore.chat.recomputed
import one.meshcore.chat.reconciledPendingRemovals
import one.meshcore.chat.renderConversationPreviewText
import one.meshcore.chat.shouldRefreshFailedSendIndicators
import one.meshcore.model.MessageDirection
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.room.RoomServerEvent
import one.meshcore.room.shouldRefreshFailedSendIndicators
import one.meshcore.runReportingException

fun ConversationListScreenViewModel.filteredPinned(
    state: ConversationListState,
    unnamedChannelName: (Int) -> String,
): List<Conversation> = state.snapshot.pinned.filtered(state.filter, state.searchText, unnamedChannelName)

fun ConversationListScreenViewModel.filteredOthers(
    state: ConversationListState,
    unnamedChannelName: (Int) -> String,
): List<Conversation> = state.snapshot.others.filtered(state.filter, state.searchText, unnamedChannelName)

fun ConversationListScreenViewModel.previewText(id: Uuid): String? = listState.value.previews[id]

fun ConversationListScreenViewModel.clearError() = listState.update {
    it.copy(errorMessage = null, error = null, channelDeleteFailure = null)
}

fun ConversationListScreenViewModel.clearChannelDeleteFailure() =
    listState.update { it.copy(channelDeleteFailure = null) }

fun ConversationListScreenViewModel.conversationHasFailedSend(id: Uuid): Boolean =
    listState.value.failedSendConversationIDs.contains(id)

fun ConversationListScreenViewModel.shouldRefreshFailedSendIndicators(event: MessageStatusEvent): Boolean =
    event.shouldRefreshFailedSendIndicators(listState.value.failedSendConversationIDs.isNotEmpty())

fun ConversationListScreenViewModel.shouldRefreshFailedSendIndicators(event: RoomServerEvent): Boolean =
    event.shouldRefreshFailedSendIndicators(listState.value.failedSendConversationIDs.isNotEmpty())

suspend fun ConversationListScreenViewModel.setReadState(conversation: Conversation) {
    val committed = reloadMutex.withLock { commitReadState(conversation) }
    if (committed == null) return
    if (committed.markAsRead) clearDeliveredNotifications(committed.conversation)
    updateBadge()
}

private suspend fun ConversationListScreenViewModel.commitReadState(conversation: Conversation): CommittedReadState? {
    val currentStore = store()
    val current = if (currentStore == null) {
        listState.update { setConversationError(it, ConversationListError.ReadStateSaveFailed) }
        null
    } else {
        listState.value.snapshot.all.firstOrNull { it.id == conversation.id }
    }
    if (currentStore == null || current == null) return null
    val markAsRead = current.isUnread
    applyReadState(current, markAsRead)
    var saved = false
    try {
        currentStore.setConversationReadState(current, markAsRead)
        saved = true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        listState.update { setConversationError(it, ConversationListError.ReadStateSaveFailed) }
    } finally {
        if (!saved) restoreReadState(current)
    }
    return if (saved) CommittedReadState(current, markAsRead) else null
}

private data class CommittedReadState(val conversation: Conversation, val markAsRead: Boolean)

private fun ConversationListScreenViewModel.applyReadState(conversation: Conversation, isRead: Boolean) = mutateBuffer(
    conversation,
    contact = { contact ->
        val next = ReadStateCounts(contact.unreadCount, contact.unreadMentionCount).after(isRead)
        contact.copy(
            unreadCount = next.unreadCount,
            unreadMentionCount = next.unreadMentionCount,
            hasUnreadReminder = !isRead,
        )
    },
    channel = { channel ->
        val next = ReadStateCounts(channel.unreadCount, channel.unreadMentionCount).after(isRead)
        channel.copy(
            unreadCount = next.unreadCount,
            unreadMentionCount = next.unreadMentionCount,
            hasUnreadReminder = !isRead,
        )
    },
    room = { room ->
        val next = ReadStateCounts(room.unreadCount, unreadMentionCount = 0).after(isRead)
        room.copy(unreadCount = next.unreadCount, hasUnreadReminder = !isRead)
    },
)

private fun ConversationListScreenViewModel.restoreReadState(original: Conversation) = when (original) {
    is Conversation.Direct -> mutateBuffer(original, contact = { original.contact }, channel = { it }, room = { it })
    is Conversation.Channel -> mutateBuffer(original, contact = { it }, channel = { original.channel }, room = { it })
    is Conversation.Room -> mutateBuffer(original, contact = { it }, channel = { it }, room = { original.room })
}

internal fun ConversationListScreenViewModel.setConversationError(
    current: ConversationListState,
    error: ConversationListError,
): ConversationListState = optionalMessages?.let {
    current.copy(errorMessage = error.resolve(it), error = null)
} ?: current.copy(errorMessage = null, error = error)

internal suspend fun ConversationListScreenViewModel.loadLastMessagePreviews(
    store: ConversationListStore,
    radioID: Uuid,
) {
    val current = listState.value
    val updates = mutableMapOf<Uuid, String?>()
    collectContactPreviews(store, radioID, current.contacts, updates)
    collectChannelPreviews(store, current.channels, updates)
    currentCoroutineContext().ensureActive()
    if (ownsReload(store, radioID) && updates.isNotEmpty()) applyPreviewUpdates(updates)
}

private suspend fun ConversationListScreenViewModel.collectContactPreviews(
    store: ConversationListStore,
    radioID: Uuid,
    contacts: List<ContactDto>,
    updates: MutableMap<Uuid, String?>,
) {
    if (contacts.isEmpty()) return
    val batched = runReportingException(onFailure = { _ -> null }) {
        store.fetchLastContactMessages(
            radioID,
            contacts.map { it.id },
            ConversationListScreenViewModel.CONTACT_PREVIEW_LIMIT,
        )
    } ?: return
    for (contact in contacts) {
        val messages = batched[contact.id]
        val last = messages?.lastOrNull { !isSkippedReaction(it) }
        when {
            last != null -> updates[contact.id] = renderConversationPreviewText(
                message = last,
                mcoImagePreviewLabel = mcoImagePreviewLabel,
                meshSeqPreviewLabel = meshSeqPreviewLabel,
            )
            messages.isNullOrEmpty() -> updates[contact.id] = null
        }
    }
}

private suspend fun ConversationListScreenViewModel.collectChannelPreviews(
    store: ConversationListStore,
    channels: List<ChannelDto>,
    updates: MutableMap<Uuid, String?>,
) {
    if (channels.isEmpty()) return
    val keys = channels.map { ChannelPreviewKey(it.id, it.radioID) }
    val batched = runReportingException(onFailure = { _ -> null }) {
        store.fetchLastChannelMessages(keys, ConversationListScreenViewModel.CHANNEL_PREVIEW_LIMIT)
    } ?: return
    for (channel in channels) {
        val messages = batched[channel.id].orEmpty()
        updates[channel.id] = messages.lastOrNull { !isSkippedReaction(it) }?.let { last ->
            renderConversationPreviewText(
                message = last,
                mcoImagePreviewLabel = mcoImagePreviewLabel,
                meshSeqPreviewLabel = meshSeqPreviewLabel,
            )
        }
    }
}

private fun ConversationListScreenViewModel.snapshotPreviewUpdates(
    snapshot: ConversationListSnapshot,
): Map<Uuid, String?> {
    val updates = LinkedHashMap<Uuid, String?>(snapshot.contacts.size + snapshot.channels.size)
    for (contact in snapshot.contacts) {
        val last = snapshot.lastMessages[contact.id]
        when {
            last != null && !isSkippedReaction(last) -> updates[contact.id] = renderConversationPreviewText(
                message = last,
                mcoImagePreviewLabel = mcoImagePreviewLabel,
                meshSeqPreviewLabel = meshSeqPreviewLabel,
            )
            last == null -> updates[contact.id] = null
        }
    }
    for (channel in snapshot.channels) {
        val last = snapshot.lastMessages[channel.id]
        updates[channel.id] = last?.takeUnless { isSkippedReaction(it) }?.let { message ->
            renderConversationPreviewText(
                message = message,
                mcoImagePreviewLabel = mcoImagePreviewLabel,
                meshSeqPreviewLabel = meshSeqPreviewLabel,
            )
        }
    }
    return updates
}

private fun Map<Uuid, String>.applyingPreviewUpdates(updates: Map<Uuid, String?>): Map<Uuid, String> {
    if (updates.isEmpty()) return this
    val previews = toMutableMap()
    for ((id, text) in updates) {
        if (text == null) previews.remove(id) else previews[id] = text
    }
    return previews
}

private fun ConversationListScreenViewModel.applyPreviewUpdates(updates: Map<Uuid, String?>) {
    listState.update { state ->
        state.copy(previews = state.previews.applyingPreviewUpdates(updates))
    }
}

private fun ConversationListScreenViewModel.isSkippedReaction(message: MessageDto): Boolean {
    if (message.direction != MessageDirection.OUTGOING) return false
    if (message.status.hasFailed) return false
    return isReaction(message)
}

suspend fun ConversationListScreenViewModel.refreshFailedSendIndicators() {
    val generation = failedSendRefreshGeneration.updateAndGet { it + 1L }
    val currentStore = store()
    val radioID = radioId()
    if (currentStore == null || radioID == null) {
        listState.update { it.copy(failedSendConversationIDs = emptySet()) }
        return
    }
    val ids: Set<Uuid>? = runReportingException(onFailure = { _ -> null }) {
        currentStore.fetchFailedSendConversationKeys(radioID).allIDs
    }
    if (ids != null && generation == failedSendRefreshGeneration.value) {
        listState.update { it.copy(failedSendConversationIDs = ids) }
    }
}

suspend fun ConversationListScreenViewModel.reload() = reloadMutex.withLock {
    val currentStore = store()
    val radioID = radioId()
    observedRadioId.value = radioID
    if (currentStore == null || radioID == null) {
        loadedRadioID = null
        listState.update {
            it.copy(
                contacts = emptyList(),
                retainingDirectContactIDs = null,
                channels = emptyList(),
                rooms = emptyList(),
                previews = emptyMap(),
                pendingRemovalIds = emptySet(),
                deletingIds = emptySet(),
                failedSendConversationIDs = emptySet(),
                isLoading = false,
                hasLoadedOnce = true,
            ).recomputed()
        }
        return@withLock
    }
    listState.update { it.copy(isLoading = true, errorMessage = null, error = null) }
    try {
        var snapshotError: ConversationListError? = null
        val snapshot: ConversationListSnapshot? = runReportingException(
            onFailure = { error ->
                snapshotError = ConversationListError.LoadFailed(error)
                null
            },
        ) { currentStore.fetchConversationListSnapshot(radioID) }
        when {
            snapshot != null -> commitSnapshot(currentStore, radioID, snapshot)
            snapshotError != null -> commitSnapshotFailure(currentStore, radioID, snapshotError)
            else -> reloadFromQueries(currentStore, radioID)
        }
    } finally {
        listState.update { it.copy(isLoading = false) }
    }
}

private suspend fun ConversationListScreenViewModel.commitSnapshot(
    currentStore: ConversationListStore,
    radioID: Uuid,
    snapshot: ConversationListSnapshot,
): Boolean {
    val contactIDs: Set<Uuid>? = runReportingException(onFailure = { _ -> null }) {
        currentStore.fetchContactIDs(radioID)
    }
    val previewUpdates = snapshotPreviewUpdates(snapshot)
    currentCoroutineContext().ensureActive()
    if (!ownsReload(currentStore, radioID)) return false
    val keepPreviousRows = loadedRadioID == radioID
    loadedRadioID = radioID
    listState.update { previous ->
        val current = previous.rowsForRadio(keepPreviousRows)
        current.copy(
            contacts = snapshot.contacts,
            channels = snapshot.channels,
            rooms = snapshot.rooms,
            previews = current.previews.applyingPreviewUpdates(previewUpdates),
            retainingDirectContactIDs = contactIDs,
            failedSendConversationIDs = snapshot.failedSendKeys.allIDs,
            isLoading = false,
            hasLoadedOnce = true,
            errorMessage = null,
            error = null,
        ).reconciledPendingRemovals().recomputed()
    }
    return true
}

private suspend fun ConversationListScreenViewModel.commitSnapshotFailure(
    currentStore: ConversationListStore,
    radioID: Uuid,
    loadError: ConversationListError,
) {
    currentCoroutineContext().ensureActive()
    if (!ownsReload(currentStore, radioID)) return
    val keepPreviousRows = loadedRadioID == radioID
    loadedRadioID = radioID
    listState.update { previous ->
        val base = previous.rowsForRadio(keepPreviousRows).copy(
            isLoading = false,
            hasLoadedOnce = true,
        ).reconciledPendingRemovals().recomputed()
        setConversationError(base, loadError)
    }
}

private suspend fun ConversationListScreenViewModel.reloadFromQueries(
    currentStore: ConversationListStore,
    radioID: Uuid,
) {
    var loadError: ConversationListError? = null
    val fetchedContacts: List<ContactDto>? = runReportingException(
        onFailure = { error ->
            loadError = ConversationListError.LoadFailed(error)
            null
        },
    ) { currentStore.fetchConversationContacts(radioID) }
    val fetchedChannels: List<ChannelDto>? = runReportingException(onFailure = { _ -> null }) {
        currentStore.fetchChannels(radioID)
    }
    val fetchedRooms = fetchRoomRows(currentStore, radioID)
    val contactIDs: Set<Uuid>? = runReportingException(onFailure = { _ -> null }) {
        currentStore.fetchContactIDs(radioID)
    }
    val failedSendIds = fetchFailedSendIds(currentStore, radioID, fetchedChannels).orEmpty()

    currentCoroutineContext().ensureActive()
    if (!ownsReload(currentStore, radioID)) return
    val keepPreviousRows = loadedRadioID == radioID
    loadedRadioID = radioID
    listState.update { previous ->
        val current = previous.rowsForRadio(keepPreviousRows)
        val base = current.copy(
            contacts = fetchedContacts ?: current.contacts,
            channels = fetchedChannels ?: current.channels,
            rooms = fetchedRooms ?: current.rooms,
            retainingDirectContactIDs = contactIDs,
            failedSendConversationIDs = failedSendIds,
            isLoading = false,
            hasLoadedOnce = true,
        ).reconciledPendingRemovals().recomputed()
        loadError?.let { setConversationError(base, it) }
            ?: base.copy(errorMessage = null, error = null)
    }

    if (ownsReload(currentStore, radioID)) loadLastMessagePreviews(currentStore, radioID)
}

internal suspend fun ConversationListScreenViewModel.applyObservedSnapshot(
    currentStore: ConversationListStore,
    radioID: Uuid,
    snapshot: ConversationListSnapshot,
) {
    val conversationsToPrewarm: List<Conversation>? = reloadMutex.withLock {
        if (!commitSnapshot(currentStore, radioID, snapshot)) return@withLock null
        if (ownsReload(currentStore, radioID)) listState.value.snapshot.all else null
    }
    if (conversationsToPrewarm != null && ownsReload(currentStore, radioID)) {
        prewarmConversationPreviews(conversationsToPrewarm)
    }
}

internal suspend fun ConversationListScreenViewModel.applyObservedConversations(
    currentStore: ConversationListStore,
    radioID: Uuid,
    fetchedContacts: List<ContactDto>,
    fetchedChannels: List<ChannelDto>,
    fetchedRooms: List<RoomMembershipDto>,
) {
    val conversationsToPrewarm: List<Conversation>? = reloadMutex.withLock {
        if (!ownsReload(currentStore, radioID)) return@withLock null
        val keepPreviousRows = loadedRadioID == radioID
        val contactIDs: Set<Uuid>? = runReportingException(onFailure = { _ -> null }) {
            currentStore.fetchContactIDs(radioID)
        }
        val failedSendIds = fetchFailedSendIds(currentStore, radioID, fetchedChannels).orEmpty()
        currentCoroutineContext().ensureActive()
        if (!ownsReload(currentStore, radioID)) return@withLock null
        loadedRadioID = radioID
        listState.update { previous ->
            previous.rowsForRadio(keepPreviousRows).copy(
                contacts = fetchedContacts,
                channels = fetchedChannels,
                rooms = fetchedRooms,
                retainingDirectContactIDs = contactIDs,
                failedSendConversationIDs = failedSendIds,
                isLoading = false,
                hasLoadedOnce = true,
                errorMessage = null,
                error = null,
            ).reconciledPendingRemovals().recomputed()
        }
        if (ownsReload(currentStore, radioID)) {
            loadLastMessagePreviews(currentStore, radioID)
            listState.value.snapshot.all
        } else {
            null
        }
    }
    if (conversationsToPrewarm != null && ownsReload(currentStore, radioID)) {
        prewarmConversationPreviews(conversationsToPrewarm)
    }
}

private suspend fun fetchRoomRows(store: ConversationListStore, radioID: Uuid) =
    runReportingException(onFailure = { _ -> null }) { store.fetchRoomMemberships(radioID) }

private suspend fun fetchFailedSendIds(
    store: ConversationListStore,
    radioID: Uuid,
    channels: List<ChannelDto>?,
): Set<Uuid>? = runReportingException(onFailure = { _ -> null }) {
    store.fetchFailedSendConversationKeys(radioID, channels).allIDs
}

private fun ConversationListState.rowsForRadio(keepPreviousRows: Boolean): ConversationListState =
    if (keepPreviousRows) {
        this
    } else {
        copy(
            contacts = emptyList(),
            channels = emptyList(),
            rooms = emptyList(),
            previews = emptyMap(),
            pendingRemovalIds = emptySet(),
            deletingIds = emptySet(),
            channelDeleteFailure = null,
        )
    }

suspend fun ConversationListScreenViewModel.setNotificationLevel(
    conversation: Conversation,
    level: NotificationLevel,
) {
    val currentStore = store() ?: return
    if (!isReadyNow()) return
    val originalLevel = conversation.notificationLevel

    applyNotificationLevel(conversation, level)
    try {
        when (conversation) {
            is Conversation.Direct -> currentStore.setContactMuted(conversation.id, level == NotificationLevel.MUTED)
            is Conversation.Channel -> currentStore.setChannelNotificationLevel(conversation.id, level)
            is Conversation.Room -> currentStore.setSessionNotificationLevel(conversation.id, level)
        }
        updateBadge()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        applyNotificationLevel(conversation, originalLevel)
    }
}

suspend fun ConversationListScreenViewModel.toggleMute(conversation: Conversation) {
    val current = listState.value.snapshot.all.firstOrNull { it.id == conversation.id } ?: conversation
    val newLevel = if (current.isMuted) NotificationLevel.ALL else NotificationLevel.MUTED
    setNotificationLevel(current, newLevel)
}

suspend fun ConversationListScreenViewModel.toggleMentionsOnly(conversation: Conversation) {
    val current = listState.value.snapshot.all.firstOrNull { it.id == conversation.id } ?: return
    if (current !is Conversation.Channel) return
    val newLevel = if (current.notificationLevel == NotificationLevel.MENTIONS_ONLY) {
        NotificationLevel.ALL
    } else {
        NotificationLevel.MENTIONS_ONLY
    }
    setNotificationLevel(current, newLevel)
}

suspend fun ConversationListScreenViewModel.togglePinned(conversation: Conversation) = reloadMutex.withLock {
    val currentStore = store() ?: run {
        listState.update { setConversationError(it, ConversationListError.PinSaveFailed) }
        return@withLock
    }
    val current = listState.value.snapshot.all.firstOrNull { it.id == conversation.id } ?: return@withLock
    val original = current.isPinned
    val next = !original

    applyPinned(current, next)
    var saved = false
    try {
        when (current) {
            is Conversation.Direct -> currentStore.setContactPinned(current.id, next)
            is Conversation.Channel -> currentStore.setChannelPinned(current.id, next)
            is Conversation.Room -> currentStore.setSessionPinned(current.id, next)
        }
        saved = true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        listState.update { setConversationError(it, ConversationListError.PinSaveFailed) }
    } finally {
        if (!saved) applyPinned(current, original)
    }
}

private fun ConversationListScreenViewModel.applyNotificationLevel(
    conversation: Conversation,
    level: NotificationLevel,
) {
    val muted = level == NotificationLevel.MUTED
    mutateBuffer(
        conversation,
        contact = { it.copy(isMuted = muted) },
        channel = { it.copy(notificationLevel = level) },
        room = { it.copy(notificationLevel = level) },
    )
}

private fun ConversationListScreenViewModel.applyPinned(conversation: Conversation, isPinned: Boolean) = mutateBuffer(
    conversation,
    contact = { it.copy(isPinned = isPinned) },
    channel = { it.copy(isPinned = isPinned) },
    room = { it.copy(isPinned = isPinned) },
)

internal inline fun ConversationListScreenViewModel.mutateBuffer(
    conversation: Conversation,
    contact: (ContactDto) -> ContactDto,
    channel: (ChannelDto) -> ChannelDto,
    room: (RoomMembershipDto) -> RoomMembershipDto,
) = listState.update { current ->
    val id = conversation.id
    when (conversation) {
        is Conversation.Direct -> current.copy(contacts = current.contacts.replacingContact(id, contact))
        is Conversation.Channel -> current.copy(channels = current.channels.replacingChannel(id, channel))
        is Conversation.Room -> current.copy(rooms = current.rooms.replacingRoom(id, room))
    }.recomputed()
}

private inline fun List<ContactDto>.replacingContact(
    id: Uuid,
    transform: (ContactDto) -> ContactDto,
): List<ContactDto> = map { if (it.id == id) transform(it) else it }

private inline fun List<ChannelDto>.replacingChannel(
    id: Uuid,
    transform: (ChannelDto) -> ChannelDto,
): List<ChannelDto> = map { if (it.id == id) transform(it) else it }

private inline fun List<RoomMembershipDto>.replacingRoom(
    id: Uuid,
    transform: (RoomMembershipDto) -> RoomMembershipDto,
): List<RoomMembershipDto> = map { if (it.id == id) transform(it) else it }

suspend fun ConversationListScreenViewModel.deleteConversation(conversation: Conversation): Boolean =
    when (conversation) {
        is Conversation.Direct -> deleteDirect(conversation)
        is Conversation.Channel, is Conversation.Room -> deleteViaRadio(conversation)
    }

@Suppress("TooGenericExceptionCaught")
private suspend fun ConversationListScreenViewModel.deleteDirect(conversation: Conversation.Direct): Boolean {
    val currentStore = storeOrReportDisconnected() ?: return false
    if (listState.value.isDeletePending(conversation.id)) return false
    removeConversation(conversation)
    var cleared = false
    try {
        currentStore.clearDirectConversation(conversation.id)
        cleared = true
        confirmDirectRemoval(conversation.id)
        updateBadge()
        reload()
        return true
    } catch (cancelled: CancellationException) {
        if (!cleared) {
            restoreConversation(conversation)
        } else {
            confirmDirectRemoval(conversation.id)
        }
        throw cancelled
    } catch (error: Exception) {
        restoreConversation(conversation)
        listState.update { setConversationError(it, ConversationListError.DeleteFailed(error)) }
        return false
    }
}

@Suppress("TooGenericExceptionCaught")
private suspend fun ConversationListScreenViewModel.deleteViaRadio(conversation: Conversation): Boolean {
    val requiresRadio = conversation !is Conversation.Channel || conversation.channel.isSlotted
    val currentStore = if (requiresRadio) {
        storeOrReportDisconnected() ?: return false
    } else {
        store() ?: run {
            listState.update { setConversationError(it, ConversationListError.ServicesUnavailable) }
            return false
        }
    }
    if (listState.value.isDeletePending(conversation.id)) return false
    val radioAction = radioDeleteAction(conversation, currentStore) ?: return false
    listState.update { it.copy(deletingIds = it.deletingIds + conversation.id) }
    var failure: ConversationListError? = null
    var removed = false
    try {
        val completed = withTimeoutOrNull(ConversationListScreenViewModel.RADIO_DELETE_TIMEOUT_MS) {
            radioAction()
            true
        } ?: false
        if (completed) {
            if (conversation is Conversation.Room) {
                clearDeliveredNotifications(conversation)
                updateBadge()
            }
            removeConversationShortcut(conversation)
            removeConversation(conversation)
            removed = true
        } else {
            failure = ConversationListError.DeleteTimedOut
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        failure = ConversationListError.DeleteFailed(error)
    } finally {
        listState.update { it.copy(deletingIds = it.deletingIds - conversation.id) }
    }
    reload()
    failure?.let { error ->
        listState.update { current ->
            when (conversation) {
                is Conversation.Channel -> {
                    val message = optionalMessages?.let { error.resolve(it) }.orEmpty()
                    current.copy(
                        channelDeleteFailure = ChannelDeleteFailure(
                            channel = conversation.channel,
                            message = message,
                            error = error,
                        ),
                    )
                }
                else -> setConversationError(current, error)
            }
        }
    }
    return removed
}

private fun ConversationListScreenViewModel.storeOrReportDisconnected(): ConversationListStore? {
    val currentStore = store()
    if (currentStore == null || !isReadyNow()) {
        listState.update { setConversationError(it, ConversationListError.NotConnectedToDelete) }
        return null
    }
    return currentStore
}

private suspend fun ConversationListScreenViewModel.radioDeleteAction(
    conversation: Conversation,
    store: ConversationListStore,
): (suspend () -> Unit)? = when (conversation) {
    is Conversation.Channel -> {
        val service = channelService()
            ?: if (!conversation.channel.isSlotted) offlineChannelService?.invoke() else null
        if (service != null) {
            suspend { deleteChannelOnRadio(service, conversation.channel) }
        } else {
            listState.update { setConversationError(it, ConversationListError.ServicesUnavailable) }
            null
        }
    }
    is Conversation.Room -> suspend { store.leaveRoom(conversation.room) }
    is Conversation.Direct -> suspend { }
}

private suspend fun ConversationListScreenViewModel.deleteChannelOnRadio(
    service: ChannelService,
    channel: ChannelDto,
) {
    service.deleteChannel(channel.radioID, channel.id)
    clearChannelNotifications(channel.id, channel.radioID)
}

internal fun ConversationListScreenViewModel.removeConversation(conversation: Conversation) = listState.update {
    it.copy(
        pendingRemovalIds = it.pendingRemovalIds + conversation.id,
        contacts = it.contacts.filterNot { item -> item.id == conversation.id },
        channels = it.channels.filterNot { item -> item.id == conversation.id },
        rooms = it.rooms.filterNot { item -> item.id == conversation.id },
    ).recomputed()
}

internal fun ConversationListScreenViewModel.restoreConversation(conversation: Conversation) =
    listState.update { current ->
        val restored = when (conversation) {
            is Conversation.Direct ->
                if (current.contacts.none { it.id == conversation.id }) {
                    current.copy(contacts = current.contacts + conversation.contact)
                } else {
                    current
                }
            is Conversation.Channel ->
                if (current.channels.none { it.id == conversation.id }) {
                    current.copy(channels = current.channels + conversation.channel)
                } else {
                    current
                }
            is Conversation.Room ->
                if (current.rooms.none { it.id == conversation.id }) {
                    current.copy(rooms = current.rooms + conversation.room)
                } else {
                    current
                }
        }
        restored.copy(pendingRemovalIds = restored.pendingRemovalIds - conversation.id).recomputed()
    }

internal fun ConversationListScreenViewModel.confirmDirectRemoval(contactID: Uuid) = listState.update { current ->
    current.copy(
        pendingRemovalIds = current.pendingRemovalIds - contactID,
        contacts = current.contacts.filterNot { it.id == contactID },
    ).recomputed()
}

internal suspend fun collectConversationListInvalidations(
    invalidations: Flow<Unit>,
    reload: suspend () -> Unit,
    prewarm: suspend () -> Unit,
) {
    invalidations.collect {
        try {
            reload()
            prewarm()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }
}
