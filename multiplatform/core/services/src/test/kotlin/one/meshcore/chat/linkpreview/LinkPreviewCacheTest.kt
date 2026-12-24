package one.meshcore.chat.linkpreview

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.chat.InlineImageCache
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustLinkPreviewStore
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LinkPreviewCacheTest {
    private val url = "https://example.com/page"

    private class CountingFetcher(var result: LinkPreviewFetchResult?) : LinkMetadataFetcher {
        var calls = 0
        var gate: CompletableDeferred<Unit>? = null
        var failure: Throwable? = null

        override suspend fun fetchMetadata(url: String): LinkPreviewFetchResult? {
            calls++
            gate?.await()
            failure?.let { throw it }
            return result
        }
    }

    private class CountingStore(private val inner: LinkPreviewStore) : LinkPreviewStore by inner {
        var fetchCount = 0
            private set
        var saveCount = 0
            private set

        override suspend fun fetchLinkPreview(url: String): LinkPreviewData? {
            fetchCount += 1
            return inner.fetchLinkPreview(url)
        }

        override suspend fun saveLinkPreview(data: LinkPreviewData) {
            saveCount += 1
            inner.saveLinkPreview(data)
        }
    }

    private suspend inline fun TestScope.withStore(block: suspend (CountingStore) -> Unit) {
        TestRustRuntime("mc1-lp-cache-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            block(CountingStore(RustLinkPreviewStore(runtime.hostProvider)))
        }
    }

    private fun fetchResult() =
        LinkPreviewFetchResult(url, title = "Title", imageBytes = byteArrayOf(1, 2, 3), iconBytes = null)

    private fun enabledPrefs() = LinkPreviewPreferences(InMemoryLinkPreviewSettings(previewsEnabled = true))

    @Test
    fun memoryHitAvoidsSecondStoreFetch() = runTest {
        withStore { store ->
            val fetcher = CountingFetcher(fetchResult())
            val cache = LinkPreviewCache(fetcher, store, enabledPrefs(), backgroundScope)

            assertIs<LinkPreviewResult.Loaded>(cache.preview(url, isChannelMessage = false))
            val fetchesAfterFirst = store.fetchCount
            assertIs<LinkPreviewResult.Loaded>(cache.preview(url, isChannelMessage = false))
            assertEquals(fetchesAfterFirst, store.fetchCount)
            assertEquals(1, fetcher.calls)
        }
    }

    @Test
    fun concurrentRequestsCoalesceToOneFetch() = runTest {
        withStore { store ->
            val fetcher = CountingFetcher(fetchResult()).apply { gate = CompletableDeferred() }
            val cache = LinkPreviewCache(fetcher, store, enabledPrefs(), backgroundScope)

            val first = async { cache.preview(url, isChannelMessage = false) }
            val second = async { cache.preview(url, isChannelMessage = false) }
            runCurrent()
            fetcher.gate!!.complete(Unit)

            assertIs<LinkPreviewResult.Loaded>(first.await())
            assertIs<LinkPreviewResult.Loaded>(second.await())
            assertEquals(1, fetcher.calls)
        }
    }

    @Test
    fun cancellingFirstCallerKeepsTheSharedFetch() = runTest {
        withStore { store ->
            val fetcher = CountingFetcher(fetchResult()).apply { gate = CompletableDeferred() }
            val cache = LinkPreviewCache(fetcher, store, enabledPrefs(), backgroundScope)

            val first = async { cache.preview(url, isChannelMessage = false) }
            runCurrent()
            first.cancel()
            val second = async { cache.preview(url, isChannelMessage = false) }
            runCurrent()
            fetcher.gate!!.complete(Unit)

            assertIs<LinkPreviewResult.Loaded>(second.await())
            assertEquals(1, fetcher.calls)
        }
    }

    @Test
    fun successfulFetchPersistsToStore() = runTest {
        withStore { store ->
            val cache = LinkPreviewCache(CountingFetcher(fetchResult()), store, enabledPrefs(), backgroundScope)

            cache.preview(url, isChannelMessage = false)
            assertEquals(1, store.saveCount)
            assertEquals("Title", store.fetchLinkPreview(url)?.title)
        }
    }

    @Test
    fun nullMetadataIsNegativeCachedAndShortCircuits() = runTest {
        withStore { store ->
            val fetcher = CountingFetcher(result = null)
            val cache = LinkPreviewCache(fetcher, store, enabledPrefs(), backgroundScope)

            assertIs<LinkPreviewResult.NoPreviewAvailable>(cache.preview(url, isChannelMessage = false))
            assertIs<LinkPreviewResult.NoPreviewAvailable>(cache.preview(url, isChannelMessage = false))
            assertEquals(1, fetcher.calls)
        }
    }

    @Test
    fun scopeOffParksAsDisabledWithoutFetching() = runTest {
        withStore { store ->
            val fetcher = CountingFetcher(fetchResult())
            val prefs = LinkPreviewPreferences(
                InMemoryLinkPreviewSettings(previewsEnabled = true, autoResolveChannels = false),
            )
            val cache = LinkPreviewCache(fetcher, store, prefs, backgroundScope)

            assertIs<LinkPreviewResult.Disabled>(cache.preview(url, isChannelMessage = true))
            assertEquals(0, fetcher.calls)
        }
    }

    @Test
    fun manualFetchBypassesGateAndClearsNegativeCache() = runTest {
        withStore { store ->
            val fetcher = CountingFetcher(result = null)
            val prefs = LinkPreviewPreferences(InMemoryLinkPreviewSettings(previewsEnabled = false))
            val cache = LinkPreviewCache(fetcher, store, prefs, backgroundScope)

            assertIs<LinkPreviewResult.Disabled>(cache.preview(url, isChannelMessage = false))
            assertEquals(0, fetcher.calls)

            fetcher.result = fetchResult()
            assertIs<LinkPreviewResult.Loaded>(cache.manualFetch(url))
            assertEquals(1, fetcher.calls)
        }
    }

    @Test
    fun storeFailuresAreSwallowed() = runTest {
        val throwingStore = object : LinkPreviewStore {
            override suspend fun fetchLinkPreview(url: String): LinkPreviewData? = error("db down")
            override suspend fun saveLinkPreview(data: LinkPreviewData) = error("db down")
        }
        val cache = LinkPreviewCache(CountingFetcher(fetchResult()), throwingStore, enabledPrefs(), backgroundScope)

        val result = cache.preview(url, isChannelMessage = false)
        assertIs<LinkPreviewResult.Loaded>(result)
        assertTrue(result.data.title == "Title")
    }

    @Test
    fun cancelledStoreReadStopsBeforeNetworkFetch() = runTest {
        val stopped = CancellationException("read stopped")
        val store = object : LinkPreviewStore {
            override suspend fun fetchLinkPreview(url: String): LinkPreviewData? = throw stopped
            override suspend fun saveLinkPreview(data: LinkPreviewData) = Unit
        }
        val fetcher = CountingFetcher(fetchResult())
        val cache = LinkPreviewCache(fetcher, store, enabledPrefs(), backgroundScope)

        val thrown = assertFailsWith<CancellationException> { cache.preview(url, isChannelMessage = false) }
        assertSame(stopped, thrown)
        assertEquals(0, fetcher.calls)
    }

    @Test
    fun cancelledNetworkFetchCanBeRequestedAgain() = runTest {
        withStore { store ->
            val stopped = CancellationException("fetch stopped")
            val fetcher = CountingFetcher(fetchResult()).apply { failure = stopped }
            val cache = LinkPreviewCache(fetcher, store, enabledPrefs(), backgroundScope)

            assertFailsWith<CancellationException> { cache.preview(url, isChannelMessage = false) }
            fetcher.failure = null
            assertIs<LinkPreviewResult.Loaded>(cache.preview(url, isChannelMessage = false))
            assertEquals(2, fetcher.calls)
        }
    }

    @Test
    fun cancelledStoreWriteStopsTheFetch() = runTest {
        val stopped = CancellationException("write stopped")
        val store = object : LinkPreviewStore {
            override suspend fun fetchLinkPreview(url: String): LinkPreviewData? = null
            override suspend fun saveLinkPreview(data: LinkPreviewData): Unit = throw stopped
        }
        val cache = LinkPreviewCache(CountingFetcher(fetchResult()), store, enabledPrefs(), backgroundScope)

        assertFailsWith<CancellationException> { cache.preview(url, isChannelMessage = false) }
    }

    @Test
    fun linkPreviewDataComparesByteArraysByContent() {
        val a = LinkPreviewData("https://a.test", "T", byteArrayOf(1), byteArrayOf(2), 10, 20, 1.0)
        val b = LinkPreviewData("https://a.test", "T", byteArrayOf(1), byteArrayOf(2), 10, 20, 1.0)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun negativeCacheEvictsLeastRecentlyUsedPastCapacity() = runTest {
        withStore { store ->
            val fetcher = CountingFetcher(result = null)
            val cache = LinkPreviewCache(fetcher, store, enabledPrefs(), backgroundScope)

            repeat(InlineImageCache.MAX_NEGATIVE_ENTRIES) { index ->
                assertIs<LinkPreviewResult.NoPreviewAvailable>(
                    cache.preview("https://example.com/miss-$index", isChannelMessage = false),
                )
            }
            assertIs<LinkPreviewResult.NoPreviewAvailable>(
                cache.preview("https://example.com/miss-0", isChannelMessage = false),
            )
            assertEquals(InlineImageCache.MAX_NEGATIVE_ENTRIES, fetcher.calls)

            assertIs<LinkPreviewResult.NoPreviewAvailable>(
                cache.preview(
                    "https://example.com/miss-${InlineImageCache.MAX_NEGATIVE_ENTRIES}",
                    isChannelMessage = false,
                ),
            )
            assertIs<LinkPreviewResult.NoPreviewAvailable>(
                cache.preview("https://example.com/miss-0", isChannelMessage = false),
            )
            assertEquals(InlineImageCache.MAX_NEGATIVE_ENTRIES + 1, fetcher.calls)

            assertIs<LinkPreviewResult.NoPreviewAvailable>(
                cache.preview("https://example.com/miss-1", isChannelMessage = false),
            )
            assertEquals(InlineImageCache.MAX_NEGATIVE_ENTRIES + 2, fetcher.calls)
        }
    }

    @Test
    fun trimMemoryClearsMemoryWithoutClearingNegativeOrStoreAndUsesFetchContext() = runTest {
        withStore { store ->
            val delegate = StandardTestDispatcher(testScheduler)
            var dispatches = 0
            val fetchDispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    dispatches += 1
                    delegate.dispatch(context, block)
                }
            }
            val fetcher = CountingFetcher(fetchResult())
            val cache = LinkPreviewCache(
                fetcher = fetcher,
                store = store,
                preferences = enabledPrefs(),
                scope = backgroundScope,
                fetchContext = fetchDispatcher,
            )

            assertIs<LinkPreviewResult.Loaded>(cache.preview(url, isChannelMessage = false))
            val fetchesBeforeTrim = store.fetchCount
            assertTrue(dispatches > 0)

            cache.trimMemory()

            assertIs<LinkPreviewResult.Loaded>(cache.preview(url, isChannelMessage = false))
            assertEquals(fetchesBeforeTrim + 1, store.fetchCount)
            assertEquals(1, fetcher.calls)
        }
    }

    @Test
    fun previewAndManualFetchDoNotDeadlockWithImmediateDispatcher() = runTest {
        withStore { store ->
            val immediateDispatcher = object : CoroutineDispatcher() {
                override fun isDispatchNeeded(context: CoroutineContext): Boolean = false

                override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
            }
            val fetcher = CountingFetcher(fetchResult())
            val cache = LinkPreviewCache(
                fetcher = fetcher,
                store = store,
                preferences = enabledPrefs(),
                scope = CoroutineScope(immediateDispatcher),
            )

            val first = cache.preview("https://example.com/immediate-1", isChannelMessage = false)
            cache.clear()
            val second = cache.manualFetch("https://example.com/immediate-2")

            assertIs<LinkPreviewResult.Loaded>(first)
            assertIs<LinkPreviewResult.Loaded>(second)
            assertEquals(2, fetcher.calls)
        }
    }
}
