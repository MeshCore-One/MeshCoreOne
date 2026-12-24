package one.meshcore.settings

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import one.meshcore.connection.WifiSettingsSupport
import one.meshcore.model.Uuid
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.Volatile

@SingleIn(AppScope::class)
@Inject
class RadioWifiStateStore {
    val mutableState: MutableStateFlow<RadioWifiState> = MutableStateFlow(RadioWifiState())
    val state: StateFlow<RadioWifiState> = mutableState.asStateFlow()

    private val rebootPendingRadios: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()

    @Volatile
    var adoptedRadioId: Uuid? = null

    @Volatile
    var statusConfirmed: Boolean = false
    var readPending: Boolean = false
    var networkConfirmed: Boolean = false
    var credentialsConfirmed: Boolean = false
    var editorCredentialsLoaded: Boolean = false
    var loadedSsid: String = ""
    var loadedPassword: String = ""

    fun onEngineRadioWifiChanged(radioId: Uuid, rebootPending: Boolean) {
        val changed = if (rebootPending) rebootPendingRadios.add(radioId) else rebootPendingRadios.remove(radioId)
        if (!changed) return
        if (adoptedRadioId == radioId) {
            mutableState.update { it.copy(rebootPending = rebootPending) }
        }
    }

    fun isEngineRebootPending(radioId: Uuid?): Boolean = radioId != null && radioId in rebootPendingRadios

    fun clearSecrets() {
        editorCredentialsLoaded = false
        loadedPassword = ""
    }

    fun clearSession() {
        adoptedRadioId = null
        readPending = false
        statusConfirmed = false
        networkConfirmed = false
        credentialsConfirmed = false
        loadedSsid = ""
        clearSecrets()
        mutableState.value = RadioWifiState()
    }

    fun adopt(radioId: Uuid): Boolean {
        if (adoptedRadioId == radioId) return false
        adoptedRadioId = radioId
        readPending = false
        statusConfirmed = false
        networkConfirmed = false
        credentialsConfirmed = false
        loadedSsid = ""
        clearSecrets()
        return true
    }

    fun isConfirmedFor(radioId: Uuid): Boolean = statusConfirmed && adoptedRadioId == radioId

    fun linkFacts(radioId: Uuid?, isReady: Boolean): RadioWifiLinkFacts {
        val currentRadio = radioId.takeIf { isReady }
        val adopted = currentRadio != null && adoptedRadioId == currentRadio
        val confirmed = adopted && statusConfirmed
        val snapshot = state.value
        return RadioWifiLinkFacts(
            support = if (adopted) snapshot.support else WifiSettingsSupport.UNKNOWN,
            associated = confirmed && snapshot.statusConnected,
            ipAddress = snapshot.ipAddress.takeIf { confirmed && snapshot.statusConnected },
            radioId = currentRadio.takeIf { adopted },
        )
    }
}

class RadioWifiLinkFacts(
    val support: WifiSettingsSupport,
    val associated: Boolean,
    val ipAddress: String?,
    private val radioId: Uuid?,
) {
    fun isCurrent(currentRadioId: Uuid?): Boolean = radioId != null && radioId == currentRadioId
}

data class RadioWifiState(
    val support: WifiSettingsSupport = WifiSettingsSupport.UNKNOWN,
    val isLoading: Boolean = false,
    val isWriting: Boolean = false,
    val errorMessage: String? = null,
    val statusConnected: Boolean = false,
    val ipAddress: String? = null,
    val networkName: String? = null,
    val wifiEnabled: Boolean = false,
    val rebootPending: Boolean = false,
    val editorOpen: Boolean = false,
    val ssidField: String = "",
    val passwordField: String = "",
    val confirmation: RadioWifiConfirmation? = null,
) {
    val isBusy: Boolean get() = isLoading || isWriting

    override fun toString(): String = "RadioWifiState(" +
        "support=$support, isLoading=$isLoading, isWriting=$isWriting, errorMessage=$errorMessage, " +
        "statusConnected=$statusConnected, ipAddress=$ipAddress, networkName=$networkName, " +
        "wifiEnabled=$wifiEnabled, rebootPending=$rebootPending, editorOpen=$editorOpen, " +
        "ssidField=$ssidField, passwordField=[REDACTED], confirmation=$confirmation)"
}

enum class RadioWifiEditorValidation { VALID, EMPTY_NAME, NAME_LENGTH, PASSWORD_LENGTH, UNSUPPORTED_CHARACTER }

data class RadioWifiSubmission(val ssid: String, val password: String, val passwordChanged: Boolean) {
    override fun toString(): String =
        "RadioWifiSubmission(ssid=$ssid, password=[REDACTED], passwordChanged=$passwordChanged)"
}

sealed class RadioWifiConfirmation private constructor(val radioId: Uuid) {
    class Save(radioId: Uuid, val submission: RadioWifiSubmission) : RadioWifiConfirmation(radioId)
    class Disable(radioId: Uuid) : RadioWifiConfirmation(radioId)
    class Clear(radioId: Uuid) : RadioWifiConfirmation(radioId)
    class Reboot(radioId: Uuid) : RadioWifiConfirmation(radioId)
}
