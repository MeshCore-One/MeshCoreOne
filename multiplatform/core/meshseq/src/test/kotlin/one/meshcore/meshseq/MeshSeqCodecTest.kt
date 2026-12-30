package one.meshcore.meshseq

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import one.meshcore.backup.MessageContent
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessagePayloadKind
import one.meshcore.chat.ChatConstants
import one.meshcore.chat.DeduplicationKey
import one.meshcore.chat.isDatagramMeshSeq
import one.meshcore.chat.meshSeq
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.TextType
import one.meshcore.model.Uuid
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeshSeqCodecTest {
    @Test
    fun `cleanText normalizes curly quotes ellipsis and strips invisible whitespace`() {
        val input = " \u201Csq1:\u2026#fKA\u00A0\u200B\n\uFEFFyc\u02BA\u201D "
        assertEquals("\"sq1:...#fKAyc\"\"", MeshSeqCodec.cleanText(input))
    }

    @Test
    fun `standalone token keeps canonical songs and leaves other text alone`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        assertFalse(MeshSeqCodec.isMeshSeqText("sq1: check this out!"))
        assertNull(MeshSeqCodec.content("sq1: check this out!"))
        assertFalse(MeshSeqCodec.isMeshSeqText("sq1: @[Alice] listen"))
        assertFalse(MeshSeqCodec.isMeshSeqText("sq1: #fKAyc7W0pXd1Em&+\"uJPY\""))
        assertTrue(MeshSeqCodec.isMeshSeqText(ringtone))
        assertEquals(ringtone, MeshSeqCodec.canonicalPastedText(ringtone))
        val valid = assertIs<MeshSeqCodec.PastedInspection.Valid>(MeshSeqCodec.inspectPasted(ringtone))
        assertEquals(ringtone, valid.canonicalText)
        assertEquals(ringtone, MeshSeqCodec.encode(valid.rawPayload))
        assertFalse(MeshSeqCodec.isMeshSeqText("sq1:invalid\\"))
        assertNull(MeshSeqCodec.content("sq1:invalid\\"))
        assertFalse(MeshSeqCodec.isMeshSeqText("sq1:invalid!"))
        assertNull(MeshSeqCodec.content("sq1:invalid!"))
        assertFalse(MeshSeqCodec.isMeshSeqText("sq1:hello"))
        assertNull(MeshSeqCodec.content("sq1:hello"))
        assertTrue(MeshSeqCodec.findSequences("sq1:hello").isEmpty())
        assertFalse(MeshSeqCodec.isMeshSeqText("sq1:check"))
        assertNull(MeshSeqCodec.content("sq1:check"))

        val punctuated = "$ringtone."
        assertFalse(MeshSeqCodec.isMeshSeqText(punctuated))
        assertNull(MeshSeqCodec.canonicalPastedText(punctuated))
        val parsedPunctuated = assertNotNull(MeshSeqCodec.parseChatMessage(punctuated))
        assertTrue(parsedPunctuated.isPureSequenceMessage)
        assertEquals(1, parsedPunctuated.matches.size)
        assertEquals(ringtone, parsedPunctuated.matches[0].canonicalText)
        assertNotNull(MeshSeqCodec.content(punctuated))

        val unsupported = MeshSeqCodec.encode(byteArrayOf(0x54, 0x50, 0x01, 60, 4, 1, 0x08))
        assertFalse(MeshSeqCodec.isMeshSeqText(unsupported))
        assertNull(MeshSeqCodec.inspectPasted(unsupported))
        assertNull(MeshSeqCodec.content(unsupported))
        assertTrue(MeshSeqCodec.findSequences(unsupported).isEmpty())

        val empty = MeshSeqCodec.encode(byteArrayOf(0x44, 0x50, 0x80.toByte()))
        assertFalse(MeshSeqCodec.isMeshSeqText(empty))
        assertNull(MeshSeqCodec.inspectPasted(empty))
        assertNull(MeshSeqCodec.content(empty))
        assertTrue(MeshSeqCodec.findSequences(empty).isEmpty())
    }

    @Test
    fun `empty sequences are damaged and empty groups stay finite on a playable song`() {
        val emptyText = MeshSeqCodec.encode(byteArrayOf(0x44, 0x50, 0x80.toByte()))
        assertFalse(MeshSeqCodec.isMeshSeqText(emptyText))
        assertNull(MeshSeqCodec.inspectPasted(emptyText))

        val emptyGroupPayload = byteArrayOf(0x44, 0x50, 0x11, 60, 0x00, 0x02, 0x07, 0x07, 0x06, 0x04, 0, 0, 1, 0)
        val emptyGroupText = MeshSeqCodec.encode(emptyGroupPayload)
        val summary = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(emptyGroupText)).summary
        assertTrue(summary.isPlayable)
        assertTrue(summary.durationSeconds > 0.0 && summary.durationSeconds.isFinite())
        assertTrue(summary.waveformBars.all { it.isFinite() })
    }

    @Test
    fun `sub-second loop bit stays off until the listener turns it on`() {
        val payload = byteArrayOf(0x44, 0x50, 0x81.toByte(), 60, 81, 1, 0x08)
        val text = MeshSeqCodec.encode(payload)
        val summary = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(text)).summary
        assertTrue(summary.durationSeconds < MIN_LOOP_SECONDS)
        assertFalse(summary.loopByDefault)
        assertTrue(summary.isPlayable)

        val oneSecondPayload = byteArrayOf(0x44, 20, 0x81.toByte(), 60, 81, 1, 0x0B)
        val oneSecondText = MeshSeqCodec.encode(oneSecondPayload)
        val oneSecondSummary = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(oneSecondText)).summary
        assertTrue(abs(oneSecondSummary.durationSeconds - MIN_LOOP_SECONDS) < 0.000_001)
        assertTrue(oneSecondSummary.loopByDefault)
    }

    @Test
    fun `drums-only and rest-only sequences summarize without pitch-span overflow`() {
        val drumsOnly = "sq1:*t,B\$A.F{W\$AB8UqEA;vIA|L\$A"
        val drumsContent = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(drumsOnly))
        assertTrue(drumsContent.summary.isPlayable)
        assertEquals(MeshSeqSummary.WAVEFORM_BAR_COUNT, drumsContent.summary.waveformBars.size)
        assertTrue(drumsContent.summary.waveformBars.any { it > 0f })

        val restOnlyPayload = byteArrayOf(0x44, 0x50, 0x01, 60, 0x00, 0x02, 0x07, 0x07)
        val restOnly = MeshSeqCodec.encode(restOnlyPayload)
        val restContent = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(restOnly))
        assertTrue(restContent.summary.isPlayable)
        assertEquals(MeshSeqSummary.WAVEFORM_BAR_COUNT, restContent.summary.waveformBars.size)
        assertTrue(restContent.summary.waveformBars.all { it == 0f })
    }

    @Test
    fun `waveform bars reflect active note and drum energy and zero out rests`() {
        val vectorOne = "sq1:*t8\"zcpZQh1X81[S.J_o,xURd)c@c#YqemzKyC;ClB;7?B"
        val summary = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(vectorOne)).summary
        assertEquals(MeshSeqSummary.WAVEFORM_BAR_COUNT, summary.waveformBars.size)
        assertTrue(summary.waveformBars.all { it in 0f..1f })
        assertEquals(1f, summary.waveformBars.maxOrNull())
        assertTrue((summary.waveformBars.minOrNull() ?: 1f) < 0.4f)

        val noteThenRestPayload = byteArrayOf(0x44, 0x50, 0x01, 60, 81, 2, 0x08, 0x07)
        val tailRestText = MeshSeqCodec.encode(noteThenRestPayload)
        val tailRest = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(tailRestText)).summary
        assertEquals(MeshSeqSummary.WAVEFORM_BAR_COUNT, tailRest.waveformBars.size)
        assertEquals(1f, tailRest.waveformBars.first())
        assertEquals(0f, tailRest.waveformBars.last())
    }

    @Test
    fun `waveform bars rank a low sine under a harmonic bass and a higher sine`() {
        val payload = byteArrayOf(
            0x44,
            0x50,
            0x03,
            36,
            8,
            3,
            0x0F,
            0x07,
            0xEF.toByte(),
            36,
            0,
            3,
            0x07,
            0x0F,
            0x07,
        )
        val text = MeshSeqCodec.encode(payload)
        val summary = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(text)).summary
        val bars = summary.waveformBars
        assertEquals(MeshSeqSummary.WAVEFORM_BAR_COUNT, bars.size)
        val lowSine = bars[0]
        val harmonicBass = bars[16]
        val highSine = bars[32]
        assertTrue(highSine > harmonicBass)
        assertTrue(harmonicBass > lowSine)
        assertTrue(lowSine < highSine * 0.35f)
    }

    @Test
    fun `waveform bars draw a kick shorter than a snare`() {
        val payload = byteArrayOf(0x44, 0x50, 0x04, 0x03, 0x01, 0x00, 0x00, 0x01)
        val text = MeshSeqCodec.encode(payload)
        val summary = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(text)).summary
        val bars = summary.waveformBars
        assertEquals(MeshSeqSummary.WAVEFORM_BAR_COUNT, bars.size)
        assertTrue(bars[24] > bars[0])
    }

    @Test
    fun `extension 10 summarizes valid blocks and rejects duplicate or invalid patterns`() {
        val payload = byteArrayOf(
            0x44, 0x50, 0x13,
            60, 80, 2, 0x05, 0x0D,
            64, 80, 2, 0x0D, 0x0D,
            10, 5, 1, 35, 0, 50, 0x99.toByte(),
            6, 2, 0x03, 0x00,
        )
        val text = MeshSeqCodec.encode(payload)
        val summary = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(text)).summary
        assertEquals(MeshSeqSummary.WAVEFORM_BAR_COUNT, summary.waveformBars.size)
        assertTrue((summary.waveformBars.firstOrNull() ?: 0f) > 0f)

        val repeated = byteArrayOf(0x44, 0x50, 0x11, 60, 81, 1, 0x08, 10, 0, 10, 2, 0, 35)
        val repeatedText = MeshSeqCodec.encode(repeated)
        assertFalse(MeshSeqCodec.isMeshSeqText(repeatedText))
        assertNull(MeshSeqCodec.inspectPasted(repeatedText))

        val tooManyPatterns = hexToBytes("446e1d0e3c51062b43542b436407010110045515010108")
        val tooManyText = MeshSeqCodec.encode(tooManyPatterns)
        assertFalse(MeshSeqCodec.isMeshSeqText(tooManyText))
        assertNull(MeshSeqCodec.inspectPasted(tooManyText))
    }

    @Test
    fun `chat scanner handles emoji UTF-16 spans ZWNJ ZWJ and prose stripping`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""

        val emojiPrefixed = "\uD83C\uDFB5 $ringtone"
        val parsedEmoji = assertNotNull(MeshSeqCodec.parseChatMessage(emojiPrefixed))
        assertEquals(1, parsedEmoji.matches.size)
        assertEquals(3 until (3 + ringtone.length), parsedEmoji.matches[0].range)
        assertEquals(ringtone, emojiPrefixed.substring(parsedEmoji.matches[0].range))
        assertEquals("\uD83C\uDFB5", parsedEmoji.proseText)
        assertEquals("\uD83C\uDFB5", MeshSeqCodec.proseExcludingSequences(emojiPrefixed))

        val emojiWrapped = "\uD83C\uDFB6\uD83C\uDFB5 $ringtone! \uD83C\uDFA7 $ringtone"
        val parsedWrapped = assertNotNull(MeshSeqCodec.parseChatMessage(emojiWrapped))
        assertEquals(2, parsedWrapped.matches.size)
        for (match in parsedWrapped.matches) {
            assertEquals(ringtone, emojiWrapped.substring(match.range))
        }
        assertEquals(parsedWrapped.proseText, MeshSeqCodec.proseExcludingSequences(emojiWrapped))

        for (invisible in listOf("\u200C", "\u200D")) {
            val injected = "${MeshSeqCodec.TEXT_PREFIX}$invisible${ringtone.removePrefix(MeshSeqCodec.TEXT_PREFIX)}"
            assertTrue(MeshSeqCodec.isMeshSeqText(injected))
            assertEquals(ringtone, MeshSeqCodec.canonicalPastedText(injected))
            val inspected = assertIs<MeshSeqCodec.PastedInspection.Valid>(MeshSeqCodec.inspectPasted(injected))
            assertEquals(ringtone, inspected.canonicalText)
            val content = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(injected))
            assertEquals(ringtone, content.summary.canonicalText)

            val mixed = "check $injected"
            val parsedMixed = assertNotNull(MeshSeqCodec.parseChatMessage(mixed))
            assertEquals(1, parsedMixed.matches.size)
            assertEquals(ringtone, parsedMixed.matches[0].canonicalText)
            assertEquals(injected, mixed.substring(parsedMixed.matches[0].range))
            assertEquals("check", parsedMixed.proseText)
            assertEquals("check", MeshSeqCodec.proseExcludingSequences(mixed))
            assertEquals(
                "check \u266A Music sequence",
                MeshSeqCodec.fastDisplaySummaryText(mixed, fallbackTitle = "Music sequence"),
            )
            assertIs<MeshSeqChannelDraft.Datagram>(
                MeshSeqChannelDraft.evaluate(text = injected, senderNameByteCount = 5, supportsChannelData = true),
            )
        }

        val familyMessage = "👨‍👩‍👧‍👦 check $ringtone"
        val parsedFamily = assertNotNull(MeshSeqCodec.parseChatMessage(familyMessage))
        assertEquals("👨‍👩‍👧‍👦 check", parsedFamily.proseText)
        assertEquals("👨‍👩‍👧‍👦 check", MeshSeqCodec.proseExcludingSequences(familyMessage))

        val zwjWrapped = "❤️‍🔥 $ringtone 🏳️‍🌈"
        val parsedZwjWrapped = assertNotNull(MeshSeqCodec.parseChatMessage(zwjWrapped))
        assertEquals("❤️‍🔥 🏳️‍🌈", parsedZwjWrapped.proseText)
        assertEquals("❤️‍🔥 🏳️‍🌈", MeshSeqCodec.proseExcludingSequences(zwjWrapped))

        val danglingZwj = "listen \u200D$ringtone now"
        val parsedDanglingZwj = assertNotNull(MeshSeqCodec.parseChatMessage(danglingZwj))
        assertEquals("listen now", parsedDanglingZwj.proseText)
        assertEquals("listen now", MeshSeqCodec.proseExcludingSequences(danglingZwj))
    }

    @Test
    fun `chat scanner strips single trailing punctuation and cleans phone mangling`() {
        for (edge in listOf("sq1:", "check sq1:", "sq1:\u200B", "sq1:.", "sq1:!\u200B")) {
            assertTrue(MeshSeqCodec.findSequences(edge).isEmpty(), edge)
            assertNull(MeshSeqCodec.parseChatMessage(edge), edge)
            assertFalse(MeshSeqCodec.isMeshSeqText(edge), edge)
        }

        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val mangled = " \uFEFF\u2060sq1:#fKA\u200Byc7W0pXd1Em&+\u201CuJPY\u201D\u200C\u001C "
        assertTrue(MeshSeqCodec.isMeshSeqText(mangled))
        assertEquals(ringtone, MeshSeqCodec.canonicalPastedText(mangled))

        for (punct in listOf(".", "!")) {
            val matches = MeshSeqCodec.findSequences("Listen $ringtone$punct")
            assertEquals(1, matches.size, punct)
            assertEquals(ringtone, matches.first().canonicalText, punct)
        }
    }

    @Test
    fun `chat scanner isolates mixed-prose sequences multi-sequence tokens and boundaries`() {
        val song1 = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val mixed = assertNotNull(MeshSeqCodec.parseChatMessage("check $song1! nice"))
        assertEquals(1, mixed.matches.size)
        assertEquals("check ! nice", mixed.proseText)
        assertEquals("check ! nice", MeshSeqCodec.proseExcludingSequences("check $song1! nice"))
        assertFalse(mixed.isPureSequenceMessage)

        val multi = assertNotNull(MeshSeqCodec.parseChatMessage("$song1\u00A0and\n$song1"))
        assertEquals(2, multi.matches.size)
        assertEquals("and", multi.proseText)
        assertEquals("and", MeshSeqCodec.proseExcludingSequences("$song1\u00A0and\n$song1"))
        assertFalse(multi.isPureSequenceMessage)

        assertEquals("", MeshSeqCodec.proseExcludingSequences(song1))
        assertEquals("plain message", MeshSeqCodec.proseExcludingSequences("plain message"))
        assertEquals("foo sq1:hello", MeshSeqCodec.proseExcludingSequences("foo sq1:hello"))

        assertTrue(MeshSeqCodec.findSequences("x$song1").isEmpty())
        assertTrue(MeshSeqCodec.findSequences("foo sq1:hello").isEmpty())

        val raw = assertIs<MeshSeqCodec.PastedInspection.Valid>(MeshSeqCodec.inspectPasted(song1)).rawPayload.copyOf()
        raw[2] = (raw[2].toInt() or 0x10).toByte()
        val titleBytes = "Traveler".encodeToByteArray()
        val titledPayload = raw + byteArrayOf(7, titleBytes.size.toByte()) + titleBytes
        val titledSong = MeshSeqCodec.encode(titledPayload)

        assertEquals(
            "listen ♪ Music sequence",
            MeshSeqCodec.displaySummaryText("listen $song1", fallbackTitle = "Music sequence"),
        )
        assertEquals("listen ♪", MeshSeqCodec.displaySummaryText("listen $song1", fallbackTitle = "♪"))
        assertEquals(
            "listen ♪ Traveler",
            MeshSeqCodec.displaySummaryText("listen $titledSong", fallbackTitle = "Music sequence"),
        )
        assertEquals(
            "♪ Music sequence ♪ Traveler",
            MeshSeqCodec.displaySummaryText("$song1 $titledSong", fallbackTitle = "Music sequence"),
        )

        val punctuatedInvisible = assertNotNull(MeshSeqCodec.parseChatMessage("$song1.\u200B"))
        assertTrue(punctuatedInvisible.isPureSequenceMessage)
        assertEquals("", punctuatedInvisible.proseText)
    }

    @Test
    fun `unicastDraftCanSend and TextCleaner edge cases`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        assertNull(MeshSeqCodec.unicastDraftCanSend("plain text", maxBytes = 150))
        assertNull(MeshSeqCodec.unicastDraftCanSend("sq1:hello", maxBytes = 150))
        assertNull(MeshSeqCodec.unicastDraftCanSend("sq1:invalid!", maxBytes = 150))
        assertEquals(true, MeshSeqCodec.unicastDraftCanSend("\uFEFF$ringtone\u200B", maxBytes = 150))
        assertEquals(false, MeshSeqCodec.unicastDraftCanSend(ringtone, maxBytes = 10))
        val giant = MeshSeqCodec.encode(ByteArray(300) { 0x11 })
        assertIs<MeshSeqCodec.PastedInspection.Oversized>(MeshSeqCodec.inspectPasted(giant))
        assertEquals(false, MeshSeqCodec.unicastDraftCanSend(giant, maxBytes = 500))

        assertEquals("", MeshSeqCodec.cleanName("\uFEFF\u200E\u001F  "))
        val longDirty = "  \u202EAlice   " + "B".repeat(40) + "\u00A0"
        val cleanedName = MeshSeqCodec.cleanName(longDirty)
        assertEquals(32, cleanedName.codePointCount(0, cleanedName.length))
        assertTrue(cleanedName.startsWith("Alice B"))
    }

    @Test
    fun `transport builds dataField within 165 byte wire limit and classifies datagram messages`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val sendTime = 1_765_200_000L
        val senderName = "Ada 🎶"
        val senderBytes = senderName.encodeToByteArray()
        val payload = MeshSeqTransport.dataField(text = ringtone, senderName = senderName, sendTime = sendTime)
        assertTrue(payload.size > 1 + senderBytes.size)
        assertEquals(senderBytes.size, payload[0].toInt() and 0xFF)
        assertContentEquals(senderBytes, payload.copyOfRange(1, 1 + senderBytes.size))
        assertEquals(MeshSeqTransport.FORMAT_BYTE, payload[1 + senderBytes.size].toInt() and 0xFF)

        val exact165 = MeshSeqTransport.dataField(
            text = MeshSeqCodec.encode(playableBody(149)),
            senderName = "",
            sendTime = sendTime,
        )
        assertEquals(ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES, exact165.size)

        val over166 = MeshSeqTransport.dataField(
            text = MeshSeqCodec.encode(playableBody(150)),
            senderName = "",
            sendTime = sendTime,
        )
        assertEquals(ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES + 1, over166.size)
        assertFailsWith<MeshSeqCodecException.Damaged> {
            MeshSeqTransport.dataField(text = "sq1:hello", senderName = "Ada", sendTime = sendTime)
        }
        assertFailsWith<MeshSeqCodecException.Damaged> {
            MeshSeqTransport.dataField(text = "plain text", senderName = "Ada", sendTime = sendTime)
        }

        val testChannelId = Uuid("00000000-0000-0000-0000-000000000003")
        val matchingKey = "${DeduplicationKey.CHANNEL_PREFIX}1-${DeduplicationKey.CHANNEL_MESH_SEQ_MARKER}-abcd"
        val incomingDatagram = sampleMessage(
            text = "",
            channelID = testChannelId,
            direction = MessageDirection.INCOMING,
            senderNodeName = "Alice",
            deduplicationKey = matchingKey,
            payloadKind = MessagePayloadKind.MESH_SEQ,
            mediaBlob = payload,
        )
        assertTrue(incomingDatagram.isDatagramMeshSeq)
        assertFalse(incomingDatagram.copy(payloadKind = MessagePayloadKind.TEXT).isDatagramMeshSeq)
        assertFalse(incomingDatagram.copy(channelID = null).isDatagramMeshSeq)

        val outgoingDatagram = sampleMessage(
            text = "",
            channelID = testChannelId,
            direction = MessageDirection.OUTGOING,
            senderNodeName = "Alice",
            deduplicationKey = null,
            payloadKind = MessagePayloadKind.MESH_SEQ,
            mediaBlob = payload,
        )
        assertTrue(outgoingDatagram.isDatagramMeshSeq)
        assertFalse(outgoingDatagram.copy(payloadKind = MessagePayloadKind.TEXT).isDatagramMeshSeq)
        assertFalse(outgoingDatagram.copy(channelID = null).isDatagramMeshSeq)
    }

    @Test
    fun `byte-slice MeshSeq decoders and synth prepare round-trip raw payload bytes`() = runTest {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val valid = assertIs<MeshSeqCodec.PastedInspection.Valid>(MeshSeqCodec.inspectPasted(ringtone))
        val rawBytes = valid.rawPayload

        val summary = assertNotNull(MeshSeqCodec.parseBytes(rawBytes))
        assertTrue(summary.isPlayable)
        assertEquals(ringtone, summary.canonicalText)
        assertContentEquals(rawBytes, summary.playbackPayloadBytes())

        val copyOut = assertNotNull(summary.playbackPayloadBytes())
        copyOut[0] = 0x00
        assertContentEquals(rawBytes, summary.playbackPayloadBytes())

        assertEquals(
            "Music sequence",
            MeshSeqCodec.fastDisplaySummaryBytes(rawBytes, fallbackTitle = "Music sequence"),
        )
        assertNull(MeshSeqCodec.parseBytes(byteArrayOf(0x01, 0x02)))
        assertNull(MeshSeqCodec.fastDisplaySummaryBytes(byteArrayOf(0x01, 0x02), fallbackTitle = "Music sequence"))

        val binaryMessage = sampleMessage(
            text = "",
            channelID = Uuid("00000000-0000-0000-0000-000000000003"),
            direction = MessageDirection.INCOMING,
            senderNodeName = "Alice",
            deduplicationKey = null,
            payloadKind = MessagePayloadKind.MESH_SEQ,
            content = MessageContent.MeshSeqBytes(rawBytes),
        )
        val decoded = assertIs<MeshSeqContent.Sequence>(binaryMessage.meshSeq)
        assertEquals(ringtone, decoded.summary.canonicalText)

        val plan = assertNotNull(MeshSeqSynth.prepare(rawBytes))
        try {
            assertTrue(plan.isPlayable)
        } finally {
            plan.close()
        }

        val cancelledJob = Job().apply { cancel() }
        assertFailsWith<CancellationException> {
            withContext(cancelledJob) {
                MeshSeqSynth.prepare(rawBytes)
            }
        }
    }

    @Test
    fun `ChannelRichDraft evaluates sq1 across firmware and 165 vs 166 wire boundary`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        assertNull(ChannelRichDraft.evaluate(text = "plain text", senderNameByteCount = 5, supportsChannelData = true))

        val draft = assertIs<ChannelRichDraft.MeshSeq>(
            ChannelRichDraft.evaluate(text = ringtone, senderNameByteCount = 5, supportsChannelData = true),
        ).draft
        assertIs<MeshSeqChannelDraft.Datagram>(draft)
        assertTrue(draft.isSendable)

        val smallLegacy = assertIs<MeshSeqChannelDraft.GroupText>(
            MeshSeqChannelDraft.evaluate(text = ringtone, senderNameByteCount = 5, supportsChannelData = false),
        )
        assertTrue(smallLegacy.isSendable)

        val senderName = "救援隊"
        val senderBytes = senderName.encodeToByteArray().size
        val text165 = MeshSeqCodec.encode(playableBody(140))
        val exact = ChannelRichDraft.evaluate(
            text = text165,
            senderNameByteCount = senderBytes,
            supportsChannelData = true,
            senderName = "  \u202E$senderName\u00A0 ",
        )
        assertEquals(true, exact?.isSendable)
        assertEquals(false, exact?.isOverLimit)

        val text166 = MeshSeqCodec.encode(playableBody(141))
        val over = ChannelRichDraft.evaluate(
            text = text166,
            senderNameByteCount = senderBytes,
            supportsChannelData = true,
        )
        assertEquals(false, over?.isSendable)
        assertEquals(true, over?.isOverLimit)
        assertIs<MeshSeqChannelDraft.RequiresChannelDataFirmware>(
            MeshSeqChannelDraft.evaluate(
                text = text166,
                senderNameByteCount = senderBytes,
                supportsChannelData = false,
            ),
        )

        val rawTextOver = ByteArray(118) { 0x0B }
        val bigPayload = byteArrayOf(0x44, 0x50, 0x01, 60, 4, 118) + rawTextOver
        val bigText = MeshSeqCodec.encode(bigPayload)
        assertTrue(bigText.encodeToByteArray().size > ChatConstants.maxChannelMessageLength(5))
        assertIs<MeshSeqChannelDraft.RequiresChannelDataFirmware>(
            MeshSeqChannelDraft.evaluate(text = bigText, senderNameByteCount = 5, supportsChannelData = false),
        )

        val giant = MeshSeqCodec.encode(ByteArray(300) { 0x11 })
        val oversized = assertIs<MeshSeqChannelDraft.Oversized>(
            MeshSeqChannelDraft.evaluate(text = giant, senderNameByteCount = 5, supportsChannelData = true),
        )
        assertTrue(oversized.isOverLimit)
        assertFalse(oversized.isSendable)
    }

    @Test
    fun `MeshSeqSynth prepare aborts when coroutine is cancelled`() = runTest {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val plan = assertNotNull(MeshSeqSynth.prepare(ringtone))
        try {
            assertTrue(plan.isPlayable)
        } finally {
            plan.close()
        }

        val cancelledJob = Job().apply { cancel() }
        assertFailsWith<CancellationException> {
            withContext(cancelledJob) {
                MeshSeqSynth.prepare(ringtone)
            }
        }
    }

    @Test
    fun `fastDisplaySummaryText resolves header titles without full decode`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        assertNull(MeshSeqCodec.fastDisplaySummaryText("plain message", fallbackTitle = "Music sequence"))
        assertNull(MeshSeqCodec.fastDisplaySummaryText("sq1:AAAA", fallbackTitle = "Music sequence"))
        assertEquals(
            "plain message",
            MeshSeqCodec.displaySummaryText("plain message", fallbackTitle = "Music sequence"),
        )
        assertEquals(
            "Music sequence",
            MeshSeqCodec.fastDisplaySummaryText(ringtone, fallbackTitle = "Music sequence"),
        )
        assertEquals(
            "Listen ♪ Music sequence",
            MeshSeqCodec.fastDisplaySummaryText("Listen $ringtone", fallbackTitle = "Music sequence"),
        )
        assertEquals(
            MeshSeqCodec.displaySummaryText(ringtone, fallbackTitle = "Music sequence"),
            MeshSeqCodec.fastDisplaySummaryText(ringtone, fallbackTitle = "Music sequence"),
        )
    }

    private fun sampleMessage(
        text: String,
        channelID: Uuid?,
        direction: MessageDirection,
        senderNodeName: String?,
        deduplicationKey: String?,
        payloadKind: MessagePayloadKind = MessagePayloadKind.TEXT,
        mediaBlob: ByteArray? = null,
        content: MessageContent = MessageContent.Text(text, hasInlineMedia = true),
    ): MessageDto = MessageDto(
        id = Uuid("00000000-0000-0000-0000-000000000001"),
        radioID = Uuid("00000000-0000-0000-0000-000000000002"),
        text = text,
        timestamp = 1_765_200_000L,
        createdAt = 1_765_200_000.0,
        direction = direction,
        status = MessageStatus.defaultFor(direction, isChannelMessage = channelID != null),
        textType = TextType.PLAIN,
        pathLength = 0,
        heardRepeats = 0,
        sendCount = 1,
        retryAttempt = 0,
        maxRetryAttempts = 0,
        linkPreviewFetched = false,
        containsSelfMention = false,
        mentionSeen = false,
        timestampCorrected = false,
        channelID = channelID,
        senderNodeName = senderNodeName,
        deduplicationKey = deduplicationKey,
        payloadKind = payloadKind,
        mediaBlob = mediaBlob,
        content = content,
    )

    private fun playableBody(messageBytes: Int): ByteArray {
        val lengthBytes = if (messageBytes < 128) {
            byteArrayOf(messageBytes.toByte())
        } else {
            byteArrayOf((0x80 or (messageBytes and 0x7F)).toByte(), (messageBytes ushr 7).toByte())
        }
        return byteArrayOf(0x44, 0x50, 0x11, 60, 81, 1, 0x08, 0x07) + lengthBytes + ByteArray(messageBytes) { 0x78 }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "")
        require(clean.length % 2 == 0)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private companion object {
        const val MIN_LOOP_SECONDS = 1.0
    }
}
