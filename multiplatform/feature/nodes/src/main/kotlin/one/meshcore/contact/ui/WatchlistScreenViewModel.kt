package one.meshcore.contact.ui

import androidx.lifecycle.ViewModel
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.WatchlistRefreshCoordinator
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.ListInvalidationBus
import one.meshcore.model.Uuid
import one.meshcore.settings.ActivePartitionTracker

@ContributesIntoMap(AppScope::class)
@ViewModelKey
@Inject
class WatchlistScreenViewModel(
    private val activePartition: ActivePartitionTracker,
    private val contactStore: ContactStore,
    private val activeSession: ActiveSessionProvider,
    appSessionCoordinator: AppSessionCoordinator,
    listInvalidationBus: ListInvalidationBus,
    runtimeChannels: AppRuntimeChannels,
) : ViewModel() {
    val connectionState: StateFlow<RadioConnectionState> = activeSession.connectionState

    val selfPublicKeyFlow: StateFlow<ByteArray?> = runtimeChannels.selfPublicKeyBytes
    val coordinator: WatchlistRefreshCoordinator = appSessionCoordinator.watchlistRefresh
    val listInvalidations: Flow<Unit> = listInvalidationBus.contactInvalidations

    fun currentRadioId(): Uuid? = activePartition.currentRadioId()

    fun currentContactService(): ContactService? = activeSession.services?.contactService

    fun contactStore(): ContactStore = contactStore
}
