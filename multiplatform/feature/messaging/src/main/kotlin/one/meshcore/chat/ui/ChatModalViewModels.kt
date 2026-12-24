package one.meshcore.chat.ui

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactoryKey
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ChatShareLogic
import one.meshcore.chat.SenderContactMatcher
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.contact.BlockedChannelSenderService
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactServiceError
import one.meshcore.contact.ContactStore
import one.meshcore.contact.updateContactPreferences
import one.meshcore.model.Uuid
import one.meshcore.runExceptionFallback
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.PersistentLogger

@Immutable
data class BlockSenderState(
    val matchingContacts: List<ContactDto> = emptyList(),
    val selectedContactIDs: Set<Uuid> = emptySet(),
    val isLoading: Boolean = true,
    val isBlocking: Boolean = false,
    val blockCompleted: Boolean = false,
)

@ContributesIntoMap(AppScope::class)
@ViewModelKey
class BlockSenderViewModel internal constructor(
    private val contactServiceProvider: () -> ContactService? = { null },
    private val blockedSenderServiceProvider: () -> BlockedChannelSenderService? = { null },
    private val contactStoreProvider: () -> ContactStore? = { contactServiceProvider()?.store },
) : ViewModel() {
    @Inject
    constructor(
        contactStore: ContactStore,
        activeSession: ActiveSessionProvider,
    ) : this(
        contactServiceProvider = { activeSession.services?.contactService },
        blockedSenderServiceProvider = { activeSession.services?.blockedChannelSenderService },
        contactStoreProvider = { contactStore },
    )

    private val _state = MutableStateFlow(BlockSenderState())
    val state: StateFlow<BlockSenderState> = _state.asStateFlow()

    fun currentServiceOwner(): ContactService? = contactServiceProvider()

    suspend fun load(senderName: String, radioID: Uuid) {
        val store = contactStoreProvider()
        if (store == null) {
            _state.update {
                it.copy(matchingContacts = emptyList(), selectedContactIDs = emptySet(), isLoading = false)
            }
            return
        }
        _state.update {
            it.copy(matchingContacts = emptyList(), selectedContactIDs = emptySet(), isLoading = true)
        }
        val contacts = runExceptionFallback({ null }) { store.fetchContacts(radioID) } ?: run {
            _state.update { it.copy(isLoading = false) }
            return
        }
        val matches = SenderContactMatcher.filter(contacts = contacts, senderName = senderName, excludeBlocked = true)
        _state.update { it.copy(matchingContacts = matches, isLoading = false) }
    }

    fun toggleContact(contactID: Uuid) {
        _state.update { current ->
            val selected = current.selectedContactIDs.toMutableSet()
            if (!selected.add(contactID)) selected.remove(contactID)
            current.copy(selectedContactIDs = selected)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun blockAnyway(senderName: String, radioID: Uuid) {
        _state.update { it.copy(isBlocking = true) }
        val senderService = blockedSenderServiceProvider()
        val contactService = contactServiceProvider()
        val selected = _state.value.selectedContactIDs
        try {
            if (senderService == null) return
            try {
                senderService.blockSender(radioID = radioID, senderName = senderName)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
            if (contactService != null) {
                for (contactID in selected) {
                    blockContact(contactService, contactID)
                }
            }
        } finally {
            _state.update { it.copy(isBlocking = false, blockCompleted = true) }
        }
    }

    private suspend fun blockContact(service: ContactService, contactID: Uuid) {
        try {
            service.updateContactPreferences(contactID = contactID, isBlocked = true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ContactServiceError) {
        }
    }
}

private const val KEY_SEARCH_TEXT = "shareContactPickerSearchText"

@Immutable
data class ShareContactPickerState(
    val contacts: List<ContactDto> = emptyList(),
    val isLoading: Boolean = true,
    val loadFailed: Boolean = false,
)

class ShareContactPickerViewModel internal constructor(
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val contactServiceProvider: () -> ContactService? = { null },
    private val radioIdProvider: () -> Uuid? = { null },
    private val onLoadErrorOverride: ((Throwable) -> Unit)? = null,
    private val loadContactsOverride: (suspend () -> List<ContactDto>)? = null,
    private val contactStoreProvider: () -> ContactStore? = { contactServiceProvider()?.store },
) : ViewModel() {
    @AssistedInject
    constructor(
        @Assisted savedStateHandle: SavedStateHandle,
        activePartition: ActivePartitionTracker,
        contactStore: ContactStore,
        activeSession: ActiveSessionProvider,
    ) : this(
        savedStateHandle = savedStateHandle,
        contactServiceProvider = { activeSession.services?.contactService },
        radioIdProvider = { activePartition.currentRadioId() },
        contactStoreProvider = { contactStore },
    )

    private val logger by lazy { PersistentLogger(viewModelScope, category = "ShareContactPicker") }

    private val _state = MutableStateFlow(ShareContactPickerState())
    val state: StateFlow<ShareContactPickerState> = _state.asStateFlow()

    private val _searchText = MutableStateFlow(savedStateHandle.get<String>(KEY_SEARCH_TEXT).orEmpty())
    val searchText: StateFlow<String> = _searchText.asStateFlow()

    fun currentServiceOwner(): ContactService? = contactServiceProvider()

    fun currentRadioId(): Uuid? = radioIdProvider()

    fun setSearchText(value: String) {
        savedStateHandle[KEY_SEARCH_TEXT] = value
        _searchText.value = value
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun load() {
        _state.update { it.copy(contacts = emptyList(), isLoading = true, loadFailed = false) }
        try {
            val raw = loadContactsOverride?.invoke() ?: run {
                val radio = radioIdProvider()
                val store = contactStoreProvider()
                if (radio == null || store == null) emptyList() else store.fetchContacts(radio)
            }
            val contacts = ChatShareLogic.shareableContacts(raw)
            _state.update { it.copy(contacts = contacts, isLoading = false, loadFailed = false) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val onError = onLoadErrorOverride
            if (onError != null) {
                onError(error)
            } else {
                logger.warning("Contact picker load failed: ${error.message ?: error}")
            }
            _state.update { it.copy(contacts = emptyList(), isLoading = false, loadFailed = true) }
        }
    }

    fun dismissError() {
        _state.update { it.copy(loadFailed = false) }
    }

    @AssistedFactory
    @ViewModelAssistedFactoryKey(ShareContactPickerViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): ShareContactPickerViewModel =
            create(extras.createSavedStateHandle())

        fun create(@Assisted savedStateHandle: SavedStateHandle): ShareContactPickerViewModel
    }
}
