package one.meshcore.onboarding

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactoryKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.backup.RegionSelection
import one.meshcore.connection.BleScanController
import one.meshcore.connection.CompanionDeviceRegistry
import one.meshcore.connection.ConnectionActions
import one.meshcore.connection.ConnectionAlert
import one.meshcore.connection.ConnectionUiState
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.StatusPillState
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.map.LocationService
import one.meshcore.session.RadioSettingsCommandController
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.DemoModeStore
import one.meshcore.settings.RadioDeviceSnapshot
import one.meshcore.settings.RadioPreset
import one.meshcore.settings.applyRadioPreset

private const val KEY_MANUAL_REGION_PICKER = "onboardingShowManualRegion"
private const val KEY_SELECTED_PRESET_ID = "onboardingSelectedPresetId"
private const val KEY_PAIR_DIALOG = "onboardingPairDialog"

@Suppress("LongParameterList", "TooManyFunctions")
class OnboardingViewModel(
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    val onboarding: OnboardingStateStore,
    val bleScan: BleScanController,
    val actions: ConnectionActions,
    val connectionState: StateFlow<RadioConnectionState> = MutableStateFlow(RadioConnectionState.Disconnected.Idle),
    val statusPill: StateFlow<StatusPillState> = MutableStateFlow(StatusPillState.Hidden),
    val connectionAlert: StateFlow<ConnectionAlert?> = MutableStateFlow(null),
    val shouldShowConnectPicker: StateFlow<Boolean> = MutableStateFlow(false),
    private val consumeConnectPickerHandler: () -> Unit = {},
    private val consumeCompanionPairingOnPickerHandler: () -> Boolean = { false },
    val companionDevices: CompanionDeviceRegistry? = null,
    val demoModeStore: DemoModeStore? = null,
    val locationService: LocationService? = null,
    private val regionSelectionProvider: () -> RegionSelection? = { null },
    private val radioSnapshotProvider: () -> RadioDeviceSnapshot? = { null },
    private val resolveRegionHandler: suspend () -> RegionSelection? = { null },
    private val applyRadioPresetHandler: suspend (RadioPreset) -> Unit = {},
) : ViewModel() {
    @AssistedInject
    constructor(
        @Assisted savedStateHandle: SavedStateHandle,
        onboarding: OnboardingStateStore,
        appState: AppSessionCoordinator,
        connectionUi: ConnectionUiState,
        radioSettingsController: RadioSettingsCommandController,
        activeDeviceSettings: ActiveDeviceSettings,
        platformPorts: HostTransportCapabilities,
        demoModeStore: DemoModeStore,
    ) : this(
        savedStateHandle = savedStateHandle,
        onboarding = onboarding,
        connectionState = appState.connectionState,
        statusPill = appState.statusPill,
        connectionAlert = connectionUi.connectionAlert,
        shouldShowConnectPicker = connectionUi.shouldShowConnectPicker,
        consumeConnectPickerHandler = connectionUi::consumeConnectPicker,
        consumeCompanionPairingOnPickerHandler = connectionUi::consumeCompanionPairingOnPicker,
        bleScan = platformPorts.bleScanController,
        companionDevices = platformPorts.companionDeviceRegistry,
        actions = appState,
        demoModeStore = demoModeStore,
        locationService = platformPorts.locationService,
        regionSelectionProvider = { activeDeviceSettings.region },
        radioSnapshotProvider = { activeDeviceSettings.radio },
        resolveRegionHandler = radioSettingsController::resolveRegion,
        applyRadioPresetHandler = { radioSettingsController.requireSettingsService().applyRadioPreset(it) },
    )

    val showManualRegionPicker: StateFlow<Boolean> = savedStateHandle.getStateFlow(KEY_MANUAL_REGION_PICKER, false)
    val selectedPresetId: StateFlow<String?> = savedStateHandle.getStateFlow<String?>(KEY_SELECTED_PRESET_ID, null)
    val pairDialogName: StateFlow<String?> = savedStateHandle.getStateFlow<String?>(KEY_PAIR_DIALOG, null)

    fun setShowManualRegionPicker(show: Boolean) {
        savedStateHandle[KEY_MANUAL_REGION_PICKER] = show
    }

    fun selectPresetId(presetId: String?) {
        savedStateHandle[KEY_SELECTED_PRESET_ID] = presetId
    }

    internal fun setPairDialog(dialog: PairDialog?) {
        savedStateHandle[KEY_PAIR_DIALOG] = dialog?.name
    }

    internal fun currentPairDialog(name: String?): PairDialog? =
        name?.let { value -> PairDialog.entries.firstOrNull { it.name == value } }

    fun consumeConnectPicker() = consumeConnectPickerHandler()

    fun consumeCompanionPairingOnPicker(): Boolean = consumeCompanionPairingOnPickerHandler()

    suspend fun resolveRegion(): RegionSelection? = resolveRegionHandler()

    fun regionSelection(): RegionSelection? = regionSelectionProvider()

    fun radioSnapshot(): RadioDeviceSnapshot? = radioSnapshotProvider()

    suspend fun applyRadioPreset(preset: RadioPreset) = applyRadioPresetHandler(preset)

    @AssistedFactory
    @ViewModelAssistedFactoryKey(OnboardingViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): OnboardingViewModel = create(extras.createSavedStateHandle())

        fun create(@Assisted savedStateHandle: SavedStateHandle): OnboardingViewModel
    }
}
