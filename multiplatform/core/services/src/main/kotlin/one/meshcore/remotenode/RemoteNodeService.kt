package one.meshcore.remotenode

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import one.meshcore.backup.ContactDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.backup.TelemetrySnapshotEntry
import one.meshcore.connection.meshErrorFromBridge
import one.meshcore.contact.displayName
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.Neighbour
import one.meshcore.meshcore.OwnerInfoResponse
import one.meshcore.meshcore.StatusResponse
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.meshcore.toImmutableBytesOrNull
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
import one.meshcore.rust.toDomainScope
import one.meshcore.rust.toMeshBridgeException
import one.meshcore.rust.withFloodRetryObserver
import one.meshcore.settings.CommandAuditLogger
import one.meshcore.settings.PersistentLogger
import uniffi.mc1_app.EngineClock
import uniffi.mc1_app.LoginPasswordPersistence
import uniffi.mc1_app.LoginPasswordSource
import uniffi.mc1_app.OpError
import uniffi.mc1_app.RemoteLoginOutcome
import uniffi.mc1_codecs.LppDataPoint
import uniffi.mc1_codecs.LppSensorType
import uniffi.mc1_codecs.LppValue
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiRemoteLoginTarget
import uniffi.mc1_ffi.FfiRemoteTarget
import uniffi.mc1_ffi.FfiSessionAction
import uniffi.mc1_ffi.Mc1Runtime
import uniffi.mc1_ffi.StatusTail
import one.meshcore.meshcore.StatusTail as DomainStatusTail
import uniffi.mc1_app.ClockSyncOutcome as FfiClockSyncOutcome
import uniffi.mc1_app.ParsedDefaultScope as FfiParsedDefaultScope
import uniffi.mc1_app.RegionMutationOutcome as FfiRegionMutationOutcome
import uniffi.mc1_app.RegionRemoveOutcome as FfiRegionRemoveOutcome
import uniffi.mc1_app.RemoteAdvertOutcome as FfiRemoteAdvertOutcome
import uniffi.mc1_app.RemoteClockReading as FfiRemoteClockReading
import uniffi.mc1_codecs.Neighbour as RustNeighbour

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
    is OpError.RadioCliRejected -> RemoteNodeError.RadioCliRejected(v1)
    OpError.VirtualLocalCliNotAllowed -> RemoteNodeError.InvalidResponse
    OpError.RemoveFromWatchlistBeforeUnfavorite -> RemoteNodeError.RemoveFromWatchlistBeforeUnfavorite
    OpError.InvalidSensorSetting -> RemoteNodeError.InvalidSensorSetting
    OpError.SensorSettingRejected -> RemoteNodeError.SensorSettingRejected
    OpError.SensorOutcomeUnknown -> RemoteNodeError.SensorOutcomeUnknown
    else -> RemoteNodeError.SessionError(toMeshBridgeException().toMeshError())
}

internal inline fun <T> withZeroizedSecret(secret: String, block: (ByteArray) -> T): T {
    val bytes = secret.encodeToByteArray()
    return try {
        block(bytes)
    } finally {
        bytes.fill(0)
    }
}

internal fun ByteArray.decodeAndZeroizeSecret(): String = try {
    decodeToString()
} finally {
    fill(0)
}

internal fun FfiParsedDefaultScope.toDomain(): RegionDefaultScope = when (this) {
    FfiParsedDefaultScope.Cleared -> RegionDefaultScope.Cleared
    is FfiParsedDefaultScope.Named -> RegionDefaultScope.Named(name)
}

internal fun FfiRegionMutationOutcome.toDomain(): RegionMutationResult = RegionMutationResult(savedToFlash)

internal fun FfiRegionRemoveOutcome.toDomain(): RegionRemoveResult = when (this) {
    is FfiRegionRemoveOutcome.Removed -> RegionRemoveResult.Removed(savedToFlash)
    FfiRegionRemoveOutcome.NotEmpty -> RegionRemoveResult.NotEmpty
    FfiRegionRemoveOutcome.UnknownRegion -> RegionRemoveResult.UnknownRegion
    FfiRegionRemoveOutcome.Failed -> RegionRemoveResult.Failed
}

internal fun FfiRemoteClockReading.toDomain(): RemoteClockReading = RemoteClockReading(formattedUtc, utcEpochSeconds)

internal fun FfiClockSyncOutcome.toDomain(): RemoteClockSyncOutcome = when (this) {
    is FfiClockSyncOutcome.Synced -> RemoteClockSyncOutcome.Synced(clock?.toDomain())
    FfiClockSyncOutcome.ClockAhead -> RemoteClockSyncOutcome.ClockAhead
    is FfiClockSyncOutcome.Failed -> RemoteClockSyncOutcome.Failed(message)
    is FfiClockSyncOutcome.Unexpected -> RemoteClockSyncOutcome.Unexpected(response)
}

internal fun FfiRemoteAdvertOutcome.toDomain(): RemoteAdvertOutcome = when (this) {
    FfiRemoteAdvertOutcome.Sent -> RemoteAdvertOutcome.Sent
    is FfiRemoteAdvertOutcome.Failed -> RemoteAdvertOutcome.Failed(message)
    is FfiRemoteAdvertOutcome.Unexpected -> RemoteAdvertOutcome.Unexpected(response)
}

internal suspend fun RustRuntimeHost.changeRemoteAdminPasswordOp(targetId: Uuid, newPassword: String) =
    withZeroizedSecret(newPassword) { bytes ->
        execRemoteOp { rt, c -> rt.changeRemoteAdminPassword(targetId.toFfiBytes(), bytes, c) }
    }

internal suspend fun RustRuntimeHost.fetchRemoteClockOp(targetId: Uuid): RemoteClockReading =
    execRemoteOp { rt, c -> rt.fetchRemoteClock(targetId.toFfiBytes(), c) }.toDomain()

internal suspend fun RustRuntimeHost.syncRemoteClockOp(targetId: Uuid): RemoteClockSyncOutcome =
    execRemoteOp { rt, c -> rt.syncRemoteClock(targetId.toFfiBytes(), c) }.toDomain()

internal suspend fun RustRuntimeHost.forceRemoteAdvertOp(targetId: Uuid): RemoteAdvertOutcome =
    execRemoteOp { rt, c -> rt.forceRemoteAdvert(targetId.toFfiBytes(), c) }.toDomain()

internal suspend fun RustRuntimeHost.rebootRemoteNodeOp(targetId: Uuid) =
    execRemoteOp { rt, c -> rt.rebootRemoteNode(targetId.toFfiBytes(), c) }

internal suspend fun RustRuntimeHost.powerOffRemoteNodeOp(targetId: Uuid) =
    execRemoteOp { rt, c -> rt.powerOffRemoteNode(targetId.toFfiBytes(), c) }

internal suspend inline fun <T> RustRuntimeHost.execRemoteOp(
    crossinline block: suspend (Mc1Runtime, EngineClock) -> T,
): T = execOp(FfiException::toRemoteNodeError, block)

@Suppress("CyclomaticComplexMethod")
internal fun LppSensorType.toDomainSensorType(): LPPSensorType? = when (this) {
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

@Suppress("CyclomaticComplexMethod")
internal fun LPPSensorType.toFfiSensorType(): LppSensorType = when (this) {
    LPPSensorType.DIGITAL_INPUT -> LppSensorType.DIGITAL_INPUT
    LPPSensorType.DIGITAL_OUTPUT -> LppSensorType.DIGITAL_OUTPUT
    LPPSensorType.ANALOG_INPUT -> LppSensorType.ANALOG_INPUT
    LPPSensorType.ANALOG_OUTPUT -> LppSensorType.ANALOG_OUTPUT
    LPPSensorType.GENERIC_SENSOR -> LppSensorType.GENERIC_SENSOR
    LPPSensorType.ILLUMINANCE -> LppSensorType.ILLUMINANCE
    LPPSensorType.PRESENCE -> LppSensorType.PRESENCE
    LPPSensorType.TEMPERATURE -> LppSensorType.TEMPERATURE
    LPPSensorType.HUMIDITY -> LppSensorType.HUMIDITY
    LPPSensorType.ACCELEROMETER -> LppSensorType.ACCELEROMETER
    LPPSensorType.BAROMETER -> LppSensorType.BAROMETER
    LPPSensorType.VOLTAGE -> LppSensorType.VOLTAGE
    LPPSensorType.CURRENT -> LppSensorType.CURRENT
    LPPSensorType.FREQUENCY -> LppSensorType.FREQUENCY
    LPPSensorType.PERCENTAGE -> LppSensorType.PERCENTAGE
    LPPSensorType.ALTITUDE -> LppSensorType.ALTITUDE
    LPPSensorType.LOAD -> LppSensorType.LOAD
    LPPSensorType.CONCENTRATION -> LppSensorType.CONCENTRATION
    LPPSensorType.POWER -> LppSensorType.POWER
    LPPSensorType.DISTANCE -> LppSensorType.DISTANCE
    LPPSensorType.ENERGY -> LppSensorType.ENERGY
    LPPSensorType.DIRECTION -> LppSensorType.DIRECTION
    LPPSensorType.UNIX_TIME -> LppSensorType.UNIX_TIME
    LPPSensorType.GYROMETER -> LppSensorType.GYROMETER
    LPPSensorType.COLOUR -> LppSensorType.COLOUR
    LPPSensorType.GPS -> LppSensorType.GPS
    LPPSensorType.SWITCH_VALUE -> LppSensorType.SWITCH_VALUE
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
    Neighbour(publicKeyPrefix.toImmutableBytes(), secondsAgo.toLong(), snrQuarterDb.toDouble() / SNR_QUARTER_DB_SCALE)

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
    val domainTail = when (t) {
        StatusTail.Legacy48 -> DomainStatusTail.Legacy48
        is StatusTail.Unresolved -> DomainStatusTail.Unresolved(t.v1.toImmutableBytes())
        is StatusTail.Room52 -> DomainStatusTail.Room52(t.postedCount.toInt(), t.postPushCount.toInt())
        is StatusTail.Repeater56 -> DomainStatusTail.Repeater56(t.rxAirtime.toLong(), t.receiveErrors.toLong())
    }
    val isRoom = t is StatusTail.Room52
    return StatusResponse(
        if (isRoom) "roomServer" else "repeater",
        s.publicKeyPrefix.toImmutableBytes(), s.batteryMv.toInt(), s.txQueueLength.toInt(), s.noiseFloor.toInt(),
        s.lastRssi.toInt(),
        s.packetsReceived.toLong(), s.packetsSent.toLong(), s.airtime.toLong(), s.uptime.toLong(), s.sentFlood.toLong(),
        s.sentDirect.toLong(), s.receivedFlood.toLong(), s.receivedDirect.toLong(), s.fullEvents.toInt(),
        s.lastSnrQuarterDb.toDouble() / SNR_QUARTER_DB_SCALE, s.directDuplicates.toInt(), s.floodDuplicates.toInt(),
        (t as? StatusTail.Repeater56)?.rxAirtime?.toLong() ?: 0L,
        (t as? StatusTail.Repeater56)?.receiveErrors?.toLong() ?: 0L,
        (t as? StatusTail.Room52)?.postedCount?.toInt(),
        (t as? StatusTail.Room52)?.postPushCount?.toInt(),
        tail = domainTail,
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
    return TelemetryResponse(
        t.raw.publicKeyPrefix.toImmutableBytes(),
        t.raw.tag.toImmutableBytesOrNull(),
        t.raw.rawData.toImmutableBytes(),
        t.points.mapNotNull { it.toDomainLpp() },
    )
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
    val store: RemoteAdminTargetStore,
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
        if (event is RemoteNodeEvent.SessionStateChanged && !event.isConnected) {
            clearActiveKeepAlive(event.sessionID)
        }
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
    val explicitBytes = password?.encodeToByteArray()
    val completed = try {
        val pwdSource = if (explicitBytes != null) {
            LoginPasswordSource.Explicit(explicitBytes)
        } else {
            LoginPasswordSource.StoredRequired
        }
        host.executeLogin(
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
    } finally {
        explicitBytes?.fill(0)
    }
    return completed.id.toMc1Uuid() to completed.toLoginResult(contact.publicKey)
}

suspend fun RemoteNodeService.login(
    sessionID: Uuid,
    password: String? = null,
    priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
): LoginResult {
    val target = store.fetchTargetById(sessionID) ?: throw RemoteNodeError.SessionNotFound
    val explicitBytes = password?.encodeToByteArray()
    val completed = try {
        val pwdSource = if (explicitBytes != null) {
            LoginPasswordSource.Explicit(explicitBytes)
        } else {
            LoginPasswordSource.StoredRequired
        }
        host.executeLogin(
            target = FfiRemoteLoginTarget.Node(
                publicKey = target.publicKey.toFfiPublicKey(),
                role = target.role.raw.toUByte(),
                name = target.name,
                password = pwdSource,
                passwordPersistence = LoginPasswordPersistence.PreserveStored,
                requireAdmin = false,
                isBackground = priority == MeshRequestPriority.BACKGROUND,
                useFloodOverride = false,
            ),
        )
    } finally {
        explicitBytes?.fill(0)
    }
    return completed.toLoginResult(target.publicKey)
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
    scope = scope.toDomainScope(),
)

suspend fun RemoteNodeService.requestStatus(
    sessionID: Uuid,
    priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
): StatusResponse {
    val targetDto = store.fetchTargetById(sessionID) ?: throw RemoteNodeError.SessionNotFound
    if (targetDto.isSensor) throw RemoteNodeError.InvalidResponse
    val target = auditTarget(targetDto)
    auditLogger.logStatusRequest(target, targetDto.publicKey)
    val targetType = if (targetDto.isRoom) ContactType.ROOM else ContactType.REPEATER
    val response = mapExchangeMeshError { host.requestRemoteStatus(targetDto.publicKey, targetType, priority) }
    auditLogger.logStatusResponse(
        target,
        targetDto.publicKey,
        batteryMv = response.battery,
        uptimeSec = response.uptime,
    )
    return response
}

suspend fun RemoteNodeService.requestTelemetry(
    sessionID: Uuid,
    priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
): TelemetryResponse {
    val targetDto = store.fetchTargetById(sessionID) ?: throw RemoteNodeError.SessionNotFound
    val target = auditTarget(targetDto)
    auditLogger.logTelemetryRequest(target, targetDto.publicKey)
    val response = mapExchangeMeshError { host.requestRemoteTelemetry(targetDto.publicKey, priority) }
    auditLogger.logTelemetryResponse(target, targetDto.publicKey, pointCount = response.rawData.size)
    return response
}

suspend fun RemoteNodeService.requestOwnerInfo(
    sessionID: Uuid,
    priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
): OwnerInfoResponse {
    val targetDto = store.fetchTargetById(sessionID) ?: throw RemoteNodeError.SessionNotFound
    if (targetDto.isSensor) throw RemoteNodeError.InvalidResponse
    return mapExchangeMeshError { host.requestRemoteOwnerInfo(targetDto.publicKey, priority) }
}

suspend fun RemoteNodeService.changeAdminPassword(sessionID: Uuid, newPassword: String) {
    val target = store.fetchTargetById(sessionID) ?: throw RemoteNodeError.SessionNotFound
    if (!target.isAdmin) throw RemoteNodeError.PermissionDenied
    host.changeRemoteAdminPasswordOp(target.id, newPassword)
}

suspend fun RemoteNodeService.fetchClock(sessionID: Uuid): RemoteClockReading {
    val target = store.fetchTargetById(sessionID) ?: throw RemoteNodeError.SessionNotFound
    if (!target.isAdmin) throw RemoteNodeError.PermissionDenied
    return host.fetchRemoteClockOp(target.id)
}

suspend fun RemoteNodeService.syncClock(sessionID: Uuid): RemoteClockSyncOutcome {
    val target = store.fetchTargetById(sessionID) ?: throw RemoteNodeError.SessionNotFound
    if (!target.isAdmin) throw RemoteNodeError.PermissionDenied
    return host.syncRemoteClockOp(target.id)
}

suspend fun RemoteNodeService.forceAdvert(sessionID: Uuid): RemoteAdvertOutcome {
    val target = store.fetchTargetById(sessionID) ?: throw RemoteNodeError.SessionNotFound
    if (!target.isAdmin) throw RemoteNodeError.PermissionDenied
    return host.forceRemoteAdvertOp(target.id)
}

suspend fun RemoteNodeService.reboot(sessionID: Uuid) {
    val target = store.fetchTargetById(sessionID) ?: throw RemoteNodeError.SessionNotFound
    if (!target.isAdmin) throw RemoteNodeError.PermissionDenied
    host.rebootRemoteNodeOp(target.id)
}

suspend fun RemoteNodeService.powerOff(sessionID: Uuid) {
    val target = store.fetchTargetById(sessionID) ?: throw RemoteNodeError.SessionNotFound
    if (!target.isAdmin) throw RemoteNodeError.PermissionDenied
    host.powerOffRemoteNodeOp(target.id)
}

internal fun RemoteNodeService.auditTarget(target: RemoteAdminTargetDto): CommandAuditLogger.Target =
    auditTarget(target.role)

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
    host.dispatch(FfiSessionAction.RemoveRemoteAdminTarget(id.toFfiBytes()))
}

suspend fun RemoteNodeService.removeAdminTarget(targetID: Uuid) {
    host.dispatch(FfiSessionAction.RemoveRemoteAdminTarget(targetID.toFfiBytes()))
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
    host.dispatch(FfiSessionAction.SetActiveRoomMembership(roomMembershipId = sessionID.toFfiBytes()))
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
    host.dispatch(FfiSessionAction.SetActiveRoomMembership(null))
}

suspend fun RemoteNodeService.stopAllKeepAlives() {
    synchronized(keepAliveLock) { activeKeepAliveSessionId = null }
    host.dispatch(FfiSessionAction.SetActiveRoomMembership(null))
}

internal fun RemoteNodeService.clearActiveKeepAlive(sessionID: Uuid) {
    synchronized(keepAliveLock) {
        if (activeKeepAliveSessionId == sessionID) {
            activeKeepAliveSessionId = null
        }
    }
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

interface RemoteAdminTargetStore : RemoteNodeContactStore {
    fun observeTargets(radioID: Uuid): Flow<List<RemoteAdminTargetDto>> = emptyFlow()

    suspend fun fetchTargetById(targetID: Uuid): RemoteAdminTargetDto?

    suspend fun fetchTargets(radioID: Uuid): List<RemoteAdminTargetDto>

    suspend fun fetchConnectedTargets(radioID: Uuid): List<RemoteAdminTargetDto>

    suspend fun fetchTargetByPublicKey(radioID: Uuid, publicKey: ByteArray): RemoteAdminTargetDto?

    suspend fun fetchTargetByPrefix(radioID: Uuid, prefix: ByteArray): RemoteAdminTargetDto?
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

    suspend fun fetchSnapshotHistory(nodePublicKey: ByteArray, since: Double? = null): NodeStatusSnapshotHistory =
        store.fetchSnapshotHistory(nodePublicKey, since)

    suspend fun fetchLatestSnapshotByKind(
        nodePublicKey: ByteArray,
        sampleKind: SnapshotSampleKind,
    ): NodeStatusSnapshotDto? = store.fetchLatestSnapshotByKind(nodePublicKey, sampleKind)

    suspend fun fetchLatestBatterySnapshots(nodePublicKeys: Collection<ByteArray>): List<NodeStatusSnapshotDto> =
        store.fetchLatestBatterySnapshots(nodePublicKeys)

    suspend fun fetchLatestTelemetryBatterySnapshots(
        nodePublicKeys: Collection<ByteArray>,
    ): List<NodeStatusSnapshotDto> = store.fetchLatestTelemetryBatterySnapshots(nodePublicKeys)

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
