package one.meshcore.session

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.battery.BatteryOcv
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.diagnosticName
import one.meshcore.connection.lastConnectedDeviceId
import one.meshcore.connection.lastConnectedDeviceName
import one.meshcore.di.AppClock
import one.meshcore.di.AppLifecycleHooks
import one.meshcore.di.IoDispatcher
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.stores.RustDeviceStore
import one.meshcore.settings.BatteryDiagnostics
import one.meshcore.settings.ConnectionDiagnostics
import one.meshcore.settings.DebugLogBuffer
import one.meshcore.settings.DebugLogExport
import one.meshcore.settings.DebugLogStore
import one.meshcore.settings.DeviceDiagnostics
import one.meshcore.settings.LogRedaction
import one.meshcore.settings.PlatformDiagnostics
import one.meshcore.settings.exportRetainedDebugLog
import one.meshcore.settings.setDebugLogCollection
import uniffi.mc1_ffi.diagnosticsLogSnapshot

private const val MV_PER_VOLT = 1000.0
private const val RUST_LOG_HEADER = "\n--- Rust Core Diagnostics ---\n"

@SingleIn(AppScope::class)
class DiagnosticsLogController internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val clock: AppClock,
    private val rustHostProvider: RustRuntimeHostProvider,
    private val deviceStore: RustDeviceStore,
    private val preferences: PreferencesStore,
    private val debugLogStore: DebugLogStore,
    private val debugLogBuffer: DebugLogBuffer,
    private val radioTransport: Lazy<AndroidRadioTransport>,
    private val appState: Lazy<AppSessionCoordinator>,
    private val platformDiagnostics: () -> PlatformDiagnostics,
    private val crashLogs: CrashLogBridge = CrashLogBridge.NoOp,
    private val readRustLogSnapshot: () -> List<String> = {
        runCatching { diagnosticsLogSnapshot() }.getOrDefault(emptyList())
    },
) {
    @Inject
    constructor(
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        clock: AppClock,
        rustHostProvider: RustRuntimeHostProvider,
        deviceStore: RustDeviceStore,
        preferences: PreferencesStore,
        debugLogStore: DebugLogStore,
        debugLogBuffer: DebugLogBuffer,
        radioTransport: Lazy<AndroidRadioTransport>,
        appState: Lazy<AppSessionCoordinator>,
        lifecycleHooks: Lazy<AppLifecycleHooks>,
        crashLogs: CrashLogBridge,
    ) : this(
        ioDispatcher = ioDispatcher,
        clock = clock,
        rustHostProvider = rustHostProvider,
        deviceStore = deviceStore,
        preferences = preferences,
        debugLogStore = debugLogStore,
        debugLogBuffer = debugLogBuffer,
        radioTransport = radioTransport,
        appState = appState,
        platformDiagnostics = { lifecycleHooks.value.platformDiagnostics() },
        crashLogs = crashLogs,
    )

    suspend fun onDeviceForgotten(deleteData: Boolean) {
        withContext(ioDispatcher) {
            crashLogs.deletePendingCrashFile()
            if (deleteData) {
                crashLogs.syncDebugLogCollectionMarker(DebugLogBuffer.isCollectionEnabled())
            }
        }
    }

    private suspend fun syncLogCollectionMarker(enabled: Boolean) {
        withContext(ioDispatcher) { crashLogs.syncDebugLogCollectionMarker(enabled) }
    }

    suspend fun enableDebugLogCollection(): Boolean = setDebugLogCollection(
        turnOn = true,
        preferences = preferences,
        onCollectionChanged = ::syncLogCollectionMarker,
    ) {
        debugLogStore.clearDebugLogEntries()
    }

    suspend fun disableDebugLogCollection() {
        setDebugLogCollection(
            turnOn = false,
            preferences = preferences,
            onCollectionChanged = ::syncLogCollectionMarker,
        ) {
            debugLogStore.clearDebugLogEntries()
            withContext(ioDispatcher) { crashLogs.deletePendingCrashFile() }
        }
    }

    suspend fun clearDebugLogs() {
        debugLogBuffer.clear()
        debugLogStore.clearDebugLogEntries()
        withContext(ioDispatcher) {
            crashLogs.deletePendingCrashFile()
            rustHostProvider.awaitHost().clearDiagnosticsLogRing()
        }
    }

    suspend fun hasPendingCrashLogs(): Boolean =
        withContext(ioDispatcher) { crashLogs.readPendingCrashLogs().isNotEmpty() }

    suspend fun exportDebugLogsText(): String {
        val pendingCrashes = withContext(ioDispatcher) { crashLogs.readPendingCrashLogs() }
        val rustLines = withContext(ioDispatcher) { readRustLogSnapshot() }
        val base = exportRetainedDebugLog(
            buffer = debugLogBuffer,
            store = debugLogStore,
            nowMillis = clock.nowEpochMillis(),
        ) { entries ->
            val merged = if (pendingCrashes.isEmpty()) {
                entries
            } else {
                (entries + pendingCrashes).distinctBy { it.id }.sortedBy { it.timestamp }
            }
            DebugLogExport.format(
                merged,
                connection = connectionDiagnostics(),
                device = deviceDiagnostics(),
                battery = batteryDiagnostics(),
                platform = platformDiagnostics(),
            )
        }
        return if (rustLines.isEmpty()) {
            base
        } else {
            buildString(base.length + rustLines.sumOf { it.length + 1 } + RUST_LOG_HEADER.length) {
                append(base)
                append(RUST_LOG_HEADER)
                for (line in rustLines) {
                    append(LogRedaction.redactText(line))
                    append('\n')
                }
            }
        }
    }

    private suspend fun connectionDiagnostics(): ConnectionDiagnostics {
        val transport = radioTransport.value
        val deviceId = preferences.lastConnectedDeviceId()
        return ConnectionDiagnostics(
            state = transport.state.value.diagnosticName(),
            intent = transport.connectionIntentSummary(),
            lastDisconnectDiagnostic = transport.lastDisconnectDiagnostic(),
            deviceName = preferences.lastConnectedDeviceName(),
            deviceId = deviceId?.value,
            lastConnectedEpochSeconds = deviceId?.let { deviceStore.fetchDeviceById(it)?.lastConnected },
            bleSummary = transport.bleDiagnosticsSummary(),
        )
    }

    private suspend fun deviceDiagnostics(): DeviceDiagnostics? {
        val deviceId = preferences.lastConnectedDeviceId() ?: return null
        val row = deviceStore.fetchDeviceById(deviceId) ?: return null
        return DeviceDiagnostics(
            isConnected = radioTransport.value.state.value.isLinkUp,
            name = row.nodeName,
            firmwareVersionString = row.firmwareVersionString,
            firmwareVersion = row.firmwareVersion,
            manufacturerName = row.manufacturerName,
            buildDate = row.buildDate,
            frequencyKHz = row.frequency,
            bandwidthHz = row.bandwidth,
            spreadingFactor = row.spreadingFactor,
            codingRate = row.codingRate,
            txPower = row.txPower,
            maxTxPower = row.maxTxPower,
            maxContacts = row.maxContacts,
            maxChannels = row.maxChannels,
            manualAddContacts = row.manualAddContacts,
            multiAcks = row.multiAcks,
        )
    }

    private suspend fun batteryDiagnostics(): BatteryDiagnostics? {
        val info = appState.value.battery.value ?: return null
        val deviceId = preferences.lastConnectedDeviceId()
        val row = deviceId?.let { deviceStore.fetchDeviceById(it) }
        val ocv = if (row != null) {
            BatteryOcv.activeArray(row.ocvPreset, row.customOCVArrayString)
        } else {
            appState.value.batteryOcvArray.value
        }
        return BatteryDiagnostics(
            percentage = BatteryOcv.percentage(info, ocv),
            voltage = info.level / MV_PER_VOLT,
            millivolts = info.level,
        )
    }
}
