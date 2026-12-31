package one.meshcore.contact

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import one.meshcore.chat.IngestNotifier
import one.meshcore.model.Uuid
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.removeDeliveredForRoom
import one.meshcore.pathedit.DiscoveredNode
import one.meshcore.remotenode.toRemoteNodeError
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.toException
import one.meshcore.settings.PersistentLogger
import one.meshcore.ui.formatTemplate
import uniffi.mc1_app.ContactMutationAction
import uniffi.mc1_app.OpError
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiRadioWrite
import uniffi.mc1_ffi.MeshPath
import kotlin.math.roundToInt
import uniffi.mc1_codecs.ContactType as RustContactType
import uniffi.mc1_ffi.MeshContact as RustMeshContact

private const val MICRODEGREES_PER_DEGREE = 1_000_000.0
private const val FLOOD_PATH_LEN_SENTINEL = 0xFF
private const val PATH_HASH_SIZE_SHIFT = 6
private const val PATH_HASH_SIZE_MASK = 0x03
private const val PATH_HOP_COUNT_MASK = 0x3F
private const val MAX_HASH_SIZE = 3
private const val CONTACT_TYPE_NONE = 0
private const val CONTACT_TYPE_CHAT = 1
private const val CONTACT_TYPE_REPEATER = 2
private const val CONTACT_TYPE_ROOM = 3
private const val CONTACT_TYPE_SENSOR = 4

private fun Int.toRustContactType(): RustContactType = when (this) {
    CONTACT_TYPE_NONE -> RustContactType.None
    CONTACT_TYPE_CHAT -> RustContactType.Chat
    CONTACT_TYPE_REPEATER -> RustContactType.Repeater
    CONTACT_TYPE_ROOM -> RustContactType.Room
    CONTACT_TYPE_SENSOR -> RustContactType.Sensor
    else -> RustContactType.Unknown(toUByte())
}

private fun decodeMeshPath(outPathLength: Int, outPath: ByteArray): MeshPath {
    val lenByte = outPathLength and 0xFF
    if (lenByte == FLOOD_PATH_LEN_SENTINEL) return MeshPath(hashSize = 0u, bytes = ByteArray(0))
    val hashSize = ((lenByte ushr PATH_HASH_SIZE_SHIFT) and PATH_HASH_SIZE_MASK) + 1
    if (hashSize > MAX_HASH_SIZE) return MeshPath(hashSize = 0u, bytes = ByteArray(0))
    val hopCount = lenByte and PATH_HOP_COUNT_MASK
    val byteLen = (hopCount * hashSize).coerceAtMost(outPath.size)
    val aligned = byteLen - (byteLen % hashSize)
    return MeshPath(hashSize = hashSize.toUByte(), bytes = outPath.copyOf(aligned))
}

internal fun ContactFrame.toFfiMeshContact(): RustMeshContact = RustMeshContact(
    publicKey = publicKey,
    contactType = typeRawValue.toRustContactType(),
    flags = flags.toUByte(),
    outPath = decodeMeshPath(outPathLength, outPath),
    advertisedName = name,
    lastAdvertisementSecs = lastAdvertTimestamp.coerceAtLeast(0L).toUInt(),
    latitudeE6 = (latitude * MICRODEGREES_PER_DEGREE).roundToInt(),
    longitudeE6 = (longitude * MICRODEGREES_PER_DEGREE).roundToInt(),
    lastModifiedSecs = lastModified.coerceAtLeast(0L).toUInt(),
)

internal class ContactDirectory(private val dependencies: Dependencies) {
    var beforeLocalDelete: (suspend (ByteArray) -> Unit)? = null
    internal var operationMutex: ContactOperationGate = ContactOperationGate()
    internal var isBulkMutationActive: () -> Boolean = { false }

    data class Dependencies(
        val backend: ContactRadioBackend,
        val store: ContactStore,
        val syncCoordinator: ContactSyncCoordinator?,
        val cleanupCoordinator: ContactCleanupHandling?,
        val identityGuard: ContactIdentityGuard,
        val nodeStorage: ContactNodeStorage,
        val logger: PersistentLogger?,
    )

    suspend fun addOrUpdateContact(radioID: Uuid, frame: ContactFrame, radioIDAtInsert: (() -> Uuid?)? = null) {
        val expectedRadioId = radioIDAtInsert?.invoke() ?: radioID
        val activeRadioId = dependencies.backend.activeRadioId()
        if (expectedRadioId != radioID || (activeRadioId != null && activeRadioId != radioID)) {
            throw ContactServiceError.NotConnected()
        }
        dependencies.backend.execContactOp(errorMapper = ::mapContactSettingsError) {
            applyRadioWrite(FfiRadioWrite.AddContact(frame.toFfiMeshContact()))
        }
        dependencies.syncCoordinator?.notifyContactsChanged()
    }

    suspend fun removeContact(radioID: Uuid, publicKey: ByteArray) {
        if (dependencies.identityGuard.isProtectedVContact(radioID, publicKey)) {
            dependencies.logger?.info(REMOVE_CONTACT_IGNORED_V_CONTACT)
            return
        }
        val existing = dependencies.store.fetchContact(radioID, publicKey)
            ?: throw ContactServiceError.ContactNotFound()
        if (existing.isVirtualLocalCli) {
            dependencies.logger?.info(REMOVE_CONTACT_IGNORED_V_CONTACT)
            return
        }
        dependencies.backend.execContactOp(errorMapper = ::mapContactRemoteError) {
            mutateContactReturning(existing.id.toFfiBytes(), ContactMutationAction.RemoveContact)
        }
    }

    suspend fun removeLocalContact(contactID: Uuid, publicKey: ByteArray) = operationMutex.withLock {
        currentCoroutineContext().ensureActive()
        val existing = dependencies.store.fetchContact(contactID)
        val radioID = existing?.radioID
        if (existing?.isVirtualLocalCli == true ||
            (radioID != null && dependencies.identityGuard.isProtectedVContact(radioID, publicKey))
        ) {
            dependencies.logger?.info(REMOVE_LOCAL_CONTACT_IGNORED_V_CONTACT)
            return@withLock
        }
        beforeLocalDelete?.invoke(publicKey)
        dependencies.store.deleteContact(contactID)
        dependencies.cleanupCoordinator?.handleCleanup(contactID, ContactCleanupReason.DELETED, publicKey)
        dependencies.nodeStorage.publishNodeDeleted()
        if (!isBulkMutationActive()) dependencies.syncCoordinator?.notifyContactsChanged()
    }
}

internal fun mapContactSettingsError(error: FfiException): ContactServiceError = when (error) {
    is FfiException.VirtualLocalCliNotAllowed -> ContactServiceError.VirtualLocalCliNotAllowed()
    is FfiException.Op -> mapContactSettingsError(error.error)
    else -> ContactServiceError.SessionError(error.toException())
}

private fun mapContactSettingsError(error: OpError): ContactServiceError = when (error) {
    OpError.RadioContactsFull -> ContactServiceError.ContactTableFull()
    OpError.ContactNotFound -> ContactServiceError.ContactNotFound()
    OpError.VirtualLocalCliNotAllowed -> ContactServiceError.VirtualLocalCliNotAllowed()
    is OpError.DeviceError -> when (error.code.toInt()) {
        ContactProtocolErrorCode.TABLE_FULL -> ContactServiceError.ContactTableFull()
        ContactProtocolErrorCode.NOT_FOUND -> ContactServiceError.ContactNotFound()
        else -> ContactServiceError.SessionError(error.toException())
    }
    else -> ContactServiceError.SessionError(error.toException())
}

internal fun mapContactRemoteError(error: FfiException): ContactServiceError = when (error) {
    is FfiException.VirtualLocalCliNotAllowed -> ContactServiceError.VirtualLocalCliNotAllowed()
    is FfiException.Op -> mapContactRemoteError(error.error)
    else -> ContactServiceError.SessionError(error.toRemoteNodeError())
}

private fun mapContactRemoteError(error: OpError): ContactServiceError = when (error) {
    OpError.ContactNotFound -> ContactServiceError.ContactNotFound()
    OpError.RadioContactsFull -> ContactServiceError.ContactTableFull()
    OpError.RemoveFromWatchlistBeforeUnfavorite -> ContactServiceError.RemoveFromWatchlistBeforeUnfavorite()
    OpError.VirtualLocalCliNotAllowed -> ContactServiceError.VirtualLocalCliNotAllowed()
    is OpError.DeviceError -> when (error.code.toInt()) {
        ContactProtocolErrorCode.NOT_FOUND -> ContactServiceError.ContactNotFound()
        ContactProtocolErrorCode.TABLE_FULL -> ContactServiceError.ContactTableFull()
        else -> ContactServiceError.SessionError(error.toRemoteNodeError())
    }
    else -> ContactServiceError.SessionError(error.toRemoteNodeError())
}

interface ContactSyncCoordinator {
    suspend fun notifyContactsChanged()
    suspend fun notifyConversationsChanged()
}

fun DiscoveredNode.asPrefixCandidate(): PrefixCandidate = PrefixCandidate(
    publicKey = publicKey,
    name = name,
    location = location,
    lastAdvertTimestamp = lastAdvertTimestamp,
    recencySeconds = lastAdvertTimestamp,
)

class NotifierContactNotificationCleanup(private val notifier: IngestNotifier?) : ContactNotificationCleanup {
    override suspend fun removeDeliveredNotifications(contactID: Uuid) {
        notifier?.removeDeliveredForContact(contactID)
    }

    override suspend fun removeContactShortcut(contactID: Uuid) {
        notifier?.removeConversationShortcuts(listOf(ConversationKey.direct(contactID)))
    }

    override suspend fun removeDeliveredRoomNotifications(sessionID: Uuid) {
        (notifier as? NotificationCoordinator)?.removeDeliveredForRoom(sessionID)
    }

    override suspend fun removeRoomShortcut(sessionID: Uuid) {
        notifier?.removeConversationShortcuts(listOf(ConversationKey.room(sessionID)))
    }

    override suspend fun updateBadgeCount() {
        notifier?.updateBadge()
    }
}

fun pathAccessibilityLabel(
    isFloodRouted: Boolean,
    pathHopCount: Int,
    pathDisplay: String,
    copy: PathAccessibilityCopy,
): String = when {
    isFloodRouted -> copy.floodLabel
    pathHopCount == 0 -> copy.directLabel
    else -> formatTemplate(copy.prefixTemplate, listOf(pathDisplay))
}

data class PathAccessibilityCopy(val floodLabel: String, val directLabel: String, val prefixTemplate: String)
