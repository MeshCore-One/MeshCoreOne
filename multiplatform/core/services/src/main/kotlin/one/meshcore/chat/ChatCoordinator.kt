package one.meshcore.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageContent
import one.meshcore.backup.MessageDto
import one.meshcore.chat.reactions.ReactionParser
import one.meshcore.contact.ContactShareToken
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.map.LatLng
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import one.meshcore.map.formatCoordinatePair
import one.meshcore.model.ContactType
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import java.time.Instant
import java.time.ZoneId
import kotlin.concurrent.Volatile

class ChatCoordinator constructor(
    val conversationID: ChatConversationID,
    internal val store: ChatCoordinatorStore,
    val scope: CoroutineScope,
    internal val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    internal val stateLock = Any()

    @Volatile
    var messages: List<MessageDto> = emptyList()
        internal set

    @Volatile
    var messagesByID: Map<Uuid, MessageDto> = emptyMap()
        internal set

    @Volatile
    var renderState: ChatRenderState = ChatRenderState.EMPTY
        internal set

    @Volatile
    var renderStateID: ULong = 0uL
        internal set

    @Volatile
    var scrollRenderWaiter: ScrollRenderWaiter? = null

    internal val pendingReloadIDs: MutableSet<Uuid> = mutableSetOf()

    @Volatile
    var reloadInFlight = false

    @Volatile
    internal var hardResetInFlight = false

    @Volatile
    var coalescedReloadLaunches = 0

    var buildItemsJob: Job? = null
    internal var coalescedReloadJob: Job? = null
    internal var hardResetJob: Job? = null

    @Volatile
    var renderItemRebuilder: ((Uuid) -> Unit)? = null

    @Volatile
    var renderStateInvalidated: (() -> Unit)? = null

    @Volatile
    var writerGeneration: ULong = 0uL
        internal set

    @Volatile private var writerOwner: Any? = null

    @Volatile private var writerRole: ChatWriterRole = ChatWriterRole.PRIME

    internal val isInteractive: Boolean
        get() = writerRole == ChatWriterRole.INTERACTIVE && writerOwner != null

    fun bindWriter(
        owner: Any,
        role: ChatWriterRole,
        renderItemRebuilder: ((Uuid) -> Unit)? = null,
        renderStateInvalidated: (() -> Unit)? = null,
    ): ChatTimelineWriter? = synchronized(stateLock) {
        if (role == ChatWriterRole.PRIME && writerRole == ChatWriterRole.INTERACTIVE && writerOwner != null) {
            return@synchronized null
        }
        writerGeneration += 1uL
        writerOwner = owner
        writerRole = role
        this.renderItemRebuilder = renderItemRebuilder
        this.renderStateInvalidated = renderStateInvalidated
        ChatTimelineWriter(this, writerGeneration, role)
    }

    // Identity check prevents a stale view's teardown from evicting a successor writer.
    fun releaseWriter(owner: Any) {
        synchronized(stateLock) {
            if (writerOwner !== owner) return
            writerOwner = null
            writerRole = ChatWriterRole.PRIME
            renderItemRebuilder = null
            renderStateInvalidated = null
        }
    }

    private val windowMutex = Mutex()

    suspend fun <T> performWindowOperation(operation: suspend () -> T): T = windowMutex.withLock { operation() }

    fun cancelInFlight() {
        val jobs = synchronized(stateLock) {
            listOfNotNull(buildItemsJob, coalescedReloadJob, hardResetJob)
        }
        jobs.forEach { it.cancel() }
    }

    companion object {
        const val PAGE_SIZE: Int = 50

        const val CENTERED_WINDOW_HALF_SIZE: Int = 60

        const val DIVIDER_READ_CONTEXT: Int = 12

        const val MAX_INITIAL_PAGE_SIZE: Int = 200

        fun initialPageSize(unreadCount: Int): Int =
            minOf(maxOf(PAGE_SIZE, unreadCount + DIVIDER_READ_CONTEXT), MAX_INITIAL_PAGE_SIZE)
    }
}

fun ChatCoordinator.setRenderState(new: ChatRenderState, capturedID: ULong): Boolean {
    val waiter = synchronized(stateLock) {
        if (capturedID != renderStateID) return false
        val prev = renderState
        renderState = new
        takeHonorableScrollRenderWaiterLocked(prev, new)
    }
    waiter?.let(::scheduleScrollRenderResume)
    return true
}

fun ChatCoordinator.updateRenderState(transform: (ChatRenderState) -> ChatRenderState) {
    val waiter = synchronized(stateLock) {
        val prev = renderState
        val updated = transform(prev)
        renderState = updated
        renderStateID += 1uL
        takeHonorableScrollRenderWaiterLocked(prev, updated)
    }
    waiter?.let(::scheduleScrollRenderResume)
}

fun ChatCoordinator.appendRenderItem(item: MessageItem) {
    updateRenderState { it.appendingItem(item) }
}

fun ChatCoordinator.updateRenderItem(id: Uuid, transform: (MessageItem) -> MessageItem) {
    synchronized(stateLock) {
        val newState = renderState.updatingItem(id, transform)
        if (newState == renderState) return
        renderState = newState
        renderStateID += 1uL
    }
}

fun ChatCoordinator.removeRenderItem(id: Uuid) {
    synchronized(stateLock) {
        val newState = renderState.removingItem(id)
        if (newState == renderState) return
        renderState = newState
        renderStateID += 1uL
    }
}

fun ChatCoordinator.applyStatusUpdate(
    messageID: Uuid,
    status: MessageStatus,
    roundTripTime: Long? = null,
    userInitiated: Boolean = false,
) {
    synchronized(stateLock) {
        val current = messagesByID[messageID]
        if (current != null && !MessageStatusGuards.allowsInPlaceUpdate(current.status, status, userInitiated)) {
            return
        }
        updateLocked(messageID) { it.copy(status = status, roundTripTime = roundTripTime ?: it.roundTripTime) }
        val newState = renderState.updatingItem(messageID) { item ->
            item.copy(
                envelope = item.envelope.copy(status = status),
                footer = item.footer.copy(status = status),
            )
        }
        if (newState != renderState) {
            renderState = newState
            renderStateID += 1uL
        }
    }
}

fun ChatCoordinator.applyMentionSeen(messageID: Uuid) {
    synchronized(stateLock) {
        updateLocked(messageID) { it.copy(mentionSeen = true) }
        val newState = renderState.updatingItem(messageID) { item ->
            item.copy(envelope = item.envelope.copy(mentionSeen = true))
        }
        if (newState != renderState) {
            renderState = newState
            renderStateID += 1uL
        }
    }
}

fun ChatCoordinator.rebuildItems(
    inputs: List<Pair<MessageDto, MessageBuildInputs>>,
    envInputs: EnvInputs,
    onCancel: (() -> Unit)? = null,
    postApply: (() -> Unit)? = null,
) {
    val snapshot = inputs
    lateinit var job: Job
    val (previousJob, jobToStart) = synchronized(stateLock) {
        // Bump before capturing so two back-to-back rebuilds can't share a capturedID; last scheduled wins.
        renderStateID += 1uL
        val capturedID = renderStateID
        val prev = buildItemsJob
        var applied = false
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val built = withContext(computeDispatcher) {
                    snapshot.map { (message, perMessageInputs) ->
                        MessageFragmentBuilder.makeItem(message, perMessageInputs, envInputs)
                    }
                }
                if (!isActive) return@launch
                applyRebuiltItems(built, capturedID, postApply)
                applied = true
            } finally {
                val notifyCancel = synchronized(stateLock) {
                    if (buildItemsJob === job) {
                        buildItemsJob = null
                        !applied
                    } else {
                        false
                    }
                }
                if (notifyCancel) onCancel?.invoke()
            }
        }
        buildItemsJob = job
        prev to job
    }
    previousJob?.cancel()
    if (!jobToStart.start()) {
        val notifyCancel = synchronized(stateLock) {
            if (buildItemsJob === jobToStart) {
                buildItemsJob = null
                true
            } else {
                false
            }
        }
        if (notifyCancel) onCancel?.invoke()
    }
}

private fun ChatCoordinator.applyRebuiltItems(built: List<MessageItem>, capturedID: ULong, postApply: (() -> Unit)?) {
    val new = renderState.copy(items = built, itemIndexByID = built.indexByID())
    if (!setRenderState(new, capturedID)) {
        renderStateInvalidated?.invoke()
        return
    }
    postApply?.invoke()
}

fun ChatCoordinator.enqueueReload(updatedMessageIDs: Set<Uuid>) {
    synchronized(stateLock) {
        pendingReloadIDs.addAll(updatedMessageIDs)
    }
    scheduleCoalescedReload()
}

fun ChatCoordinator.enqueueReload(messageID: Uuid) = enqueueReload(setOf(messageID))

private fun ChatCoordinator.scheduleCoalescedReload() {
    val jobToStart = synchronized(stateLock) {
        if (reloadInFlight || hardResetInFlight) return
        reloadInFlight = true
        coalescedReloadLaunches += 1
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) { coalescedReload(job) }
        coalescedReloadJob = job
        job
    }
    jobToStart.start()
}

private suspend fun ChatCoordinator.coalescedReload(job: Job) {
    try {
        while (true) {
            val snapshot = synchronized(stateLock) {
                if (hardResetInFlight || pendingReloadIDs.isEmpty()) return@synchronized null
                pendingReloadIDs.toSet().also { pendingReloadIDs.clear() }
            } ?: break
            applyReloadedIDs(snapshot)
        }
    } finally {
        synchronized(stateLock) {
            if (coalescedReloadJob === job) {
                reloadInFlight = false
                coalescedReloadJob = null
            }
        }
    }
}

@Suppress("TooGenericExceptionCaught")
private suspend fun ChatCoordinator.applyReloadedIDs(ids: Set<Uuid>) {
    val activeIds = synchronized(stateLock) { ids.filter { messagesByID.containsKey(it) } }
    if (activeIds.isEmpty()) return
    val fetchedById: Map<Uuid, MessageDto> = try {
        store.fetchMessages(activeIds)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return
    }
    var inconsistencyDetected = false
    val refreshedIDs = mutableListOf<Uuid>()
    synchronized(stateLock) {
        for (id in activeIds) {
            val fetched = fetchedById[id]
            if (fetched != null) {
                if (messagesByID.containsKey(id)) {
                    updateLocked(id) { fetched }
                    refreshedIDs.add(id)
                }
            } else if (messagesByID.containsKey(id)) {
                inconsistencyDetected = true
            }
        }
    }
    renderItemRebuilder?.let { rebuild -> refreshedIDs.forEach(rebuild) }
    if (inconsistencyDetected) hardReset()
}

private fun ChatCoordinator.hardReset() {
    val job = synchronized(stateLock) {
        hardResetInFlight = true
        scope.launch(start = CoroutineStart.LAZY) {
            try {
                performWindowOperation {
                    val (hasNewer, currentMessages) = synchronized(stateLock) {
                        renderState.hasNewerMessages to messages
                    }
                    val centeredAnchor = if (hasNewer && currentMessages.isNotEmpty()) {
                        currentMessages[currentMessages.size / 2].id
                    } else {
                        null
                    }
                    val centeredWindow = centeredAnchor?.let { anchorId ->
                        store.fetchCenteredMessageWindow(
                            conversation = conversationID,
                            targetMessageID = anchorId,
                            olderCount = ChatCoordinator.CENTERED_WINDOW_HALF_SIZE,
                            newerCount = ChatCoordinator.CENTERED_WINDOW_HALF_SIZE,
                        )
                    }
                    if (centeredWindow != null) {
                        val visible = hidingOutgoingReactions(centeredWindow.messages)
                        replaceAll(visible)
                        updateRenderState {
                            it.copy(
                                hasMoreMessages = centeredWindow.hasMoreOlder,
                                hasNewerMessages = centeredWindow.hasMoreNewer,
                                oldestCursor = centeredWindow.oldestCursor,
                                newestCursor = centeredWindow.newestCursor,
                                totalFetchedCount = centeredWindow.messages.size,
                            )
                        }
                    } else {
                        val anchorSortDate = if (hasNewer) {
                            null
                        } else {
                            currentMessages.minOfOrNull { it.sortDate }
                        }
                        val window = store.fetchMessageWindow(conversationID, anchorSortDate, ChatCoordinator.PAGE_SIZE)
                        val unfilteredCount = window.messages.size
                        val visible = hidingOutgoingReactions(window.messages)
                        replaceAll(visible)
                        updateRenderState {
                            it.copy(
                                hasMoreMessages = window.hasMore,
                                hasNewerMessages = false,
                                oldestCursor = window.messages.firstOrNull()?.toPageCursor(),
                                newestCursor = window.messages.lastOrNull()?.toPageCursor(),
                                totalFetchedCount = unfilteredCount,
                            )
                        }
                    }
                    renderStateInvalidated?.invoke()
                }
            } finally {
                val hasPending = synchronized(stateLock) {
                    hardResetInFlight = false
                    pendingReloadIDs.isNotEmpty()
                }
                if (hasPending) scheduleCoalescedReload()
            }
        }.also { hardResetJob = it }
    }
    job.start()
}

private fun ChatCoordinator.hidingOutgoingReactions(messages: List<MessageDto>): List<MessageDto> {
    val isDM = conversationID.conversation is ChatConversationID.ConversationKey.Dm
    return messages.filterNot { message ->
        isHiddenOutgoingReaction(message) {
            it.resolvedContent is MessageContent.Text && ReactionParser.isSentReactionText(it.text, isDM)
        }
    }
}

internal fun isSameCalendarDay(epochSecondsA: Double, epochSecondsB: Double): Boolean {
    val zone = ZoneId.systemDefault()
    val dayA = Instant.ofEpochSecond(epochSecondsA.toLong()).atZone(zone).toLocalDate()
    val dayB = Instant.ofEpochSecond(epochSecondsB.toLong()).atZone(zone).toLocalDate()
    return dayA == dayB
}

fun ChatCoordinator.replaceAll(newMessages: List<MessageDto>) {
    synchronized(stateLock) {
        messages = newMessages
        messagesByID = newMessages.associateBy { it.id }
        if (renderState.phase != ChatRenderState.LoadPhase.LOADED) {
            renderState = renderState.copy(phase = ChatRenderState.LoadPhase.LOADED)
        }
        renderStateID += 1uL
    }
}

fun ChatCoordinator.beginLoading() {
    synchronized(stateLock) {
        if (renderState.phase != ChatRenderState.LoadPhase.UNINITIALIZED) return
        renderState = renderState.copy(phase = ChatRenderState.LoadPhase.LOADING)
        renderStateID += 1uL
    }
}

fun ChatCoordinator.markLoaded() {
    synchronized(stateLock) {
        if (renderState.phase == ChatRenderState.LoadPhase.LOADED) return
        renderState = renderState.copy(phase = ChatRenderState.LoadPhase.LOADED)
        renderStateID += 1uL
    }
}

fun ChatCoordinator.prepend(older: List<MessageDto>) {
    if (older.isEmpty()) return
    synchronized(stateLock) {
        val filtered = older.filter { !messagesByID.containsKey(it.id) }
        if (filtered.isEmpty()) return
        messages = filtered + messages
        messagesByID = messagesByID + filtered.associateBy { it.id }
        renderStateID += 1uL
    }
}

fun ChatCoordinator.append(message: MessageDto): Boolean = synchronized(stateLock) {
    if (messagesByID.containsKey(message.id)) return@synchronized false
    messages = messages + message
    messagesByID = messagesByID + (message.id to message)
    renderStateID += 1uL
    true
}

fun ChatCoordinator.update(messageID: Uuid, transform: (MessageDto) -> MessageDto) {
    synchronized(stateLock) {
        updateLocked(messageID, transform)
    }
}

private fun ChatCoordinator.updateLocked(messageID: Uuid, transform: (MessageDto) -> MessageDto) {
    val index = messages.indexOfFirst { it.id == messageID }
    if (index < 0) return
    val updated = transform(messages[index])
    messages = messages.toMutableList().also { it[index] = updated }
    messagesByID = messagesByID + (messageID to updated)
    renderStateID += 1uL
}

fun ChatCoordinator.remove(messageID: Uuid) {
    synchronized(stateLock) {
        if (!messagesByID.containsKey(messageID)) return
        messages = messages.filterNot { it.id == messageID }
        messagesByID = messagesByID - messageID
        renderStateID += 1uL
    }
}

fun ChatCoordinator.replaceMessagesPreservingByID(reordered: List<MessageDto>) {
    synchronized(stateLock) {
        messages = reordered
        messagesByID = reordered.associateBy { it.id }
        renderStateID += 1uL
    }
}

internal fun ChatCoordinator.bumpRenderStateID() {
    synchronized(stateLock) {
        renderStateID += 1uL
    }
}

class ChatCoordinatorRegistry(
    private val store: ChatCoordinatorStore,
    private val scope: CoroutineScope,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    private val lock = Any()
    private val coordinators = LinkedHashMap<ChatConversationID, ChatCoordinator>()

    fun coordinator(conversationID: ChatConversationID): ChatCoordinator {
        val evicted: List<ChatCoordinator>
        val result = synchronized(lock) {
            val existing = coordinators.remove(conversationID)
            val coordinator = existing ?: ChatCoordinator(conversationID, store, scope, computeDispatcher)
            coordinators[conversationID] = coordinator
            evicted = evictOverCapacityLocked(keep = conversationID)
            coordinator
        }
        evicted.forEach { it.cancelInFlight() }
        return result
    }

    private fun evictOverCapacityLocked(keep: ChatConversationID): List<ChatCoordinator> {
        val evicted = mutableListOf<ChatCoordinator>()
        while (coordinators.size > capacity) {
            val victim = coordinators.entries.firstOrNull { it.key != keep && !it.value.isInteractive } ?: break
            coordinators.remove(victim.key)
            evicted += victim.value
        }
        return evicted
    }

    fun existingCoordinator(conversationID: ChatConversationID): ChatCoordinator? = synchronized(lock) {
        coordinators[conversationID]
    }

    fun remove(conversationID: ChatConversationID) {
        val removed = synchronized(lock) { coordinators.remove(conversationID) } ?: return
        removed.cancelInFlight()
    }

    fun tearDown() {
        val dropped = synchronized(lock) {
            coordinators.values.toList().also { coordinators.clear() }
        }
        dropped.forEach { it.cancelInFlight() }
    }

    companion object {
        const val DEFAULT_CAPACITY = 16
    }
}

object ChatShareLogic {
    const val PUBLIC_KEY_SIZE: Int = 32

    fun appendSharedText(existing: String, shared: String): String {
        if (shared.isEmpty()) return existing
        if (existing.isEmpty()) return shared
        val needsSpace = !existing.last().isWhitespace()
        return if (needsSpace) "$existing $shared" else existing + shared
    }

    fun canShareMyInfo(publicKey: ByteArray?, nodeName: String?): Boolean {
        if (publicKey == null || publicKey.size != PUBLIC_KEY_SIZE) return false
        return !nodeName.orEmpty().trim().isEmpty()
    }

    fun canShareLocation(phoneCoordinate: LatLng?, nodeCoordinate: LatLng?, locationAuthorized: Boolean): Boolean =
        phoneCoordinate != null || nodeCoordinate != null || locationAuthorized

    fun resolveShareCoordinate(fresh: LatLng?, phone: LatLng?, node: LatLng?): LatLng? = fresh ?: phone ?: node

    fun formatShareCoordinate(latitude: Double, longitude: Double): String = formatCoordinatePair(latitude, longitude)

    fun shareableContacts(contacts: List<ContactDto>): List<ContactDto> =
        contacts.filter { it.name.trim().isNotEmpty() }

    fun filterShareContacts(contacts: List<ContactDto>, query: String): List<ContactDto> {
        val q = query.trim()
        if (q.isEmpty()) return contacts
        val upper = q.uppercase()
        return contacts.filter { contact ->
            contact.name.containsIgnoringCaseAndDiacritics(q) ||
                (contact.nickname?.containsIgnoringCaseAndDiacritics(q) == true) ||
                contact.publicKey.toUppercaseHex().startsWith(upper)
        }
    }

    fun formatContactToken(contact: ContactDto): String =
        ContactShareToken.format(contact.publicKey, contact.contactType, contact.name)

    fun formatMyInfoToken(publicKey: ByteArray, nodeName: String): String =
        ContactShareToken.format(publicKey, ContactType.CHAT, nodeName)
}

fun ContactDto.sharePickerTitle(hashSize: Int = 1): String {
    val prefix = publicKey.copyOfRange(0, minOf(hashSize, publicKey.size)).toUppercaseHex()
    return "$prefix $displayName"
}
