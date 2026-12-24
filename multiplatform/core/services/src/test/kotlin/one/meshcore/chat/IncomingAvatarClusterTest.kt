package one.meshcore.chat

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import one.meshcore.model.MessageDirection
import one.meshcore.model.Uuid
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.chat.putU32be
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImageDimensionReaderTest {
    @Test
    fun readsPngIhdr() {
        val bytes = ByteArray(24)
        bytes[0] = 0x89.toByte()
        bytes[1] = 'P'.code.toByte()
        bytes[2] = 'N'.code.toByte()
        bytes[3] = 'G'.code.toByte()
        bytes[12] = 'I'.code.toByte()
        bytes[13] = 'H'.code.toByte()
        bytes[14] = 'D'.code.toByte()
        bytes[15] = 'R'.code.toByte()
        putU32be(bytes, 16, 800)
        putU32be(bytes, 20, 400)
        assertEquals(ImagePixelSize(800, 400), ImageDimensionReader.read(bytes))
    }

    @Test
    fun readsGifLogicalScreen() {
        val bytes = ByteArray(10)
        bytes[0] = 'G'.code.toByte()
        bytes[1] = 'I'.code.toByte()
        bytes[2] = 'F'.code.toByte()
        bytes[3] = '8'.code.toByte()
        bytes[4] = '9'.code.toByte()
        bytes[5] = 'a'.code.toByte()
        bytes[6] = 0x20
        bytes[7] = 0x03
        bytes[8] = 0x90.toByte()
        bytes[9] = 0x01
        assertEquals(ImagePixelSize(800, 400), ImageDimensionReader.read(bytes))
    }

    @Test
    fun readsJpegSof0() {
        val bytes = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xC0.toByte(),
            0x00, 0x0B,
            0x08,
            0x01, 0x90.toByte(),
            0x03, 0x20,
        )
        assertEquals(ImagePixelSize(800, 400), ImageDimensionReader.read(bytes))
    }

    @Test
    fun readsJpegSizeAfterSkippedSegments() {
        val sof = byteArrayOf(
            0xFF.toByte(), 0xC0.toByte(),
            0x00, 0x0B,
            0x08,
            0x01, 0x90.toByte(),
            0x03, 0x20,
        )
        val afterDht = byteArrayOf(
            0xFF.toByte(),
            0xD8.toByte(),
            0xFF.toByte(),
            0xC4.toByte(),
            0x00,
            0x02,
        ) + sof
        val afterRst = byteArrayOf(
            0xFF.toByte(),
            0xD8.toByte(),
            0xFF.toByte(),
            0xD0.toByte(),
        ) + sof
        assertEquals(ImagePixelSize(800, 400), ImageDimensionReader.read(afterDht))
        assertEquals(ImagePixelSize(800, 400), ImageDimensionReader.read(afterRst))
    }

    @Test
    fun readsJpegSizeWithItuFillBytesBeforeSofMarker() {
        val withFillBytes = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xC0.toByte(),
            0x00, 0x0B,
            0x08,
            0x01, 0x90.toByte(),
            0x03, 0x20,
        )
        assertEquals(ImagePixelSize(800, 400), ImageDimensionReader.read(withFillBytes))
    }

    @Test
    fun rejectsTruncatedOrCorruptJpeg() {
        assertNull(ImageDimensionReader.read(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x00, 0x00)))
        assertNull(
            ImageDimensionReader.read(
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xC4.toByte(), 0x00, 0x00),
            ),
        )
        assertNull(
            ImageDimensionReader.read(
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08),
            ),
        )
    }

    @Test
    fun readsWebpVp8x() {
        val bytes = ByteArray(30)
        writeAscii(bytes, 0, "RIFF")
        writeAscii(bytes, 8, "WEBP")
        writeAscii(bytes, 12, "VP8X")
        bytes[24] = 0x1F
        bytes[25] = 0x03
        bytes[26] = 0x00
        bytes[27] = 0x8F.toByte()
        bytes[28] = 0x01
        bytes[29] = 0x00
        assertEquals(ImagePixelSize(800, 400), ImageDimensionReader.read(bytes))
    }

    @Test
    fun rejectsGarbageAndEmpty() {
        assertNull(ImageDimensionReader.read(byteArrayOf(1, 2, 3)))
        assertNull(ImageDimensionReader.read(byteArrayOf()))
    }

    @Test
    fun enforcesSingleFrameSourcePixelLimits() {
        assertEquals(ImagePixelSize(16_384, 1), ImageDimensionReader.read(pngHeader(16_384, 1)))
        assertNull(ImageDimensionReader.read(pngHeader(16_385, 1)))
        assertEquals(ImagePixelSize(8_000, 8_000), ImageDimensionReader.read(pngHeader(8_000, 8_000)))
        assertNull(ImageDimensionReader.read(pngHeader(8_001, 8_000)))
        assertNull(ImageDimensionReader.read(pngHeader(10_000, 10_000)))
        assertNull(ImageDimensionReader.read(gifWithFrames(100, 100, listOf(100 to 100, 20_000 to 20_000))))
        assertNull(ImageDimensionReader.read(gifWithFrames(100, 100, listOf(100 to 100, 10_000 to 10_000))))
    }

    @Test
    fun enforcesGifFrameCountAndCumulativeDecodedByteBudget() {
        val withinFrameLimit = gifWithFrames(
            logicalWidth = 10,
            logicalHeight = 10,
            frames = List(ImageDimensionReader.MAX_GIF_FRAME_COUNT) { 10 to 10 },
        )
        assertEquals(ImagePixelSize(10, 10), ImageDimensionReader.read(withinFrameLimit))

        val overFrameLimit = gifWithFrames(
            logicalWidth = 10,
            logicalHeight = 10,
            frames = List(ImageDimensionReader.MAX_GIF_FRAME_COUNT + 1) { 10 to 10 },
        )
        assertNull(ImageDimensionReader.read(overFrameLimit))

        val withinByteBudget = gifWithFrames(
            logicalWidth = 1000,
            logicalHeight = 1000,
            frames = List(8) { 1000 to 1000 },
        )
        assertEquals(ImagePixelSize(1000, 1000), ImageDimensionReader.read(withinByteBudget))

        val overByteBudget = gifWithFrames(
            logicalWidth = 1000,
            logicalHeight = 1000,
            frames = List(9) { 1000 to 1000 },
        )
        assertNull(ImageDimensionReader.read(overByteBudget))
    }

    private fun pngHeader(width: Int, height: Int): ByteArray = ByteArray(24).also { bytes ->
        bytes[0] = 0x89.toByte()
        bytes[1] = 'P'.code.toByte()
        bytes[2] = 'N'.code.toByte()
        bytes[3] = 'G'.code.toByte()
        writeAscii(bytes, 12, "IHDR")
        putU32be(bytes, 16, width)
        putU32be(bytes, 20, height)
    }

    private fun gifWithFrames(logicalWidth: Int, logicalHeight: Int, frames: List<Pair<Int, Int>>): ByteArray {
        val out = ArrayList<Byte>()
        "GIF89a".forEach { out.add(it.code.toByte()) }
        out.add((logicalWidth and 0xFF).toByte())
        out.add(((logicalWidth ushr 8) and 0xFF).toByte())
        out.add((logicalHeight and 0xFF).toByte())
        out.add(((logicalHeight ushr 8) and 0xFF).toByte())
        out.add(0x00)
        out.add(0x00)
        out.add(0x00)
        for ((w, h) in frames) {
            out.add(0x2C)
            repeat(4) { out.add(0x00) }
            out.add((w and 0xFF).toByte())
            out.add(((w ushr 8) and 0xFF).toByte())
            out.add((h and 0xFF).toByte())
            out.add(((h ushr 8) and 0xFF).toByte())
            out.add(0x00)
            out.add(0x02)
            out.add(0x02)
            out.add(0x44)
            out.add(0x01)
            out.add(0x00)
        }
        out.add(0x3B)
        return out.toByteArray()
    }

    private fun writeAscii(bytes: ByteArray, offset: Int, value: String) {
        value.forEachIndexed { index, char -> bytes[offset + index] = char.code.toByte() }
    }
}

class ImageURLClassifierTest {
    @Test
    fun directExtensionsAreImageUrls() {
        assertTrue(ImageURLClassifier.isDirectImageURL("https://cdn.example.com/a.jpg"))
        assertTrue(ImageURLClassifier.isDirectImageURL("https://cdn.example.com/a.JPEG"))
        assertTrue(ImageURLClassifier.isDirectImageURL("https://cdn.example.com/a.png?x=1"))
        assertTrue(ImageURLClassifier.isDirectImageURL("https://cdn.example.com/a.gif#frag"))
        assertTrue(ImageURLClassifier.isDirectImageURL("https://cdn.example.com/a.webp"))
        assertTrue(ImageURLClassifier.isDirectImageURL("https://cdn.example.com/a.heic"))
        assertFalse(ImageURLClassifier.isDirectImageURL("https://cdn.example.com/a.html"))
        assertFalse(ImageURLClassifier.isDirectImageURL("https://cdn.example.com/a"))
    }

    @Test
    fun htmlContentTypeIsAPageNotAnImage() {
        assertTrue(ImageURLClassifier.isHtmlContentType("text/html"))
        assertTrue(ImageURLClassifier.isHtmlContentType("text/html; charset=utf-8"))
        assertFalse(ImageURLClassifier.isHtmlContentType("image/jpeg"))
        assertFalse(ImageURLClassifier.isHtmlContentType(null))
        assertFalse(ImageURLClassifier.isHtmlContentType(""))
    }

    @Test
    fun giphyPageResolvesToMediaUrl() {
        val page = "https://giphy.com/gifs/funny-cat-abc123"
        val resolved = ImageURLClassifier.resolveImageURL(page)
        assertEquals("https://i.giphy.com/media/abc123/giphy.gif", resolved)
        assertTrue(ImageURLClassifier.isImageURL(page))
        assertEquals(resolved, ImageURLClassifier.directImageURL(page))
    }

    @Test
    fun giphyGifSlugEndingInHyphenDoesNotResolve() {
        val page = "https://giphy.com/gifs/funny-cat-"
        assertNull(ImageURLClassifier.resolveImageURL(page))
        assertFalse(ImageURLClassifier.isImageURL(page))
        assertEquals(page, ImageURLClassifier.directImageURL(page))
        assertFalse(ImageURLClassifier.isGifURL(page))
    }

    @Test
    fun giphyEmbedResolves() {
        val page = "https://www.giphy.com/embed/xyz789"
        assertEquals("https://i.giphy.com/media/xyz789/giphy.gif", ImageURLClassifier.resolveImageURL(page))
    }

    @Test
    fun directGiphyMediaDoesNotReResolve() {
        val media = "https://i.giphy.com/media/abc/giphy.gif"
        assertNull(ImageURLClassifier.resolveImageURL(media))
        assertTrue(ImageURLClassifier.isDirectImageURL(media))
        assertEquals(media, ImageURLClassifier.directImageURL(media))
    }

    @Test
    fun nonImagePageIsNotImageUrl() {
        assertFalse(ImageURLClassifier.isImageURL("https://example.com/article"))
        assertEquals(
            "https://example.com/article",
            ImageURLClassifier.directImageURL("https://example.com/article"),
        )
    }

    @Test
    fun gifUrlsAreDetected() {
        assertTrue(ImageURLClassifier.isGifURL("https://cdn.example.com/a.gif"))
        assertTrue(ImageURLClassifier.isGifURL("https://cdn.example.com/a.GIF?x=1"))
        assertFalse(ImageURLClassifier.isGifURL("https://cdn.example.com/a.png"))
        assertFalse(ImageURLClassifier.isGifURL("https://example.com/article"))
    }

    @Test
    fun giphyPageIsDetectedAsGif() {
        assertTrue(ImageURLClassifier.isGifURL("https://giphy.com/gifs/funny-cat-abc123"))
    }
}

class IncomingAvatarClusterTest {
    @Test
    fun twoIncomingSameSenderSixtySecondsFirstHidesSecondShows() {
        val first = ChatFixtures.channelMessage(timestamp = 1000, senderName = "Alice")
        val second = ChatFixtures.channelMessage(timestamp = 1060, senderName = "Alice")
        assertFalse(computeDisplayFlags(first, previous = null, next = second).isClusterEnd)
        assertTrue(computeDisplayFlags(second, previous = first, next = null).isClusterEnd)
    }

    @Test
    fun senderChangeBothShow() {
        val first = ChatFixtures.channelMessage(timestamp = 1000, senderName = "Alice")
        val second = ChatFixtures.channelMessage(timestamp = 1060, senderName = "Bob")
        assertTrue(computeDisplayFlags(first, previous = null, next = second).isClusterEnd)
        assertTrue(computeDisplayFlags(second, previous = first, next = null).isClusterEnd)
    }

    @Test
    fun incomingThenOutgoingIncomingShows() {
        val incoming = ChatFixtures.channelMessage(timestamp = 1000, senderName = "Alice")
        val outgoing = ChatFixtures.channelMessage(
            timestamp = 1060,
            senderName = null,
            direction = MessageDirection.OUTGOING,
        )
        assertTrue(computeDisplayFlags(incoming, previous = null, next = outgoing).isClusterEnd)
    }

    @Test
    fun threeHundredSecondGapStillClusters() {
        val first = ChatFixtures.channelMessage(timestamp = 1000, senderName = "Alice")
        val second = ChatFixtures.channelMessage(timestamp = 1300, senderName = "Alice")
        assertFalse(computeDisplayFlags(first, previous = null, next = second).isClusterEnd)
        assertTrue(computeDisplayFlags(second, previous = first, next = null).isClusterEnd)
    }

    @Test
    fun threeHundredOneSecondGapBreaksCluster() {
        val first = ChatFixtures.channelMessage(timestamp = 1000, senderName = "Alice")
        val second = ChatFixtures.channelMessage(timestamp = 1301, senderName = "Alice")
        assertTrue(computeDisplayFlags(first, previous = null, next = second).isClusterEnd)
    }

    @Test
    fun twoNilNameIncomingBothShow() {
        val first = ChatFixtures.channelMessage(timestamp = 1000, senderName = null)
        val second = ChatFixtures.channelMessage(timestamp = 1060, senderName = null)
        assertTrue(computeDisplayFlags(first, previous = null, next = second).isClusterEnd)
        assertTrue(computeDisplayFlags(second, previous = first, next = null).isClusterEnd)
    }

    @Test
    fun twoEmptyNameIncomingFirstHidesSecondShows() {
        val first = ChatFixtures.channelMessage(timestamp = 1000, senderName = "")
        val second = ChatFixtures.channelMessage(timestamp = 1060, senderName = "")
        assertFalse(computeDisplayFlags(first, previous = null, next = second).isClusterEnd)
        assertTrue(computeDisplayFlags(second, previous = first, next = null).isClusterEnd)
    }

    @Test
    fun incomingDmsNeverShowAvatar() {
        val first = ChatFixtures.dmMessage(timestamp = 1000)
        val second = ChatFixtures.dmMessage(timestamp = 1060)
        assertFalse(computeDisplayFlags(first, previous = null, next = second).isClusterEnd)
        assertFalse(computeDisplayFlags(second, previous = first, next = null).isClusterEnd)
    }

    @Test
    fun clusterEndResolvesUniqueNameIdentity() {
        val alice = ChatFixtures.contact(name = "Alice").copy(avatarImageData = byteArrayOf(7, 7))
        val table = IncomingAvatarIdentity.identitiesFrom(listOf(alice))
        val message = ChatFixtures.channelMessage(timestamp = 1000, senderName = "Alice")
        val inputs = buildInputsForMessage(
            message = message,
            flags = computeDisplayFlags(message, previous = null, next = null),
            dividerMessageID = null,
            resolveSender = SenderNameResolver { NodeNameResolution("Alice", NodeNameMatchKind.EXACT) },
            context = MessageBuildContext(incomingAvatarTable = { table }),
        )
        assertEquals(alice.id, inputs.incomingAvatar?.matchedContactID)
        assertEquals("Alice", inputs.incomingAvatar?.name)
    }

    @Test
    fun outgoingChannelHidesAvatar() {
        val message = ChatFixtures.channelMessage(
            timestamp = 1000,
            senderName = null,
            direction = MessageDirection.OUTGOING,
        )
        assertFalse(computeDisplayFlags(message, previous = null, next = null).isClusterEnd)
    }
}

class IncomingAvatarIdentityTest {
    @Test
    fun revisionOfNilOrEmptyIsNull() {
        assertNull(IncomingAvatarIdentity.revision(null))
        assertNull(IncomingAvatarIdentity.revision(ByteArray(0)))
    }

    @Test
    fun resolveTrimsSenderNodeNameBeforeTableLookup() {
        val photo = IncomingAvatarIdentity(
            name = "Alice",
            matchedContactID = Uuid.normalized("A0000000-0000-0000-0000-000000000001"),
            imageRevision = 1,
        )
        val resolved = IncomingAvatarIdentity.resolve(
            senderNodeName = " Alice ",
            displayName = " Alice ",
            table = mapOf("alice" to photo),
        )
        assertEquals(photo, resolved)
    }

    @Test
    fun resolveDoesNotUseDisplayNameAsATableKey() {
        val photo = IncomingAvatarIdentity(
            name = "Alice",
            matchedContactID = Uuid.normalized("A0000000-0000-0000-0000-000000000001"),
            imageRevision = 1,
        )
        val resolved = IncomingAvatarIdentity.resolve(
            senderNodeName = null,
            displayName = "Alice",
            table = mapOf("alice" to photo),
        )
        assertEquals(IncomingAvatarIdentity.initials(name = "Alice"), resolved)
    }

    @Test
    fun identitiesFromOmitsCollidingNames() {
        val alice = ChatFixtures.contact(name = "Alice")
        val alice2 = ChatFixtures.contact(name = "Alice")
        val bob = ChatFixtures.contact(name = "Bob")
        val table = IncomingAvatarIdentity.identitiesFrom(listOf(alice, alice2, bob))
        assertNull(table["alice"])
        assertEquals(bob.id, table["bob"]?.matchedContactID)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class InlineImageCacheTest {
    private val gif = byteArrayOf(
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

    @Test
    fun fetchReturnsLoadedBytesAndDecodedLookupSurvives() = runTest {
        val cache = InlineImageCache(
            fetchBody = { InlineImageHttpResult.Image(gif) },
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
        )
        val result = cache.fetchImageData("https://cdn.example/a.gif")
        assertIs<InlineImageResult.Loaded>(result)
        assertTrue(result.data.contentEquals(gif))
        cache.storeDecoded(CachedDecodedImage(gif, isGIF = true), "https://cdn.example/a.gif")
        assertTrue(cache.decoded("https://cdn.example/a.gif")?.bytes.contentEquals(gif))
    }

    @Test
    fun htmlBodyIsNotImageAndSticksAcrossLookups() = runTest {
        val cache = InlineImageCache(
            fetchBody = { InlineImageHttpResult.HtmlPage },
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
        )
        assertEquals(InlineImageResult.NotImage, cache.fetchImageData("https://i.imgur.com/x.jpg"))
        assertTrue(cache.servesHtmlPage("https://i.imgur.com/x.jpg"))
    }

    @Test
    fun failedUrlIsNegativeCachedUntilCleared() = runTest {
        var calls = 0
        val cache = InlineImageCache(
            fetchBody = {
                calls += 1
                InlineImageHttpResult.Failed
            },
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
        )
        val url = "https://cdn.example/missing.png"
        assertEquals(InlineImageResult.Failed, cache.fetchImageData(url))
        assertEquals(InlineImageResult.Failed, cache.fetchImageData(url))
        assertEquals(1, calls)
        cache.clearFailure(url)
        assertEquals(InlineImageResult.Failed, cache.fetchImageData(url))
        assertEquals(2, calls)
    }

    @Test
    fun decodedFifoKeepsTheNewestWhenOverEntryCap() = runTest {
        val cache = InlineImageCache(
            fetchBody = { InlineImageHttpResult.Failed },
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
        )
        repeat(InlineImageCache.MAX_DECODED_ENTRY_COUNT + 1) { index ->
            cache.storeDecoded(
                CachedDecodedImage(byteArrayOf(index.toByte()), isGIF = false),
                "https://cdn.example/$index.png",
            )
        }
        assertNull(cache.decoded("https://cdn.example/0.png"))
        assertTrue(
            cache.decoded("https://cdn.example/${InlineImageCache.MAX_DECODED_ENTRY_COUNT}.png") != null,
        )
    }

    @Test
    fun failedSetEvictsLeastRecentlyUsedPastCapacity() = runTest {
        val fetched = mutableListOf<String>()
        val cache = InlineImageCache(
            fetchBody = { requestedUrl ->
                fetched += requestedUrl
                InlineImageHttpResult.Failed
            },
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
        )
        repeat(InlineImageCache.MAX_NEGATIVE_ENTRIES) { index ->
            assertEquals(InlineImageResult.Failed, cache.fetchImageData("https://cdn.example/fail-$index.png"))
        }
        assertEquals(InlineImageResult.Failed, cache.fetchImageData("https://cdn.example/fail-0.png"))
        assertEquals(InlineImageCache.MAX_NEGATIVE_ENTRIES, fetched.size)

        assertEquals(
            InlineImageResult.Failed,
            cache.fetchImageData("https://cdn.example/fail-${InlineImageCache.MAX_NEGATIVE_ENTRIES}.png"),
        )
        assertEquals(InlineImageResult.Failed, cache.fetchImageData("https://cdn.example/fail-0.png"))
        assertEquals(InlineImageCache.MAX_NEGATIVE_ENTRIES + 1, fetched.size)

        assertEquals(InlineImageResult.Failed, cache.fetchImageData("https://cdn.example/fail-1.png"))
        assertEquals(InlineImageCache.MAX_NEGATIVE_ENTRIES + 2, fetched.size)
    }

    @Test
    fun performFetchEvictionPrunesStaleDecodedSnapshot() = runTest {
        val cache = InlineImageCache(
            fetchBody = { InlineImageHttpResult.Image(byteArrayOf(1, 2, 3)) },
            scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
        )
        cache.storeDecoded(CachedDecodedImage(gif, isGIF = true), "https://cdn.example/0.gif")
        assertTrue(cache.decoded("https://cdn.example/0.gif")?.isGIF == true)

        repeat(InlineImageCache.MAX_ENTRY_COUNT) { index ->
            assertIs<InlineImageResult.Loaded>(cache.fetchImageData("https://cdn.example/fill-$index.png"))
        }

        assertNull(cache.decoded("https://cdn.example/0.gif"))
    }

    @Test
    fun trimMemoryAndFetchContextClearVolatileBuffersAndOffloadFetches() = runTest {
        val delegate = StandardTestDispatcher(testScheduler)
        var dispatches = 0
        val fetchDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatches += 1
                delegate.dispatch(context, block)
            }
        }
        var fetchCalls = 0
        val cache = InlineImageCache(
            fetchBody = { requestedUrl ->
                fetchCalls += 1
                if (requestedUrl.endsWith(".html")) InlineImageHttpResult.HtmlPage else InlineImageHttpResult.Image(gif)
            },
            scope = CoroutineScope(delegate),
            fetchContext = fetchDispatcher,
        )
        assertIs<InlineImageResult.Loaded>(cache.fetchImageData("https://cdn.example/a.gif"))
        assertEquals(InlineImageResult.NotImage, cache.fetchImageData("https://cdn.example/page.html"))
        cache.storeDecoded(CachedDecodedImage(gif, isGIF = true), "https://cdn.example/a.gif")
        assertTrue(dispatches > 0)

        cache.trimMemory()

        assertNull(cache.decoded("https://cdn.example/a.gif"))
        assertTrue(cache.servesHtmlPage("https://cdn.example/page.html"))
        assertIs<InlineImageResult.Loaded>(cache.fetchImageData("https://cdn.example/a.gif"))
        assertEquals(3, fetchCalls)
    }

    @Test
    fun fetchDoesNotDeadlockWithImmediateDispatcherAndDefaultFetchContext() = runTest {
        val immediateDispatcher = object : CoroutineDispatcher() {
            override fun isDispatchNeeded(context: CoroutineContext): Boolean = false

            override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
        }
        val cache = InlineImageCache(
            fetchBody = { InlineImageHttpResult.Image(gif) },
            scope = CoroutineScope(immediateDispatcher),
        )

        val result = cache.fetchImageData("https://cdn.example/immediate.gif")

        assertIs<InlineImageResult.Loaded>(result)
        assertTrue(result.data.contentEquals(gif))
    }
}

class InlineImageDimensionsStoreTest {
    @Test
    fun saveAndAspectRoundTrip() {
        val store = InlineImageDimensionsStore()
        assertNull(store.aspect("https://ex/a.png"))
        store.save("https://ex/a.png", width = 800, height = 400)
        assertEquals(2.0, store.aspect("https://ex/a.png"))
    }

    @Test
    fun rejectsNonPositiveSizes() {
        val store = InlineImageDimensionsStore()
        store.save("https://ex/bad.png", width = 0, height = 100)
        store.save("https://ex/bad2.png", width = 100, height = -1)
        assertNull(store.aspect("https://ex/bad.png"))
        assertNull(store.aspect("https://ex/bad2.png"))
    }

    @Test
    fun reloadsAspectsFromThePersister() {
        val persister = MemoryPersister(mapOf("https://ex/a.png" to 2.0))
        val store = InlineImageDimensionsStore(persister)
        assertEquals(2.0, store.aspect("https://ex/a.png"))
        store.save("https://ex/b.png", width = 100, height = 400)
        assertEquals(0.25, persister.snapshot["https://ex/b.png"])
        assertEquals(2.0, persister.snapshot["https://ex/a.png"])
    }

    @Test
    fun emptyPersisterStartsEmpty() {
        val store = InlineImageDimensionsStore(MemoryPersister())
        assertNull(store.aspect("https://ex/a.png"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun asyncStoreLoadsBeforeSavingCoalescesWritesAndSkipsDuplicates() = runTest {
        val events = mutableListOf<String>()
        val persister = object : InlineImageDimensionsPersister {
            var saved: Map<String, Double> = emptyMap()
            override fun load(): Map<String, Double> {
                events += "load"
                return mapOf("https://ex/initial.png" to 1.5, "https://ex/override.png" to 1.0)
            }

            override fun save(aspects: Map<String, Double>) {
                events += "save:${aspects.size}"
                saved = aspects
            }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val workerScope = TestScope(dispatcher)
        val store = InlineImageDimensionsStore(persister, workerScope, dispatcher)

        store.save("https://ex/override.png", width = 400, height = 200)
        store.save("https://ex/override.png", width = 400, height = 200)
        store.save("https://ex/extra.png", width = 300, height = 300)
        workerScope.advanceUntilIdle()

        assertEquals("load", events.first())
        assertEquals(listOf("load", "save:3"), events)
        assertEquals(1.5, persister.saved["https://ex/initial.png"])
        assertEquals(2.0, persister.saved["https://ex/override.png"])
        assertEquals(1.0, persister.saved["https://ex/extra.png"])

        store.save("https://ex/extra.png", width = 300, height = 300)
        workerScope.advanceUntilIdle()
        assertEquals(listOf("load", "save:3"), events)
    }

    private class MemoryPersister(initial: Map<String, Double> = emptyMap()) : InlineImageDimensionsPersister {
        var snapshot: Map<String, Double> = initial
        override fun load(): Map<String, Double> = snapshot
        override fun save(aspects: Map<String, Double>) {
            snapshot = aspects
        }
    }
}
