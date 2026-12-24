package one.meshcore.transport.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.connection.BleAvailability
import one.meshcore.connection.ScannedDevice
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidBleScanRestartAndroidHostTest {
    private class FakeAdapterObservation : AutoCloseable {
        override fun close() = Unit
    }

    @Test
    fun aFailedScanRestartsWhileTheRequestIsHeld() = runTest {
        var startCount = 0
        var attempts = 0
        val controller = AndroidBleScanController(
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scanPermissionGranted = { true },
            adapterEnabled = { true },
            observeAdapterState = { _ -> FakeAdapterObservation() },
            options = AndroidBleScanController.Options(
                onStartingScan = { startCount++ },
                startSystemScan = { _, _ ->
                    attempts++
                    if (attempts < 2) error("scanner died")
                    AutoCloseable {}
                },
                scanRestartDelay = 1.seconds,
            ),
        )

        controller.startScan()
        runCurrent()
        assertEquals(1, startCount)
        assertEquals(BleAvailability.READY, controller.availability.value)

        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(2, startCount)

        controller.stopScan()
        advanceUntilIdle()
    }

    @Test
    fun backgroundPausesARequestedScanAndForegroundResumesIt() = runTest {
        var startCount = 0
        var active = 0
        var adapterChanged: () -> Unit = {}
        val controller = AndroidBleScanController(
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scanPermissionGranted = { true },
            adapterEnabled = { true },
            observeAdapterState = { onChanged ->
                adapterChanged = onChanged
                FakeAdapterObservation()
            },
            options = AndroidBleScanController.Options(
                onStartingScan = { startCount++ },
                startSystemScan = { _, _ ->
                    active++
                    AutoCloseable { active-- }
                },
            ),
        )

        controller.startScan()
        runCurrent()
        assertEquals(1, active)

        controller.setForeground(false)
        runCurrent()
        assertEquals(0, active)
        adapterChanged()
        runCurrent()
        assertEquals(0, active)

        controller.setForeground(true)
        runCurrent()
        assertEquals(1, active)
        assertEquals(2, startCount)

        controller.stopScan()
        advanceUntilIdle()
    }

    @Test
    fun aFailedScanShowsTheLivePermission() = runTest {
        var granted = true
        var startCount = 0
        val controller = AndroidBleScanController(
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scanPermissionGranted = { granted },
            adapterEnabled = { true },
            observeAdapterState = { _ -> FakeAdapterObservation() },
            options = AndroidBleScanController.Options(
                onStartingScan = { startCount++ },
                startSystemScan = { _, _ ->
                    granted = false
                    error("scanner died")
                },
                scanRestartDelay = 1.seconds,
            ),
        )

        controller.startScan()
        runCurrent()
        assertEquals(BleAvailability.UNAUTHORIZED, controller.availability.value)

        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(1, startCount)

        controller.stopScan()
        advanceUntilIdle()
    }

    @Test
    fun aScanErrorRestartsWhileTheRequestIsHeld() = runTest {
        var startCount = 0
        var attempts = 0
        val controller = AndroidBleScanController(
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scanPermissionGranted = { true },
            adapterEnabled = { true },
            observeAdapterState = { _ -> FakeAdapterObservation() },
            options = AndroidBleScanController.Options(
                onStartingScan = { startCount++ },
                startSystemScan = { _, _ ->
                    attempts++
                    if (attempts < 2) throw AndroidScanProbeError()
                    AutoCloseable {}
                },
                scanRestartDelay = 1.seconds,
            ),
        )

        controller.startScan()
        runCurrent()
        assertEquals(1, startCount)
        assertEquals(BleAvailability.READY, controller.availability.value)

        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(2, startCount)

        controller.stopScan()
        advanceUntilIdle()
    }

    @Test
    fun aCancelledScanDoesNotRestart() = runTest {
        var startCount = 0
        val controller = AndroidBleScanController(
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scanPermissionGranted = { true },
            adapterEnabled = { true },
            observeAdapterState = { _ -> FakeAdapterObservation() },
            options = AndroidBleScanController.Options(
                onStartingScan = { startCount++ },
                startSystemScan = { _, _ -> throw CancellationException("stopped") },
                scanRestartDelay = 1.seconds,
            ),
        )

        controller.startScan()
        runCurrent()
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(1, startCount)

        controller.stopScan()
        advanceUntilIdle()
    }

    @Test
    fun stoppingTheScanCancelsAPendingRestart() = runTest {
        var startCount = 0
        val controller = AndroidBleScanController(
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scanPermissionGranted = { true },
            adapterEnabled = { true },
            observeAdapterState = { _ -> FakeAdapterObservation() },
            options = AndroidBleScanController.Options(
                onStartingScan = { startCount++ },
                startSystemScan = { _, _ -> error("scanner died") },
                scanRestartDelay = 1.seconds,
            ),
        )

        controller.startScan()
        runCurrent()
        assertEquals(1, startCount)

        controller.stopScan()
        advanceTimeBy(5.seconds)
        runCurrent()

        assertEquals(1, startCount)
    }

    @Test
    fun cancellationDoesNotCountAsAScanFailureRestart() = runTest {
        var startCount = 0
        val controller = AndroidBleScanController(
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scanPermissionGranted = { true },
            adapterEnabled = { true },
            observeAdapterState = { _ -> FakeAdapterObservation() },
            options = AndroidBleScanController.Options(
                onStartingScan = { startCount++ },
                startSystemScan = { _, _ -> AutoCloseable {} },
                scanRestartDelay = 1.seconds,
            ),
        )

        controller.startScan()
        runCurrent()
        assertEquals(1, startCount)

        controller.stopScan()
        advanceTimeBy(5.seconds)
        runCurrent()

        assertEquals(1, startCount)
    }

    @Test
    fun aHangingScanDoesNotRestartUntilTheFlowFails() = runTest {
        var startCount = 0
        val controller = AndroidBleScanController(
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scanPermissionGranted = { true },
            adapterEnabled = { true },
            observeAdapterState = { _ -> FakeAdapterObservation() },
            options = AndroidBleScanController.Options(
                onStartingScan = { startCount++ },
                startSystemScan = { _, _ -> AutoCloseable {} },
                scanRestartDelay = 1.seconds,
            ),
        )

        controller.startScan()
        runCurrent()
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(1, startCount)

        controller.stopScan()
        runCurrent()
    }

    @Test
    fun aRadioThatStopsAdvertisingIsDropped() = runTest {
        val controller = AndroidBleScanController(
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scanPermissionGranted = { true },
            adapterEnabled = { true },
            observeAdapterState = { _ -> FakeAdapterObservation() },
            options = AndroidBleScanController.Options(
                startSystemScan = { emit, _ ->
                    emit(ScannedDevice(id = "a", name = "Alpha", rssi = -70))
                    AutoCloseable {}
                },
                nowMillis = { testScheduler.currentTime },
            ),
        )

        controller.startScan()
        runCurrent()
        assertEquals(1, controller.devices.value.size)

        advanceTimeBy(6.seconds)
        runCurrent()
        assertEquals(emptyList(), controller.devices.value)

        controller.stopScan()
        runCurrent()
    }

    @Test
    fun restartPreservesActiveDiscoveredDevices() = runTest {
        var now = 0L
        var attempts = 0
        val controller = AndroidBleScanController(
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            scanPermissionGranted = { true },
            adapterEnabled = { true },
            observeAdapterState = { _ -> FakeAdapterObservation() },
            options = AndroidBleScanController.Options(
                startSystemScan = { emit, onFailure ->
                    attempts++
                    if (attempts == 1) {
                        emit(ScannedDevice(id = "AA:BB:CC:DD:EE:01", name = "Mesh-1", rssi = -60))
                        onFailure(IllegalStateException("scan ended"))
                    }
                    AutoCloseable {}
                },
                scanRestartDelay = 1.seconds,
                nowMillis = { now },
            ),
        )

        controller.startScan()
        runCurrent()
        assertEquals(1, controller.devices.value.size)

        now = 1_500L
        advanceTimeBy(1.seconds)
        runCurrent()

        assertEquals(2, attempts)
        assertEquals(1, controller.devices.value.size)

        controller.stopScan()
        runCurrent()
    }

    @Test
    fun systemScanStartAndStopDispatchOffCallerThread() {
        val callerExecutor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "caller-thread") }
        val ioExecutor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "io-scan-thread") }
        val callerDispatcher: CoroutineDispatcher = callerExecutor.asCoroutineDispatcher()
        val ioDispatcher: CoroutineDispatcher = ioExecutor.asCoroutineDispatcher()
        try {
            runBlocking(callerDispatcher) {
                val startThread = AtomicReference<String?>(null)
                val stopThread = AtomicReference<String?>(null)
                val stopped = Job()
                val started = Job()
                val controller = AndroidBleScanController(
                    scope = this,
                    ioDispatcher = ioDispatcher,
                    scanPermissionGranted = { true },
                    adapterEnabled = { true },
                    observeAdapterState = { _ -> FakeAdapterObservation() },
                    options = AndroidBleScanController.Options(
                        startSystemScan = { _, _ ->
                            startThread.set(Thread.currentThread().name)
                            started.complete()
                            AutoCloseable {
                                stopThread.set(Thread.currentThread().name)
                                stopped.complete()
                            }
                        },
                    ),
                )
                controller.startScan()
                started.join()
                controller.stopScan()
                stopped.join()
                assertNotEquals("caller-thread", startThread.get())
                assertTrue(startThread.get()?.startsWith("io-scan-thread") == true)
                assertNotEquals("caller-thread", stopThread.get())
                assertTrue(stopThread.get()?.startsWith("io-scan-thread") == true)
            }
        } finally {
            callerExecutor.shutdownNow()
            ioExecutor.shutdownNow()
        }
    }
}

private class AndroidScanProbeError : RuntimeException("probe")
