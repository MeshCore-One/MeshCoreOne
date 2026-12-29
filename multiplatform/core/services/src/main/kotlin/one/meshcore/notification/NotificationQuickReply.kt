package one.meshcore.notification

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.battery.BatteryDisplay
import one.meshcore.chat.ActiveChannel
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.reactions.ReactionNotice
import one.meshcore.connection.RadioConnectionState
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.ui.formatTemplate
import kotlin.jvm.JvmInline

suspend fun NotificationCoordinator.saveQuickReplyDraft(key: ConversationKey, text: String, radioID: Uuid? = null) =
    drafts.saveDraft(key, text, radioID)

suspend fun NotificationCoordinator.consumeQuickReplyDraft(
    key: ConversationKey,
    acceptsDraft: () -> Boolean = { true },
): String? = drafts.consumeDraft(key, acceptsDraft)

suspend fun NotificationCoordinator.clearQuickReplyChannelDrafts(radioID: Uuid, channelIDs: Set<Uuid>) =
    drafts.clearChannelDrafts(radioID, channelIDs)

suspend fun NotificationCoordinator.clearQuickReplyRadioDrafts(radioID: Uuid) = drafts.clearRadioDrafts(radioID)

suspend fun NotificationCoordinator.postQuickReplyFailed(key: ConversationKey, conversationName: String) {
    if (!isAuthorized()) return
    poster?.postQuickReplyFailed(QuickReplyFailedNotification(key, conversationName))
}

internal suspend fun NotificationCoordinator.postLowBatteryIfEnabled(
    radioID: Uuid,
    deviceName: String,
    percentage: Int,
    prefs: NotificationPreferencesSnapshot? = null,
): Boolean {
    if (!isAuthorized()) return false
    val resolvedPrefs = prefs ?: preferences.snapshot()
    if (!resolvedPrefs.lowBatteryEnabled) return false
    return poster?.postLowBattery(
        LowBatteryNotification(
            deviceName = deviceName,
            batteryPercentage = percentage,
            playSound = resolvedPrefs.soundEnabled,
            radioID = radioID,
        ),
    ) ?: false
}

internal suspend fun NotificationCoordinator.postReactionNotification(notice: ReactionNotice) {
    if (!isAuthorized() || suppressingNotifications) return
    if (!preferences.snapshot().reactionsEnabled) return
    val onOpenThread = isForeground &&
        when {
            notice.contactID != null -> activeConversation.activeContactID() == notice.contactID
            notice.channelID != null ->
                activeConversation.activeChannel() == ActiveChannel(notice.radioID, notice.channelID)
            else -> false
        }
    if (!NotificationGate.shouldPostReaction(onOpenThread)) return
    poster?.postReaction(
        ReactionNotification(
            reactorName = notice.reactorName,
            emoji = notice.emoji,
            messagePreview = notice.messagePreview,
            messageID = notice.messageID,
            contactID = notice.contactID,
            channelID = notice.channelID,
            radioID = notice.radioID,
            playSound = preferences.snapshot().soundEnabled,
        ),
    )
}

internal suspend fun NotificationCoordinator.postNewContactNotification(
    contactID: Uuid,
    contactName: String?,
    contactType: ContactType,
) {
    if (!isAuthorized() || suppressingNotifications) return
    val prefs = preferences.snapshot()
    if (!prefs.newContactDiscoveredEnabled) return
    val typeEnabled = when (contactType) {
        ContactType.CHAT, ContactType.SENSOR -> prefs.discoveryContactEnabled
        ContactType.REPEATER -> prefs.discoveryRepeaterEnabled
        ContactType.ROOM -> prefs.discoveryRoomEnabled
    }
    if (!typeEnabled) return
    poster?.postNewContact(
        NewContactNotification(contactID, contactName, contactType, playSound = prefs.soundEnabled),
    )
}

fun channelRowIdForNotification(channelsOnNotificationRadio: List<ChannelDto>, channelID: Uuid): Uuid? =
    channelsOnNotificationRadio.firstOrNull { it.id == channelID }?.id

fun markReadChatConversation(target: ConversationTarget, contactRadioId: Uuid?): ChatConversationID? = when (target) {
    is ConversationTarget.Direct ->
        contactRadioId?.let { ChatConversationID.dm(it, target.contactID) }
    is ConversationTarget.Channel ->
        ChatConversationID.channel(target.radioID, target.channelID)
    is ConversationTarget.Room -> null
}

suspend fun sendQuickReplyOnRadio(
    target: ConversationTarget,
    fetchContact: suspend (Uuid) -> ContactDto?,
    fetchChannel: suspend (Uuid) -> ChannelDto?,
    isConnectionReady: (Uuid) -> Boolean,
    sendDirect: suspend (ContactDto) -> Unit,
    sendChannel: suspend (ChannelDto) -> Unit,
): Boolean = when (target) {
    is ConversationTarget.Direct -> {
        val contact = fetchContact(target.contactID)
        if (contact == null || !isConnectionReady(contact.radioID)) {
            false
        } else {
            sendDirect(contact)
            true
        }
    }
    is ConversationTarget.Channel -> {
        val channel = fetchChannel(target.channelID)
        val slottedOnRadio = channel != null && channel.radioID == target.radioID && channel.isSlotted
        if (!slottedOnRadio || !isConnectionReady(target.radioID)) {
            false
        } else {
            sendChannel(channel)
            true
        }
    }
    is ConversationTarget.Room -> false
}

data class StatusQuerySnapshot(
    val appReady: Boolean,
    val state: RadioConnectionState,
    val connectedName: String?,
    val offlineName: String?,
    val battery: BatteryInfo?,
    val ocvArray: List<Int>,
)

data class StatusQueryCopies(
    val notReady: String,
    val connectedWithBattery: String,
    val connectedNoBattery: String,
    val connecting: String,
    val disconnectedNamed: String,
    val disconnectedUnknown: String,
    val radioFallbackName: String,
)

fun statusQueryDialogText(snapshot: StatusQuerySnapshot, copies: StatusQueryCopies): String = when {
    !snapshot.appReady -> copies.notReady
    snapshot.state.isConnected -> {
        val name = spokenRadioName(snapshot.connectedName, snapshot.offlineName, copies.radioFallbackName)
        val battery = snapshot.battery
        if (battery == null || !BatteryDisplay.isBatteryPresent(battery)) {
            formatTemplate(copies.connectedNoBattery, listOf(name))
        } else {
            val percent = BatteryDisplay.percent(battery, snapshot.ocvArray)
            formatTemplate(copies.connectedWithBattery, listOf(name, percent))
        }
    }
    snapshot.state is RadioConnectionState.Connecting -> {
        val name = spokenRadioName(null, snapshot.offlineName, copies.radioFallbackName)
        formatTemplate(copies.connecting, listOf(name))
    }
    else -> {
        val offline = snapshot.offlineName?.trim()?.takeIf { it.isNotEmpty() }
        if (offline != null) {
            formatTemplate(copies.disconnectedNamed, listOf(offline))
        } else {
            copies.disconnectedUnknown
        }
    }
}

private fun spokenRadioName(connectedName: String?, offlineName: String?, fallback: String): String =
    connectedName?.trim()?.takeIf { it.isNotEmpty() }
        ?: offlineName?.trim()?.takeIf { it.isNotEmpty() }
        ?: fallback

@Serializable
private data class StoredQuickReplyDraft(val text: String, val radioID: String? = null)

class QuickReplyDraftStore(
    private val preferences: PreferencesStore? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()
    private val drafts = mutableMapOf<String, StoredQuickReplyDraft>()
    private var hydrated = false

    suspend fun saveDraft(key: ConversationKey, text: String, radioID: Uuid? = null) = mutex.withLock {
        ensureHydratedLocked()
        val effectiveRadioID = radioID ?: (key.target() as? ConversationTarget.Channel)?.radioID
        drafts[key.value] = StoredQuickReplyDraft(text = text, radioID = effectiveRadioID?.value)
        persistLocked()
    }

    suspend fun consumeDraft(key: ConversationKey, acceptsDraft: () -> Boolean = { true }): String? = mutex.withLock {
        ensureHydratedLocked()
        if (!acceptsDraft()) return@withLock null
        val removed = drafts.remove(key.value) ?: return@withLock null
        persistLocked()
        removed.text
    }

    suspend fun clearChannelDrafts(radioID: Uuid, channelIDs: Set<Uuid>) {
        if (channelIDs.isEmpty()) return
        mutex.withLock {
            ensureHydratedLocked()
            var removedAny = false
            for (channelID in channelIDs) {
                if (drafts.remove(ConversationKey.channel(radioID, channelID).value) != null) {
                    removedAny = true
                }
            }
            if (removedAny) persistLocked()
        }
    }

    suspend fun clearRadioDrafts(radioID: Uuid) = mutex.withLock {
        ensureHydratedLocked()
        val channelPrefix = "$CHANNEL_PREFIX${radioID.value}:"
        val legacyChannelPrefix = "$CHANNEL_PREFIX${radioID.value}-"
        val removedAny = drafts.entries.removeAll { (key, entry) ->
            entry.radioID == radioID.value ||
                key.startsWith(channelPrefix) ||
                key.startsWith(legacyChannelPrefix)
        }
        if (removedAny) persistLocked()
    }

    private suspend fun ensureHydratedLocked() {
        if (hydrated) return
        hydrated = true
        val store = preferences ?: return
        val raw = withContext(ioDispatcher) { store.getString(PersistenceKeys.QUICK_REPLY_DRAFTS) } ?: return
        val decoded = try {
            json.decodeFromString<Map<String, StoredQuickReplyDraft>>(raw)
        } catch (_: SerializationException) {
            emptyMap()
        } catch (_: IllegalArgumentException) {
            emptyMap()
        }
        if (decoded.isNotEmpty()) {
            drafts.putAll(decoded)
        }
    }

    private suspend fun persistLocked() {
        val store = preferences ?: return
        val payload = if (drafts.isEmpty()) null else json.encodeToString(drafts.toMap())
        withContext(ioDispatcher) {
            if (payload == null) {
                store.remove(PersistenceKeys.QUICK_REPLY_DRAFTS)
            } else {
                store.putString(PersistenceKeys.QUICK_REPLY_DRAFTS, payload)
            }
        }
    }

    private companion object {
        const val CHANNEL_PREFIX = "channel-"
        val json = Json { ignoreUnknownKeys = true }
    }
}

@JvmInline
value class ConversationKey(val value: String) {
    fun target(): ConversationTarget? {
        val body = value
        return when {
            body.startsWith(DM_PREFIX) -> runCatching {
                ConversationTarget.Direct(Uuid.normalized(body.removePrefix(DM_PREFIX)))
            }.getOrNull()
            body.startsWith(CHANNEL_PREFIX) -> parseChannelKey(body.removePrefix(CHANNEL_PREFIX))
            body.startsWith(ROOM_PREFIX) -> runCatching {
                ConversationTarget.Room(Uuid.normalized(body.removePrefix(ROOM_PREFIX)))
            }.getOrNull()
            else -> null
        }
    }

    private fun parseChannelKey(rest: String): ConversationTarget.Channel? {
        val separator = rest.indexOf(CHANNEL_SEPARATOR)
        if (separator <= 0 || separator == rest.lastIndex) return null
        val radioHex = rest.substring(0, separator)
        val channelHex = rest.substring(separator + 1)
        val radioID = Uuid.parseOrNull(radioHex) ?: return null
        val channelID = Uuid.parseOrNull(channelHex) ?: return null
        return ConversationTarget.Channel(radioID, channelID)
    }

    companion object {
        const val DM_PREFIX = "dm-"
        const val CHANNEL_PREFIX = "channel-"
        const val ROOM_PREFIX = "room-"
        private const val CHANNEL_SEPARATOR = ':'

        fun direct(contactID: Uuid): ConversationKey = ConversationKey("$DM_PREFIX${contactID.value}")

        fun channel(radioID: Uuid, channelID: Uuid): ConversationKey =
            ConversationKey("$CHANNEL_PREFIX${radioID.value}$CHANNEL_SEPARATOR${channelID.value}")

        fun room(sessionID: Uuid): ConversationKey = ConversationKey("$ROOM_PREFIX${sessionID.value}")
    }
}

fun ConversationKey.carriesDirectMessageActions(): Boolean = target() is ConversationTarget.Direct

fun ChatConversationID.notificationKey(): ConversationKey = when (val key = conversation) {
    is ChatConversationID.ConversationKey.Dm -> ConversationKey.direct(key.contactID)
    is ChatConversationID.ConversationKey.Channel -> ConversationKey.channel(radioID, key.channelID)
}

sealed interface ConversationTarget {
    data class Direct(val contactID: Uuid) : ConversationTarget

    data class Channel(val radioID: Uuid, val channelID: Uuid) : ConversationTarget

    data class Room(val sessionID: Uuid) : ConversationTarget
}
