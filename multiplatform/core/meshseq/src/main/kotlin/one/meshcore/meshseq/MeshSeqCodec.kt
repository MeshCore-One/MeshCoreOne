package one.meshcore.meshseq

import uniffi.mc1_codecs.MeshSeqPastedBody
import uniffi.mc1_codecs.MeshSeqSummaryRecord
import uniffi.mc1_ffi.cleanMeshSeqName
import uniffi.mc1_ffi.cleanMeshSeqText
import uniffi.mc1_ffi.encodeBase91
import uniffi.mc1_ffi.fastMeshSeqDisplaySummary
import uniffi.mc1_ffi.fastMeshSeqSummaryBytes
import uniffi.mc1_ffi.inspectMeshSeqPasted
import uniffi.mc1_ffi.parseMeshSeqBytes
import uniffi.mc1_ffi.parseMeshSeqChat
import uniffi.mc1_ffi.proseExcludingMeshSeq
import java.nio.ByteBuffer
import java.nio.ByteOrder

sealed class MeshSeqCodecException(message: String) : Exception(message) {
    data object Damaged : MeshSeqCodecException("Damaged MeshSeq payload")
}

object MeshSeqCodec {
    const val TEXT_PREFIX = "sq1:"
    const val FORMAT_BYTE: Int = 0x44
    const val MAXIMUM_INSPECTABLE_BODY_CHARS = 240

    internal sealed interface PastedInspection {
        data class Valid(val canonicalText: String, val rawPayload: ByteArray) : PastedInspection {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is Valid) return false
                return canonicalText == other.canonicalText && rawPayload.contentEquals(other.rawPayload)
            }

            override fun hashCode(): Int = 31 * canonicalText.hashCode() + rawPayload.contentHashCode()
        }

        data class Oversized(val cleanedBodyBytes: Int) : PastedInspection
    }

    fun cleanText(text: String): String = cleanMeshSeqText(text)

    fun cleanName(name: String): String = cleanMeshSeqName(name)

    fun encode(rawPayload: ByteArray): String = TEXT_PREFIX + encodeBase91(rawPayload)

    fun isMeshSeqText(text: String): Boolean = inspectPasted(text) is PastedInspection.Valid

    fun content(text: String): MeshSeqContent? {
        val parsed = parseChatMessage(text) ?: return null
        if (!parsed.isPureSequenceMessage || parsed.matches.size != 1) return null
        return MeshSeqContent.Sequence(parsed.matches[0].summary)
    }

    fun parseBytes(bytes: ByteArray): MeshSeqSummary? =
        parseMeshSeqBytes(bytes)?.let { makeSummary(it, rawPayload = bytes.copyOf()) }

    fun content(bytes: ByteArray): MeshSeqContent? = parseBytes(bytes)?.let { MeshSeqContent.Sequence(it) }

    fun fastDisplaySummaryBytes(bytes: ByteArray, fallbackTitle: String): String? =
        fastMeshSeqSummaryBytes(bytes, fallbackTitle)

    fun unicastDraftCanSend(text: String, maxBytes: Int): Boolean? = when (val inspected = inspectPasted(text)) {
        null -> null
        is PastedInspection.Oversized -> false
        is PastedInspection.Valid -> inspected.canonicalText.encodeToByteArray().size <= maxBytes
    }

    fun canonicalPastedText(text: String): String? = (inspectPasted(text) as? PastedInspection.Valid)?.canonicalText

    fun findSequences(inText: String): List<MeshSeqTokenMatch> = parseChatMessage(inText)?.matches.orEmpty()

    fun fastDisplaySummaryText(forText: String, fallbackTitle: String): String? {
        if (!forText.contains(TEXT_PREFIX)) return null
        return fastMeshSeqDisplaySummary(forText, fallbackTitle)
    }

    fun parseChatMessage(text: String): MeshSeqChatMessageParse? {
        if (!text.contains(TEXT_PREFIX)) return null
        val parsed = parseMeshSeqChat(text) ?: return null
        val matches = parsed.matches.map { match ->
            val rawCopy = match.rawPayload.copyOf()
            MeshSeqTokenMatch(
                range = match.startUtf16.toInt() until match.endUtf16.toInt(),
                canonicalText = match.canonicalText,
                rawPayload = rawCopy,
                summary = makeSummary(match.summary, rawPayload = rawCopy.copyOf()),
            )
        }
        if (matches.isEmpty()) return null
        return MeshSeqChatMessageParse(matches = matches, proseText = parsed.proseText)
    }

    fun parsedSequenceMessage(text: String): ParsedMeshSeqMessage? = parseChatMessage(text)?.makeParsedMessage()

    fun proseExcludingSequences(fromText: String): String {
        if (!fromText.contains(TEXT_PREFIX)) return fromText
        return proseExcludingMeshSeq(fromText)
    }

    fun displaySummaryText(forText: String, fallbackTitle: String): String =
        fastDisplaySummaryText(forText = forText, fallbackTitle = fallbackTitle) ?: forText

    internal fun inspectPasted(text: String): PastedInspection? {
        if (!text.contains(TEXT_PREFIX)) return null
        return when (val pasted = inspectMeshSeqPasted(text, MAXIMUM_INSPECTABLE_BODY_CHARS.toUInt())) {
            null -> null
            is MeshSeqPastedBody.Oversized -> PastedInspection.Oversized(pasted.cleanedBodyBytes.toInt())
            is MeshSeqPastedBody.Valid -> PastedInspection.Valid(
                canonicalText = pasted.canonicalText,
                rawPayload = pasted.rawPayload,
            )
        }
    }

    internal fun makeSummary(record: MeshSeqSummaryRecord, rawPayload: ByteArray? = null): MeshSeqSummary =
        MeshSeqSummary(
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
            rawPayload = rawPayload,
        )

    private fun decodeWaveformBars(data: ByteArray): List<Float> {
        val count = data.size / Float.SIZE_BYTES
        if (count <= 0) return emptyList()
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        return List(count) { buffer.float }
    }
}
