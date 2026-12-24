package one.meshcore.tools

import kotlinx.coroutines.CancellationException
import one.meshcore.model.Uuid
import one.meshcore.settings.PersistentLogger
import kotlin.math.roundToInt

const val FAILED_CLEAR_RX_LOG_ENTRIES = "Failed to clear RX log entries"
const val FAILED_LOAD_RX_LOG_ENTRIES = "Failed to load RX log entries"

@Suppress("TooGenericExceptionCaught")
internal suspend fun <T> runRxLogPersist(
    fallback: T,
    failure: String,
    log: (String) -> Unit,
    block: suspend () -> T,
): T {
    try {
        return block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        log("$failure: ${error.message ?: error}")
        return fallback
    }
}

suspend fun <T> loadExistingRxLogEntriesGuarded(logger: PersistentLogger?, load: suspend () -> T, empty: () -> T): T =
    runRxLogPersist(
        fallback = empty(),
        failure = FAILED_LOAD_RX_LOG_ENTRIES,
        log = { line -> logger?.error(line) },
    ) {
        load()
    }

suspend fun clearRxLogEntriesGuarded(store: RxLogStore, radioID: Uuid, logger: PersistentLogger?) {
    runRxLogPersist(
        fallback = Unit,
        failure = FAILED_CLEAR_RX_LOG_ENTRIES,
        log = { line -> logger?.error(line) },
    ) {
        store.clear(radioID)
    }
}

fun newRxLogEntryId(): Uuid = Uuid.random()

object PacketRate {
    const val WINDOW_MS: Long = 60_000
    private const val MS_PER_MINUTE: Double = 60_000.0

    fun packetsPerMinute(timestampsMs: List<Long>, nowMs: Long, windowMs: Long = WINDOW_MS): Int {
        val cutoff = nowMs - windowMs
        var count = 0
        for (ts in timestampsMs) {
            if (ts >= cutoff) count++
        }
        return (count.toDouble() * MS_PER_MINUTE / windowMs).roundToInt()
    }
}
