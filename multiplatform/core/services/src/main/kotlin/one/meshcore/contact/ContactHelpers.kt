package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import one.meshcore.backup.ContactDto
import one.meshcore.model.ContactNodeType
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rust.ffi.toFfiBytes
import uniffi.mc1_app.ContactMutationAction

fun receivedTraceDataLine(tag: Long, hopCount: Int): String = "Received trace data: tag=$tag, hops=$hopCount"

// Device autoAddConfig bitmask values are pinned to the wire format.
object AutoAddConfigBits {
    const val OVERWRITE_OLDEST: Int = 0x01
    const val CONTACTS: Int = 0x02
    const val REPEATERS: Int = 0x04
    const val ROOM_SERVERS: Int = 0x08
    const val SENSORS: Int = 0x10

    const val TYPE_BITS_MASK: Int = CONTACTS or REPEATERS or ROOM_SERVERS or SENSORS
}

enum class AutoAddMode {
    MANUAL,

    SELECTED_TYPES,

    ALL,
    ;

    companion object {
        fun mode(manualAddContacts: Boolean, autoAddConfig: Int): AutoAddMode = when {
            !manualAddContacts -> ALL
            autoAddConfig and AutoAddConfigBits.TYPE_BITS_MASK == 0 -> MANUAL
            else -> SELECTED_TYPES
        }
    }
}

fun interface ChannelMessageDeleting {
    suspend fun deleteChannelMessages(senderName: String, radioID: Uuid)
}

interface ContactBookkeeping {
    suspend fun deleteMessagesForContact(contactID: Uuid)

    suspend fun clearUnreadCount(contactID: Uuid)

    suspend fun clearUnreadMentionCount(contactID: Uuid)

    suspend fun clearDirectConversation(radioID: Uuid, contactID: Uuid) {
        deleteMessagesForContact(contactID)
        clearUnreadCount(contactID)
        clearUnreadMentionCount(contactID)
    }

    suspend fun touchContactHeard(radioID: Uuid, publicKey: ByteArray, atEpochSeconds: Long): Boolean
}

fun interface ContactDiscoveryNotifier {
    suspend fun notifyNewContact(contactID: Uuid, contactName: String?, contactType: ContactType)

    suspend fun notifyNewContact(contactID: Uuid, contactName: String?, nodeType: ContactNodeType) {
        val known = nodeType.toKnownContactType() ?: return
        notifyNewContact(contactID, contactName, known)
    }
}

data class ContactLocalFieldsPatch(
    val nickname: FieldPatch<String> = FieldPatch.Unchanged,
    val isBlocked: Boolean? = null,
    val isFavorite: Boolean? = null,
    val clearRemoteCli: Boolean = false,
    val isPinned: Boolean? = null,
    val isMuted: Boolean? = null,
    val ocv: FieldPatch<ContactOcvPatchValue> = FieldPatch.Unchanged,
)

interface ContactFieldUpdates {
    suspend fun updateContactLocalFields(id: Uuid, patch: ContactLocalFieldsPatch): Boolean
}

internal class ContactPreferences(
    private val backend: ContactRadioBackend,
    private val store: ContactStore,
    private val syncCoordinator: ContactSyncCoordinator?,
    private val cleanupCoordinator: ContactCleanupHandling?,
    private val operationMutex: ContactOperationGate,
) {
    suspend fun updateContactPreferences(
        contactID: Uuid,
        nickname: String? = null,
        isBlocked: Boolean? = null,
        isFavorite: Boolean? = null,
    ) = operationMutex.withLock {
        currentCoroutineContext().ensureActive()
        val currentRow = store.fetchContact(contactID) ?: throw ContactServiceError.ContactNotFound()
        rejectWatchlistUnfavorite(currentRow, isFavorite)
        val isBeingBlocked = isBlocked == true && !currentRow.isBlocked
        val isBeingUnblocked = isBlocked == false && currentRow.isBlocked
        if (isBeingBlocked || isBeingUnblocked) {
            executeRustContactMutation(contactID, ContactMutationAction.SetBlocked(isBlocked = isBlocked))
        }
        if (nickname != null || isFavorite != null) {
            val updated = store.updateContactLocalFields(
                contactID,
                ContactLocalFieldsPatch(
                    nickname = nickname?.let { FieldPatch.ofNullable(it) } ?: FieldPatch.Unchanged,
                    isFavorite = isFavorite,
                ),
            )
            if (!updated) throw ContactServiceError.ContactNotFound()
        }

        when {
            isBeingBlocked -> cleanupCoordinator?.handleCleanup(
                contactID,
                ContactCleanupReason.BLOCKED,
                currentRow.publicKey,
            )
            isBeingUnblocked -> cleanupCoordinator?.handleCleanup(
                contactID,
                ContactCleanupReason.UNBLOCKED,
                currentRow.publicKey,
            )
        }

        syncCoordinator?.notifyContactsChanged()
    }

    suspend fun updateContactOCVSettings(
        contactID: Uuid,
        preset: String,
        customArray: String?,
        isCurrent: () -> Boolean = { true },
    ) {
        val context = currentCoroutineContext()
        fun checkOwner() {
            context.ensureActive()
            if (!isCurrent()) throw CancellationException("Battery curve owner was replaced")
        }
        checkOwner()
        val existing = store.fetchContact(contactID)
        checkOwner()
        if (existing == null) throw ContactServiceError.ContactNotFound()
        val updated = store.updateContactLocalFields(
            contactID,
            ContactLocalFieldsPatch(
                ocv = FieldPatch.Set(ContactOcvPatchValue(preset = preset, customArray = customArray)),
            ),
        )
        if (!updated) {
            checkOwner()
            throw ContactServiceError.ContactNotFound()
        }
    }

    suspend fun updateContactAvatar(contactID: Uuid, imageData: ByteArray?) {
        store.updateContactAvatar(contactID, imageData)
            ?: throw ContactServiceError.ContactNotFound()
        syncCoordinator?.notifyContactsChanged()
    }

    suspend fun setContactFavorite(contactID: Uuid, isFavorite: Boolean) {
        executeRustContactMutation(contactID, ContactMutationAction.SetFavorite(isFavorite = isFavorite))
        publishContactsChanged()
    }

    private suspend fun executeRustContactMutation(contactID: Uuid, action: ContactMutationAction): ContactDto? =
        backend.execContactOp(errorMapper = ::mapContactRemoteError) {
            mutateContactReturning(contactID.toFfiBytes(), action)
        }

    suspend fun setWatchlistMembership(contactID: Uuid, radioID: Uuid, isMember: Boolean): ContactDto {
        val existing = store.fetchContact(contactID) ?: throw ContactServiceError.ContactNotFound()
        if (existing.radioID != radioID) throw ContactServiceError.ContactNotFound()
        val activeRadioId = backend.activeRadioId()
        if (activeRadioId != null && activeRadioId != radioID) throw ContactServiceError.NotConnected()
        val updated = executeRustContactMutation(
            contactID,
            ContactMutationAction.SetWatchlistWrite(isMember = isMember),
        )
        publishContactsChanged()
        return updated ?: requireStoredContact(contactID)
    }

    private suspend fun publishContactsChanged() {
        syncCoordinator?.notifyContactsChanged()
    }

    suspend fun setTelemetryPermissions(
        contactID: Uuid,
        shareBase: Boolean,
        shareLocation: Boolean,
        shareEnvironment: Boolean,
    ): ContactDto {
        val updated = executeRustContactMutation(
            contactID,
            ContactMutationAction.SetTelemetryPermissions(
                shareLocation = shareLocation,
                shareEnvironment = shareEnvironment,
                shareBase = shareBase,
            ),
        )
        publishContactsChanged()
        return updated ?: requireStoredContact(contactID)
    }

    private suspend fun requireStoredContact(contactID: Uuid): ContactDto =
        store.fetchContact(contactID) ?: throw ContactServiceError.ContactNotFound()

    suspend fun setRemoteCLIAllowed(contactID: Uuid, granted: Boolean) {
        executeRustContactMutation(contactID, ContactMutationAction.SetRemoteCliAllowed(allowed = granted))
    }
}

private fun rejectWatchlistUnfavorite(contact: ContactDto, isFavorite: Boolean?) {
    val turningOff = isFavorite == false
    val markedMember = contact.isMyNode && contact.supportsWatchlist()
    if (turningOff && markedMember) throw ContactServiceError.RemoveFromWatchlistBeforeUnfavorite()
}
