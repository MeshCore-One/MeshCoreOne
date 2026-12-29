package one.meshcore.android

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.ParcelFileDescriptor
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.connection.BleMac
import one.meshcore.connection.ConnectionIntent
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.clearLastConnection
import one.meshcore.connection.lastConnectedDeviceHandle
import one.meshcore.connection.lastConnectedRadioId
import one.meshcore.connection.persistOfflineScopeIfAbsent
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConnectionServiceInstrumentedTest {
    @get:Rule
    val bluetoothPermission: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.BLUETOOTH_CONNECT)

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun manifestDeclaresConnectedDeviceForegroundType() {
        val component = ComponentName(context, ConnectionService::class.java)
        val info = context.packageManager.getServiceInfo(component, PackageManager.GET_META_DATA)
        assertTrue(
            "service must declare the connectedDevice foreground type",
            info.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE != 0,
        )
    }

    @Test
    fun notificationBuildsForEveryConnectionState() {
        ConnectionNotification.ensureChannel(context)
        listOf(
            RadioConnectionState.Disconnected.Idle,
            RadioConnectionState.Disconnected.Waiting,
            RadioConnectionState.Connecting("AA:BB:CC:DD:EE:FF"),
            RadioConnectionState.Syncing("AA:BB:CC:DD:EE:FF"),
            RadioConnectionState.Ready("AA:BB:CC:DD:EE:FF"),
            RadioConnectionState.BondLost(BleMac.parse("AA:BB:CC:DD:EE:FF")),
        ).forEach { state ->
            assertNotNull(ConnectionNotification.build(context, ConnectionNotification.Content(state)))
        }
    }

    @Test
    fun theConnectionNotificationIsOngoingAndHasNoDeleteIntent() {
        ConnectionNotification.ensureChannel(context)
        val notification = ConnectionNotification.build(
            context,
            ConnectionNotification.Content(RadioConnectionState.Disconnected.Idle),
        )
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(notification.deleteIntent == null)
    }

    @Test
    fun serviceStaysUpWhileTheActivityIsStoppedAndTheDeviceIdles() = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ConnectionService.start(context)
            assertTrue("service should start before the activity stops", awaitRunning(expected = true))
            scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue("service should stay up after the activity stops", awaitRunning(expected = true))
            try {
                shell("cmd deviceidle force-idle")
                assertTrue("service should stay up while the device is idle", awaitRunning(expected = true))
            } finally {
                shell("cmd deviceidle unforce")
                ConnectionService.stop(context)
                assertTrue("service should stop after idle", awaitRunning(expected = false))
            }
        }
    }

    @Test
    fun serviceStartsOnConnectSurvivesRecreationAndStopsOnDisconnect() = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            ConnectionService.start(context)
            assertTrue("service should start on the connect intent", awaitRunning(expected = true))

            scenario.recreate()
            assertTrue("service should survive an Activity recreation", awaitRunning(expected = true))

            ConnectionService.stop(context)
            assertTrue("service should stop on the disconnect intent", awaitRunning(expected = false))
        }
    }

    @Suppress("DEPRECATION")
    private fun isServiceRunning(): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val target = ConnectionService::class.java.name
        return manager.getRunningServices(Int.MAX_VALUE).any { it.service.className == target }
    }

    private suspend fun awaitRunning(expected: Boolean): Boolean {
        val settled = withTimeoutOrNull(TIMEOUT_MS) {
            while (isServiceRunning() != expected) delay(POLL_MS)
            true
        }
        return settled == true
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val POLL_MS = 50L
    }
}

private fun shell(command: String): String {
    val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
}

@RunWith(AndroidJUnit4::class)
class ConnectionServiceNoTargetInstrumentedTest {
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
        assertTrue("service stopped before test", awaitServiceAbsent())
        application.appGraph.preferencesStore.clearLastConnection()
        application.appGraph.connectionIntentStore.persist(ConnectionIntent.None)
    }

    @After
    fun tearDown() = runBlocking {
        ConnectionService.stop(context)
        assertTrue("service stopped after test", awaitServiceAbsent())
        application.appGraph.preferencesStore.clearLastConnection()
    }

    @Test
    fun freshActivationDoesNotStartAnAutomaticService() = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use {
            assertTrue("no-target automatic service is absent", awaitServiceAbsent())
            assertNoSavedTarget()
        }
    }

    @Test
    fun offlineScopeIsNotAnAutomaticConnectionTarget() = runBlocking {
        application.appGraph.preferencesStore.persistOfflineScopeIfAbsent(
            ConnectionServiceIntentRadio.RADIO,
            ConnectionServiceIntentRadio.NAME,
        )
        ActivityScenario.launch(MainActivity::class.java).use {
            assertTrue("no-target automatic service is absent", awaitServiceAbsent())
            assertNoSavedTarget()
        }
    }

    @Test
    fun anEmptyBootRestorationRetiresItsService() = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use {
            ConnectionService.startAfterBoot(context)
            assertTrue("no-target boot restoration retires its service", awaitServiceAbsent())
            assertNoSavedTarget()
        }
    }

    private suspend fun assertNoSavedTarget() {
        assertNull(application.appGraph.preferencesStore.lastConnectedRadioId())
        assertNull(application.appGraph.preferencesStore.lastConnectedDeviceHandle())
        assertFalse(application.appGraph.connectionIntentStore.restore().isUserDisconnected)
    }

    private suspend fun awaitServiceAbsent(): Boolean = withTimeoutOrNull(TIMEOUT_MS) {
        while (serviceOrNoticePresent()) delay(POLL_MS)
        true
    } == true

    @Suppress("DEPRECATION")
    private fun serviceOrNoticePresent(): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val service = manager.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == ConnectionService::class.java.name
        }
        val notifications = context.getSystemService(NotificationManager::class.java)
        return service || notifications.activeNotifications.any { it.id == ConnectionNotification.NOTIFICATION_ID }
    }

    companion object {
        private const val TIMEOUT_MS = 8_000L
        private const val POLL_MS = 50L
    }
}
