package one.meshcore.rust

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import one.meshcore.rust.bridge.RustBridgeClock
import one.meshcore.transport.WakefulScheduler
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration

class ControllableRustClock(initialMonoMs: Long = 1_000L, initialUnixSecs: UInt = DEFAULT_UNIX_SECS) :
    RustBridgeClock {
    private val mono = AtomicLong(initialMonoMs)
    private val unix = AtomicInteger(initialUnixSecs.toInt())
    internal val monoFlow = MutableStateFlow(initialMonoMs.toULong())

    override fun monotonicMs(): ULong = mono.get().toULong()

    override fun unixSeconds(): UInt = unix.get().toUInt()

    fun setUnixSeconds(secs: UInt) {
        unix.set(secs.toInt())
    }

    fun advanceMs(deltaMs: Long): ULong {
        val next = mono.addAndGet(deltaMs.coerceAtLeast(0L)).toULong()
        monoFlow.value = next
        return next
    }

    private companion object {
        const val DEFAULT_UNIX_SECS = 1_700_000_000u
    }
}

class ControllableWakefulScheduler(private val clock: ControllableRustClock) : WakefulScheduler {
    val waitingCount = AtomicInteger(0)
    val latestDelayMs = AtomicLong(0L)

    override fun elapsedRealtimeMillis(): Long = clock.monotonicMs().toLong()

    override suspend fun awaitDelay(duration: Duration) {
        val delta = duration.inWholeMilliseconds.coerceAtLeast(1L).toULong()
        val target = clock.monotonicMs() + delta
        latestDelayMs.set(delta.toLong())
        waitingCount.incrementAndGet()
        try {
            clock.monoFlow.first { it >= target }
        } finally {
            waitingCount.decrementAndGet()
        }
    }
}
