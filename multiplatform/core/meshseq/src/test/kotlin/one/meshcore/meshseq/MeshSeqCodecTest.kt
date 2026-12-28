package one.meshcore.meshseq

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import one.meshcore.chat.ChatConstants
import uniffi.mc1_ffi.FfiCancelToken
import uniffi.mc1_ffi.cleanMeshSeqName
import uniffi.mc1_ffi.cleanMeshSeqText
import uniffi.mc1_ffi.encodeBase91
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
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
    fun `validates and summarizes all 55 official meshseq test vectors`() {
        val root = loadVectorFile()
        assertEquals(55, root.vectors.size)

        for (vector in root.vectors) {
            val text = resolveVectorText(vector)
            if (vector.expect.error != null) {
                assertFailsWith<MeshSeqCodecException>(
                    message = "Expected error (${vector.expect.error}) for vector ${vector.name}",
                ) {
                    MeshSeqCodec.validatedRawPayload(fromText = text)
                }
                assertFalse(MeshSeqCodec.isMeshSeqText(text), vector.name)
                continue
            }

            MeshSeqCodec.validatedRawPayload(fromText = text)
            val content = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(text), vector.name)
            val summary = content.summary
            assertEquals(vector.expect.bpm, summary.bpm, vector.name)
            assertEquals(vector.expect.message, summary.message, vector.name)
            assertEquals((vector.expect.lengthSteps ?: 0) > 0, summary.isPlayable, vector.name)
            assertEquals(MeshSeqSummary.WAVEFORM_BAR_COUNT, summary.waveformBars.size, vector.name)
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
            MeshSeqCodec.validatedRawPayload(unsupported)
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
        val emptyText = MeshSeqCodec.TEXT_PREFIX + encodeBase91(byteArrayOf(0x44, 0x50, 0x80.toByte()))
        assertFailsWith<MeshSeqCodecException.Damaged> {
            MeshSeqCodec.validatedRawPayload(fromText = emptyText)
        }

        val emptyGroupPayload = byteArrayOf(0x44, 0x50, 0x11, 60, 0x00, 0x02, 0x07, 0x07, 0x06, 0x04, 0, 0, 1, 0)
        val emptyGroupText = MeshSeqCodec.TEXT_PREFIX + encodeBase91(emptyGroupPayload)
        val summary = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(emptyGroupText)).summary
        assertTrue(summary.isPlayable)
        assertTrue(summary.durationSeconds > 0.0 && summary.durationSeconds.isFinite())
        assertTrue(summary.waveformBars.all { it.isFinite() })
    }

    @Test
    fun `sub-second loop bit stays off until the listener turns it on`() {
        val payload = byteArrayOf(0x44, 0x50, 0x81.toByte(), 60, 81, 1, 0x08)
        val text = MeshSeqCodec.TEXT_PREFIX + encodeBase91(payload)
        val summary = assertIs<MeshSeqCodec.PastedParse.Decoded>(MeshSeqCodec.parsePasted(text)).summary
        assertTrue(summary.durationSeconds < MIN_LOOP_SECONDS)
        assertFalse(summary.loopByDefault)
        assertTrue(summary.isPlayable)

        val oneSecondPayload = byteArrayOf(0x44, 20, 0x81.toByte(), 60, 81, 1, 0x0B)
        val oneSecondText = MeshSeqCodec.TEXT_PREFIX + encodeBase91(oneSecondPayload)
        val oneSecondSummary = assertIs<MeshSeqCodec.PastedParse.Decoded>(
            MeshSeqCodec.parsePasted(oneSecondText),
        ).summary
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
        val restOnly = MeshSeqCodec.TEXT_PREFIX + encodeBase91(restOnlyPayload)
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
        val tailRestText = MeshSeqCodec.TEXT_PREFIX + encodeBase91(noteThenRestPayload)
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
        val text = MeshSeqCodec.TEXT_PREFIX + encodeBase91(payload)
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
        val text = MeshSeqCodec.TEXT_PREFIX + encodeBase91(payload)
        val summary = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(text)).summary
        val bars = summary.waveformBars
        assertEquals(MeshSeqSummary.WAVEFORM_BAR_COUNT, bars.size)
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
    fun `extension 10 summarizes valid blocks and rejects duplicate or invalid patterns`() {
        val payload = byteArrayOf(
            0x44, 0x50, 0x13,
            60, 80, 2, 0x05, 0x0D,
            64, 80, 2, 0x0D, 0x0D,
            10, 5, 1, 35, 0, 50, 0x99.toByte(),
            6, 2, 0x03, 0x00,
        )
        val text = MeshSeqCodec.TEXT_PREFIX + encodeBase91(payload)
        val summary = assertIs<MeshSeqContent.Sequence>(MeshSeqCodec.content(text)).summary
        assertEquals(MeshSeqSummary.WAVEFORM_BAR_COUNT, summary.waveformBars.size)
        assertTrue((summary.waveformBars.firstOrNull() ?: 0f) > 0f)

        val repeated = byteArrayOf(0x44, 0x50, 0x11, 60, 81, 1, 0x08, 10, 0, 10, 2, 0, 35)
        assertFailsWith<MeshSeqCodecException.Damaged> {
            MeshSeqCodec.validatedRawPayload(fromText = MeshSeqCodec.TEXT_PREFIX + encodeBase91(repeated))
        }

        val tooManyPatterns = hexToBytes("446e1d0e3c51062b43542b436407010110045515010108")
        assertFailsWith<MeshSeqCodecException.Damaged> {
            MeshSeqCodec.validatedRawPayload(fromText = MeshSeqCodec.TEXT_PREFIX + encodeBase91(tooManyPatterns))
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
        val mangledSummary = assertIs<MeshSeqCodec.PastedParse.Decoded>(
            MeshSeqCodec.parsePasted(assertNotNull(mangled.text)),
        ).summary
        assertEquals(mangled.expect.bpm, mangledSummary.bpm)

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

        assertEquals("", cleanMeshSeqName("\uFEFF\u200E\u001F  "))
        val longDirty = "  \u202EAlice   " + "B".repeat(40) + "\u00A0"
        val cleanedName = cleanMeshSeqName(longDirty)
        assertEquals(32, cleanedName.codePointCount(0, cleanedName.length))
        assertTrue(cleanedName.startsWith("Alice B"))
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
    fun `MeshSeqSynth prepare aborts when cancel token is cancelled`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val activeToken = FfiCancelToken()
        try {
            val plan = assertNotNull(MeshSeqSynth.prepare(ringtone, cancel = activeToken))
            try {
                assertTrue(plan.isPlayable)
            } finally {
                plan.close()
            }
        } finally {
            activeToken.close()
        }

        val cancelledToken = FfiCancelToken()
        try {
            cancelledToken.cancel()
            assertNull(MeshSeqSynth.prepare(ringtone, cancel = cancelledToken))
        } finally {
            cancelledToken.close()
        }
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

    private fun resolveVectorText(vector: VectorCase): String {
        val text = vector.text
        if (text != null) {
            val cleaned = cleanMeshSeqText(text)
            assertTrue(cleaned.startsWith(MeshSeqCodec.TEXT_PREFIX), vector.name)
            return cleaned
        }
        val hex = vector.hex ?: error("Vector ${vector.name} had neither text nor hex")
        return MeshSeqCodec.TEXT_PREFIX + encodeBase91(hexToBytes(hex))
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
        val bpm: Int? = null,
        @SerialName("length_steps")
        val lengthSteps: Int? = null,
        val message: String? = null,
    )

    private companion object {
        const val MIN_LOOP_SECONDS = 1.0
    }
}
