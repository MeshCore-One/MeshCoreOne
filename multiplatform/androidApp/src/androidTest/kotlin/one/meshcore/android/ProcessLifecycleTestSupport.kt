package one.meshcore.android

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private const val PROCESS_LIFECYCLE_TIMEOUT_MS = 8_000L
private const val PROCESS_LIFECYCLE_POLL_MS = 25L

internal suspend fun awaitProcessLifecycleStopped(timeoutMs: Long = PROCESS_LIFECYCLE_TIMEOUT_MS) {
    withTimeout(timeoutMs) {
        while (
            withContext(Dispatchers.Main.immediate) {
                ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            }
        ) {
            delay(PROCESS_LIFECYCLE_POLL_MS)
        }
    }
}
