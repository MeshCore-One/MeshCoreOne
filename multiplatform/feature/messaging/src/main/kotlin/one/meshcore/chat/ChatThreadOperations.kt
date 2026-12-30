package one.meshcore.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import one.meshcore.backup.MessageDto
import one.meshcore.backup.ReactionStatus
import one.meshcore.chat.linkpreview.LinkPreviewData
import one.meshcore.chat.linkpreview.cleanup
import one.meshcore.chat.linkpreview.inlineImageBytes
import one.meshcore.chat.linkpreview.manualFetch
import one.meshcore.chat.linkpreview.onInlineImageLoadFailed
import one.meshcore.chat.linkpreview.previewIconBytes
import one.meshcore.chat.linkpreview.previewImageBytes
import one.meshcore.chat.linkpreview.requestPreviewFetch
import one.meshcore.chat.linkpreview.retryFetch
import one.meshcore.chat.reactions.ReactionParser
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.runExceptionFallback
import one.meshcore.runReportingException
import one.meshcore.suspendRunCatchingException

private const val MAX_REFRESH_WINDOW_MESSAGES = 500

suspend fun ChatThreadViewModel.loadInitial(populateMode: ChatPopulateMode = ChatPopulateMode.REFRESH_WINDOW) {
    loadGeneration += 1u
    val generation = loadGeneration
    completedInitialLoadGeneration = null
    scrollCommand = null
    errorMessage = null
    publish()
    dependencies.activeConversation.setActive(conversationID)
    if (!isCurrentLoad(generation)) return
    val refreshWindow = populateMode == ChatPopulateMode.REFRESH_WINDOW &&
        coordinator.renderState.phase == ChatRenderState.LoadPhase.LOADED &&
        coordinator.messages.isNotEmpty()
    val firstOpen = stageInitialOpen()
    writer?.updateRenderState { it.copy(isLoadingOlder = false) }

    val store = dependencies.store() ?: run {
        if (firstOpen) initialLoadSettled = true
        writer?.markLoaded()
        completedInitialLoadGeneration = generation
        publish()
        return
    }
    var didComplete = false
    try {
        runReportingException<Unit>(
            onFailure = { error ->
                if (!isCurrentLoad(generation)) return@runReportingException
                errorMessage = messages.userFacing(error, messages.loadMessagesFailed)
                if (coordinator.renderState.items.isEmpty()) {
                    writer?.beginLoading()
                }
            },
        ) {
            coordinator.performWindowOperation {
                if (isCurrentLoad(generation)) {
                    applyInitialPage(store, firstOpen, refreshWindow, generation)
                }
            }
        }
        didComplete = true
    } finally {
        settleInitialLoad(generation, firstOpen, didComplete)
    }
    if (isCurrentLoad(generation)) {
        completedInitialLoadGeneration = generation
        publish()
    }
}

internal suspend fun ChatThreadViewModel.applyInitialPage(
    store: ChatThreadStore,
    firstOpen: Boolean,
    refreshWindow: Boolean,
    generation: ULong,
) {
    val readState = store.fetchReadState(conversationID)
        ?: ConversationReadState(unreadCount = dependencies.unreadCount())
    val unread = readState.unreadCount
    if (!isCurrentLoad(generation)) return
    if (firstOpen) {
        openUnreadCount = if (readState.hasUnreadReminder) maxOf(unread, 1) else unread
    }
    val floorLimit = ChatCoordinator.initialPageSize(unread)
    val anchorSortDate = if (refreshWindow) {
        coordinator.messages.takeLast(MAX_REFRESH_WINDOW_MESSAGES).minOfOrNull { it.sortDate }
    } else {
        null
    }
    val window = store.fetchMessageWindow(conversationID, anchorSortDate, floorLimit)
    if (!isCurrentLoad(generation)) return
    val fetched = window.messages
    val unfilteredCount = fetched.size
    val firstCursor = fetched.firstOrNull()?.toPageCursor()
    val lastCursor = fetched.lastOrNull()?.toPageCursor()
    isBufferingTailArrivals = false
    pendingTailArrivals.clear()
    if (firstOpen) {
        dividerMessageID = computeNewMessagesDivider(
            messages = fetched,
            lastReadWatermark = readState.lastReadWatermark,
            unreadCount = unread,
            hasUnreadReminder = readState.hasUnreadReminder,
            isDM = isDM,
            isHiddenReaction = { message, _ -> isHiddenOutgoingReaction(message, { row -> isReactionText(row) }) },
        )
    }
    writer?.updateRenderState {
        it.copy(
            hasMoreMessages = window.hasMore,
            hasNewerMessages = false,
            isLoadingNewer = false,
            oldestCursor = firstCursor,
            newestCursor = lastCursor,
            totalFetchedCount = unfilteredCount,
        )
    }
    writer?.replaceAll(filterOutgoingReactions(fetched))
    rebuildChannelSenderIndex()
    refreshFailedOutgoingReactions(publishIfChanged = false)
    buildItems()
    markConversationRead(store)
}

suspend fun ChatThreadViewModel.loadOlderMessages() {
    val store = dependencies.store() ?: return
    try {
        runReportingException<Unit>(
            onFailure = { error ->
                errorBannerMessage = messages.userFacing(error, messages.loadOlderMessagesFailed)
            },
        ) {
            coordinator.performWindowOperation {
                if (coordinator.renderState.isLoadingOlder ||
                    !coordinator.renderState.hasMoreMessages
                ) {
                    return@performWindowOperation
                }
                writer?.updateRenderState { it.copy(isLoadingOlder = true) }
                publish()
                val cursor = coordinator.renderState.oldestCursor ?: coordinator.messages.firstOrNull()?.toPageCursor()
                val olderPage = if (cursor != null) {
                    fetchPageBefore(store, cursor)
                } else {
                    val rows = fetchPage(store, offset = coordinator.renderState.totalFetchedCount)
                    MessageCursorPage(
                        messages = rows,
                        hasMore = rows.size >= ChatCoordinator.PAGE_SIZE,
                        boundaryCursor = rows.firstOrNull()?.toPageCursor(),
                    )
                }
                val older = olderPage.messages
                val nextOldest = olderPage.boundaryCursor
                    ?: older.firstOrNull()?.toPageCursor()
                    ?: coordinator.renderState.oldestCursor
                val unfilteredCount = older.size
                writer?.updateRenderState { current ->
                    current.copy(
                        hasMoreMessages = if (unfilteredCount < ChatCoordinator.PAGE_SIZE) {
                            false
                        } else {
                            current.hasMoreMessages
                        },
                        oldestCursor = nextOldest,
                        totalFetchedCount = current.totalFetchedCount + unfilteredCount,
                    )
                }

                val filtered = filterOutgoingReactions(older).filterNot { coordinator.messagesByID.containsKey(it.id) }
                writer?.prepend(filtered)
                writer?.replaceMessagesPreservingByID(reorderSameSenderClusters(coordinator.messages))
                rebuildChannelSenderIndex()
                buildItems()
            }
        }
    } finally {
        if (coordinator.renderState.isLoadingOlder) {
            writer?.updateRenderState { it.copy(isLoadingOlder = false) }
        }
        publish()
    }
}

suspend fun ChatThreadViewModel.loadNewerMessages() {
    val store = dependencies.store() ?: return
    val capturedWriter = writer ?: return
    try {
        runReportingException<Unit>(
            onFailure = { error ->
                errorBannerMessage = messages.userFacing(error, messages.loadOlderMessagesFailed)
            },
        ) {
            coordinator.performWindowOperation {
                if (!capturedWriter.isCurrent ||
                    coordinator.renderState.isLoadingNewer ||
                    !coordinator.renderState.hasNewerMessages
                ) {
                    return@performWindowOperation
                }
                val cursor = coordinator.renderState.newestCursor
                    ?: coordinator.messages.lastOrNull()?.toPageCursor()
                    ?: return@performWindowOperation
                writer?.updateRenderState { it.copy(isLoadingNewer = true) }
                publish()
                pendingTailArrivals.clear()
                isBufferingTailArrivals = true
                val newerPage = fetchPageAfter(store, cursor)
                if (!capturedWriter.isCurrent) return@performWindowOperation

                val nextNewest = newerPage.boundaryCursor
                    ?: newerPage.messages.lastOrNull()?.toPageCursor()
                    ?: coordinator.renderState.newestCursor
                val deduped = filterOutgoingReactions(newerPage.messages)
                    .filterNot { coordinator.messagesByID.containsKey(it.id) }
                val reordered = reorderSameSenderClusters(coordinator.messages + deduped)
                writer?.replaceMessagesPreservingByID(reordered)
                val reachesLiveTail = !newerPage.hasMore
                if (!reachesLiveTail) {
                    isBufferingTailArrivals = false
                    pendingTailArrivals.clear()
                }
                writer?.updateRenderState { current ->
                    current.copy(
                        hasNewerMessages = !reachesLiveTail,
                        newestCursor = nextNewest,
                        totalFetchedCount = current.totalFetchedCount + newerPage.messages.size,
                    )
                }
                rebuildChannelSenderIndex()
                buildItems()
                if (reachesLiveTail) {
                    reattachLiveTailWhenBaked(capturedWriter)
                }
            }
        }
    } finally {
        isBufferingTailArrivals = false
        pendingTailArrivals.clear()
        if (coordinator.renderState.isLoadingNewer) {
            writer?.updateRenderState { it.copy(isLoadingNewer = false) }
        }
        publish()
    }
}

internal suspend fun ChatThreadViewModel.reattachLiveTailWhenBaked(capturedWriter: ChatTimelineWriter) {
    while (capturedWriter.isCurrent) {
        coordinator.buildItemsJob?.join()
        if (!capturedWriter.isCurrent) {
            isBufferingTailArrivals = false
            return
        }
        if (pendingTailArrivals.isEmpty()) {
            isBufferingTailArrivals = false
            writer?.updateRenderState { it.copy(hasNewerMessages = false) }
            return
        }
        val batch = pendingTailArrivals.toList()
        pendingTailArrivals.clear()
        val added = filterOutgoingReactions(batch)
            .filterNot { coordinator.messagesByID.containsKey(it.id) }
        if (added.isEmpty()) continue
        val combined = reorderSameSenderClusters(coordinator.messages + added)
        val updatedOldest = listOfNotNull(
            coordinator.renderState.oldestCursor,
            added.map { it.toPageCursor() }.minOrNull(),
        ).minOrNull()
        val updatedNewest = listOfNotNull(
            coordinator.renderState.newestCursor,
            added.map { it.toPageCursor() }.maxOrNull(),
        ).maxOrNull()
        writer?.replaceMessagesPreservingByID(combined)
        writer?.updateRenderState { current ->
            current.copy(
                oldestCursor = updatedOldest,
                newestCursor = updatedNewest,
                totalFetchedCount = current.totalFetchedCount + added.size,
            )
        }
        rebuildChannelSenderIndex()
        buildItems()
    }
}

enum class TimelineJumpOutcome {
    LOADED,
    MESSAGE_NOT_FOUND,
    CANCELLED,
    FAILED,
}

suspend fun ChatThreadViewModel.jumpToMessageForSearch(targetMessageID: Uuid): TimelineJumpOutcome {
    if (coordinator.messagesByID.containsKey(targetMessageID)) {
        if (coordinator.renderState.itemIndexByID.containsKey(targetMessageID)) {
            return TimelineJumpOutcome.LOADED
        }
        coordinator.buildItemsJob?.join()
        if (coordinator.renderState.itemIndexByID.containsKey(targetMessageID)) {
            return TimelineJumpOutcome.LOADED
        }
    }
    val store = dependencies.store() ?: return TimelineJumpOutcome.FAILED
    val capturedWriter = writer ?: return TimelineJumpOutcome.CANCELLED
    val startGeneration = loadGeneration
    var outcome = TimelineJumpOutcome.FAILED
    try {
        coordinator.performWindowOperation {
            if (!capturedWriter.isCurrent || startGeneration != loadGeneration) {
                outcome = TimelineJumpOutcome.CANCELLED
                return@performWindowOperation
            }
            if (coordinator.messagesByID.containsKey(targetMessageID)) {
                if (!coordinator.renderState.itemIndexByID.containsKey(targetMessageID)) {
                    coordinator.buildItemsJob?.join()
                }
                outcome = if (coordinator.renderState.itemIndexByID.containsKey(targetMessageID)) {
                    TimelineJumpOutcome.LOADED
                } else {
                    TimelineJumpOutcome.MESSAGE_NOT_FOUND
                }
                return@performWindowOperation
            }
            val centered = store.fetchCenteredMessageWindow(
                conversation = conversationID,
                targetMessageID = targetMessageID,
                olderCount = ChatCoordinator.CENTERED_WINDOW_HALF_SIZE,
                newerCount = ChatCoordinator.CENTERED_WINDOW_HALF_SIZE,
            )
            if (!capturedWriter.isCurrent || startGeneration != loadGeneration) {
                outcome = TimelineJumpOutcome.CANCELLED
                return@performWindowOperation
            }
            if (centered == null) {
                outcome = TimelineJumpOutcome.MESSAGE_NOT_FOUND
                return@performWindowOperation
            }
            val visible = reorderSameSenderClusters(filterOutgoingReactions(centered.messages))
            if (visible.none { it.id == targetMessageID }) {
                outcome = TimelineJumpOutcome.MESSAGE_NOT_FOUND
                return@performWindowOperation
            }
            dividerMessageID = null
            isBufferingTailArrivals = false
            pendingTailArrivals.clear()
            val nextOldest = centered.oldestCursor ?: centered.messages.firstOrNull()?.toPageCursor()
            val nextNewest = centered.newestCursor ?: centered.messages.lastOrNull()?.toPageCursor()
            writer?.replaceAll(visible)
            writer?.updateRenderState { current ->
                current.copy(
                    hasMoreMessages = centered.hasMoreOlder,
                    hasNewerMessages = centered.hasMoreNewer,
                    isLoadingOlder = false,
                    isLoadingNewer = false,
                    oldestCursor = nextOldest,
                    newestCursor = nextNewest,
                    totalFetchedCount = centered.messages.size,
                )
            }
            rebuildChannelSenderIndex()
            buildItems()
            coordinator.buildItemsJob?.join()
            outcome = when {
                !capturedWriter.isCurrent || startGeneration != loadGeneration -> TimelineJumpOutcome.CANCELLED
                coordinator.renderState.itemIndexByID.containsKey(targetMessageID) -> TimelineJumpOutcome.LOADED
                else -> TimelineJumpOutcome.FAILED
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        outcome = TimelineJumpOutcome.FAILED
    }
    publish()
    return outcome
}

suspend fun ChatThreadViewModel.returnToLiveTail(animated: Boolean = true) {
    val store = dependencies.store()
    if (!coordinator.renderState.hasNewerMessages || store == null) {
        landAtBottom()
        publish()
        return
    }
    val capturedWriter = writer ?: return
    val startGeneration = loadGeneration
    coordinator.performWindowOperation {
        if (!capturedWriter.isCurrent || startGeneration != loadGeneration) return@performWindowOperation
        val window = store.fetchMessageWindow(
            conversation = conversationID,
            anchorSortDate = null,
            floorLimit = ChatCoordinator.PAGE_SIZE,
        )
        if (!capturedWriter.isCurrent || startGeneration != loadGeneration) return@performWindowOperation
        isBufferingTailArrivals = false
        pendingTailArrivals.clear()
        val nextOldest = window.messages.firstOrNull()?.toPageCursor()
        val nextNewest = window.messages.lastOrNull()?.toPageCursor()
        val visible = reorderSameSenderClusters(filterOutgoingReactions(window.messages))
        writer?.replaceAll(visible)
        writer?.updateRenderState { current ->
            current.copy(
                hasMoreMessages = window.hasMore,
                hasNewerMessages = false,
                isLoadingOlder = false,
                isLoadingNewer = false,
                oldestCursor = nextOldest,
                newestCursor = nextNewest,
                totalFetchedCount = window.messages.size,
            )
        }
        rebuildChannelSenderIndex()
        buildItems()
        coordinator.buildItemsJob?.join()
        if (animated) {
            landAtBottom()
        } else {
            isAtBottom = true
            unreadWhileScrolledUp = 0
        }
        publish()
    }
}

internal suspend fun ChatThreadViewModel.fetchPageBefore(
    store: ChatThreadStore,
    cursor: MessagePageCursor,
    limit: Int = ChatCoordinator.PAGE_SIZE,
): MessageCursorPage = when (val key = conversationID.conversation) {
    is ChatConversationID.ConversationKey.Dm ->
        store.fetchDirectMessagesBeforePage(key.contactID, cursor, limit)

    is ChatConversationID.ConversationKey.Channel ->
        store.fetchChannelMessagesBeforePage(conversationID.radioID, key.channelID, cursor, limit)
}

internal suspend fun ChatThreadViewModel.fetchPageAfter(
    store: ChatThreadStore,
    cursor: MessagePageCursor,
    limit: Int = ChatCoordinator.PAGE_SIZE,
): MessageCursorPage = when (val key = conversationID.conversation) {
    is ChatConversationID.ConversationKey.Dm ->
        store.fetchDirectMessagesAfter(key.contactID, cursor, limit)

    is ChatConversationID.ConversationKey.Channel ->
        store.fetchChannelMessagesAfter(conversationID.radioID, key.channelID, cursor, limit)
}

internal suspend fun ChatThreadViewModel.fetchPage(
    store: ChatThreadStore,
    offset: Int,
    limit: Int = ChatCoordinator.PAGE_SIZE,
): List<MessageDto> = when (val key = conversationID.conversation) {
    is ChatConversationID.ConversationKey.Dm ->
        store.fetchDirectMessages(key.contactID, limit, offset)

    is ChatConversationID.ConversationKey.Channel ->
        store.fetchChannelMessages(conversationID.radioID, key.channelID, limit, offset)
}

internal suspend fun ChatThreadViewModel.markConversationRead(store: ChatThreadStore) {
    try {
        store.clearUnread(conversationID)
        store.markConversationMentionsSeen(conversationID).forEach { writer?.applyMentionSeen(it) }
        store.markFailedSendsSeen(conversationID)
        dependencies.onConversationsChanged()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
    }
}

internal suspend fun ChatThreadViewModel.markFailedSendSeenIfCurrent(messageID: Uuid) {
    val store = dependencies.store() ?: return
    val message = store.fetchMessage(messageID) ?: coordinator.messagesByID[messageID] ?: return
    val belongs = when (val key = conversationID.conversation) {
        is ChatConversationID.ConversationKey.Dm -> message.contactID == key.contactID
        is ChatConversationID.ConversationKey.Channel ->
            message.channelID == key.channelID && message.radioID == conversationID.radioID
    }
    if (!belongs) return
    try {
        store.markFailedSendsSeen(conversationID)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
    }
}

internal suspend fun ChatThreadViewModel.markFailedReactionSeenIfCurrent(
    contactID: Uuid?,
    channelID: Uuid?,
    messageID: Uuid,
) {
    val store = dependencies.store() ?: return
    val belongs = when (val key = conversationID.conversation) {
        is ChatConversationID.ConversationKey.Dm ->
            contactID == key.contactID || coordinator.messagesByID[messageID]?.contactID == key.contactID
        is ChatConversationID.ConversationKey.Channel ->
            channelID == key.channelID ||
                coordinator.messagesByID[messageID]?.let {
                    it.channelID == key.channelID && it.radioID == conversationID.radioID
                } == true
    }
    if (!belongs) return
    try {
        store.markFailedSendsSeen(conversationID)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
    }
}

internal suspend fun ChatThreadViewModel.refreshFailedOutgoingReactions(publishIfChanged: Boolean = true) {
    val reactionStore = dependencies.reactionStore() ?: return
    val active = runExceptionFallback({ null }) {
        reactionStore.fetchActiveOutgoingReactions(conversationID.radioID)
    } ?: return
    val failedByMessage = active
        .filter { it.status == ReactionStatus.OUTGOING_FAILED }
        .groupBy { it.targetMessageID }
    if (failedByMessage != failedOutgoingReactionsByMessageID) {
        failedOutgoingReactionsByMessageID = failedByMessage
        if (publishIfChanged) publish()
    }
}

internal fun ChatThreadViewModel.removeFailedOutgoingReaction(reactionID: Uuid) {
    val updated = failedOutgoingReactionsByMessageID.mapValues { (_, rows) ->
        rows.filterNot { it.id == reactionID }
    }.filterValues { it.isNotEmpty() }
    failedOutgoingReactionsByMessageID = updated
}

internal fun ChatThreadViewModel.filterOutgoingReactions(messages: List<MessageDto>): List<MessageDto> =
    messages.filterNot { isHiddenOutgoingReaction(it, { row -> isReactionText(row) }) }

internal fun ChatThreadViewModel.rebuildChannelSenderIndex() {
    if (isDM) return
    channelSenderIndex = ChannelSenderIndex.from(coordinator.messages)
}

internal fun ChatThreadViewModel.landAtBottom() {
    scrollToken += 1
    scrollCommand = ScrollCommand.ToBottom(scrollToken)
    isAtBottom = true
    unreadWhileScrolledUp = 0
}

internal fun ChatThreadViewModel.currentFirstSnapshot(): ChatInitialScrollPolicy.FirstSnapshotDecision {
    val items = coordinator.renderState.items
    val dividerRowOnScreen = dividerMessageID?.let { id ->
        items.firstOrNull { it.id == id }?.grouping?.showNewMessagesDivider == true
    } ?: false
    return ChatInitialScrollPolicy.firstSnapshotDecision(
        hasConsumed = anchorConsumed,
        unreadCount = openUnreadCount,
        initialLoadSettled = initialLoadSettled,
        dividerMessageID = dividerMessageID,
        dividerRowOnScreen = dividerRowOnScreen,
    )
}

internal fun ChatThreadViewModel.applyInitialScrollIfReady() {
    if (openScrollIssued) return
    when (val decision = currentFirstSnapshot()) {
        ChatInitialScrollPolicy.FirstSnapshotDecision.Withhold -> return
        is ChatInitialScrollPolicy.FirstSnapshotDecision.Present -> {
            openScrollIssued = true
            val target = decision.target
            if (target != null) {
                scrollToken += 1
                scrollCommand = ScrollCommand.ToMessage(target, scrollToken, animated = false)
                isAtBottom = false
            }
        }
    }
}

fun ChatThreadViewModel.consumeAnchor() {
    if (anchorConsumed) return
    anchorConsumed = true
    publish()
}

internal fun ChatThreadViewModel.isCurrentLoad(generation: ULong): Boolean =
    generation == loadGeneration && writer?.isCurrent == true

internal fun ChatThreadViewModel.stageInitialOpen(): Boolean {
    val firstOpen = !didStageOpen || !initialLoadSettled
    if (firstOpen) {
        didStageOpen = true
        anchorConsumed = false
        initialLoadSettled = false
        openScrollIssued = false
        dividerMessageID = null
        openUnreadCount = dependencies.unreadCount()
    }
    return firstOpen
}

internal fun ChatThreadViewModel.settleInitialLoad(generation: ULong, firstOpen: Boolean, didComplete: Boolean) {
    if (!isCurrentLoad(generation)) return
    if (firstOpen && didComplete) initialLoadSettled = true
    writer?.markLoaded()
    if (didComplete) applyInitialScrollIfReady()
    publish()
}

internal fun ChatThreadViewModel.storedPreviewData(message: MessageDto): LinkPreviewData? {
    val url = message.linkPreviewURL ?: return null
    val hasPayload = message.linkPreviewTitle != null ||
        message.linkPreviewImageData != null ||
        message.linkPreviewIconData != null
    if (!hasPayload) return null
    return LinkPreviewData(
        url = url,
        title = message.linkPreviewTitle,
        imageBytes = message.linkPreviewImageData,
        iconBytes = message.linkPreviewIconData,
    )
}

fun ChatThreadViewModel.requestPreviewFetch(messageID: Uuid) {
    val message = coordinator.messagesByID[messageID] ?: return
    if (!currentEnvInputs().previewsEnabled) return
    linkPreviewController?.requestPreviewFetch(message)
}

fun ChatThreadViewModel.manualPreviewFetch(messageID: Uuid) {
    val message = coordinator.messagesByID[messageID] ?: return
    linkPreviewController?.manualFetch(message)
}

fun ChatThreadViewModel.retryPreviewFetch(messageID: Uuid) {
    val message = coordinator.messagesByID[messageID] ?: return
    linkPreviewController?.retryFetch(message)
}

fun ChatThreadViewModel.onInlineImageLoadFailed(messageID: Uuid) {
    linkPreviewController?.onInlineImageLoadFailed(messageID)
}

fun ChatThreadViewModel.previewImageBytes(reference: ImageReference): ByteArray? = when (reference.role) {
    ImageReference.Role.LINK_PREVIEW_IMAGE -> linkPreviewController?.previewImageBytes(reference.cacheKey)
    ImageReference.Role.LINK_PREVIEW_ICON -> linkPreviewController?.previewIconBytes(reference.cacheKey)
    ImageReference.Role.INLINE -> linkPreviewController?.inlineImageBytes(reference.cacheKey)
}

suspend fun ChatThreadViewModel.deliverPendingScrollRequest() {
    val generation = completedInitialLoadGeneration ?: return
    if (generation != loadGeneration) return
    val request = dependencies.pendingScrollRequest() ?: return
    val capturedWriter = writer ?: return
    val context = currentCoroutineContext()
    fun isCurrent(): Boolean = context.isActive &&
        writer === capturedWriter &&
        capturedWriter.isCurrent &&
        generation == loadGeneration &&
        completedInitialLoadGeneration == generation &&
        dependencies.pendingScrollRequest()?.requestID == request.requestID

    while (isCurrent()) {
        if (!advanceScrollDelivery(request, ::isCurrent)) return
    }
}

private fun ChatThreadViewModel.needsScrollBake(): Boolean =
    buildInFlight || currentFirstSnapshot() == ChatInitialScrollPolicy.FirstSnapshotDecision.Withhold

private suspend fun ChatThreadViewModel.advanceScrollDelivery(
    request: ChatScrollRequest,
    isCurrent: () -> Boolean,
): Boolean = when {
    needsScrollBake() -> awaitScrollBake(request, isCurrent, requirePresentable = true)
    coordinator.renderState.itemIndexByID[request.messageID] != null -> {
        if (dependencies.consumePendingScrollRequest(request.requestID)) {
            openScrollIssued = true
            isAtBottom = false
            scrollToMessage(request.messageID)
            if (request.highlightTokens.isNotEmpty()) {
                dependencies.onTransientSearchHighlight(request.messageID, request.highlightTokens)
            }
        }
        false
    }
    coordinator.messagesByID[request.messageID] != null -> awaitScrollBake(
        request,
        isCurrent,
        requirePresentable = false,
    )
    dependencies.store() == null || errorMessage != null -> false
    request.deliveryMode == ChatScrollDeliveryMode.CENTERED_WINDOW -> {
        when (jumpToMessageForSearch(request.messageID)) {
            TimelineJumpOutcome.LOADED -> true
            TimelineJumpOutcome.MESSAGE_NOT_FOUND -> {
                dependencies.consumePendingScrollRequest(request.requestID)
                false
            }
            TimelineJumpOutcome.CANCELLED, TimelineJumpOutcome.FAILED -> false
        }
    }
    !coordinator.renderState.hasMoreMessages -> {
        dependencies.consumePendingScrollRequest(request.requestID)
        false
    }
    else -> {
        val fetchedCount = coordinator.renderState.totalFetchedCount
        loadOlderMessages()
        if (!isCurrent()) {
            false
        } else {
            val targetPresent = coordinator.renderState.itemIndexByID[request.messageID] != null ||
                coordinator.messagesByID[request.messageID] != null
            val pageAdvanced = coordinator.renderState.totalFetchedCount > fetchedCount ||
                !coordinator.renderState.hasMoreMessages ||
                targetPresent
            if (pageAdvanced) {
                true
            } else {
                coordinator.waitForHonorableScrollRender(request.messageID)
                isCurrent()
            }
        }
    }
}

private suspend fun ChatThreadViewModel.awaitScrollBake(
    request: ChatScrollRequest,
    isCurrent: () -> Boolean,
    requirePresentable: Boolean,
): Boolean {
    val job = coordinator.buildItemsJob ?: return false
    val renderGeneration = coordinator.renderStateID
    job.join()
    if (!isCurrent()) return false
    val ready = if (requirePresentable) {
        !needsScrollBake()
    } else {
        coordinator.renderState.itemIndexByID[request.messageID] !=
            null
    }
    return ready || renderGeneration != coordinator.renderStateID
}

internal class ChatThreadSend(private val host: ChatThreadViewModel, private val admission: ChatThreadAdmission) {
    private val retryInFlight = Mutex()

    suspend fun sendMessage(text: String) {
        sendMessageAdmitting(text)
    }

    suspend fun sendMessageAdmitting(text: String): Boolean = Outbound().send(text)

    private inner class Outbound {
        suspend fun send(text: String): Boolean {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return true
            val ready = readySend(trimmed) ?: return false
            return when (val key = host.conversationID.conversation) {
                is ChatConversationID.ConversationKey.Dm -> sendDirect(ready, key)
                is ChatConversationID.ConversationKey.Channel -> sendChannel(ready, key)
            }
        }

        private suspend fun readySend(trimmed: String): ReadySend? {
            if (trimmed.isEmpty()) return null
            val messageService = host.dependencies.messageService() ?: return null
            if (!host.ownsMessageService(messageService)) {
                host.reportUnavailable()
                return null
            }
            host.sendErrorMessage = null
            return ReadySend(trimmed, messageService)
        }

        private suspend fun sendDirect(ready: ReadySend, key: ChatConversationID.ConversationKey.Dm): Boolean {
            val contact = host.dependencies.currentContact() ?: return false
            if (contact.id != key.contactID || contact.radioID != host.conversationID.radioID) {
                host.reportUnavailable()
                return false
            }
            val message = createPending { ready.messages.createPendingMessage(ready.trimmed, contact) }
                ?: return false
            if (host.coordinator.renderState.hasNewerMessages) {
                host.returnToLiveTail(animated = false)
            }
            admission.admit(message)
            host.dependencies.onConversationsChanged()
            enqueue(message.id) {
                host.requireOwnedMessageService(ready.messages)
                ready.messages.enqueueDM(
                    DirectMessageEnvelope(
                        messageID = message.id,
                        contactID = contact.id,
                        messageText = message.text,
                        textType = message.textType,
                        replyToID = message.replyToID,
                    ),
                )
            }
            return true
        }

        private suspend fun sendChannel(ready: ReadySend, key: ChatConversationID.ConversationKey.Channel): Boolean {
            if (host.dependencies.currentChannel()?.isSlotted == false) {
                host.sendErrorMessage = host.messages.channelNotSlotted.ifEmpty { host.messages.unableToSend }
                host.publish()
                return false
            }
            val pending = createPending {
                ready.messages.createPendingChannelMessage(
                    ready.trimmed,
                    key.channelID,
                    host.conversationID.radioID,
                )
            } ?: return false
            val message = pending.message
            if (host.coordinator.renderState.hasNewerMessages) {
                host.returnToLiveTail(animated = false)
            }
            admission.admit(message)
            enqueue(message.id) {
                host.requireOwnedMessageService(ready.messages)
                ready.messages.enqueueChannel(
                    ChannelMessageEnvelope(
                        messageID = message.id,
                        channelID = key.channelID,
                        messageText = message.text,
                        messageTimestamp = message.timestamp,
                        localNodeName = host.dependencies.envInputs().currentUserName.ifEmpty { null },
                        textType = message.textType,
                        forceGroupText = pending.forceGroupText,
                    ),
                )
            }
            return true
        }
    }

    private class ReadySend(val trimmed: String, val messages: MessageService)

    // Restamp the wire timestamp on first drain so the mesh dedup ring does not drop the resend.
    suspend fun retryMessage(messageID: Uuid, isResend: Boolean = false) {
        if (!retryInFlight.tryLock()) return
        try {
            retryMessageLocked(messageID, isResend)
        } finally {
            retryInFlight.unlock()
        }
    }

    private suspend fun retryMessageLocked(messageID: Uuid, isResend: Boolean) {
        host.sendErrorMessage = null
        val messageService = host.dependencies.messageService()
        if (messageService == null) {
            if (isResend) host.reportUnavailable()
            return
        }
        if (!host.ownsMessageService(messageService)) {
            host.reportUnavailable()
            return
        }
        when (val key = host.conversationID.conversation) {
            is ChatConversationID.ConversationKey.Dm -> retryDirectLocked(messageID, isResend, messageService)
            is ChatConversationID.ConversationKey.Channel ->
                retryChannelLocked(messageID, isResend, messageService, key)
        }
    }

    private suspend fun retryDirectLocked(messageID: Uuid, isResend: Boolean, messageService: MessageService) {
        val contact = host.dependencies.currentContact() ?: return
        val key = host.conversationID.conversation as? ChatConversationID.ConversationKey.Dm ?: return
        if (contact.id != key.contactID || contact.radioID != host.conversationID.radioID) {
            host.reportUnavailable()
            return
        }
        val stored = host.coordinator.messagesByID[messageID]
        val message = if (stored != null) {
            refreshMcoImageForResendAndReturn(stored) ?: return
        } else {
            null
        }
        val envelope = DirectMessageEnvelope(
            messageID = messageID,
            contactID = contact.id,
            isResend = isResend,
            isSingleAttempt = message?.let { ReactionParser.isSentReactionText(it.text, isDM = true) } == true,
            messageText = message?.text,
        )
        val preserveDelivered = message?.status?.isDelivered == true
        if (!preserveDelivered) {
            markRetryPending(messageID)
        }
        enqueue(messageID, preserveSentStatus = preserveDelivered) {
            host.requireOwnedMessageService(messageService)
            messageService.retryDM(envelope)
        }
    }

    private suspend fun retryChannelLocked(
        messageID: Uuid,
        isResend: Boolean,
        messageService: MessageService,
        key: ChatConversationID.ConversationKey.Channel,
    ) {
        if (host.dependencies.currentChannel()?.isSlotted == false) {
            host.sendErrorMessage = host.messages.channelNotSlotted.ifEmpty { host.messages.unableToSend }
            host.publish()
            return
        }
        val stored = host.coordinator.messagesByID[messageID] ?: return
        val message = refreshMcoImageForResendAndReturn(stored) ?: return
        val envelope = ChannelMessageEnvelope(
            messageID = messageID,
            channelID = key.channelID,
            isResend = true,
            messageText = message.text,
            messageTimestamp = message.timestamp,
            localNodeName = host.dependencies.envInputs().currentUserName.ifEmpty { null },
        )
        if (isResend) {
            enqueue(messageID, preserveSentStatus = message.status.isSent) {
                host.requireOwnedMessageService(messageService)
                messageService.enqueueChannel(envelope)
            }
        } else {
            markRetryPending(messageID)
            enqueue(messageID) {
                host.requireOwnedMessageService(messageService)
                messageService.retryChannel(envelope)
            }
        }
    }

    private suspend fun refreshMcoImageForResendAndReturn(message: MessageDto): MessageDto? {
        if (message.mcoImage == null) return message
        val service = host.dependencies.messageService() ?: return message
        return suspendRunCatchingException {
            val refreshed = service.prepareMCOImageForResend(message)
            host.writer?.update(refreshed.id) { refreshed }
            refreshed
        }.getOrElse { error ->
            host.sendErrorMessage = host.messages.userFacing(error, host.messages.sendFailed)
            host.publish()
            null
        }
    }

    private fun markRetryPending(messageID: Uuid) {
        host.writer?.applyStatusUpdate(
            messageID,
            MessageStatus.pendingFor(isChannelMessage = !host.isDM),
            userInitiated = true,
        )
        host.publish()
    }

    suspend fun deleteMessage(messageID: Uuid) {
        if (!host.dependencies.isReady()) return
        val store = host.dependencies.store() ?: return
        suspendRunCatchingException {
            store.deleteMessage(messageID)
            removeMessage(messageID)
            host.linkPreviewController?.cleanup(messageID)
            host.dependencies.onConversationsChanged()
            host.publish()
        }.onFailure { error ->
            host.errorMessage = host.messages.userFacing(error, host.messages.deleteMessageFailed)
            host.publish()
        }
    }

    suspend fun retryReaction(reactionID: Uuid) {
        host.sendErrorMessage = null
        val messageService = host.dependencies.messageService()
        if (messageService == null || !host.ownsMessageService(messageService)) {
            host.reportUnavailable()
            return
        }
        if (host.dependencies.currentChannel()?.isSlotted == false) {
            host.sendErrorMessage = host.messages.channelNotSlotted.ifEmpty { host.messages.unableToSend }
            host.publish()
            return
        }
        suspendRunCatchingException {
            messageService.retryReaction(reactionID)
            host.removeFailedOutgoingReaction(reactionID)
            host.dependencies.onConversationsChanged()
            host.publish()
        }.onFailure { error ->
            host.sendErrorMessage = when (error) {
                is MessageServiceException.NotConnected -> host.messages.unableToSend
                else -> host.messages.userFacing(error, host.messages.sendFailed)
            }
            host.publish()
        }
    }

    suspend fun deleteReaction(reactionID: Uuid) {
        val messageService = host.dependencies.messageService()
        if (messageService == null) {
            host.reportUnavailable()
            return
        }
        suspendRunCatchingException {
            messageService.deleteReaction(reactionID)
            host.removeFailedOutgoingReaction(reactionID)
            host.dependencies.onConversationsChanged()
            host.publish()
        }.onFailure { error ->
            host.errorMessage = host.messages.userFacing(error, host.messages.deleteMessageFailed)
            host.publish()
        }
    }

    private fun removeMessage(messageID: Uuid) {
        val messages = host.coordinator.messages
        val index = messages.indexOfFirst { it.id == messageID }
        if (index < 0) return
        val previous = messages.getOrNull(index - 1)
        val next = messages.getOrNull(index + 1)
        host.writer?.remove(messageID)
        host.writer?.updateRenderState { state ->
            state.removingItem(messageID).copy(totalFetchedCount = (state.totalFetchedCount - 1).coerceAtLeast(0))
        }
        if (previous?.isChannelMessage == true) host.rebuildRenderItem(previous.id)
        if (next?.isChannelMessage == true) host.rebuildRenderItem(next.id)
    }

    @Suppress("TooGenericExceptionCaught")
    private inline fun <T> createPending(block: () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        host.sendErrorMessage = host.messages.userFacing(error, host.messages.sendFailed)
        host.publish()
        null
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend inline fun enqueue(messageID: Uuid, preserveSentStatus: Boolean = false, block: () -> Unit) {
        val failure = try {
            block()
            null
        } catch (cancelled: CancellationException) {
            if (!preserveSentStatus) {
                withContext(NonCancellable) {
                    val store = host.dependencies.store()
                    if (store != null && !store.hasPendingSend(messageID)) {
                        host.writer?.applyStatusUpdate(
                            messageID,
                            MessageStatus.failedFor(isChannelMessage = !host.isDM),
                        )
                        host.publish()
                        host.markFailedSendSeenIfCurrent(messageID)
                        host.dependencies.onConversationsChanged()
                    }
                }
            }
            throw cancelled
        } catch (error: Exception) {
            error
        } ?: return
        if (!preserveSentStatus) {
            host.writer?.applyStatusUpdate(
                messageID,
                MessageStatus.failedFor(isChannelMessage = !host.isDM),
            )
        }
        host.sendErrorMessage = when (failure) {
            is MessageServiceException.NotConnected -> host.messages.unableToSend
            else -> host.messages.userFacing(failure, host.messages.sendQueuePersistFailed)
        }
        host.publish()
        if (!preserveSentStatus) host.markFailedSendSeenIfCurrent(messageID)
        host.dependencies.onConversationsChanged()
    }
}

private fun ChatThreadViewModel.ownsMessageService(service: MessageService): Boolean =
    service.activeRadioId() == conversationID.radioID &&
        dependencies.isReady() &&
        dependencies.messageService() === service

private fun ChatThreadViewModel.requireOwnedMessageService(service: MessageService) {
    if (!ownsMessageService(service)) throw MessageServiceException.NotConnected()
}

private fun ChatThreadViewModel.reportUnavailable() {
    sendErrorMessage = messages.unableToSend
    publish()
}
