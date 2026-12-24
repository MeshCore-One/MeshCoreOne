package one.meshcore.settings.ui

import androidx.lifecycle.ViewModel
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.app.beginLinkSwitch
import one.meshcore.connection.AbsentLinkSwitch
import one.meshcore.connection.ActiveLinkSwitch
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.TransportType
import one.meshcore.session.RadioSettingsCommandController
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.DeviceSettingsSnapshots
import one.meshcore.settings.setBlePin

@ContributesIntoMap(AppScope::class)
@ViewModelKey
@Suppress("LongParameterList")
class ConnectionSettingsViewModel internal constructor(
    val connectionState: StateFlow<RadioConnectionState> = MutableStateFlow(RadioConnectionState.Ready("")),
    val deviceSnapshots: StateFlow<DeviceSettingsSnapshots> = MutableStateFlow(DeviceSettingsSnapshots()),
    val beginConnectionLinkSwitch: (suspend (TransportType) -> Unit)? = null,
    val activeLinkSwitch: StateFlow<ActiveLinkSwitch?> = AbsentLinkSwitch,
    val setBlePin: (suspend (Long) -> Unit)? = null,
    val updateWifiEndpoint: (suspend (String, Int) -> Unit)? = null,
) : ViewModel() {
    @Inject
    constructor(
        appState: AppSessionCoordinator,
        activeDeviceSettings: ActiveDeviceSettings,
        radioSettingsController: RadioSettingsCommandController,
    ) : this(
        connectionState = appState.connectionState,
        deviceSnapshots = activeDeviceSettings.state,
        beginConnectionLinkSwitch = appState::beginLinkSwitch,
        activeLinkSwitch = appState.activeLinkSwitch,
        setBlePin = { radioSettingsController.requireSettingsService().setBlePin(it) },
        updateWifiEndpoint = radioSettingsController::updateWifiEndpoint,
    )
}
