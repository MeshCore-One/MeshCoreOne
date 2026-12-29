package one.meshcore.chat.text

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.testing.testContactDto
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ChatCoordinateDetectorTest {
    @Test fun `a valid decimal pair is detected`() {
        val coord = ChatCoordinateDetector.firstCoordinate("Meet at 37.334900, -122.009020 tonight")
        assertTrue(coord != null)
        assertTrue(abs(coord!!.latitude - 37.3349) < TOLERANCE)
        assertTrue(abs(coord.longitude - -122.00902) < TOLERANCE)
    }

    @Test fun `an integer pair is not detected`() {
        assertNull(ChatCoordinateDetector.firstCoordinate("ratio is 3, 4 today"))
    }

    @Test fun `an out-of-range pair is rejected by the clamp not the regex`() {
        assertNull(ChatCoordinateDetector.firstCoordinate("bad 200.0, 400.0 coord"))
    }

    @Test fun `a three-number decimal list is treated as a list`() {
        assertNull(ChatCoordinateDetector.firstCoordinate("values 1.0, 2.0, 3.0 here"))
    }

    @Test fun `a version-like string is not detected`() {
        assertNull(ChatCoordinateDetector.firstCoordinate("v1.2, 3.4 release"))
    }

    @Test fun `firstCoordinate returns null when there is none`() {
        assertNull(ChatCoordinateDetector.firstCoordinate("no coordinates here"))
    }

    @Test fun `firstCoordinate returns the first of several`() {
        val coord = ChatCoordinateDetector.firstCoordinate("A 10.0, 20.0 and B 30.0, 40.0")
        assertEquals(10.0, coord?.latitude)
        assertEquals(20.0, coord?.longitude)
    }

    @Test fun `matches returns every valid coordinate in document order`() {
        val matches = ChatCoordinateDetector.matches("A 10.0, 20.0 and B 30.0, 40.0")
        assertEquals(2, matches.size)
        assertEquals(10.0, matches.first().coordinate.latitude)
        assertEquals(30.0, matches.last().coordinate.latitude)
    }

    @Test fun `a coordinate ending a sentence is detected with the period excluded`() {
        val coord = ChatCoordinateDetector.firstCoordinate("Meet at 37.7749, -122.4194.")
        assertEquals(37.7749, coord?.latitude)
    }

    @Test fun `cardinal decimal-degree formats are detected with hemisphere sign`() {
        val cases = listOf(
            Triple("49.02530° N, 122.36100° W", 49.02530, -122.36100),
            Triple("33.8688° S, 151.2093° E", -33.8688, 151.2093),
            Triple("49.02530°N, 122.36100°W", 49.02530, -122.36100),
            Triple("49.02530°\u00A0N, 122.36100°\u202FW", 49.02530, -122.36100),
            Triple("49.02530° n, 122.36100° w", 49.02530, -122.36100),
            Triple("49° N, 122° W", 49.0, -122.0),
            Triple("Meet at 49.02530° N, 122.36100° W.", 49.02530, -122.36100),
            Triple("49.02530° N, 122.36100° W, 58m", 49.02530, -122.36100),
        )
        for ((input, expectedLat, expectedLon) in cases) {
            val coord = ChatCoordinateDetector.firstCoordinate(input)
            assertNotNull(coord, input)
            assertTrue(abs(coord.latitude - expectedLat) < TOLERANCE, input)
            assertTrue(abs(coord.longitude - expectedLon) < TOLERANCE, input)
        }
    }

    @Test fun `zero with south or west hemisphere normalizes to positive zero`() {
        val coord = ChatCoordinateDetector.firstCoordinate("0.0° S, 0.0° W")
        assertNotNull(coord)
        assertEquals(0.0, coord.latitude)
        assertEquals(0.0, coord.longitude)
        assertEquals(0.0.toBits(), coord.latitude.toBits())
        assertEquals(0.0.toBits(), coord.longitude.toBits())
    }

    @Test fun `malformed or out-of-range cardinal inputs are rejected`() {
        val inputs = listOf(
            "91.0° N, 122.0° W",
            "49.0° N, 181.0° W",
            "-49.02530° N, 122.36100° W",
            "49.02530° N, -122.36100° W",
            "49.02530, 122.36100° W",
            "49.02530° N, 122.36100",
            "0.5 s, 1.0 W",
            "49.02530° N, 122.36100° West",
        )
        for (input in inputs) {
            assertNull(ChatCoordinateDetector.firstCoordinate(input), input)
        }
    }

    @Test fun `mixed cardinal and signed coordinates preserve document order`() {
        val text = "Apple 49.02530° N, 122.36100° W then signed 10.0, 20.0"
        val matches = ChatCoordinateDetector.matches(text)
        assertEquals(2, matches.size)
        assertTrue(abs(matches.first().coordinate.latitude - 49.02530) < TOLERANCE)
        assertTrue(abs(matches.first().coordinate.longitude - -122.36100) < TOLERANCE)
        assertEquals(10.0, matches.last().coordinate.latitude)
        assertEquals(20.0, matches.last().coordinate.longitude)
    }

    private companion object {
        const val TOLERANCE = 0.000001
    }
}

class ChatLinkTapTest {
    @Test fun `a single contact match navigates directly`() {
        val alice = contact("Alice")
        val result = MentionTapEvaluator.evaluate("alice", listOf(alice, contact("Bob")), connectedDeviceName = null)
        assertEquals(MentionTapResult.NavigateToContact(alice), result)
    }

    @Test fun `an unknown name routes to an empty picker`() {
        val result = MentionTapEvaluator.evaluate("Nobody", listOf(contact("Alice")), connectedDeviceName = null)
        assertEquals(MentionTapResult.Picker(name = "Nobody", matches = emptyList(), isSelfMention = false), result)
    }

    @Test fun `an ambiguous name routes to a picker with the candidates`() {
        val contacts = listOf(contact("Alice"), contact("Alice"))
        val result = MentionTapEvaluator.evaluate("alice", contacts, connectedDeviceName = null)
        val picker = assertIs<MentionTapResult.Picker>(result)
        assertEquals("alice", picker.name)
        assertEquals(2, picker.matches.size)
        assertTrue(!picker.isSelfMention)
    }

    @Test fun `the local node name routes to the self picker`() {
        val result = MentionTapEvaluator.evaluate("MyNode", listOf(contact("Alice")), connectedDeviceName = "mynode")
        assertEquals(MentionTapResult.Picker(name = "MyNode", matches = emptyList(), isSelfMention = true), result)
    }

    @Test fun `the picker title uses the sanitized name`() {
        val result = MentionTapEvaluator.evaluate(
            "\u202Egnitset",
            listOf(contact("Alice")),
            connectedDeviceName = null,
        )
        val picker = assertIs<MentionTapResult.Picker>(result)
        assertEquals("gnitset", picker.name)
    }

    @Test fun `a hashtag with no radio stages the join`() {
        assertEquals(
            HashtagTapResult.StageJoin("#general"),
            HashtagTapResolver.resolve("General", hasRadio = false, existingChannels = emptyList()),
        )
    }

    @Test fun `a hashtag matching an existing channel opens it`() {
        val channelId = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
        val channels = listOf(HashtagChannelRef(id = channelId, name = "#general"))
        assertEquals(
            HashtagTapResult.OpenChannel(channelId),
            HashtagTapResolver.resolve("general", hasRadio = true, existingChannels = channels),
        )
    }

    @Test fun `a hashtag with no matching channel stages the join`() {
        assertEquals(
            HashtagTapResult.StageJoin("#weather"),
            HashtagTapResolver.resolve("weather", hasRadio = true, existingChannels = emptyList()),
        )
    }

    @Test fun `an invalid hashtag name is rejected`() {
        val result = HashtagTapResolver.resolve("bad name", hasRadio = true, existingChannels = emptyList())
        assertEquals(HashtagTapResult.Invalid, result)
    }

    private fun contact(name: String): ContactDto = testContactDto(
        id = Uuid.random(),
        radioID = RADIO_ID,
        publicKey = ByteArray(KEY_BYTES),
        name = name,
        typeRawValue = ContactType.CHAT.raw,
    )

    private companion object {
        const val KEY_BYTES = 32
        val RADIO_ID = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
    }
}

class HashtagTapDispatchTest {
    private val wardrivingChannelId = Uuid.normalized("C0000000-0000-0000-0000-000000000003")

    @Test
    fun aTapOnAChannelAlreadyJoinedOpensIt() = runTest {
        val result = resolveHashtagTap(
            rawName = "wardriving",
            hasRadio = true,
            fetchChannels = { listOf(HashtagChannelRef(id = wardrivingChannelId, name = "#wardriving")) },
        )
        assertEquals(HashtagTapResult.OpenChannel(wardrivingChannelId), result)
    }

    @Test
    fun theLookupIsCaseInsensitiveOnTheNormalizedName() = runTest {
        val result = resolveHashtagTap(
            rawName = "#WarDriving",
            hasRadio = true,
            fetchChannels = { listOf(HashtagChannelRef(id = wardrivingChannelId, name = "#wardriving")) },
        )
        assertEquals(HashtagTapResult.OpenChannel(wardrivingChannelId), result)
    }

    @Test
    fun anUnjoinedNameStagesTheJoinSheet() = runTest {
        val result = resolveHashtagTap(
            rawName = "weather",
            hasRadio = true,
            fetchChannels = { listOf(HashtagChannelRef(id = wardrivingChannelId, name = "#wardriving")) },
        )
        assertEquals(HashtagTapResult.StageJoin("#weather"), result)
    }

    @Test
    fun noRadioStagesTheJoinWithoutFetching() = runTest {
        var fetched = false
        val result = resolveHashtagTap(
            rawName = "weather",
            hasRadio = false,
            fetchChannels = {
                fetched = true
                emptyList()
            },
        )
        assertEquals(HashtagTapResult.StageJoin("#weather"), result)
        assertFalse(fetched, "A tap with no radio must not query the channel store")
    }

    @Test
    fun aFailedChannelFetchFallsBackToTheJoinSheet() = runTest {
        val result = resolveHashtagTap(
            rawName = "weather",
            hasRadio = true,
            fetchChannels = { error("store unavailable") },
        )
        assertEquals(HashtagTapResult.StageJoin("#weather"), result)
    }

    @Test
    fun aCancelledChannelFetchPropagates() = runTest {
        val cancelled = CancellationException("stopped")
        val thrown = assertFailsWith<CancellationException> {
            resolveHashtagTap(
                rawName = "weather",
                hasRadio = true,
                fetchChannels = { throw cancelled },
            )
        }
        assertSame(cancelled, thrown)
    }

    @Test
    fun anInvalidNameIsRejectedBeforeAnyFetch() = runTest {
        var fetched = false
        val result = resolveHashtagTap(
            rawName = "bad name",
            hasRadio = true,
            fetchChannels = {
                fetched = true
                emptyList()
            },
        )
        assertEquals(HashtagTapResult.Invalid, result)
        assertFalse(fetched, "An unusable hashtag name must not query the channel store")
        assertTrue(HashtagDeeplink.fullChannelName("bad name") == null)
    }
}

class MentionDeeplinkTest {
    @Test fun `a plain name round-trips`() {
        val url = MentionDeeplink.url("Alice Smith")
        assertNotNull(url)
        val parts = parseMeshLink(url)
        assertEquals(MentionDeeplink.SCHEME, parts?.scheme)
        assertEquals(MentionDeeplink.HOST, parts?.host)
        assertEquals("Alice Smith", MentionDeeplink.name(url))
    }

    @Test fun `a name with a slash round-trips without losing the prefix`() {
        val original = "Node 1/2 Repeater"
        assertEquals(original, MentionDeeplink.name(MentionDeeplink.url(original)!!))
    }

    @Test fun `a name with a percent sign round-trips`() {
        val original = "100% Coverage"
        assertEquals(original, MentionDeeplink.name(MentionDeeplink.url(original)!!))
    }

    @Test fun `a literal percent-escape is not double-decoded`() {
        val original = "a%2Fb"
        assertEquals(original, MentionDeeplink.name(MentionDeeplink.url(original)!!))
    }

    @Test fun `a unicode name round-trips`() {
        val original = "Café 北京"
        assertEquals(original, MentionDeeplink.name(MentionDeeplink.url(original)!!))
    }

    @Test fun `name returns null for non-mention urls`() {
        assertNull(MentionDeeplink.name("https://apple.com"))
        assertNull(MentionDeeplink.name("meshcore://map?lat=1&lon=2"))
        assertNull(MentionDeeplink.name("meshcoreone://hashtag/general"))
    }
}

class MessageTextLinkifierTest {
    @Test fun `plain text yields no spans and no coordinate`() {
        val result = MessageTextLinkifier.linkify("hello world", currentUserName = null)
        assertEquals("hello world", result.formatted.displayString)
        assertTrue(result.formatted.spans.isEmpty())
        assertNull(result.firstCoordinate)
    }

    @Test fun `a mention rewrites to a visible name with a mention span`() {
        val result = MessageTextLinkifier.linkify("hi @[Bob]!", currentUserName = null)
        assertEquals("hi @Bob!", result.formatted.displayString)
        val span = result.formatted.spans.single()
        assertEquals(LinkKind.MENTION, span.kind)
        assertEquals("@Bob", span.text(result))
        assertEquals("Bob", span.mentionName)
        assertEquals("meshcoreone://mention/Bob", span.url)
        assertTrue(!span.isSelfMention)
    }

    @Test fun `a mention of the local user is flagged self`() {
        val span = MessageTextLinkifier.linkify("@[me]", currentUserName = "ME").formatted.spans.single()
        assertTrue(span.isSelfMention)
    }

    @Test fun `a hashtag is styled and linked to the join deep link`() {
        val result = MessageTextLinkifier.linkify("join #weather now", currentUserName = null)
        val span = result.formatted.spans.single()
        assertEquals(LinkKind.HASHTAG, span.kind)
        assertEquals("#weather", span.text(result))
        assertEquals("meshcoreone://hashtag/weather", span.url)
    }

    @Test fun `a url shadows a hashtag fragment inside it`() {
        val result = MessageTextLinkifier.linkify("see http://x.com#frag", currentUserName = null)
        val span = result.formatted.spans.single()
        assertEquals(LinkKind.URL, span.kind)
        assertEquals("http://x.com#frag", span.text(result))
    }

    @Test fun `a hashtag inside a meshcore link wins over the link`() {
        val result = MessageTextLinkifier.linkify("meshcore://contact/add?name=Bob#team", currentUserName = null)
        assertTrue(result.formatted.spans.none { it.kind == LinkKind.MESHCORE_LINK })
        val hashtag = result.formatted.spans.single { it.kind == LinkKind.HASHTAG }
        assertEquals("#team", hashtag.text(result))
    }

    @Test fun `a mention shadows a url inside its name`() {
        val result = MessageTextLinkifier.linkify("@[http://x.com]", currentUserName = null)
        assertEquals("@http://x.com", result.formatted.displayString)
        val span = result.formatted.spans.single()
        assertEquals(LinkKind.MENTION, span.kind)
    }

    @Test fun `a contact-share token rewrites to a sanitized chip with an add-contact link`() {
        val hex = "AB".repeat(KEY_HEX_BYTES)
        val result = MessageTextLinkifier.linkify("card <$hex:1:Bob> here", currentUserName = null)
        assertEquals("card Bob here", result.formatted.displayString)
        val span = result.formatted.spans.single()
        assertEquals(LinkKind.CONTACT_SHARE, span.kind)
        assertEquals("Bob", span.text(result))
        assertTrue(span.url!!.startsWith("meshcore://contact/add"))
    }

    @Test fun `a contact-share token shadows a mention inside its name`() {
        val hex = "AB".repeat(KEY_HEX_BYTES)
        val result = MessageTextLinkifier.linkify("hi <$hex:1:@[Bob]>", currentUserName = null)
        assertTrue(result.formatted.spans.none { it.kind == LinkKind.MENTION })
        assertEquals(LinkKind.CONTACT_SHARE, result.formatted.spans.single().kind)
    }

    @Test fun `a coordinate is a span and drives the first coordinate`() {
        val result = MessageTextLinkifier.linkify("at 37.7749, -122.4194 now", currentUserName = null)
        val span = result.formatted.spans.single()
        assertEquals(LinkKind.COORDINATE, span.kind)
        assertEquals("37.7749, -122.4194", span.text(result))
        assertEquals("meshcore://map?lat=37.774900&lon=-122.419400", span.url)
        assertEquals(37.7749, result.firstCoordinate?.latitude)
    }

    @Test fun `cardinal coordinate linkifies and drives the first coordinate`() {
        val text = "49.02530° N, 122.36100° W"
        val result = MessageTextLinkifier.linkify(text, currentUserName = null)
        val span = result.formatted.spans.single()
        assertEquals(LinkKind.COORDINATE, span.kind)
        assertEquals(text, span.text(result))
        assertEquals("meshcore://map?lat=49.025300&lon=-122.361000", span.url)
        val firstCoordinate = assertNotNull(result.firstCoordinate)
        assertTrue(abs(firstCoordinate.latitude - 49.02530) < 0.000001)
        assertTrue(abs(firstCoordinate.longitude - -122.36100) < 0.000001)
    }

    private fun TextSpan.text(result: LinkifyResult): String =
        result.formatted.displayString.substring(start, endExclusive)

    private companion object {
        const val KEY_HEX_BYTES = 32
    }
}
