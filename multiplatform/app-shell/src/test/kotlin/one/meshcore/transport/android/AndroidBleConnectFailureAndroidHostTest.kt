package one.meshcore.transport.android

import kotlinx.coroutines.CancellationException
import no.nordicsemi.kotlin.ble.core.ConnectionState
import one.meshcore.transport.BluetoothUnauthorizedException
import one.meshcore.transport.BondLostException
import one.meshcore.transport.CharacteristicNotFoundException
import one.meshcore.transport.NotificationsNotEnabledException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame

class AndroidBleConnectFailureAndroidHostTest {
    @Test
    fun aMissingCharacteristicStaysAMissingCharacteristic() {
        val missing = CharacteristicNotFoundException()
        var statusRead = false
        val mapped = mapNordicConnectError(missing) {
            statusRead = true
            DEAD_BOND_REASON
        }
        assertSame(missing, mapped)
        assertFalse(statusRead)
    }

    @Test
    fun aGattDeadBondBecomesBondLost() {
        val mapped = assertIs<BondLostException>(
            mapNordicConnectError(gatt(DEAD_BOND_STATUS)) { error("status should come from the exception") },
        )
        assertEquals("connect failed with definitive-bond GATT status $DEAD_BOND_STATUS", mapped.message)
    }

    @Test
    fun transientGattStatusPreservesOriginalFailure() {
        val timeout = gatt(TRANSIENT_GATT_STATUS)
        assertSame(timeout, mapNordicConnectError(timeout) { null })
        val gatt133 = gatt(133)
        assertSame(gatt133, mapNordicConnectError(gatt133) { null })
    }

    @Test
    fun anUnmappedGattStatusPreservesOriginalWithoutCheckingDisconnectReason() {
        var statusRead = false
        val unmapped = gatt(UNMAPPED_GATT_STATUS)
        val mapped = mapNordicConnectError(unmapped) {
            statusRead = true
            DEAD_BOND_REASON
        }
        assertSame(unmapped, mapped)
        assertFalse(statusRead)
    }

    @Test
    fun aDisconnectStatusMapsAFailureThatIsNotGatt() {
        val mapped = assertIs<BondLostException>(
            mapNordicConnectError(IllegalStateException("link dropped")) { DEAD_BOND_REASON },
        )
        assertEquals("connect failed with definitive-bond GATT status $DEAD_BOND_STATUS", mapped.message)
    }

    @Test
    fun aSecurityExceptionMapsToBluetoothUnauthorized() {
        val mapped = assertIs<BluetoothUnauthorizedException>(
            mapNordicConnectError(SecurityException("denied")) { DEAD_BOND_REASON },
        )
        assertIs<SecurityException>(mapped.cause)
    }

    @Test
    fun aCancelledConnectReturnsSameCancellation() {
        val cancelled = CancellationException("stopped")
        var statusRead = false
        val mapped = mapNordicConnectError(cancelled) {
            statusRead = true
            DEAD_BOND_REASON
        }
        assertSame(cancelled, mapped)
        assertFalse(statusRead)
    }

    @Test
    fun aWrappedGattDeadBondBecomesBondLostWithoutCheckingDisconnectStatus() {
        var statusRead = false
        val mapped = mapNordicConnectError(IOException("observer failed", gatt(DEAD_BOND_STATUS))) {
            statusRead = true
            TRANSIENT_REASON
        }
        val bondLost = assertIs<BondLostException>(mapped)
        assertEquals("connect failed with definitive-bond GATT status $DEAD_BOND_STATUS", bondLost.message)
        assertFalse(statusRead)
    }

    @Test
    fun alreadyClassifiedConnectExceptionsPreserveTheirClassWithoutCheckingDisconnectStatus() {
        var statusRead = false
        val bondLost = BondLostException("bond lost")
        assertSame(
            bondLost,
            mapNordicConnectError(bondLost) {
                statusRead = true
                TRANSIENT_REASON
            },
        )
        val notifyMiss = NotificationsNotEnabledException("notify off")
        assertSame(
            notifyMiss,
            mapNordicConnectError(notifyMiss) {
                statusRead = true
                TRANSIENT_REASON
            },
        )
        assertFalse(statusRead)
    }

    @Test
    fun cyclicCauseChainTerminatesSafely() {
        val first = IllegalStateException("first")
        val second = IllegalStateException("second", first)
        first.initCause(second)
        assertSame(first, mapNordicConnectError(first) { null })
    }

    private fun gatt(status: Int) = GattStatusFailureException(status = status, message = "gatt")
}

private const val DEAD_BOND_STATUS = 5
private const val TRANSIENT_GATT_STATUS = 8
private const val UNMAPPED_GATT_STATUS = 19
private val DEAD_BOND_REASON = ConnectionState.Disconnected.Reason.InsufficientAuthentication
private val TRANSIENT_REASON = ConnectionState.Disconnected.Reason.LinkLoss
