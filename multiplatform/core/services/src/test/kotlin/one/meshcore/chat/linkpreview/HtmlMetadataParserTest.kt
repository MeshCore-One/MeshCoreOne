package one.meshcore.chat.linkpreview

import kotlinx.coroutines.test.runTest
import okio.Buffer
import one.meshcore.chat.InlineImageHttpResult
import one.meshcore.urlsafety.HostResolver
import java.net.HttpURLConnection
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HtmlMetadataParserTest {
    private val base = "https://example.com/page"

    private fun parse(head: String) = HtmlMetadataParser.parse("<html><head>$head</head><body></body></html>", base)

    @Test
    fun ogImageWinsOverTwitterImage() {
        val result = parse(
            """
            <meta property="twitter:image" content="https://example.com/twitter.png">
            <meta property="og:image" content="https://example.com/og.png">
            <meta property="og:title" content="Title">
            """.trimIndent(),
        )
        assertEquals("https://example.com/og.png", result?.imageUrl)
    }

    @Test
    fun attributeOrderIsIndependent() {
        val result = parse("""<meta content="https://example.com/og.png" name="og:image">""")
        assertEquals("https://example.com/og.png", result?.imageUrl)
    }

    @Test
    fun relativeImageResolvesAgainstBase() {
        val result = parse("""<meta property="og:image" content="/hero.png">""")
        assertEquals("https://example.com/hero.png", result?.imageUrl)
    }

    @Test
    fun htmlEntitiesInTitleAreDecoded() {
        val result = parse("""<meta property="og:title" content="Tom &amp; Jerry &lt;3">""")
        assertEquals("Tom & Jerry <3", result?.title)
    }

    @Test
    fun nonHttpImageIsDropped() {
        val result = parse(
            """
            <meta property="og:image" content="file:///etc/passwd">
            <meta property="og:title" content="Title">
            """.trimIndent(),
        )
        assertNull(result?.imageUrl)
        assertEquals("Title", result?.title)
    }

    @Test
    fun titleOnlyPageStillReturns() {
        val result = parse("""<meta property="og:title" content="Just a title">""")
        assertEquals("Just a title", result?.title)
        assertNull(result?.imageUrl)
    }

    @Test
    fun titleFallsBackToTitleTagThenSiteName() {
        assertEquals("Doc Title", parse("<title>Doc Title</title>")?.title)
        assertEquals("Site", parse("""<meta property="og:site_name" content="Site">""")?.title)
    }

    @Test
    fun faviconIsExtractedAndResolved() {
        val result = parse(
            """
            <title>Doc</title>
            <link rel="icon" href="/favicon.ico">
            """.trimIndent(),
        )
        assertEquals("https://example.com/favicon.ico", result?.iconUrl)
    }

    @Test
    fun pageWithNeitherTitleNorImageReturnsNull() {
        assertNull(HtmlMetadataParser.parse("<html><head></head><body>hi</body></html>", base))
    }

    @Test
    fun svgIconsAreRejectedAndAppleTouchIconWinsOverStandardIcon() {
        val svgOnly = parse(
            """
            <title>Doc</title>
            <link rel="icon" type="image/svg+xml" href="/icon.svg">
            <link rel="icon" href="/fallback.SVG?v=1">
            """.trimIndent(),
        )
        assertNull(svgOnly?.iconUrl)

        val touchAndStandard = parse(
            """
            <title>Doc</title>
            <link rel="icon" href="/favicon.png">
            <link rel="apple-touch-icon" href="/apple-touch.png">
            """.trimIndent(),
        )
        assertEquals("https://example.com/apple-touch.png", touchAndStandard?.iconUrl)
    }
}

class LinkPreviewServiceTest {
    private fun resolver(privateHosts: Set<String>) = HostResolver { host ->
        if (host in privateHosts) listOf("10.0.0.1") else listOf("93.184.216.34")
    }

    private class RecordingFetcher(
        private val html: String?,
        private val imageBytes: ByteArray? = byteArrayOf(1, 2, 3),
    ) : LinkContentFetcher {
        val htmlFetches = mutableListOf<String>()
        val imageFetches = mutableListOf<String>()

        override suspend fun fetchHtml(url: String): String? {
            htmlFetches += url
            return html
        }

        override suspend fun fetchImageBytes(url: String): ByteArray? {
            imageFetches += url
            return imageBytes
        }
    }

    private fun page(image: String? = null, title: String? = null): String = buildString {
        append("<html><head>")
        if (image != null) append("""<meta property="og:image" content="$image">""")
        if (title != null) append("""<meta property="og:title" content="$title">""")
        append("</head><body></body></html>")
    }

    @Test
    fun fetchesTitleAndImageForSafeUrls() = runTest {
        val fetcher = RecordingFetcher(page(image = "https://cdn.example/hero.png", title = "Hello"))
        val service = LinkPreviewService(resolver(emptySet()), fetcher)

        val result = service.fetchMetadata("https://example.com/page")

        assertEquals("Hello", result?.title)
        assertContentEquals(byteArrayOf(1, 2, 3), result?.imageBytes)
        assertEquals(listOf("https://cdn.example/hero.png"), fetcher.imageFetches)
    }

    @Test
    fun unsafePageUrlIsBlockedBeforeAnyFetch() = runTest {
        val fetcher = RecordingFetcher(page(title = "Hello"))
        val service = LinkPreviewService(resolver(privateHosts = setOf("example.com")), fetcher)

        assertNull(service.fetchMetadata("https://example.com/page"))
        assertTrue(fetcher.htmlFetches.isEmpty())
    }

    @Test
    fun scrapedImageOnPrivateHostIsDroppedButTitleSurvives() = runTest {
        val fetcher = RecordingFetcher(page(image = "https://intranet.local/hero.png", title = "Hello"))
        val service = LinkPreviewService(resolver(privateHosts = setOf("intranet.local")), fetcher)

        val result = service.fetchMetadata("https://example.com/page")

        assertEquals("Hello", result?.title)
        assertNull(result?.imageBytes)
        assertTrue(fetcher.imageFetches.isEmpty())
    }

    @Test
    fun nullHtmlYieldsNoPreview() = runTest {
        val service = LinkPreviewService(resolver(emptySet()), RecordingFetcher(html = null))
        assertNull(service.fetchMetadata("https://example.com/page"))
    }

    @Test
    fun pageWithoutTitleOrImageYieldsNoPreview() = runTest {
        val service = LinkPreviewService(resolver(emptySet()), RecordingFetcher(page()))
        assertNull(service.fetchMetadata("https://example.com/page"))
    }

    @Test
    fun titleOnlyPageReturnsWithoutImage() = runTest {
        val service = LinkPreviewService(resolver(emptySet()), RecordingFetcher(page(title = "Only title")))
        val result = service.fetchMetadata("https://example.com/page")
        assertEquals("Only title", result?.title)
        assertNull(result?.imageBytes)
    }

    @Test
    fun blocksMalwareHostsAndRedirectsAtServiceAndFetcherBoundary() = runTest {
        val blocked = setOf("evil.example")
        val isBlocked: suspend (String) -> Boolean = { it in blocked }
        val fetcher = RecordingFetcher(page(image = "https://EVIL.EXAMPLE./hero.png", title = "Safe"))
        val service = LinkPreviewService(resolver(emptySet()), fetcher, isBlockedHost = isBlocked)

        assertNull(service.fetchMetadata("https://EVIL.EXAMPLE./page"))
        assertTrue(fetcher.htmlFetches.isEmpty())

        val safePageResult = service.fetchMetadata("https://example.com/page")
        assertEquals("Safe", safePageResult?.title)
        assertNull(safePageResult?.imageBytes)
        assertTrue(fetcher.imageFetches.isEmpty())
    }

    @Test
    fun redirectResolverCapsAtFiveHopsAndBlocksMalwareRedirects() = runTest {
        val blocked = setOf("evil.example")
        val isBlocked: suspend (String) -> Boolean = { it in blocked }
        val publicResolver = resolver(emptySet())

        val fiveHops = RedirectSafetyResolver.resolve(
            startUrl = "https://example.com/hop-0",
            hopReader = RedirectHopReader { url ->
                val index = url.substringAfter("hop-").toInt()
                if (index < 5) "https://example.com/hop-${index + 1}" else null
            },
            resolver = publicResolver,
            isBlockedHost = isBlocked,
        )
        assertEquals("https://example.com/hop-5", fiveHops)

        val sixHops = RedirectSafetyResolver.resolve(
            startUrl = "https://example.com/hop-0",
            hopReader = RedirectHopReader { url ->
                val index = url.substringAfter("hop-").toInt()
                if (index < 6) "https://example.com/hop-${index + 1}" else null
            },
            resolver = publicResolver,
            isBlockedHost = isBlocked,
        )
        assertNull(sixHops)

        var requestedBlocked = false
        val redirectToBlocked = RedirectSafetyResolver.resolve(
            startUrl = "https://example.com/start",
            hopReader = RedirectHopReader { url ->
                if ("evil.example" in url) {
                    requestedBlocked = true
                    null
                } else {
                    "https://EVIL.EXAMPLE./payload"
                }
            },
            resolver = publicResolver,
            isBlockedHost = isBlocked,
        )
        assertNull(redirectToBlocked)
        assertFalse(requestedBlocked)
    }

    @Test
    fun okHttpFetcherRejectsSvgIconsAndDownsamplesRasterIcons() = runTest {
        var iconFitCalled = false
        val processor = object : PreviewImageProcessor {
            override fun fit(bytes: ByteArray): ByteArray? = error("fit must not be called for icons")
            override fun fitIcon(bytes: ByteArray): ByteArray {
                iconFitCalled = true
                return bytes
            }
        }
        val engine = LinkContentTestEngine { request, _ ->
            when (request.url.encodedPath) {
                "/icon.svg" -> contentResponse(
                    request = request,
                    body = Buffer().writeUtf8("<svg xmlns='http://www.w3.org/2000/svg'></svg>"),
                    mime = "image/svg+xml",
                )
                "/icon.png" -> contentResponse(request = request, body = Buffer().write(LINK_CONTENT_PNG))
                else -> contentResponse(
                    request = request,
                    status = HttpURLConnection.HTTP_NOT_FOUND,
                    body = Buffer(),
                    mime = "text/plain",
                )
            }
        }
        val fetcher = OkHttpLinkContentFetcher(engine.client(), LINK_CONTENT_RESOLVER, processor)

        assertNull(fetcher.fetchIconBytes("https://example.com/icon.svg"))
        assertFalse(iconFitCalled)

        val icon = fetcher.fetchIconBytes("https://example.com/icon.png")
        assertNotNull(icon)
        assertTrue(iconFitCalled)

        assertEquals(
            InlineImageHttpResult.Failed,
            fetcher.fetchInlineImage("https://example.com/icon.svg"),
        )
    }
}

class LinkPreviewUrlExtractorTest {
    @Test
    fun extractsFirstHttpUrlFromSurroundingText() {
        assertEquals(
            "https://example.com/article",
            LinkPreviewUrlExtractor.extractFirst("see https://example.com/article now"),
        )
    }

    @Test
    fun trimsTrailingSentencePunctuation() {
        assertEquals("https://example.com", LinkPreviewUrlExtractor.extractFirst("visit https://example.com."))
    }

    @Test
    fun expandsGiphyShortCodeWhenItIsTheWholeMessage() {
        assertEquals(
            "https://media.giphy.com/media/abc123/giphy.gif",
            LinkPreviewUrlExtractor.extractFirst("g:abc123"),
        )
    }

    @Test
    fun doesNotExpandGiphyShortCodeMixedWithOtherText() {
        assertNull(LinkPreviewUrlExtractor.extractFirst("look g:abc"))
    }

    @Test
    fun dropsUrlInsideAMentionToken() {
        assertEquals(
            "https://ok.com",
            LinkPreviewUrlExtractor.extractFirst("@[https://evil.com] and https://ok.com"),
        )
    }

    @Test
    fun returnsNullWhenNoLinkPresent() {
        assertNull(LinkPreviewUrlExtractor.extractFirst("no links in this message"))
    }

    @Test
    fun extractsEveryEligibleUrlInOrder() {
        assertEquals(
            listOf("https://a.com", "https://b.com"),
            LinkPreviewUrlExtractor.extractAll("https://a.com then https://b.com"),
        )
    }

    @Test
    fun extractsASchemeLessHostAsHttp() {
        assertEquals("http://example.com", LinkPreviewUrlExtractor.extractFirst("see example.com now"))
    }
}
