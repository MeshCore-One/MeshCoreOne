package one.meshcore.connection

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RadioConnectionStateTest {
    private val testMac = BleMac.parse("AA:BB:CC:DD:EE:FF")

    @Test
    fun isOperationalIsSyncingOrReady() {
        assertTrue(RadioConnectionState.Syncing("d").isOperational)
        assertTrue(RadioConnectionState.Ready("d").isOperational)
        assertFalse(RadioConnectionState.Connecting("d").isOperational)
        assertFalse(RadioConnectionState.Connecting("d", isReconnecting = true, attempt = 2).isOperational)
        assertFalse(RadioConnectionState.Disconnected.Idle.isOperational)
        assertFalse(RadioConnectionState.Disconnected.Waiting.isOperational)
        assertFalse(RadioConnectionState.BondLost(testMac).isOperational)
    }

    @Test
    fun isConnectedIsSyncingOrReady() {
        assertTrue(RadioConnectionState.Syncing("d").isConnected)
        assertTrue(RadioConnectionState.Ready("d").isConnected)
        assertFalse(RadioConnectionState.Connecting("d").isConnected)
        assertFalse(RadioConnectionState.Disconnected.Idle.isConnected)
        assertFalse(RadioConnectionState.BondLost(testMac).isConnected)
    }

    @Test
    fun isRadioLinkedIncludesConnecting() {
        assertTrue(RadioConnectionState.Connecting("d").isRadioLinked)
        assertTrue(RadioConnectionState.Connecting("d", isReconnecting = true, attempt = 1).isRadioLinked)
        assertTrue(RadioConnectionState.Syncing("d").isRadioLinked)
        assertTrue(RadioConnectionState.Ready("d").isRadioLinked)
        assertFalse(RadioConnectionState.Disconnected.Idle.isRadioLinked)
        assertFalse(RadioConnectionState.BondLost(testMac).isRadioLinked)
    }

    @Test
    fun sendQueueDrainsOnlyWhenReady() {
        assertTrue(RadioConnectionState.Ready("d").canDrainSendQueue)
        assertFalse(RadioConnectionState.Syncing("d").canDrainSendQueue)
        assertFalse(RadioConnectionState.Connecting("d").canDrainSendQueue)
        assertFalse(RadioConnectionState.Disconnected.Idle.canDrainSendQueue)
        assertFalse(RadioConnectionState.BondLost(testMac).canDrainSendQueue)
    }

    @Test
    fun threadEventCollectorsBindOnSyncingAndReady() {
        assertTrue(RadioConnectionState.Syncing("d").canCollectThreadEvents)
        assertFalse(RadioConnectionState.Syncing("d").canDrainSendQueue)
        assertTrue(RadioConnectionState.Ready("d").canCollectThreadEvents)
        assertFalse(RadioConnectionState.Connecting("d").canCollectThreadEvents)
        assertFalse(RadioConnectionState.Disconnected.Idle.canCollectThreadEvents)
        assertFalse(RadioConnectionState.BondLost(testMac).canCollectThreadEvents)
    }

    @Test
    fun bleEndpointNormalizesCaseAndWhitespaceToSixByteBleMac() {
        val lower = RadioEndpoint.Ble("  aa:bb:cc:dd:ee:ff ")
        val upper = RadioEndpoint.Ble("AA:BB:CC:DD:EE:FF")
        assertEquals("AA:BB:CC:DD:EE:FF", lower.macAddress)
        assertEquals(upper, lower)
        assertContentEquals(upper.mac.toBytes(), lower.mac.toBytes())
    }
}
