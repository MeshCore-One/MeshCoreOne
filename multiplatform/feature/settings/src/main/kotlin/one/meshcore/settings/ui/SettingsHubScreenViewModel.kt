package one.meshcore.settings.ui

import androidx.lifecycle.ViewModel
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.billing.EntitlementStore
import one.meshcore.connection.RadioConnectionState
import one.meshcore.di.AppLifecycleHooks
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.DemoModeStore
import one.meshcore.settings.DeviceSettingsSnapshots
import one.meshcore.theme.AppearancePreferencesStore

@ContributesIntoMap(AppScope::class)
@ViewModelKey
@Suppress("LongParameterList")
class SettingsHubScreenViewModel(
    val connectionState: StateFlow<RadioConnectionState> = MutableStateFlow(RadioConnectionState.Ready("")),
    val settingsState: StateFlow<DeviceSettingsSnapshots> = MutableStateFlow(DeviceSettingsSnapshots()),
    val localNodeName: StateFlow<String?> = MutableStateFlow(null),
    val appearancePreferences: AppearancePreferencesStore? = null,
    val demoModeStore: DemoModeStore? = null,
    val billingEnabled: Boolean = false,
    val appVersionName: String? = null,
    val appBuildNumber: String? = null,
    val entitlementStore: EntitlementStore? = null,
) : ViewModel() {
    @Suppress("LongParameterList")
    @Inject
    constructor(
        appState: AppSessionCoordinator,
        activeDeviceSettings: ActiveDeviceSettings,
        runtimeChannels: AppRuntimeChannels,
        appearancePreferences: AppearancePreferencesStore,
        demoModeStore: DemoModeStore,
        platformPorts: HostTransportCapabilities,
        runtimeHooks: AppLifecycleHooks,
        entitlementStore: EntitlementStore,
    ) : this(
        connectionState = appState.connectionState,
        settingsState = activeDeviceSettings.state,
        localNodeName = runtimeChannels.localNodeName,
        appearancePreferences = appearancePreferences,
        demoModeStore = demoModeStore,
        billingEnabled = platformPorts.isBillingEnabled,
        appVersionName = runtimeHooks.platformDiagnostics().appVersion,
        appBuildNumber = runtimeHooks.platformDiagnostics().buildNumber,
        entitlementStore = entitlementStore,
    )
}
