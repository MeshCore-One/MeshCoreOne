package one.meshcore.android

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import one.meshcore.transport.WakeLockGuard
import one.meshcore.transport.WakefulScheduler
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class AndroidWakefulScheduler(
    context: Context,
    private val wakeLockGuard: WakeLockGuard = AndroidWakeLockGuard(context),
) : WakefulScheduler,
    Closeable {
    private class PendingWaiter(
        val requestId: Int,
        val deadlineElapsedMs: Long,
        val signal: CompletableDeferred<Unit> = CompletableDeferred(),
    ) {
        var pendingIntent: PendingIntent? = null
    }

    private val appContext = context.applicationContext
    private val alarmManager = appContext.getSystemService(AlarmManager::class.java)
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    private val instanceAction = "$ACTION_WAKEFUL_TICK.${nextInstanceId.incrementAndGet()}"
    private val nextRequestId = AtomicInteger(0)
    private val closed = AtomicBoolean(false)
    private val receiverLock = Any()
    private var receiverRegistered = false
    private val waiters = ConcurrentHashMap<Int, PendingWaiter>()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val requestId = intent?.getIntExtra(EXTRA_REQUEST_ID, INVALID_REQUEST_ID) ?: INVALID_REQUEST_ID
            if (requestId == INVALID_REQUEST_ID) return
            wakeLockGuard.acquireLease(WAKE_TICK_LOCK_TAG, ALARM_WAKE_LEASE)
            waiters.remove(requestId)?.signal?.complete(Unit)
        }
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_OFF || closed.get()) return
            for (waiter in waiters.values) {
                scheduleAlarmForWaiter(waiter)
            }
        }
    }

    override fun elapsedRealtimeMillis(): Long = SystemClock.elapsedRealtime()

    override suspend fun awaitDelay(duration: Duration) {
        val millis = duration.inWholeMilliseconds
        if (millis <= 0L) return
        if (closed.get()) throw CancellationException("AndroidWakefulScheduler closed")
        if (millis < ALARM_THRESHOLD_MILLIS || alarmManager == null) {
            delay(duration)
            return
        }
        if (!ensureReceiverRegistered()) throw CancellationException("AndroidWakefulScheduler closed")
        val requestId = nextRequestId.incrementAndGet()
        val waiter = PendingWaiter(
            requestId = requestId,
            deadlineElapsedMs = SystemClock.elapsedRealtime() + millis,
        )
        waiters[requestId] = waiter
        if (closed.get()) {
            waiters.remove(requestId, waiter)
            throw CancellationException("AndroidWakefulScheduler closed")
        }
        // Only arm AlarmManager when non-interactive (or on screen-off) so interactive delays
        // avoid burning Doze's 9-minute alarm quota while still waking if the screen turns off.
        if (powerManager?.isInteractive != true) {
            scheduleAlarmForWaiter(waiter)
        }
        try {
            coroutineScope {
                val awakeDelayJob = launch {
                    delay(duration)
                    waiter.signal.complete(Unit)
                }
                try {
                    waiter.signal.await()
                } finally {
                    awakeDelayJob.cancel()
                }
            }
        } finally {
            waiters.remove(requestId, waiter)
            cancelAlarmForWaiter(waiter)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(receiverLock) {
            if (receiverRegistered) {
                runCatching { appContext.unregisterReceiver(receiver) }
                runCatching { appContext.unregisterReceiver(screenOffReceiver) }
                receiverRegistered = false
            }
        }
        val iterator = waiters.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            iterator.remove()
            val waiter = entry.value
            cancelAlarmForWaiter(waiter)
            waiter.signal.cancel(CancellationException("AndroidWakefulScheduler closed"))
        }
    }

    private fun scheduleAlarmForWaiter(waiter: PendingWaiter) {
        val manager = alarmManager ?: return
        synchronized(waiter) {
            if (closed.get() || waiter.signal.isCompleted || waiter.pendingIntent != null) return
            if (waiter.deadlineElapsedMs <= SystemClock.elapsedRealtime()) {
                wakeLockGuard.acquireLease(WAKE_TICK_LOCK_TAG, ALARM_WAKE_LEASE)
                waiter.signal.complete(Unit)
                return
            }
            val intent = Intent(instanceAction)
                .setPackage(appContext.packageName)
                .apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        identifier = "$instanceAction:${waiter.requestId}"
                    }
                }
                .putExtra(EXTRA_REQUEST_ID, waiter.requestId)
            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                waiter.requestId,
                intent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
            )
            val scheduled = try {
                manager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    waiter.deadlineElapsedMs,
                    pendingIntent,
                )
                true
            } catch (_: SecurityException) {
                false
            }
            if (scheduled) {
                waiter.pendingIntent = pendingIntent
            } else {
                pendingIntent.cancel()
            }
        }
    }

    private fun cancelAlarmForWaiter(waiter: PendingWaiter) {
        val pendingIntent = synchronized(waiter) {
            waiter.pendingIntent.also { waiter.pendingIntent = null }
        } ?: return
        alarmManager?.cancel(pendingIntent)
        pendingIntent.cancel()
    }

    private fun ensureReceiverRegistered(): Boolean = synchronized(receiverLock) {
        if (closed.get()) return false
        if (receiverRegistered) return true
        ContextCompat.registerReceiver(
            appContext,
            receiver,
            IntentFilter(instanceAction),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            appContext,
            screenOffReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true
        true
    }

    companion object {
        internal const val ALARM_THRESHOLD_MILLIS = 10_000L
        private const val ACTION_WAKEFUL_TICK = "one.meshcore.android.ACTION_WAKEFUL_TICK"
        private const val EXTRA_REQUEST_ID = "request_id"
        private const val INVALID_REQUEST_ID = -1
        private const val WAKE_TICK_LOCK_TAG = "meshcore:wakeful-tick"
        private val ALARM_WAKE_LEASE = 3_000.milliseconds
        private val nextInstanceId = AtomicInteger(0)
    }
}
