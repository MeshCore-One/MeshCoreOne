package one.meshcore.transport

import kotlinx.coroutines.delay
import kotlin.time.Duration

interface WakeLockGuard {
    suspend fun <T> withWakeLock(tag: String, timeout: Duration, block: suspend () -> T): T

    fun acquireLease(tag: String, timeout: Duration)
}

suspend fun <T> WakeLockGuard?.withOptionalWakeLock(tag: String, timeout: Duration, block: suspend () -> T): T =
    this?.withWakeLock(tag, timeout, block) ?: block()

interface WakefulScheduler {
    suspend fun awaitDelay(duration: Duration)

    fun elapsedRealtimeMillis(): Long = System.nanoTime() / NANOS_PER_MILLI

    object CoroutineDelay : WakefulScheduler {
        override suspend fun awaitDelay(duration: Duration) {
            delay(duration)
        }
    }

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
