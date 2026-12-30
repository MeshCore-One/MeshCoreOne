package one.meshcore.chat

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessagePayloadKind
import one.meshcore.chat.text.ChannelSenderDisplay
import one.meshcore.chat.text.normalizeChannelSenderName
import one.meshcore.model.ChannelKind
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.ChatRoute
import one.meshcore.remotenode.ui.NeighborPrefixResolver
import one.meshcore.rustffi.PublicKey

@Immutable
data class ChannelSenderIndex(
    val senders: List<ChannelSenderDisplay> = emptyList(),
    val order: Map<String, UInt> = emptyMap(),
) {
    fun adding(senderName: String?, timestamp: Long, isMeshSeqDatagram: Boolean = false): ChannelSenderIndex {
        val normalized = normalizeChannelSenderName(senderName ?: return this, isMeshSeqDatagram) ?: return this
        val merged = order + (normalized.matchKey to maxOf(timestamp.toUInt(), order[normalized.matchKey] ?: 0u))
        if (senders.any { it.matchKey == normalized.matchKey }) return copy(order = merged)
        return ChannelSenderIndex(senders = senders + normalized, order = merged)
    }

    companion object {
        val EMPTY = ChannelSenderIndex()

        fun from(messages: List<MessageDto>): ChannelSenderIndex = messages.fold(EMPTY) { index, message ->
            index.adding(
                senderName = message.senderNodeName,
                timestamp = message.timestamp,
                isMeshSeqDatagram = message.payloadKind == MessagePayloadKind.MESH_SEQ,
            )
        }
    }
}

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
            val keyed = contacts.map { contact ->
                contact to (normalizeChannelSenderName(contact.name)?.matchKey ?: contact.name.lowercase())
            }
            val counts = keyed.groupingBy { it.second }.eachCount()
            val lookup = buildMap {
                keyed.forEach { (contact, key) ->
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
        val matchKey = normalizeChannelSenderName(senderName)?.matchKey ?: senderName.lowercase()
        return NodeNameResolution(
            displayName = senderName,
            matchKind = NodeNameMatchKind.EXACT,
            unverifiedNickname = tables.nicknamesByLoweredName[matchKey],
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
