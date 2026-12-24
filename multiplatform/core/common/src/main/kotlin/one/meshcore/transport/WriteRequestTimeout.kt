package one.meshcore.transport

import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// Bounds an ATT Write Request so a wedged controller cannot park the single BLE writer;
// returns false on timeout so the caller fails the live link.
object WriteRequestTimeout {
    val TIMEOUT: Duration = 5.seconds

    suspend fun write(
        timeout: Duration = TIMEOUT,
        onTimeout: (() -> Unit)? = null,
        attempt: suspend () -> Unit,
    ): Boolean {
        val completed = withTimeoutOrNull(timeout) {
            attempt()
            true
        } != null
        if (!completed) onTimeout?.invoke()
        return completed
    }
}
