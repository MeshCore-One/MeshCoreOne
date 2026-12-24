package one.meshcore.android

import android.app.Application
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTextToSpeech
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StatusQuerySpeakerTest {
    @After
    fun tearDown() {
        shadowOf(Looper.getMainLooper()).idleFor(StatusQuerySpeaker.IDLE_SHUTDOWN_DELAY_MS, TimeUnit.MILLISECONDS)
        ShadowTextToSpeech.reset()
    }

    @Test
    fun speakFromBackgroundThreadRunsOnMainAndNeverSpeaksOnShutdownEngine() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val mainLooper = shadowOf(Looper.getMainLooper())
        val firstDoneCount = AtomicInteger(0)
        val worker = Thread {
            StatusQuerySpeaker.speak(context, "battery 80%") {
                firstDoneCount.incrementAndGet()
            }
        }
        worker.start()
        worker.join()

        mainLooper.idle()
        val firstTts = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertNotNull(firstTts)
        val firstShadow = shadowOf(firstTts)
        firstShadow.onInitListener.onInit(TextToSpeech.SUCCESS)
        mainLooper.idle()

        assertEquals(1, firstDoneCount.get())
        assertEquals(listOf("battery 80%"), firstShadow.spokenTextList)
        assertFalse(firstShadow.isShutdown)

        val warmDoneCount = AtomicInteger(0)
        StatusQuerySpeaker.speak(context, "signal good") { warmDoneCount.incrementAndGet() }
        mainLooper.idle()
        assertEquals(1, warmDoneCount.get())
        assertEquals(listOf("battery 80%", "signal good"), firstShadow.spokenTextList)
        assertFalse(firstShadow.isShutdown)

        mainLooper.idleFor(StatusQuerySpeaker.IDLE_SHUTDOWN_DELAY_MS, TimeUnit.MILLISECONDS)
        assertTrue(firstShadow.isShutdown)

        val afterShutdownDoneCount = AtomicInteger(0)
        val worker2 = Thread {
            StatusQuerySpeaker.speak(context, "reconnected") { afterShutdownDoneCount.incrementAndGet() }
        }
        worker2.start()
        worker2.join()
        mainLooper.idle()

        val secondTts = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertNotNull(secondTts)
        assertNotSame(firstTts, secondTts)
        val secondShadow = shadowOf(secondTts)
        secondShadow.onInitListener.onInit(TextToSpeech.SUCCESS)
        mainLooper.idle()

        assertEquals(1, afterShutdownDoneCount.get())
        assertEquals(listOf("battery 80%", "signal good"), firstShadow.spokenTextList)
        assertEquals(listOf("reconnected"), secondShadow.spokenTextList)
        assertFalse(secondShadow.isShutdown)
    }

    @Test
    fun failedInitRetiresEngineAndCompletesCallbackOnce() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val mainLooper = shadowOf(Looper.getMainLooper())
        val doneCount = AtomicInteger(0)

        StatusQuerySpeaker.speak(context, "status") { doneCount.incrementAndGet() }
        mainLooper.idle()
        val failedTts = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertNotNull(failedTts)
        val failedShadow = shadowOf(failedTts)
        failedShadow.onInitListener.onInit(TextToSpeech.ERROR)
        mainLooper.idle()

        assertEquals(1, doneCount.get())
        assertTrue(failedShadow.isShutdown)
        assertTrue(failedShadow.spokenTextList.isEmpty())

        StatusQuerySpeaker.speak(context, "retry status") {}
        mainLooper.idle()
        val retryTts = ShadowTextToSpeech.getLastTextToSpeechInstance()
        assertNotNull(retryTts)
        assertNotSame(failedTts, retryTts)
    }
}
