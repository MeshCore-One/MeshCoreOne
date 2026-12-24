package one.meshcore.chat.linkpreview

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.chat.InlineImageHttpResult
import one.meshcore.chat.PreviewLoadState
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustLinkPreviewStore
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.urlsafety.MalwareDomainFilter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LinkPreviewControllerTest {
    private class RecordingFetcher(
        private val result: LinkPreviewFetchResult?,
        private val htmlPage: Boolean = false,
        private val inlineResult: InlineImageHttpResult = InlineImageHttpResult.Failed,
    ) : LinkMetadataFetcher {
        var calls = 0
            private set
        var htmlProbes = 0
            private set
        var inlineCalls = 0
            private set

        override suspend fun fetchMetadata(url: String): LinkPreviewFetchResult? {
            calls++
            return result
        }

        override suspend fun isDirectFetchAllowed(url: String): Boolean = true

        override suspend fun servesHtmlPage(url: String): Boolean {
            htmlProbes++
            return htmlPage
        }

        override suspend fun fetchInlineImage(url: String): InlineImageHttpResult {
            inlineCalls++
            return inlineResult
        }
    }

    private fun fetchResult(url: String) =
        LinkPreviewFetchResult(url, title = "Title", imageBytes = byteArrayOf(1, 2, 3), iconBytes = null)

    private fun settings(previewsEnabled: Boolean = true, autoResolve: Boolean = true) = LinkPreviewPreferences(
        InMemoryLinkPreviewSettings(
            previewsEnabled = previewsEnabled,
            autoResolveDM = autoResolve,
            autoResolveChannels = autoResolve,
        ),
    )

    private class Harness(
        val runtime: TestRustRuntime,
        val controller: LinkPreviewController,
        val fetcher: RecordingFetcher,
        val rebuilds: MutableList<Uuid>,
    ) : AutoCloseable {
        override fun close() = runtime.close()
    }

    private data class HarnessOptions(
        val autoResolve: Boolean = true,
        val blocked: Set<String> = emptySet(),
        val htmlPage: Boolean = false,
        val inlineResult: InlineImageHttpResult = InlineImageHttpResult.Failed,
        val previewsEnabled: Boolean = true,
    )

    private inline fun TestScope.withHarness(
        result: LinkPreviewFetchResult?,
        options: HarnessOptions = HarnessOptions(),
        block: (Harness) -> Unit,
    ) {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher)
        TestRustRuntime("mc1-lp-ctrl-", ioDispatcher = dispatcher).use { runtime ->
            val fetcher = RecordingFetcher(
                result,
                htmlPage = options.htmlPage,
                inlineResult = options.inlineResult,
            )
            val cache = LinkPreviewCache(
                fetcher,
                RustLinkPreviewStore(runtime.hostProvider),
                settings(previewsEnabled = options.previewsEnabled, autoResolve = options.autoResolve),
                scope,
            )
            val rebuilds = mutableListOf<Uuid>()
            val controller = LinkPreviewController(
                cache = cache,
                malwareFilter = MalwareDomainFilter { options.blocked },
                scope = scope,
                isChannelMessage = { false },
                onRebuild = { rebuilds.add(it) },
            )
            block(Harness(runtime, controller, fetcher, rebuilds))
        }
    }

    @Test
    fun malwareGateShortCircuitsBeforeAnyFetch() = runTest {
        withHarness(fetchResult("https://evil.com/x"), HarnessOptions(blocked = setOf("evil.com"))) { harness ->
            val message = ChatFixtures.message(text = "check https://evil.com/x")

            harness.controller.requestPreviewFetch(message)

            assertEquals(PreviewLoadState.MALWARE_WARNING, harness.controller.previewState(message.id))
            assertEquals(0, harness.fetcher.calls)
        }
    }

    @Test
    fun resolvesToLoadedWithPayloadAndBytes() = runTest {
        withHarness(fetchResult("https://ok.com/p")) { harness ->
            val message = ChatFixtures.message(text = "see https://ok.com/p")

            harness.controller.requestPreviewFetch(message)

            assertEquals(PreviewLoadState.LOADED, harness.controller.previewState(message.id))
            assertEquals(1, harness.fetcher.calls)
            assertEquals("Title", harness.controller.loadedPreview(message.id)?.title)
            assertNotNull(harness.controller.previewImageBytes(message.id))
        }
    }

    @Test
    fun scopeOffParksAsDisabledWithoutFetching() = runTest {
        withHarness(fetchResult("https://ok.com/p"), HarnessOptions(autoResolve = false)) { harness ->
            val message = ChatFixtures.message(text = "see https://ok.com/p")

            harness.controller.requestPreviewFetch(message)

            assertEquals(PreviewLoadState.DISABLED, harness.controller.previewState(message.id))
            assertEquals(0, harness.fetcher.calls)
        }
    }

    @Test
    fun manualFetchBypassesScopeGate() = runTest {
        withHarness(fetchResult("https://ok.com/p"), HarnessOptions(autoResolve = false)) { harness ->
            val message = ChatFixtures.message(text = "see https://ok.com/p")

            harness.controller.requestPreviewFetch(message)
            assertEquals(PreviewLoadState.DISABLED, harness.controller.previewState(message.id))

            harness.controller.manualFetch(message)
            assertEquals(PreviewLoadState.LOADED, harness.controller.previewState(message.id))
            assertEquals(1, harness.fetcher.calls)
        }
    }

    @Test
    fun noMetadataResolvesToNoPreview() = runTest {
        withHarness(result = null) { harness ->
            val message = ChatFixtures.message(text = "see https://ok.com/p")

            harness.controller.requestPreviewFetch(message)

            assertEquals(PreviewLoadState.NO_PREVIEW, harness.controller.previewState(message.id))
        }
    }

    @Test
    fun retryRefetchesAFailedRowPastTheNegativeCache() = runTest {
        withHarness(result = null) { harness ->
            val message = ChatFixtures.message(text = "see https://ok.com/p")

            harness.controller.requestPreviewFetch(message)
            assertEquals(PreviewLoadState.NO_PREVIEW, harness.controller.previewState(message.id))

            harness.controller.retryFetch(message)

            assertEquals(2, harness.fetcher.calls)
        }
    }

    @Test
    fun retryNeverRefetchesAMalwareFlaggedRow() = runTest {
        withHarness(fetchResult("https://evil.com/x"), HarnessOptions(blocked = setOf("evil.com"))) { harness ->
            val message = ChatFixtures.message(text = "check https://evil.com/x")

            harness.controller.requestPreviewFetch(message)
            harness.controller.retryFetch(message)

            assertEquals(PreviewLoadState.MALWARE_WARNING, harness.controller.previewState(message.id))
            assertEquals(0, harness.fetcher.calls)
        }
    }

    @Test
    fun rehydrateDoesNotOverwriteMalwareWarning() = runTest {
        withHarness(fetchResult("https://evil.com/x"), HarnessOptions(blocked = setOf("evil.com"))) { harness ->
            val message = ChatFixtures.message(text = "check https://evil.com/x")

            harness.controller.requestPreviewFetch(message)
            harness.controller.rehydrate(message.id, LinkPreviewData(url = "https://evil.com/x", title = "cached"))

            assertEquals(PreviewLoadState.MALWARE_WARNING, harness.controller.previewState(message.id))
        }
    }

    @Test
    fun anImageUrlLoadsCachedBytes() = runTest {
        val url = "https://cdn.example.com/hero.jpg"
        val bytes = MIN_GIF
        withHarness(fetchResult(url), HarnessOptions(inlineResult = InlineImageHttpResult.Image(bytes))) { harness ->
            val message = ChatFixtures.message(text = "see $url")

            harness.controller.requestPreviewFetch(message)

            assertEquals(PreviewLoadState.LOADED, harness.controller.previewState(message.id))
            assertEquals(1, harness.fetcher.inlineCalls)
            assertEquals(0, harness.fetcher.calls)
            assertTrue(harness.controller.inlineImageBytes(message.id).contentEquals(bytes))
            assertTrue(harness.controller.inlineImageIsGIF(message.id))
            assertTrue(harness.controller.routesToInlineImage(url))
        }
    }

    @Test
    fun aLoadedImageThatCannotDecodeReroutesToPagePreview() = runTest {
        val url = "https://cdn.example.com/broken.jpg"
        withHarness(
            fetchResult(url),
            HarnessOptions(inlineResult = InlineImageHttpResult.Image(byteArrayOf(1, 2, 3))),
        ) { harness ->
            val message = ChatFixtures.message(text = "see $url")

            harness.controller.requestPreviewFetch(message)
            assertEquals(PreviewLoadState.LOADED, harness.controller.previewState(message.id))

            harness.controller.onInlineImageLoadFailed(message.id)

            assertEquals(1, harness.fetcher.calls)
            assertFalse(harness.controller.routesToInlineImage(url))
            assertEquals(PreviewLoadState.LOADED, harness.controller.previewState(message.id))
            assertNotNull(harness.controller.loadedPreview(message.id))
        }
    }

    @Test
    fun anImageUrlThatServesHtmlReroutesToThePagePreview() = runTest {
        val url = "https://i.imgur.com/abc.jpg"
        withHarness(fetchResult(url), HarnessOptions(htmlPage = true)) { harness ->
            val message = ChatFixtures.message(text = "see $url")

            harness.controller.requestPreviewFetch(message)

            assertEquals(1, harness.fetcher.htmlProbes)
            assertEquals(1, harness.fetcher.calls)
            assertEquals(PreviewLoadState.LOADED, harness.controller.previewState(message.id))
            assertNotNull(harness.controller.loadedPreview(message.id))
            assertFalse(harness.controller.routesToInlineImage(url))
        }
    }

    @Test
    fun aNotImageInlineFetchReroutesToThePagePreview() = runTest {
        val url = "https://cdn.example.com/hero.jpg"
        withHarness(fetchResult(url), HarnessOptions(inlineResult = InlineImageHttpResult.HtmlPage)) { harness ->
            val message = ChatFixtures.message(text = "see $url")

            harness.controller.requestPreviewFetch(message)

            assertEquals(1, harness.fetcher.inlineCalls)
            assertEquals(1, harness.fetcher.calls)
            assertEquals(PreviewLoadState.LOADED, harness.controller.previewState(message.id))
            assertNotNull(harness.controller.loadedPreview(message.id))
            assertFalse(harness.controller.routesToInlineImage(url))
        }
    }

    @Test
    fun aTwinSharingAPageUrlSkipsTheInlineImagePath() = runTest {
        val url = "https://cdn.example.com/shot.jpg"
        withHarness(fetchResult(url), HarnessOptions(inlineResult = InlineImageHttpResult.HtmlPage)) { harness ->
            val first = ChatFixtures.message(text = "see $url")
            val twin = ChatFixtures.message(text = "also $url")

            harness.controller.requestPreviewFetch(first)
            harness.controller.requestPreviewFetch(twin)

            assertEquals(1, harness.fetcher.inlineCalls)
            assertEquals(1, harness.fetcher.calls)
            assertEquals(PreviewLoadState.LOADED, harness.controller.previewState(twin.id))
            assertNotNull(harness.controller.loadedPreview(twin.id))
            assertFalse(harness.controller.routesToInlineImage(url))
        }
    }

    @Test
    fun rerouteToPagePreviewAllowsRebuildToCallDetectUrlWithoutConcurrentModification() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher)
        TestRustRuntime("mc1-lp-reroute-cme-", ioDispatcher = dispatcher).use { runtime ->
            val url = "https://cdn.example.com/shared.jpg"
            val inlineGate = kotlinx.coroutines.CompletableDeferred<InlineImageHttpResult>()
            val fetcher = object : LinkMetadataFetcher {
                var metadataCalls = 0
                    private set

                override suspend fun fetchMetadata(url: String): LinkPreviewFetchResult {
                    metadataCalls++
                    return fetchResult(url)
                }

                override suspend fun isDirectFetchAllowed(url: String): Boolean = true

                override suspend fun fetchInlineImage(url: String): InlineImageHttpResult = inlineGate.await()
            }
            val cache = LinkPreviewCache(
                fetcher,
                RustLinkPreviewStore(runtime.hostProvider),
                settings(previewsEnabled = true, autoResolve = true),
                scope,
            )
            val twin = ChatFixtures.message(text = "twin $url")
            val first = ChatFixtures.message(text = "first $url")
            val tail = ChatFixtures.message(text = "tail https://other.example.com/page")
            val messages = mapOf(twin.id to twin, first.id to first, tail.id to tail)
            val rebuiltIds = mutableListOf<Uuid>()
            val observedIdleDuringRebuild = mutableSetOf<Uuid>()
            lateinit var controller: LinkPreviewController
            controller = LinkPreviewController(
                cache = cache,
                malwareFilter = MalwareDomainFilter { emptySet() },
                scope = scope,
                isChannelMessage = { false },
                onRebuild = { id ->
                    rebuiltIds += id
                    if (controller.previewState(id) == PreviewLoadState.IDLE) observedIdleDuringRebuild += id
                    messages[id]?.let { controller.detectUrl(it) }
                },
            )

            controller.requestPreviewFetch(twin)
            controller.requestPreviewFetch(first)
            controller.detectUrl(tail)
            assertEquals(PreviewLoadState.LOADING, controller.previewState(twin.id))
            assertEquals(PreviewLoadState.LOADING, controller.previewState(first.id))

            inlineGate.complete(InlineImageHttpResult.HtmlPage)
            testScheduler.runCurrent()

            assertTrue(twin.id in rebuiltIds)
            assertTrue(first.id in rebuiltIds)
            assertTrue(observedIdleDuringRebuild.isNotEmpty(), "Positive witness: twin reset must fire onRebuild")
            assertEquals(PreviewLoadState.LOADED, controller.previewState(twin.id))
            assertEquals(PreviewLoadState.LOADED, controller.previewState(first.id))
            assertEquals(1, fetcher.metadataCalls)
            assertFalse(controller.routesToInlineImage(url))
        }
    }

    @Test
    fun aPageUrlWithPreviewsOffSettlesTextOnly() = runTest {
        val url = "https://cdn.example.com/hero.jpg"
        withHarness(
            fetchResult(url),
            HarnessOptions(inlineResult = InlineImageHttpResult.HtmlPage, previewsEnabled = false),
        ) { harness ->
            val message = ChatFixtures.message(text = "see $url")

            harness.controller.requestPreviewFetch(message)
            assertEquals(PreviewLoadState.DISABLED, harness.controller.previewState(message.id))

            harness.controller.retryFetch(message)

            assertEquals(PreviewLoadState.NO_PREVIEW, harness.controller.previewState(message.id))
            assertEquals(1, harness.fetcher.inlineCalls)
            assertEquals(0, harness.fetcher.calls)
            assertFalse(harness.controller.routesToInlineImage(url))
        }
    }

    @Test
    fun anOrphanedLoadingStateIsResetSoASettledCacheCanPaint() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher)
        TestRustRuntime("mc1-lp-orphan-", ioDispatcher = dispatcher).use { runtime ->
            val gate = kotlinx.coroutines.CompletableDeferred<LinkPreviewFetchResult?>()
            val fetcher = object : LinkMetadataFetcher {
                override suspend fun fetchMetadata(url: String): LinkPreviewFetchResult? = gate.await()
            }
            val cache = LinkPreviewCache(
                fetcher,
                RustLinkPreviewStore(runtime.hostProvider),
                settings(),
                scope,
            )
            val rebuilds = mutableListOf<Uuid>()
            val controller = LinkPreviewController(
                cache = cache,
                malwareFilter = MalwareDomainFilter { emptySet() },
                scope = scope,
                isChannelMessage = { false },
                onRebuild = { rebuilds.add(it) },
            )
            val message = ChatFixtures.message(text = "see https://ok.com/p")

            controller.requestPreviewFetch(message)
            assertEquals(PreviewLoadState.LOADING, controller.previewState(message.id))
            controller.cancel(message.id)
            gate.complete(fetchResult("https://ok.com/p"))
            testScheduler.runCurrent()

            controller.requestPreviewFetch(message)
            testScheduler.runCurrent()

            assertEquals(PreviewLoadState.LOADED, controller.previewState(message.id))
            assertEquals("Title", controller.loadedPreview(message.id)?.title)
        }
    }

    @Test
    fun aFailedInlineFetchBecomesTapToRetry() = runTest {
        val url = "https://cdn.example.com/missing.jpg"
        withHarness(result = null) { harness ->
            val message = ChatFixtures.message(text = "see $url")

            harness.controller.requestPreviewFetch(message)

            assertEquals(PreviewLoadState.NO_PREVIEW, harness.controller.previewState(message.id))
            assertEquals(1, harness.fetcher.inlineCalls)
            assertEquals(0, harness.fetcher.calls)
        }
    }

    @Test
    fun manualFetchEnforcesMalwareGateWithNormalizedHost() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher)
        TestRustRuntime("mc1-lp-malware-", ioDispatcher = dispatcher).use { runtime ->
            val url = "https://EVIL.COM./payload"
            val blocked = mutableSetOf<String>()
            val fetcher = RecordingFetcher(fetchResult(url))
            val cache = LinkPreviewCache(
                fetcher,
                RustLinkPreviewStore(runtime.hostProvider),
                settings(previewsEnabled = false, autoResolve = false),
                scope,
            )
            val controller = LinkPreviewController(
                cache = cache,
                malwareFilter = MalwareDomainFilter { blocked },
                scope = scope,
                isChannelMessage = { false },
                onRebuild = {},
            )
            val message = ChatFixtures.message(text = "check $url")

            controller.requestPreviewFetch(message)
            assertEquals(PreviewLoadState.DISABLED, controller.previewState(message.id))

            blocked += "evil.com"
            controller.manualFetch(message)

            assertEquals(PreviewLoadState.MALWARE_WARNING, controller.previewState(message.id))
            assertEquals(0, fetcher.calls)
        }
    }

    private companion object {
        val MIN_GIF = byteArrayOf(
            'G'.code.toByte(),
            'I'.code.toByte(),
            'F'.code.toByte(),
            '8'.code.toByte(),
            '9'.code.toByte(),
            'a'.code.toByte(),
            1,
            0,
            1,
            0,
        )
    }
}
