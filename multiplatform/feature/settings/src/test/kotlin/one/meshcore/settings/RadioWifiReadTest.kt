package one.meshcore.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.WifiSettingsSupport
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RadioWifiReadTest {
    private lateinit var mainDispatcher: TestDispatcher
    private val fixtures = mutableListOf<RadioWifiFixture>()

    private fun fixture(firmwareVersion: Int = 14): RadioWifiFixture = RadioWifiFixture(
        firmwareVersion = firmwareVersion,
    ).also(fixtures::add)

    private suspend fun TestScope.drainUntil(predicate: () -> Boolean) {
        withContext(Dispatchers.Default) {
            withTimeout(WAIT_TIMEOUT_MS) {
                while (!predicate()) {
                    mainDispatcher.scheduler.runCurrent()
                    if (predicate()) break
                    delay(POLL_MS)
                }
            }
        }
        runCurrent()
    }

    @BeforeTest
    fun setUp() {
        mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
    }

    @AfterTest
    fun tearDown() {
        fixtures.forEach(RadioWifiFixture::close)
        fixtures.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun readyProbesInOrderWithoutReadingPasswordOrSnapshotCache() = runTest {
        val f = fixture()
        f.model.noteSessionReadiness()
        assertEquals(listOf("get wifi.enabled", "get wifi.ssid", "get wifi.status", "get wifi.ip"), f.commands)
        val state = f.model.state.value
        assertEquals(WifiSettingsSupport.SUPPORTED, state.support)
        assertEquals(" Field ", state.networkName)
        assertEquals("192.0.2.8", state.ipAddress)
        assertTrue(state.statusConnected)
        assertTrue(f.model.canRunCommands)
        assertTrue(f.model.canEditNetwork)
        assertTrue(f.model.canClear)
    }

    @Test
    fun oldFirmwareAndUnavailableKeyDoNotSendFollowupReads() = runTest {
        val old = fixture(firmwareVersion = 13)
        old.model.noteSessionReadiness()
        assertTrue(old.commands.isEmpty())
        assertEquals(WifiSettingsSupport.UNKNOWN, old.model.state.value.support)
        assertFalse(old.model.canRunCommands)
        val f = fixture()
        f.readValues.remove(RadioCliKey.WIFI_ENABLED)
        f.model.noteSessionReadiness()
        assertEquals(listOf("get wifi.enabled"), f.commands)
        assertEquals(WifiSettingsSupport.UNAVAILABLE, f.model.state.value.support)
        assertFalse(f.model.canRunCommands)
        assertNull(f.model.state.value.errorMessage)
    }

    @Test
    fun partialAndFailedRefreshKeepDistinctConfirmations() = runTest {
        val f = fixture()
        f.failureOn = "get wifi.status"
        f.model.noteSessionReadiness()
        assertFalse(f.model.canRunCommands)
        assertFalse(f.model.canEditNetwork)
        assertFalse(f.model.canClear)
        assertFalse(f.model.state.value.statusConnected)
        assertNull(f.model.state.value.ipAddress)
        assertEquals("localized failure", f.model.state.value.errorMessage)
        f.failureOn = null
        f.model.refresh()
        assertTrue(f.model.canRunCommands)
        assertTrue(f.model.canEditNetwork)
        f.failureOn = "get wifi.ssid"
        f.model.refresh()
        assertTrue(f.model.canClear)
        assertEquals(" Field ", f.model.state.value.networkName)
        assertFalse(f.model.state.value.statusConnected)
        assertNull(f.model.state.value.ipAddress)
    }

    @Test
    fun replacementServiceWaitsForOldReadAndRejectsItsResult() = runTest {
        val f = fixture()
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        var first = true
        f.handler = { command ->
            if (first) {
                first = false
                entered.complete(Unit)
                gate.await()
                "> 0"
            } else {
                f.reply(command)
            }
        }
        val oldRead = launch { f.model.noteSessionReadiness() }
        drainUntil { entered.isCompleted }
        f.replaceService()
        f.readValues[RadioCliKey.WIFI_SSID] = "Replacement"
        f.model.noteSessionReadiness()
        assertFalse(f.model.canRunCommands)
        gate.complete(Unit)
        oldRead.join()
        drainUntil { !f.model.state.value.isLoading && f.model.state.value.networkName == "Replacement" }
        assertEquals("Replacement", f.model.state.value.networkName)
        assertTrue(f.model.state.value.wifiEnabled)
        assertEquals(2, f.commands.count { it == "get wifi.enabled" })
        assertFalse(f.model.state.value.isLoading)
    }

    @Test
    fun cancelledReadDoesNotDropTheReplacementReadDebt() = runTest {
        val f = fixture()
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var first = true
        f.handler = { command ->
            if (first) {
                first = false
                entered.complete(Unit)
                gate.await()
            }
            f.reply(command)
        }
        val oldRead = launch { f.model.noteSessionReadiness() }
        drainUntil { entered.isCompleted }
        f.replaceService()
        f.model.noteSessionReadiness()
        oldRead.cancel()
        oldRead.join()
        drainUntil { f.model.canEditNetwork && !f.model.state.value.isLoading }
        assertTrue(f.model.canEditNetwork)
        assertNull(f.model.state.value.errorMessage)
        assertEquals(2, f.commands.count { it == "get wifi.enabled" })
    }

    @Test
    fun editorDefersRefreshUntilCloseAndKeepsPasswordSentinelVerbatim() = runTest {
        val f = fixture()
        f.readValues[RadioCliKey.WIFI_SSID] = RadioCliReply.NOT_SET
        f.readValues[RadioCliKey.WIFI_PASSWORD] = RadioCliReply.NOT_SET
        f.readValues[RadioCliKey.WIFI_IP] = RadioCliReply.NOT_CONNECTED
        f.model.noteSessionReadiness()
        assertNull(f.model.state.value.networkName)
        assertNull(f.model.state.value.ipAddress)
        f.model.setEditorOpen(true)
        f.model.loadEditor()
        assertEquals("", f.model.state.value.ssidField)
        assertEquals(RadioCliReply.NOT_SET, f.model.state.value.passwordField)
        assertEquals("get wifi.pwd", f.commands.last())
        f.commands.clear()
        f.model.refresh()
        assertTrue(f.commands.isEmpty())
        f.readValues[RadioCliKey.WIFI_SSID] = "Refreshed"
        f.model.setEditorOpen(false)
        drainUntil { !f.model.state.value.isLoading && f.commands.size >= 4 }
        assertEquals("Refreshed", f.model.state.value.networkName)
        assertEquals(4, f.commands.size)
        f.readiness = RadioConnectionState.Disconnected.Idle
        f.model.noteSessionReadiness()
        assertFalse(f.model.state.value.statusConnected)
        assertNull(f.model.state.value.ipAddress)
        assertFalse(f.model.canRunCommands)
    }

    @Test
    fun editorLosingItsServiceBeforeTheReadDoesNotStayBusy() = runTest {
        val f = fixture()
        f.model.noteSessionReadiness()
        var reads = 0
        f.serviceProvider = { if (++reads == 1) f.service else null }
        f.model.loadEditor()
        assertFalse(f.model.state.value.isLoading)
    }

    @Test
    fun aSuspendedErrorLocalizationCannotPublishIntoAReplacementService() = runTest {
        val f = fixture()
        val localizedEntered = CompletableDeferred<Unit>()
        val localized = CompletableDeferred<Unit>()
        val newReplyEntered = CompletableDeferred<Unit>()
        val newReply = CompletableDeferred<Unit>()
        f.errorText = {
            localizedEntered.complete(Unit)
            localized.await()
            "obsolete failure"
        }
        f.failureOn = "get wifi.ssid"
        val old = launch { f.model.noteSessionReadiness() }
        drainUntil { localizedEntered.isCompleted }
        f.replaceService()
        f.failureOn = null
        f.handler = { command ->
            if (command == "get wifi.enabled") {
                newReplyEntered.complete(Unit)
                newReply.await()
            }
            f.reply(command)
        }
        f.model.noteSessionReadiness()
        localized.complete(Unit)
        drainUntil { newReplyEntered.isCompleted }
        assertTrue(f.model.state.value.isLoading)
        assertNull(f.model.state.value.errorMessage)
        newReply.complete(Unit)
        old.join()
        drainUntil { f.model.canEditNetwork && !f.model.state.value.isLoading }
        assertTrue(f.model.canEditNetwork)
        assertNull(f.model.state.value.errorMessage)
    }

    @Test
    fun engineChangeUpdatesRebootPendingAndPartialSaveKeepsEditorOpenForRetry() = runTest {
        val f = fixture()
        f.model.noteSessionReadiness()
        f.model.setEditorOpen(true)
        f.model.loadEditor()
        assertTrue(f.model.stateStore.editorCredentialsLoaded)
        f.model.editSsid("UpdatedNet")
        f.model.editPassword("new-pass")
        f.failureOn = "set wifi.pwd new-pass"

        f.model.requestSave()
        assertTrue(f.model.state.value.editorOpen)
        assertEquals("localized failure", f.model.state.value.errorMessage)
        assertTrue(f.model.state.value.rebootPending)

        f.failureOn = null
        f.model.editPassword("retry-pass")
        f.model.requestSave()
        assertFalse(f.model.state.value.editorOpen)
        assertFalse(f.model.stateStore.editorCredentialsLoaded)
        assertEquals("UpdatedNet", f.model.state.value.networkName)
        assertTrue(f.commands.contains("set wifi.pwd retry-pass"))

        f.model.stateStore.onEngineRadioWifiChanged(
            radioId = checkNotNull(f.radioId),
            rebootPending = false,
        )
        runCurrent()
        assertFalse(f.model.state.value.rebootPending)
    }

    private companion object {
        const val WAIT_TIMEOUT_MS = 5_000L
        const val POLL_MS = 2L
    }
}
