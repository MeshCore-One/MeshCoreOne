package one.meshcore.urlsafety

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import one.meshcore.network.SharedHttpClient
import one.meshcore.network.awaitResponse
import one.meshcore.network.readBoundedBytes
import one.meshcore.prefs.PreferencesStore
import one.meshcore.runExceptionFallback
import one.meshcore.text.percentDecodeUtf8
import uniffi.mc1_codecs.UrlSafetyEvaluation
import uniffi.mc1_ffi.evaluateUrlSafety
import uniffi.mc1_ffi.normalizeUrlHost
import uniffi.mc1_ffi.parseUrlhausHosts
import java.io.File
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

object UrlSafetyChecker {
    const val DNS_TIMEOUT_MS: Long = 5_000

    fun normalizedHost(url: String): String? = when (val eval = evaluateUrlSafety(url)) {
        is UrlSafetyEvaluation.PublicIpLiteral -> eval.host
        is UrlSafetyEvaluation.NeedsDns -> eval.host
        UrlSafetyEvaluation.AllowListed, UrlSafetyEvaluation.Rejected -> null
    }

    suspend fun isSafe(
        url: String,
        resolver: HostResolver,
        isBlockedHost: suspend (String) -> Boolean = { false },
    ): Boolean = when (val eval = evaluateUrlSafety(url)) {
        UrlSafetyEvaluation.AllowListed -> true
        UrlSafetyEvaluation.Rejected -> false
        is UrlSafetyEvaluation.PublicIpLiteral -> !isBlockedHost(eval.host)
        is UrlSafetyEvaluation.NeedsDns ->
            if (isBlockedHost(eval.host)) false else resolveAndCheck(eval.host, resolver)
    }

    private suspend fun resolveAndCheck(host: String, resolver: HostResolver): Boolean {
        val addresses = withTimeoutOrNull(DNS_TIMEOUT_MS) { resolver.resolve(host) }
        if (addresses.isNullOrEmpty()) return false
        return addresses.none { IpAddressClassifier.isPrivateOrReserved(it) }
    }
}

private val ALLOWED_EXTERNAL_URL_SCHEMES = setOf("https", "http", "mailto", "geo")

fun isAllowedExternalUrlScheme(url: String): Boolean {
    val trimmed = url.trim()
    val colon = trimmed.indexOf(':')
    if (colon <= 0) return false
    val scheme = trimmed.substring(0, colon).lowercase()
    return scheme in ALLOWED_EXTERNAL_URL_SCHEMES
}

fun interface HostResolver {
    suspend fun resolve(host: String): List<String>?
}

object InetAddressHostResolver : HostResolver {
    override suspend fun resolve(host: String): List<String>? = runInterruptible(Dispatchers.IO) {
        try {
            InetAddress.getAllByName(host)
                .mapNotNull { it.hostAddress }
                .filter { it.isNotEmpty() }
                .ifEmpty { null }
        } catch (_: UnknownHostException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }
}

fun createMalwareDomainFilter(
    cacheDirectory: File,
    preferences: PreferencesStore,
    scope: CoroutineScope,
    httpClient: Call.Factory = malwareBlocklistHttpClient(),
    nowEpochMs: () -> Long = { System.currentTimeMillis() },
    workContext: CoroutineContext = Dispatchers.Default,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): MalwareDomainFilter {
    lateinit var filter: MalwareDomainFilter
    val source = RefreshingBlocklistSource(
        BlocklistSourceDeps(
            readDiskCache = {
                withContext(ioDispatcher) {
                    val file = File(cacheDirectory, MalwareDomainFilter.CACHE_FILENAME)
                    if (file.isFile) file.readText() else null
                }
            },
            writeDiskCache = { text ->
                withContext(ioDispatcher) {
                    cacheDirectory.mkdirs()
                    val target = File(cacheDirectory, MalwareDomainFilter.CACHE_FILENAME)
                    val tmp = File(cacheDirectory, "${MalwareDomainFilter.CACHE_FILENAME}.${System.nanoTime()}.tmp")
                    try {
                        tmp.writeText(text)
                        if (!tmp.renameTo(target)) {
                            tmp.copyTo(target, overwrite = true)
                        }
                    } finally {
                        if (tmp.exists()) tmp.delete()
                    }
                }
            },
            readBundled = { withContext(ioDispatcher) { readBundledUrlhausHosts() } },
            fetchText = { url -> fetchBlocklistText(httpClient, url) },
            lastRefreshEpochMs = {
                preferences.getDouble(MalwareDomainFilter.LAST_REFRESH_KEY)?.toLong()
            },
            setLastRefreshEpochMs = { ms ->
                preferences.putDouble(MalwareDomainFilter.LAST_REFRESH_KEY, ms.toDouble())
            },
            nowEpochMs = nowEpochMs,
            scope = scope,
            onRefreshed = { domains -> filter.replaceDomains(domains) },
            workContext = workContext,
        ),
    )
    filter = MalwareDomainFilter(source)
    return filter
}

fun readBundledUrlhausHosts(): String? {
    val stream =
        MalwareDomainFilter::class.java.classLoader
            ?.getResourceAsStream("${MalwareDomainFilter.BUNDLED_RESOURCE}.txt")
            ?: return null
    return stream.bufferedReader().use { it.readText() }
}

fun malwareBlocklistHttpClient(sharedHttp: SharedHttpClient? = null): OkHttpClient =
    (sharedHttp?.okHttpClient ?: OkHttpClient()).newBuilder()
        .followRedirects(true)
        .connectTimeout(BLOCKLIST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(BLOCKLIST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(BLOCKLIST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

internal suspend fun fetchBlocklistText(
    httpClient: Call.Factory,
    url: String,
    maxBytes: Int = BLOCKLIST_MAX_BYTES,
): String? = runBlocklistFetch(onFailure = { null }) {
    val request = Request.Builder().url(url).get().build()
    httpClient.newCall(request).awaitResponse().use { response ->
        if (!response.isSuccessful) return@use null
        response.readBoundedBytes(maxBytes)?.decodeToString()
    }
}

internal const val BLOCKLIST_MAX_BYTES = 5 * 1024 * 1024
private const val BLOCKLIST_TIMEOUT_SECONDS = 30L

class MalwareDomainFilter(private val source: BlocklistSource) {
    private val mutex = Mutex()

    // @Volatile so background refresh publishes without mutex, avoiding deadlock in ensureLoaded.
    @Volatile
    private var blockedDomains: Set<String>? = null

    suspend fun isBlocked(host: String): Boolean {
        val normalized = normalizeHost(host)
        if (normalized.isEmpty()) return false
        return normalized in ensureLoaded()
    }

    // Lock-free so a background refresh cannot deadlock against ensureLoaded.
    fun replaceDomains(domains: Set<String>) {
        blockedDomains = domains
    }

    private suspend fun ensureLoaded(): Set<String> {
        blockedDomains?.let { return it }
        return mutex.withLock {
            val already = blockedDomains
            if (already != null) {
                already
            } else {
                val loaded = source.load() ?: emptySet()
                // A concurrent refresh may publish during load — keep that set instead of overwriting it.
                blockedDomains ?: loaded.also { blockedDomains = it }
            }
        }
    }

    companion object {
        const val REFRESH_INTERVAL_DAYS: Int = 7

        const val PRIMARY_URL: String =
            "https://malware-filter.gitlab.io/malware-filter/urlhaus-filter-hosts-online.txt"

        const val FALLBACK_URL: String =
            "https://curbengh.github.io/urlhaus-filter/urlhaus-filter-hosts-online.txt"

        const val CACHE_FILENAME: String = "malware-domains.txt"

        const val BUNDLED_RESOURCE: String = "urlhaus-filter-hosts-online"

        const val LAST_REFRESH_KEY: String = "MalwareDomainFilter.lastRefresh"

        fun normalizeHost(host: String): String = normalizeUrlHost(host)

        fun parseHostsFile(text: String): Set<String> = parseUrlhausHosts(text).toSet()
    }
}

fun interface BlocklistSource {
    suspend fun load(): Set<String>?
}

data class BlocklistSourceDeps(
    val readDiskCache: suspend () -> String?,
    val writeDiskCache: suspend (String) -> Unit,
    val readBundled: suspend () -> String?,
    val fetchText: suspend (url: String) -> String?,
    val lastRefreshEpochMs: suspend () -> Long?,
    val setLastRefreshEpochMs: suspend (Long) -> Unit,
    val nowEpochMs: () -> Long,
    val scope: CoroutineScope,
    val onRefreshed: (Set<String>) -> Unit = {},
    val primaryUrl: String = MalwareDomainFilter.PRIMARY_URL,
    val fallbackUrl: String = MalwareDomainFilter.FALLBACK_URL,
    val refreshIntervalMs: Long = RefreshingBlocklistSource.defaultRefreshIntervalMs(),
    val workContext: CoroutineContext = EmptyCoroutineContext,
)

class RefreshingBlocklistSource(private val deps: BlocklistSourceDeps) : BlocklistSource {
    private val refreshMutex = Mutex()
    private val refreshInFlight = MutableStateFlow(false)

    override suspend fun load(): Set<String>? {
        val local = loadLocal()
        scheduleRefreshIfNeeded()
        return local
    }

    private suspend fun loadLocal(): Set<String>? = withContext(deps.workContext) {
        val fromDisk = deps.readDiskCache()?.let(MalwareDomainFilter::parseHostsFile)?.takeIf { it.isNotEmpty() }
        if (fromDisk != null) return@withContext fromDisk
        deps.readBundled()?.let(MalwareDomainFilter::parseHostsFile)?.takeIf { it.isNotEmpty() }
    }

    private fun scheduleRefreshIfNeeded() {
        if (!refreshInFlight.compareAndSet(false, true)) return
        deps.scope.launch(deps.workContext) {
            try {
                if (!MalwareBlocklistRefresh.isStale(
                        lastRefreshEpochMs = deps.lastRefreshEpochMs(),
                        nowEpochMs = deps.nowEpochMs(),
                        refreshIntervalMs = deps.refreshIntervalMs,
                    )
                ) {
                    return@launch
                }
                refreshMutex.withLock { refreshFromNetwork() }
            } finally {
                refreshInFlight.value = false
            }
        }
    }

    private suspend fun refreshFromNetwork() {
        val urls = listOf(deps.primaryUrl, deps.fallbackUrl)
        val (text, domains) = urls.firstNotNullOfOrNull { url ->
            val downloaded = deps.fetchText(url) ?: return@firstNotNullOfOrNull null
            val hosts = MalwareDomainFilter.parseHostsFile(downloaded)
            if (hosts.isEmpty()) null else downloaded to hosts
        } ?: return
        deps.writeDiskCache(text)
        deps.setLastRefreshEpochMs(deps.nowEpochMs())
        deps.onRefreshed(domains)
    }

    companion object {
        fun defaultRefreshIntervalMs(): Long = MalwareDomainFilter.REFRESH_INTERVAL_DAYS * MS_PER_DAY

        private const val MS_PER_DAY = 24L * 60L * 60L * 1000L
    }
}

object MalwareBlocklistRefresh {
    fun isStale(lastRefreshEpochMs: Long?, nowEpochMs: Long, refreshIntervalMs: Long): Boolean {
        if (lastRefreshEpochMs == null) return true
        return nowEpochMs - lastRefreshEpochMs >= refreshIntervalMs
    }
}

internal suspend fun <T> runBlocklistFetch(onFailure: () -> T, block: suspend () -> T): T =
    runExceptionFallback(onFailure, block)

data class UrlComponents(val scheme: String?, val host: String?) {
    companion object {
        fun parse(url: String): UrlComponents? {
            val scheme = schemeName(url) ?: return null
            return componentsFor(url, scheme)
        }

        private fun schemeName(url: String): String? {
            val schemeEnd = url.indexOf(':')
            if (schemeEnd <= 0 || !isValidScheme(url.substring(0, schemeEnd))) return null
            return url.substring(0, schemeEnd)
        }

        private fun componentsFor(url: String, scheme: String): UrlComponents? {
            val afterScheme = url.substringAfter(':')
            if (!afterScheme.startsWith(AUTHORITY_PREFIX)) return UrlComponents(scheme, null)
            return withHost(scheme, afterScheme.substring(AUTHORITY_PREFIX.length))
        }

        private fun withHost(scheme: String, authorityAndRest: String): UrlComponents? {
            val authority = bareAuthority(authorityAndRest) ?: return null
            val host = extractHost(authority) ?: return UrlComponents(scheme, null)
            val decoded = percentDecode(host) ?: return null
            return UrlComponents(scheme, decoded.ifEmpty { null })
        }

        private fun bareAuthority(authorityAndRest: String): String? {
            val cut = authorityAndRest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            val authority = if (cut >= 0) authorityAndRest.substring(0, cut) else authorityAndRest
            if ('\\' in authority) return null
            val atSign = authority.lastIndexOf('@')
            return if (atSign >= 0) authority.substring(atSign + 1) else authority
        }

        private fun isValidScheme(scheme: String): Boolean {
            if (scheme.isEmpty() || scheme[0] !in ALPHA) return false
            return scheme.all { it in ALPHA || it in '0'..'9' || it == '+' || it == '-' || it == '.' }
        }

        private fun extractHost(authority: String): String? {
            fun bracketed(): String? {
                val close = authority.indexOf(']')
                if (close < 0) return null
                if (close + 1 < authority.length && authority[close + 1] != ':') return null
                return authority.substring(1, close)
            }

            fun portless(): String? {
                val colon = authority.indexOf(':')
                val host = if (colon >= 0) authority.substring(0, colon) else authority
                return host.ifEmpty { null }
            }

            return if (authority.startsWith('[')) bracketed() else portless()
        }

        private fun percentDecode(text: String): String? = percentDecodeUtf8(text)

        private val ALPHA = ('a'..'z') + ('A'..'Z')
        private const val AUTHORITY_PREFIX = "//"
    }
}
