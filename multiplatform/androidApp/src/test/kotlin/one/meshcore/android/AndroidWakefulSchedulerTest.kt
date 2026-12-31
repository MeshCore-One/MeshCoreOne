package one.meshcore.android

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import one.meshcore.transport.WakeLockGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidWakefulSchedulerTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun subThresholdDelayDoesNotScheduleAlarmManager() = runTest {
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(false)
        val guard = RecordingWakeLockGuard()
        val scheduler = AndroidWakefulScheduler(context, guard)
        val alarmManager = shadowOf(context.getSystemService(AlarmManager::class.java))

        scheduler.awaitDelay(1.seconds)
        scheduler.awaitDelay(9.seconds)

        assertTrue(alarmManager.scheduledAlarms.isEmpty())
        assertTrue(guard.acquiredTags.isEmpty())
    }

    @Test
    fun tenSecondAndThirtySecondDelaysWhileNonInteractiveScheduleAlarms() = runTest {
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(false)
        val guard = RecordingWakeLockGuard()
        val scheduler = AndroidWakefulScheduler(context, guard)
        val alarmManager = shadowOf(context.getSystemService(AlarmManager::class.java))

        for (delay in listOf(10.seconds, 30.seconds)) {
            val job = async { scheduler.awaitDelay(delay) }
            testScheduler.runCurrent()

            assertEquals(1, alarmManager.scheduledAlarms.size)
            val pending = alarmManager.scheduledAlarms.single().operation
            val scheduledIntent: Intent = shadowOf(pending).savedIntent
            context.sendBroadcast(scheduledIntent)
            shadowOf(Looper.getMainLooper()).idle()

            job.await()
            assertTrue(alarmManager.scheduledAlarms.isEmpty())
        }
        assertEquals(2, guard.acquiredTags.size)
    }

    @Test
    fun longDelayWhileInteractiveDoesNotScheduleAlarmManager() = runTest {
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        val guard = RecordingWakeLockGuard()
        val scheduler = AndroidWakefulScheduler(context, guard)
        val alarmManager = shadowOf(context.getSystemService(AlarmManager::class.java))

        scheduler.awaitDelay(60.seconds)

        assertTrue(alarmManager.scheduledAlarms.isEmpty())
        assertTrue(guard.acquiredTags.isEmpty())
    }

    @Test
    fun longDelaySchedulesAlarmAndWakesOnBroadcastWithWakeLockLease() = runTest {
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(false)
        val guard = RecordingWakeLockGuard()
        val scheduler = AndroidWakefulScheduler(context, guard)
        val alarmManager = shadowOf(context.getSystemService(AlarmManager::class.java))

        val job = async { scheduler.awaitDelay(60.seconds) }
        testScheduler.runCurrent()

        assertEquals(1, alarmManager.scheduledAlarms.size)
        val pending = alarmManager.scheduledAlarms.single().operation
        val scheduledIntent: Intent = shadowOf(pending).savedIntent
        context.sendBroadcast(scheduledIntent)
        shadowOf(Looper.getMainLooper()).idle()

        job.await()

        assertEquals(1, guard.acquiredTags.size)
        assertTrue(alarmManager.scheduledAlarms.isEmpty())
    }

    @Test
    fun cancellingLongDelayCancelsScheduledAlarm() = runTest {
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(false)
        val guard = RecordingWakeLockGuard()
        val scheduler = AndroidWakefulScheduler(context, guard)
        val alarmManager = shadowOf(context.getSystemService(AlarmManager::class.java))

        val job = async { scheduler.awaitDelay(60.seconds) }
        testScheduler.runCurrent()
        assertFalse(alarmManager.scheduledAlarms.isEmpty())

        job.cancelAndJoin()

        assertTrue(alarmManager.scheduledAlarms.isEmpty())
    }

    @Test
    fun interactiveLongDelayArmsAlarmWhenScreenTurnsOffMidDelay() = runTest {
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        val guard = RecordingWakeLockGuard()
        val scheduler = AndroidWakefulScheduler(context, guard)
        val alarmManager = shadowOf(context.getSystemService(AlarmManager::class.java))
        try {
            val job = async { scheduler.awaitDelay(60.seconds) }
            testScheduler.runCurrent()
            assertTrue(alarmManager.scheduledAlarms.isEmpty())

            shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(false)
            context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(1, alarmManager.scheduledAlarms.size)
            val pending = alarmManager.scheduledAlarms.single().operation
            context.sendBroadcast(shadowOf(pending).savedIntent)
            shadowOf(Looper.getMainLooper()).idle()

            job.await()
            assertEquals(1, guard.acquiredTags.size)
            assertTrue(alarmManager.scheduledAlarms.isEmpty())
        } finally {
            scheduler.close()
        }
    }

    @Test
    fun closeUnregistersReceiversAndRejectsPostCloseAwaitDelay() = runTest {
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(false)
        val guard = RecordingWakeLockGuard()
        val scheduler = AndroidWakefulScheduler(context, guard)
        val alarmManager = shadowOf(context.getSystemService(AlarmManager::class.java))

        val inFlight = async { scheduler.awaitDelay(60.seconds) }
        testScheduler.runCurrent()
        assertEquals(1, alarmManager.scheduledAlarms.size)

        scheduler.close()
        assertTrue(alarmManager.scheduledAlarms.isEmpty())
        val inFlightResult = runCatching { inFlight.await() }
        assertTrue(inFlightResult.exceptionOrNull() is CancellationException)

        val postClose = runCatching { scheduler.awaitDelay(60.seconds) }
        assertTrue(postClose.exceptionOrNull() is CancellationException)
        assertTrue(alarmManager.scheduledAlarms.isEmpty())
    }

    private class RecordingWakeLockGuard : WakeLockGuard {
        val acquiredTags = mutableListOf<String>()

        override suspend fun <T> withWakeLock(tag: String, timeout: Duration, block: suspend () -> T): T {
            acquiredTags += tag
            return block()
        }

        override fun acquireLease(tag: String, duration: Duration) {
            acquiredTags += tag
        }
    }
}
