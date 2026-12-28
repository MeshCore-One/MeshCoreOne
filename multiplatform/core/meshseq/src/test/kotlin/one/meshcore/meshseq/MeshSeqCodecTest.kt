package one.meshcore.meshseq

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import one.meshcore.chat.ChatConstants
import one.meshcore.meshseq.synth.MeshSeqRenderPlan
import uniffi.mc1_codecs.MeshSeqPastedSummary
import uniffi.mc1_ffi.cleanMeshSeqMessage
import uniffi.mc1_ffi.cleanMeshSeqName
import uniffi.mc1_ffi.cleanMeshSeqText
import uniffi.mc1_ffi.encodeBase91
import uniffi.mc1_ffi.parseMeshSeqPasted
import java.io.File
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
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `passes all 55 official meshseq test vectors`() {
        val root = loadVectorFile()
        assertEquals(55, root.vectors.size)

        for (vector in root.vectors) {
            val payload = resolveVectorPayload(vector)
            if (payload != null) {
                if (vector.expect.error != null) {
                    assertFailsWith<MeshSeqCodecException>(
                        message = "Expected error (${vector.expect.error}) for vector ${vector.name}",
                    ) {
                        MeshSeqV4Decoder.decode(payload = payload)
                    }
                } else {
                    val song = MeshSeqV4Decoder.decode(payload = payload)
                    val revision = (payload[0].toInt() and 0xFF) ushr 4
                    assertSong(song = song, revision = revision, expect = vector.expect, name = vector.name)
                }
            }
        }
    }

    @Test
    fun `cleanText normalizes curly quotes ellipsis and strips invisible whitespace`() {
        val input = " \u201Csq1:\u2026#fKA\u00A0\u200B\n\uFEFFyc\u02BA\u201D "
        assertEquals("\"sq1:...#fKAyc\"\"", cleanMeshSeqText(input))
    }

    @Test
    fun `standalone token keeps canonical songs and leaves other text alone`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        assertFalse(MeshSeqCodec.isMeshSeqText("sq1: check this out!"))
        assertNull(MeshSeqCodec.content("sq1: check this out!"))
        assertFalse(MeshSeqCodec.isMeshSeqText("sq1: @[Alice] listen"))
        assertFalse(MeshSeqCodec.isMeshSeqText("sq1: #fKAyc7W0pXd1Em&+\"uJPY\""))
        assertTrue(MeshSeqCodec.isMeshSeqText(ringtone))
        assertEquals(ringtone, MeshSeqCodec.canonicalText(ringtone))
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
        assertFailsWith<MeshSeqCodecException.Damaged> {
            MeshSeqCodec.canonicalText(punctuated)
        }
        val parsedPunctuated = assertNotNull(MeshSeqCodec.parseChatMessage(punctuated))
        assertTrue(parsedPunctuated.isPureSequenceMessage)
        assertEquals(1, parsedPunctuated.matches.size)
        assertEquals(ringtone, parsedPunctuated.matches[0].canonicalText)
        assertNotNull(MeshSeqCodec.content(punctuated))

        val unsupported = MeshSeqCodec.TEXT_PREFIX +
            encodeBase91(byteArrayOf(0x54, 0x50, 0x01, 60, 4, 1, 0x08))
        assertFalse(MeshSeqCodec.isMeshSeqText(unsupported))
        assertNull(MeshSeqCodec.content(unsupported))
        assertTrue(MeshSeqCodec.findSequences(unsupported).isEmpty())
        assertFailsWith<MeshSeqCodecException.Unsupported> {
            MeshSeqCodec.decodeSong(unsupported)
        }

        val empty = MeshSeqCodec.TEXT_PREFIX + encodeBase91(byteArrayOf(0x44, 0x50, 0x80.toByte()))
        assertFalse(MeshSeqCodec.isMeshSeqText(empty))
        assertNull(MeshSeqCodec.content(empty))
        assertTrue(MeshSeqCodec.findSequences(empty).isEmpty())
        assertFailsWith<MeshSeqCodecException.Damaged> {
            MeshSeqCodec.validatedRawPayload(empty)
        }
    }

    @Test
    fun `empty sequences are damaged and empty groups stay finite on a playable song`() {
        assertFailsWith<MeshSeqCodecException.Damaged> {
            MeshSeqV4Decoder.decode(payload = byteArrayOf(0x44, 0x50, 0x80.toByte()))
        }

        val emptyGroupPayload = byteArrayOf(0x44, 0x50, 0x11, 60, 0x00, 0x02, 0x07, 0x07, 0x06, 0x04, 0, 0, 1, 0)
        val emptyGroupSong = MeshSeqV4Decoder.decode(payload = emptyGroupPayload)
        val mix = emptyGroupSong.mixFactors()
        assertTrue(emptyGroupSong.voiceGroups.isEmpty())
        assertTrue(emptyGroupSong.totalSteps > 0)
        assertTrue(mix.busGain.isFinite())
        assertTrue(mix.voiceShare.all { it.isFinite() })
    }

    @Test
    fun `sub-second loop bit stays off until the listener turns it on`() {
        val payload = byteArrayOf(0x44, 0x50, 0x81.toByte(), 60, 81, 1, 0x08)
        val song = MeshSeqV4Decoder.decode(payload = payload)
        assertTrue(song.hasLoopFlag)
        assertFalse(song.loopsByDefault)
        assertTrue(song.durationSeconds < MeshSeqSong.MIN_LOOP_SECONDS)
        val summary = MeshSeqV4Decoder.decodeSummary(
            data = payload,
            canonicalText = MeshSeqCodec.TEXT_PREFIX + encodeBase91(payload),
        )
        assertFalse(summary.loopByDefault)
        assertTrue(summary.isPlayable)

        val oneSecondPayload = byteArrayOf(0x44, 20, 0x81.toByte(), 60, 81, 1, 0x0B)
        val oneSecondSong = MeshSeqV4Decoder.decode(payload = oneSecondPayload)
        assertTrue(abs(oneSecondSong.durationSeconds - MeshSeqSong.MIN_LOOP_SECONDS) < 0.000_001)
        assertTrue(oneSecondSong.hasLoopFlag)
        assertTrue(oneSecondSong.loopsByDefault)
        val oneSecondSummary = MeshSeqV4Decoder.decodeSummary(
            data = oneSecondPayload,
            canonicalText = MeshSeqCodec.TEXT_PREFIX + encodeBase91(oneSecondPayload),
        )
        assertTrue(oneSecondSummary.loopByDefault)
    }

    @Test
    fun `drums-only and rest-only sequences summarize without pitch-span overflow`() {
        val drumsOnly = "sq1:*t,B\$A.F{W\$AB8UqEA;vIA|L\$A"
        val drumsContent = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(drumsOnly))
        assertTrue(drumsContent.summary.isPlayable)
        assertEquals(MeshSeqV4Decoder.WAVEFORM_BAR_COUNT, drumsContent.summary.waveformBars.size)
        assertTrue(drumsContent.summary.waveformBars.any { it > 0f })

        val restOnlyPayload = byteArrayOf(0x44, 0x50, 0x01, 60, 0x00, 0x02, 0x07, 0x07)
        val restOnly = MeshSeqCodec.TEXT_PREFIX + encodeBase91(restOnlyPayload)
        val restContent = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(restOnly))
        assertTrue(restContent.summary.isPlayable)
        assertEquals(MeshSeqV4Decoder.WAVEFORM_BAR_COUNT, restContent.summary.waveformBars.size)
        assertTrue(restContent.summary.waveformBars.all { it == 0f })
    }

    @Test
    fun `waveform bars reflect active note and drum energy and zero out rests`() {
        val vectorOne = "sq1:*t8\"zcpZQh1X81[S.J_o,xURd)c@c#YqemzKyC;ClB;7?B"
        val summary = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(vectorOne)).summary
        assertEquals(MeshSeqV4Decoder.WAVEFORM_BAR_COUNT, summary.waveformBars.size)
        assertTrue(summary.waveformBars.all { it in 0f..1f })
        assertEquals(1f, summary.waveformBars.maxOrNull())
        assertTrue((summary.waveformBars.minOrNull() ?: 1f) < 0.4f)

        val noteThenRestPayload = byteArrayOf(0x44, 0x50, 0x01, 60, 81, 2, 0x08, 0x07)
        val tailRestText = MeshSeqCodec.TEXT_PREFIX + encodeBase91(noteThenRestPayload)
        val tailRest = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(tailRestText)).summary
        assertEquals(MeshSeqV4Decoder.WAVEFORM_BAR_COUNT, tailRest.waveformBars.size)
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
        val summary = MeshSeqV4Decoder.decodeSummary(
            data = payload,
            canonicalText = MeshSeqCodec.TEXT_PREFIX,
        )
        val bars = summary.waveformBars
        assertEquals(MeshSeqV4Decoder.WAVEFORM_BAR_COUNT, bars.size)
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
        val summary = MeshSeqV4Decoder.decodeSummary(
            data = payload,
            canonicalText = MeshSeqCodec.TEXT_PREFIX,
        )
        val bars = summary.waveformBars
        assertEquals(MeshSeqV4Decoder.WAVEFORM_BAR_COUNT, bars.size)
        assertTrue(bars[24] > bars[0])
    }

    @Test
    fun `extractTitleMessage reads Type 7 without full LZ decode`() {
        val root = loadVectorFile()
        for (vector in root.vectors) {
            val text = vector.text
            if (vector.expect.error == null && text != null) {
                assertEquals(vector.expect.message, MeshSeqCodec.extractTitleMessage(text), vector.name)
            }
        }
    }

    @Test
    fun `10-voice LZ bomb stays bounded in summary decode without false damaged rejection`() {
        fun singleVoiceBytes(): ByteArray {
            val events = ArrayList<Byte>()
            events.add(0x08)
            repeat(20) {
                events.add(0xF7.toByte())
                events.add(0xFE.toByte())
                events.add(0x00)
            }
            return byteArrayOf(60, 81, events.size.toByte()) + events.toByteArray()
        }

        val v = singleVoiceBytes()
        val ext2 = ArrayList<Byte>().apply {
            add(0xFF.toByte())
            repeat(8) { addAll(v.toList()) }
        }.toByteArray()
        val len = ext2.size
        val lenBytes = if (len < 128) {
            byteArrayOf(len.toByte())
        } else {
            byteArrayOf((0x80 or (len and 0x7F)).toByte(), (len ushr 7).toByte())
        }
        val title = "bomb test".encodeToByteArray()
        val payload = byteArrayOf(0x44, 0x50, 0x11) + v +
            byteArrayOf(2) + lenBytes + ext2 +
            byteArrayOf(7, title.size.toByte()) + title

        val summary = MeshSeqV4Decoder.decodeSummary(
            data = payload,
            canonicalText = MeshSeqCodec.TEXT_PREFIX + encodeBase91(payload),
        )
        assertEquals("bomb test", summary.message)
        assertEquals(120, summary.bpm)
    }

    @Test
    fun `extension 10 supports out-of-order blocks duplicates odd trailing byte mix factors and summary bars`() {
        val payload = byteArrayOf(
            0x44, 0x50, 0x13,
            60, 80, 2, 0x05, 0x0D,
            64, 80, 2, 0x0D, 0x0D,
            10, 5, 1, 35, 0, 50, 0x99.toByte(),
            6, 2, 0x03, 0x00,
        )
        val song = MeshSeqV4Decoder.decode(payload = payload)
        assertEquals(listOf(listOf(0, 1)), song.voiceGroups)
        assertEquals(35, song.voices[0].fastArpMs)
        assertNull(song.voices[1].fastArpMs)

        val mix = song.mixFactors()
        assertEquals(1.0, mix.busGain)
        assertContentEquals(doubleArrayOf(1.0, 0.0), mix.voiceShare)

        val summary = MeshSeqV4Decoder.decodeSummary(
            data = payload,
            canonicalText = MeshSeqCodec.TEXT_PREFIX + encodeBase91(payload),
        )
        assertEquals(MeshSeqV4Decoder.WAVEFORM_BAR_COUNT, summary.waveformBars.size)
        assertTrue((summary.waveformBars.firstOrNull() ?: 0f) > 0f)

        val repeated = byteArrayOf(0x44, 0x50, 0x11, 60, 81, 1, 0x08, 10, 0, 10, 2, 0, 35)
        assertFailsWith<MeshSeqCodecException.Damaged> {
            MeshSeqV4Decoder.decode(payload = repeated)
        }

        val tooManyPatterns = hexToBytes("446e1d0e3c51062b43542b436407010110045515010108")
        assertFailsWith<MeshSeqCodecException.Damaged> {
            MeshSeqV4Decoder.decode(payload = tooManyPatterns)
        }
    }

    @Test
    fun `chat scanner strips single trailing punctuation and cleans phone mangling`() {
        for (edge in listOf("sq1:", "check sq1:", "sq1:\u200B", "sq1:.", "sq1:!\u200B")) {
            assertTrue(MeshSeqCodec.findSequences(edge).isEmpty(), edge)
            assertNull(MeshSeqCodec.parseChatMessage(edge), edge)
            assertFalse(MeshSeqCodec.isMeshSeqText(edge), edge)
        }

        val root = loadVectorFile()
        val mangled = root.vectors.first { it.name.contains("phone-mangled", ignoreCase = true) }
        val mangledSong = MeshSeqCodec.decodeSong(fromText = assertNotNull(mangled.text))
        assertEquals(mangled.expect.bpm, mangledSong.bpm)

        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        assertTrue(MeshSeqCodec.isMeshSeqText("\uFEFF\u2060$ringtone\u200C\u001C"))

        val punctuationTargets = listOf("extension 4" to ".", "traveler" to "!", "party line" to "!")
        for ((nameSub, punct) in punctuationTargets) {
            val vector = root.vectors.first { it.name.contains(nameSub, ignoreCase = true) }
            val vectorText = assertNotNull(vector.text)
            val matches = MeshSeqCodec.findSequences("Listen $vectorText$punct")
            assertEquals(1, matches.size, vector.name)
            assertEquals(cleanMeshSeqText(vectorText), matches.first().canonicalText, vector.name)
        }
    }

    @Test
    fun `chat scanner isolates mixed-prose sequences multi-sequence tokens and boundaries`() {
        val song1 = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val mixed = assertNotNull(MeshSeqCodec.parseChatMessage("check $song1! nice"))
        assertEquals(1, mixed.matches.size)
        assertEquals("check ! nice", mixed.proseText)
        assertFalse(mixed.isPureSequenceMessage)

        val multi = assertNotNull(MeshSeqCodec.parseChatMessage("$song1\u00A0and\n$song1"))
        assertEquals(2, multi.matches.size)
        assertEquals("and", multi.proseText)
        assertFalse(multi.isPureSequenceMessage)

        assertTrue(MeshSeqCodec.findSequences("x$song1").isEmpty())
        assertTrue(MeshSeqCodec.findSequences("foo sq1:hello").isEmpty())

        val raw = MeshSeqCodec.rawPayload(song1).copyOf()
        raw[2] = (raw[2].toInt() or 0x10).toByte()
        val titleBytes = "Traveler".encodeToByteArray()
        val titledPayload = raw + byteArrayOf(7, titleBytes.size.toByte()) + titleBytes
        val titledSong = MeshSeqCodec.TEXT_PREFIX + encodeBase91(titledPayload)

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
        val giant = MeshSeqCodec.TEXT_PREFIX + encodeBase91(ByteArray(300) { 0x11 })
        assertEquals(false, MeshSeqCodec.unicastDraftCanSend(giant, maxBytes = 500))

        assertNull(cleanMeshSeqMessage("\uFEFF\u00A0\u3000".encodeToByteArray()))
        assertEquals("", cleanMeshSeqName("\uFEFF\u200E\u001F  "))
        val longDirty = "  \u202EAlice   " + "B".repeat(40) + "\u00A0"
        val cleanedName = cleanMeshSeqName(longDirty)
        assertEquals(32, cleanedName.codePointCount(0, cleanedName.length))
        assertTrue(cleanedName.startsWith("Alice B"))

        val paddedBeforeMax = "A".repeat(39) + "\u00A0BCDE"
        assertEquals("A".repeat(39), cleanMeshSeqMessage(paddedBeforeMax.encodeToByteArray()))
    }

    @Test
    fun `transport encodes decodes and enforces 165 byte wire limit`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val sendTime = 1_765_200_000L
        val payload = MeshSeqTransport.encode(text = ringtone, senderName = "Ada 🎶", sendTime = sendTime)
        val raw = MeshSeqCodec.rawPayload(ringtone)
        assertEquals(MeshSeqTransport.FORMAT_BYTE, raw[0].toInt() and 0xFF)

        val decoded = assertNotNull(MeshSeqTransport.decode(MeshSeqTransport.APPLICATION_DATA_TYPE, payload))
        assertEquals("Ada 🎶", decoded.senderName)
        assertEquals(ringtone, decoded.text)
        assertEquals(sendTime, decoded.sendTime)
        assertNull(MeshSeqTransport.decode(0xFFFF, payload))

        val exact165 = MeshSeqTransport.encode(
            text = MeshSeqCodec.TEXT_PREFIX + encodeBase91(playableBody(149)),
            senderName = "",
            sendTime = sendTime,
        )
        assertEquals(ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES, exact165.size)
        assertNotNull(MeshSeqTransport.decode(MeshSeqTransport.APPLICATION_DATA_TYPE, exact165))

        val over166 = uniffi.mc1_ffi.encodeChannelAppDataEnvelope(
            appPayload = MeshSeqTransport.applicationPayload(body = playableBody(150), sendTime = sendTime),
            senderName = "",
        )
        assertEquals(ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES + 1, over166.size)
        assertNull(MeshSeqTransport.decode(MeshSeqTransport.APPLICATION_DATA_TYPE, over166))
    }

    @Test
    fun `ChannelRichDraft evaluates sq1 across firmware and 165 vs 166 wire boundary`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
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
        val text165 = MeshSeqCodec.TEXT_PREFIX + encodeBase91(playableBody(140))
        val exact = ChannelRichDraft.evaluate(
            text = text165,
            senderNameByteCount = senderBytes,
            supportsChannelData = true,
        )
        assertEquals(true, exact?.isSendable)
        assertEquals(false, exact?.isOverLimit)

        val text166 = MeshSeqCodec.TEXT_PREFIX + encodeBase91(playableBody(141))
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
        val bigText = MeshSeqCodec.TEXT_PREFIX + encodeBase91(bigPayload)
        assertTrue(bigText.encodeToByteArray().size > ChatConstants.maxChannelMessageLength(5))
        assertIs<MeshSeqChannelDraft.RequiresChannelDataFirmware>(
            MeshSeqChannelDraft.evaluate(text = bigText, senderNameByteCount = 5, supportsChannelData = false),
        )
    }

    @Test
    fun `MeshSeqRenderPlan prepare aborts when cancelled before or during preparation`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        assertNotNull(MeshSeqRenderPlan.prepare(ringtone, isCancelled = { false }))
        assertNull(MeshSeqRenderPlan.prepare(ringtone, isCancelled = { true }))

        var calls = 0
        assertNull(
            MeshSeqRenderPlan.prepare(ringtone) {
                calls += 1
                calls >= 2
            },
        )
    }

    @Test
    fun `fastDisplaySummaryText resolves header titles without full decode`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        assertNull(MeshSeqCodec.fastDisplaySummaryText("plain message", fallbackTitle = "Music sequence"))
        assertNull(MeshSeqCodec.fastDisplaySummaryText("sq1:AAAA", fallbackTitle = "Music sequence"))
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

    private fun resolveVectorPayload(vector: VectorCase): ByteArray? {
        val text = vector.text
        if (text != null) {
            val cleaned = cleanMeshSeqText(text)
            assertTrue(cleaned.startsWith(MeshSeqCodec.TEXT_PREFIX), vector.name)
            return when (val parsed = parseMeshSeqPasted(text, null)) {
                is MeshSeqPastedSummary.Valid -> parsed.rawPayload
                is MeshSeqPastedSummary.Oversized, null -> {
                    assertTrue(vector.expect.error != null, "Expected valid payload for vector ${vector.name}")
                    null
                }
            }
        }
        return vector.hex?.let(::hexToBytes) ?: error("Vector ${vector.name} had neither text nor hex")
    }

    private fun assertSong(song: MeshSeqSong, revision: Int, expect: VectorExpect, name: String) {
        assertEquals(expect.revision, revision, name)
        assertEquals(expect.grid, song.stepsPerQuarter, name)
        assertEquals(expect.bpm, song.bpm, name)
        assertEquals(expect.barSteps, song.barSteps, name)
        assertEquals(expect.lengthSteps, song.totalSteps, name)
        assertEquals(expect.loop ?: false, song.hasLoopFlag, name)
        assertEquals(expect.pickup, if (song.leadSteps > 0) song.pickupSteps else null, name)
        val groups1Based = song.voiceGroups.ifEmpty { null }?.map { group -> group.map { it + 1 } }
        assertEquals(expect.groups, groups1Based, name)
        assertEquals(expect.message, song.message, name)
        assertEquals(expect.swing, if (song.swingAmount > 0) song.swingAmount else null, name)
        assertEquals(expect.swing16, if (song.swingSixteenths) true else null, name)

        assertFastArpMatches(song = song, expected = expect.fastArp, name = name)
        assertVoicesMatch(song = song, expectedVoices = expect.voices.orEmpty(), name = name)
        assertDrumsMatch(song = song, expectedDrums = expect.drums, name = name)
    }

    private fun assertFastArpMatches(song: MeshSeqSong, expected: List<VectorFastArp>?, name: String) {
        val actual = song.voiceGroups.mapNotNull { group ->
            val first = group.firstOrNull() ?: return@mapNotNull null
            val ms = song.voices[first].fastArpMs ?: return@mapNotNull null
            val held = MeshSeqSong.heldSegments(group.flatMap { song.voices[it].notes }).map {
                VectorHeldSegment(startStep = it.startStep, lengthSteps = it.lengthSteps, pitches = it.pitches)
            }
            VectorFastArp(group = first + 1, ms = ms, held = held)
        }
        assertEquals(expected, actual.ifEmpty { null }, name)
    }

    private fun assertVoicesMatch(song: MeshSeqSong, expectedVoices: List<VectorVoice>, name: String) {
        val activeVoices = song.voices.mapIndexedNotNull { index, voice ->
            if (voice.notes.isNotEmpty() || voice.endStep > 0) (index + 1) to voice else null
        }
        assertEquals(expectedVoices.size, activeVoices.size, name)
        for ((actualPair, expVoice) in activeVoices.zip(expectedVoices)) {
            val (voiceNum, voice) = actualPair
            assertEquals(expVoice.voice, voiceNum, name)
            assertEquals(expVoice.instrument, voice.instrument, name)
            assertEquals(expVoice.lowest, voice.lowestNote, name)
            assertEquals(expVoice.level, voice.level, name)
            val sortedNotes = voice.notes.sortedWith(
                compareBy<MeshSeqNote> { it.startStep }.thenBy { it.lengthSteps }.thenBy { it.pitch },
            )
            assertEquals(expVoice.notes, sortedNotes.map { listOf(it.startStep, it.lengthSteps, it.pitch) }, name)
            val lastEnd = sortedNotes.maxOfOrNull { it.startStep + it.lengthSteps } ?: 0
            assertEquals(expVoice.endsAt, if (voice.endStep > lastEnd) voice.endStep else null, name)

            expVoice.swungStarts?.let { expectedSwung ->
                val actualSwung = sortedNotes.map { song.swungStep(it.startStep) }
                assertEquals(expectedSwung.size, actualSwung.size, name)
                for ((a, b) in actualSwung.zip(expectedSwung)) {
                    assertTrue(abs(a - b) < 1e-9, "$name swung $a vs $b")
                }
            }
            expVoice.glidesFrom?.let { expectedGlides ->
                val updatedVoices = song.voices.toMutableList()
                updatedVoices[voiceNum - 1] = updatedVoices[voiceNum - 1].copy(notes = sortedNotes)
                val copy = song.copy(voices = updatedVoices)
                assertEquals(expectedGlides, copy.glideFromPitches(voiceNum - 1), name)
                assertEquals(expVoice.glide ?: false, voice.glide, name)
            }
        }
    }

    private fun assertDrumsMatch(song: MeshSeqSong, expectedDrums: VectorDrums?, name: String) {
        val hits = song.drumEvents()
        val patternSteps = song.patternSteps
        val hasPatternHits = song.drums.patterns.any { it.hasHits(withinPatternSteps = patternSteps) }
        if (expectedDrums == null) {
            assertTrue(hits.isEmpty() && !hasPatternHits, name)
            return
        }
        assertTrue(hits.isNotEmpty() || hasPatternHits, name)
        assertEquals(expectedDrums.bars, song.drums.bars, name)
        assertEquals(expectedDrums.patternSteps, patternSteps, name)
        assertEquals(expectedDrums.level, song.drums.level, name)

        val rawOrder = song.drums.order.ifEmpty { listOf(0) }
        val usedExtra = rawOrder.filter { it > 0 && it < song.drums.patterns.size }.distinct().sorted()
        val usedPatterns = listOf(0) + usedExtra
        val letters = "ABCDEFGH"
        val orderString = buildString {
            for (pat in rawOrder) {
                val mapped = if (pat == 0) 0 else usedExtra.indexOf(pat).let { if (it >= 0) it + 1 else 0 }
                append(letters[mapped])
            }
        }
        assertEquals(expectedDrums.order, orderString, name)
        assertEquals(expectedDrums.patterns.size, usedPatterns.size, name)
        for ((patIndex, expPat) in usedPatterns.zip(expectedDrums.patterns)) {
            assertEquals(expPat, byKitMap(song.drums.patterns[patIndex], patternSteps), name)
        }
        assertEquals(expectedDrums.soft.size, usedPatterns.size, name)
        for ((patIndex, expSoft) in usedPatterns.zip(expectedDrums.soft)) {
            assertEquals(expSoft, byKitMap(song.drums.softPatterns[patIndex], patternSteps), name)
        }
        assertEquals(expectedDrums.hits, hits.map { listOf(it.step, it.sound, if (it.isSoft) 1 else 0) }, name)
    }

    private fun byKitMap(pattern: MeshSeqDrumPattern, patternSteps: Int): Map<String, List<Int>> {
        val kitNames = listOf("kick", "snare", "closed hat", "open hat", "clap", "low block", "high block", "crash")
        val result = LinkedHashMap<String, List<Int>>()
        for ((sound, kitName) in kitNames.withIndex()) {
            val filtered = pattern.hitsBySound[sound].filter { it < patternSteps }.sorted()
            if (filtered.isNotEmpty()) {
                result[kitName] = filtered
            }
        }
        return result
    }

    private fun loadVectorFile(): VectorFile {
        val file = resolveFixturesDir().resolve("meshseq-test-vectors.json")
        return json.decodeFromString(VectorFile.serializer(), file.readText())
    }

    private fun resolveFixturesDir(): File {
        System.getProperty("mc1.servicesFixturesDir")?.let { prop ->
            val dir = File(prop)
            if (dir.isDirectory) return dir
        }
        var current: File? = File(System.getProperty("user.dir")).canonicalFile
        while (current != null) {
            val candidate = current.resolve("MC1Services/Tests/MC1ServicesTests/Fixtures")
            if (candidate.isDirectory) return candidate
            current = current.parentFile
        }
        error("Could not locate MC1Services/Tests/MC1ServicesTests/Fixtures from user.dir")
    }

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

    @Serializable
    private data class VectorFile(val vectors: List<VectorCase>)

    @Serializable
    private data class VectorCase(
        val name: String,
        val text: String? = null,
        val hex: String? = null,
        val expect: VectorExpect,
    )

    @Serializable
    private data class VectorExpect(
        val error: String? = null,
        val revision: Int? = null,
        val grid: Int? = null,
        val bpm: Int? = null,
        @SerialName("bar_steps")
        val barSteps: Int? = null,
        @SerialName("length_steps")
        val lengthSteps: Int? = null,
        val loop: Boolean? = null,
        val pickup: Int? = null,
        val groups: List<List<Int>>? = null,
        val message: String? = null,
        val swing: Int? = null,
        val swing16: Boolean? = null,
        @SerialName("fast_arp")
        val fastArp: List<VectorFastArp>? = null,
        val voices: List<VectorVoice>? = null,
        val drums: VectorDrums? = null,
    )

    @Serializable
    private data class VectorFastArp(val group: Int, val ms: Int, val held: List<VectorHeldSegment>)

    @Serializable(with = VectorHeldSegmentSerializer::class)
    private data class VectorHeldSegment(val startStep: Int, val lengthSteps: Int, val pitches: List<Int>)

    private object VectorHeldSegmentSerializer : kotlinx.serialization.KSerializer<VectorHeldSegment> {
        private val delegate = kotlinx.serialization.builtins.ListSerializer(
            kotlinx.serialization.json.JsonElement.serializer(),
        )
        override val descriptor = delegate.descriptor

        override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): VectorHeldSegment {
            val arr = decoder.decodeSerializableValue(delegate)
            val start = (arr[0] as kotlinx.serialization.json.JsonPrimitive).content.toInt()
            val len = (arr[1] as kotlinx.serialization.json.JsonPrimitive).content.toInt()
            val pitches = (arr[2] as kotlinx.serialization.json.JsonArray).map {
                (it as kotlinx.serialization.json.JsonPrimitive).content.toInt()
            }
            return VectorHeldSegment(startStep = start, lengthSteps = len, pitches = pitches)
        }

        override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: VectorHeldSegment) {
            error("Serialization not used in test")
        }
    }

    @Serializable
    private data class VectorVoice(
        val voice: Int,
        val instrument: Int,
        val lowest: Int,
        val notes: List<List<Int>>,
        @SerialName("ends_at")
        val endsAt: Int? = null,
        val level: Int? = null,
        @SerialName("swung_starts")
        val swungStarts: List<Double>? = null,
        val glide: Boolean? = null,
        @SerialName("glides_from")
        val glidesFrom: List<Int?>? = null,
    )

    @Serializable
    private data class VectorDrums(
        val bars: Int,
        @SerialName("pattern_steps")
        val patternSteps: Int,
        val patterns: List<Map<String, List<Int>>>,
        val soft: List<Map<String, List<Int>>>,
        val order: String,
        val hits: List<List<Int>>,
        val level: Int? = null,
    )
}
