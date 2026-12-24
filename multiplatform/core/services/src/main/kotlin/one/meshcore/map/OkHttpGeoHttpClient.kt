package one.meshcore.map

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import one.meshcore.network.SharedHttpClient
import one.meshcore.network.awaitResponse
import one.meshcore.network.readBoundedBytes
import java.io.IOException
import java.util.concurrent.TimeUnit

class OkHttpGeoHttpClient(
    private val client: Call.Factory = geoHttpClient(),
    private val maxBytes: Int = GEO_MAX_BYTES,
) : GeoHttpClient {
    override suspend fun get(url: String): GeoHttpResponse {
        val request = Request.Builder().url(url).get().build()
        return client.newCall(request).awaitResponse().use { response ->
            val body = response.readBoundedBytes(maxBytes)?.decodeToString()
                ?: throw IOException("Response body exceeded $maxBytes bytes")
            GeoHttpResponse(statusCode = response.code, body = body)
        }
    }
}

fun createElevationService(sharedHttp: SharedHttpClient): ElevationService =
    ElevationService(OkHttpGeoHttpClient(geoHttpClient(sharedHttp)))

fun geoHttpClient(sharedHttp: SharedHttpClient? = null): OkHttpClient =
    (sharedHttp?.okHttpClient ?: OkHttpClient()).newBuilder()
        .followRedirects(true)
        .connectTimeout(GEO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(GEO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(GEO_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

internal const val GEO_MAX_BYTES = 1024 * 1024

private const val GEO_TIMEOUT_SECONDS = 60L
