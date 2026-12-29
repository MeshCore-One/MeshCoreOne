package one.meshcore.rust.ffi

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.mc1_ffi.FfiCancelToken

// Watches parent cancellation unconfined so FfiCancelToken flips while the blocking FFI call is active,
// and closes the token only after both the blocking call and the watcher exit coroutineScope.
suspend fun <T> withFfiCancelToken(dispatcher: CoroutineDispatcher, block: (FfiCancelToken) -> T): T {
    val cancel = FfiCancelToken()
    val tokenLock = Any()
    var finished = false
    try {
        return coroutineScope {
            val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    synchronized(tokenLock) { if (!finished) cancel.cancel() }
                }
            }
            try {
                withContext(dispatcher) { block(cancel) }
            } finally {
                synchronized(tokenLock) { finished = true }
                watcher.cancel()
            }
        }
    } finally {
        synchronized(tokenLock) {
            finished = true
            cancel.close()
        }
    }
}
