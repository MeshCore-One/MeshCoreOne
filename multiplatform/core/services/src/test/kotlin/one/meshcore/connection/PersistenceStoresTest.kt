package one.meshcore.connection

import kotlinx.coroutines.test.runTest
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PersistenceStoresTest {
    private val deviceId = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
    private val radioId = Uuid.normalized("B0000000-0000-0000-0000-000000000002")

    @Test
    fun lastConnectionRoundTripsAndClears() = runTest {
        val prefs = InMemoryPreferencesStore()
        prefs.persistLastConnection(deviceId, radioId, "Field Radio", handle = "AA:BB:CC:DD")

        assertEquals(deviceId, prefs.lastConnectedDeviceId())
        assertEquals(radioId, prefs.lastConnectedRadioId())
        assertEquals("Field Radio", prefs.lastConnectedDeviceName())
        assertEquals("AA:BB:CC:DD", prefs.lastConnectedDeviceHandle())

        prefs.clearLastConnection()
        assertNull(prefs.lastConnectedDeviceId())
        assertNull(prefs.lastConnectedRadioId())
        assertNull(prefs.lastConnectedDeviceName())
        assertNull(prefs.lastConnectedDeviceHandle())
    }

    @Test
    fun persistOfflineScopeIfAbsentWritesRadioWithoutAReconnectHandle() = runTest {
        val prefs = InMemoryPreferencesStore()
        prefs.persistOfflineScopeIfAbsent(radioId, "Imported Radio")

        assertEquals(radioId, prefs.lastConnectedRadioId())
        assertEquals("Imported Radio", prefs.lastConnectedDeviceName())
        assertNull(prefs.lastConnectedDeviceId())
        assertNull(prefs.lastConnectedDeviceHandle())
    }

    @Test
    fun persistOfflineScopeIfAbsentDoesNotOverwriteAnExistingRadio() = runTest {
        val prefs = InMemoryPreferencesStore()
        prefs.persistLastConnection(deviceId, radioId, "Field Radio", handle = "AA:BB:CC:DD")
        val other = Uuid.normalized("C0000000-0000-0000-0000-000000000003")

        prefs.persistOfflineScopeIfAbsent(other, "Imported Radio")

        assertEquals(radioId, prefs.lastConnectedRadioId())
        assertEquals(deviceId, prefs.lastConnectedDeviceId())
        assertEquals("Field Radio", prefs.lastConnectedDeviceName())
        assertEquals("AA:BB:CC:DD", prefs.lastConnectedDeviceHandle())
    }

    @Test
    fun adoptOfflineScopeSwitchesToDifferentRadioAndClearsReconnectTarget() = runTest {
        val prefs = InMemoryPreferencesStore()
        prefs.persistLastConnection(deviceId, radioId, "Field Radio", handle = "AA:BB:CC:DD")
        val backupRadio = Uuid.normalized("C0000000-0000-0000-0000-000000000003")

        prefs.adoptOfflineScope(backupRadio, "Backup Radio")

        assertEquals(backupRadio, prefs.lastConnectedRadioId())
        assertEquals("Backup Radio", prefs.lastConnectedDeviceName())
        assertNull(prefs.lastConnectedDeviceId())
        assertNull(prefs.lastConnectedDeviceHandle())
    }

    @Test
    fun adoptOfflineScopeRemovesStaleNameWhenNewNameIsBlank() = runTest {
        val prefs = InMemoryPreferencesStore()
        prefs.persistLastConnection(deviceId, radioId, "Field Radio", handle = "AA:BB:CC:DD")
        val backupRadio = Uuid.normalized("C0000000-0000-0000-0000-000000000003")

        prefs.adoptOfflineScope(backupRadio, "   ")

        assertEquals(backupRadio, prefs.lastConnectedRadioId())
        assertNull(prefs.lastConnectedDeviceName())
        assertNull(prefs.lastConnectedDeviceId())
        assertNull(prefs.lastConnectedDeviceHandle())
    }

    @Test
    fun adoptOfflineScopePreservesReconnectTargetWhenRadioMatches() = runTest {
        val prefs = InMemoryPreferencesStore()
        prefs.persistLastConnection(deviceId, radioId, "Field Radio", handle = "AA:BB:CC:DD")

        prefs.adoptOfflineScope(radioId, "Renamed In Backup")

        assertEquals(radioId, prefs.lastConnectedRadioId())
        assertEquals(deviceId, prefs.lastConnectedDeviceId())
        assertEquals("Field Radio", prefs.lastConnectedDeviceName())
        assertEquals("AA:BB:CC:DD", prefs.lastConnectedDeviceHandle())
    }

    @Test
    fun intentStorePersistsOnlyTheUserDisconnectedBit() = runTest {
        val prefs = InMemoryPreferencesStore()
        val store = ConnectionIntentStore(prefs)

        store.persist(ConnectionIntent.UserDisconnected)
        assertEquals(true, prefs.getBoolean(PersistenceKeys.USER_EXPLICITLY_DISCONNECTED))
        assertEquals(ConnectionIntent.UserDisconnected, store.restore())

        store.persist(ConnectionIntent.WantsConnection())
        assertEquals(false, prefs.getBoolean(PersistenceKeys.USER_EXPLICITLY_DISCONNECTED))
        assertEquals(ConnectionIntent.None, store.restore())
    }

    @Test
    fun intentRestoresNoneWhenNeverWritten() = runTest {
        assertEquals(ConnectionIntent.None, ConnectionIntentStore(InMemoryPreferencesStore()).restore())
    }
}
