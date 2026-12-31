package one.meshcore.remotenode

import one.meshcore.backup.ContactDto
import one.meshcore.backup.RemoteAdminTargetDto
import one.meshcore.connection.meshErrorFromBridge
import one.meshcore.contact.displayName
import one.meshcore.meshcore.AllNeighboursResponse
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.NeighboursResponse
import one.meshcore.meshcore.OwnerInfoResponse
import one.meshcore.meshcore.StatusResponse
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toFfiPublicKey
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.settings.CommandAuditLogger
import one.meshcore.settings.PersistentLogger
import uniffi.mc1_app.RemoteNeighboursResult
import uniffi.mc1_ffi.FfiNeighboursPage
import uniffi.mc1_ffi.FfiRemoteLoginTarget
import uniffi.mc1_ffi.FfiRemoteTarget
import kotlin.time.Duration

class RepeaterAdminService(
    private val remoteNodeService: RemoteNodeService,
    private val cliCoordinator: NodeCliCoordinator,
    private val store: RemoteAdminTargetStore,
    val engine: RustRuntimeHost,
    edges: RepeaterAdminEdges = RepeaterAdminEdges(),
) {
    private val queries = RepeaterAdminQueries(
        host = engine,
        store = store,
        edges = edges,
    )

    suspend fun connectAsAdmin(
        contact: ContactDto,
        password: String?,
        login: RepeaterAdminLogin = RepeaterAdminLogin(),
    ): RemoteAdminTargetDto {
        val completed = engine.executePasswordLogin(
            password = password,
            rememberPassword = login.rememberPassword,
            onRetryingViaFlood = login.onRetryingViaFlood,
        ) { pwdSource, persistence ->
            FfiRemoteLoginTarget.Node(
                publicKey = contact.publicKey.toFfiPublicKey(),
                role = RemoteNodeRole.REPEATER.raw.toUByte(),
                name = contact.displayName,
                password = pwdSource,
                passwordPersistence = persistence,
                requireAdmin = true,
                isBackground = false,
                useFloodOverride = login.useFloodOverride,
            )
        }
        return store.fetchTargetById(completed.id.toMc1Uuid()) ?: throw RemoteNodeError.SessionNotFound
    }

    suspend fun disconnect(sessionID: Uuid, publicKey: ByteArray) {
        remoteNodeService.logout(sessionID)
        remoteNodeService.removeSession(sessionID, publicKey)
    }

    suspend fun fetchRepeaterSessions(radioID: Uuid): List<RemoteAdminTargetDto> =
        store.fetchTargets(radioID).filter { it.isRepeater }

    suspend fun getConnectedSession(radioID: Uuid, publicKeyPrefix: ByteArray): RemoteAdminTargetDto? =
        store.fetchTargetByPrefix(radioID, publicKeyPrefix)?.takeIf { it.isRepeater && it.isConnected }

    suspend fun requestNeighbors(sessionID: Uuid, page: NeighborPageQuery = NeighborPageQuery()): NeighboursResponse =
        queries.requestNeighbors(sessionID, page)

    suspend fun fetchAllNeighbors(
        sessionID: Uuid,
        orderBy: NeighborSortOrder = NeighborSortOrder.NEWEST_FIRST,
        pubkeyPrefixLength: Int = NeighborPageQuery.DEFAULT_PUBKEY_PREFIX_LENGTH,
        priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
    ): AllNeighboursResponse = queries.fetchAllNeighbors(sessionID, orderBy, pubkeyPrefixLength, priority)

    suspend fun requestStatus(
        sessionID: Uuid,
        priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
    ): StatusResponse = remoteNodeService.requestStatus(sessionID, priority)

    suspend fun requestTelemetry(
        sessionID: Uuid,
        priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
    ): TelemetryResponse = remoteNodeService.requestTelemetry(sessionID, priority)

    suspend fun requestOwnerInfo(
        sessionID: Uuid,
        priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
    ): OwnerInfoResponse = remoteNodeService.requestOwnerInfo(sessionID, priority)

    suspend fun sendCommand(sessionID: Uuid, command: String, timeout: Duration = DEFAULT_CLI_TIMEOUT): String =
        cliCoordinator.sendCLICommand(sessionID, command, timeout)

    suspend fun sendRawCommand(sessionID: Uuid, command: String, timeout: Duration = DEFAULT_CLI_TIMEOUT): String =
        cliCoordinator.sendRawCLICommand(sessionID, command, timeout)

    suspend fun fetchRegions(sessionID: Uuid): List<RepeaterRegionEntry> =
        engine.execRemoteOp { rt, c -> rt.fetchRemoteRegions(sessionID.toFfiBytes(), c) }.map { entry ->
            RepeaterRegionEntry(
                name = entry.name,
                parentName = entry.parentName,
                depth = entry.depth.toInt(),
                floodAllowed = entry.floodAllowed,
                isHome = entry.isHome,
            )
        }

    suspend fun fetchRegionDefaultScope(sessionID: Uuid): RegionDefaultScope =
        engine.execRemoteOp { rt, c -> rt.fetchRemoteRegionDefaultScope(sessionID.toFfiBytes(), c) }.toDomain()

    suspend fun setRegionFlood(
        sessionID: Uuid,
        name: String,
        allowFlood: Boolean,
        saveToFlash: Boolean = false,
    ): RegionMutationResult = engine.execRemoteOp { rt, c ->
        rt.setRemoteRegionFlood(sessionID.toFfiBytes(), name, allowFlood, saveToFlash, c)
    }.toDomain()

    suspend fun setRegionDefaultScope(sessionID: Uuid, name: String?): RegionDefaultScope =
        engine.execRemoteOp { rt, c ->
            rt.setRemoteRegionDefaultScope(sessionID.toFfiBytes(), name, c)
        }.toDomain()

    suspend fun putRegion(
        sessionID: Uuid,
        name: String,
        parentName: String?,
        saveToFlash: Boolean = false,
    ): RegionMutationResult = engine.execRemoteOp { rt, c ->
        rt.putRemoteRegion(sessionID.toFfiBytes(), name, parentName, saveToFlash, c)
    }.toDomain()

    suspend fun removeRegion(
        sessionID: Uuid,
        name: String,
        clearDefaultScope: Boolean = false,
        saveToFlash: Boolean = false,
    ): RegionRemoveResult = engine.execRemoteOp { rt, c ->
        rt.removeRemoteRegion(sessionID.toFfiBytes(), name, clearDefaultScope, saveToFlash, c)
    }.toDomain()

    suspend fun saveRegions(sessionID: Uuid): RegionMutationResult =
        engine.execRemoteOp { rt, c -> rt.saveRemoteRegions(sessionID.toFfiBytes(), c) }.toDomain()

    suspend fun changeAdminPassword(sessionID: Uuid, newPassword: String) =
        remoteNodeService.changeAdminPassword(sessionID, newPassword)

    suspend fun fetchClock(sessionID: Uuid): RemoteClockReading = remoteNodeService.fetchClock(sessionID)

    suspend fun syncClock(sessionID: Uuid): RemoteClockSyncOutcome = remoteNodeService.syncClock(sessionID)

    suspend fun forceAdvert(sessionID: Uuid): RemoteAdvertOutcome = remoteNodeService.forceAdvert(sessionID)

    suspend fun reboot(sessionID: Uuid) = remoteNodeService.reboot(sessionID)

    suspend fun powerOff(sessionID: Uuid) = remoteNodeService.powerOff(sessionID)

    private companion object {
        val DEFAULT_CLI_TIMEOUT: Duration = RemoteOperationTimeoutPolicy.DEFAULT_CLI
    }
}

internal class RepeaterAdminQueries(
    private val host: RustRuntimeHost,
    private val store: RemoteAdminTargetStore,
    edges: RepeaterAdminEdges,
) {
    private val auditLogger = edges.auditLogger
    private val logger = edges.logger

    suspend fun requestNeighbors(sessionID: Uuid, page: NeighborPageQuery): NeighboursResponse {
        val r = queryNeighbours(
            sessionID = sessionID,
            count = page.count,
            offset = page.offset,
            page = FfiNeighboursPage(page.count.toUByte(), page.offset.toUShort()),
            orderBy = page.orderBy,
            pubkeyPrefixLength = page.pubkeyPrefixLength,
            priority = page.priority,
        )
        return NeighboursResponse(
            r.publicKeyPrefix.toImmutableBytes(),
            r.tag.toImmutableBytes(),
            r.totalCount.toInt(),
            r.neighbours.map { it.toDomainNeighbour() },
        )
    }

    suspend fun fetchAllNeighbors(
        sessionID: Uuid,
        orderBy: NeighborSortOrder,
        pubkeyPrefixLength: Int,
        priority: MeshRequestPriority,
    ): AllNeighboursResponse {
        val all = queryNeighbours(
            sessionID = sessionID,
            count = NEIGHBOR_PAGE_SIZE,
            offset = 0,
            page = null,
            orderBy = orderBy,
            pubkeyPrefixLength = pubkeyPrefixLength,
            priority = priority,
        )
        val response = AllNeighboursResponse(all.totalCount.toInt(), all.neighbours.map { it.toDomainNeighbour() })
        if (response.neighbours.size < response.totalCount) {
            logger?.warning(
                "Neighbour pagination returned ${response.neighbours.size} of ${response.totalCount} entries",
            )
        }
        return response
    }

    @Suppress("LongParameterList")
    private suspend fun queryNeighbours(
        sessionID: Uuid,
        count: Int,
        offset: Int,
        page: FfiNeighboursPage?,
        orderBy: NeighborSortOrder,
        pubkeyPrefixLength: Int,
        priority: MeshRequestPriority,
    ): RemoteNeighboursResult {
        val session = store.fetchTargetById(sessionID)?.takeIf { it.isRepeater }
            ?: throw RemoteNodeError.SessionNotFound
        auditLogger.logNeighborsRequest(session.publicKey, count, offset)
        return loadNeighborPage {
            host.execRemoteOp { rt, c ->
                rt.requestRemoteNeighbours(
                    FfiRemoteTarget(
                        session.publicKey.toFfiPublicKey(),
                        priority == MeshRequestPriority.BACKGROUND,
                        allowFloodFallback = true,
                    ),
                    page,
                    orderBy.raw.toUByte(),
                    pubkeyPrefixLength.toUByte(),
                    c,
                )
            }
        }
    }

    private companion object {
        const val NEIGHBOR_PAGE_SIZE = 255
    }
}

private suspend fun <T> loadNeighborPage(load: suspend () -> T): T = try {
    load()
} catch (error: MeshBridgeException) {
    remoteNodeFailure(meshErrorFromBridge(error))
} catch (error: MeshError) {
    remoteNodeFailure(error)
}

data class SensorSetting(val key: String, val value: String) {
    fun command(newValue: String): String {
        if (!isToken(key) || !isToken(newValue)) throw RemoteNodeError.InvalidSensorSetting
        val command = "$SET_PREFIX$key $newValue"
        validateCommand(command)
        return command
    }

    companion object {
        private const val MAX_MESSAGE_LENGTH_BYTES = 160
        private const val CORRELATION_PREFIX_BYTES = 3
        const val MAX_COMMAND_BYTES = MAX_MESSAGE_LENGTH_BYTES - CORRELATION_PREFIX_BYTES
        private const val SET_PREFIX = "sensor set "

        fun validateCommand(command: String) {
            val valid = command.isNotEmpty() &&
                command.encodeToByteArray().size <= MAX_COMMAND_BYTES &&
                command.none { it.isISOControl() }
            if (!valid) throw RemoteNodeError.InvalidSensorSetting
        }

        private fun isToken(value: String): Boolean =
            value.isNotEmpty() && value.none { it.isWhitespace() || it.isISOControl() }
    }
}

data class RepeaterAdminEdges(
    val auditLogger: CommandAuditLogger = CommandAuditLogger(),
    val logger: PersistentLogger? = null,
)

data class RepeaterAdminLogin(
    val rememberPassword: Boolean = true,
    val useFloodOverride: Boolean = false,
    val onRetryingViaFlood: (suspend () -> Unit)? = null,
)
