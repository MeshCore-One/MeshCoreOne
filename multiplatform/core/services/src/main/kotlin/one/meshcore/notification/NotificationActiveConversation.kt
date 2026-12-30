package one.meshcore.notification

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.backup.MessageContent
import one.meshcore.battery.LowBatteryAlertPolicy
import one.meshcore.battery.LowBatteryAlertTracker
import one.meshcore.chat.ActiveChannel
import one.meshcore.chat.ActiveConversation
import one.meshcore.chat.ActiveConversationSink
import one.meshcore.chat.ChannelMessageNotice
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.IngestNotifier
import one.meshcore.chat.ResolvedContact
import one.meshcore.chat.RoomMessageNotice
import one.meshcore.chat.reactions.ReactionNotice
import one.meshcore.chat.reactions.ReactionNotifier
import one.meshcore.contact.ContactDiscoveryNotifier
import one.meshcore.di.AppClock
import one.meshcore.model.ContactType
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.prefs.PreferencesStore
import one.meshcore.settings.PersistentLogger
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

suspend fun NotificationCoordinator.removeDeliveredForChannel(radioID: Uuid, channelID: Uuid) {
    poster?.removeDeliveredForChannel(radioID, channelID)
}

suspend fun NotificationCoordinator.removeDeliveredForRoom(sessionID: Uuid) {
    poster?.removeDeliveredForRoom(sessionID)
}

suspend fun NotificationCoordinator.clearDeliveredForActiveConversation() {
    activeConversation.activeContactID()?.let { poster?.removeDeliveredForContact(it) }
    activeConversation.activeChannel()?.let { poster?.removeDeliveredForChannel(it.radioID, it.channelID) }
    activeConversation.activeRoomSessionID()?.let { poster?.removeDeliveredForRoom(it) }
    updateBadge()
}

suspend fun NotificationCoordinator.setActiveContact(contactID: Uuid?) {
    activeConversation.setActiveContact(contactID)
    if (contactID == null) return
    poster?.removeDeliveredForContact(contactID)
    updateBadge()
}

suspend fun NotificationCoordinator.setActiveChannel(radioID: Uuid, channelID: Uuid) {
    activeConversation.setActiveChannel(ActiveChannel(radioID, channelID))
    poster?.removeDeliveredForChannel(radioID, channelID)
    updateBadge()
}

suspend fun NotificationCoordinator.setActiveRoom(sessionID: Uuid) {
    activeConversation.setActiveRoom(sessionID)
    poster?.removeDeliveredForRoom(sessionID)
    updateBadge()
}

suspend fun NotificationCoordinator.clearActiveConversation() = activeConversation.clear()

// Ownership-checked so a late teardown cannot clear a newer active conversation.
suspend fun NotificationCoordinator.clearActiveContact(contactID: Uuid) {
    if (activeConversation.activeContactID() != contactID) return
    activeConversation.clear()
}

suspend fun NotificationCoordinator.clearActiveChannel(radioID: Uuid, channelID: Uuid) {
    if (activeConversation.activeChannel() != ActiveChannel(radioID, channelID)) return
    activeConversation.clear()
}

// Runs release on the sink's scope because the thread scope is already cancelled on dispose;
// clear is ownership-checked against a newer active conversation.
class NotificationActiveConversationSink(
    private val coordinator: NotificationCoordinator,
    private val scope: CoroutineScope,
) : ActiveConversationSink {
    override suspend fun setActive(conversation: ChatConversationID) {
        when (val key = conversation.conversation) {
            is ChatConversationID.ConversationKey.Dm -> coordinator.setActiveContact(key.contactID)
            is ChatConversationID.ConversationKey.Channel ->
                coordinator.setActiveChannel(conversation.radioID, key.channelID)
        }
    }

    override fun clearActiveAsync(conversation: ChatConversationID) {
        scope.launch {
            when (val key = conversation.conversation) {
                is ChatConversationID.ConversationKey.Dm -> coordinator.clearActiveContact(key.contactID)
                is ChatConversationID.ConversationKey.Channel ->
                    coordinator.clearActiveChannel(conversation.radioID, key.channelID)
            }
        }
    }
}

class NotificationCoordinator(
    internal val poster: PlatformNotificationPoster?,
    internal val activeConversation: ActiveConversationState,
    val scope: CoroutineScope,
    internal val now: () -> Double,
    edges: NotificationCoordinatorEdges = NotificationCoordinatorEdges(),
) : IngestNotifier,
    BatteryNotifier,
    ReactionNotifier,
    ContactDiscoveryNotifier {
    @Volatile
    internal var suppressingNotifications: Boolean = false

    var isSuppressingNotifications: Boolean
        get() = suppressingNotifications
        set(value) {
            setSyncNotificationSuppression(value)
        }

    // Active-conversation suppression applies only while true so locked-screen threads still banner.
    // The claimed conversation stays set across backgrounding and re-suppresses on return.
    @Volatile
    var isForeground: Boolean = true

    internal val badgeCountFlow = MutableStateFlow(0)
    val badgeCount: StateFlow<Int> = badgeCountFlow.asStateFlow()
    internal val badgeJob = MutableStateFlow<Job?>(null)
    internal val unresolvedMutex = Mutex()
    internal val unresolvedLastEmit = mutableMapOf<Int, Double>()
    internal val unresolvedChannelIndices = mutableSetOf<Int>()
    internal val batteryAlertTracker = LowBatteryAlertTracker()
    private val batteryMutex = Mutex()
    internal val preferences = edges.preferences
    internal val drafts = edges.drafts
    internal val isAuthorized = edges.isAuthorized
    internal val unreadCounts = edges.unreadCounts
    internal val onConversationsChanged = edges.onConversationsChanged
    internal val diagnostic = edges.diagnostic
    internal val logger = edges.logger ?: PersistentLogger(scope, category = "NotificationCoordinator")
    internal val mcoImageLabel = edges.mcoImageLabel
    internal val meshSeqLabel = edges.meshSeqLabel
    internal val suppressionWatchdogJob = MutableStateFlow<Job?>(null)
    var suppressionWatchdogTimeout: Duration = SyncNotificationSuppressionWatchdog.TIMEOUT

    override fun setSyncNotificationSuppression(suppress: Boolean) = applySyncNotificationSuppression(suppress)

    override suspend fun postDirectMessage(
        contact: ResolvedContact,
        text: String,
        messageID: Uuid,
        hasSelfMention: Boolean,
    ) = postDirectNotification(contact, MessageContent.Text(text, hasInlineMedia = true), messageID)

    override suspend fun postDirectMessage(
        contact: ResolvedContact,
        content: MessageContent,
        messageID: Uuid,
        hasSelfMention: Boolean,
    ) = postDirectNotification(contact, content, messageID)

    override suspend fun postChannelMessage(notice: ChannelMessageNotice) = postChannelNotification(notice)

    override suspend fun postRoomMessage(notice: RoomMessageNotice) = postRoomNotification(notice)

    override suspend fun recordUnresolvedChannel(channelIndex: Int, radioID: Uuid, senderTimestamp: Long) =
        recordUnresolvedSlot(channelIndex, radioID, senderTimestamp)

    override suspend fun updateBadge() = scheduleBadgeUpdate()

    override suspend fun removeDeliveredForContact(contactID: Uuid) {
        poster?.removeDeliveredForContact(contactID)
    }

    override suspend fun removeConversationShortcuts(keys: List<ConversationKey>) {
        poster?.removeConversationShortcuts(keys)
    }

    override suspend fun notifyConversationsChanged() = onConversationsChanged()

    override suspend fun evaluateBatteryThreshold(
        radioID: Uuid,
        deviceName: String,
        percentage: Int?,
        isBatteryPresent: Boolean,
    ) {
        if (percentage == null || !isBatteryPresent) return
        val prefs = preferences.snapshot()
        val newlyCrossed = batteryMutex.withLock {
            batteryAlertTracker.rearmRecovered(percentage, radioID)
            val policy = LowBatteryAlertPolicy(prefs.lowBatteryThreshold)
            val crossed = batteryAlertTracker.unnotifiedCrossedThresholds(percentage, radioID, policy)
            if (crossed.isEmpty() || !isAuthorized() || !prefs.lowBatteryEnabled) {
                emptyList()
            } else {
                batteryAlertTracker.markNotified(crossed, radioID)
                crossed
            }
        }
        if (newlyCrossed.isEmpty()) return
        val posted = postLowBatteryIfEnabled(radioID, deviceName, percentage, prefs)
        if (!posted) {
            batteryMutex.withLock {
                batteryAlertTracker.unmarkNotified(newlyCrossed, radioID)
            }
        }
    }

    override suspend fun notifyReaction(notice: ReactionNotice) = postReactionNotification(notice)

    override suspend fun notifyNewContact(contactID: Uuid, contactName: String?, contactType: ContactType) =
        postNewContactNotification(contactID, contactName, contactType)
}

internal fun suppressingUnresolvedChannelLine(channelIndex: Int, radioID: Uuid, senderTimestamp: Long): String =
    "Suppressing notification for unresolved channel $channelIndex on device ${radioID.value}, " +
        "senderTimestamp: $senderTimestamp — no local channel for this slot"

internal fun unresolvedChannelSummaryLine(indices: Collection<Int>): String {
    val sorted = indices.sorted()
    return "Unresolved channel summary: total=${sorted.size}, indices=$sorted"
}

const val DEFAULT_MCO_IMAGE_LABEL = "Pixel drawing"
const val DEFAULT_MESH_SEQ_LABEL = "Music sequence"

data class NotificationCoordinatorEdges(
    val preferences: NotificationPreferencesProvider = NotificationPreferencesProvider.AllEnabled,
    val drafts: QuickReplyDraftStore = QuickReplyDraftStore(),
    val isAuthorized: () -> Boolean = { true },
    val unreadCounts: suspend () -> UnreadCounts = { UnreadCounts.Zero },
    val onConversationsChanged: suspend () -> Unit = {},
    val diagnostic: (String) -> Unit = {},
    val logger: PersistentLogger? = null,
    val mcoImageLabel: () -> String = { DEFAULT_MCO_IMAGE_LABEL },
    val meshSeqLabel: () -> String = { DEFAULT_MESH_SEQ_LABEL },
)

object NotificationGate {
    fun shouldPostDirect(isMuted: Boolean, isActiveConversation: Boolean): Boolean = !isMuted && !isActiveConversation

    fun shouldPostChannel(
        level: NotificationLevel,
        hasSelfMention: Boolean,
        isActiveConversation: Boolean,
        channelResolved: Boolean,
    ): Boolean {
        if (!channelResolved) return false
        if (isActiveConversation) return false
        return when (level) {
            NotificationLevel.MUTED -> false
            NotificationLevel.MENTIONS_ONLY -> hasSelfMention
            NotificationLevel.ALL -> true
        }
    }

    fun shouldPostReaction(isActiveConversation: Boolean): Boolean = !isActiveConversation
}

data class ActiveConversationSnapshot(
    val contactID: Uuid? = null,
    val channel: ActiveChannel? = null,
    val roomSessionID: Uuid? = null,
) {
    val roomMembershipID: Uuid? get() = roomSessionID
}

@Inject
@SingleIn(AppScope::class)
class ActiveConversationState : ActiveConversation {
    private val mutex = Mutex()
    private val stateFlow = MutableStateFlow(ActiveConversationSnapshot())
    private var contactID: Uuid? = null
    private var channel: ActiveChannel? = null
    private var roomSessionID: Uuid? = null

    val changes: StateFlow<ActiveConversationSnapshot> = stateFlow.asStateFlow()

    override suspend fun activeContactID(): Uuid? = mutex.withLock { contactID }

    override suspend fun activeChannel(): ActiveChannel? = mutex.withLock { channel }

    override suspend fun activeRoomMembershipID(): Uuid? = activeRoomSessionID()

    suspend fun activeRoomSessionID(): Uuid? = mutex.withLock { roomSessionID }

    suspend fun setActiveContact(contactID: Uuid?) = mutex.withLock {
        this.contactID = contactID
        this.channel = null
        this.roomSessionID = null
        stateFlow.value = ActiveConversationSnapshot(contactID = contactID)
    }

    suspend fun setActiveChannel(channel: ActiveChannel?) = mutex.withLock {
        this.channel = channel
        this.contactID = null
        this.roomSessionID = null
        stateFlow.value = ActiveConversationSnapshot(channel = channel)
    }

    suspend fun setActiveRoom(sessionID: Uuid?) = mutex.withLock {
        this.roomSessionID = sessionID
        this.contactID = null
        this.channel = null
        stateFlow.value = ActiveConversationSnapshot(roomSessionID = sessionID)
    }

    suspend fun clear() = mutex.withLock {
        contactID = null
        channel = null
        roomSessionID = null
        stateFlow.value = ActiveConversationSnapshot()
    }
}

data class UnreadCounts(val contacts: Int, val channels: Int, val rooms: Int) {
    companion object {
        val Zero = UnreadCounts(contacts = 0, channels = 0, rooms = 0)
    }
}

object BadgeCalculator {
    fun compute(counts: UnreadCounts, prefs: NotificationPreferencesSnapshot): Int {
        if (!prefs.badgeEnabled) return 0
        var total = 0
        if (prefs.contactMessagesEnabled) total += counts.contacts
        if (prefs.channelMessagesEnabled) total += counts.channels
        if (prefs.roomMessagesEnabled) total += counts.rooms
        return total
    }
}

interface BatteryNotifier {
    suspend fun evaluateBatteryThreshold(
        radioID: Uuid,
        deviceName: String,
        percentage: Int?,
        isBatteryPresent: Boolean,
    )
}

internal class NotificationPreferenceCache(private val store: PreferencesStore, private val now: () -> Double) {
    private val mutex = Mutex()
    private var cached: NotificationPreferencesSnapshot? = null
    private var refreshedAt = Double.NEGATIVE_INFINITY
    private var cachedGeneration = Long.MIN_VALUE

    suspend fun snapshot(): NotificationPreferencesSnapshot = mutex.withLock {
        val current = now()
        val generation = store.restoreGeneration
        cached?.let {
            if (generation == cachedGeneration && current - refreshedAt <= CACHE_TTL_SECONDS) return it
        }
        val fresh = loadFresh()
        cached = fresh
        refreshedAt = current
        cachedGeneration = store.restoreGeneration
        fresh
    }

    suspend fun write(key: String, value: Boolean) {
        mutex.withLock {
            try {
                store.putBoolean(key, value)
            } finally {
                invalidateLocked()
            }
        }
    }

    suspend fun writeInt(key: String, value: Int) {
        mutex.withLock {
            try {
                store.putInt(key, value)
            } finally {
                invalidateLocked()
            }
        }
    }

    suspend fun writeDiscoveryParent(value: Boolean) = mutex.withLock {
        try {
            val wasEnabled = enabled(NotificationPreferenceKeys.NEW_CONTACT_DISCOVERED)
            store.putBoolean(NotificationPreferenceKeys.NEW_CONTACT_DISCOVERED, value)
            if (value && !wasEnabled && !hasExistingDiscoveryChoices()) {
                store.putBoolean(NotificationPreferenceKeys.DISCOVERY_CONTACT, true)
                store.putBoolean(NotificationPreferenceKeys.DISCOVERY_REPEATER, true)
                store.putBoolean(NotificationPreferenceKeys.DISCOVERY_ROOM, true)
            }
        } finally {
            invalidateLocked()
        }
    }

    private suspend fun loadFresh(): NotificationPreferencesSnapshot = NotificationPreferencesSnapshot(
        contactMessagesEnabled = enabled(NotificationPreferenceKeys.CONTACT_MESSAGES),
        channelMessagesEnabled = enabled(NotificationPreferenceKeys.CHANNEL_MESSAGES),
        roomMessagesEnabled = enabled(NotificationPreferenceKeys.ROOM_MESSAGES),
        reactionsEnabled = enabled(NotificationPreferenceKeys.REACTIONS),
        lowBatteryEnabled = enabled(NotificationPreferenceKeys.LOW_BATTERY),
        newContactDiscoveredEnabled = enabled(NotificationPreferenceKeys.NEW_CONTACT_DISCOVERED),
        discoveryContactEnabled = enabled(NotificationPreferenceKeys.DISCOVERY_CONTACT),
        discoveryRepeaterEnabled = enabled(NotificationPreferenceKeys.DISCOVERY_REPEATER),
        discoveryRoomEnabled = enabled(NotificationPreferenceKeys.DISCOVERY_ROOM),
        soundEnabled = enabled(NotificationPreferenceKeys.SOUND),
        badgeEnabled = enabled(NotificationPreferenceKeys.BADGE),
        lowBatteryThreshold = LowBatteryAlertPolicy.normalizedThreshold(
            store.getInt(NotificationPreferenceKeys.LOW_BATTERY_THRESHOLD)
                ?: LowBatteryAlertPolicy.DEFAULT_THRESHOLD,
        ),
    )

    private suspend fun enabled(key: String): Boolean = store.getBoolean(key) ?: DEFAULT_ENABLED

    private suspend fun hasExistingDiscoveryChoices(): Boolean =
        store.getBoolean(NotificationPreferenceKeys.DISCOVERY_CONTACT) != null ||
            store.getBoolean(NotificationPreferenceKeys.DISCOVERY_REPEATER) != null ||
            store.getBoolean(NotificationPreferenceKeys.DISCOVERY_ROOM) != null

    suspend fun invalidate() = mutex.withLock { invalidateLocked() }

    private fun invalidateLocked() {
        cached = null
        refreshedAt = Double.NEGATIVE_INFINITY
        cachedGeneration = Long.MIN_VALUE
    }

    private companion object {
        const val CACHE_TTL_SECONDS = 5.0
        const val DEFAULT_ENABLED = true
    }
}

@SingleIn(AppScope::class)
class StoredNotificationPreferences(store: PreferencesStore, now: () -> Double) : NotificationPreferencesProvider {
    @Inject
    constructor(store: PreferencesStore, clock: AppClock) : this(store, { clock.nowEpochSeconds() })
    private val cache = NotificationPreferenceCache(store, now)

    override suspend fun snapshot(): NotificationPreferencesSnapshot = cache.snapshot()

    suspend fun invalidate() = cache.invalidate()

    suspend fun setContactMessagesEnabled(value: Boolean) =
        cache.write(NotificationPreferenceKeys.CONTACT_MESSAGES, value)

    suspend fun setChannelMessagesEnabled(value: Boolean) =
        cache.write(NotificationPreferenceKeys.CHANNEL_MESSAGES, value)

    suspend fun setRoomMessagesEnabled(value: Boolean) = cache.write(NotificationPreferenceKeys.ROOM_MESSAGES, value)

    suspend fun setReactionsEnabled(value: Boolean) = cache.write(NotificationPreferenceKeys.REACTIONS, value)

    suspend fun setLowBatteryEnabled(value: Boolean) = cache.write(NotificationPreferenceKeys.LOW_BATTERY, value)

    suspend fun setNewContactDiscoveredEnabled(value: Boolean) = cache.writeDiscoveryParent(value)

    suspend fun setDiscoveryContactEnabled(value: Boolean) =
        cache.write(NotificationPreferenceKeys.DISCOVERY_CONTACT, value)

    suspend fun setDiscoveryRepeaterEnabled(value: Boolean) =
        cache.write(NotificationPreferenceKeys.DISCOVERY_REPEATER, value)

    suspend fun setDiscoveryRoomEnabled(value: Boolean) = cache.write(NotificationPreferenceKeys.DISCOVERY_ROOM, value)

    suspend fun setSoundEnabled(value: Boolean) = cache.write(NotificationPreferenceKeys.SOUND, value)

    suspend fun setBadgeEnabled(value: Boolean) = cache.write(NotificationPreferenceKeys.BADGE, value)

    suspend fun setLowBatteryThreshold(value: Int) = cache.writeInt(
        NotificationPreferenceKeys.LOW_BATTERY_THRESHOLD,
        LowBatteryAlertPolicy.normalizedThreshold(value),
    )
}

internal object SyncNotificationSuppressionWatchdog {
    val TIMEOUT: Duration = 120.seconds

    const val FIRED_LINE: String =
        "[Sync] Notification suppression watchdog fired after 120s - force clearing"

    suspend fun awaitThenForceClear(
        stillSuppressing: () -> Boolean,
        clear: () -> Unit,
        log: (String) -> Unit,
        timeout: Duration = TIMEOUT,
    ) {
        delay(timeout)
        if (!stillSuppressing()) return
        log(FIRED_LINE)
        clear()
    }
}
