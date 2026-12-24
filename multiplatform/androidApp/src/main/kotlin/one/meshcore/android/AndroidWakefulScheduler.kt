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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import one.meshcore.transport.WakeLockGuard
import one.meshcore.transport.WakefulScheduler
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class AndroidWakefulScheduler(
    context: Context,
    private val wakeLockGuard: WakeLockGuard = AndroidWakeLockGuard(context),
) : WakefulScheduler,
    Closeable {
    private val appContext = context.applicationContext
    private val alarmManager = appContext.getSystemService(AlarmManager::class.java)
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    private val instanceAction = "$ACTION_WAKEFUL_TICK.${nextInstanceId.incrementAndGet()}"
    private val nextRequestId = AtomicInteger(0)
    private val receiverLock = Any()
    private var receiverRegistered = false
    private val waiters = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val requestId = intent?.getIntExtra(EXTRA_REQUEST_ID, INVALID_REQUEST_ID) ?: INVALID_REQUEST_ID
            if (requestId == INVALID_REQUEST_ID) return
            wakeLockGuard.acquireLease(WAKE_TICK_LOCK_TAG, ALARM_WAKE_LEASE)
            waiters.remove(requestId)?.complete(Unit)
        }
    }

    override fun elapsedRealtimeMillis(): Long = SystemClock.elapsedRealtime()

    override suspend fun awaitDelay(duration: Duration) {
        val millis = duration.inWholeMilliseconds
        if (millis <= 0L) return
        if (millis < ALARM_THRESHOLD_MILLIS || alarmManager == null || powerManager?.isInteractive == true) {
            delay(duration)
            return
        }
        ensureReceiverRegistered()
        val requestId = nextRequestId.incrementAndGet()
        val signal = CompletableDeferred<Unit>()
        waiters[requestId] = signal
        val intent = Intent(instanceAction)
            .setPackage(appContext.packageName)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    identifier = "$instanceAction:$requestId"
                }
            }
            .putExtra(EXTRA_REQUEST_ID, requestId)
        val pendingIntent = PendingIntent.getBroadcast(
            appContext,
            requestId,
            intent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
        )
        val scheduled = try {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + millis,
                pendingIntent,
            )
            true
        } catch (_: SecurityException) {
            false
        }
        if (!scheduled) {
            waiters.remove(requestId)
            pendingIntent.cancel()
            delay(duration)
            return
        }
        try {
            coroutineScope {
                val awakeDelayJob = launch {
                    delay(duration)
                    signal.complete(Unit)
                }
                try {
                    signal.await()
                } finally {
                    awakeDelayJob.cancel()
                }
            }
        } finally {
            waiters.remove(requestId)
            alarmManager.cancel(pendingIntent)
            pendingIntent.cancel()
        }
    }

    override fun close() {
        synchronized(receiverLock) {
            if (receiverRegistered) {
                runCatching { appContext.unregisterReceiver(receiver) }
                receiverRegistered = false
            }
        }
        val iterator = waiters.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            iterator.remove()
            entry.value.cancel()
        }
    }

    private fun ensureReceiverRegistered() {
        synchronized(receiverLock) {
            if (receiverRegistered) return
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(instanceAction),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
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
