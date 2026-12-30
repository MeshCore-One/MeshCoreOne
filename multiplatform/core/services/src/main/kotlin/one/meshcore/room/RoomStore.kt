package one.meshcore.room

import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.chat.ChatSearchQuery
import one.meshcore.chat.ConversationSearchHit
import one.meshcore.model.Uuid

interface RoomOfflineHistoryStore {
    suspend fun fetchLatestRoomMessages(radioID: Uuid, sessionID: Uuid, limit: Int): List<RoomMessageDto>

    suspend fun fetchRoomMessagesOlderThan(
        radioID: Uuid,
        sessionID: Uuid,
        before: RoomMessageDto,
        limit: Int,
    ): List<RoomMessageDto>

    suspend fun markOfflineRoomViewed(sessionID: Uuid) {}
}

interface RoomReadStore : RoomOfflineHistoryStore {
    suspend fun fetchSessionById(sessionID: Uuid): RemoteNodeSessionDto?

    suspend fun fetchSessions(radioID: Uuid): List<RemoteNodeSessionDto>

    suspend fun fetchSessionByPublicKey(radioID: Uuid, publicKey: ByteArray): RemoteNodeSessionDto?

    suspend fun fetchSessionByPrefix(radioID: Uuid, prefix: ByteArray): RemoteNodeSessionDto?

    suspend fun fetchConnectedSessions(radioID: Uuid): List<RemoteNodeSessionDto>

    suspend fun fetchRoomMessage(id: Uuid): RoomMessageDto?

    suspend fun fetchRoomMessages(
        radioID: Uuid,
        sessionID: Uuid,
        limit: Int? = null,
        offset: Int? = null,
    ): List<RoomMessageDto>

    suspend fun searchRoomMessages(
        radioID: Uuid,
        sessionID: Uuid,
        query: ChatSearchQuery,
        limit: Int = 200,
    ): List<ConversationSearchHit>

    suspend fun fetchRoomMessagesOlderThan(
        radioID: Uuid,
        sessionID: Uuid,
        beforeTimestamp: Long,
        beforeCreatedAt: Double,
        beforeId: Uuid,
        limit: Int,
    ): List<RoomMessageDto>

    suspend fun resetRoomUnreadCount(sessionID: Uuid)

    suspend fun clearRoomConversation(sessionID: Uuid) {}

    suspend fun markFailedSendsSeen(sessionID: Uuid)
}

interface RoomStore : RoomMessageStore {

    suspend fun fetchSession(id: Uuid): RemoteNodeSessionDto?

    suspend fun fetchSessionByPrefix(prefix: ByteArray): RemoteNodeSessionDto?

    suspend fun fetchSessions(radioID: Uuid): List<RemoteNodeSessionDto>

    suspend fun resetRoomUnreadCount(sessionID: Uuid)

    suspend fun clearRoomConversation(sessionID: Uuid) {}

    suspend fun markFailedSendsSeen(sessionID: Uuid) {}

    suspend fun findContactNameByKeyPrefix(keyPrefix: ByteArray): String?

    suspend fun contactFloodRouted(radioID: Uuid, publicKey: ByteArray): Boolean?
}
