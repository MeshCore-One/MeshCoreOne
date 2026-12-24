package one.meshcore.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.TransportType
import one.meshcore.model.Uuid
import one.meshcore.settings.ui.resolveSettingsErrorText

@Suppress("TooManyFunctions")
@ContributesIntoMap(AppScope::class)
@ViewModelKey
class RadioWifiViewModel(
    internal val dependencies: Dependencies,
    internal val stateStore: RadioWifiStateStore = RadioWifiStateStore(),
    observeConnectionState: StateFlow<RadioConnectionState>? = null,
) : ViewModel() {
    @Inject
    constructor(
        appContext: Context,
        activeSession: ActiveSessionProvider,
        stateStore: RadioWifiStateStore,
    ) : this(
        dependencies = Dependencies(
            settingsService = { activeSession.services?.settingsService },
            radioId = { activeSession.radioId },
            connectionState = { activeSession.connectionState.value },
            transport = { activeSession.currentTransportType },
            errorText = { error -> resolveSettingsErrorText(appContext, error) },
        ),
        stateStore = stateStore,
        observeConnectionState = activeSession.connectionState,
    )

    data class Dependencies(
        val settingsService: () -> SettingsService?,
        val radioId: () -> Uuid?,
        val connectionState: () -> RadioConnectionState,
        val transport: () -> TransportType?,
        val errorText: suspend (Throwable) -> String,
    )

    val scope: CoroutineScope get() = viewModelScope
    val mutableState: MutableStateFlow<RadioWifiState> get() = stateStore.mutableState
    val state: StateFlow<RadioWifiState> get() = stateStore.state
    internal val settingsService: SettingsService? get() = dependencies.settingsService()
    internal val radioId: Uuid? get() = dependencies.radioId()
    internal val isReady: Boolean get() = dependencies.connectionState().isReady
    val transportIsWifi: Boolean get() = dependencies.transport() == TransportType.WIFI

    init {
        if (observeConnectionState != null) {
            scope.launch {
                observeConnectionState.collect { noteSessionReadiness() }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        stateStore.clearSecrets()
        mutableState.update {
            it.copy(
                editorOpen = false,
                ssidField = "",
                passwordField = "",
                isLoading = false,
                isWriting = false,
            )
        }
    }

    val supportsRadioCli: Boolean get() = settingsService?.supportsRadioCli == true
    val canRefresh: Boolean get() = isReady && !state.value.isBusy
    val canRunCommands: Boolean
        get() = !state.value.isBusy && captureRadioId()?.let(stateStore::isConfirmedFor) == true
    val canEditNetwork: Boolean get() = canRunCommands && stateStore.credentialsConfirmed
    val canClear: Boolean get() = canRunCommands && stateStore.networkConfirmed && state.value.networkName != null
    val editorValidation: RadioWifiEditorValidation
        get() = when {
            state.value.ssidField.encodeToByteArray().size < MIN_SSID_BYTES -> RadioWifiEditorValidation.EMPTY_NAME
            state.value.ssidField.encodeToByteArray().size > MAX_SSID_BYTES -> RadioWifiEditorValidation.NAME_LENGTH
            state.value.passwordField.encodeToByteArray().size > MAX_PASSWORD_BYTES ->
                RadioWifiEditorValidation.PASSWORD_LENGTH
            hasUnsupportedWifiChar(state.value.ssidField) || hasUnsupportedWifiChar(state.value.passwordField) ->
                RadioWifiEditorValidation.UNSUPPORTED_CHARACTER
            else -> RadioWifiEditorValidation.VALID
        }
    val canSave: Boolean
        get() = canEditNetwork &&
            stateStore.editorCredentialsLoaded &&
            editorValidation == RadioWifiEditorValidation.VALID &&
            (state.value.ssidField != stateStore.loadedSsid || state.value.passwordField != stateStore.loadedPassword)

    fun editSsid(value: String) {
        mutableState.update { it.copy(ssidField = value) }
    }

    fun editPassword(value: String) {
        mutableState.update { it.copy(passwordField = value) }
    }

    fun dismissError() {
        mutableState.update { it.copy(errorMessage = null) }
    }

    fun setEditorOpen(open: Boolean) {
        val wasOpen = state.value.editorOpen
        if (open && !wasOpen) {
            stateStore.editorCredentialsLoaded = false
            mutableState.update { it.copy(editorOpen = true) }
        } else if (!open && wasOpen) {
            stateStore.clearSecrets()
            mutableState.update { it.copy(editorOpen = false, ssidField = "", passwordField = "") }
            scope.launch { startOwedRead() }
        } else {
            mutableState.update { it.copy(editorOpen = open) }
        }
    }

    fun requestClear() {
        if (!canClear) return
        val targetRadio = captureRadioId() ?: return
        mutableState.update { it.copy(confirmation = RadioWifiConfirmation.Clear(targetRadio)) }
    }

    fun requestReboot() {
        if (!canRunCommands || !state.value.rebootPending) return
        val targetRadio = captureRadioId() ?: return
        mutableState.update { it.copy(confirmation = RadioWifiConfirmation.Reboot(targetRadio)) }
    }

    fun dismissConfirmation(action: RadioWifiConfirmation) {
        if (state.value.confirmation === action) mutableState.update { it.copy(confirmation = null) }
    }

    internal fun captureRadioId(): Uuid? = radioId?.takeIf(::matches)

    internal fun matches(targetRadioId: Uuid): Boolean = isReady && settingsService != null && radioId == targetRadioId

    private companion object {
        const val MIN_SSID_BYTES = 1
        const val MAX_SSID_BYTES = 32
        const val MAX_PASSWORD_BYTES = 63
        fun hasUnsupportedWifiChar(value: String): Boolean = value.any { it == '\u0000' || it == '\r' || it == '\n' }
    }
}
