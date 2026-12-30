package one.meshcore.chat

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.model.Uuid

class SendDMViewModel(private val dependencies: Dependencies) {
    class Dependencies(
        val contactService: () -> ContactService?,
        val contactStore: () -> ContactStore? = { contactService()?.store },
    )

    private val _state = MutableStateFlow(SendDMState())

    val state: StateFlow<SendDMState> = _state.asStateFlow()

    suspend fun load(senderName: String, radioID: Uuid, publicKeyPrefix: ByteArray? = null) {
        val store = dependencies.contactStore()
        if (store == null) {
            _state.update { it.copy(matchingContacts = emptyList(), isLoading = false) }
            return
        }
        _state.update { it.copy(matchingContacts = emptyList(), isLoading = true) }
        val allContacts = try {
            store.fetchContacts(radioID)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            _state.update { it.copy(isLoading = false) }
            return
        }
        val matches = if (publicKeyPrefix != null && publicKeyPrefix.isNotEmpty()) {
            allContacts.filter { contact ->
                !contact.isBlocked &&
                    contact.publicKey.size >= publicKeyPrefix.size &&
                    publicKeyPrefix.indices.all { index -> contact.publicKey[index] == publicKeyPrefix[index] }
            }
        } else {
            SenderContactMatcher.filter(
                contacts = allContacts,
                senderName = senderName,
                excludeBlocked = true,
            )
        }
        _state.update { it.copy(matchingContacts = matches, isLoading = false) }
    }
}

@Immutable
data class SendDMState(val matchingContacts: List<ContactDto> = emptyList(), val isLoading: Boolean = true)
