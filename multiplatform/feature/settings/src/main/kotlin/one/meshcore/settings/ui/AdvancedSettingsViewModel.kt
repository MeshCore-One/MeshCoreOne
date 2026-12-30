package one.meshcore.settings.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.stateIn
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.battery.OCVPreset
import one.meshcore.channel.RegionDiscoverUiResult
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.TransportType
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.PrefsStaleNodeCleanupPreferences
import one.meshcore.contact.StaleNodeRemovalResult
import one.meshcore.di.AppClock
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.di.ListInvalidationBus
import one.meshcore.meshcore.OtherParamsIntent
import one.meshcore.model.Uuid
import one.meshcore.prefs.PreferencesStore
import one.meshcore.session.DeviceLifecycleAndDiagnosticsController
import one.meshcore.session.RadioSettingsCommandController
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.IdentityKeyGenerator
import one.meshcore.settings.KeyGenerationService
import one.meshcore.settings.NodeConfigService
import one.meshcore.settings.NodesAutoAddDraft
import one.meshcore.settings.SettingsHubSnapshot
import one.meshcore.settings.applyNodesAutoAdd
import one.meshcore.settings.repairTelemetryBaseGrants
import one.meshcore.settings.setMultiAcks
import one.meshcore.settings.setNamedOtherParams
import one.meshcore.settings.setTelemetryModes
import one.meshcore.ui.regionDiscoverStatusMessage

@ContributesIntoMap(AppScope::class)
@ViewModelKey
@Suppress("LongParameterList")
class AdvancedSettingsViewModel internal constructor(
    val connectionState: StateFlow<RadioConnectionState> = MutableStateFlow(RadioConnectionState.Ready("")),
    val transportType: StateFlow<TransportType?> = MutableStateFlow(null),
    val canDropOsBond: Boolean = false,
    initialSettingsState: SettingsHubSnapshot = SettingsHubSnapshot(),
    settingsStateUpdates: Flow<SettingsHubSnapshot> = MutableStateFlow(initialSettingsState),
    val localNodeName: StateFlow<String?> = MutableStateFlow(null),
    val currentRadioId: () -> Uuid? = { null },
    val contactService: () -> ContactService? = { null },
    val contactStore: () -> ContactStore? = { contactService()?.store },
    val contactInvalidations: Flow<Unit> = emptyFlow(),
    val dmSendPreferences: PreferencesStore? = null,
    val applyNodesAutoAdd: suspend (NodesAutoAddDraft) -> Unit = {},
    val setTelemetryModes: suspend (Int, Int, Int) -> Unit = { _, _, _ -> },
    val setNamedTelemetryMode: suspend (OtherParamsIntent) -> Unit = { _ -> },
    val repairTelemetryBaseGrants: suspend () -> List<Uuid> = { emptyList() },
    val setMultiAcks: suspend (Int) -> Unit = {},
    val onStaleCleanupThresholdChange: (Int) -> Unit = {},
    val nowSeconds: () -> Long = { 0L },
    val updateDeviceOcv: (suspend (OCVPreset, List<Int>) -> Unit)? = null,
    val knownRegions: () -> List<String> = { emptyList() },
    val knownRegionsUpdates: StateFlow<List<String>>? = null,
    val applyDefaultFloodScope: suspend (String?) -> Unit = {},
    val discoverAndAddKnownRegions: suspend () -> RegionDiscoverUiResult = { RegionDiscoverUiResult.NoRepeaters },
    val regionDiscoverMessage: suspend (RegionDiscoverUiResult) -> String? = { null },
    val addKnownRegion: suspend (String) -> Unit = {},
    val removeKnownRegion: suspend (String) -> Unit = {},
    val rebootDevice: (suspend () -> Unit)? = null,
    val powerOffDevice: (suspend () -> Unit)? = null,
    val onImportPrivateKey: (suspend (ByteArray) -> Unit)? = null,
    val onGenerateIdentity: suspend (String?) -> KeyGenerationService.GeneratedIdentity = {
        error("IdentityKeyGenerator not configured")
    },
    val onForgetKeepData: suspend () -> Unit = {},
    val onForgetDeleteData: suspend () -> Unit = {},
    val onFactoryReset: suspend () -> Boolean = { false },
    val unfavoritedCount: suspend () -> Int = { 0 },
    val onRemoveUnfavorited: suspend () -> StaleNodeRemovalResult = { StaleNodeRemovalResult(0, 0, false) },
    val nodeConfigService: () -> NodeConfigService? = { null },
    val nodeConfigImportWorkspace: NodeConfigImportWorkspace? = null,
    val refreshDeviceSettings: (suspend () -> Unit)? = null,
    val onPathFallbackChanged: (suspend (Boolean) -> Unit)? = null,
) : ViewModel() {
    @Suppress("LongParameterList")
    @Inject
    constructor(
        appContext: Context,
        clock: AppClock,
        radioTransport: AndroidRadioTransport,
        activePartition: ActivePartitionTracker,
        appState: AppSessionCoordinator,
        runtimeChannels: AppRuntimeChannels,
        radioSettingsController: RadioSettingsCommandController,
        deviceLifecycleController: DeviceLifecycleAndDiagnosticsController,
        activeDeviceSettings: ActiveDeviceSettings,
        contactStore: ContactStore,
        listInvalidationBus: ListInvalidationBus,
        preferences: PreferencesStore,
        staleCleanupPreferences: PrefsStaleNodeCleanupPreferences,
        nodeConfigImportWorkspace: NodeConfigImportWorkspace,
        identityKeyGenerator: IdentityKeyGenerator,
    ) : this(
        connectionState = appState.connectionState,
        transportType = radioTransport.transportType,
        canDropOsBond = deviceLifecycleController.canDropOsBond,
        initialSettingsState = SettingsHubSnapshot(
            device = activeDeviceSettings.state.value,
            defaultFloodScopeName = runtimeChannels.connectedDefaultFloodScopeName.value,
        ),
        settingsStateUpdates = combine(
            activeDeviceSettings.state,
            staleCleanupPreferences.thresholdDaysFlow,
            staleCleanupPreferences.lastRunSecondsFlow,
            runtimeChannels.connectedDefaultFloodScopeName,
        ) { device, thresholdDays, lastRunSeconds, defaultFloodScopeName ->
            SettingsHubSnapshot(device, thresholdDays, lastRunSeconds, defaultFloodScopeName)
        },
        localNodeName = runtimeChannels.localNodeName,
        currentRadioId = { activePartition.currentRadioId() },
        contactService = { radioTransport.services?.contactService },
        contactStore = { contactStore },
        contactInvalidations = listInvalidationBus.contactInvalidations,
        dmSendPreferences = preferences,
        applyNodesAutoAdd = { radioSettingsController.requireSettingsService().applyNodesAutoAdd(it) },
        setTelemetryModes = { base, loc, env ->
            radioSettingsController.requireSettingsService().setTelemetryModes(base, loc, env)
        },
        setNamedTelemetryMode = { radioSettingsController.requireSettingsService().setNamedOtherParams(it) },
        repairTelemetryBaseGrants = { radioSettingsController.requireSettingsService().repairTelemetryBaseGrants() },
        setMultiAcks = { radioSettingsController.requireSettingsService().setMultiAcks(it) },
        onStaleCleanupThresholdChange = deviceLifecycleController::setStaleCleanupThresholdDays,
        nowSeconds = { clock.nowEpochSeconds().toLong() },
        updateDeviceOcv = radioSettingsController::updateDeviceOcv,
        knownRegions = { runtimeChannels.connectedKnownRegions.value },
        knownRegionsUpdates = runtimeChannels.connectedKnownRegions,
        applyDefaultFloodScope = radioSettingsController::applyDefaultFloodScope,
        discoverAndAddKnownRegions = radioSettingsController::runRegionDiscoveryForAdvanced,
        regionDiscoverMessage = { appContext.regionDiscoverStatusMessage(it) },
        addKnownRegion = radioSettingsController::addKnownRegion,
        removeKnownRegion = radioSettingsController::removeKnownRegion,
        rebootDevice = deviceLifecycleController::rebootDevice,
        powerOffDevice = deviceLifecycleController::powerOffDevice,
        onImportPrivateKey = { key ->
            val services = radioTransport.services ?: error("No radio connected")
            radioTransport.importIdentity(key, expectedServices = services)
        },
        onGenerateIdentity = identityKeyGenerator::generateIdentity,
        onForgetKeepData = { deviceLifecycleController.forgetDevice(deleteData = false) },
        onForgetDeleteData = { deviceLifecycleController.forgetDevice(deleteData = true) },
        onFactoryReset = deviceLifecycleController::factoryReset,
        unfavoritedCount = deviceLifecycleController::unfavoritedCount,
        onRemoveUnfavorited = deviceLifecycleController::removeUnfavorited,
        nodeConfigService = { radioTransport.services?.nodeConfigService },
        nodeConfigImportWorkspace = nodeConfigImportWorkspace,
        refreshDeviceSettings = radioSettingsController::refreshDeviceSettings,
        onPathFallbackChanged = radioTransport::setRemoteFloodFallbackEnabled,
    )

    val settingsState: StateFlow<SettingsHubSnapshot> =
        (settingsStateUpdates as? StateFlow<SettingsHubSnapshot>)
            ?: settingsStateUpdates.stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                initialSettingsState,
            )

    internal val destructiveScope: CoroutineScope
        get() = nodeConfigImportWorkspace?.scope ?: viewModelScope
}
