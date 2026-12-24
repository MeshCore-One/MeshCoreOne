package one.meshcore.chat.linkpreview

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import one.meshcore.urlsafety.HostResolver
import java.io.IOException
import java.net.HttpURLConnection
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.reflect.KClass

class InMemoryLinkPreviewSettings(
    override var previewsEnabled: Boolean = LinkPreviewSettings.DEFAULT_PREVIEWS_ENABLED,
    override var autoResolveDM: Boolean = LinkPreviewSettings.DEFAULT_AUTO_RESOLVE_DM,
    override var autoResolveChannels: Boolean = LinkPreviewSettings.DEFAULT_AUTO_RESOLVE_CHANNELS,
) : LinkPreviewSettings

class LinkContentTestEngine(
    private val dispatcher: CoroutineContext = Dispatchers.Unconfined,
    private val respond: suspend (Request, CoroutineContext) -> Response,
) : Call.Factory {
    val requests: MutableList<Request> = CopyOnWriteArrayList()

    override fun newCall(request: Request): Call = TestCall(request)

    fun client(): Call.Factory = this

    private inner class TestCall(private val request: Request) : Call {
        private val executed = AtomicBoolean(false)
        private val canceled = AtomicBoolean(false)
        private val job = AtomicReference<Job?>(null)

        override fun request(): Request = request

        override fun execute(): Response = error("Synchronous execute() is not used in LinkContentTestEngine")

        override fun enqueue(responseCallback: Callback) {
            check(executed.compareAndSet(false, true)) { "Call already executed" }
            requests.add(request)
            val callScope = CoroutineScope(dispatcher + Job())
            val launched = callScope.launch {
                val response = try {
                    respond(request, coroutineContext)
                } catch (cancelled: CancellationException) {
                    canceled.set(true)
                    responseCallback.onFailure(this@TestCall, CancelledCallIOException(cancelled))
                    return@launch
                } catch (ioError: IOException) {
                    responseCallback.onFailure(this@TestCall, ioError)
                    return@launch
                }
                if (canceled.get()) {
                    runCatching { response.close() }
                    responseCallback.onFailure(this@TestCall, IOException("Canceled"))
                } else {
                    responseCallback.onResponse(this@TestCall, response)
                }
            }
            job.set(launched)
        }

        override fun cancel() {
            canceled.set(true)
            job.get()?.cancel()
        }

        override fun isExecuted(): Boolean = executed.get()

        override fun isCanceled(): Boolean = canceled.get()

        override fun timeout(): Timeout = Timeout.NONE

        override fun clone(): Call = TestCall(request)

        override fun <T : Any> tag(type: KClass<T>): T? = null

        override fun <T> tag(type: Class<out T>): T? = null

        override fun <T : Any> tag(type: KClass<T>, computeIfAbsent: () -> T): T = computeIfAbsent()

        override fun <T : Any> tag(type: Class<T>, computeIfAbsent: () -> T): T = computeIfAbsent()
    }

    private class CancelledCallIOException(cause: CancellationException) : IOException(cause.message, cause)
}

fun contentResponse(
    request: Request,
    body: Source = Buffer().write(LINK_CONTENT_PNG),
    status: Int = HttpURLConnection.HTTP_OK,
    mime: String = "image/png",
    location: String? = null,
    length: Int? = null,
): Response {
    val buffered = body as? BufferedSource ?: body.buffer()
    return Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(status)
        .message("HTTP $status")
        .header("Content-Type", mime)
        .apply {
            location?.let { header("Location", it) }
            length?.let { header("Content-Length", it.toString()) }
        }
        .body(buffered.asResponseBody(mime.toMediaTypeOrNull(), length?.toLong() ?: -1L))
        .build()
}

val LINK_CONTENT_RESOLVER = HostResolver { listOf("93.184.216.34") }
val LINK_CONTENT_PNG: ByteArray = Base64.getDecoder().decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a1XkAAAAASUVORK5CYII=",
)
