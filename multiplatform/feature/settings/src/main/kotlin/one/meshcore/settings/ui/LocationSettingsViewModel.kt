package one.meshcore.settings.ui

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.connection.RadioConnectionState
import one.meshcore.di.HostTransportCapabilities
import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.isDenied
import one.meshcore.model.Uuid
import one.meshcore.session.RadioSettingsCommandController
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.AdvertLocationPolicy
import one.meshcore.settings.DeviceGpsState
import one.meshcore.settings.DeviceLocationPreferences
import one.meshcore.settings.DeviceSettingsSnapshots
import one.meshcore.settings.GpsSource
import one.meshcore.settings.LocationSettingsSnapshot
import one.meshcore.settings.adoptRadioGpsAsSource
import one.meshcore.settings.deviceGpsState
import one.meshcore.settings.manualCoordinateReconciliation
import one.meshcore.settings.setAdvertLocationPolicy
import one.meshcore.settings.setDeviceGpsEnabled
import one.meshcore.settings.setManualCoordinates
import one.meshcore.settings.setShareLocationPublicly
import one.meshcore.settings.shouldBlockPhoneGpsPreference
import one.meshcore.settings.shouldPollDeviceGps

private const val MAX_LOCATION_RETRIES = 3
private const val MAX_GPS_POLL_FAILURES = 3
private const val DEVICE_GPS_POLL_MS = 3_000L

@Immutable
data class LocationRetryPrompt(val error: Throwable, val retryCount: Int, internal val onRetry: () -> Unit) {
    val isMaxRetriesExceeded: Boolean get() = retryCount >= MAX_LOCATION_RETRIES
}

@Immutable
data class LocationSettingsUiState(
    val snapshot: LocationSettingsSnapshot? = null,
    val autoUpdateLocation: Boolean = DeviceLocationPreferences.DEFAULT_AUTO_UPDATE_LOCATION,
    val gpsSource: GpsSource = DeviceLocationPreferences.DEFAULT_GPS_SOURCE,
    val deviceGps: DeviceGpsState = DeviceGpsState.unsupported,
    val isSaving: Boolean = false,
    val error: Throwable? = null,
    val retryPrompt: LocationRetryPrompt? = null,
    val showLocationDeniedAlert: Boolean = false,
)

@ContributesIntoMap(AppScope::class)
@ViewModelKey
@Suppress("LongParameterList", "TooManyFunctions", "TooGenericExceptionCaught")
class LocationSettingsViewModel internal constructor(
    val connectionState: StateFlow<RadioConnectionState> = MutableStateFlow(RadioConnectionState.Ready("")),
    val deviceSnapshots: StateFlow<DeviceSettingsSnapshots> = MutableStateFlow(DeviceSettingsSnapshots()),
    setAdvertLocationPolicy: (suspend (AdvertLocationPolicy) -> Unit)? = null,
    private val setShareLocationPublicly: suspend (Boolean) -> Unit = {},
    private val setDeviceCoordinates: suspend (Double, Double) -> Unit = { _, _ -> },
    val currentRadioId: () -> Uuid? = { null },
    private val deviceLocationPreferences: DeviceLocationPreferences? = null,
    private val readDeviceGpsState: (suspend () -> DeviceGpsState)? = null,
    private val setDeviceGpsEnabled: (suspend (Boolean) -> Unit)? = null,
    private val refreshDeviceSettings: (suspend () -> Unit)? = null,
    val locationService: LocationService? = null,
    initialAutoUpdateLocation: Boolean = DeviceLocationPreferences.DEFAULT_AUTO_UPDATE_LOCATION,
    initialGpsSource: GpsSource = DeviceLocationPreferences.DEFAULT_GPS_SOURCE,
    initialDeviceGps: DeviceGpsState = DeviceGpsState.unsupported,
) : ViewModel() {
    @Inject
    constructor(
        appState: AppSessionCoordinator,
        activeDeviceSettings: ActiveDeviceSettings,
        activePartition: ActivePartitionTracker,
        deviceLocationPreferences: DeviceLocationPreferences,
        radioSettingsController: RadioSettingsCommandController,
        platformPorts: HostTransportCapabilities,
    ) : this(
        connectionState = appState.connectionState,
        deviceSnapshots = activeDeviceSettings.state,
        setAdvertLocationPolicy = { radioSettingsController.requireSettingsService().setAdvertLocationPolicy(it) },
        setShareLocationPublicly = { radioSettingsController.requireSettingsService().setShareLocationPublicly(it) },
        setDeviceCoordinates = { lat, lon ->
            radioSettingsController.requireSettingsService()
                .setManualCoordinates(lat, lon, radioSettingsController.settingsLogger)
        },
        currentRadioId = { activePartition.currentRadioId() },
        deviceLocationPreferences = deviceLocationPreferences,
        readDeviceGpsState = { radioSettingsController.requireRustHost().deviceGpsState() },
        setDeviceGpsEnabled = { radioSettingsController.requireSettingsService().setDeviceGpsEnabled(it) },
        refreshDeviceSettings = radioSettingsController::refreshDeviceSettings,
        locationService = platformPorts.locationService,
    )

    private val scope: CoroutineScope get() = viewModelScope
    private val writeMutex = Mutex()
    private val writeAdvertPolicyFn: suspend (AdvertLocationPolicy) -> Unit =
        setAdvertLocationPolicy ?: { policy -> setShareLocationPublicly(policy.isEnabled) }
    private var retryCount = 0

    private val _uiState = MutableStateFlow(
        LocationSettingsUiState(
            snapshot = deviceSnapshots.value.location,
            autoUpdateLocation = initialAutoUpdateLocation,
            gpsSource = initialGpsSource,
            deviceGps = initialDeviceGps,
        ),
    )
    val uiState: StateFlow<LocationSettingsUiState> = _uiState.asStateFlow()

    init {
        scope.launch {
            deviceSnapshots.drop(1).collect { snapshots ->
                _uiState.update { it.copy(snapshot = snapshots.location) }
            }
        }
    }

    suspend fun loadPreferences() {
        val prefs = deviceLocationPreferences
        val id = currentRadioId()?.value
        if (prefs != null && id != null) {
            val autoUpdate = prefs.isAutoUpdateLocationEnabled(id)
            val source = prefs.gpsSource(id)
            _uiState.update { it.copy(autoUpdateLocation = autoUpdate, gpsSource = source) }
        }
        val state = readDeviceGpsState?.let { read ->
            runLocationSettingsCommand(onFailure = { null }) { read() }
        } ?: DeviceGpsState.unsupported
        _uiState.update { it.copy(deviceGps = state) }
        if (prefs != null && id != null && adoptRadioGpsAsSource(state.isEnabled, prefs.hasSetGpsSource(id))) {
            _uiState.update { it.copy(gpsSource = GpsSource.DEVICE) }
            prefs.setGpsSource(GpsSource.DEVICE, id)
        }
    }

    suspend fun pollDeviceGpsWhileNeeded() {
        val refresh = refreshDeviceSettings ?: return
        val current = _uiState.value
        val shouldPoll = shouldPollDeviceGps(
            autoUpdateLocation = current.autoUpdateLocation,
            gpsSource = current.gpsSource,
            deviceGpsEnabled = current.deviceGps.isEnabled,
            hasRefresh = true,
        )
        if (!shouldPoll) return
        var consecutiveFailures = 0
        var keepPolling = true
        while (keepPolling && currentCoroutineContext().isActive && connectionState.value.isConnected) {
            delay(DEVICE_GPS_POLL_MS)
            if (!connectionState.value.isConnected) {
                keepPolling = false
            } else {
                val outcome = runLocationSettingsCommand(onFailure = { PollOutcome.Failed(it) }) {
                    refresh()
                    PollOutcome.Ok(deviceSnapshots.value.location)
                }
                when (outcome) {
                    is PollOutcome.Ok -> {
                        consecutiveFailures = 0
                        val next = outcome.snapshot
                        if (next != null) _uiState.update { it.copy(snapshot = next) }
                        keepPolling = next == null || !next.hasLocation
                    }
                    is PollOutcome.Failed -> {
                        consecutiveFailures += 1
                        keepPolling = outcome.error.isRetryableSettingsError() &&
                            consecutiveFailures < MAX_GPS_POLL_FAILURES
                    }
                }
            }
        }
    }

    suspend fun applyAdvertPolicy(share: Boolean, onFailure: () -> Unit = {}) {
        writeMutex.withLock {
            applyAdvertPolicyUnlocked(share, onFailure)
        }
    }

    private suspend fun applyAdvertPolicyUnlocked(share: Boolean, onFailure: () -> Unit = {}) {
        val currentState = _uiState.value
        val policy = AdvertLocationPolicy.forSharePublicly(
            share = share,
            autoUpdateLocation = currentState.autoUpdateLocation,
            deviceHasGps = currentState.deviceGps.isSupported,
            gpsSource = currentState.gpsSource,
        )
        val current = currentState.snapshot ?: return
        if (current.advertLocationPolicyRaw == policy.rawValue) return
        runLocationSettingsCommand(
            onFailure = { error ->
                onFailure()
                throw error
            },
        ) {
            writeAdvertPolicyFn(policy)
            retryCount = 0
            _uiState.update {
                it.copy(
                    snapshot = current.copy(advertLocationPolicyRaw = policy.rawValue),
                    retryPrompt = null,
                )
            }
        }
    }

    fun writeAdvertPolicy(share: Boolean, onFailure: () -> Unit = {}) {
        _uiState.update { it.copy(isSaving = true, error = null) }
        scope.launch {
            try {
                applyAdvertPolicy(share, onFailure)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                recordWriteFailure(error) { writeAdvertPolicy(share, onFailure) }
            } finally {
                _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    fun writeDeviceGps(enabled: Boolean, onSuccess: suspend () -> Unit = {}, onFailure: () -> Unit = {}) {
        val write = setDeviceGpsEnabled ?: return
        _uiState.update { it.copy(isSaving = true, error = null) }
        scope.launch {
            try {
                writeMutex.withLock {
                    val previous = _uiState.value.deviceGps
                    runLocationSettingsCommand(
                        onFailure = { error ->
                            _uiState.update { it.copy(deviceGps = previous) }
                            onFailure()
                            recordWriteFailure(error) { writeDeviceGps(enabled, onSuccess, onFailure) }
                        },
                    ) {
                        write(enabled)
                        retryCount = 0
                        _uiState.update {
                            it.copy(deviceGps = previous.copy(isEnabled = enabled), retryPrompt = null)
                        }
                        onSuccess()
                    }
                }
            } finally {
                _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    fun handleAutoUpdateChange(enabled: Boolean, onRequestLocationPermission: () -> Unit = {}) {
        val state = _uiState.value
        val locationDenied = locationService?.authorizationStatus?.value?.isDenied == true
        if (shouldBlockPhoneGpsPreference(enabled && state.gpsSource == GpsSource.PHONE, locationDenied)) {
            _uiState.update { it.copy(showLocationDeniedAlert = true) }
            return
        }
        _uiState.update { it.copy(autoUpdateLocation = enabled) }
        scope.launch { persistAutoUpdate(enabled) }
        if (enabled && state.gpsSource == GpsSource.PHONE) onRequestLocationPermission()
        if (state.gpsSource == GpsSource.DEVICE) {
            if (enabled) {
                writeDeviceGps(
                    enabled = true,
                    onFailure = {
                        _uiState.update { it.copy(autoUpdateLocation = false) }
                        scope.launch { persistAutoUpdate(false) }
                    },
                )
            } else if (state.deviceGps.isEnabled) {
                writeDeviceGps(enabled = false)
            }
        }
        if (state.snapshot?.shareLocationPublicly == true) writeAdvertPolicy(share = true)
    }

    fun handleGpsSourceChange(newValue: GpsSource, onRequestLocationPermission: () -> Unit = {}) {
        val state = _uiState.value
        val previous = state.gpsSource
        if (newValue == previous) return
        val locationDenied = locationService?.authorizationStatus?.value?.isDenied == true
        if (shouldBlockPhoneGpsPreference(newValue == GpsSource.PHONE, locationDenied)) {
            _uiState.update { it.copy(showLocationDeniedAlert = true) }
            return
        }
        _uiState.update { it.copy(gpsSource = newValue) }
        scope.launch { persistGpsSource(newValue) }
        if (newValue == GpsSource.PHONE) {
            onRequestLocationPermission()
            if (state.deviceGps.isEnabled) writeDeviceGps(enabled = false)
        } else if (state.autoUpdateLocation) {
            writeDeviceGps(
                enabled = true,
                onFailure = {
                    _uiState.update { it.copy(gpsSource = previous) }
                    scope.launch { persistGpsSource(previous) }
                },
            )
        }
        if (state.snapshot?.shareLocationPublicly == true) writeAdvertPolicy(share = true)
    }

    fun handleDeviceGpsToggle(enabled: Boolean) {
        val state = _uiState.value
        val shouldDisableAutoUpdate = !enabled && state.autoUpdateLocation && state.gpsSource == GpsSource.DEVICE
        writeDeviceGps(
            enabled = enabled,
            onSuccess = {
                if (!shouldDisableAutoUpdate) return@writeDeviceGps
                _uiState.update { it.copy(autoUpdateLocation = false) }
                persistAutoUpdate(false)
                if (_uiState.value.snapshot?.advertLocationPolicyRaw == AdvertLocationPolicy.SHARE.rawValue) {
                    writeAdvertPolicy(share = true)
                }
            },
        )
    }

    suspend fun persistManualCoordinate(picked: LatLng) {
        writeMutex.withLock {
            val previous = _uiState.value.snapshot
            _uiState.update {
                it.copy(
                    snapshot = previous?.copy(latitude = picked.latitude, longitude = picked.longitude)
                        ?: LocationSettingsSnapshot(
                            latitude = picked.latitude,
                            longitude = picked.longitude,
                            advertLocationPolicyRaw = AdvertLocationPolicy.NONE.rawValue,
                        ),
                )
            }
            runLocationSettingsCommand(
                onFailure = { error ->
                    _uiState.update { it.copy(snapshot = previous) }
                    throw error
                },
                onCancel = { cancelled ->
                    _uiState.update { it.copy(snapshot = previous) }
                    throw cancelled
                },
            ) {
                setDeviceCoordinates(picked.latitude, picked.longitude)
                val state = _uiState.value
                _uiState.update { it.copy(deviceGps = state.deviceGps.copy(isEnabled = false)) }
                val reconciliation = manualCoordinateReconciliation(
                    autoUpdateLocation = state.autoUpdateLocation,
                    gpsSource = state.gpsSource,
                    advertLocationPolicyRaw = previous?.advertLocationPolicyRaw
                        ?: AdvertLocationPolicy.NONE.rawValue,
                )
                if (reconciliation.disableAutoUpdate) {
                    _uiState.update { it.copy(autoUpdateLocation = false) }
                    persistAutoUpdate(false)
                }
                if (reconciliation.demoteAdvertPolicy) applyAdvertPolicyUnlocked(share = true)
            }
        }
    }

    fun retryPendingWrite() {
        val prompt = _uiState.value.retryPrompt ?: return
        _uiState.update { it.copy(retryPrompt = null) }
        prompt.onRetry()
    }

    fun dismissRetry() {
        retryCount = 0
        _uiState.update { it.copy(retryPrompt = null) }
    }

    fun acknowledgeMaxRetries(onMaxRetriesExceeded: () -> Unit) {
        dismissRetry()
        onMaxRetriesExceeded()
    }

    fun dismissError() {
        _uiState.update { it.copy(error = null) }
    }

    fun dismissLocationDeniedAlert() {
        _uiState.update { it.copy(showLocationDeniedAlert = false) }
    }

    private fun recordWriteFailure(error: Exception, onRetry: () -> Unit) {
        if (error.isRetryableSettingsError()) {
            retryCount += 1
            _uiState.update {
                it.copy(retryPrompt = LocationRetryPrompt(error = error, retryCount = retryCount, onRetry = onRetry))
            }
        } else {
            _uiState.update { it.copy(error = error) }
        }
    }

    private suspend fun persistAutoUpdate(enabled: Boolean) {
        val id = currentRadioId()?.value
        if (id != null) deviceLocationPreferences?.setAutoUpdateLocationEnabled(enabled, id)
    }

    private sealed interface PollOutcome {
        data class Ok(val snapshot: LocationSettingsSnapshot?) : PollOutcome
        data class Failed(val error: Exception) : PollOutcome
    }

    private suspend fun persistGpsSource(source: GpsSource) {
        val id = currentRadioId()?.value
        if (id != null) deviceLocationPreferences?.setGpsSource(source, id)
    }
}

@Suppress("TooGenericExceptionCaught")
private suspend fun <T> runLocationSettingsCommand(
    onFailure: (Exception) -> T,
    onCancel: (CancellationException) -> Nothing = { throw it },
    block: suspend () -> T,
): T = try {
    block()
} catch (cancelled: CancellationException) {
    onCancel(cancelled)
} catch (error: Exception) {
    onFailure(error)
}
