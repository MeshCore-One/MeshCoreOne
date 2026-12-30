package one.meshcore.room

import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.chat.ConversationListStore
import one.meshcore.connection.mapNodeError
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.StatusResponse
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.model.ContactType
import one.meshcore.model.RoomMessageStatus
import one.meshcore.model.Uuid
import one.meshcore.remotenode.MeshError
import one.meshcore.remotenode.NodeCliCoordinator
import one.meshcore.remotenode.RemoteAdminTargetStore
import one.meshcore.remotenode.RemoteAdvertOutcome
import one.meshcore.remotenode.RemoteClockReading
import one.meshcore.remotenode.RemoteClockSyncOutcome
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.RemoteOperationTimeoutPolicy
import one.meshcore.remotenode.changeRemoteAdminPasswordOp
import one.meshcore.remotenode.decodeAndZeroizeSecret
import one.meshcore.remotenode.execRemoteOp
import one.meshcore.remotenode.fetchRemoteClockOp
import one.meshcore.remotenode.forceRemoteAdvertOp
import one.meshcore.remotenode.isAdmin
import one.meshcore.remotenode.isRoom
import one.meshcore.remotenode.powerOffRemoteNodeOp
import one.meshcore.remotenode.rebootRemoteNodeOp
import one.meshcore.remotenode.requestRemoteStatus
import one.meshcore.remotenode.requestRemoteTelemetry
import one.meshcore.remotenode.sendCLICommand
import one.meshcore.remotenode.sendKeepAlive
import one.meshcore.remotenode.sendRawCLICommand
import one.meshcore.remotenode.syncRemoteClockOp
import one.meshcore.remotenode.withZeroizedSecret
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.settings.CommandAuditLogger
import one.meshcore.settings.PersistentLogger
import one.meshcore.textrules.RoomTextRulesFilter
import kotlin.time.Duration

class RoomAdminService(
    private val memberships: RoomMembershipStore,
    private val adminTargets: RemoteAdminTargetStore? = null,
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
        val publicKey = memberships.fetchMembershipById(sessionID)?.publicKey
            ?: adminTargets?.fetchTargetById(sessionID)?.publicKey
            ?: throw RoomServerError.SessionNotFound
        return mapNodeError { host.requestRemoteStatus(publicKey, ContactType.ROOM, priority) }
    }

    suspend fun requestTelemetry(
        sessionID: Uuid,
        priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
    ): TelemetryResponse {
        val publicKey = memberships.fetchMembershipById(sessionID)?.publicKey
            ?: adminTargets?.fetchTargetById(sessionID)?.publicKey
            ?: throw RoomServerError.SessionNotFound
        return mapNodeError { host.requestRemoteTelemetry(publicKey, priority) }
    }

    suspend fun sendCommand(
        sessionID: Uuid,
        command: String,
        timeout: Duration = RemoteOperationTimeoutPolicy.DEFAULT_CLI,
    ): String {
        val targetId = requireAdminSession(sessionID)
        return requireCliCoordinator().sendCLICommand(targetId, command, timeout)
    }

    suspend fun sendRawCommand(
        sessionID: Uuid,
        command: String,
        timeout: Duration = RemoteOperationTimeoutPolicy.DEFAULT_CLI,
    ): String {
        val targetId = requireAdminSession(sessionID)
        return requireCliCoordinator().sendRawCLICommand(targetId, command, timeout)
    }

    suspend fun getGuestPassword(sessionID: Uuid): String {
        val targetId = requireAdminSession(sessionID)
        return host.execRemoteOp { rt, c -> rt.getRoomGuestPassword(targetId.toFfiBytes(), c) }
            .decodeAndZeroizeSecret()
    }

    suspend fun setGuestPassword(sessionID: Uuid, password: String) {
        val targetId = requireAdminSession(sessionID)
        withZeroizedSecret(password) { bytes ->
            host.execRemoteOp { rt, c -> rt.setRoomGuestPassword(targetId.toFfiBytes(), bytes, c) }
        }
    }

    suspend fun getAllowReadOnly(sessionID: Uuid): Boolean {
        val targetId = requireAdminSession(sessionID)
        return host.execRemoteOp { rt, c -> rt.getRoomAllowReadOnly(targetId.toFfiBytes(), c) }
    }

    suspend fun setAllowReadOnly(sessionID: Uuid, allow: Boolean) {
        val targetId = requireAdminSession(sessionID)
        host.execRemoteOp { rt, c -> rt.setRoomAllowReadOnly(targetId.toFfiBytes(), allow, c) }
    }

    suspend fun changeAdminPassword(sessionID: Uuid, newPassword: String) {
        val targetId = requireAdminSession(sessionID)
        host.changeRemoteAdminPasswordOp(targetId, newPassword)
    }

    suspend fun fetchClock(sessionID: Uuid): RemoteClockReading {
        val targetId = requireAdminSession(sessionID)
        return host.fetchRemoteClockOp(targetId)
    }

    suspend fun syncClock(sessionID: Uuid): RemoteClockSyncOutcome {
        val targetId = requireAdminSession(sessionID)
        return host.syncRemoteClockOp(targetId)
    }

    suspend fun forceAdvert(sessionID: Uuid): RemoteAdvertOutcome {
        val targetId = requireAdminSession(sessionID)
        return host.forceRemoteAdvertOp(targetId)
    }

    suspend fun reboot(sessionID: Uuid) {
        val targetId = requireAdminSession(sessionID)
        host.rebootRemoteNodeOp(targetId)
    }

    suspend fun powerOff(sessionID: Uuid) {
        val targetId = requireAdminSession(sessionID)
        host.powerOffRemoteNodeOp(targetId)
    }

    private suspend fun requireAdminSession(sessionID: Uuid): Uuid {
        val membership = memberships.fetchMembershipById(sessionID)
        if (membership != null) {
            if (!membership.isAdmin) throw RemoteNodeError.PermissionDenied
            return membership.id
        }
        val target = adminTargets?.fetchTargetById(sessionID) ?: throw RoomServerError.SessionNotFound
        if (!target.isRoom || !target.isAdmin) throw RemoteNodeError.PermissionDenied
        return target.id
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
    override suspend fun leaveRoom(room: RoomMembershipDto) {
        roomServerService.leaveRoom(room.id, room.publicKey)
        removeContact(room.radioID, room.publicKey)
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
    data class StatusUpdated(val messageID: Uuid, val status: RoomMessageStatus) : RoomServerEvent

    data class ConnectionRecovered(val sessionID: Uuid) : RoomServerEvent

    data class MessageReceived(val message: RoomMessageDto, val sessionID: Uuid) : RoomServerEvent
}

fun RoomServerEvent.shouldRefreshFailedSendIndicators(hasFailedSendBadges: Boolean): Boolean = when (this) {
    is RoomServerEvent.StatusUpdated ->
        status.hasFailed || hasFailedSendBadges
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

suspend fun RoomServerService.refreshMessages(roomMembershipID: Uuid) {
    val room = fetchSession(roomMembershipID) ?: throw RoomServerError.SessionNotFound
    remoteNodeService.sendKeepAlive(room.id)
}

suspend fun RoomServerService.fetchMessages(radioID: Uuid, roomMembershipID: Uuid): List<RoomMessageDto> =
    store.fetchRoomMessages(radioID, roomMembershipID)

suspend fun RoomServerService.fetchLatestMessages(
    radioID: Uuid,
    roomMembershipID: Uuid,
    limit: Int,
): List<RoomMessageDto> = store.fetchLatestRoomMessages(radioID, roomMembershipID, limit)

suspend fun RoomServerService.fetchMessagesOlderThan(
    radioID: Uuid,
    roomMembershipID: Uuid,
    before: RoomMessageDto,
    limit: Int,
): List<RoomMessageDto> = store.fetchRoomMessagesOlderThan(
    radioID = radioID,
    roomMembershipID = roomMembershipID,
    before = before,
    limit = limit,
)

suspend fun RoomServerService.markAsRead(roomMembershipID: Uuid) = store.resetRoomUnreadCount(roomMembershipID)

suspend fun RoomServerService.markFailedSendsSeen(roomMembershipID: Uuid) = store.markFailedSendsSeen(roomMembershipID)

suspend fun RoomServerService.fetchSession(roomMembershipID: Uuid): RoomMembershipDto? =
    store.fetchMembershipById(roomMembershipID)

suspend fun RoomServerService.getConnectedSession(radioID: Uuid, publicKeyPrefix: ByteArray): RoomMembershipDto? =
    store.fetchMembershipByPrefix(radioID, publicKeyPrefix)?.takeIf { it.isConnected }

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
