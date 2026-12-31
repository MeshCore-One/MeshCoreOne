package one.meshcore.contact

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import one.meshcore.backup.ContactDto
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.PathInfo
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.model.toUppercaseHex
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.radioIdOrNull
import one.meshcore.rust.stores.toDomainDto
import one.meshcore.rustffi.ContactId
import one.meshcore.settings.PersistentLogger
import uniffi.mc1_app.ContactMutationAction
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiRadioWrite
import uniffi.mc1_ffi.FfiSessionAction
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import uniffi.mc1_ffi.PathInfo as RustPathInfo

interface ContactRadioBackend {
    suspend fun activeRadioId(): Uuid?
    suspend fun applyRadioWrite(write: FfiRadioWrite)
    suspend fun mutateContactReturning(contactId: ByteArray, action: ContactMutationAction): ContactDto?
    suspend fun discoverContactPath(contactId: ByteArray, isBackground: Boolean): RustPathInfo
    suspend fun triggerFullSync(forceFullSync: Boolean)
}

@Suppress("SwallowedException")
internal suspend inline fun <T> ContactRadioBackend.execContactOp(
    crossinline errorMapper: (FfiException) -> Throwable,
    crossinline block: suspend ContactRadioBackend.() -> T,
): T = try {
    block()
} catch (error: FfiException) {
    throw errorMapper(error)
}

internal class RustContactRadioBackend(private val host: RustRuntimeHost) : ContactRadioBackend {
    override suspend fun activeRadioId(): Uuid? = host.connectionState.value.radioIdOrNull?.toMc1Uuid()

    override suspend fun applyRadioWrite(write: FfiRadioWrite) =
        host.runAsyncOp { rt, c -> rt.applyRadioWrite(write, c) }

    override suspend fun mutateContactReturning(contactId: ByteArray, action: ContactMutationAction): ContactDto? =
        host.runAsyncOp { rt, c ->
            rt.mutateContactReturning(ContactId.fromBytes(contactId), action, c)?.toDomainDto()
        }

    override suspend fun discoverContactPath(contactId: ByteArray, isBackground: Boolean): RustPathInfo =
        host.runAsyncOp { rt, c -> rt.discoverContactPath(contactId, isBackground, c) }

    override suspend fun triggerFullSync(forceFullSync: Boolean) =
        host.dispatch(FfiSessionAction.TriggerFullSync(forceFullSync))
}

class ContactService constructor(
    val store: ContactStore,
    internal val now: () -> Long,
    internal val backend: ContactRadioBackend,
    collaborators: ContactServiceCollaborators = ContactServiceCollaborators(),
    edges: ContactServiceEdges = ContactServiceEdges(),
) {
    constructor(
        store: ContactStore,
        now: () -> Long,
        engine: RustRuntimeHost,
        collaborators: ContactServiceCollaborators = ContactServiceCollaborators(),
        edges: ContactServiceEdges = ContactServiceEdges(),
    ) : this(store, now, RustContactRadioBackend(engine), collaborators, edges)

    internal val syncCoordinator = collaborators.syncCoordinator
    internal val cleanupCoordinator = collaborators.cleanupCoordinator
    private val selfPublicKey = edges.selfPublicKey
    internal val logger = edges.logger

    internal val eventsFlow = MutableSharedFlow<ContactServiceEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    internal val contactNodeStorage = ContactNodeStorage(eventsFlow, logger)

    val isNodeStorageFull: StateFlow<Boolean> = contactNodeStorage.isFull

    suspend fun resetPath(radioID: Uuid, publicKey: ByteArray) = contactRadioCommands.resetPath(radioID, publicKey)

    private fun shareContactError(code: Int): ContactServiceError? = when (code) {
        ContactProtocolErrorCode.TABLE_FULL -> ContactServiceError.ShareContactUnavailable()
        ContactProtocolErrorCode.NOT_FOUND -> ContactServiceError.ContactNotFound()
        else -> null
    }

    internal val contactHeardRecorder = ContactHeardRecorder(
        store = store,
        logger = logger,
        now = now,
    )
    internal val contactIdentityGuard = ContactIdentityGuard(selfPublicKey)

    private val bulkMutationLock = ReentrantLock()
    private var bulkMutationDepth = 0

    val isBulkContactMutationActive: Boolean
        get() = bulkMutationLock.withLock { bulkMutationDepth > 0 }

    fun beginBulkContactMutation() {
        bulkMutationLock.withLock { bulkMutationDepth += 1 }
    }

    suspend fun endBulkContactMutation(didMutateRadio: Boolean) {
        val leftBulk = bulkMutationLock.withLock {
            if (bulkMutationDepth > 0) bulkMutationDepth -= 1
            bulkMutationDepth == 0
        }
        if (leftBulk && didMutateRadio) {
            syncCoordinator?.notifyContactsChanged()
        }
    }

    private val contactOperationMutex = ContactOperationGate()
    internal val contactDirectory = ContactDirectory(
        ContactDirectory.Dependencies(
            backend = backend,
            store = store,
            syncCoordinator = syncCoordinator,
            cleanupCoordinator = cleanupCoordinator,
            identityGuard = contactIdentityGuard,
            nodeStorage = contactNodeStorage,
            logger = logger,
        ),
    ).also { directory ->
        directory.operationMutex = contactOperationMutex
        directory.isBulkMutationActive = { isBulkContactMutationActive }
    }

    internal val contactMessageClearer = ContactMessageClearer(
        store = store,
        cleanupCoordinator = cleanupCoordinator,
        syncCoordinator = syncCoordinator,
        eventsFlow = eventsFlow,
    )
    internal val contactRadioCommands = ContactRadioCommands(
        ContactRadioCommands.Dependencies(
            backend = backend,
            store = store,
            syncCoordinator = syncCoordinator,
            mapShareError = ::shareContactError,
        ),
    )
    internal val contactPreferences = ContactPreferences(
        backend = backend,
        store = store,
        syncCoordinator = syncCoordinator,
        cleanupCoordinator = cleanupCoordinator,
        operationMutex = contactOperationMutex,
    )

    companion object {
        fun exportContactURI(name: String, publicKey: ByteArray, type: ContactType): String =
            ContactCardUri.export(name = name, publicKey = publicKey, type = type)
    }
}

data class ContactServiceCollaborators(
    val syncCoordinator: ContactSyncCoordinator? = null,
    val cleanupCoordinator: ContactCleanupHandling? = null,
)

data class ContactServiceEdges(
    val selfPublicKey: suspend (Uuid) -> ByteArray? = { null },
    val logger: PersistentLogger? = null,
)

sealed class ContactServiceEvent {
    data object NodeDeleted : ContactServiceEvent()

    data class MessagesCleared(val contactID: Uuid) : ContactServiceEvent()

    data class ContactAdvertisementApplied(val radioID: Uuid, val publicKey: ByteArray) : ContactServiceEvent() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ContactAdvertisementApplied) return false
            return radioID == other.radioID && publicKey.contentEquals(other.publicKey)
        }

        override fun hashCode(): Int = 31 * radioID.hashCode() + publicKey.contentHashCode()
    }
}

val ContactServiceEvent.reloadsContactUi: Boolean
    get() = this is ContactServiceEvent.ContactAdvertisementApplied ||
        this is ContactServiceEvent.NodeDeleted

suspend fun ContactService.syncContactsForRefresh() = backend.triggerFullSync(forceFullSync = true)

suspend fun ContactService.addOrUpdateContact(
    radioID: Uuid,
    frame: ContactFrame,
    radioIDAtInsert: (() -> Uuid?)? = null,
) = contactDirectory.addOrUpdateContact(radioID, frame, radioIDAtInsert)

suspend fun ContactService.removeContact(radioID: Uuid, publicKey: ByteArray) =
    contactDirectory.removeContact(radioID, publicKey)

suspend fun ContactService.removeLocalContact(contactID: Uuid, publicKey: ByteArray) =
    contactDirectory.removeLocalContact(contactID, publicKey)

internal suspend fun ContactService.isProtectedVContact(radioID: Uuid, publicKey: ByteArray): Boolean =
    contactIdentityGuard.isProtectedVContact(radioID, publicKey)

internal suspend fun ContactService.excludingProtectedVContact(
    radioID: Uuid,
    contacts: List<ContactDto>,
): List<ContactDto> = contactIdentityGuard.excludingProtectedVContact(radioID, contacts)

suspend fun ContactService.markHeard(radioID: Uuid, publicKey: ByteArray) =
    contactHeardRecorder.markHeard(radioID, publicKey)

internal suspend fun ContactService.stampHeardOnAir(
    radioID: Uuid,
    publicKey: ByteArray,
    atEpochSeconds: Long,
): Boolean = contactHeardRecorder.stampHeardOnAir(radioID, publicKey, atEpochSeconds)

suspend fun ContactService.discoverPath(
    radioID: Uuid,
    publicKey: ByteArray,
    priority: MeshRequestPriority = MeshRequestPriority.INTERACTIVE,
): PathInfo = contactRadioCommands.discoverPath(radioID, publicKey, priority)

suspend fun ContactService.setPath(radioID: Uuid, publicKey: ByteArray, path: ByteArray, pathLength: Int) =
    contactRadioCommands.setPath(radioID, publicKey, path, pathLength)

object ContactShareContent {
    const val COPY_FEEDBACK_MS: Long = 2000

    fun compactPublicKeyHex(publicKey: ByteArray): String = publicKey.toUppercaseHex()

    fun uri(name: String, publicKey: ByteArray, type: ContactType): String =
        ContactService.exportContactURI(name = name, publicKey = publicKey, type = type)
}

object ContactShareToken {
    const val PATTERN: String = """<[0-9a-fA-F]{64}:\d+:[^>]+>"""

    private val regex = Regex(PATTERN)
    private const val TOKEN_OPEN = '<'
    private const val TOKEN_CLOSE = '>'
    private const val FIELD_SEPARATOR = ':'
    private const val EXPECTED_FIELD_COUNT = 3
    private const val PUBLIC_KEY_SIZE_BYTES = 32
    private val TYPE_RANGE = 0..UByte.MAX_VALUE.toInt()

    fun format(publicKey: ByteArray, type: ContactType, name: String): String {
        val hex = publicKey.toUppercaseHex()
        val sanitizedName = name.filter { it != TOKEN_CLOSE }
        return "$TOKEN_OPEN$hex$FIELD_SEPARATOR${type.raw}$FIELD_SEPARATOR$sanitizedName$TOKEN_CLOSE"
    }

    fun parse(text: String): ContactCard? = regex.find(text)?.let { contactCard(it.value) }

    fun extractAll(text: String): List<ContactCard> = regex.findAll(text).mapNotNull { contactCard(it.value) }.toList()

    private fun contactCard(matched: String): ContactCard? {
        val interior = matched.substring(1, matched.length - 1)
        val fields = interior.split(FIELD_SEPARATOR, limit = EXPECTED_FIELD_COUNT)
        if (fields.size != EXPECTED_FIELD_COUNT) return null
        val publicKey = decodeHex(fields[0])?.takeIf { it.size == PUBLIC_KEY_SIZE_BYTES }
        val contactType = fields[1].toIntOrNull()?.takeIf { it in TYPE_RANGE }?.let(ContactType::fromRaw)
        val name = fields[2]
        return if (publicKey != null && contactType != null && name.isNotEmpty()) {
            ContactCard(name = name, publicKey = publicKey, contactType = contactType)
        } else {
            null
        }
    }
}
