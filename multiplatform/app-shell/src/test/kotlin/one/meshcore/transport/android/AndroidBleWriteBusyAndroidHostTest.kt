package one.meshcore.transport.android

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import no.nordicsemi.kotlin.ble.client.exception.OperationFailedException
import no.nordicsemi.kotlin.ble.core.OperationStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidBleWriteBusyAndroidHostTest {
    @Test
    fun busyOperationStatusMapsToGattStatusFailureException() {
        val mapped = mapNordicWriteError(OperationFailedException(OperationStatus.Busy))
        val statusError = assertIs<GattStatusFailureException>(mapped)
        assertEquals(OperationStatus.Busy.code, statusError.status)
    }

    @Test
    fun rejectedOperationStatusMapsToGattStatusFailureException() {
        val mapped = mapNordicWriteError(OperationFailedException(OperationStatus.WriteNotPermitted))
        val statusError = assertIs<GattStatusFailureException>(mapped)
        assertEquals(OperationStatus.WriteNotPermitted.code, statusError.status)
    }

    @Test
    fun writesOverConnectedBleMeshLinkSucceedAndReturnFalseAfterDisconnect() = runTest {
        val radio = simulateMeshCoreRadio(txWriteWithoutResponse = true)
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_RADIO_ADDRESS,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, radio.spec) },
        )
        link.connect()
        assertTrue(link.writeFrame(byteArrayOf(0x01, 0x02)))
        assertTrue(link.writeFrame(byteArrayOf(0x03, 0x04)))

        link.disconnect()
        assertFalse(link.writeFrame(byteArrayOf(0x05)))
    }
}
