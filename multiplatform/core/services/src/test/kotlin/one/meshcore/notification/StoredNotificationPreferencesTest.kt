package one.meshcore.notification

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PreferencesStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class StoredNotificationPreferencesTest {
    @Test
    fun defaultsEnabledWhenAbsent() = runTest {
        val prefs = StoredNotificationPreferences(InMemoryPreferencesStore()) { 0.0 }
        val snap = prefs.snapshot()
        assertTrue(snap.contactMessagesEnabled)
        assertTrue(snap.channelMessagesEnabled)
        assertTrue(snap.roomMessagesEnabled)
        assertTrue(snap.reactionsEnabled)
        assertTrue(snap.lowBatteryEnabled)
        assertTrue(snap.newContactDiscoveredEnabled)
        assertTrue(snap.discoveryContactEnabled)
        assertTrue(snap.discoveryRepeaterEnabled)
        assertTrue(snap.discoveryRoomEnabled)
        assertTrue(snap.soundEnabled)
        assertTrue(snap.badgeEnabled)
    }

    @Test
    fun firstParentActivationAutoEnablesChildren() = runTest {
        val store = InMemoryPreferencesStore()
        val prefs = StoredNotificationPreferences(store) { 0.0 }
        prefs.setNewContactDiscoveredEnabled(false)
        prefs.setNewContactDiscoveredEnabled(true)
        val snap = prefs.snapshot()
        assertTrue(snap.discoveryContactEnabled)
        assertTrue(snap.discoveryRepeaterEnabled)
        assertTrue(snap.discoveryRoomEnabled)
    }

    @Test
    fun parentActivationLeavesExistingChildChoicesUntouched() = runTest {
        val store = InMemoryPreferencesStore()
        val prefs = StoredNotificationPreferences(store) { 0.0 }
        prefs.setDiscoveryContactEnabled(false)
        prefs.setNewContactDiscoveredEnabled(false)
        prefs.setNewContactDiscoveredEnabled(true)
        assertFalse(prefs.snapshot().discoveryContactEnabled)
    }

    @Test
    fun freshInstallDefaultParentDoesNotAutoWriteChildren() = runTest {
        val store = InMemoryPreferencesStore()
        val prefs = StoredNotificationPreferences(store) { 0.0 }
        prefs.setNewContactDiscoveredEnabled(true)
        assertEquals(null, store.getBoolean(NotificationPreferenceKeys.DISCOVERY_CONTACT))
    }

    @Test
    fun writeInvalidatesCache() = runTest {
        var clock = 0.0
        val store = InMemoryPreferencesStore()
        val prefs = StoredNotificationPreferences(store) { clock }
        assertTrue(prefs.snapshot().contactMessagesEnabled)
        prefs.setContactMessagesEnabled(false)
        clock += 0.1
        assertFalse(prefs.snapshot().contactMessagesEnabled)
        prefs.setChannelMessagesEnabled(false)
        clock += 0.1
        assertFalse(prefs.snapshot().channelMessagesEnabled)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun snapshotWaitsForAnInFlightWrite() = runTest {
        val store = GatedNotificationWriteStore(NotificationPreferenceKeys.CONTACT_MESSAGES)
        val prefs = StoredNotificationPreferences(store) { 0.0 }
        assertTrue(prefs.snapshot().contactMessagesEnabled)

        val write = async { prefs.setContactMessagesEnabled(false) }
        store.writeStarted.await()
        val read = async { prefs.snapshot() }
        runCurrent()
        assertFalse(read.isCompleted)

        store.releaseWrite.complete(Unit)
        write.await()
        assertFalse(read.await().contactMessagesEnabled)
    }

    @Test
    fun allPreferenceTogglesPersistToExpectedKeys() = runTest {
        val cases: List<Pair<String, suspend (StoredNotificationPreferences, Boolean) -> Unit>> = listOf(
            NotificationPreferenceKeys.CONTACT_MESSAGES to { p, v -> p.setContactMessagesEnabled(v) },
            NotificationPreferenceKeys.CHANNEL_MESSAGES to { p, v -> p.setChannelMessagesEnabled(v) },
            NotificationPreferenceKeys.ROOM_MESSAGES to { p, v -> p.setRoomMessagesEnabled(v) },
            NotificationPreferenceKeys.REACTIONS to { p, v -> p.setReactionsEnabled(v) },
            NotificationPreferenceKeys.LOW_BATTERY to { p, v -> p.setLowBatteryEnabled(v) },
            NotificationPreferenceKeys.NEW_CONTACT_DISCOVERED to { p, v -> p.setNewContactDiscoveredEnabled(v) },
            NotificationPreferenceKeys.DISCOVERY_CONTACT to { p, v -> p.setDiscoveryContactEnabled(v) },
            NotificationPreferenceKeys.DISCOVERY_REPEATER to { p, v -> p.setDiscoveryRepeaterEnabled(v) },
            NotificationPreferenceKeys.DISCOVERY_ROOM to { p, v -> p.setDiscoveryRoomEnabled(v) },
            NotificationPreferenceKeys.SOUND to { p, v -> p.setSoundEnabled(v) },
            NotificationPreferenceKeys.BADGE to { p, v -> p.setBadgeEnabled(v) },
        )

        cases.forEach { (key, setter) ->
            val store = InMemoryPreferencesStore()
            val prefs = StoredNotificationPreferences(store) { 0.0 }
            setter(prefs, false)
            assertEquals(mapOf(key to false), store.snapshot())
            setter(prefs, true)
            assertEquals(true, store.getBoolean(key))
            if (key != NotificationPreferenceKeys.NEW_CONTACT_DISCOVERED) {
                assertEquals(mapOf(key to true), store.snapshot())
            }
        }
    }

    @Test
    fun invalidateObservesRestoredValueBeforeTtlExpires() = runTest {
        val store = InMemoryPreferencesStore()
        val fixedNow = 100.0
        val prefs = StoredNotificationPreferences(store) { fixedNow }

        assertTrue(prefs.snapshot().contactMessagesEnabled)
        store.putBoolean(NotificationPreferenceKeys.CONTACT_MESSAGES, false)
        assertTrue(prefs.snapshot().contactMessagesEnabled)

        prefs.invalidate()
        assertFalse(prefs.snapshot().contactMessagesEnabled)
    }
}

private class GatedNotificationWriteStore(
    private val gatedKey: String,
    private val backing: InMemoryPreferencesStore = InMemoryPreferencesStore(),
) : PreferencesStore by backing {
    val writeStarted = CompletableDeferred<Unit>()
    val releaseWrite = CompletableDeferred<Unit>()

    override suspend fun getBoolean(key: String): Boolean? = backing.getBoolean(key)

    override suspend fun putBoolean(key: String, value: Boolean) {
        if (key == gatedKey) {
            writeStarted.complete(Unit)
            releaseWrite.await()
        }
        backing.putBoolean(key, value)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class SyncNotificationSuppressionWatchdogTest {
    @Test
    fun firesAfterTheTimeoutWhileStillSuppressing() = runTest {
        var suppressing = true
        val logs = mutableListOf<String>()
        val job = launch {
            SyncNotificationSuppressionWatchdog.awaitThenForceClear(
                stillSuppressing = { suppressing },
                clear = { suppressing = false },
                log = { logs += it },
                timeout = 50.milliseconds,
            )
        }
        runCurrent()
        advanceTimeBy(49)
        assertTrue(suppressing)
        assertTrue(logs.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertFalse(suppressing)
        assertEquals(listOf(SyncNotificationSuppressionWatchdog.FIRED_LINE), logs)
        job.join()
    }

    @Test
    fun doesNotFireWhenAlreadyCleared() = runTest {
        var suppressing = true
        val logs = mutableListOf<String>()
        val job = launch {
            SyncNotificationSuppressionWatchdog.awaitThenForceClear(
                stillSuppressing = { suppressing },
                clear = { suppressing = false },
                log = { logs += it },
                timeout = 50.milliseconds,
            )
        }
        runCurrent()
        suppressing = false
        advanceTimeBy(50)
        runCurrent()
        assertTrue(logs.isEmpty())
        job.join()
    }

    @Test
    fun cancelBeforeTimeoutLeavesTheFlag() = runTest {
        var suppressing = true
        val logs = mutableListOf<String>()
        val job = launch {
            SyncNotificationSuppressionWatchdog.awaitThenForceClear(
                stillSuppressing = { suppressing },
                clear = { suppressing = false },
                log = { logs += it },
                timeout = 50.milliseconds,
            )
        }
        runCurrent()
        job.cancel()
        advanceTimeBy(50)
        runCurrent()
        assertTrue(suppressing)
        assertTrue(logs.isEmpty())
    }
}
