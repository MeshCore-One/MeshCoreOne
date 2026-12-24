package one.meshcore.settings

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.RegionSelection
import one.meshcore.battery.OcvEditorState
import one.meshcore.connection.ConnectionSettingsSnapshot
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.lastConnectedDeviceId
import one.meshcore.connection.rebootWithExpectedDisconnect
import one.meshcore.di.AppCoroutineScope
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.model.Uuid
import one.meshcore.navigation.SettingsDestination
import one.meshcore.prefs.ObservedPref
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.rust.toMeshBridgeException
import uniffi.mc1_app.OpError
import uniffi.mc1_app.RadioWiFiStatus
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiRadioWrite

internal fun FfiException.toSettingsServiceError(): Exception = when (this) {
    is FfiException.Cancelled -> CancellationException("Settings operation cancelled", this)
    is FfiException.DeviceLocked -> SettingsServiceError.DeviceLocked()
    is FfiException.InvalidState -> SettingsServiceError.InvalidResponse()
    is FfiException.Op -> error.toSettingsServiceError()
    else -> SettingsServiceError.SessionError(toMeshBridgeException())
}

private fun OpError.toSettingsServiceError(): Exception = when (this) {
    OpError.Cancelled -> CancellationException("Settings operation cancelled")
    OpError.InvalidResponse -> SettingsServiceError.InvalidResponse()
    is OpError.RadioCliRejected -> SettingsServiceError.RadioCliRejected(v1)
    OpError.PowerOffUnsupported -> SettingsServiceError.PowerOffUnsupported()
    OpError.DeviceLocked -> SettingsServiceError.DeviceLocked()
    else -> SettingsServiceError.SessionError(toMeshBridgeException())
}

private fun FfiException.toRebootException(): Exception = when (this) {
    is FfiException.Cancelled -> CancellationException("Settings operation cancelled", this)
    is FfiException.NotConnected,
    is FfiException.Closed,
    is FfiException.ChannelDataUnsupported,
    is FfiException.MessageTooLong,
    is FfiException.Io,
    -> toMeshBridgeException()
    is FfiException.Op -> error.toRebootException()
    else -> toSettingsServiceError()
}

private fun OpError.toRebootException(): Exception = when (this) {
    OpError.Cancelled -> CancellationException("Settings operation cancelled")
    OpError.NotConnected,
    OpError.ConnectionLost,
    OpError.Timeout,
    OpError.FeatureDisabled,
    OpError.WriteRejected,
    OpError.WriteFailed,
    is OpError.DeviceError,
    is OpError.DataTooLarge,
    is OpError.Preempted,
    OpError.ParseError,
    -> toMeshBridgeException()
    else -> toSettingsServiceError()
}

private class RustRadioWifiCommandExecutor(
    private val host: RustRuntimeHost,
    private val radioIdProvider: () -> Uuid?,
    private val stateStore: RadioWifiStateStore?,
) : RadioWifiCommandExecutor {
    override val rebootPending: Boolean get() = stateStore?.isEngineRebootPending(radioIdProvider()) ?: false

    override suspend fun readStatus(): RadioWifiStatus =
        when (val s = host.execOp(FfiException::toSettingsServiceError) { rt, c -> rt.readRadioWifiStatus(c) }) {
            RadioWiFiStatus.Unavailable -> RadioWifiStatus.Unavailable
            is RadioWiFiStatus.Supported -> RadioWifiStatus.Supported(
                s.enabled,
                s.networkName,
                s.associated,
                s.ipAddress,
            )
        }

    override suspend fun readCredentials(): RadioWifiCredentials {
        val creds = host.execOp(FfiException::toSettingsServiceError) { rt, c -> rt.readRadioWifiCredentials(c) }
        return RadioWifiCredentials(creds.ssid, creds.password)
    }

    override suspend fun saveCredentials(ssid: String?, password: String?) {
        host.execOp(FfiException::toSettingsServiceError) { rt, c ->
            rt.applyRadioWrite(FfiRadioWrite.SaveWiFiCredentials(ssid, password?.encodeToByteArray()), c)
        }
    }

    override suspend fun setEnabled(enabled: Boolean) {
        host.execOp(FfiException::toSettingsServiceError) { rt, c ->
            rt.applyRadioWrite(FfiRadioWrite.SetWiFiEnabled(enabled), c)
        }
    }

    override suspend fun clear() {
        host.execOp(FfiException::toSettingsServiceError) { rt, c -> rt.applyRadioWrite(FfiRadioWrite.ClearWiFi, c) }
    }

    override suspend fun reboot() {
        try {
            rebootWithExpectedDisconnect {
                host.execOp(FfiException::toRebootException) { rt, c -> rt.applyRadioWrite(FfiRadioWrite.Reboot, c) }
            }
        } catch (error: MeshBridgeException) {
            throw SettingsServiceError.SessionError(error)
        }
    }
}

class SettingsService(
    private val firmwareVersionProvider: () -> Int,
    val engine: RustRuntimeHost,
    internal val radioIdProvider: () -> Uuid? = { null },
    internal val preferences: PreferencesStore? = null,
    internal val logger: PersistentLogger? = null,
    internal val onClearNodeStorageFull: (suspend () -> Unit)? = null,
    private val rebootRadio: suspend () -> Unit = {},
    internal val rustDeviceStore: RustDeviceStore? = null,
    internal val radioWifiStateStore: RadioWifiStateStore? = null,
) {
    constructor(
        firmwareVersion: Int,
        engine: RustRuntimeHost,
        radioIdProvider: () -> Uuid? = { null },
        preferences: PreferencesStore? = null,
        logger: PersistentLogger? = null,
        onClearNodeStorageFull: (suspend () -> Unit)? = null,
        rebootRadio: suspend () -> Unit = {},
        rustDeviceStore: RustDeviceStore? = null,
        radioWifiStateStore: RadioWifiStateStore? = null,
    ) : this(
        firmwareVersionProvider = { firmwareVersion },
        engine = engine,
        radioIdProvider = radioIdProvider,
        preferences = preferences,
        logger = logger,
        onClearNodeStorageFull = onClearNodeStorageFull,
        rebootRadio = rebootRadio,
        rustDeviceStore = rustDeviceStore,
        radioWifiStateStore = radioWifiStateStore,
    )

    constructor(
        firmwareVersion: Int,
        engine: RustRuntimeHost,
        rebootRadio: suspend () -> Unit,
    ) : this(
        firmwareVersion = firmwareVersion,
        engine = engine,
        radioIdProvider = { null },
        rebootRadio = rebootRadio,
    )
    internal val host: RustRuntimeHost get() = engine

    val supportsRadioCli: Boolean get() = firmwareVersionProvider() >= RADIO_CLI_FIRMWARE_VERSION
    val radioWifi: RadioWifiCommandExecutor =
        RustRadioWifiCommandExecutor(engine, radioIdProvider, radioWifiStateStore)
    val radioWifiRebootPending: Boolean get() = radioWifi.rebootPending

    suspend fun runCliCommand(command: String): String = sendRadioCli(command)

    suspend fun reboot() = try {
        rebootWithExpectedDisconnect(rebootRadio)
    } catch (error: MeshBridgeException) {
        throw SettingsServiceError.SessionError(error)
    }

    suspend fun powerOff() {
        try {
            host.applyRadioWrite(FfiRadioWrite.PowerOff)
        } catch (error: MeshBridgeException) {
            when (error.code) {
                BridgeErrorCode.CONNECTION_LOST -> Unit
                BridgeErrorCode.FEATURE_DISABLED -> throw SettingsServiceError.PowerOffUnsupported()
                else -> throw SettingsServiceError.SessionError(error)
            }
        }
    }

    private suspend fun sendRadioCli(command: String): String = try {
        host.execOp { rt, c -> rt.runRadioCliCommand(command, c) }
    } catch (error: MeshBridgeException) {
        throw SettingsServiceError.SessionError(error)
    }

    internal suspend fun deviceRow(): DeviceDto? {
        val store = rustDeviceStore ?: return null
        radioIdProvider()?.let { radioId ->
            store.fetchDeviceByRadioId(radioId)?.let { return it }
        }
        preferences?.lastConnectedDeviceId()?.let { deviceId ->
            store.fetchDeviceById(deviceId)?.let { return it }
        }
        return null
    }

    suspend fun radioSnapshot(): RadioDeviceSnapshot? = deviceRow()?.toRadioDeviceSnapshot()

    suspend fun nodesAutoAddSnapshot(): NodesAutoAddSnapshot? = deviceRow()?.toNodesAutoAddSnapshot()

    suspend fun deviceOtherParamsSnapshot(): DeviceOtherParamsSnapshot? = deviceRow()?.toDeviceOtherParamsSnapshot()

    suspend fun locationSettingsSnapshot(): LocationSettingsSnapshot? = deviceRow()?.toLocationSettingsSnapshot()

    internal companion object {
        const val RADIO_CLI_FIRMWARE_VERSION = 14
        const val KHZ_PER_MHZ = 1000.0
        const val HZ_PER_KHZ = 1000.0
        const val PATH_HASH_MODE_MIN_FIRMWARE_VERSION = 10
    }
}

internal fun DeviceDto.toRadioDeviceSnapshot(): RadioDeviceSnapshot {
    val appliedId = RadioPresets.retainedAppliedPresetID(
        rf = RadioPresets.RadioPresetRf(
            frequencyKHz = frequency,
            bandwidthHz = bandwidth,
            spreadingFactor = spreadingFactor,
            codingRate = codingRate,
        ),
        preferredID = appliedRadioPresetID,
        clientRepeat = clientRepeat,
    )
    return RadioDeviceSnapshot(
        frequencyKHz = frequency,
        bandwidthHz = bandwidth,
        spreadingFactor = spreadingFactor,
        codingRate = codingRate,
        txPower = txPower,
        maxTxPower = maxTxPower,
        firmwareVersion = firmwareVersion,
        firmwareVersionString = firmwareVersionString,
        manufacturerName = manufacturerName,
        buildDate = buildDate,
        maxContacts = maxContacts,
        maxChannels = maxChannels,
        clientRepeat = clientRepeat,
        preRepeatFrequencyKHz = preRepeatFrequency,
        appliedRadioPresetID = appliedId,
    )
}

internal fun DeviceDto.toNodesAutoAddSnapshot(): NodesAutoAddSnapshot = NodesAutoAddSnapshot(
    manualAddContacts = manualAddContacts,
    autoAddConfig = autoAddConfig,
    autoAddMaxHops = autoAddMaxHops,
    firmwareVersionString = firmwareVersionString,
    firmwareVersion = firmwareVersion,
)

internal fun DeviceDto.toDeviceOtherParamsSnapshot(): DeviceOtherParamsSnapshot = DeviceOtherParamsSnapshot(
    telemetryModeBase = telemetryModeBase,
    telemetryModeLocation = telemetryModeLoc,
    telemetryModeEnvironment = telemetryModeEnv,
    multiAcks = multiAcks,
    pathHashMode = pathHashMode,
    firmwareVersion = firmwareVersion,
)

internal fun DeviceDto.toLocationSettingsSnapshot(): LocationSettingsSnapshot = LocationSettingsSnapshot(
    latitude = latitude,
    longitude = longitude,
    advertLocationPolicyRaw = advertLocationPolicy,
)

data class ManualCoordinateReconciliation(val disableAutoUpdate: Boolean, val demoteAdvertPolicy: Boolean)

fun manualCoordinateReconciliation(
    autoUpdateLocation: Boolean,
    gpsSource: GpsSource,
    advertLocationPolicyRaw: Int,
): ManualCoordinateReconciliation = ManualCoordinateReconciliation(
    disableAutoUpdate = autoUpdateLocation && gpsSource == GpsSource.DEVICE,
    demoteAdvertPolicy = advertLocationPolicyRaw == AdvertLocationPolicy.SHARE.rawValue,
)

fun shouldBlockPhoneGpsPreference(wantsPhoneGps: Boolean, locationDenied: Boolean): Boolean =
    wantsPhoneGps && locationDenied

@Inject
@SingleIn(AppScope::class)
class ChatDisplayPreferencesStore(
    private val preferences: PreferencesStore,
    @param:AppCoroutineScope private val scope: CoroutineScope,
) : ChatPreviewPreferences {
    private val _state = MutableStateFlow(ChatDisplayPreferences())
    val state: StateFlow<ChatDisplayPreferences> = _state.asStateFlow()

    private val incomingPath = field(
        PersistenceKeys.SHOW_INCOMING_PATH,
        PersistenceKeys.DEFAULT_SHOW_INCOMING_PATH,
    ) { s, v -> s.copy(showIncomingPath = v) }
    private val incomingHops = field(
        PersistenceKeys.SHOW_INCOMING_HOP_COUNT,
        PersistenceKeys.DEFAULT_SHOW_INCOMING_HOP_COUNT,
    ) { s, v -> s.copy(showIncomingHopCount = v) }
    private val incomingRegion = field(
        PersistenceKeys.SHOW_INCOMING_REGION,
        PersistenceKeys.DEFAULT_SHOW_INCOMING_REGION,
    ) { s, v -> s.copy(showIncomingRegion = v) }
    private val incomingHeardCount = field(
        PersistenceKeys.SHOW_INCOMING_HEARD_COUNT,
        PersistenceKeys.DEFAULT_SHOW_INCOMING_HEARD_COUNT,
    ) { s, v -> s.copy(showIncomingHeardCount = v) }
    private val incomingSendTime = field(
        PersistenceKeys.SHOW_INCOMING_SEND_TIME,
        PersistenceKeys.DEFAULT_SHOW_INCOMING_SEND_TIME,
    ) { s, v -> s.copy(showIncomingSendTime = v) }
    private val replyWithQuote = field(
        PersistenceKeys.REPLY_WITH_QUOTE,
        PersistenceKeys.DEFAULT_REPLY_WITH_QUOTE,
    ) { s, v -> s.copy(replyWithQuote = v) }
    private val linkPreviews = field(
        PersistenceKeys.LINK_PREVIEWS_ENABLED,
        PersistenceKeys.DEFAULT_LINK_PREVIEWS_ENABLED,
    ) { s, v -> s.copy(linkPreviewsEnabled = v) }
    private val autoResolveDm = field(
        LinkPreviewScope.AUTO_RESOLVE_DM_KEY,
        LinkPreviewScope.DEFAULT_AUTO_RESOLVE_DM,
    ) { s, v -> s.copy(linkPreviewsAutoResolveDM = v) }
    private val autoResolveChannels = field(
        LinkPreviewScope.AUTO_RESOLVE_CHANNELS_KEY,
        LinkPreviewScope.DEFAULT_AUTO_RESOLVE_CHANNELS,
    ) { s, v -> s.copy(linkPreviewsAutoResolveChannels = v) }
    private val autoPlayGifs = field(
        PersistenceKeys.AUTO_PLAY_GIFS,
        PersistenceKeys.DEFAULT_AUTO_PLAY_GIFS,
    ) { s, v -> s.copy(autoPlayGIFs = v) }
    private val mapThumbnails = field(
        PersistenceKeys.SHOW_MAP_PREVIEW_THUMBNAILS,
        PersistenceKeys.DEFAULT_SHOW_MAP_PREVIEW_THUMBNAILS,
    ) { s, v -> s.copy(showMapPreviewThumbnails = v) }
    private val pixelPaintGrid = field(
        PersistenceKeys.PIXEL_PAINT_SHOWS_GRID,
        PersistenceKeys.DEFAULT_PIXEL_PAINT_SHOWS_GRID,
    ) { s, v -> s.copy(pixelPaintShowsGrid = v) }

    private fun field(
        key: String,
        default: Boolean,
        apply: (ChatDisplayPreferences, Boolean) -> ChatDisplayPreferences,
    ): ObservedPref<Boolean> = ObservedPref(
        initial = default,
        scope = scope,
        flow = preferences.observeBoolean(key).map { it ?: default },
        onChanged = { value -> _state.update { apply(it, value) } },
        write = { preferences.putBoolean(key, it) },
    )

    fun setShowIncomingPath(value: Boolean) = incomingPath.set(value)

    fun setShowIncomingHopCount(value: Boolean) = incomingHops.set(value)

    fun setShowIncomingRegion(value: Boolean) = incomingRegion.set(value)

    fun setShowIncomingHeardCount(value: Boolean) = incomingHeardCount.set(value)

    fun setShowIncomingSendTime(value: Boolean) = incomingSendTime.set(value)

    fun setReplyWithQuote(value: Boolean) = replyWithQuote.set(value)

    override fun setLinkPreviewsEnabled(value: Boolean) = linkPreviews.set(value)

    override fun setLinkPreviewsAutoResolveDM(value: Boolean) = autoResolveDm.set(value)

    override fun setLinkPreviewsAutoResolveChannels(value: Boolean) = autoResolveChannels.set(value)

    override fun setAutoPlayGIFs(value: Boolean) = autoPlayGifs.set(value)

    override fun setShowMapPreviewThumbnails(value: Boolean) = mapThumbnails.set(value)

    fun setPixelPaintShowsGrid(value: Boolean) = pixelPaintGrid.set(value)
}

interface ChatPreviewPreferences {
    fun setLinkPreviewsEnabled(value: Boolean)

    fun setLinkPreviewsAutoResolveDM(value: Boolean)

    fun setLinkPreviewsAutoResolveChannels(value: Boolean)

    fun setAutoPlayGIFs(value: Boolean)

    fun setShowMapPreviewThumbnails(value: Boolean)
}

suspend fun PreferencesStore.setLinkPreviewsEnabled(value: Boolean) =
    putBoolean(PersistenceKeys.LINK_PREVIEWS_ENABLED, value)

suspend fun PreferencesStore.setLinkPreviewsAutoResolveDM(value: Boolean) =
    putBoolean(LinkPreviewScope.AUTO_RESOLVE_DM_KEY, value)

suspend fun PreferencesStore.setLinkPreviewsAutoResolveChannels(value: Boolean) =
    putBoolean(LinkPreviewScope.AUTO_RESOLVE_CHANNELS_KEY, value)

suspend fun PreferencesStore.setAutoPlayGIFs(value: Boolean) = putBoolean(PersistenceKeys.AUTO_PLAY_GIFS, value)

suspend fun PreferencesStore.setShowMapPreviewThumbnails(value: Boolean) =
    putBoolean(PersistenceKeys.SHOW_MAP_PREVIEW_THUMBNAILS, value)

suspend fun PreferencesStore.setPixelPaintShowsGrid(value: Boolean) =
    putBoolean(PersistenceKeys.PIXEL_PAINT_SHOWS_GRID, value)

const val DEMO_MODE_UNLOCK_TAP_COUNT = 3

@Inject
@SingleIn(AppScope::class)
class DemoModeStore(private val preferences: PreferencesStore, @AppCoroutineScope scope: CoroutineScope) {
    private val unlockedPref = boolPref(scope, PersistenceKeys.IS_DEMO_MODE_UNLOCKED)
    val isUnlocked: StateFlow<Boolean> = unlockedPref.state

    private val enabledPref = boolPref(scope, PersistenceKeys.IS_DEMO_MODE_ENABLED)
    val isEnabled: StateFlow<Boolean> = enabledPref.state

    private val screenshotPref = boolPref(scope, PersistenceKeys.IS_SCREENSHOT_MODE_ENABLED)
    val isScreenshotModeEnabled: StateFlow<Boolean> = screenshotPref.state

    private var unlockTapCount = 0

    private fun boolPref(scope: CoroutineScope, key: String): ObservedPref<Boolean> = ObservedPref(
        initial = false,
        scope = scope,
        flow = preferences.observeBoolean(key).map { it == true },
        write = { preferences.putBoolean(key, it) },
    )

    fun setEnabled(enabled: Boolean) {
        if (!isUnlocked.value && enabled) return
        enabledPref.set(enabled)
    }

    fun setScreenshotModeEnabled(enabled: Boolean) {
        if (!isUnlocked.value && enabled) return
        screenshotPref.set(enabled)
    }

    fun registerUnlockTap(): Boolean {
        if (isUnlocked.value) return false
        unlockTapCount += 1
        if (unlockTapCount < DEMO_MODE_UNLOCK_TAP_COUNT) return false
        unlockTapCount = 0
        unlock()
        return true
    }

    fun unlock() {
        unlockedPref.set(true)
        enabledPref.set(true)
    }

    fun resetUnlockTaps() {
        unlockTapCount = 0
    }
}

suspend fun exportRetainedDebugLog(
    buffer: DebugLogBuffer,
    store: DebugLogStore,
    nowMillis: Long,
    format: suspend (List<DebugLogEntryDto>) -> String,
): String {
    buffer.flush()
    val cutoff = nowMillis - DebugLogRetention.WINDOW_MS
    store.pruneDebugLogEntries(olderThanMillis = cutoff, keepCount = DebugLogRetention.MAX_ENTRIES)
    return format(store.fetchDebugLogEntries(since = cutoff, limit = DebugLogRetention.MAX_ENTRIES))
}

data class SetRadioArgs(
    val frequencyMHz: Double,
    val bandwidthKHz: Double,
    val spreadingFactor: Int,
    val codingRate: Int,
)

data class DeviceSettingsSnapshots(
    val radio: RadioDeviceSnapshot? = null,
    val location: LocationSettingsSnapshot? = null,
    val connection: ConnectionSettingsSnapshot? = null,
    val nodesAutoAdd: NodesAutoAddSnapshot? = null,
    val otherParams: DeviceOtherParamsSnapshot? = null,
    val ocv: OcvEditorState? = null,
    val region: RegionSelection? = null,
)

data class SettingsHubSnapshot(
    val device: DeviceSettingsSnapshots = DeviceSettingsSnapshots(),
    val staleCleanupThresholdDays: Int = 0,
    val lastStaleCleanupSeconds: Long = 0L,
    val defaultFloodScopeName: String? = null,
)

fun canRunSettingsStartupReads(state: RadioConnectionState): Boolean = state.isReady

fun settingsDestinationReadsRadio(destination: SettingsDestination?): Boolean = when (destination) {
    SettingsDestination.Device.Radio,
    SettingsDestination.Device.Advanced,
    SettingsDestination.Device.Location,
    SettingsDestination.Device.Telemetry,
    is SettingsDestination.Device.TelemetrySharing,
    -> true
    else -> false
}
