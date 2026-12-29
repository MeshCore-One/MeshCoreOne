package one.meshcore.settings.ui

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import one.meshcore.backup.BlockedChannelSenderDto
import one.meshcore.backup.ContactDto
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.BlockedChannelSenderService
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactServiceEvent
import one.meshcore.contact.ContactServiceEventBinding
import one.meshcore.contact.ContactStore
import one.meshcore.di.ListInvalidationBus
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.navigateToContactDetail
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.suspendRunCatchingException
import one.meshcore.textrules.TextRulesStore

@ContributesIntoMap(AppScope::class)
@ViewModelKey
class FilteringSettingsViewModel internal constructor(
    val textRulesStore: TextRulesStore? = null,
    val onBlockedContactTap: (String) -> Unit = {},
) : ViewModel() {
    @Inject
    constructor(
        textRulesStore: TextRulesStore,
        navigationCoordinator: NavigationCoordinator,
    ) : this(
        textRulesStore = textRulesStore,
        onBlockedContactTap = { contactId ->
            navigationCoordinator.navigateToContactDetail(Uuid.normalized(contactId))
        },
    )
}

@Immutable
data class BlockedChannelSendersState(
    val senders: List<BlockedChannelSenderDto> = emptyList(),
    val isLoading: Boolean = false,
    val hasLoadedOnce: Boolean = false,
    val error: Throwable? = null,
)

@ContributesIntoMap(AppScope::class)
@ViewModelKey
class BlockedChannelSendersViewModel internal constructor(
    private val serviceProvider: () -> BlockedChannelSenderService?,
    private val radioIdProvider: () -> Uuid?,
    val connectionState: StateFlow<RadioConnectionState> = MutableStateFlow(RadioConnectionState.Disconnected.Idle),
) : ViewModel() {
    @Inject
    constructor(
        activeSession: ActiveSessionProvider,
        activePartition: ActivePartitionTracker,
    ) : this(
        serviceProvider = { activeSession.services?.blockedChannelSenderService },
        radioIdProvider = { activePartition.currentRadioId() },
        connectionState = activeSession.connectionState,
    )

    private val _state = MutableStateFlow(BlockedChannelSendersState())
    val state: StateFlow<BlockedChannelSendersState> = _state.asStateFlow()

    fun currentService(): BlockedChannelSenderService? = serviceProvider()

    fun currentRadioId(): Uuid? = radioIdProvider()

    suspend fun load() {
        val service = serviceProvider()
        val radioID = radioIdProvider()
        if (service == null || radioID == null) {
            _state.update {
                it.copy(senders = emptyList(), isLoading = false, hasLoadedOnce = true)
            }
            return
        }
        if (!_state.value.hasLoadedOnce) {
            _state.update { it.copy(isLoading = true) }
        }
        val senders = suspendRunCatchingException { service.blockedSenders(radioID) }
            .getOrElse { emptyList() }
        _state.update {
            it.copy(senders = senders, isLoading = false, hasLoadedOnce = true)
        }
    }

    suspend fun unblock(name: String) {
        val service = serviceProvider()
        val radioID = radioIdProvider()
        if (service == null || radioID == null) return
        val unblockError = suspendRunCatchingException { service.unblockSender(radioID, name) }.exceptionOrNull()
        load()
        if (unblockError != null) {
            _state.update { it.copy(error = unblockError) }
        }
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }
}

private const val DEFAULT_HASH_SIZE = 1

@Immutable
data class BlockedContactsState(
    val contacts: List<ContactDto> = emptyList(),
    val isLoading: Boolean = false,
    val hasLoadedOnce: Boolean = false,
    val error: Throwable? = null,
)

@ContributesIntoMap(AppScope::class)
@ViewModelKey
class BlockedContactsViewModel internal constructor(
    private val contactServiceProvider: () -> ContactService?,
    private val radioIdProvider: () -> Uuid?,
    private val hashSizeProvider: () -> Int = { DEFAULT_HASH_SIZE },
    val listInvalidations: Flow<Unit> = emptyFlow(),
    private val contactStoreProvider: () -> ContactStore? = { contactServiceProvider()?.store },
) : ViewModel() {
    @Inject
    constructor(
        activePartition: ActivePartitionTracker,
        contactStore: ContactStore,
        activeSession: ActiveSessionProvider,
        activeDeviceSettings: ActiveDeviceSettings,
        listInvalidationBus: ListInvalidationBus,
    ) : this(
        contactServiceProvider = { activeSession.services?.contactService },
        radioIdProvider = { activePartition.currentRadioId() },
        hashSizeProvider = { activeDeviceSettings.routingHopBytes() ?: DEFAULT_HASH_SIZE },
        listInvalidations = listInvalidationBus.contactInvalidations,
        contactStoreProvider = { contactStore },
    )

    private val serviceEvents = ContactServiceEventBinding(viewModelScope)

    private val _state = MutableStateFlow(BlockedContactsState())
    val state: StateFlow<BlockedContactsState> = _state.asStateFlow()

    fun currentContactService(): ContactService? = contactServiceProvider()

    fun currentContactStore(): ContactStore? = contactStoreProvider()

    fun currentRadioId(): Uuid? = radioIdProvider()

    fun hashSize(): Int = hashSizeProvider()

    suspend fun bindServiceEvents() {
        serviceEvents.bind(contactServiceProvider()) { event ->
            when (event) {
                is ContactServiceEvent.ContactAdvertisementApplied,
                is ContactServiceEvent.NodeDeleted,
                -> load()
                else -> Unit
            }
        }
    }

    suspend fun load() {
        val store = contactStoreProvider()
        val radioID = radioIdProvider()
        if (store == null || radioID == null) {
            _state.update {
                it.copy(contacts = emptyList(), isLoading = false, hasLoadedOnce = true)
            }
            return
        }
        _state.update { it.copy(isLoading = true) }
        suspendRunCatchingException { store.fetchBlockedContacts(radioID) }
            .onSuccess { blocked ->
                _state.update {
                    it.copy(contacts = blocked, isLoading = false, hasLoadedOnce = true, error = null)
                }
            }
            .onFailure { error ->
                _state.update { it.copy(isLoading = false, error = error) }
            }
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }

    fun close() {
        serviceEvents.close()
    }

    override fun onCleared() {
        close()
        super.onCleared()
    }
}
