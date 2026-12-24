package one.meshcore.connection

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import one.meshcore.di.AppCoroutineScope
import one.meshcore.transport.deviceHandlePrefix
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@Inject
@SingleIn(AppScope::class)
class ConnectionUiState(@param:AppCoroutineScope private val scope: CoroutineScope) {
    private inner class TimedFlag {
        private val state = MutableStateFlow(false)
        private var job: Job? = null
        val flow: StateFlow<Boolean> = state.asStateFlow()

        fun pulse(duration: Duration) {
            job?.cancel()
            state.value = true
            schedule(duration, target = false)
        }

        fun armAfter(delay: Duration) {
            job?.cancel()
            schedule(delay, target = true)
        }

        fun clear() {
            job?.cancel()
            job = null
            state.value = false
        }

        private fun schedule(wait: Duration, target: Boolean) {
            lateinit var scheduled: Job
            scheduled = scope.launch(start = CoroutineStart.LAZY) {
                delay(wait)
                if (job === scheduled) {
                    state.value = target
                    job = null
                }
            }
            job = scheduled
            scheduled.start()
        }
    }

    private val readyToast = TimedFlag()
    val showReadyToast: StateFlow<Boolean> = readyToast.flow

    private val syncFailedPill = TimedFlag()
    val syncFailedPillVisible: StateFlow<Boolean> = syncFailedPill.flow

    private val disconnectedPill = TimedFlag()
    val disconnectedPillVisible: StateFlow<Boolean> = disconnectedPill.flow

    private val syncActivity = MutableStateFlow(0)
    val syncActivityCount: StateFlow<Int> = syncActivity.asStateFlow()

    private val nodeStorageFull = MutableStateFlow(false)
    val isNodeStorageFullFlow: StateFlow<Boolean> = nodeStorageFull.asStateFlow()
    var isNodeStorageFull: Boolean
        get() = nodeStorageFull.value
        set(value) {
            nodeStorageFull.value = value
        }

    private val alert = MutableStateFlow<ConnectionAlert?>(null)
    val connectionAlert: StateFlow<ConnectionAlert?> = alert.asStateFlow()

    private val showConnectPicker = MutableStateFlow(false)
    private val companionPairingOnPicker = MutableStateFlow(false)
    val shouldShowConnectPicker: StateFlow<Boolean> = showConnectPicker.asStateFlow()

    fun requestConnectPicker() {
        companionPairingOnPicker.value = true
        showConnectPicker.value = true
    }

    fun consumeConnectPicker() {
        showConnectPicker.value = false
    }

    fun consumeCompanionPairingOnPicker(): Boolean =
        companionPairingOnPicker.value.also { companionPairingOnPicker.value = false }

    fun showReadyToastBriefly() = readyToast.pulse(READY_TOAST_DURATION)

    fun hideReadyToast() = readyToast.clear()

    fun showSyncFailedPill() = syncFailedPill.pulse(SYNC_FAILED_PILL_DURATION)

    fun hideSyncFailedPill() = syncFailedPill.clear()

    fun updateDisconnectedPillState(
        connectionState: RadioConnectionState,
        lastConnectedDeviceId: String?,
        shouldSuppressDisconnectedPill: Boolean,
    ) {
        if (connectionState.isRadioLinked || lastConnectedDeviceId == null || shouldSuppressDisconnectedPill) {
            disconnectedPill.clear()
        } else {
            disconnectedPill.armAfter(DISCONNECTED_PILL_DELAY)
        }
    }

    fun hideDisconnectedPill() = disconnectedPill.clear()

    fun syncStarted() {
        syncActivity.value += 1
    }

    fun syncEnded(succeeded: Boolean, connectionState: RadioConnectionState) {
        if (syncActivity.value <= 0) return
        syncActivity.value -= 1
        if (syncActivity.value == 0 && succeeded && connectionState.isReady) {
            showReadyToastBriefly()
        }
    }

    fun handleDisconnect(
        connectionState: RadioConnectionState,
        lastConnectedDeviceId: String?,
        shouldSuppressDisconnectedPill: Boolean,
    ) {
        syncActivity.value = 0
        hideReadyToast()
        nodeStorageFull.value = false
        updateDisconnectedPillState(connectionState, lastConnectedDeviceId, shouldSuppressDisconnectedPill)
    }

    fun presentConnectionFailure(message: String?) {
        alert.value = ConnectionAlert.Generic(message)
    }

    fun presentSavedDeviceConnectFailure(deviceId: String, error: SavedDeviceConnectError) {
        when (error) {
            SavedDeviceConnectError.BluetoothUnauthorized -> alert.value = ConnectionAlert.BluetoothUnauthorized
            SavedDeviceConnectError.AuthenticationFailed ->
                presentPairingFailure(PairingFailure.ConnectionFailed(deviceId, isAuthenticationFailure = true))
            is SavedDeviceConnectError.Other -> presentConnectionFailure(error.message)
        }
    }

    fun presentFreshPairingFailure(error: PairingFailure) {
        if (error is PairingFailure.ConnectionFailed && error.isAuthenticationFailure) {
            alert.value = ConnectionAlert.Pairing(error.deviceId, PairingFailureKind.PIN_REJECTED)
        } else {
            presentPairingFailure(error)
        }
    }

    fun presentPairingFailure(error: PairingFailure) {
        alert.value = when (error) {
            is PairingFailure.ConnectionFailed -> ConnectionAlert.Pairing(
                error.deviceId,
                if (error.isAuthenticationFailure) PairingFailureKind.AUTHENTICATION else PairingFailureKind.TRANSIENT,
            )
        }
    }

    fun dismissAlert() {
        alert.value = null
    }

    fun clearPairingFailure() {
        if (alert.value is ConnectionAlert.Pairing) alert.value = null
    }

    companion object {
        val READY_TOAST_DURATION: Duration = 2.seconds
        val SYNC_FAILED_PILL_DURATION: Duration = 7.seconds
        val DISCONNECTED_PILL_DELAY: Duration = 1.seconds
    }
}

fun blePoweredOnAttemptingLine(handle: String): String =
    "Bluetooth powered on: reconnecting to ${deviceHandlePrefix(handle)}"

fun bleBluetoothStateChangedLine(enabled: Boolean): String = "Bluetooth adapter state: ${if (enabled) "on" else "off"}"

fun wifiForegroundReconnectFailedLine(error: String): String = "WiFi foreground reconnect failed: $error"
