package one.meshcore.settings.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import one.meshcore.connection.ConnectionSettingsSnapshot
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.TransportType
import one.meshcore.navigation.SettingsDestination
import one.meshcore.settings.RadioWifiViewModel
import one.meshcore.ui.preferenceHubEdgeFill
import one.meshcore.ui.preferenceHubScroll

internal fun connectionLinkInfoDestination(link: TransportType): SettingsDestination = when (link) {
    TransportType.BLUETOOTH -> SettingsDestination.Device.BluetoothLink
    TransportType.WIFI -> SettingsDestination.Device.WifiLink
}

@Composable
internal fun ConnectionBluetoothLinkScreen(
    snapshot: ConnectionSettingsSnapshot?,
    connectionState: StateFlow<RadioConnectionState>,
    modifier: Modifier = Modifier,
    onSaveBlePin: (suspend (Long) -> Unit)? = null,
) {
    val liveState by connectionState.collectAsStateWithLifecycle()
    val isConnected = liveState.isReady
    var displayed by remember(snapshot) { mutableStateOf(snapshot) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var isSaving by remember { mutableStateOf(false) }
    val retryAlert = rememberRetryAlertState()
    val current = displayed
    if (current == null) {
        SettingsNoDeviceEmpty(modifier.preferenceHubEdgeFill())
    } else {
        Column(modifier.preferenceHubScroll()) {
            BluetoothPinSection(
                snapshot = current,
                canWrite = onSaveBlePin != null && current.transportType != null,
                isRadioReady = isConnected,
                isSaving = isSaving,
                onSaveBlePin = onSaveBlePin,
                onSavingChange = { isSaving = it },
                onError = { errorMessage = it },
                onPinSaved = { pin ->
                    displayed = connectionSnapshotAfterBlePinSaved(displayed, pin)
                },
                retryAlert = retryAlert,
            )
        }
    }
    SettingsWriteFeedback(retryAlert, errorMessage) { errorMessage = null }
}

@Composable
internal fun ConnectionWifiLinkScreen(
    snapshot: ConnectionSettingsSnapshot?,
    modifier: Modifier = Modifier,
    onSaveWifi: (suspend (String, Int) -> Unit)? = null,
    radioWifiViewModel: RadioWifiViewModel? = null,
) {
    var displayed by remember(snapshot) { mutableStateOf(snapshot) }
    val current = displayed
    if (current == null) {
        SettingsNoDeviceEmpty(modifier.preferenceHubEdgeFill())
    } else {
        Column(modifier.preferenceHubScroll()) {
            radioWifiViewModel?.let {
                RadioWifiRefreshRow(it)
                RadioWifiSection(it)
            }
            ConnectionWifiSection(
                snapshot = current,
                onSaveWifi = onSaveWifi,
                onSnapshotChange = { displayed = it },
            )
        }
    }
}
