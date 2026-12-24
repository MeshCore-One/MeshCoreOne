package one.meshcore.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import one.meshcore.connection.WifiSettingsSupport
import one.meshcore.model.Uuid

suspend fun RadioWifiViewModel.refresh() = noteSessionReadiness()

suspend fun RadioWifiViewModel.noteSessionReadiness() {
    adoptCurrentRadio()
    val settings = settingsService
    if (!isReady || settings == null) {
        mutableState.update { it.copy(statusConnected = false, ipAddress = null) }
        stateStore.readPending = false
        return
    }
    stateStore.readPending = true
    startOwedRead()
}

internal suspend fun RadioWifiViewModel.startOwedRead() {
    if (!stateStore.readPending || !isReady) return
    if (state.value.editorOpen || state.value.isBusy) return
    if (!currentCoroutineContext().isActive) {
        scope.launch { startOwedRead() }
    } else {
        val settings = settingsService
        val targetRadio = radioId?.takeIf { it == stateStore.adoptedRadioId && matches(it) }
        stateStore.readPending = false
        if (settings != null && targetRadio != null) {
            if (settings.supportsRadioCli) {
                performSnapshot(settings, targetRadio)
            } else {
                stateStore.statusConfirmed = false
                stateStore.networkConfirmed = false
                stateStore.credentialsConfirmed = false
                mutableState.update { it.copy(support = WifiSettingsSupport.UNKNOWN) }
            }
        }
    }
}

private fun RadioWifiViewModel.adoptCurrentRadio() {
    val currentRadio = radioId ?: return
    if (!stateStore.adopt(currentRadio)) return
    mutableState.update { RadioWifiState(isLoading = it.isLoading, isWriting = it.isWriting) }
}

private suspend fun RadioWifiViewModel.performSnapshot(settings: SettingsService, targetRadioId: Uuid) {
    mutableState.update { it.copy(isLoading = true) }
    try {
        val status = settings.radioWifi.readStatus()
        if (shouldApplySnapshot(targetRadioId)) {
            applyStatus(settings, status)
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: SettingsServiceError) {
        if (shouldApplySnapshot(targetRadioId)) readFailed(targetRadioId, error)
    } finally {
        mutableState.update { it.copy(isLoading = false) }
        startOwedRead()
    }
}

private fun RadioWifiViewModel.applyStatus(settings: SettingsService, status: RadioWifiStatus) {
    when (status) {
        RadioWifiStatus.Unavailable -> {
            stateStore.statusConfirmed = false
            stateStore.networkConfirmed = false
            stateStore.credentialsConfirmed = false
            stateStore.loadedSsid = ""
            stateStore.clearSecrets()
            mutableState.update { RadioWifiState(support = WifiSettingsSupport.UNAVAILABLE, isLoading = it.isLoading) }
        }
        is RadioWifiStatus.Supported -> {
            stateStore.statusConfirmed = true
            stateStore.loadedSsid = status.networkName.orEmpty()
            stateStore.networkConfirmed = true
            stateStore.credentialsConfirmed = true
            mutableState.update {
                it.copy(
                    support = WifiSettingsSupport.SUPPORTED,
                    wifiEnabled = status.enabled,
                    networkName = status.networkName,
                    statusConnected = status.associated,
                    ipAddress = status.ipAddress,
                    rebootPending = settings.radioWifiRebootPending,
                    errorMessage = null,
                )
            }
        }
    }
}

private suspend fun RadioWifiViewModel.shouldApplySnapshot(targetRadioId: Uuid): Boolean =
    currentCoroutineContext().isActive && matches(targetRadioId)

private suspend fun RadioWifiViewModel.readFailed(targetRadioId: Uuid, error: Throwable) {
    if (!matches(targetRadioId)) return
    mutableState.update { it.copy(statusConnected = false, ipAddress = null) }
    val message = dependencies.errorText(error)
    if (matches(targetRadioId)) mutableState.update { it.copy(errorMessage = message) }
}

suspend fun RadioWifiViewModel.setWifiEnabled(enabled: Boolean) {
    if (!canRunCommands) return
    val targetRadio = captureRadioId() ?: return
    if (!enabled && transportIsWifi) {
        mutableState.update { it.copy(confirmation = RadioWifiConfirmation.Disable(targetRadio)) }
    } else {
        writeEnabled(targetRadio, enabled)
    }
}

suspend fun RadioWifiViewModel.confirm(action: RadioWifiConfirmation) {
    if (state.value.confirmation !== action) return
    mutableState.update { it.copy(confirmation = null) }
    if (!matches(action.radioId) || state.value.isBusy) return
    when (action) {
        is RadioWifiConfirmation.Save -> performSave(action.radioId, action.submission)
        is RadioWifiConfirmation.Disable -> writeEnabled(action.radioId, false)
        is RadioWifiConfirmation.Clear -> clearNetwork(action.radioId)
        is RadioWifiConfirmation.Reboot -> runWrite(action.radioId) { it.radioWifi.reboot() }
    }
}

private suspend fun RadioWifiViewModel.writeEnabled(targetRadioId: Uuid, enabled: Boolean) {
    runWrite(targetRadioId) { settings ->
        settings.radioWifi.setEnabled(enabled)
        if (matches(targetRadioId)) mutableState.update { it.copy(wifiEnabled = enabled) }
    }
}

private suspend fun RadioWifiViewModel.clearNetwork(targetRadioId: Uuid) {
    runWrite(targetRadioId) { settings ->
        settings.radioWifi.clear()
        if (matches(targetRadioId)) {
            stateStore.clearSecrets()
            stateStore.loadedSsid = ""
            stateStore.networkConfirmed = true
            stateStore.credentialsConfirmed = true
            mutableState.update {
                it.copy(
                    networkName = null,
                    ssidField = "",
                    passwordField = "",
                )
            }
        }
    }
}

internal suspend fun RadioWifiViewModel.runWrite(targetRadioId: Uuid, operation: suspend (SettingsService) -> Unit) {
    val settings = settingsService ?: return
    if (!canRunCommands || !matches(targetRadioId)) return
    mutableState.update { it.copy(isWriting = true) }
    try {
        currentCoroutineContext().ensureActive()
        operation(settings)
    } catch (error: CancellationException) {
        throw error
    } catch (error: SettingsServiceError) {
        if (matches(targetRadioId)) {
            val message = dependencies.errorText(error)
            if (matches(targetRadioId)) mutableState.update { it.copy(errorMessage = message) }
        }
    } finally {
        if (matches(targetRadioId)) mutableState.update { it.copy(rebootPending = settings.radioWifiRebootPending) }
        mutableState.update { it.copy(isWriting = false) }
        startOwedRead()
    }
}

suspend fun RadioWifiViewModel.loadEditor() {
    if (!canEditNetwork) return
    val settings = settingsService ?: return
    val targetRadio = captureRadioId() ?: return
    mutableState.update {
        it.copy(
            ssidField = stateStore.loadedSsid,
            passwordField = stateStore.loadedPassword,
            isLoading = true,
        )
    }
    try {
        val creds = settings.radioWifi.readCredentials()
        try {
            if (matches(targetRadio) && currentCoroutineContext().isActive && state.value.editorOpen) {
                stateStore.loadedSsid = creds.ssid
                stateStore.loadedPassword = creds.passwordString()
                stateStore.editorCredentialsLoaded = true
                mutableState.update {
                    it.copy(
                        ssidField = stateStore.loadedSsid,
                        passwordField = stateStore.loadedPassword,
                        networkName = stateStore.loadedSsid.ifEmpty { null },
                        rebootPending = settings.radioWifiRebootPending,
                    )
                }
            }
        } finally {
            creds.zeroize()
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: SettingsServiceError) {
        if (matches(targetRadio)) {
            val message = dependencies.errorText(error)
            if (matches(targetRadio)) mutableState.update { it.copy(errorMessage = message) }
        }
    } finally {
        mutableState.update { it.copy(isLoading = false) }
        startOwedRead()
    }
}

suspend fun RadioWifiViewModel.requestSave() {
    if (!canSave) return
    val targetRadio = captureRadioId() ?: return
    val submission = RadioWifiSubmission(
        state.value.ssidField,
        state.value.passwordField,
        state.value.passwordField != stateStore.loadedPassword,
    )
    if (transportIsWifi) {
        mutableState.update { it.copy(confirmation = RadioWifiConfirmation.Save(targetRadio, submission)) }
    } else {
        performSave(targetRadio, submission)
    }
}

internal suspend fun RadioWifiViewModel.performSave(targetRadioId: Uuid, submission: RadioWifiSubmission) {
    runWrite(targetRadioId) { settings ->
        val ssidToWrite = submission.ssid.takeIf { it != stateStore.loadedSsid }
        val passwordToWrite = submission.password.takeIf { submission.passwordChanged }
        settings.radioWifi.saveCredentials(ssidToWrite, passwordToWrite)
        if (matches(targetRadioId)) {
            stateStore.loadedSsid = submission.ssid
            stateStore.loadedPassword = submission.password
            stateStore.networkConfirmed = true
            stateStore.credentialsConfirmed = true
            stateStore.clearSecrets()
            mutableState.update {
                it.copy(
                    networkName = stateStore.loadedSsid.ifEmpty { null },
                    editorOpen = false,
                    ssidField = "",
                    passwordField = "",
                )
            }
        }
    }
}

val RadioWifiViewModel.linkFacts: RadioWifiLinkFacts
    get() = stateStore.linkFacts(radioId, isReady)
