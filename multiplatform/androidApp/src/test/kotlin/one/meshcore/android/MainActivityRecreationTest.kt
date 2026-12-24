package one.meshcore.android

import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.text.SpannableString
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import one.meshcore.prefs.PersistenceKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class MainActivityRecreationTest {
    @Test
    fun launchAndRecreatePreservesSplashOnboardingStateAfterProcessDeathHydration() {
        val app = ApplicationProvider.getApplicationContext<MeshCoreApplication>()
        runBlocking {
            app.appGraph.preferencesStore.putBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING, true)
            app.appGraph.appSessionCoordinator.awaitInitialOfflineData()
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.moveToState(Lifecycle.State.RESUMED)
            shadowOf(Looper.getMainLooper()).idleFor(HYDRATION_WAIT_MS, TimeUnit.MILLISECONDS)

            val savedBundle = Bundle()
            scenario.onActivity { activity ->
                InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(activity, savedBundle)
                assertTrue(app.appGraph.appSessionCoordinator.isInitialOfflineDataLoaded)
            }
            assertTrue(savedBundle.getBoolean(MainActivity.KEY_INITIAL_ONBOARDING_COMPLETE))

            scenario.recreate()
            scenario.moveToState(Lifecycle.State.RESUMED)
            shadowOf(Looper.getMainLooper()).idleFor(HYDRATION_WAIT_MS, TimeUnit.MILLISECONDS)

            scenario.onActivity { recreated ->
                val observer = (recreated.application as MeshCoreApplication).appGraph.appSessionCoordinator
                assertTrue(observer.isInitialOfflineDataLoaded)
            }
        }
    }

    @Test
    fun extractIncomingTextShareReadsSpannableExtraAndClipDataFallback() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val spannableIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, SpannableString("hello mesh"))
        }
        assertEquals("hello mesh", extractIncomingTextShare(spannableIntent, context))

        val clipIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            clipData = ClipData.newPlainText("share", SpannableString("clip mesh"))
        }
        assertEquals("clip mesh", extractIncomingTextShare(clipIntent, context))
    }

    private companion object {
        const val HYDRATION_WAIT_MS = 200L
    }
}
