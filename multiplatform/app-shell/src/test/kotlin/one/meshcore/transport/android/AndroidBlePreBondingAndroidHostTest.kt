package one.meshcore.transport.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no.nordicsemi.kotlin.ble.client.mock.Proximity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidBlePreBondingAndroidHostTest {
    @Test
    fun directConnectOpensGattDirectlyWithoutPreBondingEvenWhenUnbonded() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val events = mutableListOf<String>()
        val radio = simulateMeshCoreRadio(address = TEST_HANDLE, isBonded = false)
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_HANDLE,
            ioDispatcher = dispatcher,
            options = AndroidBleMeshLink.Options(
                autoConnect = false,
                isBonded = {
                    events += "isBonded:false"
                    false
                },
            ),
            customOpenCentralManager = { _, _, managerScope ->
                events += "openCentralManager"
                createMockCentralManager(managerScope, radio.spec)
            },
        )

        link.connect()
        assertEquals(listOf("isBonded:false", "openCentralManager"), events)
        assertTrue(link.isConnected)
        link.disconnect()
    }

    @Test
    fun disconnectCancelsInFlightGattConnectImmediately() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val radio = simulateMeshCoreRadio(
            address = TEST_HANDLE,
            isBonded = true,
            proximity = Proximity.OUT_OF_RANGE,
        )
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_HANDLE,
            ioDispatcher = dispatcher,
            options = AndroidBleMeshLink.Options(
                autoConnect = true,
            ),
            customOpenCentralManager = { _, _, managerScope ->
                createMockCentralManager(managerScope, radio.spec)
            },
        )

        val connectJob = async { link.connect() }
        advanceTimeBy(1.seconds)
        runCurrent()
        assertFalse(connectJob.isCompleted)

        link.disconnect()
        runCurrent()
        assertFailsWith<CancellationException> { connectJob.await() }
        assertFalse(link.isConnected)
    }

    private companion object {
        const val TEST_HANDLE = "AA:BB:CC:DD:EE:01"
    }
}
