package one.meshcore.ui

import android.app.Activity
import android.view.Window
import android.view.WindowManager
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScopedSecureWindowEffectTest {
    @Test
    fun overlappingAcquiresPreserveFlagSecureUntilFinalRelease() {
        val activityWindow = Robolectric.buildActivity(Activity::class.java).setup().get().window
        val dialogWindow = Robolectric.buildActivity(Activity::class.java).setup().get().window
        val counter = SecureWindowRefCounter()

        assertFalse(activityWindow.isSecure())
        assertFalse(dialogWindow.isSecure())

        counter.acquire(activityWindow)
        counter.acquire(dialogWindow)
        counter.acquire(activityWindow)
        assertTrue(activityWindow.isSecure())
        assertTrue(dialogWindow.isSecure())

        counter.release(dialogWindow)
        counter.release(activityWindow)
        assertFalse(dialogWindow.isSecure())
        assertTrue(activityWindow.isSecure())

        counter.release(activityWindow)
        assertFalse(activityWindow.isSecure())
    }

    @Test
    fun preExistingFlagSecureIsNotClearedOnRelease() {
        val window = Robolectric.buildActivity(Activity::class.java).setup().get().window
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val counter = SecureWindowRefCounter()

        counter.acquire(window)
        counter.release(window)

        assertTrue(window.isSecure())
    }

    private fun Window.isSecure(): Boolean = (attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
}
