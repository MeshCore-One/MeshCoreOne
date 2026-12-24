package one.meshcore.transport.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.connection.BleAvailability
import one.meshcore.connection.BleScanController
import one.meshcore.connection.RSSI_EXPIRY_TICK_MS
import one.meshcore.connection.RssiScanTracker
import one.meshcore.connection.ScannedDevice
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class AndroidBleScanController internal constructor(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scanPermissionGranted: () -> Boolean,
    private val adapterEnabled: () -> Boolean,
    private val observeAdapterState: (onChanged: () -> Unit) -> AutoCloseable,
    options: Options = Options(),
    private val locationServicesEnabled: () -> Boolean = { true },
    private val connectPermissionGranted: () -> Boolean = { false },
    private val bluetoothManagerProvider: () -> BluetoothManager? = { null },
) : BleScanController {
    private val onStartingScan = options.onStartingScan
    private val scanRestartDelay = options.scanRestartDelay
    private val nowMillis = options.nowMillis
    private val startSystemScan = options.startSystemScan

    constructor(
        scope: CoroutineScope,
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        scope = scope,
        ioDispatcher = ioDispatcher,
        scanPermissionGranted = { context.hasBleScanPermission() },
        adapterEnabled = { context.bluetoothAdapterEnabled() },
        observeAdapterState = { onChanged -> context.observeBluetoothAdapterState(onChanged) },
        locationServicesEnabled = { context.isBleLocationServiceEnabled() },
        connectPermissionGranted = { context.hasBleConnectPermission() },
        bluetoothManagerProvider = { context.getSystemService(BluetoothManager::class.java) },
    )

    private val _availability = MutableStateFlow(currentAvailability())
    override val availability: StateFlow<BleAvailability> = _availability.asStateFlow()

    private val _devices = MutableStateFlow<List<ScannedDevice>>(emptyList())
    override val devices: StateFlow<List<ScannedDevice>> = _devices.asStateFlow()

    private val tracker = RssiScanTracker(nowMillis)
    private val stateLock = Any()

    private var scanJob: Job? = null
    private var adapterObservation: AutoCloseable? = null
    private var scanRequested = false
    private var pausedForBackground = false

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion {
            synchronized(stateLock) {
                adapterObservation?.close()
                adapterObservation = null
            }
        }
    }

    override fun startScan() {
        var jobToStart: Job? = null
        synchronized(stateLock) {
            scanRequested = true
            refreshAvailability()
            if (adapterObservation == null) adapterObservation = observeAdapterState(::onAdapterChanged)
            if (pausedForBackground) return
            if (!adapterEnabled() || !scanPermissionGranted() || !locationServicesEnabled()) {
                scanJob?.cancel()
                scanJob = null
                return
            }
            // A completed job — one whose scan failed — must not block a retry, or the grant that fixes the
            // failure can never take effect.
            if (scanJob?.isActive == true) return
            val launched = scope.launch(start = CoroutineStart.LAZY) {
                tracker.expireStale()
                _devices.value = tracker.devices()
                val expiry = launch {
                    while (true) {
                        delay(RSSI_EXPIRY_TICK_MS)
                        tracker.expireStale()
                        _devices.value = tracker.devices()
                    }
                }
                try {
                    runBleScan(
                        onFailure = {
                            refreshAvailability()
                        },
                    ) {
                        systemScanFlow().collect { device ->
                            tracker.ingest(device)
                            _devices.value = tracker.devices()
                        }
                    }
                } finally {
                    expiry.cancel()
                }
                delay(scanRestartDelay.inWholeMilliseconds)
                val currentJob = currentCoroutineContext()[Job]
                val shouldRestart = synchronized(stateLock) {
                    val eligible = scanRequested &&
                        !pausedForBackground &&
                        adapterEnabled() &&
                        scanPermissionGranted() &&
                        locationServicesEnabled()
                    if (eligible && scanJob === currentJob) {
                        scanJob = null
                        true
                    } else {
                        false
                    }
                }
                if (shouldRestart) startScan()
            }
            scanJob = launched
            jobToStart = launched
        }
        onStartingScan()
        jobToStart?.start()
    }

    override fun stopScan() {
        synchronized(stateLock) {
            scanRequested = false
            pausedForBackground = false
            scanJob?.cancel()
            scanJob = null
            adapterObservation?.close()
            adapterObservation = null
        }
        tracker.clear()
        _devices.value = emptyList()
    }

    override fun setForeground(foreground: Boolean) {
        val shouldResume = synchronized(stateLock) {
            if (!foreground) {
                if (!scanRequested) return
                pausedForBackground = true
                scanJob?.cancel()
                scanJob = null
                false
            } else if (pausedForBackground) {
                pausedForBackground = false
                scanRequested
            } else {
                false
            }
        }
        if (shouldResume) startScan()
    }

    private fun onAdapterChanged() {
        val shouldStart = synchronized(stateLock) {
            refreshAvailability()
            if (!adapterEnabled() || !scanPermissionGranted() || !locationServicesEnabled()) {
                scanJob?.cancel()
                scanJob = null
                false
            } else {
                scanRequested && !pausedForBackground && scanJob?.isActive != true
            }
        }
        if (shouldStart) startScan()
    }

    private fun systemScanFlow(): Flow<ScannedDevice> = callbackFlow {
        val stopHandleRef = AtomicReference<AutoCloseable?>(null)
        try {
            withContext(ioDispatcher) {
                val customStart = startSystemScan
                val handle = if (customStart != null) {
                    customStart({ device -> trySend(device) }, { error -> close(error) })
                } else {
                    startPlatformBleScan(
                        onDevice = { device -> trySend(device) },
                        onFailure = { error -> close(error) },
                    )
                }
                stopHandleRef.set(handle)
            }
            awaitClose()
        } finally {
            stopHandleRef.getAndSet(null)?.let { handle ->
                withContext(NonCancellable + ioDispatcher) {
                    runCatching { handle.close() }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startPlatformBleScan(
        onDevice: (ScannedDevice) -> Unit,
        onFailure: (Throwable) -> Unit,
    ): AutoCloseable {
        val scanner = bluetoothManagerProvider()?.adapter?.bluetoothLeScanner
            ?: error("BluetoothLeScanner unavailable")
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                onDevice(result.toScannedDevice())
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { onDevice(it.toScannedDevice()) }
            }

            override fun onScanFailed(errorCode: Int) {
                onFailure(IllegalStateException("BLE scan failed: $errorCode"))
            }
        }
        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(NORDIC_UART_SERVICE_JAVA_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner.startScan(listOf(filter), settings, callback)
        return AutoCloseable { scanner.stopScan(callback) }
    }

    @SuppressLint("MissingPermission")
    private fun ScanResult.toScannedDevice(): ScannedDevice {
        val deviceName = if (connectPermissionGranted()) {
            try {
                device?.name
            } catch (_: SecurityException) {
                null
            }
        } else {
            null
        } ?: scanRecord?.deviceName
        return ScannedDevice(
            id = device.address,
            name = deviceName,
            rssi = rssi,
        )
    }

    private fun refreshAvailability() {
        _availability.value = currentAvailability()
    }

    private fun currentAvailability(): BleAvailability = bleScanAvailability(
        scanPermissionGranted = scanPermissionGranted(),
        adapterEnabled = adapterEnabled(),
        locationServicesEnabled = locationServicesEnabled(),
    )

    internal data class Options(
        val onStartingScan: () -> Unit = {},
        val scanRestartDelay: Duration = SCAN_ERROR_RESTART_DELAY,
        val nowMillis: () -> Long = { System.currentTimeMillis() },
        val startSystemScan: (
            (onDevice: (ScannedDevice) -> Unit, onFailure: (Throwable) -> Unit) -> AutoCloseable
        )? = null,
    ) {
        private companion object {
            val ANDROID_SCAN_START_WINDOW = 30.seconds
            const val RESTARTS_PER_SCAN_START_WINDOW = 4
            val SCAN_ERROR_RESTART_DELAY = ANDROID_SCAN_START_WINDOW / RESTARTS_PER_SCAN_START_WINDOW
        }
    }
}
