package one.meshcore.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import okio.Buffer
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.coroutines.resumeWithException

private const val READ_CHUNK_BYTES = 16 * 1024L

suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isActive) return
                val cancellation = e.cause as? CancellationException
                if (cancellation != null && call.isCanceled()) {
                    continuation.resumeWithException(cancellation)
                } else {
                    continuation.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, value, _ ->
                    value.closeQuietly()
                }
            }
        },
    )
}

suspend fun Response.readBoundedBytes(maxBytes: Int): ByteArray? = use {
    if (maxBytes < 0) return null
    val responseBody = body
    val declaredLength = responseBody.contentLength()
    if (declaredLength > maxBytes) return null
    val source = responseBody.source()
    val out = ByteArrayOutputStream()
    val buffer = Buffer()
    while (true) {
        currentCoroutineContext().ensureActive()
        val read = source.read(buffer, READ_CHUNK_BYTES)
        if (read < 0L) break
        if (read > 0L) {
            if (read > (maxBytes - out.size()).toLong()) {
                buffer.clear()
                return null
            }
            val chunk = buffer.readByteArray()
            out.write(chunk, 0, chunk.size)
        }
    }
    out.toByteArray()
}

private fun Response.closeQuietly() {
    runCatching { close() }
}

class SharedHttpClient internal constructor(val okHttpClient: OkHttpClient = OkHttpClient()) {
    constructor() : this(OkHttpClient())

    fun close() {
        okHttpClient.dispatcher.executorService.shutdown()
        okHttpClient.connectionPool.evictAll()
        okHttpClient.cache?.close()
    }
}
