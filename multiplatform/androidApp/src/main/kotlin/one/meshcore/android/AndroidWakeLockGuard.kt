package one.meshcore.android

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import one.meshcore.transport.WakeLockGuard
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

class AndroidWakeLockGuard(context: Context, private val elapsedMillis: () -> Long = SystemClock::elapsedRealtime) :
    WakeLockGuard {
    private val powerManager = context.applicationContext.getSystemService(PowerManager::class.java)
    private val leaseLocks = ConcurrentHashMap<String, LeaseEntry>()

    private class LeaseEntry(val lock: PowerManager.WakeLock) {
        @Volatile
        var expiresAtElapsedMs: Long = 0L
    }

    override suspend fun <T> withWakeLock(tag: String, timeout: Duration, block: suspend () -> T): T {
        val timeoutMs = timeout.inWholeMilliseconds
        if (timeoutMs <= 0L) return block()
        val wakeLock = runCatching {
            powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)?.apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        }.getOrNull()
        return try {
            block()
        } finally {
            if (wakeLock != null && wakeLock.isHeld) {
                runCatching { wakeLock.release() }
            }
        }
    }

    override fun acquireLease(tag: String, timeout: Duration) {
        val timeoutMs = timeout.inWholeMilliseconds
        if (timeoutMs <= 0L) return
        val manager = powerManager ?: return
        val entry = runCatching {
            leaseLocks.computeIfAbsent(tag) {
                LeaseEntry(
                    manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
                        setReferenceCounted(false)
                    },
                )
            }
        }.getOrNull() ?: return
        synchronized(entry) {
            val now = elapsedMillis()
            val remaining = entry.expiresAtElapsedMs - now
            if (remaining > timeoutMs / 2L && entry.lock.isHeld) {
                return
            }
            if (runCatching { entry.lock.acquire(timeoutMs) }.isSuccess) {
                entry.expiresAtElapsedMs = now + timeoutMs
            }
        }
    }
}
