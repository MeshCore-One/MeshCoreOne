package one.meshcore.room

import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.chat.ConversationListStore
import one.meshcore.connection.mapNodeError
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.StatusResponse
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.model.ContactType
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.remotenode.MeshError
import one.meshcore.remotenode.NodeCliCoordinator
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.RemoteOperationTimeoutPolicy
import one.meshcore.remotenode.isAdmin
import one.meshcore.remotenode.isRoom
import one.meshcore.remotenode.requestRemoteStatus
import one.meshcore.remotenode.requestRemoteTelemetry
import one.meshcore.remotenode.sendCLICommand
import one.meshcore.remotenode.sendKeepAlive
import one.meshcore.remotenode.sendRawCLICommand
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.settings.CommandAuditLogger
import one.meshcore.settings.PersistentLogger
import one.meshcore.textrules.RoomTextRulesFilter
import kotlin.time.Duration

class RoomAdminService(
    private val store: RoomStore,
    private val cliCoordinator: NodeCliCoordinator? = null,
    private val engine: RustRuntimeHost,
    @Suppress("UNUSED_PARAMETER") auditLogger: CommandAuditLogger = CommandAuditLogger(),
    @Suppress("UNUSED_PARAMETER") logger: PersistentLogger? = null,
) {
    private val host: RustRuntimeHost get() = engine

    suspend fun requestStatus(
        sessionID: Uuid,
        priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
    ): StatusResponse {
        val roomSession = store.fetchSession(sessionID) ?: throw RoomServerError.SessionNotFound
        return mapNodeError { host.requestRemoteStatus(roomSession.publicKey, ContactType.ROOM, priority) }
    }

    suspend fun requestTelemetry(
        sessionID: Uuid,
        priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
    ): TelemetryResponse {
        val roomSession = store.fetchSession(sessionID) ?: throw RoomServerError.SessionNotFound
        return mapNodeError { host.requestRemoteTelemetry(roomSession.publicKey, priority) }
    }

    suspend fun sendCommand(
        sessionID: Uuid,
        command: String,
        timeout: Duration = RemoteOperationTimeoutPolicy.DEFAULT_CLI,
    ): String {
        val roomSession = requireAdminSession(sessionID)
        return requireCliCoordinator().sendCLICommand(roomSession.id, command, timeout)
    }

    suspend fun sendRawCommand(
        sessionID: Uuid,
        command: String,
        timeout: Duration = RemoteOperationTimeoutPolicy.DEFAULT_CLI,
    ): String {
        val roomSession = requireAdminSession(sessionID)
        return requireCliCoordinator().sendRawCLICommand(roomSession.id, command, timeout)
    }

    private suspend fun requireAdminSession(sessionID: Uuid): RemoteNodeSessionDto {
        val roomSession = store.fetchSession(sessionID) ?: throw RoomServerError.SessionNotFound
        if (!roomSession.isRoom || !roomSession.isAdmin) throw RemoteNodeError.PermissionDenied
        return roomSession
    }

    private fun requireCliCoordinator(): NodeCliCoordinator = cliCoordinator ?: throw MeshError.NotConnected
}

// Logs out before removing the radio contact so a failed logout stays addressable for retry.
class RoomLeavingConversationListStore(
    private val base: ConversationListStore,
    private val roomServerService: RoomServerService,
    private val removeContact: suspend (radioID: Uuid, publicKey: ByteArray) -> Unit,
    private val refreshBadge: suspend () -> Unit,
) : ConversationListStore by base {
    override suspend fun leaveRoom(session: RemoteNodeSessionDto) {
        roomServerService.leaveRoom(session.id, session.publicKey)
        removeContact(session.radioID, session.publicKey)
        refreshBadge()
    }
}

data class RoomServerEdges(
    val newId: (() -> Uuid)? = null,
    val now: (() -> Long)? = null,
    val auditLogger: CommandAuditLogger = CommandAuditLogger(),
    val logger: PersistentLogger? = null,
    val textRules: RoomTextRulesFilter? = null,
    val discoverPath: (suspend (radioID: Uuid, publicKey: ByteArray) -> Boolean)? = null,
)

sealed class RoomServerError(message: String) : Exception(message) {
    object NotConnected : RoomServerError("Not connected to device.")
    object SessionNotFound : RoomServerError("Room session not found.")
    data class SendFailed(val reason: String) : RoomServerError("Send failed: $reason")
    object PermissionDenied : RoomServerError("Permission denied.")
    object InvalidResponse : RoomServerError("Invalid response from device.")
    data class SessionError(val error: MeshError) : RoomServerError(error.message ?: "session error")
}

sealed interface RoomServerEvent {
    data class StatusUpdated(val messageID: Uuid, val status: MessageStatus) : RoomServerEvent

    data class ConnectionRecovered(val sessionID: Uuid) : RoomServerEvent

    data class MessageReceived(val message: RoomMessageDto, val sessionID: Uuid) : RoomServerEvent
}

fun RoomServerEvent.shouldRefreshFailedSendIndicators(hasFailedSendBadges: Boolean): Boolean = when (this) {
    is RoomServerEvent.StatusUpdated ->
        status == MessageStatus.FAILED || hasFailedSendBadges
    else -> false
}

data class RoomServerLogin(
    val rememberPassword: Boolean = true,
    val useFloodOverride: Boolean = false,
    val onRetryingViaFlood: (suspend () -> Unit)? = null,
)

data class RoomMessageRetry(val maxAttempts: Int, val floodAfter: Int, val maxFloodAttempts: Int) {
    companion object {
        private const val INITIAL_ATTEMPTS = 4
        private const val FALLBACK_ATTEMPTS = 1
        val DEFAULT = RoomMessageRetry(INITIAL_ATTEMPTS + FALLBACK_ATTEMPTS, INITIAL_ATTEMPTS, FALLBACK_ATTEMPTS)
    }
}

suspend fun RoomServerService.refreshMessages(sessionID: Uuid) {
    val room = fetchSession(sessionID) ?: throw RoomServerError.SessionNotFound
    remoteNodeService.sendKeepAlive(room.id)
}

suspend fun RoomServerService.fetchMessages(sessionID: Uuid): List<RoomMessageDto> = store.fetchRoomMessages(sessionID)

suspend fun RoomServerService.fetchLatestMessages(sessionID: Uuid, limit: Int): List<RoomMessageDto> =
    store.fetchLatestRoomMessages(sessionID, limit)

suspend fun RoomServerService.fetchMessagesOlderThan(
    sessionID: Uuid,
    before: RoomMessageDto,
    limit: Int,
): List<RoomMessageDto> = store.fetchRoomMessagesOlderThan(
    sessionID = sessionID,
    timestamp = before.timestamp,
    createdAt = before.createdAt,
    id = before.id,
    limit = limit,
)

suspend fun RoomServerService.markAsRead(sessionID: Uuid) = store.resetRoomUnreadCount(sessionID)

suspend fun RoomServerService.markFailedSendsSeen(sessionID: Uuid) = store.markFailedSendsSeen(sessionID)

suspend fun RoomServerService.fetchSession(sessionID: Uuid): RemoteNodeSessionDto? =
    store.fetchSession(sessionID)?.takeIf { it.isRoom }

suspend fun RoomServerService.getConnectedSession(publicKeyPrefix: ByteArray): RemoteNodeSessionDto? =
    store.fetchSessionByPrefix(publicKeyPrefix)?.takeIf { it.isRoom && it.isConnected }

object RoomSettingCommand {
    const val GET_GUEST_PASSWORD: String = "get guest.password"
    const val GET_ALLOW_READ_ONLY: String = "get allow.read.only"
    const val GET_ADVERT_INTERVAL: String = "get advert.interval"
    const val GET_FLOOD_ADVERT_INTERVAL: String = "get flood.advert.interval"
    const val GET_FLOOD_MAX: String = "get flood.max"

    fun setGuestPassword(value: String): String = "set guest.password $value"
    fun setAllowReadOnly(on: Boolean): String = "set allow.read.only ${if (on) ON else OFF}"
    fun setAdvertInterval(minutes: Int): String = "set advert.interval $minutes"
    fun setFloodAdvertInterval(hours: Int): String = "set flood.advert.interval $hours"
    fun setFloodMax(hops: Int): String = "set flood.max $hops"

    private const val ON = "on"
    private const val OFF = "off"
}
