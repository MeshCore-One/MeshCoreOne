package one.meshcore.transport.android

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import no.nordicsemi.kotlin.ble.core.ConnectionState
import one.meshcore.connection.LinkPeripheralState
import one.meshcore.transport.BondLostException
import one.meshcore.transport.LinkDropReason
import one.meshcore.transport.classifyGattConnectFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("MagicNumber")
class AndroidBleLinkStateAndroidHostTest {
    @Test
    fun nordicConnectionStatesMapToLinkPeripheralState() {
        assertEquals(LinkPeripheralState.CONNECTING, ConnectionState.Connecting.toLinkPeripheralState())
        assertEquals(LinkPeripheralState.CONNECTED, ConnectionState.Connected.toLinkPeripheralState())
        assertEquals(LinkPeripheralState.DISCONNECTING, ConnectionState.Disconnecting.toLinkPeripheralState())
        assertEquals(LinkPeripheralState.DISCONNECTED, ConnectionState.Disconnected().toLinkPeripheralState())
    }

    @Test
    fun transientGattStatusesReturnNullAndDefinitiveBondStatusesMapToBondLost() {
        assertNull(classifyGattConnectFailure(8))
        assertNull(classifyGattConnectFailure(22))
        assertNull(classifyGattConnectFailure(133))
        assertNull(classifyGattConnectFailure(19))
        assertIs<BondLostException>(classifyGattConnectFailure(5))
        assertIs<BondLostException>(classifyGattConnectFailure(15))
        assertIs<BondLostException>(classifyGattConnectFailure(137))

        assertEquals(
            LinkDropReason.BOND_LOST,
            ConnectionState.Disconnected.Reason.InsufficientAuthentication.toDropReason(),
        )
        assertEquals(LinkDropReason.BOND_LOST, ConnectionState.Disconnected.Reason.Unknown(15).toDropReason())
        assertEquals(LinkDropReason.BOND_LOST, ConnectionState.Disconnected.Reason.Unknown(137).toDropReason())
        assertEquals(LinkDropReason.CONNECTION_LOST, ConnectionState.Disconnected.Reason.LinkLoss.toDropReason())
        assertEquals(
            LinkDropReason.CONNECTION_LOST,
            ConnectionState.Disconnected.Reason.TerminatePeerUser.toDropReason(),
        )
        assertEquals("status=8", ConnectionState.Disconnected.Reason.LinkLoss.toDiagnosticString())
        assertEquals("status=133", ConnectionState.Disconnected.Reason.Unknown(133).toDiagnosticString())
        assertNull(ConnectionState.Disconnected.Reason.Success.toDiagnosticString())
    }

    @Test
    fun bleMeshLinkEmitsStateTransitionsAcrossConnectAndSimulatedDrop() = runTest {
        val radio = simulateMeshCoreRadio()
        val link = AndroidBleMeshLink(
            scope = backgroundScope,
            context = null,
            rawDeviceId = TEST_RADIO_ADDRESS,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            customOpenCentralManager = { _, _, managerScope -> createMockCentralManager(managerScope, radio.spec) },
        )
        val seen = mutableListOf<LinkPeripheralState>()
        val job = launch { link.linkState.collect { seen += it } }
        runCurrent()

        link.connect()
        assertEquals(LinkPeripheralState.CONNECTED, link.linkState.value)

        radio.spec.simulateDisconnection()
        runCurrent()
        assertEquals(LinkPeripheralState.DISCONNECTED, link.linkState.value)
        assertTrue(seen.contains(LinkPeripheralState.CONNECTED))
        assertEquals(LinkPeripheralState.DISCONNECTED, seen.last())

        job.cancel()
        link.disconnect()
    }
}
