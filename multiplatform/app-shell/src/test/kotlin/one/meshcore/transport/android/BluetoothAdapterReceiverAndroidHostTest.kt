package one.meshcore.transport.android

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.location.LocationManager
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import one.meshcore.uitesting.platform.RecordingReceiverContext
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BluetoothAdapterReceiverAndroidHostTest {
    @Test
    fun observeRegistersAnExportedReceiverThroughCompat() {
        val recording = recordingContext()
        val handle = recording.observeBluetoothAdapterState {}
        assertTrue(recording.compatOnStack)
        assertEquals(ContextCompat.RECEIVER_EXPORTED, recording.exportFlags)
        assertEquals(1, recording.registrations)
        handle.close()
        assertEquals(1, recording.unregistrations)
    }

    @Test
    @Config(sdk = [28])
    fun olderPlatformsStillObserveThroughCompat() {
        val recording = recordingContext()
        val handle = recording.observeBluetoothAdapterState {}
        assertTrue(recording.compatOnStack)
        assertEquals(1, recording.registrations)
        handle.close()
        assertEquals(1, recording.unregistrations)
    }

    @Test
    fun closeIsIdempotentAcrossRepeatedCalls() {
        val recording = recordingContext()
        val handle = recording.observeBluetoothAdapterState {}
        handle.close()
        handle.close()
        assertEquals(1, recording.unregistrations)
    }

    @Test
    fun adapterStateBroadcastIgnoresIntermediateTransitions() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        var notifications = 0
        val handle = context.observeBluetoothAdapterState { notifications++ }
        try {
            val receiver = Shadows.shadowOf(context as android.app.Application)
                .registeredReceivers
                .last()
                .broadcastReceiver

            receiver.onReceive(
                context,
                Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                    .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_TURNING_ON),
            )
            receiver.onReceive(
                context,
                Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                    .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_TURNING_OFF),
            )
            assertEquals(0, notifications)

            receiver.onReceive(
                context,
                Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                    .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_ON),
            )
            receiver.onReceive(
                context,
                Intent(BluetoothAdapter.ACTION_STATE_CHANGED)
                    .putExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF),
            )
            assertEquals(2, notifications)
        } finally {
            handle.close()
        }
    }

    @Test
    @Config(sdk = [28])
    fun preApi31StillNotifiesOnLocationModeChanged() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        var notifications = 0
        val handle = app.observeBluetoothAdapterState { notifications++ }
        try {
            val receiver = Shadows.shadowOf(app)
                .registeredReceivers
                .last()
                .broadcastReceiver

            receiver.onReceive(app, Intent(LocationManager.MODE_CHANGED_ACTION))
            assertEquals(1, notifications)
        } finally {
            handle.close()
        }
    }

    private fun recordingContext(): RecordingReceiverContext {
        val base = ApplicationProvider.getApplicationContext<android.content.Context>()
        return RecordingReceiverContext(base)
    }
}
