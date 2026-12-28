package one.meshcore.meshseq

import uniffi.mc1_codecs.MeshSeqPastedSummary
import uniffi.mc1_codecs.MeshSeqSummaryRecord
import uniffi.mc1_ffi.cleanMeshSeqText
import uniffi.mc1_ffi.encodeBase91
import uniffi.mc1_ffi.extractMeshSeqTitle
import uniffi.mc1_ffi.fastMeshSeqDisplaySummary
import uniffi.mc1_ffi.meshSeqRawPayload
import uniffi.mc1_ffi.parseMeshSeqChat
import uniffi.mc1_ffi.parseMeshSeqPasted
import uniffi.mc1_ffi.trimMeshSeqTextEdges
import uniffi.mc1_ffi.validateMeshSeqPayload
import java.nio.ByteBuffer
import java.nio.ByteOrder

sealed class MeshSeqCodecException(message: String) : Exception(message) {
    data object Unsupported : MeshSeqCodecException("Unsupported MeshSeq format")

    data object Damaged : MeshSeqCodecException("Damaged MeshSeq payload")
}

object MeshSeqCodec {
    const val TEXT_PREFIX = "sq1:"
    const val FORMAT_BYTE: Int = 0x44
    const val MAXIMUM_INSPECTABLE_BODY_CHARS = 240

    internal sealed interface PastedParse {
        data class Decoded(val canonicalText: String, val rawPayload: ByteArray, val summary: MeshSeqSummary) :
            PastedParse

        data class Oversized(val cleanedBodyCount: Int) : PastedParse
    }

    fun cleanText(text: String): String = cleanMeshSeqText(text)

    fun isMeshSeqText(text: String): Boolean = parsePasted(text) is PastedParse.Decoded

    fun content(text: String): MeshSeqContent? {
        val parsed = parseChatMessage(text) ?: return null
        if (!parsed.isPureSequenceMessage || parsed.matches.size != 1) return null
        return MeshSeqContent.Sequence(parsed.matches[0].makeSummary())
    }

    fun extractTitleMessage(text: String): String? {
        if (!text.contains(TEXT_PREFIX)) return null
        val rawPayload = try {
            rawPayload(fromText = text)
        } catch (_: MeshSeqCodecException) {
            return null
        }
        return extractMeshSeqTitle(rawPayload)
    }

    fun canonicalText(fromText: String): String {
        val raw = validatedRawPayload(fromText = fromText)
        return TEXT_PREFIX + encodeBase91(raw)
    }

    fun unicastDraftCanSend(text: String, maxBytes: Int): Boolean? = when (val parsed = parsePasted(text)) {
        null -> null
        is PastedParse.Oversized -> false
        is PastedParse.Decoded -> parsed.canonicalText.encodeToByteArray().size <= maxBytes
    }

    fun canonicalPastedText(text: String): String? = (parsePasted(text) as? PastedParse.Decoded)?.canonicalText

    fun parseChannelSequence(text: String): Pair<String, ByteArray>? =
        (parsePasted(text) as? PastedParse.Decoded)?.let { it.canonicalText to it.rawPayload }

    fun rawPayload(fromText: String): ByteArray = strictPastedRawPayload(fromText)

    fun decodeSong(fromText: String): MeshSeqSong {
        val raw = strictPastedRawPayload(fromText)
        return MeshSeqV4Decoder.decode(payload = raw)
    }

    fun decodeSong(fromPayload: ByteArray): MeshSeqSong = MeshSeqV4Decoder.decode(payload = fromPayload)

    fun validatedRawPayload(fromText: String): ByteArray {
        if (!fromText.contains(TEXT_PREFIX)) throw MeshSeqCodecException.Damaged
        return try {
            validateMeshSeqPayload(fromText)
        } catch (error: uniffi.mc1_codecs.MeshSeqCodecException) {
            throw mapCodecError(error)
        }
    }

    fun findSequences(inText: String): List<MeshSeqTokenMatch> = parseChatMessage(inText)?.matches.orEmpty()

    fun fastDisplaySummaryText(forText: String, fallbackTitle: String): String? {
        if (!forText.contains(TEXT_PREFIX)) return null
        return fastMeshSeqDisplaySummary(forText, fallbackTitle)
    }

    fun parseChatMessage(text: String): MeshSeqChatMessageParse? {
        if (!text.contains(TEXT_PREFIX)) return null
        val parsed = parseMeshSeqChat(text) ?: return null
        val matches = parsed.matches.map { match ->
            MeshSeqTokenMatch(
                range = match.startUtf16.toInt() until match.endUtf16.toInt(),
                canonicalText = match.canonicalText,
                rawPayload = match.rawPayload,
                summary = makeSummary(match.summary),
            )
        }
        if (matches.isEmpty()) return null
        return MeshSeqChatMessageParse(matches = matches, proseText = parsed.proseText)
    }

    fun parsedSequenceMessage(text: String): ParsedMeshSeqMessage? = parseChatMessage(text)?.makeParsedMessage()

    fun proseExcludingSequences(fromText: String): String {
        if (!fromText.contains(TEXT_PREFIX)) return fromText
        return parseMeshSeqChat(fromText)?.proseText ?: fromText
    }

    fun displaySummaryText(forText: String, parsed: MeshSeqChatMessageParse? = null, fallbackTitle: String): String {
        if (parsed != null) {
            return formatDisplaySummaryText(forText = forText, parsed = parsed, fallbackTitle = fallbackTitle)
        }
        return fastDisplaySummaryText(forText = forText, fallbackTitle = fallbackTitle) ?: forText
    }

    private fun formatDisplaySummaryText(
        forText: String,
        parsed: MeshSeqChatMessageParse,
        fallbackTitle: String,
    ): String {
        if (parsed.isPureSequenceMessage && parsed.matches.size == 1) {
            val title = trimmedTitle(parsed.matches[0])
            return if (title != null) "♪ $title" else fallbackTitle
        }
        val output = StringBuilder(forText.length)
        var cursor = 0
        for (match in parsed.matches) {
            output.append(forText, cursor, match.range.first)
            val title = trimmedTitle(match)
            when {
                title != null -> output.append("♪ ").append(title)
                fallbackTitle.isNotEmpty() -> {
                    output.append(if (fallbackTitle == "♪") "♪" else "♪ $fallbackTitle")
                }
                else -> output.append('♪')
            }
            cursor = match.range.last + 1
        }
        output.append(forText, cursor, forText.length)
        return trimMeshSeqTextEdges(output.toString())
    }

    internal fun parsePasted(text: String): PastedParse? {
        if (!text.contains(TEXT_PREFIX)) return null
        return when (val pasted = parseMeshSeqPasted(text, MAXIMUM_INSPECTABLE_BODY_CHARS.toUInt())) {
            null -> null
            is MeshSeqPastedSummary.Oversized -> PastedParse.Oversized(pasted.cleanedBodyBytes.toInt())
            is MeshSeqPastedSummary.Valid -> PastedParse.Decoded(
                canonicalText = pasted.canonicalText,
                rawPayload = pasted.rawPayload,
                summary = makeSummary(pasted.summary),
            )
        }
    }

    internal fun makeSummary(record: MeshSeqSummaryRecord): MeshSeqSummary = MeshSeqSummary(
        canonicalText = record.canonicalText,
        payloadByteCount = record.payloadByteCount.toInt(),
        durationSeconds = record.durationSeconds,
        isPlayable = record.isPlayable,
        bpm = record.bpm.toInt(),
        meterLabel = record.meterLabel,
        voiceCount = record.voiceCount.toInt(),
        hasDrums = record.hasDrums,
        loopByDefault = record.loopByDefault,
        message = record.message,
        waveformBars = decodeWaveformBars(record.waveformBarsF32Le),
    )

    internal fun mapCodecError(error: uniffi.mc1_codecs.MeshSeqCodecException): MeshSeqCodecException = when (error) {
        is uniffi.mc1_codecs.MeshSeqCodecException.Unsupported -> MeshSeqCodecException.Unsupported
        is uniffi.mc1_codecs.MeshSeqCodecException.Damaged -> MeshSeqCodecException.Damaged
    }

    private fun decodeWaveformBars(data: ByteArray): List<Float> {
        val count = data.size / Float.SIZE_BYTES
        if (count <= 0) return emptyList()
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        return List(count) { buffer.float }
    }

    private fun trimmedTitle(match: MeshSeqTokenMatch): String? {
        val raw = match.summary.message?.trim() ?: return null
        return raw.ifEmpty { null }
    }

    private fun strictPastedRawPayload(fromText: String): ByteArray {
        if (!fromText.contains(TEXT_PREFIX)) throw MeshSeqCodecException.Damaged
        return meshSeqRawPayload(fromText) ?: throw MeshSeqCodecException.Damaged
    }
}
