package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ChatConstants
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.model.toLowercaseHex
import one.meshcore.runExceptionFallback
import one.meshcore.suspendRunCatching

private const val ASCII_HEX_DIGITS = "0123456789abcdefABCDEF"

fun sanitizePublicKeyHexInput(raw: String): String = raw.filter { it in ASCII_HEX_DIGITS }.lowercase()

data class AddContactState(
    val name: String = "",
    val publicKeyHex: String = "",
    val type: ContactType = ContactType.CHAT,
    val existingContact: ContactDto? = null,
    val isSubmitting: Boolean = false,
    val pasteFailed: Boolean = false,
    val error: AddContactError? = null,
) {
    val normalizedPublicKeyHex: String
        get() = sanitizePublicKeyHexInput(publicKeyHex)

    val isValidPublicKey: Boolean get() = normalizedPublicKeyHex.length == PUBLIC_KEY_HEX_LENGTH

    val canAdd: Boolean get() = name.isNotEmpty() && isValidPublicKey && !isSubmitting
}

class AddContactController(private val dependencies: Dependencies) {
    data class Dependencies(
        val contactService: () -> ContactService?,
        val contactStore: () -> ContactStore? = { contactService()?.store },
        val radioId: () -> Uuid?,
        val isRadioConnected: () -> Boolean = { false },
        val maxContacts: () -> Int? = { null },
        val now: () -> Long,
        val errorText: (Throwable) -> String,
    )

    private val _state = MutableStateFlow(AddContactState())
    val state: StateFlow<AddContactState> = _state.asStateFlow()

    fun setName(name: String) = _state.update { it.copy(name = name.utf8BytePrefix(MAX_USABLE_NAME_BYTES)) }

    fun setPublicKeyHex(hex: String) = _state.update {
        it.copy(publicKeyHex = sanitizePublicKeyHexInput(hex), existingContact = null)
    }

    fun setType(type: ContactType) = _state.update { it.copy(type = type) }

    fun clearError() = _state.update { it.copy(error = null) }

    fun clearExistingContact() = _state.update { it.copy(existingContact = null) }

    fun pasteUrl(clipboardText: String?) {
        val card = clipboardText?.let { ContactCardUri.parse(it) }
        if (card == null) {
            _state.update { it.copy(pasteFailed = true) }
            return
        }
        _state.update {
            it.copy(
                name = card.name.utf8BytePrefix(MAX_USABLE_NAME_BYTES),
                publicKeyHex = card.publicKey.toLowercaseHex(),
                type = card.contactType,
                existingContact = null,
                pasteFailed = false,
                error = null,
            )
        }
    }

    suspend fun resolveExistingContact() {
        val snapshot = _state.value
        val radioId = dependencies.radioId()
        val store = dependencies.contactStore() ?: dependencies.contactService()?.store
        if (!snapshot.isValidPublicKey || radioId == null || store == null) {
            _state.update { if (it.existingContact == null) it else it.copy(existingContact = null) }
            return
        }
        val key = decodeHex(snapshot.normalizedPublicKeyHex) ?: return
        if (key.size != ChatConstants.PUBLIC_KEY_SIZE_BYTES) return
        val found = suspendRunCatching { store.fetchContact(radioId, key) }.getOrNull()
        _state.update { current ->
            if (current.normalizedPublicKeyHex == snapshot.normalizedPublicKeyHex &&
                dependencies.radioId() == radioId
            ) {
                current.copy(existingContact = found)
            } else {
                current
            }
        }
    }

    suspend fun add(onAdded: (Uuid?) -> Unit) {
        val connected = connectedAdd() ?: return
        val publicKey = decodedPublicKey(connected.current) ?: return
        submitAdd(connected, publicKey, onAdded)
    }

    private fun connectedAdd(): ConnectedAdd? {
        val current = _state.value
        val service = dependencies.contactService()
        val radioId = dependencies.radioId()
        if (service == null || radioId == null || !dependencies.isRadioConnected()) {
            _state.update { it.copy(error = AddContactError.NotConnected) }
            return null
        }
        return ConnectedAdd(current, service, radioId)
    }

    private fun decodedPublicKey(current: AddContactState): ByteArray? {
        val publicKey = decodeHex(current.normalizedPublicKeyHex) ?: return rejectedKey(AddContactError.InvalidFormat)
        if (publicKey.size != ChatConstants.PUBLIC_KEY_SIZE_BYTES) return rejectedKey(AddContactError.InvalidSize)
        return publicKey
    }

    private fun rejectedKey(error: AddContactError): ByteArray? {
        _state.update { it.copy(error = error) }
        return null
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun submitAdd(connected: ConnectedAdd, publicKey: ByteArray, onAdded: (Uuid?) -> Unit) {
        _state.update { it.copy(isSubmitting = true, error = null) }
        val frame = importContactFrame(
            name = connected.current.name,
            publicKey = publicKey,
            type = connected.current.type,
            nowSeconds = dependencies.now(),
        )
        try {
            val store = dependencies.contactStore() ?: connected.service.store
            val existing = store.fetchContact(connected.radioId, publicKey)
                ?: connected.service.getContact(connected.radioId, publicKey)
            if (existing != null) {
                _state.update { it.copy(existingContact = existing, isSubmitting = false) }
                onAdded(existing.id)
                return
            }
            connected.service.addOrUpdateContact(radioID = connected.radioId, frame = frame)
            onAdded(connected.service.getContact(connected.radioId, publicKey)?.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            when (error) {
                is ContactServiceError.ContactTableFull -> _state.update {
                    it.copy(
                        error = AddContactError.NodeListFull(dependencies.maxContacts()),
                        isSubmitting = false,
                    )
                }
                else -> _state.update {
                    it.copy(
                        error = AddContactError.ServiceMessage(
                            dependencies.errorText(error),
                        ),
                        isSubmitting = false,
                    )
                }
            }
        }
    }

    private class ConnectedAdd(val current: AddContactState, val service: ContactService, val radioId: Uuid)
}

data class ScanContactState(
    val scannedContact: ContactCard? = null,
    val existingContact: ContactDto? = null,
    val isResolvingScan: Boolean = false,
    val isImporting: Boolean = false,
    val permissionDenied: Boolean = false,
    val cameraUnavailable: Boolean = false,
    val error: ScanContactError? = null,
    val selectionTick: Int = 0,
    val errorTick: Int = 0,
    val successTick: Int = 0,
)

class ScanContactController(private val scope: CoroutineScope, private val dependencies: Dependencies) {
    data class Dependencies(
        val contactService: () -> ContactService?,
        val radioId: () -> Uuid?,
        val isRadioConnected: () -> Boolean = { false },
        val maxContacts: () -> Int? = { null },
        val now: () -> Long,
        val onScanned: (ContactDto) -> Unit = {},
        val errorText: (Throwable) -> String,
        val unmappedError: () -> String,
        val contactStore: () -> ContactStore? = { contactService()?.store },
    )

    private val _state = MutableStateFlow(ScanContactState())
    val state: StateFlow<ScanContactState> = _state.asStateFlow()
    private var resolveJob: Job? = null
    private var importJob: Job? = null
    private var isClosed = false

    fun onPermissionDenied() = _state.update { it.copy(permissionDenied = true) }

    fun onCameraUnavailable() = _state.update { it.copy(cameraUnavailable = true) }

    fun clearError() = _state.update { it.copy(error = null) }

    fun onDecoded(decoded: String) {
        if (isClosed) return
        val state = _state.value
        if (state.isImporting || state.isResolvingScan || state.scannedContact != null) {
            return
        }

        val card = ContactCardUri.parse(decoded)
        if (card == null) {
            _state.update { it.copy(error = ScanContactError.InvalidFormat, errorTick = it.errorTick + 1) }
            return
        }

        // Claim the scan before lookup so duplicate camera callbacks cannot replace the review.
        _state.update { it.copy(isResolvingScan = true, error = null) }
        resolveJob = scope.launch { resolve(card) }
    }

    private suspend fun resolve(card: ContactCard) {
        try {
            val store = dependencies.contactStore()
            val radioId = dependencies.radioId()
            val existing = runExceptionFallback({ null }) {
                if (store != null && radioId != null) store.fetchContact(radioId, card.publicKey) else null
            }
            if (isClosed) return
            _state.update {
                it.copy(
                    scannedContact = card,
                    existingContact = existing,
                    isResolvingScan = false,
                    selectionTick = it.selectionTick + 1,
                )
            }
        } finally {
            if (!isClosed) _state.update { it.copy(isResolvingScan = false) }
        }
    }

    fun onPrimaryAction() {
        if (isClosed) return
        val state = _state.value
        val card = state.scannedContact
        if (card == null || state.isImporting || state.isResolvingScan) return
        val existing = state.existingContact
        if (existing != null) {
            _state.update { it.copy(isImporting = true) }
            dependencies.onScanned(existing)
        } else {
            _state.update { it.copy(isImporting = true, error = null) }
            importJob = scope.launch { import(card) }
        }
    }

    fun resetToScanner() {
        if (isClosed || _state.value.isImporting) return
        _state.update {
            it.copy(
                scannedContact = null,
                existingContact = null,
                isResolvingScan = false,
                cameraUnavailable = false,
                error = null,
            )
        }
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        resolveJob?.cancel()
        resolveJob = null
        importJob?.cancel()
        importJob = null
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun import(card: ContactCard) {
        val service = dependencies.contactService()
        val radioId = dependencies.radioId()
        if (service == null || radioId == null || !dependencies.isRadioConnected()) {
            failImport(ScanContactError.NotConnected)
            return
        }

        val frame = importContactFrame(
            name = card.name,
            publicKey = card.publicKey,
            type = card.contactType,
            nowSeconds = dependencies.now(),
        )
        try {
            service.addOrUpdateContact(radioID = radioId, frame = frame)
            val added = service.getContact(radioId, card.publicKey)
            if (isClosed) return
            if (added == null) {
                failImport(ScanContactError.ImportFailed(dependencies.unmappedError()))
            } else {
                _state.update { it.copy(isImporting = false, successTick = it.successTick + 1) }
                dependencies.onScanned(added)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ContactServiceError.ContactTableFull) {
            failImport(ScanContactError.NodeListFull(dependencies.maxContacts()))
        } catch (error: Exception) {
            failImport(ScanContactError.ImportFailed(dependencies.errorText(error)))
        } finally {
            if (!isClosed) _state.update { it.copy(isImporting = false) }
        }
    }

    private fun failImport(error: ScanContactError) {
        _state.update { it.copy(error = error, isImporting = false, errorTick = it.errorTick + 1) }
    }
}
