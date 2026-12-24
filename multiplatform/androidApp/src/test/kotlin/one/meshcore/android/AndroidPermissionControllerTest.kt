package one.meshcore.android

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import one.meshcore.ui.OnboardingPermission
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AndroidPermissionControllerTest {
    @Test
    @Config(sdk = [31])
    fun requestAndAwaitReturnsTrueImmediatelyWhenManifestListEmptyOrAlreadyGranted() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cache = AskedPermissionsCache(context = context, scope = TestScope(StandardTestDispatcher(testScheduler)))
        val controllerBuilder = Robolectric.buildActivity(ComponentActivity::class.java)
        val controller = AndroidPermissionController(activity = controllerBuilder.get(), cache = cache)
        controllerBuilder.setup()

        assertTrue(controller.requestAndAwait(OnboardingPermission.NOTIFICATIONS))

        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
        )
        assertTrue(controller.requestAndAwait(OnboardingPermission.BLUETOOTH))
    }

    @Test
    @Config(sdk = [33])
    fun requestAndAwaitResolvesOnGrantAndDenialIgnoresUnrelatedAndCompletesSupersededWaiter() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).denyPermissions(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        val cache = AskedPermissionsCache(context = context, scope = TestScope(StandardTestDispatcher(testScheduler)))
        fun createController(): Pair<AndroidPermissionController, ComponentActivity> {
            val builder = Robolectric.buildActivity(ComponentActivity::class.java)
            val controller = AndroidPermissionController(activity = builder.get(), cache = cache)
            val activity = builder.setup().get()
            return controller to activity
        }

        val (deniedController, deniedActivity) = createController()
        val deniedResult = CompletableDeferred<Boolean>()
        val deniedJob = launch {
            deniedResult.complete(deniedController.requestAndAwait(OnboardingPermission.BLUETOOTH))
        }
        advanceUntilIdle()
        val btReq = shadowOf(deniedActivity).lastRequestedPermission
        assertNotNull(btReq)
        deniedActivity.onRequestPermissionsResult(
            btReq.requestCode,
            btReq.requestedPermissions,
            IntArray(btReq.requestedPermissions.size) { PackageManager.PERMISSION_DENIED },
        )
        ShadowLooper.idleMainLooper()
        assertFalse(deniedResult.await())
        deniedJob.join()

        val (grantedController, grantedActivity) = createController()
        val grantedResult = CompletableDeferred<Boolean>()
        val grantedJob = launch {
            grantedResult.complete(grantedController.requestAndAwait(OnboardingPermission.NOTIFICATIONS))
        }
        advanceUntilIdle()
        val notifReq = shadowOf(grantedActivity).lastRequestedPermission
        assertNotNull(notifReq)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        grantedActivity.onRequestPermissionsResult(
            notifReq.requestCode,
            notifReq.requestedPermissions,
            intArrayOf(PackageManager.PERMISSION_GRANTED),
        )
        ShadowLooper.idleMainLooper()
        assertTrue(grantedResult.await())
        grantedJob.join()

        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val (waitController, waitActivity) = createController()
        val pendingNotif = CompletableDeferred<Boolean>()
        val pendingJob = launch {
            pendingNotif.complete(waitController.requestAndAwait(OnboardingPermission.NOTIFICATIONS))
        }
        advanceUntilIdle()
        assertFalse(pendingNotif.isCompleted)
        val notifReq2 = shadowOf(waitActivity).lastRequestedPermission
        assertNotNull(notifReq2)
        val notifStarted = shadowOf(waitActivity).nextStartedActivityForResult
        waitController.request(OnboardingPermission.LOCATION)
        ShadowLooper.idleMainLooper()
        assertFalse(pendingNotif.isCompleted)

        val queuedBt = CompletableDeferred<Boolean>()
        val queuedJob = launch {
            queuedBt.complete(waitController.requestAndAwait(OnboardingPermission.BLUETOOTH))
        }
        advanceUntilIdle()
        assertFalse(pendingNotif.isCompleted)
        assertFalse(queuedBt.isCompleted)

        if (notifStarted != null) {
            val resultData = Intent().apply {
                putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES", notifReq2.requestedPermissions)
                putExtra(
                    "android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS",
                    IntArray(notifReq2.requestedPermissions.size) { PackageManager.PERMISSION_DENIED },
                )
            }
            shadowOf(waitActivity).receiveResult(notifStarted.intent, Activity.RESULT_OK, resultData)
        } else {
            waitActivity.onRequestPermissionsResult(
                notifReq2.requestCode,
                notifReq2.requestedPermissions,
                IntArray(notifReq2.requestedPermissions.size) { PackageManager.PERMISSION_DENIED },
            )
        }
        ShadowLooper.idleMainLooper()
        advanceUntilIdle()
        assertFalse(pendingNotif.await())
        pendingJob.join()

        val btQueuedReq = shadowOf(waitActivity).lastRequestedPermission
        assertTrue(Manifest.permission.BLUETOOTH_SCAN in btQueuedReq.requestedPermissions)
        assertFalse(queuedBt.isCompleted)
        shadowOf(app).grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
        )
        waitActivity.onRequestPermissionsResult(
            btQueuedReq.requestCode,
            btQueuedReq.requestedPermissions,
            IntArray(btQueuedReq.requestedPermissions.size) { PackageManager.PERMISSION_GRANTED },
        )
        ShadowLooper.idleMainLooper()
        advanceUntilIdle()
        assertTrue(queuedBt.await())
        queuedJob.join()
    }

    @Test
    @Config(sdk = [33])
    fun pendingLocationStateSurvivesActivityRecreation() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        val cache = AskedPermissionsCache(context = context, scope = TestScope(StandardTestDispatcher(testScheduler)))
        val firstBuilder = Robolectric.buildActivity(ComponentActivity::class.java)
        val firstController = AndroidPermissionController(activity = firstBuilder.get(), cache = cache)
        val firstActivity = firstBuilder.setup().get()

        firstController.request(OnboardingPermission.LOCATION)
        val saved = android.os.Bundle()
        firstBuilder.saveInstanceState(saved)
        firstBuilder.pause().stop().destroy()

        var locationResultCalls = 0
        val secondBuilder = Robolectric.buildActivity(ComponentActivity::class.java)
        AndroidPermissionController(
            activity = secondBuilder.get(),
            cache = cache,
            onLocationPermissionResult = { locationResultCalls += 1 },
        )
        val secondActivity = secondBuilder.create(saved).start().resume().get()
        val req = shadowOf(firstActivity).lastRequestedPermission
        secondActivity.onRequestPermissionsResult(
            req.requestCode,
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            intArrayOf(PackageManager.PERMISSION_DENIED, PackageManager.PERMISSION_DENIED),
        )
        ShadowLooper.idleMainLooper()
        assertTrue(locationResultCalls > 0)
    }

    @Test
    fun pausedIoDispatcherDefersDiskReadAndAwaitWarmupPreventsRefusalMisclassification() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences(ASKED_PERMISSIONS_PREFS_FILE, Context.MODE_PRIVATE)
            .edit(commit = true) {
                clear()
                putBoolean(OnboardingPermission.LOCATION.name, true)
            }

        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val cacheScope = TestScope(testScheduler)
        val cache = AskedPermissionsCache(
            context = context,
            scope = cacheScope,
            ioDispatcher = ioDispatcher,
        )

        val controllerBuilder = Robolectric.buildActivity(ComponentActivity::class.java)
        val controller = AndroidPermissionController(
            activity = controllerBuilder.get(),
            cache = cache,
        )
        controllerBuilder.setup()

        controller.refresh()
        assertFalse(cache.isWarmedUp())
        assertFalse(OnboardingPermission.LOCATION in controller.state.value.determined)

        advanceUntilIdle()
        controller.awaitWarmup()
        assertTrue(cache.isWarmedUp())
        assertTrue(OnboardingPermission.LOCATION in controller.state.value.determined)
    }
}
