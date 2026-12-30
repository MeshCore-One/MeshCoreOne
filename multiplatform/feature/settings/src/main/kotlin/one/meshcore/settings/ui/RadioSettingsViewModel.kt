package one.meshcore.settings.ui

import androidx.lifecycle.ViewModel
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.RegionSelection
import one.meshcore.connection.RadioConnectionState
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.map.LocationService
import one.meshcore.prefs.PreferencesStore
import one.meshcore.session.RadioSettingsCommandController
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.DeviceSettingsSnapshots
import one.meshcore.settings.ManualRadioParams
import one.meshcore.settings.RadioPreset
import one.meshcore.settings.RegionSelectionStore
import one.meshcore.settings.applyManualRadioParams
import one.meshcore.settings.applyRadioPreset
import one.meshcore.settings.applyRepeatFrequency
import one.meshcore.settings.setPathHashMode
import one.meshcore.trace.RoutingHashWidth

@ContributesIntoMap(AppScope::class)
@ViewModelKey
@Suppress("LongParameterList")
class RadioSettingsViewModel internal constructor(
    val connectionState: StateFlow<RadioConnectionState> = MutableStateFlow(RadioConnectionState.Ready("")),
    val deviceSnapshots: StateFlow<DeviceSettingsSnapshots> = MutableStateFlow(DeviceSettingsSnapshots()),
    val applyRadioPreset: suspend (RadioPreset) -> Unit = {},
    val enableClientRepeat: suspend () -> Unit = {},
    val disableClientRepeat: suspend () -> Unit = {},
    val applyRepeatPreset: suspend (RadioPreset) -> Unit = {},
    val setPathHashMode: suspend (Int) -> Unit = {},
    val setPathHashWidth: suspend (RoutingHashWidth) -> Unit = { width -> setPathHashMode(width.wireMode) },
    val applyManualRadioParams: suspend (ManualRadioParams) -> Unit = {},
    val locationService: LocationService? = null,
    val setRegionSelection: suspend (RegionSelection) -> Unit = {},
    val resolveRegion: suspend () -> RegionSelection? = { null },
) : ViewModel() {
    @Inject
    constructor(
        appState: AppSessionCoordinator,
        activeDeviceSettings: ActiveDeviceSettings,
        radioSettingsController: RadioSettingsCommandController,
        preferences: PreferencesStore,
        platformPorts: HostTransportCapabilities,
    ) : this(
        connectionState = appState.connectionState,
        deviceSnapshots = activeDeviceSettings.state,
        applyRadioPreset = { radioSettingsController.requireSettingsService().applyRadioPreset(it) },
        enableClientRepeat = radioSettingsController::enableClientRepeat,
        disableClientRepeat = radioSettingsController::disableClientRepeat,
        applyRepeatPreset = { radioSettingsController.requireSettingsService().applyRepeatFrequency(it.frequencyKHz) },
        setPathHashMode = { radioSettingsController.requireSettingsService().setPathHashMode(it) },
        setPathHashWidth = { radioSettingsController.requireSettingsService().setPathHashMode(it) },
        applyManualRadioParams = { radioSettingsController.requireSettingsService().applyManualRadioParams(it) },
        locationService = platformPorts.locationService,
        setRegionSelection = { RegionSelectionStore.save(preferences, it) },
        resolveRegion = radioSettingsController::resolveRegion,
    )
}
