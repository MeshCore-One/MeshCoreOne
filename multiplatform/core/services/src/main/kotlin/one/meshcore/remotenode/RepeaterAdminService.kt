package one.meshcore.remotenode

import one.meshcore.backup.ContactDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.connection.meshErrorFromBridge
import one.meshcore.contact.displayName
import one.meshcore.meshcore.AllNeighboursResponse
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.NeighboursResponse
import one.meshcore.meshcore.OwnerInfoResponse
import one.meshcore.meshcore.StatusResponse
import one.meshcore.meshcore.TelemetryResponse
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rustffi.toMc1Uuid
import one.meshcore.settings.CommandAuditLogger
import one.meshcore.settings.PersistentLogger
import uniffi.mc1_app.LoginPasswordPersistence
import uniffi.mc1_app.LoginPasswordSource
import uniffi.mc1_app.OpError
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiNeighboursPage
import uniffi.mc1_ffi.FfiRemoteLoginTarget
import uniffi.mc1_ffi.FfiRemoteTarget
import uniffi.mc1_ffi.parseSensorSettingsPage
import uniffi.mc1_ffi.validateSensorSettingReply
import kotlin.time.Duration

class RepeaterAdminService(
    private val remoteNodeService: RemoteNodeService,
    private val cliCoordinator: NodeCliCoordinator,
    private val store: RemoteNodeStore,
    @Suppress("UNUSED_PARAMETER") passwordStore: NodePasswordStore,
    val engine: RustRuntimeHost,
    edges: RepeaterAdminEdges = RepeaterAdminEdges(),
) {
    private val queries = RepeaterAdminQueries(
        remoteNodeService = remoteNodeService,
        cliCoordinator = cliCoordinator,
        host = engine,
        store = store,
        edges = edges,
    )

    suspend fun connectAsAdmin(
        @Suppress("UNUSED_PARAMETER") radioID: Uuid,
        contact: ContactDto,
        password: String?,
        login: RepeaterAdminLogin = RepeaterAdminLogin(),
    ): RemoteNodeSessionDto {
        val pwdSource = if (password != null) {
            LoginPasswordSource.Explicit(password.encodeToByteArray())
        } else {
            LoginPasswordSource.StoredRequired
        }
        val persistence = when {
            password == null -> LoginPasswordPersistence.PreserveStored
            login.rememberPassword -> LoginPasswordPersistence.StoreOrDelete(remember = true)
            else -> LoginPasswordPersistence.StoreOrDelete(remember = false)
        }
        val completed = engine.executeLogin(
            target = FfiRemoteLoginTarget.Node(
                publicKey = contact.publicKey,
                role = RemoteNodeRole.REPEATER.raw.toUByte(),
                name = contact.displayName,
                password = pwdSource,
                passwordPersistence = persistence,
                requireAdmin = true,
                isBackground = false,
                useFloodOverride = login.useFloodOverride,
            ),
            onRetryingViaFlood = login.onRetryingViaFlood,
        )
        return store.fetchSessionById(completed.sessionId.toMc1Uuid()) ?: throw RemoteNodeError.SessionNotFound
    }

    suspend fun disconnect(sessionID: Uuid, publicKey: ByteArray) {
        remoteNodeService.logout(sessionID)
        remoteNodeService.removeSession(sessionID, publicKey)
    }

    suspend fun fetchRepeaterSessions(radioID: Uuid): List<RemoteNodeSessionDto> =
        store.fetchSessionsByRadioId(radioID).filter { it.isRepeater }

    suspend fun getConnectedSession(publicKeyPrefix: ByteArray): RemoteNodeSessionDto? =
        store.fetchSessionByPrefix(publicKeyPrefix)?.takeIf { it.isRepeater && it.isConnected }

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
    ): StatusResponse = queries.requestStatus(sessionID, priority)

    suspend fun requestTelemetry(
        sessionID: Uuid,
        priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
    ): TelemetryResponse = queries.requestTelemetry(sessionID, priority)

    suspend fun requestOwnerInfo(
        sessionID: Uuid,
        priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
    ): OwnerInfoResponse = queries.requestOwnerInfo(sessionID, priority)

    suspend fun sendCommand(sessionID: Uuid, command: String, timeout: Duration = DEFAULT_CLI_TIMEOUT): String =
        queries.sendCommand(sessionID, command, timeout)

    suspend fun sendRawCommand(sessionID: Uuid, command: String, timeout: Duration = DEFAULT_CLI_TIMEOUT): String =
        queries.sendRawCommand(sessionID, command, timeout)

    private companion object {
        val DEFAULT_CLI_TIMEOUT: Duration = RemoteOperationTimeoutPolicy.DEFAULT_CLI
    }
}

internal class RepeaterAdminQueries(
    private val remoteNodeService: RemoteNodeService,
    private val cliCoordinator: NodeCliCoordinator,
    private val host: RustRuntimeHost,
    private val store: RemoteNodeStore,
    edges: RepeaterAdminEdges,
) {
    private val auditLogger = edges.auditLogger
    private val logger = edges.logger

    suspend fun requestNeighbors(sessionID: Uuid, page: NeighborPageQuery): NeighboursResponse {
        val session = store.fetchSessionById(sessionID)
        if (session == null || !session.isRepeater) throw RemoteNodeError.SessionNotFound
        auditLogger.logNeighborsRequest(session.publicKey, page.count, page.offset)
        return loadNeighborPage {
            val r = host.execRemoteOp { rt, c ->
                rt.requestRemoteNeighbours(
                    FfiRemoteTarget(
                        session.publicKey,
                        page.priority == MeshRequestPriority.BACKGROUND,
                        allowFloodFallback = true,
                    ),
                    FfiNeighboursPage(page.count.toUByte(), page.offset.toUShort()),
                    page.orderBy.raw.toUByte(),
                    page.pubkeyPrefixLength.toUByte(),
                    c,
                )
            }
            NeighboursResponse(
                r.publicKeyPrefix,
                r.tag,
                r.totalCount.toInt(),
                r.neighbours.map { it.toDomainNeighbour() },
            )
        }
    }

    suspend fun fetchAllNeighbors(
        sessionID: Uuid,
        orderBy: NeighborSortOrder,
        pubkeyPrefixLength: Int,
        priority: MeshRequestPriority,
    ): AllNeighboursResponse {
        val session = store.fetchSessionById(sessionID)
        if (session == null || !session.isRepeater) throw RemoteNodeError.SessionNotFound
        auditLogger.logNeighborsRequest(session.publicKey, NEIGHBOR_PAGE_SIZE, 0)
        val response = loadNeighborPage {
            val all = host.execRemoteOp { rt, c ->
                rt.requestRemoteNeighbours(
                    FfiRemoteTarget(
                        session.publicKey,
                        priority == MeshRequestPriority.BACKGROUND,
                        allowFloodFallback = true,
                    ),
                    null,
                    orderBy.raw.toUByte(),
                    pubkeyPrefixLength.toUByte(),
                    c,
                )
            }
            AllNeighboursResponse(all.totalCount.toInt(), all.neighbours.map { it.toDomainNeighbour() })
        }
        if (response.neighbours.size < response.totalCount) {
            logger?.warning(
                "Neighbour pagination returned ${response.neighbours.size} of ${response.totalCount} entries",
            )
        }
        return response
    }

    suspend fun requestStatus(sessionID: Uuid, priority: MeshRequestPriority): StatusResponse =
        remoteNodeService.requestStatus(sessionID, priority)

    suspend fun requestTelemetry(sessionID: Uuid, priority: MeshRequestPriority): TelemetryResponse =
        remoteNodeService.requestTelemetry(sessionID, priority)

    suspend fun requestOwnerInfo(sessionID: Uuid, priority: MeshRequestPriority): OwnerInfoResponse =
        remoteNodeService.requestOwnerInfo(sessionID, priority)

    suspend fun sendCommand(sessionID: Uuid, command: String, timeout: Duration): String =
        cliCoordinator.sendCLICommand(sessionID, command, timeout)

    suspend fun sendRawCommand(sessionID: Uuid, command: String, timeout: Duration): String =
        cliCoordinator.sendRawCLICommand(sessionID, command, timeout)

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

sealed interface ParsedDefaultScope {
    data object Cleared : ParsedDefaultScope
    data class Named(val name: String) : ParsedDefaultScope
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

internal object SensorSettingsResponseParser {
    data class Page(val total: Int, val settings: List<SensorSetting>, val next: Int?)

    fun list(response: String, offset: Int): Page {
        if (offset < 0) invalid()
        val page = try {
            parseSensorSettingsPage(response, offset.toUInt())
        } catch (_: FfiException) {
            invalid()
        }
        return Page(
            total = page.total.toInt(),
            settings = page.settings.map { SensorSetting(it.key, it.value) },
            next = page.next?.toInt(),
        )
    }

    fun accepted(response: String) {
        try {
            validateSensorSettingReply(response)
        } catch (error: FfiException) {
            if (error is FfiException.Op && error.error == OpError.SensorSettingRejected) {
                throw RemoteNodeError.SensorSettingRejected
            }
            invalid()
        }
    }

    private fun invalid(): Nothing = throw RemoteNodeError.InvalidResponse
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
