package one.meshcore.room

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.backup.RoomPostAuthor
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.model.RoomMessageStatus
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.RemoteNodeEvent
import one.meshcore.remotenode.RemoteNodeService
import one.meshcore.remotenode.canPost
import one.meshcore.remotenode.execRemoteOp
import one.meshcore.remotenode.executeLogin
import one.meshcore.remotenode.toRemoteNodeError
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.settings.PersistentLogger
import uniffi.mc1_app.LoginPasswordPersistence
import uniffi.mc1_app.LoginPasswordSource
import uniffi.mc1_app.OpError
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiRemoteLoginTarget
import uniffi.mc1_ffi.roomMessageDedupKey
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import one.meshcore.remotenode.startSessionKeepAlive as startRemoteNodeKeepAlive
import one.meshcore.remotenode.stopSessionKeepAlive as stopRemoteNodeKeepAlive

internal const val AUTHOR_KEY_PREFIX_BYTES: Int = 4
private const val EVENT_BUFFER: Int = 32
private const val SELF_AUTHOR_NAME = "Me"

@OptIn(ExperimentalTime::class)
class RoomServerService(
    internal val remoteNodeService: RemoteNodeService,
    internal val store: RoomMembershipStore,
    val scope: CoroutineScope,
    val engine: RustRuntimeHost,
    edges: RoomServerEdges = RoomServerEdges(),
) {
    internal val host: RustRuntimeHost get() = engine
    internal val newId: () -> Uuid = edges.newId ?: Uuid::random
    internal val now: () -> Long = edges.now ?: { Clock.System.now().epochSeconds }
    internal val auditLogger = edges.auditLogger
    internal val textRules = edges.textRules
    internal val logger = edges.logger ?: PersistentLogger(scope, category = "RoomServerService")

    private val _events = MutableSharedFlow<RoomServerEvent>(extraBufferCapacity = EVENT_BUFFER)
    val events: SharedFlow<RoomServerEvent> = _events.asSharedFlow()
    val sessionEvents: SharedFlow<RemoteNodeEvent> get() = remoteNodeService.events

    suspend fun emit(event: RoomServerEvent) {
        _events.emit(event)
    }
}

suspend fun RoomServerService.joinRoom(
    @Suppress("UNUSED_PARAMETER") radioID: Uuid,
    contact: ContactDto,
    password: String?,
    login: RoomServerLogin = RoomServerLogin(),
): RoomMembershipDto {
    val pwdSource = if (password != null) {
        LoginPasswordSource.Explicit(password.encodeToByteArray())
    } else {
        LoginPasswordSource.StoredOrEmpty
    }
    val persistence = when {
        password == null -> LoginPasswordPersistence.PreserveStored
        login.rememberPassword -> LoginPasswordPersistence.StoreOrDelete(remember = true)
        else -> LoginPasswordPersistence.StoreOrDelete(remember = false)
    }
    val completed = host.executeLogin(
        target = FfiRemoteLoginTarget.JoinRoom(
            contactId = contact.id.toFfiBytes(),
            password = pwdSource,
            passwordPersistence = persistence,
            useFloodOverride = login.useFloodOverride,
        ),
        onRetryingViaFlood = login.onRetryingViaFlood,
    )
    return store.fetchMembershipById(completed.id.toMc1Uuid()) ?: throw RemoteNodeError.SessionNotFound
}

suspend fun RoomServerService.reconnectRoom(roomMembershipID: Uuid): RoomMembershipDto {
    store.fetchMembershipById(roomMembershipID) ?: throw RemoteNodeError.SessionNotFound
    host.executeLogin(FfiRemoteLoginTarget.ReconnectRoom(roomMembershipID.toFfiBytes(), useFloodOverride = false))
    return store.fetchMembershipById(roomMembershipID) ?: throw RemoteNodeError.SessionNotFound
}

suspend fun RoomServerService.leaveRoom(sessionID: Uuid, @Suppress("UNUSED_PARAMETER") publicKey: ByteArray) {
    host.execRemoteOp { rt, c -> rt.leaveRoom(sessionID.toFfiBytes(), c) }
}

suspend fun RoomServerService.clearRoomConversation(sessionID: Uuid) {
    store.clearRoomConversation(sessionID)
}

suspend fun RoomServerService.startSessionKeepAlive(sessionID: Uuid, publicKey: ByteArray) {
    remoteNodeService.startRemoteNodeKeepAlive(sessionID, publicKey)
}

suspend fun RoomServerService.stopSessionKeepAlive(sessionID: Uuid) {
    remoteNodeService.stopRemoteNodeKeepAlive(sessionID)
}

fun RoomServerService.stopSessionKeepAliveAsync(sessionID: Uuid) {
    scope.launch {
        remoteNodeService.stopRemoteNodeKeepAlive(sessionID)
    }
}

suspend fun RoomServerService.postMessage(sessionID: Uuid, text: String): RoomMessageDto {
    val preparedText = MeshSeqCodec.canonicalPastedText(text) ?: text
    val messageID = newId()
    host.execOp(errorMapper = ::mapRoomSendError) { rt, c ->
        rt.sendRoomMessage(sessionID.toFfiBytes(), messageID.toFfiBytes(), preparedText, c)
    }
    return store.fetchRoomMessage(messageID)
        ?: buildLocalMessage(sessionID, ByteArray(AUTHOR_KEY_PREFIX_BYTES), preparedText, now()).copy(id = messageID)
}

suspend fun RoomServerService.retryMessage(id: Uuid): RoomMessageDto {
    host.execOp(errorMapper = ::mapRoomSendError) { rt, c -> rt.retryRoomMessage(id.toFfiBytes(), c) }
    return store.fetchRoomMessage(id) ?: throw RoomServerError.SendFailed("Message not found")
}

private fun RoomServerService.buildLocalMessage(
    sessionID: Uuid,
    authorPrefix: ByteArray,
    text: String,
    timestamp: Long,
): RoomMessageDto = RoomMessageDto(
    id = newId(),
    roomMembershipID = sessionID,
    author = RoomPostAuthor.SelfLocal,
    text = text,
    timestamp = timestamp,
    createdAt = timestamp.toDouble(),
    deduplicationKey = RoomMessageDedup.generateDeduplicationKey(timestamp.toUInt(), authorPrefix, text),
    status = RoomMessageStatus.PENDING,
    retryAttempt = 0,
    maxRetryAttempts = RoomMessageRetry.DEFAULT.maxAttempts,
    authorName = SELF_AUTHOR_NAME,
)

private fun mapRoomSendError(error: FfiException): Exception = when (error) {
    is FfiException.Op -> mapRoomSendError(error.error)
    is FfiException.MessageTooLong -> RoomServerError.SendFailed("Message exceeds the 150-byte limit.")
    is FfiException.NotConnected -> RoomServerError.NotConnected
    else -> RoomServerError.SendFailed(error.toRemoteNodeError().message ?: "Send failed")
}

private fun mapRoomSendError(error: OpError): Exception = when (error) {
    OpError.SessionNotFound -> RoomServerError.SessionNotFound
    OpError.PermissionDenied -> RoomServerError.PermissionDenied
    OpError.MessageTooLong -> RoomServerError.SendFailed("Message exceeds the 150-byte limit.")
    OpError.NotConnected -> RoomServerError.NotConnected
    else -> RoomServerError.SendFailed(error.toRemoteNodeError().message ?: "Send failed")
}

interface RoomNotificationSink {
    suspend fun setActiveRoom(sessionID: Uuid)
    fun clearActiveRoomAsync(sessionID: Uuid)

    companion object {
        val NONE: RoomNotificationSink = object : RoomNotificationSink {
            override suspend fun setActiveRoom(sessionID: Uuid) = Unit
            override fun clearActiveRoomAsync(sessionID: Uuid) = Unit
        }
    }
}

enum class RoomMessageAction { COPY, TRANSLATE, REPLY, SEND_DM, SEND_AGAIN }

data class RoomMessageActionAvailability(val canReply: Boolean, val canSendDm: Boolean, val canSendAgain: Boolean) {
    val availableActions: List<RoomMessageAction>
        get() = buildList {
            if (canReply) add(RoomMessageAction.REPLY)
            if (canSendDm) add(RoomMessageAction.SEND_DM)
            add(RoomMessageAction.COPY)
            add(RoomMessageAction.TRANSLATE)
            if (canSendAgain) add(RoomMessageAction.SEND_AGAIN)
        }

    companion object {
        fun of(message: RoomMessageDto, room: RoomMembershipDto): RoomMessageActionAvailability =
            RoomMessageActionAvailability(
                canReply = !message.isFromSelf && room.canPost,
                canSendDm = !message.isFromSelf &&
                    (message.author.remotePrefix?.isNotEmpty() == true || message.authorName != null),
                canSendAgain = message.isFromSelf,
            )
    }
}

object RoomMessageActionDetails {
    sealed interface Line {
        data class Sent(val epochSeconds: Double) : Line
        data class Received(val epochSeconds: Double) : Line
        data class Status(val status: RoomMessageStatus) : Line
        data class RoundTrip(val milliseconds: Long) : Line
        data class Mecp(val storedText: String) : Line
        data class MeshSeq(val summary: one.meshcore.meshseq.MeshSeqSummary) : Line
    }

    fun lines(message: RoomMessageDto): List<Line> {
        val status = message.status
        val sent = Line.Sent(message.timestamp.toDouble())
        return if (message.isFromSelf) {
            buildList {
                add(sent)
                add(Line.Status(status))
                message.roundTripTime?.let { add(Line.RoundTrip(it)) }
                mecpLine(message.text)?.let { add(it) }
                if (message.hasInlineMedia) addAll(meshSeqLines(message.text))
            }
        } else {
            buildList {
                add(sent)
                add(Line.Received(message.createdAt))
                add(Line.Status(status))
                mecpLine(message.text)?.let { add(it) }
                if (message.hasInlineMedia) addAll(meshSeqLines(message.text))
            }
        }
    }

    private fun mecpLine(storedText: String): Line.Mecp? =
        if (one.meshcore.mecp.MECPCatalog.canRead(storedText)) Line.Mecp(storedText) else null

    private fun meshSeqLines(text: String): List<Line.MeshSeq> {
        if (!text.contains(MeshSeqCodec.TEXT_PREFIX)) return emptyList()
        return MeshSeqCodec.findSequences(text).map { Line.MeshSeq(it.summary) }
    }
}

object RoomMessageDedup {
    fun generateDeduplicationKey(timestamp: UInt, authorKeyPrefix: ByteArray, text: String): String =
        roomMessageDedupKey(timestamp, authorKeyPrefix, text)
}

val RoomMessageDto.authorDisplayName: String
    get() = authorName ?: when (val a = author) {
        RoomPostAuthor.SelfLocal -> SELF_AUTHOR_NAME
        is RoomPostAuthor.Remote -> a.prefix?.toUppercaseHex().orEmpty()
    }

interface RoomMessageStore {
    suspend fun fetchRoomMessage(id: Uuid): RoomMessageDto?
    suspend fun fetchRoomMessages(sessionID: Uuid): List<RoomMessageDto>
    suspend fun fetchLatestRoomMessages(sessionID: Uuid, limit: Int): List<RoomMessageDto>
    suspend fun fetchRoomMessagesOlderThan(
        sessionID: Uuid,
        timestamp: Long,
        createdAt: Double,
        id: Uuid,
        limit: Int,
    ): List<RoomMessageDto>
}
