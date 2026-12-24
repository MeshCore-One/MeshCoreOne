package one.meshcore.android

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.backup.ConnectionMethod
import one.meshcore.backup.DeviceDto
import one.meshcore.connection.ConnectionIntent
import one.meshcore.connection.clearLastConnection
import one.meshcore.model.Uuid
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConnectionServiceIntentInstrumentedTest {
    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private val application: MeshCoreApplication
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MeshCoreApplication

    private val context: Context get() = application

    @Before
    fun setUp() = runBlocking {
        ConnectionService.stop(context)
        awaitState("service stopped before test") { !serviceRunning() && !noticePresent() }
        application.appGraph.preferencesStore.clearLastConnection()
    }

    @After
    fun tearDown() = runBlocking {
        ConnectionService.stop(context)
        awaitState("service stopped after test") { !serviceRunning() && !noticePresent() }
        application.appGraph.preferencesStore.clearLastConnection()
    }

    @Test
    fun bootAndStickyRestartIntentClassificationMatchesContract() {
        assertTrue(shouldReconnectAfterStickyRestart(null))
        assertFalse(shouldReconnectAfterStickyRestart(Intent(context, ConnectionService::class.java)))
        assertTrue(shouldReconnectAfterBootStart(ACTION_BOOT_RECONNECT))
        assertFalse(shouldReconnectAfterBootStart(null))
        assertTrue(shouldStartConnectionAfterBoot(ACTION_BOOT_COMPLETED))
        assertTrue(shouldStartConnectionAfterBoot(ACTION_MY_PACKAGE_REPLACED))
        assertFalse(shouldStartConnectionAfterBoot(ACTION_BOOT_RECONNECT))
    }

    @Test
    fun explicitDisconnectCausesBootRestoreToRetireService() = runBlocking {
        application.appGraph.connectionIntentStore.persist(ConnectionIntent.UserDisconnected)
        ActivityScenario.launch(MainActivity::class.java).use {
            ConnectionService.startAfterBoot(context)
            awaitState("boot restore retires when user explicitly disconnected") {
                !serviceRunning() && !noticePresent()
            }
            assertTrue(application.appGraph.connectionIntentStore.restore().isUserDisconnected)
        }
    }

    @Test
    fun explicitStartStaysForegroundAndNoteWantsConnectionClearsDisconnectBit() = runBlocking {
        application.appGraph.connectionIntentStore.persist(ConnectionIntent.UserDisconnected)
        ActivityScenario.launch(MainActivity::class.java).use {
            assertTrue(ConnectionService.start(context))
            awaitState("explicit start remains foreground") { serviceForeground() && noticePresent() }
            assertTrue(application.appGraph.connectionIntentStore.restore().isUserDisconnected)

            withContext(Dispatchers.Main.immediate) {
                application.appGraph.radioTransport.noteWantsConnection()
            }
            assertFalse(application.appGraph.connectionIntentStore.restore().isUserDisconnected)
            assertTrue(serviceForeground())
        }
    }

    @Suppress("DEPRECATION")
    private fun serviceInfo(): ActivityManager.RunningServiceInfo? =
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
            .getRunningServices(Int.MAX_VALUE)
            .firstOrNull { it.service.className == ConnectionService::class.java.name }

    private fun serviceRunning(): Boolean = serviceInfo() != null

    private fun serviceForeground(): Boolean = serviceInfo()?.foreground == true

    private fun noticePresent(): Boolean = context.getSystemService(NotificationManager::class.java)
        .activeNotifications.any { it.id == ConnectionNotification.NOTIFICATION_ID }

    private suspend fun awaitState(description: String, condition: () -> Boolean) {
        val satisfied = withTimeoutOrNull(TIMEOUT_MS) {
            while (!condition()) delay(POLL_MS)
            true
        } ?: false
        assertTrue(description, satisfied)
    }

    private companion object {
        const val TIMEOUT_MS = 8_000L
        const val POLL_MS = 25L
    }
}

internal object ConnectionServiceIntentRadio {
    val DEVICE: Uuid = Uuid.normalized("A1000000-0000-4000-8000-000000000001")
    val RADIO: Uuid = Uuid.normalized("A2000000-0000-4000-8000-000000000002")
    const val NAME = "Service fixture"
    const val HANDLE = "A3000000-0000-4000-8000-000000000003"
    private const val KEY_LENGTH = 32
    private const val KEY_FILL = 0x31

    fun entity(): DeviceDto = DeviceDto(
        id = DEVICE,
        radioID = RADIO,
        publicKey = ByteArray(KEY_LENGTH) { KEY_FILL.toByte() },
        nodeName = NAME,
        firmwareVersion = 0,
        firmwareVersionString = "",
        manufacturerName = "",
        buildDate = "",
        maxContacts = 0,
        maxChannels = 0,
        frequency = 0,
        bandwidth = 0,
        spreadingFactor = 0,
        codingRate = 0,
        txPower = 0,
        maxTxPower = 0,
        latitude = 0.0,
        longitude = 0.0,
        blePin = 0,
        clientRepeat = false,
        pathHashMode = 0,
        manualAddContacts = false,
        autoAddConfig = 0,
        autoAddMaxHops = 0,
        multiAcks = 0,
        telemetryModeBase = 0,
        telemetryModeLoc = 0,
        telemetryModeEnv = 0,
        advertLocationPolicy = 0,
        lastConnected = 0.0,
        lastContactSync = 0,
        isActive = true,
        connectionMethods = listOf(ConnectionMethod.Bluetooth(Uuid.normalized(HANDLE), NAME)),
    )
}
