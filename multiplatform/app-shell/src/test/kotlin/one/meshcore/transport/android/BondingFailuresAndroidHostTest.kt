package one.meshcore.transport.android

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.transport.BondLostException
import one.meshcore.uitesting.platform.RecordingReceiverContext
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BondingFailuresAndroidHostTest {
    @Test
    fun aFailedBondCancelsTheConnectAndDisconnects() = runTest {
        val bondEvents = MutableSharedFlow<BleBondStateEvent>()
        val connectCancelled = CompletableDeferred<Unit>()
        var disconnects = 0
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                connectUnlessBondingFails(bondEvents = bondEvents, disconnect = { disconnects++ }) {
                    try {
                        awaitCancellation()
                    } finally {
                        connectCancelled.complete(Unit)
                    }
                }
            }
        }
        runCurrent()
        bondEvents.emit(BleBondStateEvent.FAILED)

        assertTrue(result.await().exceptionOrNull() is BondLostException)
        assertTrue(connectCancelled.isCompleted)
        assertEquals(1, disconnects)
    }

    @Test
    fun aFinishedConnectReturnsWithoutDisconnecting() = runTest {
        var disconnects = 0
        val value = connectUnlessBondingFails(
            bondEvents = MutableSharedFlow(),
            disconnect = { disconnects++ },
        ) { CONNECTED }
        assertEquals(CONNECTED, value)
        assertEquals(0, disconnects)
    }

    @Test
    fun aConnectFailureKeepsItsOwnError() = runTest {
        val failure = IOException("gatt failed")
        var disconnects = 0
        val thrown = assertFailsWith<IOException> {
            connectUnlessBondingFails(bondEvents = null, disconnect = { disconnects++ }) { throw failure }
        }
        assertEquals(failure.message, thrown.message)
        assertEquals(0, disconnects)
    }

    @Test
    fun observeBleBondEventsEmitsBondingBondedAndFailedWithExportedReceiver() = runTest {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val recording = RecordingReceiverContext(base)
        val received = mutableListOf<BleBondStateEvent>()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            recording.observeBleBondEvents(RADIO_ADDRESS.lowercase()).collect { received += it }
        }
        runCurrent()

        assertTrue(recording.compatOnStack)
        assertEquals(ContextCompat.RECEIVER_EXPORTED, recording.exportFlags)
        assertEquals(1, recording.registrations)

        recording.sendBondChange(OTHER_ADDRESS, BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING)
        recording.sendBondChange(RADIO_ADDRESS, BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE)
        recording.sendBondChange(RADIO_ADDRESS, BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING)
        recording.sendBondChange(RADIO_ADDRESS, BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_BONDED)
        recording.sendBondChange(RADIO_ADDRESS, BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_NONE)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        runCurrent()

        assertEquals(
            listOf(
                BleBondStateEvent.BONDING,
                BleBondStateEvent.BONDED,
                BleBondStateEvent.FAILED,
            ),
            received,
        )
        collector.cancel()
        runCurrent()
        assertEquals(1, recording.unregistrations)
    }

    @Test
    fun connectUnlessBondingFailsCatchesLateBondFailureAfterDisconnectWhenBondingObserved() = runTest {
        val events = MutableSharedFlow<BleBondStateEvent>()
        var disconnects = 0
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                connectUnlessBondingFails(
                    bondEvents = events,
                    disconnect = { disconnects++ },
                    bondFailureGracePeriod = GRACE_PERIOD,
                ) {
                    delay(10.milliseconds)
                    throw GattDisconnectedException(STATUS_REMOTE_USER_TERMINATED)
                }
            }
        }
        runCurrent()
        events.emit(BleBondStateEvent.BONDING)
        advanceTimeBy(10.milliseconds)
        runCurrent()
        assertFalse(result.isCompleted)

        advanceTimeBy(20.milliseconds)
        events.emit(BleBondStateEvent.FAILED)
        runCurrent()

        assertTrue(result.await().exceptionOrNull() is BondLostException)
        assertEquals(1, disconnects)
    }

    @Test
    fun connectUnlessBondingFailsRethrowsStatus19ImmediatelyWithoutBondingObserved() = runTest {
        val events = MutableSharedFlow<BleBondStateEvent>()
        var disconnects = 0
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                connectUnlessBondingFails(
                    bondEvents = events,
                    disconnect = { disconnects++ },
                    bondFailureGracePeriod = GRACE_PERIOD,
                ) {
                    throw GattDisconnectedException(STATUS_REMOTE_USER_TERMINATED)
                }
            }
        }
        runCurrent()
        assertTrue(result.isCompleted)
        val thrown = result.await().exceptionOrNull() as GattDisconnectedException
        assertEquals(STATUS_REMOTE_USER_TERMINATED, thrown.status)
        assertEquals(0, disconnects)
    }

    private fun Context.sendBondChange(address: String, previous: Int, current: Int) {
        val adapter = getSystemService(BluetoothManager::class.java).adapter
        sendBroadcast(
            Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .setPackage(packageName)
                .putExtra(BluetoothDevice.EXTRA_DEVICE, adapter.getRemoteDevice(address))
                .putExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, previous)
                .putExtra(BluetoothDevice.EXTRA_BOND_STATE, current),
        )
    }

    private companion object {
        const val CONNECTED = "connected"
        const val RADIO_ADDRESS = "AA:BB:CC:DD:EE:01"
        const val OTHER_ADDRESS = "AA:BB:CC:DD:EE:02"
        const val STATUS_REMOTE_USER_TERMINATED = 19
        val GRACE_PERIOD = 500.milliseconds
    }
}
