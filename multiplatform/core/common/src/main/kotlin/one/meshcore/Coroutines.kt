package one.meshcore

import kotlinx.coroutines.CancellationException

@Suppress("TooGenericExceptionCaught")
suspend inline fun <T> suspendRunCatching(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    Result.failure(error)
}

suspend inline fun <T> suspendRunCatchingException(block: () -> T): Result<T> =
    suspendRunCatching(block).onFailure { if (it !is Exception || it is UnsupportedOperationException) throw it }

suspend fun <T> runLoggedException(
    warning: (String) -> Unit,
    failure: String,
    fallback: () -> T,
    block: suspend () -> T,
): T = suspendRunCatchingException { block() }.getOrElse { error ->
    warning("$failure: ${error.message ?: "unknown error"}")
    fallback()
}

suspend fun <T> runReportingException(onFailure: (Exception) -> T, block: suspend () -> T): T =
    suspendRunCatchingException { block() }.getOrElse { onFailure(it as Exception) }

suspend fun <T> runExceptionFallback(onFailure: () -> T, block: suspend () -> T): T =
    suspendRunCatchingException { block() }.getOrElse { onFailure() }
