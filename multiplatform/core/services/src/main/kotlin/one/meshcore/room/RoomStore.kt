package one.meshcore.room

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.chat.ChatSearchQuery
import one.meshcore.chat.ConversationSearchHit
import one.meshcore.contact.PrefixMatch
import one.meshcore.model.Uuid

interface RoomMembershipStore : RoomOfflineHistoryStore {
    fun observeMemberships(radioID: Uuid): Flow<List<RoomMembershipDto>> = emptyFlow()

    suspend fun fetchMembershipById(roomMembershipID: Uuid): RoomMembershipDto?

    suspend fun fetchMemberships(radioID: Uuid): List<RoomMembershipDto>

    suspend fun fetchConnectedMemberships(radioID: Uuid): List<RoomMembershipDto>

    suspend fun fetchMembershipByPublicKey(radioID: Uuid, publicKey: ByteArray): RoomMembershipDto?

    suspend fun fetchMembershipByPrefix(radioID: Uuid, prefix: ByteArray): RoomMembershipDto?

    suspend fun fetchRoomMessage(id: Uuid): RoomMessageDto?

    suspend fun fetchRoomMessages(
        radioID: Uuid,
        roomMembershipID: Uuid,
        limit: Int? = null,
        offset: Int? = null,
    ): List<RoomMessageDto>

    override suspend fun fetchLatestRoomMessages(
        radioID: Uuid,
        roomMembershipID: Uuid,
        limit: Int,
    ): List<RoomMessageDto>

    override suspend fun fetchRoomMessagesOlderThan(
        radioID: Uuid,
        roomMembershipID: Uuid,
        before: RoomMessageDto,
        limit: Int,
    ): List<RoomMessageDto>

    suspend fun fetchRoomMessagesOlderThan(
        radioID: Uuid,
        roomMembershipID: Uuid,
        beforeTimestamp: Long,
        beforeCreatedAt: Double,
        beforeId: Uuid,
        limit: Int,
    ): List<RoomMessageDto>

    suspend fun searchRoomMessages(
        radioID: Uuid,
        roomMembershipID: Uuid,
        query: ChatSearchQuery,
        limit: Int = 200,
    ): List<ConversationSearchHit>

    suspend fun resetRoomUnreadCount(roomMembershipID: Uuid)

    suspend fun clearRoomConversation(roomMembershipID: Uuid) {}

    suspend fun markFailedSendsSeen(roomMembershipID: Uuid)

    override suspend fun markOfflineRoomViewed(roomMembershipID: Uuid) {
        resetRoomUnreadCount(roomMembershipID)
        markFailedSendsSeen(roomMembershipID)
    }

    suspend fun findContactByPrefix(radioID: Uuid, keyPrefix: ByteArray): PrefixMatch = PrefixMatch.None

    suspend fun findContactNameByKeyPrefix(radioID: Uuid, keyPrefix: ByteArray): String? =
        (findContactByPrefix(radioID, keyPrefix) as? PrefixMatch.Unique)?.contact?.let { c ->
            c.nickname?.takeIf(String::isNotBlank) ?: c.name
        }

    suspend fun contactFloodRouted(radioID: Uuid, publicKey: ByteArray): Boolean? = null
}

interface RoomOfflineHistoryStore {
    suspend fun fetchLatestRoomMessages(radioID: Uuid, roomMembershipID: Uuid, limit: Int): List<RoomMessageDto>

    suspend fun fetchRoomMessagesOlderThan(
        radioID: Uuid,
        roomMembershipID: Uuid,
        before: RoomMessageDto,
        limit: Int,
    ): List<RoomMessageDto>

    suspend fun markOfflineRoomViewed(roomMembershipID: Uuid) {}
}
