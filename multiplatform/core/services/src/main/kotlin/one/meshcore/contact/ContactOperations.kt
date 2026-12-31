package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import one.meshcore.backup.ContactDto
import one.meshcore.connection.contactDeviceFailure
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.PathInfo
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.remotenode.RemoteAdminTargetStore
import one.meshcore.remotenode.RemoteNodeService
import one.meshcore.remotenode.removeSession
import one.meshcore.runExceptionFallback
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toFfiPublicKey
import one.meshcore.rust.toException
import uniffi.mc1_app.ContactMutationAction
import uniffi.mc1_ffi.FfiRadioWrite
import uniffi.mc1_ffi.MeshPath
import uniffi.mc1_ffi.zcVcontactPublicKey

private const val FLOOD_PATH_LEN = 0xFF
private const val PATH_HASH_SIZE_SHIFT = 6

private fun MeshPath.encodedLengthInt(): Int {
    val hs = hashSize.toInt()
    if (hs == 0) return FLOOD_PATH_LEN
    return ((hs - 1) shl PATH_HASH_SIZE_SHIFT) or (bytes.size / hs)
}

internal class ContactRadioCommands(private val dependencies: Dependencies) {
    data class Dependencies(
        val backend: ContactRadioBackend,
        val store: ContactStore,
        val mapShareError: (Int) -> ContactServiceError?,
    )

    suspend fun resetPath(radioID: Uuid, publicKey: ByteArray) {
        val contact = dependencies.store.fetchContact(radioID, publicKey)
            ?: throw ContactServiceError.ContactNotFound()
        dependencies.backend.execContactOp(errorMapper = ::mapContactRemoteError) {
            mutateContactReturning(contact.id.toFfiBytes(), ContactMutationAction.ResetPath)
        }
    }

    suspend fun discoverPath(
        radioID: Uuid,
        publicKey: ByteArray,
        priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
    ): PathInfo {
        val contact = dependencies.store.fetchContact(radioID, publicKey)
            ?: throw ContactServiceError.ContactNotFound()
        val discovered = dependencies.backend.execContactOp(errorMapper = ::mapContactRemoteError) {
            discoverContactPath(contact.id.toFfiBytes(), priority == MeshRequestPriority.BACKGROUND)
        }
        return PathInfo(
            discovered.publicKeyPrefix.toImmutableBytes(),
            discovered.outPath.encodedLengthInt(),
            discovered.outPath.bytes.toImmutableBytes(),
            discovered.inPath.encodedLengthInt(),
            discovered.inPath.bytes.toImmutableBytes(),
        )
    }

    suspend fun shareContact(publicKey: ByteArray) {
        runContactSession(mapDeviceCode = dependencies.mapShareError) {
            dependencies.backend.execContactOp(errorMapper = { it.toException() }) {
                applyRadioWrite(FfiRadioWrite.ShareContact(publicKey.toFfiPublicKey()))
            }
        }
    }

    suspend fun setPath(radioID: Uuid, publicKey: ByteArray, path: ByteArray, pathLength: Int) {
        val existing = dependencies.store.fetchContact(radioID, publicKey)
            ?: throw ContactServiceError.ContactNotFound()
        dependencies.backend.execContactOp(errorMapper = ::mapContactRemoteError) {
            mutateContactReturning(
                existing.id.toFfiBytes(),
                ContactMutationAction.SetPath(outPathLength = pathLength.toUByte(), outPath = path),
            )
        }
    }
}

suspend fun ContactService.readContactsOrNull(radioID: Uuid): List<ContactDto>? =
    runExceptionFallback({ null }) { getContacts(radioID) }

class RemoteNodeServiceSessionCleanup(
    private val store: RemoteAdminTargetStore,
    private val remoteNodeService: RemoteNodeService,
    private val radioID: () -> Uuid?,
) : RemoteNodeSessionCleanup {
    override suspend fun findSessionId(publicKey: ByteArray): Uuid? {
        val currentRadio = radioID() ?: return null
        return store.fetchTargetByPublicKey(currentRadio, publicKey)?.id
    }

    override suspend fun removeSession(publicKey: ByteArray) {
        val sessionId = findSessionId(publicKey) ?: return
        remoteNodeService.removeSession(sessionId, publicKey)
    }
}

fun interface RemoteNodeSessionCleanup {
    suspend fun findSessionId(publicKey: ByteArray): Uuid? = null

    suspend fun removeSession(publicKey: ByteArray)
}

@Suppress("TooGenericExceptionCaught")
internal suspend inline fun <T> runContactSession(
    noinline mapDeviceCode: ((Int) -> ContactServiceError?)?,
    block: () -> T,
): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    throw contactSessionFailure(error, mapDeviceCode)
}

internal fun contactSessionFailure(
    error: Throwable,
    mapDeviceCode: ((Int) -> ContactServiceError?)?,
): ContactServiceError = when (error) {
    is ContactServiceError -> error
    is ContactDeviceException ->
        mapDeviceCode?.invoke(error.firmwareCode) ?: ContactServiceError.SessionError(error)
    is MeshBridgeException -> when (val mapped = contactDeviceFailure(error)) {
        is ContactDeviceException ->
            mapDeviceCode?.invoke(mapped.firmwareCode) ?: ContactServiceError.SessionError(mapped)
        else -> ContactServiceError.SessionError(mapped)
    }
    else -> ContactServiceError.SessionError(error)
}

suspend fun runOcvCurveSave(onCancel: () -> Unit, onFailure: () -> Unit, block: suspend () -> Unit) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        onCancel()
        throw cancelled
    } catch (_: Exception) {
        onFailure()
    }
}

// ZephCore virtual loopback admin contact: SHA256("zc-vcontact" || self_pub_key);
// never a real table slot, so skip prune and CMD_REMOVE.
object VContactIdentity {
    private const val PUBLIC_KEY_SIZE = 32

    fun publicKey(selfPublicKey: ByteArray): ByteArray? = zcVcontactPublicKey(selfPublicKey)?.toBytes()

    fun isVContact(publicKey: ByteArray, selfPublicKey: ByteArray): Boolean {
        if (publicKey.size != PUBLIC_KEY_SIZE) return false
        return publicKey.contentEquals(publicKey(selfPublicKey))
    }

    fun isVContact(publicKeyHex: String, selfPublicKeys: List<ByteArray>): Boolean {
        val publicKey = decodeHex(publicKeyHex) ?: return false
        if (publicKey.size != PUBLIC_KEY_SIZE) return false
        return selfPublicKeys.any { isVContact(publicKey, it) }
    }
}

const val REMOVE_CONTACT_IGNORED_V_CONTACT =
    "removeContact ignored for ZephCore V-contact (remove disabled)"

const val REMOVE_LOCAL_CONTACT_IGNORED_V_CONTACT =
    "removeLocalContact ignored for ZephCore V-contact (remove disabled)"
