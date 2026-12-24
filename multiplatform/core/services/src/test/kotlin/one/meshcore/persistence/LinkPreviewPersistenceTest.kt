package one.meshcore.persistence

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import one.meshcore.chat.linkpreview.LinkMetadataFetcher
import one.meshcore.chat.linkpreview.LinkPreviewCache
import one.meshcore.chat.linkpreview.LinkPreviewData
import one.meshcore.chat.linkpreview.LinkPreviewFetchResult
import one.meshcore.chat.linkpreview.LinkPreviewPreferences
import one.meshcore.chat.linkpreview.LinkPreviewResult
import one.meshcore.chat.linkpreview.LinkPreviewSettings
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustLinkPreviewStore
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinkPreviewPersistenceTest {
    private lateinit var runtime: TestRustRuntime
    private lateinit var store: RustLinkPreviewStore

    @BeforeTest
    fun setUp() {
        runtime = TestRustRuntime("link-preview-")
        store = RustLinkPreviewStore(runtime.hostProvider)
    }

    @AfterTest
    fun tearDown() {
        runtime.close()
    }

    @Test
    fun roundTripsPreviewWithBytesAndDimensions() = runBlocking {
        val data = LinkPreviewData(
            url = "https://example.com/page",
            title = "Title",
            imageBytes = byteArrayOf(1, 2, 3, 4),
            iconBytes = byteArrayOf(9, 8),
            imageWidth = 1200,
            imageHeight = 630,
            fetchedAtEpochSeconds = 1_700_000_000.0,
        )
        store.saveLinkPreview(data)

        val fetched = store.fetchLinkPreview("https://example.com/page")
        assertEquals("Title", fetched?.title)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), fetched?.imageBytes)
        assertContentEquals(byteArrayOf(9, 8), fetched?.iconBytes)
        assertEquals(1200, fetched?.imageWidth)
        assertEquals(630, fetched?.imageHeight)
        assertEquals(1_700_000_000.0, fetched?.fetchedAtEpochSeconds)
    }

    @Test
    fun fetchMissingUrlReturnsNull() = runBlocking {
        assertNull(store.fetchLinkPreview("https://absent.example/x"))
    }

    @Test
    fun upsertReplacesExistingRow() = runBlocking {
        val url = "https://example.com/page"
        store.saveLinkPreview(LinkPreviewData(url = url, title = "First"))
        store.saveLinkPreview(LinkPreviewData(url = url, title = "Second"))
        assertEquals("Second", store.fetchLinkPreview(url)?.title)
    }

    @Test
    fun pruneDeletesRowsOlderThanCutoffAndKeepsFreshRows() = runBlocking {
        store.saveLinkPreview(
            LinkPreviewData(url = "https://example.com/stale", title = "Stale", fetchedAtEpochSeconds = 100.0),
        )
        store.saveLinkPreview(
            LinkPreviewData(url = "https://example.com/fresh", title = "Fresh", fetchedAtEpochSeconds = 250.0),
        )

        store.pruneLinkPreviews(olderThanEpochSeconds = 200.0, maxRows = 10)

        assertNull(store.fetchLinkPreview("https://example.com/stale"))
        assertEquals("Fresh", store.fetchLinkPreview("https://example.com/fresh")?.title)
    }

    @Test
    fun pruneTrimsExcessRowsKeepingMostRecent() = runBlocking {
        store.saveLinkPreview(
            LinkPreviewData(url = "https://example.com/1", title = "One", fetchedAtEpochSeconds = 10.0),
        )
        store.saveLinkPreview(
            LinkPreviewData(url = "https://example.com/2", title = "Two", fetchedAtEpochSeconds = 20.0),
        )
        store.saveLinkPreview(
            LinkPreviewData(url = "https://example.com/3", title = "Three", fetchedAtEpochSeconds = 30.0),
        )

        store.pruneLinkPreviews(olderThanEpochSeconds = 5.0, maxRows = 2)

        assertNull(store.fetchLinkPreview("https://example.com/1"))
        assertEquals("Two", store.fetchLinkPreview("https://example.com/2")?.title)
        assertEquals("Three", store.fetchLinkPreview("https://example.com/3")?.title)
    }

    @Test
    fun pruneWithZeroCutoffPreservesEpochZeroTestRowsAndCachePrunesViaClock() = runBlocking {
        store.saveLinkPreview(
            LinkPreviewData(url = "https://example.com/zero", title = "Zero", fetchedAtEpochSeconds = 0.0),
        )
        store.pruneLinkPreviews(olderThanEpochSeconds = 0.0, maxRows = 10)
        assertNotNull(store.fetchLinkPreview("https://example.com/zero"))

        val scope = CoroutineScope(SupervisorJob())
        try {
            val thirtyOneDays = 31.0 * 24 * 60 * 60
            val cache = LinkPreviewCache(
                fetcher = LinkMetadataFetcher { url ->
                    LinkPreviewFetchResult(url = url, title = "Fetched", imageBytes = null, iconBytes = null)
                },
                store = store,
                preferences = LinkPreviewPreferences(
                    object : LinkPreviewSettings {
                        override var previewsEnabled: Boolean = true
                        override var autoResolveDM: Boolean = true
                        override var autoResolveChannels: Boolean = true
                    },
                ),
                scope = scope,
                now = { 10_000_000.0 + thirtyOneDays },
            )
            store.saveLinkPreview(
                LinkPreviewData(
                    url = "https://example.com/expired",
                    title = "Old",
                    fetchedAtEpochSeconds = 10_000_000.0,
                ),
            )
            val result = cache.preview("https://example.com/new", isChannelMessage = false)
            assertTrue(result is LinkPreviewResult.Loaded)
            cache.pruneDiskCache()

            assertNull(store.fetchLinkPreview("https://example.com/expired"))
            assertNotNull(store.fetchLinkPreview("https://example.com/new"))
        } finally {
            scope.cancel()
        }
        Unit
    }
}
