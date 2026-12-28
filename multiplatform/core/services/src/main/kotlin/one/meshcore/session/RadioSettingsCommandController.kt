package one.meshcore.session

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import one.meshcore.backup.ConnectionMethod
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.RegionSelection
import one.meshcore.battery.BatteryOcv
import one.meshcore.battery.OCVPreset
import one.meshcore.channel.RegionDiscoverUiResult
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.DisconnectReason
import one.meshcore.connection.TransportType
import one.meshcore.connection.lastConnectedDeviceId
import one.meshcore.di.AppClock
import one.meshcore.di.AppLoggers
import one.meshcore.di.AppRuntimeChannels
import one.meshcore.map.Geocoder
import one.meshcore.map.LocationService
import one.meshcore.map.RegionResolver
import one.meshcore.map.RegionalAreas
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.model.Uuid
import one.meshcore.navigation.SendAdvertShortcutOutcome
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.settings.DebugLogBuffer
import one.meshcore.settings.DebugLogEntryDto
import one.meshcore.settings.DebugLogLevel
import one.meshcore.settings.DebugLogSource
import one.meshcore.settings.DeviceLocationPreferences
import one.meshcore.settings.PersistentLogger
import one.meshcore.settings.SelfAdvertRadio
import one.meshcore.settings.SelfAdvertSender
import one.meshcore.settings.SettingsService
import one.meshcore.settings.SettingsServiceError
import one.meshcore.settings.applyDefaultFloodScope
import one.meshcore.settings.disableClientRepeat
import one.meshcore.settings.enableClientRepeat
import one.meshcore.settings.refreshAutoAddConfig
import one.meshcore.settings.refreshDefaultFloodScope
import one.meshcore.settings.refreshDeviceSettings
import one.meshcore.settings.setNodeName
import one.meshcore.settings.toLocationSettingsSnapshot
import one.meshcore.settings.writeAdvertisedCoordinates
import one.meshcore.suspendRunCatchingException
import one.meshcore.transport.TcpTransportException
import uniffi.mc1_app.RegionDiscoveryOutcome
import uniffi.mc1_ffi.FfiException
import kotlin.random.Random
import kotlin.random.nextUInt

@Inject
@SingleIn(AppScope::class)
class RadioSettingsCommandController(
    private val clock: AppClock,
    private val deviceStore: RustDeviceStore,
    private val preferences: PreferencesStore,
    private val locationService: LocationService,
    private val locationPreferences: DeviceLocationPreferences,
    private val geocoder: Geocoder,
    private val channels: AppRuntimeChannels,
    private val radioTransport: Lazy<AndroidRadioTransport>,
    appLoggers: AppLoggers,
) {
    private val connectionLogger = appLoggers.connectionLogger
    val settingsLogger = appLoggers.settingsLogger
    private val regionResolver = RegionResolver(
        location = locationService,
        geocoder = geocoder,
        regionalAreas = RegionalAreas,
    )
    private val selfAdvertSender = SelfAdvertSender(
        preferences = locationPreferences,
        locationService = { locationService },
        onRefreshFailure = { failure ->
            DebugLogBuffer.record(
                DebugLogEntryDto.of(
                    id = Uuid.random(),
                    timestamp = clock.nowEpochMillis(),
                    level = DebugLogLevel.WARNING,
                    source = DebugLogSource(PersistentLogger.DEFAULT_SUBSYSTEM, "Advert"),
                    message = "Failed to update location from GPS: ${failure.message ?: failure}",
                ),
            )
        },
    )

    fun requireSettingsService(): SettingsService = radioTransport.value.services?.settingsService
        ?: throw SettingsServiceError.SessionError(
            MeshBridgeException(BridgeErrorCode.NOT_CONNECTED, "No radio connected"),
        )

    fun requireRustHost(): RustRuntimeHost = radioTransport.value.services?.host
        ?: throw SettingsServiceError.SessionError(
            MeshBridgeException(BridgeErrorCode.NOT_CONNECTED, "No radio connected"),
        )

    private suspend fun lastConnectedDevice(): DeviceDto? {
        radioTransport.value.radioId?.let { deviceStore.fetchDeviceByRadioId(it)?.let { d -> return d } }
        return preferences.lastConnectedDeviceId()?.let { deviceStore.fetchDeviceById(it) }
    }

    suspend fun runRegionDiscoveryForChannelInfo(): RegionDiscoverUiResult {
        val owner = radioTransport.value.services ?: return RegionDiscoverUiResult.SendFailed
        return discoverRegions(owner)
    }

    suspend fun runRegionDiscoveryForAdvanced(): RegionDiscoverUiResult =
        discoverAndAddKnownRegions { owner -> discoverRegions(owner) }

    suspend fun discoverAndAddKnownRegions(
        onAfterPersist: suspend () -> Unit = {},
        discover: suspend (RustHostServices) -> RegionDiscoverUiResult,
    ): RegionDiscoverUiResult {
        val transport = radioTransport.value
        val owner = transport.services ?: return RegionDiscoverUiResult.SendFailed
        val radioId = transport.radioId ?: return RegionDiscoverUiResult.SendFailed
        val startGen = transport.sessionGeneration
        val caller = currentCoroutineContext()
        fun requireOwner() {
            caller.ensureActive()
            val changed = transport.sessionGeneration != startGen ||
                transport.radioId != radioId
            if (changed) {
                throw CancellationException("Radio changed during region discovery")
            }
        }
        requireOwner()
        val result = discover(owner)
        requireOwner()
        if (result !is RegionDiscoverUiResult.Completed || result.newRegions.isEmpty()) return result

        for (region in result.newRegions) {
            deviceStore.addKnownRegion(radioId, region)
        }
        onAfterPersist()
        requireOwner()
        return result
    }

    private suspend fun discoverRegions(owner: RustHostServices): RegionDiscoverUiResult {
        val host = owner.host
        val knownRegions = channels.connectedKnownRegions.value
        val tag = Random.nextUInt(1u..UInt.MAX_VALUE)
        val outcome = try {
            host.runAsyncOp { rt, c -> rt.discoverRegions(knownRegions, tag, c) }
        } catch (_: FfiException) {
            return RegionDiscoverUiResult.SendFailed
        }
        return when (outcome) {
            RegionDiscoveryOutcome.SendFailed,
            RegionDiscoveryOutcome.NotConnected,
            RegionDiscoveryOutcome.Busy,
            -> RegionDiscoverUiResult.SendFailed
            RegionDiscoveryOutcome.QueryFailed,
            RegionDiscoveryOutcome.RateLimited,
            -> RegionDiscoverUiResult.ErrorLoading
            RegionDiscoveryOutcome.NoRepeatersResponded -> RegionDiscoverUiResult.NoRepeaters
            RegionDiscoveryOutcome.Cancelled -> throw CancellationException("Region discovery cancelled")
            is RegionDiscoveryOutcome.Completed -> RegionDiscoverUiResult.Completed(
                newRegions = outcome.newRegions,
                allTableFull = outcome.allRepeatersTableFull,
            )
        }
    }

    private suspend fun persistAfterAck(failPrefix: String, persist: suspend () -> Unit) {
        suspendRunCatchingException { persist() }
            .onFailure { connectionLogger.error("$failPrefix: ${it.message ?: it}") }
    }

    suspend fun refreshDeviceSettings() {
        requireSettingsService().refreshDeviceSettings()
        radioTransport.value.services?.settingsService?.refreshAutoAddConfig()
        radioTransport.value.services?.settingsService?.refreshDefaultFloodScope()
    }

    suspend fun applyDefaultFloodScope(name: String?) {
        requireSettingsService().applyDefaultFloodScope(name)
    }

    suspend fun addKnownRegion(region: String) {
        val radioId = radioTransport.value.radioId ?: return
        persistAfterAck("Failed to add known region") { deviceStore.addKnownRegion(radioId, region) }
    }

    suspend fun removeKnownRegion(region: String) {
        val transport = radioTransport.value
        val radioId = transport.radioId ?: return
        val startGen = transport.sessionGeneration
        val wasDefault = channels.connectedDefaultFloodScopeName.value == region
        persistAfterAck("Failed to remove known region") { deviceStore.removeKnownRegion(radioId, region) }
        if (transport.sessionGeneration != startGen || transport.radioId != radioId) return
        if (wasDefault) {
            persistAfterAck("Failed to clear default flood scope after region removal") {
                applyDefaultFloodScope(null)
            }
        }
    }

    suspend fun resolveRegion(): RegionSelection? {
        locationService.refreshAuthorization()
        return regionResolver.resolve()
    }

    suspend fun enableClientRepeat() = requireSettingsService().enableClientRepeat()

    suspend fun disableClientRepeat() = requireSettingsService().disableClientRepeat()

    suspend fun setNodeName(name: String) = requireSettingsService().setNodeName(name)

    suspend fun updateWifiEndpoint(host: String, port: Int) {
        val trimmed = host.trim()
        if (trimmed.isEmpty()) throw TcpTransportException.InvalidHost()
        val existing = lastConnectedDevice() ?: error("No device row")
        val previous = existing.connectionMethods.filterIsInstance<ConnectionMethod.WiFi>().firstOrNull()
        persistAfterAck("Failed to persist WiFi endpoint") {
            deviceStore.updateWifiEndpoint(existing.id, trimmed, port, previous?.displayName)
        }
        val transport = radioTransport.value
        if (transport.currentTransportType != TransportType.WIFI || !transport.state.value.isLinkUp) return
        transport.disconnect(DisconnectReason.WIFI_ADDRESS_CHANGE)
        transport.connectWifi(trimmed, port, forceFullSync = true)
    }

    suspend fun updateDeviceOcv(preset: OCVPreset, values: List<Int>) {
        val deviceId = (lastConnectedDevice() ?: error("No device row")).id
        val customArray = if (preset == OCVPreset.CUSTOM) BatteryOcv.encodeCustomArray(values) else null
        deviceStore.updateOcvSettings(deviceId, preset.rawValue, customArray)
    }

    suspend fun sendSelfAdvert(flood: Boolean, allowLocationPrompt: Boolean): SendAdvertShortcutOutcome {
        val transport = radioTransport.value
        val host = transport.services?.host ?: return SendAdvertShortcutOutcome.NotConnected
        val radio: SelfAdvertRadio = SessionSelfAdvertRadio(
            engine = host,
            resolveRadioId = { transport.radioId?.value },
            readLocationSettings = { lastConnectedDevice()?.toLocationSettingsSnapshot() },
            saveCoordinates = { latitude, longitude ->
                requireSettingsService().writeAdvertisedCoordinates(latitude, longitude)
            },
        )
        return runSelfAdvertSend(
            send = { selfAdvertSender.send(radio, flood, allowLocationPrompt) },
            logWarning = settingsLogger::warning,
        )
    }
}
