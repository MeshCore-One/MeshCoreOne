package one.meshcore.remotenode

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.backup.ContactDto
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.model.ContactType
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.runReportingException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

interface RemoteNodeContactStore {
    suspend fun contactFloodRouted(radioID: Uuid, publicKey: ByteArray): Boolean?

    suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = null
}

sealed interface RemoteNodeEvent {
    data class SessionStateChanged(val sessionID: Uuid, val isConnected: Boolean) : RemoteNodeEvent
}

object RemoteOperationTimeoutPolicy {
    val DEFAULT_CLI: Duration = 10.seconds
    val FIRE_AND_FORGET_CLI: Duration = 2.seconds
    val FAILED_REPAIR_WINDOW: Duration = 120.seconds
}

fun RemoteNodeRole.Companion.fromContactType(type: ContactType): RemoteNodeRole? = when (type) {
    ContactType.REPEATER -> RemoteNodeRole.REPEATER
    ContactType.ROOM -> RemoteNodeRole.ROOM_SERVER
    ContactType.SENSOR -> RemoteNodeRole.SENSOR
    ContactType.CHAT -> null
}

enum class NeighborSortOrder(val raw: Int) {
    NEWEST_FIRST(0),
    OLDEST_FIRST(1),
    STRONGEST_FIRST(2),
    WEAKEST_FIRST(3),
    ;

    companion object {
        val DEFAULT = NEWEST_FIRST

        fun fromRaw(raw: Int): NeighborSortOrder? = entries.firstOrNull { it.raw == raw }
    }
}

suspend fun <T> applyIfChanged(
    current: T?,
    original: T?,
    command: (T) -> String,
    succeeded: suspend (String) -> Boolean,
    commit: (T) -> Unit,
): Boolean {
    currentCoroutineContext().ensureActive()
    val value = current
    return when {
        value == null || value == original -> true
        else -> {
            val applied = succeeded(command(value))
            currentCoroutineContext().ensureActive()
            if (applied) commit(value)
            applied
        }
    }
}

suspend fun <T> checkedSettingsCommand(send: suspend () -> T): T {
    val context = currentCoroutineContext()
    return runReportingException(
        onFailure = { error ->
            context.ensureActive()
            throw error
        },
    ) {
        context.ensureActive()
        send().also { context.ensureActive() }
    }
}

class InMemoryNodePasswordStore : NodePasswordStore {
    private val mutex = Mutex()
    private val legacyPasswords = mutableMapOf<String, String>()
    private val scopedPasswords = mutableMapOf<Pair<NodePasswordScope, String>, String>()

    override suspend fun storePassword(publicKey: ByteArray, password: String) = mutex.withLock {
        val k = key(publicKey)
        legacyPasswords[k] = password
        scopedPasswords.remove(NodePasswordScope.ROOM_MEMBER to k)
        scopedPasswords.remove(NodePasswordScope.REMOTE_ADMIN to k)
        Unit
    }

    override suspend fun retrievePassword(publicKey: ByteArray): String? = mutex.withLock {
        val k = key(publicKey)
        legacyPasswords[k]
            ?: scopedPasswords[NodePasswordScope.REMOTE_ADMIN to k]
            ?: scopedPasswords[NodePasswordScope.ROOM_MEMBER to k]
    }

    override suspend fun deletePassword(publicKey: ByteArray) = mutex.withLock {
        val k = key(publicKey)
        legacyPasswords.remove(k)
        scopedPasswords.remove(NodePasswordScope.ROOM_MEMBER to k)
        scopedPasswords.remove(NodePasswordScope.REMOTE_ADMIN to k)
        Unit
    }

    override suspend fun hasPassword(publicKey: ByteArray): Boolean = mutex.withLock {
        val k = key(publicKey)
        legacyPasswords.containsKey(k) ||
            scopedPasswords.containsKey(NodePasswordScope.REMOTE_ADMIN to k) ||
            scopedPasswords.containsKey(NodePasswordScope.ROOM_MEMBER to k)
    }

    override suspend fun storePassword(scope: NodePasswordScope, publicKey: ByteArray, password: String) =
        mutex.withLock {
            val k = key(publicKey)
            ScopedNodePasswordMigration.saveScoped(
                scope = scope,
                password = password,
                hasSlot = { s -> scopedPasswords.containsKey(s to k) },
                loadLegacy = { legacyOutcomeLocked(k) },
                saveSlot = { s, pw -> scopedPasswords[s to k] = pw },
                deleteLegacy = { legacyPasswords.remove(k) },
            )
        }

    override suspend fun retrievePasswordOutcome(
        scope: NodePasswordScope,
        publicKey: ByteArray,
    ): NodePasswordLoadOutcome = mutex.withLock {
        val k = key(publicKey)
        ScopedNodePasswordMigration.loadScoped(
            scope = scope,
            loadSlot = { s ->
                scopedPasswords[s to k]?.let(NodePasswordLoadOutcome::Found) ?: NodePasswordLoadOutcome.NotFound
            },
            loadLegacy = { legacyOutcomeLocked(k) },
        )
    }

    override suspend fun deletePassword(scope: NodePasswordScope, publicKey: ByteArray) = mutex.withLock {
        val k = key(publicKey)
        ScopedNodePasswordMigration.deleteScoped(
            scope = scope,
            hasSlot = { s -> scopedPasswords.containsKey(s to k) },
            loadLegacy = { legacyOutcomeLocked(k) },
            saveSlot = { s, pw -> scopedPasswords[s to k] = pw },
            deleteSlot = { s -> scopedPasswords.remove(s to k) },
            deleteLegacy = { legacyPasswords.remove(k) },
        )
    }

    override suspend fun hasPassword(scope: NodePasswordScope, publicKey: ByteArray): Boolean = mutex.withLock {
        val k = key(publicKey)
        scopedPasswords.containsKey(scope to k) || legacyPasswords.containsKey(k)
    }

    private fun legacyOutcomeLocked(key: String): NodePasswordLoadOutcome =
        legacyPasswords[key]?.let(NodePasswordLoadOutcome::Found) ?: NodePasswordLoadOutcome.NotFound

    private fun key(publicKey: ByteArray): String = publicKey.joinToString(",")
}

data class LoginResult(
    val success: Boolean,
    val isAdmin: Boolean,
    val permissionLevel: RoomPermissionLevel,
    val publicKeyPrefix: ByteArray,
    val firmwareLevel: Int? = null,
    val scope: NodePasswordScope? = null,
) {
    fun permissionLevel(role: RemoteNodeRole): RoomPermissionLevel = when {
        role != RemoteNodeRole.SENSOR -> permissionLevel
        isAdmin -> RoomPermissionLevel.ADMIN
        else -> RoomPermissionLevel.GUEST
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LoginResult) return false
        return success == other.success &&
            isAdmin == other.isAdmin &&
            permissionLevel == other.permissionLevel &&
            publicKeyPrefix.contentEquals(other.publicKeyPrefix) &&
            firmwareLevel == other.firmwareLevel &&
            scope == other.scope
    }

    override fun hashCode(): Int {
        var result = success.hashCode()
        result = 31 * result + isAdmin.hashCode()
        result = 31 * result + permissionLevel.hashCode()
        result = 31 * result + publicKeyPrefix.contentHashCode()
        result = 31 * result + (firmwareLevel ?: -1)
        result = 31 * result + (scope?.hashCode() ?: 0)
        return result
    }
}

data class NeighborPageQuery(
    val count: Int = DEFAULT_COUNT,
    val offset: Int = 0,
    val orderBy: NeighborSortOrder = NeighborSortOrder.NEWEST_FIRST,
    val pubkeyPrefixLength: Int = DEFAULT_PUBKEY_PREFIX_LENGTH,
    val priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
) {
    companion object {
        const val DEFAULT_COUNT = 20
        const val DEFAULT_PUBKEY_PREFIX_LENGTH = 6
    }
}
