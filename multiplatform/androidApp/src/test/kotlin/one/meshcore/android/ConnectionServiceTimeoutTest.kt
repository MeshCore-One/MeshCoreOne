package one.meshcore.android

import android.Manifest
import android.app.NotificationManager
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Build
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE],
    application = MeshCoreApplication::class,
    instrumentedPackages = ["org.maplibre.android"],
    shadows = [ShadowMapLibre::class],
)
class ConnectionServiceTimeoutTest {
    @After
    fun resetServiceState() {
        ConnectionService.coordinator = ConnectionServiceCoordinator()
    }

    @Test
    fun queuedStartBeforeStopWhileRunningRetiresInsteadOfResurrectingStickyService() {
        val app = RuntimeEnvironment.getApplication() as MeshCoreApplication
        val shadowApp = shadowOf(app)

        val initialController = Robolectric.buildService(ConnectionService::class.java).create()
        val lateController = Robolectric.buildService(ConnectionService::class.java).create()
        val freshController = Robolectric.buildService(ConnectionService::class.java).create()
        try {
            assertEquals(Service.START_STICKY, initialController.get().onStartCommand(null, 0, 1))
            assertTrue(ConnectionService.coordinator.snapshot.third)

            assertTrue(ConnectionService.start(app))
            val queuedStartIntent = shadowApp.nextStartedService
            assertNotNull("Positive witness: startForegroundService queued an intent", queuedStartIntent)

            ConnectionService.stop(app)
            assertNotNull("Positive witness: stopService issued for running instance", shadowApp.nextStoppedService)
            assertFalse(ConnectionService.coordinator.snapshot.third)

            val lateResult = lateController.get().onStartCommand(queuedStartIntent, 0, 2)
            assertEquals(Service.START_NOT_STICKY, lateResult)
            assertTrue(shadowOf(lateController.get()).isStoppedBySelf)
            assertFalse(ConnectionService.coordinator.snapshot.third)

            assertTrue(ConnectionService.start(app))
            val freshStartIntent = shadowApp.nextStartedService
            assertNotNull("Positive witness: fresh start queued after stop", freshStartIntent)

            val freshResult = freshController.get().onStartCommand(freshStartIntent, 0, 3)
            assertEquals(Service.START_STICKY, freshResult)
            assertFalse(shadowOf(freshController.get()).isStoppedBySelf)
            assertTrue(ConnectionService.coordinator.snapshot.third)
        } finally {
            initialController.destroy()
            lateController.destroy()
            freshController.destroy()
        }
    }

    @Test
    fun stalePreStopStartDoesNotConsumeNewerPendingStartSlot() {
        val app = RuntimeEnvironment.getApplication() as MeshCoreApplication
        val shadowApp = shadowOf(app)

        val firstController = Robolectric.buildService(ConnectionService::class.java).create()
        val staleSecondController = Robolectric.buildService(ConnectionService::class.java).create()
        val thirdController = Robolectric.buildService(ConnectionService::class.java).create()
        try {
            assertTrue(ConnectionService.start(app))
            val start1Intent = shadowApp.nextStartedService
            assertNotNull("Positive witness: start #1 queued", start1Intent)
            assertEquals(Service.START_STICKY, firstController.get().onStartCommand(start1Intent, 0, 1))
            assertEquals(Triple(0, false, true), ConnectionService.coordinator.snapshot)

            assertTrue(ConnectionService.start(app))
            val start2Intent = shadowApp.nextStartedService
            assertNotNull("Positive witness: start #2 queued while running", start2Intent)

            ConnectionService.stop(app)
            assertNotNull("Positive witness: stopService issued for running instance", shadowApp.nextStoppedService)
            assertEquals(Triple(0, false, false), ConnectionService.coordinator.snapshot)

            assertTrue(ConnectionService.start(app))
            val start3Intent = shadowApp.nextStartedService
            assertNotNull("Positive witness: start #3 queued after stop", start3Intent)
            assertEquals(Triple(1, false, false), ConnectionService.coordinator.snapshot)

            val stale2Result = staleSecondController.get().onStartCommand(start2Intent, 0, 2)
            assertEquals(Service.START_NOT_STICKY, stale2Result)
            assertTrue(shadowOf(staleSecondController.get()).isStoppedBySelf)
            assertEquals(Triple(1, false, false), ConnectionService.coordinator.snapshot)

            ConnectionService.stop(app)
            assertNull(
                "stopService must be deferred while start #3 is still unpromoted",
                shadowApp.nextStoppedService,
            )
            assertEquals(Triple(1, true, false), ConnectionService.coordinator.snapshot)

            val thirdResult = thirdController.get().onStartCommand(start3Intent, 0, 3)
            assertEquals(Service.START_NOT_STICKY, thirdResult)
            assertTrue(shadowOf(thirdController.get()).isStoppedBySelf)
            assertEquals(Triple(0, false, false), ConnectionService.coordinator.snapshot)

            ConnectionService.stop(app)
            assertNotNull("Subsequent stop must not be wedged after start #3 retired", shadowApp.nextStoppedService)
        } finally {
            firstController.destroy()
            staleSecondController.destroy()
            thirdController.destroy()
        }
    }

    @Test
    fun onTimeoutApi34StopsForegroundCancelsOngoingAndPostsReconnectPrompt() {
        val app = RuntimeEnvironment.getApplication() as MeshCoreApplication
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notificationManager = app.getSystemService(NotificationManager::class.java)
        val shadowNotificationManager = shadowOf(notificationManager)

        val controller = Robolectric.buildService(ConnectionService::class.java).create()
        val service = controller.get()
        try {
            service.onTimeout(startId = 7)

            assertTrue(shadowOf(service).isStoppedBySelf)
            assertTrue(
                "expected reconnect prompt notification after FGS timeout",
                shadowNotificationManager.allNotifications.any {
                    it.channelId == MessageNotificationChannels.CONNECTION_ALERTS_CHANNEL_ID
                },
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun onTimeoutApi35StopsForegroundAndPostsReconnectPrompt() {
        val app = RuntimeEnvironment.getApplication() as MeshCoreApplication
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notificationManager = app.getSystemService(NotificationManager::class.java)
        val shadowNotificationManager = shadowOf(notificationManager)

        val controller = Robolectric.buildService(ConnectionService::class.java).create()
        val service = controller.get()
        try {
            service.onTimeout(
                startId = 9,
                fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )

            assertTrue(shadowOf(service).isStoppedBySelf)
            assertTrue(
                "expected reconnect prompt notification after API 35 FGS timeout",
                shadowNotificationManager.allNotifications.any {
                    it.channelId == MessageNotificationChannels.CONNECTION_ALERTS_CHANNEL_ID
                },
            )
        } finally {
            controller.destroy()
        }
    }
}
