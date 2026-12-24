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
    private val passwords = mutableMapOf<String, String>()

    override suspend fun storePassword(publicKey: ByteArray, password: String) = mutex.withLock {
        passwords[key(publicKey)] = password
        Unit
    }

    override suspend fun retrievePassword(publicKey: ByteArray): String? = mutex.withLock { passwords[key(publicKey)] }

    override suspend fun deletePassword(publicKey: ByteArray) = mutex.withLock {
        passwords.remove(key(publicKey))
        Unit
    }

    override suspend fun hasPassword(publicKey: ByteArray): Boolean =
        mutex.withLock { passwords.containsKey(key(publicKey)) }

    private fun key(publicKey: ByteArray): String = publicKey.joinToString(",")
}

data class LoginResult(
    val success: Boolean,
    val isAdmin: Boolean,
    val permissionLevel: RoomPermissionLevel,
    val publicKeyPrefix: ByteArray,
    val firmwareLevel: Int? = null,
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
            firmwareLevel == other.firmwareLevel
    }

    override fun hashCode(): Int {
        var result = success.hashCode()
        result = 31 * result + isAdmin.hashCode()
        result = 31 * result + permissionLevel.hashCode()
        result = 31 * result + publicKeyPrefix.contentHashCode()
        result = 31 * result + (firmwareLevel ?: -1)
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
