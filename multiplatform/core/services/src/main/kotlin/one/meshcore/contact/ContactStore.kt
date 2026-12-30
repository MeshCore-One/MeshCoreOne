package one.meshcore.contact

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.settings.TelemetryContactFlagBits

@Suppress("TooManyFunctions")
interface ContactStore :
    ContactBookkeeping,
    ContactFieldUpdates {
    fun observeContacts(radioID: Uuid): Flow<List<ContactDto>> = emptyFlow()

    suspend fun fetchContacts(radioID: Uuid): List<ContactDto>

    suspend fun countContacts(radioID: Uuid): Int = fetchContacts(radioID).size

    suspend fun fetchBlockedContacts(radioID: Uuid): List<ContactDto>

    suspend fun fetchConversations(radioID: Uuid): List<ContactDto>

    suspend fun fetchContact(id: Uuid): ContactDto?

    suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto?

    suspend fun fetchContactByPrefix(radioID: Uuid, publicKeyPrefix: ByteArray): PrefixMatch = PrefixMatch.None

    suspend fun updateContactAvatar(contactID: Uuid, imageData: ByteArray?): ContactDto?

    suspend fun removeFromWatchlist(contactID: Uuid, radioID: Uuid): ContactDto

    suspend fun deleteContact(id: Uuid)

    suspend fun deleteContacts(
        radioID: Uuid,
        publicKeys: Collection<ByteArray>,
        skippingPublicKeys: suspend () -> Set<String> = { emptySet() },
    ): List<Uuid> {
        if (publicKeys.isEmpty()) return emptyList()
        val deleted = mutableListOf<Uuid>()
        for (key in publicKeys) {
            val hex = key.toUppercaseHex()
            if (hex !in skippingPublicKeys()) {
                val contact = fetchContact(radioID, key)
                if (contact != null && hex !in skippingPublicKeys()) {
                    deleteContact(contact.id)
                    deleted += contact.id
                }
            }
        }
        return deleted
    }
}

fun ContactDto.watchlistRowFor(radioID: Uuid): ContactDto {
    if (this.radioID != radioID) throw ContactStoreError.ContactNotFound()
    if (!supportsWatchlist()) throw ContactStoreError.InvalidData()
    return this
}

class ContactServiceEventBinding(private val scope: CoroutineScope) {
    private var observed: ContactService? = null
    private var job: Job? = null
    private var isClosed = false
    private var bindGeneration = 0L

    suspend fun bind(service: ContactService?, onEvent: suspend (ContactServiceEvent) -> Unit) {
        if (isClosed) return
        if (service === observed) return
        val generation = ++bindGeneration
        job?.cancel()
        observed = service
        if (service == null) return
        if (isClosed || generation != bindGeneration || observed !== service) return
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            service.events().collect { event -> onEvent(event) }
        }
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        bindGeneration += 1L
        job?.cancel()
        job = null
        observed = null
    }
}

fun ContactService.events(): Flow<ContactServiceEvent> = eventsFlow.asSharedFlow()

suspend fun ContactService.notifyNodeStorageFull() = contactNodeStorage.notifyStorageFull()

suspend fun ContactService.clearNodeStorageFull() = contactNodeStorage.clearStorageFull()

internal suspend fun ContactService.publishNodeStorageFull(isFull: Boolean) =
    contactNodeStorage.publishStorageFull(isFull)

internal suspend fun ContactService.publishNodeDeleted() = contactNodeStorage.publishNodeDeleted()

suspend fun ContactService.clearContactMessages(contactID: Uuid) = contactMessageClearer.clear(contactID)

suspend fun ContactService.updateContactPreferences(
    contactID: Uuid,
    nickname: String? = null,
    isBlocked: Boolean? = null,
    isFavorite: Boolean? = null,
) = contactPreferences.updateContactPreferences(contactID, nickname, isBlocked, isFavorite)

suspend fun ContactService.updateContactOCVSettings(
    contactID: Uuid,
    preset: String,
    customArray: String?,
    isCurrent: () -> Boolean = { true },
) = contactPreferences.updateContactOCVSettings(contactID, preset, customArray, isCurrent)

suspend fun ContactService.updateContactAvatar(contactID: Uuid, imageData: ByteArray?) =
    contactPreferences.updateContactAvatar(contactID, imageData)

suspend fun ContactService.setContactFavorite(contactID: Uuid, isFavorite: Boolean) =
    contactPreferences.setContactFavorite(contactID, isFavorite)

suspend fun ContactService.setWatchlistMembership(contactID: Uuid, radioID: Uuid, isMember: Boolean): ContactDto =
    contactPreferences.setWatchlistMembership(contactID, radioID, isMember)

suspend fun ContactService.setTelemetryPermissions(
    contactID: Uuid,
    shareBase: Boolean,
    shareLocation: Boolean,
    shareEnvironment: Boolean,
): ContactDto = contactPreferences.setTelemetryPermissions(
    contactID = contactID,
    shareBase = shareBase,
    shareLocation = shareLocation,
    shareEnvironment = shareEnvironment,
)

suspend fun ContactService.setRemoteCLIAllowed(contactID: Uuid, granted: Boolean) =
    contactPreferences.setRemoteCLIAllowed(contactID, granted)

suspend fun ContactService.getContact(radioID: Uuid, publicKey: ByteArray): ContactDto? =
    store.fetchContact(radioID, publicKey)

suspend fun ContactService.getContactByID(id: Uuid): ContactDto? = store.fetchContact(id)

suspend fun ContactService.getContacts(radioID: Uuid): List<ContactDto> = store.fetchContacts(radioID)

suspend fun ContactService.getBlockedContacts(radioID: Uuid): List<ContactDto> = store.fetchBlockedContacts(radioID)

suspend fun ContactService.shareContact(publicKey: ByteArray) = contactRadioCommands.shareContact(publicKey)

sealed class ContactStoreError(message: String) : Exception(message) {
    class ContactNotFound : ContactStoreError("Contact not found.")

    class InvalidData : ContactStoreError("Invalid data.")
}

internal const val TELEMETRY_FLAGS: Int = TelemetryContactFlagBits.ALL

fun hasTelemetryPermissions(flags: Int): Boolean = (flags and TELEMETRY_FLAGS) != 0

suspend fun collectContactUiReloads(
    service: ContactService?,
    invalidations: Flow<Unit>? = null,
    reload: suspend () -> Unit,
) {
    coroutineScope {
        if (invalidations != null) {
            launch { invalidations.collect { reload() } }
        }
        launch(start = CoroutineStart.UNDISPATCHED) {
            val events = service?.events() ?: return@launch
            events.collect { event ->
                if (event.reloadsContactUi) reload()
            }
        }
    }
}
