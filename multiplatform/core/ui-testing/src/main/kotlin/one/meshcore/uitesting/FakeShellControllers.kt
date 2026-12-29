package one.meshcore.uitesting

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import one.meshcore.connection.BleAvailability
import one.meshcore.connection.BleScanController
import one.meshcore.connection.ConnectionActions
import one.meshcore.connection.PairingTarget
import one.meshcore.connection.ScannedDevice
import one.meshcore.navigation.SendAdvertShortcutOutcome

class InertBleScanController : BleScanController {
    override val availability: StateFlow<BleAvailability> = MutableStateFlow(BleAvailability.UNAUTHORIZED)
    override val devices: StateFlow<List<ScannedDevice>> = MutableStateFlow(emptyList())

    override fun startScan() = Unit

    override fun stopScan() = Unit
}

class InertConnectionActions(private val onDismissAlert: () -> Unit = {}) : ConnectionActions {
    override suspend fun connect(target: PairingTarget) = Unit

    override suspend fun connectViaWiFi(host: String, port: Int) = Unit

    override suspend fun connectSimulator() = Unit

    override suspend fun disconnect() = Unit

    override suspend fun sendAdvert(flood: Boolean) = SendAdvertShortcutOutcome.Sent

    override fun dismissAlert() = onDismissAlert()
}
