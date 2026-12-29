package one.meshcore.remotenode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import one.meshcore.backup.ContactDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.backup.TelemetrySnapshotEntry
import one.meshcore.connection.meshErrorFromBridge
import one.meshcore.contact.displayName
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.Neighbour
import one.meshcore.meshcore.OwnerInfoResponse
import one.meshcore.meshcore.StatusResponse
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.model.ContactType
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.runExceptionFallback
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toFfiPublicKey
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.toMeshBridgeException
import one.meshcore.rust.withFloodRetryObserver
import one.meshcore.settings.CommandAuditLogger
import one.meshcore.settings.PersistentLogger
import uniffi.mc1_app.EngineClock
import uniffi.mc1_app.LoginPasswordPersistence
import uniffi.mc1_app.LoginPasswordSource
import uniffi.mc1_app.OpError
import uniffi.mc1_app.RemoteLoginOutcome
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiRemoteLoginTarget
import uniffi.mc1_ffi.FfiRemoteTarget
import uniffi.mc1_ffi.FfiSessionAction
import uniffi.mc1_ffi.Mc1Runtime
import uniffi.meshcore.LppDataPoint
import uniffi.meshcore.LppSensorType
import uniffi.meshcore.LppValue
import uniffi.meshcore.StatusTail
import uniffi.meshcore.Neighbour as RustNeighbour

private const val EVENT_BUFFER: Int = 32
internal const val MILLIS_PER_SECOND_DOUBLE: Double = 1_000.0
private const val PUBLIC_KEY_SIZE: Int = 32
private const val SNR_QUARTER_DB_SCALE: Double = 4.0

internal fun FfiException.toRemoteNodeError(): RemoteNodeError = when (this) {
    is FfiException.Op -> error.toRemoteNodeError()
    is FfiException.NotConnected -> RemoteNodeError.NotConnected
    is FfiException.DeviceLocked -> RemoteNodeError.DeviceLocked
    is FfiException.Cancelled -> RemoteNodeError.Cancelled
    is FfiException.InvalidState -> RemoteNodeError.InvalidResponse
    is FfiException.VirtualLocalCliNotAllowed -> RemoteNodeError.InvalidResponse
    is FfiException.MessageTooLong -> RemoteNodeError.SendFailed("Message too long")
    is FfiException.Storage -> RemoteNodeError.LoginFailed(detail)
    else -> RemoteNodeError.SessionError(toMeshBridgeException().toMeshError())
}

@Suppress("CyclomaticComplexMethod")
internal fun OpError.toRemoteNodeError(): RemoteNodeError = when (this) {
    OpError.NotConnected -> RemoteNodeError.NotConnected
    OpError.DeviceLocked -> RemoteNodeError.DeviceLocked
    is OpError.StorageError -> RemoteNodeError.LoginFailed(v1)
    OpError.SessionNotFound -> RemoteNodeError.SessionNotFound
    OpError.ContactNotFound -> RemoteNodeError.ContactNotFound
    OpError.PermissionDenied -> RemoteNodeError.PermissionDenied
    OpError.InvalidPasswordLength -> RemoteNodeError.InvalidPasswordLength
    OpError.PasswordNotFound -> RemoteNodeError.PasswordNotFound
    OpError.MessageTooLong -> RemoteNodeError.SendFailed("Message too long")
    OpError.RadioContactsFull -> RemoteNodeError.RadioContactsFull
    is OpError.LoginFailed -> RemoteNodeError.LoginFailed(v1)
    OpError.Timeout, OpError.Busy -> RemoteNodeError.Timeout
    OpError.Cancelled -> RemoteNodeError.Cancelled
    OpError.FloodRouted -> RemoteNodeError.FloodRouted
    is OpError.Preempted -> RemoteNodeError.SessionError(MeshError.Preempted(afterHandOff))
    OpError.InvalidResponse -> RemoteNodeError.InvalidResponse
    OpError.VirtualLocalCliNotAllowed -> RemoteNodeError.InvalidResponse
    OpError.RemoveFromWatchlistBeforeUnfavorite -> RemoteNodeError.RemoveFromWatchlistBeforeUnfavorite
    OpError.InvalidSensorSetting -> RemoteNodeError.InvalidSensorSetting
    OpError.SensorSettingRejected -> RemoteNodeError.SensorSettingRejected
    OpError.SensorOutcomeUnknown -> RemoteNodeError.SensorOutcomeUnknown
    else -> RemoteNodeError.SessionError(toMeshBridgeException().toMeshError())
}

internal suspend inline fun <T> RustRuntimeHost.execRemoteOp(
    crossinline block: suspend (Mc1Runtime, EngineClock) -> T,
): T = execOp(FfiException::toRemoteNodeError, block)

@Suppress("CyclomaticComplexMethod")
private fun LppSensorType.toDomainSensorType(): LPPSensorType? = when (this) {
    LppSensorType.DIGITAL_INPUT -> LPPSensorType.DIGITAL_INPUT
    LppSensorType.DIGITAL_OUTPUT -> LPPSensorType.DIGITAL_OUTPUT
    LppSensorType.ANALOG_INPUT -> LPPSensorType.ANALOG_INPUT
    LppSensorType.ANALOG_OUTPUT -> LPPSensorType.ANALOG_OUTPUT
    LppSensorType.GENERIC_SENSOR -> LPPSensorType.GENERIC_SENSOR
    LppSensorType.ILLUMINANCE -> LPPSensorType.ILLUMINANCE
    LppSensorType.PRESENCE -> LPPSensorType.PRESENCE
    LppSensorType.TEMPERATURE -> LPPSensorType.TEMPERATURE
    LppSensorType.HUMIDITY -> LPPSensorType.HUMIDITY
    LppSensorType.ACCELEROMETER -> LPPSensorType.ACCELEROMETER
    LppSensorType.BAROMETER -> LPPSensorType.BAROMETER
    LppSensorType.VOLTAGE -> LPPSensorType.VOLTAGE
    LppSensorType.CURRENT -> LPPSensorType.CURRENT
    LppSensorType.FREQUENCY -> LPPSensorType.FREQUENCY
    LppSensorType.PERCENTAGE -> LPPSensorType.PERCENTAGE
    LppSensorType.ALTITUDE -> LPPSensorType.ALTITUDE
    LppSensorType.LOAD -> LPPSensorType.LOAD
    LppSensorType.CONCENTRATION -> LPPSensorType.CONCENTRATION
    LppSensorType.POWER -> LPPSensorType.POWER
    LppSensorType.DISTANCE -> LPPSensorType.DISTANCE
    LppSensorType.ENERGY -> LPPSensorType.ENERGY
    LppSensorType.DIRECTION -> LPPSensorType.DIRECTION
    LppSensorType.UNIX_TIME -> LPPSensorType.UNIX_TIME
    LppSensorType.GYROMETER -> LPPSensorType.GYROMETER
    LppSensorType.COLOUR -> LPPSensorType.COLOUR
    LppSensorType.GPS -> LPPSensorType.GPS
    LppSensorType.SWITCH_VALUE -> LPPSensorType.SWITCH_VALUE
    LppSensorType.POLYLINE -> null
}

internal fun LppDataPoint.toDomainLpp(): LPPDataPoint? {
    val domainSensorType = sensorType.toDomainSensorType() ?: return null
    val domainValue = when (val v = value) {
        is LppValue.Digital -> LPPValue.Digital(v.v1)
        is LppValue.Integer -> LPPValue.Integer(v.v1)
        is LppValue.Float -> LPPValue.FloatValue(v.v1)
        is LppValue.Vector3 -> LPPValue.Vector3(v.x, v.y, v.z)
        is LppValue.Gps -> LPPValue.Gps(v.latitude, v.longitude, v.altitude)
        is LppValue.Rgb -> LPPValue.Rgb(v.red.toInt(), v.green.toInt(), v.blue.toInt())
        is LppValue.Timestamp -> LPPValue.Timestamp(v.v1.toLong())
        is LppValue.Polyline -> return null
    }
    return LPPDataPoint(channel.toInt(), domainSensorType, domainValue)
}

internal fun RustNeighbour.toDomainNeighbour(): Neighbour =
    Neighbour(publicKeyPrefix, secondsAgo.toLong(), snrQuarterDb.toDouble() / SNR_QUARTER_DB_SCALE)

internal suspend fun RustRuntimeHost.requestRemoteStatus(
    publicKey: ByteArray,
    type: ContactType,
    priority: MeshRequestPriority,
): StatusResponse {
    val s = execRemoteOp { rt, c ->
        rt.requestRemoteStatus(
            FfiRemoteTarget(
                publicKey.toFfiPublicKey(),
                priority == MeshRequestPriority.BACKGROUND,
                allowFloodFallback = true,
            ),
            type.raw.toUByte(),
            c,
        )
    }
    val t = s.tail
    val isRoom = t is StatusTail.Room52
    return StatusResponse(
        if (isRoom) "roomServer" else "repeater",
        s.publicKeyPrefix, s.batteryMv.toInt(), s.txQueueLength.toInt(), s.noiseFloor.toInt(), s.lastRssi.toInt(),
        s.packetsReceived.toLong(), s.packetsSent.toLong(), s.airtime.toLong(), s.uptime.toLong(), s.sentFlood.toLong(),
        s.sentDirect.toLong(), s.receivedFlood.toLong(), s.receivedDirect.toLong(), s.fullEvents.toInt(),
        s.lastSnrQuarterDb.toDouble() / SNR_QUARTER_DB_SCALE, s.directDuplicates.toInt(), s.floodDuplicates.toInt(),
        (t as? StatusTail.Repeater56)?.rxAirtime?.toLong() ?: 0L,
        (t as? StatusTail.Repeater56)?.receiveErrors?.toLong() ?: 0L,
        (t as? StatusTail.Room52)?.postedCount?.toInt(),
        (t as? StatusTail.Room52)?.postPushCount?.toInt(),
    )
}

internal suspend fun RustRuntimeHost.requestRemoteTelemetry(
    publicKey: ByteArray,
    priority: MeshRequestPriority,
): TelemetryResponse {
    val t = execRemoteOp { rt, c ->
        rt.requestRemoteTelemetry(
            FfiRemoteTarget(
                publicKey.toFfiPublicKey(),
                priority == MeshRequestPriority.BACKGROUND,
                allowFloodFallback = true,
            ),
            c,
        )
    }
    return TelemetryResponse(t.raw.publicKeyPrefix, t.raw.tag, t.raw.rawData, t.points.mapNotNull { it.toDomainLpp() })
}

internal suspend fun RustRuntimeHost.requestRemoteOwnerInfo(
    publicKey: ByteArray,
    priority: MeshRequestPriority,
): OwnerInfoResponse {
    val o = execRemoteOp { rt, c ->
        rt.requestRemoteOwnerInfo(
            FfiRemoteTarget(
                publicKey.toFfiPublicKey(),
                priority == MeshRequestPriority.BACKGROUND,
                allowFloodFallback = true,
            ),
            c,
        )
    }
    return OwnerInfoResponse(o.firmwareVersion, o.nodeName, o.ownerInfo)
}

class RemoteNodeService(
    val store: RemoteNodeStore,
    val passwordStore: NodePasswordStore,
    val scope: CoroutineScope,
    val engine: RustRuntimeHost,
    options: RemoteNodeServiceOptions = RemoteNodeServiceOptions(),
    internal val logger: PersistentLogger = PersistentLogger(scope, category = "RemoteNodeService"),
) {
    internal val host: RustRuntimeHost get() = engine
    internal val auditLogger = options.auditLogger

    private val _events = MutableSharedFlow<RemoteNodeEvent>(
        extraBufferCapacity = EVENT_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<RemoteNodeEvent> = _events.asSharedFlow()

    internal val keepAliveLock = Any()
    internal var activeKeepAliveSessionId: Uuid? = null

    suspend fun logout(sessionID: Uuid) {
        host.dispatch(FfiSessionAction.LogoutRemoteNode(sessionID.toFfiBytes()))
        emit(RemoteNodeEvent.SessionStateChanged(sessionID, isConnected = false))
    }

    internal fun emit(event: RemoteNodeEvent) {
        _events.tryEmit(event)
    }
}

data class RemoteNodeServiceOptions(val auditLogger: CommandAuditLogger = CommandAuditLogger())

data class RemoteContactLoginOptions(
    val priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
    val useFloodOverride: Boolean = false,
    val rememberPassword: Boolean = false,
    val requireAdmin: Boolean = false,
    val onRetryingViaFlood: (suspend () -> Unit)? = null,
)

internal suspend fun RustRuntimeHost.executeLogin(
    target: FfiRemoteLoginTarget,
    onRetryingViaFlood: (suspend () -> Unit)? = null,
): RemoteLoginOutcome = withFloodRetryObserver(onRetryingViaFlood) { observer ->
    execRemoteOp { rt, clock -> rt.loginRemote(target, observer, clock) }
}

suspend fun RemoteNodeService.loginContact(
    @Suppress("UNUSED_PARAMETER") radioID: Uuid,
    contact: ContactDto,
    password: String? = null,
    options: RemoteContactLoginOptions = RemoteContactLoginOptions(),
): Pair<Uuid, LoginResult> {
    val role = sessionRole(contact)
    requirePublicKeyLength(contact)
    val pwdSource = if (password != null) {
        LoginPasswordSource.Explicit(password.encodeToByteArray())
    } else {
        LoginPasswordSource.StoredRequired
    }
    val completed = host.executeLogin(
        target = FfiRemoteLoginTarget.Node(
            publicKey = contact.publicKey.toFfiPublicKey(),
            role = role.raw.toUByte(),
            name = contact.displayName,
            password = pwdSource,
            passwordPersistence = if (options.rememberPassword) {
                LoginPasswordPersistence.StoreOrDelete(remember = true)
            } else {
                LoginPasswordPersistence.PreserveStored
            },
            requireAdmin = options.requireAdmin,
            isBackground = options.priority == MeshRequestPriority.BACKGROUND,
            useFloodOverride = options.useFloodOverride,
        ),
        onRetryingViaFlood = options.onRetryingViaFlood,
    )
    return completed.sessionId.toMc1Uuid() to completed.toLoginResult(contact.publicKey)
}

suspend fun RemoteNodeService.login(
    sessionID: Uuid,
    password: String? = null,
    priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
): LoginResult {
    val session = store.fetchSessionById(sessionID) ?: throw RemoteNodeError.SessionNotFound
    val pwdSource = if (password != null) {
        LoginPasswordSource.Explicit(password.encodeToByteArray())
    } else {
        LoginPasswordSource.StoredRequired
    }
    val completed = host.executeLogin(
        target = FfiRemoteLoginTarget.Node(
            publicKey = session.publicKey.toFfiPublicKey(),
            role = session.role.raw.toUByte(),
            name = session.name,
            password = pwdSource,
            passwordPersistence = LoginPasswordPersistence.PreserveStored,
            requireAdmin = false,
            isBackground = priority == MeshRequestPriority.BACKGROUND,
            useFloodOverride = false,
        ),
    )
    return completed.toLoginResult(session.publicKey)
}

private fun RemoteLoginOutcome.toLoginResult(publicKey: ByteArray): LoginResult = LoginResult(
    success = true,
    isAdmin = isAdmin,
    permissionLevel = if (isAdmin) {
        RoomPermissionLevel.ADMIN
    } else {
        RoomPermissionLevel.fromRaw(permissionLevel.toInt()) ?: RoomPermissionLevel.GUEST
    },
    publicKeyPrefix = publicKey.addressingPrefix(),
    firmwareLevel = firmwareLevel?.toInt(),
)

suspend fun RemoteNodeService.requestStatus(
    sessionID: Uuid,
    priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
): StatusResponse {
    val session = store.fetchSessionById(sessionID) ?: throw RemoteNodeError.SessionNotFound
    if (session.isSensor) throw RemoteNodeError.InvalidResponse
    val target = auditTarget(session)
    auditLogger.logStatusRequest(target, session.publicKey)
    val targetType = if (session.isRoom) ContactType.ROOM else ContactType.REPEATER
    val response = mapExchangeMeshError { host.requestRemoteStatus(session.publicKey, targetType, priority) }
    auditLogger.logStatusResponse(target, session.publicKey, batteryMv = response.battery, uptimeSec = response.uptime)
    return response
}

suspend fun RemoteNodeService.requestTelemetry(
    sessionID: Uuid,
    priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
): TelemetryResponse {
    val session = store.fetchSessionById(sessionID) ?: throw RemoteNodeError.SessionNotFound
    val target = auditTarget(session)
    auditLogger.logTelemetryRequest(target, session.publicKey)
    val response = mapExchangeMeshError { host.requestRemoteTelemetry(session.publicKey, priority) }
    auditLogger.logTelemetryResponse(target, session.publicKey, pointCount = response.rawData.size)
    return response
}

suspend fun RemoteNodeService.requestOwnerInfo(
    sessionID: Uuid,
    priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
): OwnerInfoResponse {
    val session = store.fetchSessionById(sessionID) ?: throw RemoteNodeError.SessionNotFound
    if (session.isSensor) throw RemoteNodeError.InvalidResponse
    return mapExchangeMeshError { host.requestRemoteOwnerInfo(session.publicKey, priority) }
}

internal fun RemoteNodeService.auditTarget(session: RemoteNodeSessionDto): CommandAuditLogger.Target =
    auditTarget(session.role)

internal fun auditTarget(role: RemoteNodeRole): CommandAuditLogger.Target = when (role) {
    RemoteNodeRole.REPEATER -> CommandAuditLogger.Target.REPEATER
    RemoteNodeRole.ROOM_SERVER -> CommandAuditLogger.Target.ROOM
    RemoteNodeRole.SENSOR -> CommandAuditLogger.Target.SENSOR
}

private inline fun <T> mapExchangeMeshError(block: () -> T): T = try {
    block()
} catch (error: MeshBridgeException) {
    remoteNodeFailure(meshErrorFromBridge(error))
} catch (error: MeshError) {
    remoteNodeFailure(error)
}

suspend fun RemoteNodeService.removeSession(id: Uuid, @Suppress("UNUSED_PARAMETER") publicKey: ByteArray) {
    host.dispatch(FfiSessionAction.RemoveRemoteNodeSession(id.toFfiBytes()))
}

suspend fun RemoteNodeService.disconnect(sessionID: Uuid) {
    host.dispatch(FfiSessionAction.LogoutRemoteNode(sessionID.toFfiBytes()))
    emit(RemoteNodeEvent.SessionStateChanged(sessionID, isConnected = false))
}

suspend fun RemoteNodeService.startSessionKeepAlive(
    sessionID: Uuid,
    @Suppress("UNUSED_PARAMETER") publicKey: ByteArray,
) {
    synchronized(keepAliveLock) { activeKeepAliveSessionId = sessionID }
    host.dispatch(FfiSessionAction.SetActiveRoomSession(sessionId = sessionID.toFfiBytes()))
}

suspend fun RemoteNodeService.stopSessionKeepAlive(sessionID: Uuid) {
    val shouldClear = synchronized(keepAliveLock) {
        if (activeKeepAliveSessionId == sessionID) {
            activeKeepAliveSessionId = null
            true
        } else {
            false
        }
    }
    if (!shouldClear) return
    host.dispatch(FfiSessionAction.SetActiveRoomSession(null))
}

suspend fun RemoteNodeService.stopAllKeepAlives() {
    synchronized(keepAliveLock) { activeKeepAliveSessionId = null }
    host.dispatch(FfiSessionAction.SetActiveRoomSession(null))
}

suspend fun RemoteNodeService.sendKeepAlive(sessionID: Uuid) {
    host.execRemoteOp { rt, c -> rt.refreshRoomMessages(sessionID.toFfiBytes(), c) }
}

private fun sessionRole(contact: ContactDto): RemoteNodeRole {
    val type = ContactType.fromRaw(contact.typeRawValue) ?: throw RemoteNodeError.InvalidResponse
    return RemoteNodeRole.fromContactType(type) ?: throw RemoteNodeError.InvalidResponse
}

private fun requirePublicKeyLength(contact: ContactDto) {
    if (contact.publicKey.size != PUBLIC_KEY_SIZE) {
        throw RemoteNodeError.LoginFailed(
            "Invalid public key length: expected $PUBLIC_KEY_SIZE bytes, got ${contact.publicKey.size}",
        )
    }
}

interface RemoteNodeStore : RemoteNodeContactStore {
    suspend fun fetchSessionById(sessionID: Uuid): RemoteNodeSessionDto?
    suspend fun fetchSessionByPublicKey(publicKey: ByteArray): RemoteNodeSessionDto?
    suspend fun fetchSessionByPrefix(prefix: ByteArray): RemoteNodeSessionDto?
    suspend fun fetchConnectedSessions(): List<RemoteNodeSessionDto> = emptyList()
    suspend fun fetchSessionsByRadioId(radioID: Uuid): List<RemoteNodeSessionDto> = emptyList()
}

class NodeSnapshotService(private val store: NodeSnapshotStore) {
    suspend fun recordSelfTelemetry(
        radioID: Uuid,
        nodePublicKey: ByteArray,
        telemetry: List<TelemetrySnapshotEntry>?,
        location: NodeLocationFix?,
    ) = store.recordSelfTelemetry(radioID, nodePublicKey, telemetry, location)

    suspend fun fetchSelfTelemetry(radioID: Uuid, nodePublicKey: ByteArray): List<NodeStatusSnapshotDto> =
        store.fetchSelfTelemetry(radioID, nodePublicKey)

    suspend fun neighborBaseline(nodePublicKey: ByteArray): NeighborBaseline = store.neighborBaseline(nodePublicKey)

    suspend fun previousStatusSnapshot(nodePublicKey: ByteArray, before: Double): NodeStatusSnapshotDto? =
        store.previousStatusSnapshot(nodePublicKey, before)

    suspend fun fetchSnapshots(nodePublicKey: ByteArray, since: Double? = null): List<NodeStatusSnapshotDto> =
        store.fetchSnapshots(nodePublicKey, since)

    suspend fun pruneOldSnapshots(cutoff: Double) = store.deleteSnapshotsOlderThan(cutoff)
}

suspend fun previousStatusSnapshotOrNull(
    snapshots: NodeSnapshotService?,
    nodePublicKey: ByteArray,
    before: Double,
): NodeStatusSnapshotDto? = snapshots?.let {
    runExceptionFallback(onFailure = { null }) { it.previousStatusSnapshot(nodePublicKey, before) }
}

object RemoteFloodFallback {
    suspend fun isEnabled(preferences: PreferencesStore): Boolean =
        preferences.getBoolean(PersistenceKeys.REMOTE_FLOOD_FALLBACK)
            ?: PersistenceKeys.DEFAULT_REMOTE_FLOOD_FALLBACK
}
