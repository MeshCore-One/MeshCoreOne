package one.meshcore.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.contact.CONTACT_FLOOD_PATH_SENTINEL
import one.meshcore.model.ChannelKind
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.ChatRoute
import one.meshcore.remotenode.ui.NeighborPrefixResolver
import one.meshcore.rustffi.PublicKey
import one.meshcore.text.extendedGraphemeCount

data class ChannelSenderIndex(val senders: List<ContactDto> = emptyList(), val order: Map<String, UInt> = emptyMap()) {
    fun adding(senderName: String?, radioID: Uuid, timestamp: Long): ChannelSenderIndex {
        val name = normalizedSenderName(senderName) ?: return this
        val merged = order + (name to maxOf(timestamp.toUInt(), order[name] ?: 0u))
        if (senders.any { it.name == name }) return copy(order = merged)
        return ChannelSenderIndex(senders = senders + syntheticSenderContact(name, radioID), order = merged)
    }

    companion object {
        val EMPTY = ChannelSenderIndex()

        private const val MAX_SENDER_NAME_LENGTH = 128

        fun from(messages: List<MessageDto>, radioID: Uuid): ChannelSenderIndex =
            messages.fold(EMPTY) { index, message ->
                index.adding(message.senderNodeName, radioID, message.timestamp)
            }

        private fun normalizedSenderName(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty() || extendedGraphemeCount(trimmed) > MAX_SENDER_NAME_LENGTH) return null
            return trimmed
        }

        private fun syntheticSenderContact(name: String, radioID: Uuid): ContactDto = ContactDto(
            id = stableUuid(name),
            radioID = radioID,
            publicKey = ByteArray(0),
            name = name,
            typeRawValue = ContactType.CHAT.raw,
            flags = 0,
            outPathLength = CONTACT_FLOOD_PATH_SENTINEL,
            outPath = ByteArray(0),
            lastAdvertTimestamp = 0,
            latitude = 0.0,
            longitude = 0.0,
            lastModified = 0,
            isBlocked = false,
            isMuted = false,
            isFavorite = false,
            unreadCount = 0,
        )
    }
}

internal fun stableUuid(text: String): Uuid {
    var evenHash = DJB2_SEED
    var oddHash = DJB2_SEED
    text.encodeToByteArray().forEachIndexed { index, byte ->
        val value = (byte.toLong() and BYTE_MASK)
        if (index % 2 == 0) {
            evenHash = (evenHash shl DJB2_SHIFT) + evenHash + value
        } else {
            oddHash = (oddHash shl DJB2_SHIFT) + oddHash + value
        }
    }
    val bytes = ByteArray(UUID_BYTES) { index ->
        val source = if (index < UUID_BYTES / 2) evenHash else oddHash
        ((source ushr ((index % (UUID_BYTES / 2)) * BITS_PER_BYTE)) and BYTE_MASK).toByte()
    }
    return Uuid.fromBytes(bytes)
}

private const val DJB2_SEED = 5381L
private const val DJB2_SHIFT = 5
private const val BYTE_MASK = 0xFFL
private const val BITS_PER_BYTE = 8
private const val UUID_BYTES = 16

internal const val HASHTAG_CHANNEL_PREFIX = "#"

val ChannelDto.isEncryptedChannel: Boolean
    get() = kind == ChannelKind.PRIVATE

fun composerShowsEncryptedLock(conversationID: ChatConversationID, channel: ChannelDto?): Boolean =
    when (conversationID.conversation) {
        is ChatConversationID.ConversationKey.Dm -> true
        is ChatConversationID.ConversationKey.Channel -> channel?.isEncryptedChannel == true
    }

object ChannelSenderTableStore {
    class Storage {
        var tablesByRadioID: Map<Uuid, ChannelSenderTables> = emptyMap()
    }

    private val isolation = ProcessIsolation { Storage() }

    internal var isolatedStorage: Storage?
        get() = isolation.isolatedStorage
        set(value) {
            isolation.isolatedStorage = value
        }

    private val storage: Storage
        get() = isolation.storage

    fun replace(radioID: Uuid, tables: ChannelSenderTables) {
        storage.tablesByRadioID = storage.tablesByRadioID + (radioID to tables)
    }

    fun tables(radioID: Uuid?): ChannelSenderTables {
        if (radioID == null) return ChannelSenderTables.EMPTY
        return storage.tablesByRadioID[radioID] ?: ChannelSenderTables.EMPTY
    }

    fun withIsolatedStorage(block: () -> Unit) = isolation.withIsolatedStorage(block)

    suspend fun <T> withIsolatedStorageSuspending(block: suspend () -> T): T =
        isolation.withIsolatedStorageSuspending(block)
}

class ChannelSlotGenerationTracker {
    private val _generations = MutableStateFlow<Map<ChatConversationID, Int>>(emptyMap())

    val generations: StateFlow<Map<ChatConversationID, Int>> = _generations.asStateFlow()

    fun generation(id: ChatConversationID): Int = _generations.value[id] ?: 0

    fun bump(radioID: Uuid, channelIDs: Set<Uuid>) {
        if (channelIDs.isEmpty()) return
        _generations.update { current ->
            val next = current.toMutableMap()
            for (channelID in channelIDs) {
                val id = ChatConversationID.channel(radioID, channelID)
                next[id] = (next[id] ?: 0) + 1
            }
            next
        }
    }
}

suspend fun applyChannelSlotOccupantChanged(
    radioID: Uuid,
    channelIDs: Set<Uuid>,
    draftEditors: ChatDraftEditors,
    registry: ChatCoordinatorRegistry?,
    generations: ChannelSlotGenerationTracker,
    clearQuickReplyChannelDrafts: suspend (Uuid, Set<Uuid>) -> Unit = { _, _ -> },
) {
    draftEditors.retireChannelDrafts(radioID, channelIDs)
    clearQuickReplyChannelDrafts(radioID, channelIDs)
    for (channelID in channelIDs) {
        registry?.remove(ChatConversationID.channel(radioID, channelID))
    }
    generations.bump(radioID, channelIDs)
}

suspend fun shouldCloseOpenChannelChat(
    selected: ChatRoute?,
    radioID: Uuid,
    changedSlots: Set<Int>,
    resolveChannel: suspend (Uuid) -> ChannelDto?,
): Boolean {
    val route = selected as? ChatRoute.Channel ?: return false
    val channelId = route.channel.idOrNull ?: return true
    val channel = resolveChannel(channelId) ?: return true
    return channel.radioID == radioID && channel.slotIndex in changedSlots
}

data class ChannelSenderTables(
    val contacts: List<ContactDto> = emptyList(),
    val nicknamesByLoweredName: Map<String, String> = emptyMap(),
    val incomingAvatars: Map<String, IncomingAvatarIdentity> = emptyMap(),
    val contactsByPublicKey: Map<PublicKey, ContactDto> = emptyMap(),
) {
    companion object {
        val EMPTY = ChannelSenderTables()

        fun from(contacts: List<ContactDto>): ChannelSenderTables {
            val counts = contacts.groupingBy { it.name.lowercase() }.eachCount()
            val lookup = buildMap {
                contacts.forEach { contact ->
                    val key = contact.name.lowercase()
                    val nickname = contact.nickname
                    if (counts[key] == 1 && !nickname.isNullOrEmpty()) put(key, nickname)
                }
            }
            val byPublicKey = buildMap {
                contacts.forEach { contact ->
                    if (contact.publicKey.size == PublicKey.BYTE_LENGTH) {
                        put(PublicKey.fromBytes(contact.publicKey), contact)
                    }
                }
            }
            return ChannelSenderTables(
                contacts = contacts,
                nicknamesByLoweredName = lookup,
                incomingAvatars = IncomingAvatarIdentity.identitiesFrom(contacts),
                contactsByPublicKey = byPublicKey,
            )
        }
    }
}

object ChannelSenderNameResolver {
    private const val HEX_FALLBACK_PREFIX_BYTES = 2

    fun resolve(message: MessageDto, tables: ChannelSenderTables, unknownLabel: String): NodeNameResolution =
        namedSender(message.senderNodeName, tables) ?: prefixResolution(message, tables, unknownLabel)

    private fun namedSender(senderName: String?, tables: ChannelSenderTables): NodeNameResolution? {
        if (senderName.isNullOrEmpty()) return null
        return NodeNameResolution(
            displayName = senderName,
            matchKind = NodeNameMatchKind.EXACT,
            unverifiedNickname = tables.nicknamesByLoweredName[senderName.lowercase()],
        )
    }

    private fun prefixResolution(
        message: MessageDto,
        tables: ChannelSenderTables,
        unknownLabel: String,
    ): NodeNameResolution {
        val prefix = message.senderKeyPrefix ?: return unresolved(unknownLabel)
        val byPrefix = NeighborPrefixResolver.resolve(prefix, tables.contacts)
        if (byPrefix.matchKind != NodeNameMatchKind.UNRESOLVED) return byPrefix
        return hexOrUnknown(prefix, unknownLabel)
    }

    private fun hexOrUnknown(prefix: ByteArray, unknownLabel: String): NodeNameResolution {
        if (prefix.size >= HEX_FALLBACK_PREFIX_BYTES) {
            return NodeNameResolution(
                displayName = prefix.copyOf(HEX_FALLBACK_PREFIX_BYTES).toUppercaseHex(),
                matchKind = NodeNameMatchKind.UNRESOLVED,
            )
        }
        return unresolved(unknownLabel)
    }

    private fun unresolved(label: String): NodeNameResolution =
        NodeNameResolution(displayName = label, matchKind = NodeNameMatchKind.UNRESOLVED)
}

fun channelAwareSenderResolver(tables: () -> ChannelSenderTables, unknownLabel: () -> String) =
    SenderNameResolver { message ->
        if (message.channelID != null) {
            ChannelSenderNameResolver.resolve(message, tables(), unknownLabel())
        } else {
            NodeNameResolution(message.senderNodeName.orEmpty(), NodeNameMatchKind.UNRESOLVED)
        }
    }

fun channelAwareSenderResolver(tables: () -> ChannelSenderTables, unknownLabel: String) =
    channelAwareSenderResolver(tables) { unknownLabel }
