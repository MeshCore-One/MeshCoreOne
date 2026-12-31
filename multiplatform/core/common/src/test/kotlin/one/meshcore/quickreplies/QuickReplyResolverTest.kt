package one.meshcore.quickreplies

import one.meshcore.model.Uuid
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuickReplyResolverTest {
    @Test
    fun ackWithMultiBytePathHashesResolvesAcrossPathFormats() {
        val ackTemplate = QuickRepliesPreferences.DEFAULT_TEMPLATES[0]
        val oneByte = QuickReplyContext.fromRouting(
            QuickReplyRouting(
                senderName = "Alex",
                isFloodRouted = true,
                pathHops = listOf("2A", "BB", "EE", "CC"),
                isZeroHop = false,
                isPathUnavailable = false,
                snr = 8.5,
            ),
        )
        assertEquals("ack, 2A,BB,EE,CC", QuickReplyResolver.resolve(ackTemplate, oneByte, QuickReplyPathFormat.DEFAULT))
        assertEquals(
            "ack, 2a,bb,ee,cc",
            QuickReplyResolver.resolve(
                ackTemplate,
                oneByte,
                QuickReplyPathFormat(QuickReplyPathSeparator.COMMA, uppercaseHex = false),
            ),
        )
        assertEquals(
            "ack, 2A → BB → EE → CC",
            QuickReplyResolver.resolve(
                ackTemplate,
                oneByte,
                QuickReplyPathFormat(QuickReplyPathSeparator.ARROW, uppercaseHex = true),
            ),
        )
        assertEquals(
            "ack, 2a bb ee cc",
            QuickReplyResolver.resolve(
                ackTemplate,
                oneByte,
                QuickReplyPathFormat(QuickReplyPathSeparator.SPACE, uppercaseHex = false),
            ),
        )

        val twoByte = QuickReplyContext.fromRouting(
            QuickReplyRouting(
                senderName = "W7MCR",
                isFloodRouted = true,
                pathHops = listOf("2A4F", "BB12", "EE09"),
                isZeroHop = false,
                isPathUnavailable = false,
                snr = 3.2,
            ),
        )
        assertEquals(
            "ack, 2A4F,BB12,EE09",
            QuickReplyResolver.resolve(ackTemplate, twoByte, QuickReplyPathFormat.DEFAULT),
        )

        val threeByte = QuickReplyContext.fromRouting(
            QuickReplyRouting(
                senderName = "N7OPS",
                isFloodRouted = true,
                pathHops = listOf("2A4F01", "BB1202"),
                isZeroHop = false,
                isPathUnavailable = false,
                snr = 1.0,
            ),
        )
        assertEquals(
            "ack, 2A4F01,BB1202",
            QuickReplyResolver.resolve(ackTemplate, threeByte, QuickReplyPathFormat.DEFAULT),
        )
    }

    @Test
    fun zeroHopFloodResolvesPathAndHopsAndOmitsSingleHops() {
        val context = QuickReplyContext.fromRouting(
            QuickReplyRouting(
                senderName = "N7OPS",
                isFloodRouted = true,
                pathHops = emptyList(),
                isZeroHop = true,
                isPathUnavailable = false,
                snr = 11.4,
            ),
        )
        val ackPath = QuickRepliesPreferences.DEFAULT_TEMPLATES[0]
        val ackSignal = QuickRepliesPreferences.DEFAULT_TEMPLATES[1]
        val heardVia = QuickRepliesPreferences.DEFAULT_TEMPLATES[2]

        assertEquals("ack, direct", QuickReplyResolver.resolve(ackPath, context, QuickReplyPathFormat.DEFAULT))
        assertEquals(
            "ack, 0-hop",
            QuickReplyResolver.resolve(
                ackPath,
                context,
                QuickReplyPathFormat(
                    QuickReplyPathSeparator.COMMA,
                    uppercaseHex = false,
                    QuickReplyZeroHopStyle.ZERO_HOP,
                ),
            ),
        )
        assertEquals(
            "ack. 0 hops, +11.4 dB",
            QuickReplyResolver.resolve(ackSignal, context, QuickReplyPathFormat.DEFAULT),
        )
        assertNull(QuickReplyResolver.resolve(heardVia, context, QuickReplyPathFormat.DEFAULT))
    }

    @Test
    fun directRoutedDmNeverResolvesPathTemplates() {
        val zeroLen = QuickReplyContext.fromRouting(
            QuickReplyRouting(
                senderName = "Alice",
                isFloodRouted = false,
                pathHops = emptyList(),
                isZeroHop = true,
                isPathUnavailable = false,
                snr = 6.0,
            ),
        )
        val unconsumed = QuickReplyContext.fromRouting(
            QuickReplyRouting(
                senderName = "Alice",
                isFloodRouted = false,
                pathHops = listOf("AA", "BB"),
                isZeroHop = false,
                isPathUnavailable = false,
                snr = 6.0,
            ),
        )

        for (context in listOf(zeroLen, unconsumed)) {
            assertTrue(context.isPathUnavailable)
            assertFalse(context.isZeroHop)
            assertTrue(context.pathHops.isEmpty())
            for (template in QuickRepliesPreferences.DEFAULT_TEMPLATES.filter { it.requiresPath }) {
                assertNull(QuickReplyResolver.resolve(template, context, QuickReplyPathFormat.DEFAULT))
            }
        }

        val snrOnly = QuickReplyTemplate(
            segments = listOf(QuickReplySegment.Text("copy "), QuickReplySegment.Token(QuickReplyToken.SNR)),
        )
        assertEquals("copy +6.0 dB", QuickReplyResolver.resolve(snrOnly, zeroLen, QuickReplyPathFormat.DEFAULT))
    }

    @Test
    fun senderHopsAndSnrResolveUniformlyAndReturnNullWhenMissing() {
        val senderTemplate = QuickReplyTemplate(
            segments = listOf(QuickReplySegment.Token(QuickReplyToken.SENDER), QuickReplySegment.Text(" copy")),
        )
        val valid = QuickReplyContext.fromRouting(
            QuickReplyRouting(
                senderName = "Alex",
                isFloodRouted = true,
                pathHops = listOf("2A"),
                isZeroHop = false,
                isPathUnavailable = false,
                snr = -4.0,
            ),
        )
        val missing = QuickReplyContext.fromRouting(
            QuickReplyRouting(
                senderName = "   ",
                isFloodRouted = true,
                pathHops = listOf("2A"),
                isZeroHop = false,
                isPathUnavailable = false,
                snr = null,
            ),
        )

        assertEquals("@[Alex] copy", QuickReplyResolver.resolve(senderTemplate, valid, QuickReplyPathFormat.DEFAULT))
        assertNull(QuickReplyResolver.resolve(senderTemplate, missing, QuickReplyPathFormat.DEFAULT))

        val ackSignal = QuickRepliesPreferences.DEFAULT_TEMPLATES[1]
        assertEquals("ack. 1 hop, -4.0 dB", QuickReplyResolver.resolve(ackSignal, valid, QuickReplyPathFormat.DEFAULT))
        val twoHops = QuickReplyContext.fromRouting(
            QuickReplyRouting(
                senderName = "Alex",
                isFloodRouted = true,
                pathHops = listOf("2A", "BB"),
                isZeroHop = false,
                isPathUnavailable = false,
                snr = -4.0,
            ),
        )
        assertEquals(
            "ack. 2 hops, -4.0 dB",
            QuickReplyResolver.resolve(ackSignal, twoHops, QuickReplyPathFormat.DEFAULT),
        )
        assertNull(QuickReplyResolver.resolve(ackSignal, missing, QuickReplyPathFormat.DEFAULT))
    }

    @Test
    fun textCodecRoundTripsCaseInsensitivelyAndPreservesLiteralBraces() {
        val original = QuickRepliesPreferences.DEFAULT_TEMPLATES[1]
        val formatted = QuickReplyTextCodec.formatForEditor(original.segments)
        assertEquals("ack. {hops}, {snr}", formatted)
        assertEquals(original.segments, QuickReplyTextCodec.parse(formatted))

        val mixed = QuickReplyTextCodec.parse("hi {PATH} {unknown} {Sender")
        assertEquals(
            listOf(
                QuickReplySegment.Text("hi "),
                QuickReplySegment.Token(QuickReplyToken.PATH),
                QuickReplySegment.Text(" {unknown} {Sender"),
            ),
            mixed,
        )
    }

    @Test
    fun jsonDecodingKeepsLegacyAckSignalTemplateUntilMigrated() {
        val legacyJson = """
            {
              "templates": [
                {
                  "id": "A1E0B4C2-1002-4D8E-9A11-000000000002",
                  "kind": "messageReply",
                  "segments": [
                    {"type": "text", "value": "ack "},
                    {"type": "token", "value": "path"},
                    {"type": "text", "value": " ("},
                    {"type": "token", "value": "hops"},
                    {"type": "text", "value": ", "},
                    {"type": "token", "value": "snr"},
                    {"type": "text", "value": ")"}
                  ]
                }
              ]
            }
        """.trimIndent()

        val decoded = QuickRepliesPreferences.decodeJson(legacyJson)
        val template = decoded.templates.single()
        assertEquals(QuickRepliesPreferences.ACK_SIGNAL_TEMPLATE_ID, template.id)
        assertEquals(QuickRepliesPreferences.LEGACY_ACK_SIGNAL_SEGMENTS, template.segments)

        val roundTripped = QuickRepliesPreferences.decodeJson(decoded.encodeJson())
        assertEquals(decoded, roundTripped)

        val migrated = decoded.replacingUnmodifiedAckSignalTemplate()
        assertEquals(QuickRepliesPreferences.DEFAULT_TEMPLATES[1], migrated.templates.single())
    }

    @Test
    fun forwardCompatibleJsonSkipsUnknownTokensKindsAndPreservesEmptyList() {
        val json = """
            {
              "templates": [
                {
                  "id": "11111111-1111-1111-1111-111111111111",
                  "segments": [
                    {"type": "text", "value": "ack, "},
                    {"type": "token", "value": "path"}
                  ]
                },
                {
                  "id": "22222222-2222-2222-2222-222222222222",
                  "segments": [
                    {"type": "text", "value": "future "},
                    {"type": "token", "value": "futureToken"}
                  ]
                },
                {
                  "id": "33333333-3333-3333-3333-333333333333",
                  "segments": [
                    {"type": "futureSegment", "value": "x"}
                  ]
                },
                {
                  "id": "44444444-4444-4444-4444-444444444444",
                  "kind": "futureKind",
                  "segments": [
                    {"type": "text", "value": "ignored"}
                  ]
                },
                {
                  "id": "55555555-5555-5555-5555-555555555555",
                  "segments": [
                    {"type": "text", "value": "ping"}
                  ]
                }
              ],
              "pathFormat": {
                "separator": "slash",
                "uppercaseHex": false,
                "zeroHopStyle": "futureZero"
              }
            }
        """.trimIndent()

        val decoded = QuickRepliesPreferences.decodeJson(json)
        assertEquals(2, decoded.templates.size)
        assertEquals(Uuid.normalized("11111111-1111-1111-1111-111111111111"), decoded.templates[0].id)
        assertEquals(QuickReplyTemplateKind.MESSAGE_REPLY, decoded.templates[0].kind)
        assertEquals(Uuid.normalized("55555555-5555-5555-5555-555555555555"), decoded.templates[1].id)
        assertEquals(QuickReplyTemplateKind.QUICK_MESSAGE, decoded.templates[1].kind)
        assertEquals(QuickReplyPathSeparator.COMMA, decoded.pathFormat.separator)
        assertFalse(decoded.pathFormat.uppercaseHex)
        assertEquals(QuickReplyZeroHopStyle.DIRECT, decoded.pathFormat.zeroHopStyle)

        val emptyDecoded = QuickRepliesPreferences.decodeJson("""{ "templates": [] }""")
        assertTrue(emptyDecoded.templates.isEmpty())
        assertEquals(QuickReplyPathFormat.DEFAULT, emptyDecoded.pathFormat)

        val missingDecoded = QuickRepliesPreferences.decodeJson("{}")
        assertEquals(QuickRepliesPreferences.DEFAULT_TEMPLATES, missingDecoded.templates)
    }

    @Test
    fun sharedTimeRadioAndLocationTokensResolveAcrossLocales() {
        val zone = ZoneId.of("America/Los_Angeles")
        val fixedNow = ZonedDateTime.of(2026, 12, 6, 17, 10, 0, 0, zone).toInstant()
        val template = QuickReplyTemplate(
            kind = QuickReplyTemplateKind.QUICK_MESSAGE,
            segments = QuickReplyTextCodec.parse(
                "{time} {utc} {date} {battery} {voltage} {region} {grid} {coords} {altitude}",
                allowedTokens = QuickReplyToken.availableTokens(QuickReplyTemplateKind.QUICK_MESSAGE),
            ),
        )

        val metricContext = QuickReplyContext.standalone(
            QuickReplyEnvironment(
                hasConnectedRadio = true,
                batteryPercent = 84,
                batteryVoltage = 4.05,
                region = " #us-west ",
                latitude = 37.7749,
                longitude = -122.4194,
                altitudeMeters = 1609.0,
                now = fixedNow,
                zoneId = zone,
                locale = Locale.GERMANY,
            ),
        )
        assertEquals(
            "17:10 01:10Z 2026-12-06 84% 4.05V #us-west CM87ss 37.774900, -122.419400 1609 m",
            QuickReplyResolver.resolve(template, metricContext, QuickReplyPathFormat.DEFAULT),
        )

        val imperialTemplate = QuickReplyTemplate(
            kind = QuickReplyTemplateKind.QUICK_MESSAGE,
            segments = listOf(QuickReplySegment.Token(QuickReplyToken.ALTITUDE)),
        )
        val imperialHigh = QuickReplyContext.standalone(
            QuickReplyEnvironment(
                altitudeMeters = 1609.0,
                now = fixedNow,
                zoneId = zone,
                locale = Locale.US,
            ),
        )
        assertEquals(
            "5279 ft",
            QuickReplyResolver.resolve(imperialTemplate, imperialHigh, QuickReplyPathFormat.DEFAULT),
        )
    }

    @Test
    fun replyOnlyTokensResolveAndResolveDetailedReportsMissingToken() {
        val zone = ZoneId.of("America/Los_Angeles")
        val receivedAt = ZonedDateTime.of(2026, 12, 6, 9, 5, 0, 0, zone).toInstant()
        val template = QuickReplyTemplate(
            kind = QuickReplyTemplateKind.MESSAGE_REPLY,
            segments = QuickReplyTextCodec.parse("ack {msgTime} {rssi} x{arrivals} {firstHopName}->{lastHopName}"),
        )
        val resolvedContext = QuickReplyContext.fromRouting(
            QuickReplyRouting(
                senderName = "Alex",
                isFloodRouted = true,
                pathHops = listOf("2a", "bb"),
                isZeroHop = false,
                isPathUnavailable = false,
                snr = 7.0,
                rssi = -94,
                messageReceivedAt = receivedAt,
                arrivalCount = 3,
                firstHopName = "Ridge",
                lastHopName = null,
            ),
            QuickReplyEnvironment(zoneId = zone),
        )
        assertEquals(
            "ack 09:05 -94 dBm x3 Ridge->BB",
            QuickReplyResolver.resolve(template, resolvedContext, QuickReplyPathFormat.DEFAULT),
        )
        assertEquals(
            "ack 09:05 -94 dBm x3 Ridge->bb",
            QuickReplyResolver.resolve(
                template,
                resolvedContext,
                QuickReplyPathFormat(QuickReplyPathSeparator.COMMA, uppercaseHex = false),
            ),
        )

        val disconnected = QuickReplyContext.standalone(
            QuickReplyEnvironment(hasConnectedRadio = false, batteryPercent = null),
        )
        val batteryTemplate = QuickReplyTemplate(
            kind = QuickReplyTemplateKind.QUICK_MESSAGE,
            segments = listOf(QuickReplySegment.Token(QuickReplyToken.BATTERY)),
        )
        assertEquals(
            QuickReplyResolver.Resolution.Unavailable(QuickReplyToken.BATTERY),
            QuickReplyResolver.resolveDetailed(batteryTemplate, disconnected, QuickReplyPathFormat.DEFAULT),
        )

        val emptyTemplate = QuickReplyTemplate(
            kind = QuickReplyTemplateKind.QUICK_MESSAGE,
            segments = listOf(QuickReplySegment.Text("   ")),
        )
        assertEquals(
            QuickReplyResolver.Resolution.Unavailable(null),
            QuickReplyResolver.resolveDetailed(emptyTemplate, disconnected, QuickReplyPathFormat.DEFAULT),
        )

        val restricted = QuickReplyTextCodec.parse(
            "{TIME} {batt} {path} {battery}",
            allowedTokens = QuickReplyToken.availableTokens(QuickReplyTemplateKind.QUICK_MESSAGE),
        )
        assertEquals(
            listOf(
                QuickReplySegment.Token(QuickReplyToken.TIME),
                QuickReplySegment.Text(" {batt} {path} "),
                QuickReplySegment.Token(QuickReplyToken.BATTERY),
            ),
            restricted,
        )
    }
}
