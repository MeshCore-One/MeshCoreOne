package one.meshcore.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.backup.RegionSelection
import one.meshcore.contact.MAX_USABLE_NAME_BYTES
import one.meshcore.contact.utf8BytePrefix
import one.meshcore.map.LocationService
import one.meshcore.map.isAuthorized
import one.meshcore.meshcore.OtherParamsIntent
import one.meshcore.model.Uuid
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.stores.toDomain
import one.meshcore.rust.stores.toFfi
import one.meshcore.trace.RoutingHashWidth
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiRadioWrite
import uniffi.meshcore.AutoAddConfig
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import uniffi.mc1_app.OtherParamsIntent as RustOtherParamsIntent

suspend fun RustRuntimeHost.deviceGpsState(): DeviceGpsState {
    val state = execOp { rt, c -> rt.getDeviceGpsState(c) }
    return DeviceGpsState(isSupported = state.isSupported, isEnabled = state.isEnabled)
}

internal suspend fun RustRuntimeHost.execRadioWrite(write: FfiRadioWrite) = applyRadioWrite(write)

suspend fun SettingsService.setDeviceGpsEnabled(enabled: Boolean) {
    host.execOp(errorMapper = { it.toSettingsServiceError() }) { rt, c -> rt.setDeviceGpsEnabled(enabled, c) }
}

suspend fun SettingsService.repairTelemetryBaseGrants(): List<Uuid> =
    host.execOp(errorMapper = { it.toSettingsServiceError() }) { rt, c -> rt.repairTelemetryBaseGrants(c) }
        .map { it.toMc1Uuid() }

suspend fun SettingsService.setNodeName(name: String): String {
    val clamped = name.utf8BytePrefix(MAX_USABLE_NAME_BYTES)
    host.execRadioWrite(FfiRadioWrite.SetNodeName(clamped))
    return clamped
}

suspend fun SettingsService.setManualCoordinates(
    latitude: Double,
    longitude: Double,
    @Suppress("UNUSED_PARAMETER") verifyLogger: PersistentLogger? = logger,
) {
    host.execRadioWrite(FfiRadioWrite.SetLocation(latitude, longitude, manual = true))
}

suspend fun SettingsService.setLatitudeVerified(
    latitude: Double,
    @Suppress("UNUSED_PARAMETER") verifyLogger: PersistentLogger? = logger,
) {
    host.execRadioWrite(FfiRadioWrite.SetLocation(latitude = latitude, longitude = null, manual = true))
}

suspend fun SettingsService.setLongitudeVerified(
    longitude: Double,
    @Suppress("UNUSED_PARAMETER") verifyLogger: PersistentLogger? = logger,
) {
    host.execRadioWrite(FfiRadioWrite.SetLocation(latitude = null, longitude = longitude, manual = true))
}

internal suspend fun SettingsService.writeImportedCoordinates(latitude: Double, longitude: Double) {
    host.execRadioWrite(FfiRadioWrite.SetLocation(latitude, longitude, manual = false))
}

suspend fun SettingsService.writeAdvertisedCoordinates(latitude: Double, longitude: Double) {
    writeImportedCoordinates(latitude, longitude)
}

suspend fun SettingsService.refreshAutoAddConfig() {
    if (deviceRow()?.toNodesAutoAddSnapshot()?.supportsAutoAddConfig != true) return
    try {
        host.runAsyncOp { rt, c -> rt.getAutoAddConfig(c) }
    } catch (cancelled: FfiException.Cancelled) {
        throw CancellationException(cancelled.message, cancelled)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: FfiException) {
        return
    }
}

suspend fun SettingsService.refreshDefaultFloodScope() {
    if (radioSnapshot()?.supportsDefaultFloodScope != true) return
    try {
        host.runAsyncOp { rt, c -> rt.getDefaultFloodScope(c) }
    } catch (cancelled: FfiException.Cancelled) {
        throw CancellationException(cancelled.message, cancelled)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: FfiException) {
        return
    }
}

suspend fun SettingsService.applyDefaultFloodScope(name: String?) {
    val trimmed = name?.trim()?.takeIf { it.isNotEmpty() }?.utf8BytePrefix(MAX_USABLE_NAME_BYTES)
    host.execOp { rt, c -> rt.setDefaultFloodScope(trimmed, c) }
}

suspend fun SettingsService.setShareLocationPublicly(enabled: Boolean) =
    setAdvertLocationPolicy(AdvertLocationPolicy.fromSharePublicly(enabled))

suspend fun SettingsService.setAdvertLocationPolicy(policy: AdvertLocationPolicy) {
    applyRustOtherParams(OtherParamsIntent(advertisementLocationPolicy = policy.rawValue))
}

suspend fun SettingsService.setTelemetryModes(base: Int, location: Int, environment: Int) {
    applyRustOtherParams(
        OtherParamsIntent(
            telemetryModeBase = base,
            telemetryModeLocation = location,
            telemetryModeEnvironment = environment,
        ).normalized(),
    )
}

suspend fun SettingsService.setNamedOtherParams(intent: OtherParamsIntent) {
    val normalized = intent.normalized()
    if (!normalized.isEmpty) applyRustOtherParams(normalized)
}

suspend fun SettingsService.setMultiAcks(value: Int) {
    applyRustOtherParams(OtherParamsIntent(multiAcks = value))
}

suspend fun SettingsService.setPathHashMode(width: RoutingHashWidth): RoutingHashWidth =
    host.execOp { rt, c -> rt.setPathHashMode(width.toFfi(), c) }.toDomain()

suspend fun SettingsService.setPathHashMode(mode: Int) {
    val width = requireNotNull(RoutingHashWidth.fromWireMode(mode)) {
        "Unsupported routing hash mode: $mode"
    }
    setPathHashMode(width)
}

private suspend fun SettingsService.applyRustOtherParams(intent: OtherParamsIntent) {
    host.execRadioWrite(
        FfiRadioWrite.ApplyOtherParams(
            intent = RustOtherParamsIntent(
                manualAddContacts = intent.manualAddContacts,
                telemetryModeEnvironment = intent.telemetryModeEnvironment?.toUByte(),
                telemetryModeLocation = intent.telemetryModeLocation?.toUByte(),
                telemetryModeBase = intent.telemetryModeBase?.toUByte(),
                advertisementLocationPolicy = intent.advertisementLocationPolicy?.toUByte(),
                multiAcks = intent.multiAcks?.toUByte(),
            ),
        ),
    )
}

suspend fun SettingsService.applyNodesAutoAdd(draft: NodesAutoAddDraft) {
    val manualAdd = draft.manualAddContactsForWire()
    applyRustOtherParams(OtherParamsIntent(manualAddContacts = manualAdd))
    val existing = deviceRow() ?: return
    if (existing.toNodesAutoAddSnapshot().supportsAutoAddConfig) {
        host.execOp { rt, c ->
            rt.setAutoAddConfig(
                config = AutoAddConfig(
                    bitmask = draft.toAutoAddConfigBitmask().toUByte(),
                    maxHops = draft.autoAddMaxHops.toUByte(),
                ),
                clock = c,
            )
        }
        if (draft.overwriteOldest) onClearNodeStorageFull?.invoke()
    }
}

suspend fun SettingsService.setBlePin(pin: Long) {
    host.applyRadioWrite(FfiRadioWrite.SetDevicePin(pin.coerceIn(0L, UInt.MAX_VALUE.toLong()).toUInt()))
    reboot()
}

class PresetLocationSession {
    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _showOpenSettingsAlert = MutableStateFlow(false)
    val showOpenSettingsAlert: StateFlow<Boolean> = _showOpenSettingsAlert.asStateFlow()

    private val _isResolving = MutableStateFlow(false)
    val isResolving: StateFlow<Boolean> = _isResolving.asStateFlow()

    private val mutex = Mutex()

    fun clearError() {
        _errorMessage.value = null
    }

    fun dismissOpenSettingsAlert() {
        _showOpenSettingsAlert.value = false
    }

    suspend fun resolveOnAppear(host: PresetLocationHost) {
        val authorized = host.locationService.isAuthorized
        if (!PresetLocationPolicy.shouldResolveOnAppear(authorized, host.current()?.source)) return
        mutex.withLock { perform(PresetLocationPolicy.ResolveKind.APPEAR, host) }
    }

    suspend fun useMyLocation(host: PresetLocationHost) {
        mutex.withLock { perform(PresetLocationPolicy.ResolveKind.USER_INITIATED, host) }
    }

    private suspend fun perform(kind: PresetLocationPolicy.ResolveKind, host: PresetLocationHost) {
        _isResolving.value = true
        try {
            when (kind) {
                PresetLocationPolicy.ResolveKind.APPEAR -> runResolve(kind, host)
                PresetLocationPolicy.ResolveKind.USER_INITIATED -> runUserInitiatedResolve(host)
            }
        } finally {
            _isResolving.value = false
        }
    }

    private suspend fun runUserInitiatedResolve(host: PresetLocationHost) {
        when (PresetLocationPolicy.useMyLocationAction(host.locationService.authorizationStatus.value)) {
            PresetLocationPolicy.UseMyLocationAction.OPEN_SETTINGS -> _showOpenSettingsAlert.value = true
            PresetLocationPolicy.UseMyLocationAction.RESOLVE ->
                runResolve(PresetLocationPolicy.ResolveKind.USER_INITIATED, host)
            PresetLocationPolicy.UseMyLocationAction.WAIT_FOR_AUTHORIZATION -> waitForAuthorizationThenResolve(host)
        }
    }

    private suspend fun waitForAuthorizationThenResolve(host: PresetLocationHost) {
        try {
            host.locationService.requestCurrentLocation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
        when (PresetLocationPolicy.actionAfterAuthorizationWait(host.locationService.authorizationStatus.value)) {
            PresetLocationPolicy.AfterAuthorizationWait.RESOLVE ->
                runResolve(PresetLocationPolicy.ResolveKind.USER_INITIATED, host)
            PresetLocationPolicy.AfterAuthorizationWait.OPEN_SETTINGS -> _showOpenSettingsAlert.value = true
            PresetLocationPolicy.AfterAuthorizationWait.NONE -> Unit
        }
    }

    private suspend fun runResolve(kind: PresetLocationPolicy.ResolveKind, host: PresetLocationHost) {
        if (host.locationService.isRequestingLocation.value) waitForLocationSlot(host.locationService)
        if (host.locationService.isRequestingLocation.value) return
        val result = host.resolve()
        val current = host.current()
        val next = PresetLocationPolicy.committedSelection(current, result, kind)
        if (next != current) host.setSelection(next)
        if (result == null && PresetLocationPolicy.shouldPresentLookupMiss(kind, requestInProgress = false)) {
            _errorMessage.value = host.lookupMissMessage
        }
    }

    private suspend fun waitForLocationSlot(locationService: LocationService) {
        val deadline = TimeSource.Monotonic.markNow() + LOCATION_SLOT_WAIT
        while (locationService.isRequestingLocation.value && TimeSource.Monotonic.markNow() < deadline) {
            delay(LOCATION_SLOT_POLL)
        }
    }

    private companion object {
        val LOCATION_SLOT_WAIT: Duration = 10.seconds
        val LOCATION_SLOT_POLL: Duration = 50.milliseconds
    }
}

data class PresetLocationHost(
    val locationService: LocationService,
    val current: () -> RegionSelection?,
    val setSelection: (RegionSelection?) -> Unit,
    val resolve: suspend () -> RegionSelection?,
    val lookupMissMessage: String,
)
