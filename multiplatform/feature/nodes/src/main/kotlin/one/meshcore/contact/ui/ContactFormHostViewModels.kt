package one.meshcore.contact.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.contact.AddContactController
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.ScanContactController
import one.meshcore.model.Uuid

internal data class ScannedContactEvent(val contact: ContactDto, val wasExisting: Boolean)

internal class AddContactHostViewModel : ViewModel() {
    @Volatile
    private var providers = AddContactProviders()

    val controller: AddContactController = AddContactController(
        AddContactController.Dependencies(
            contactService = { providers.contactService() },
            contactStore = { providers.contactStore() ?: providers.contactService()?.store },
            radioId = { providers.radioId() },
            isRadioConnected = { providers.isRadioConnected() },
            maxContacts = { providers.maxContacts() },
            now = { providers.now() },
            errorText = { error -> providers.errorText(error) },
        ),
    )

    @Suppress("LongParameterList")
    fun updateProviders(
        contactService: () -> ContactService?,
        contactStore: () -> ContactStore?,
        radioId: () -> Uuid?,
        isRadioConnected: () -> Boolean,
        maxContacts: () -> Int?,
        now: () -> Long,
        errorText: (Throwable) -> String,
    ) {
        providers = AddContactProviders(
            contactService = contactService,
            contactStore = contactStore,
            radioId = radioId,
            isRadioConnected = isRadioConnected,
            maxContacts = maxContacts,
            now = now,
            errorText = errorText,
        )
    }

    val submitScope get() = viewModelScope

    fun submit(onAdded: () -> Unit) {
        viewModelScope.launch {
            controller.add { onAdded() }
        }
    }

    override fun onCleared() {
        providers = AddContactProviders()
        super.onCleared()
    }
}

private data class AddContactProviders(
    val contactService: () -> ContactService? = { null },
    val contactStore: () -> ContactStore? = { null },
    val radioId: () -> Uuid? = { null },
    val isRadioConnected: () -> Boolean = { false },
    val maxContacts: () -> Int? = { null },
    val now: () -> Long = { 0L },
    val errorText: (Throwable) -> String = { it.toString() },
    val unmappedError: () -> String = { "" },
)

internal class ScanContactHostViewModel : ViewModel() {
    @Volatile
    private var providers = AddContactProviders()

    private val _scannedEvents = MutableSharedFlow<ScannedContactEvent>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val scannedEvents: SharedFlow<ScannedContactEvent> = _scannedEvents.asSharedFlow()

    val controller: ScanContactController = run {
        lateinit var created: ScanContactController
        created = ScanContactController(
            scope = viewModelScope,
            dependencies = ScanContactController.Dependencies(
                contactService = { providers.contactService() },
                radioId = { providers.radioId() },
                isRadioConnected = { providers.isRadioConnected() },
                maxContacts = { providers.maxContacts() },
                now = { providers.now() },
                onScanned = { contact ->
                    _scannedEvents.tryEmit(
                        ScannedContactEvent(
                            contact = contact,
                            wasExisting = created.state.value.existingContact != null,
                        ),
                    )
                },
                errorText = { error -> providers.errorText(error) },
                unmappedError = { providers.unmappedError() },
                contactStore = { providers.contactStore() },
            ),
        )
        created
    }

    @Suppress("LongParameterList")
    fun updateProviders(
        contactService: () -> ContactService?,
        contactStore: () -> ContactStore?,
        radioId: () -> Uuid?,
        isRadioConnected: () -> Boolean,
        maxContacts: () -> Int?,
        now: () -> Long,
        errorText: (Throwable) -> String,
        unmappedError: () -> String,
    ) {
        providers = AddContactProviders(
            contactService = contactService,
            contactStore = contactStore,
            radioId = radioId,
            isRadioConnected = isRadioConnected,
            maxContacts = maxContacts,
            now = now,
            errorText = errorText,
            unmappedError = unmappedError,
        )
    }

    override fun onCleared() {
        controller.close()
        providers = AddContactProviders()
        super.onCleared()
    }
}

@Composable
internal fun rememberAddContactHostViewModel(
    contactService: () -> ContactService?,
    contactStore: () -> ContactStore?,
    radioId: () -> Uuid?,
    isRadioConnected: () -> Boolean,
    maxContacts: () -> Int?,
    now: () -> Long,
    errorText: (Throwable) -> String,
): AddContactHostViewModel {
    val owner = LocalViewModelStoreOwner.current
    val host = if (owner != null) {
        viewModel<AddContactHostViewModel>()
    } else {
        remember { AddContactHostViewModel() }
    }
    SideEffect {
        host.updateProviders(
            contactService = contactService,
            contactStore = contactStore,
            radioId = radioId,
            isRadioConnected = isRadioConnected,
            maxContacts = maxContacts,
            now = now,
            errorText = errorText,
        )
    }
    return host
}

@Composable
internal fun rememberScanContactHostViewModel(
    contactService: () -> ContactService?,
    contactStore: () -> ContactStore?,
    radioId: () -> Uuid?,
    isRadioConnected: () -> Boolean,
    maxContacts: () -> Int?,
    now: () -> Long,
    errorText: (Throwable) -> String,
    unmappedError: () -> String,
): ScanContactHostViewModel {
    val owner = LocalViewModelStoreOwner.current
    val host = if (owner != null) {
        viewModel<ScanContactHostViewModel>()
    } else {
        remember { ScanContactHostViewModel() }
    }
    SideEffect {
        host.updateProviders(
            contactService = contactService,
            contactStore = contactStore,
            radioId = radioId,
            isRadioConnected = isRadioConnected,
            maxContacts = maxContacts,
            now = now,
            errorText = errorText,
            unmappedError = unmappedError,
        )
    }
    return host
}
