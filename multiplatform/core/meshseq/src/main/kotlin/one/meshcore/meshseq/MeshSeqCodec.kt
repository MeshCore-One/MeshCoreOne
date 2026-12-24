package one.meshcore.meshseq

import uniffi.mc1_codecs.MeshSeqPastedBody
import uniffi.mc1_ffi.cleanMeshSeqText
import uniffi.mc1_ffi.encodeBase91
import uniffi.mc1_ffi.parseMeshSeqChat
import uniffi.mc1_ffi.parseMeshSeqPasted
import uniffi.mc1_ffi.trimMeshSeqTextEdges

sealed class MeshSeqCodecException(message: String) : Exception(message) {
    data object Unsupported : MeshSeqCodecException("Unsupported MeshSeq format")

    data object Damaged : MeshSeqCodecException("Damaged MeshSeq payload")
}

object MeshSeqCodec {
    const val TEXT_PREFIX = "sq1:"
    const val FORMAT_BYTE: Int = 0x44
    const val MAXIMUM_INSPECTABLE_BODY_CHARS = 240

    internal sealed interface PastedParse {
        data class Decoded(val canonicalText: String, val rawPayload: ByteArray, val song: MeshSeqSong) : PastedParse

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
        val rawPayload = try {
            rawPayload(fromText = text)
        } catch (_: MeshSeqCodecException) {
            return null
        }
        return MeshSeqV4Decoder.extractTitleMessage(rawPayload)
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
        val raw = strictPastedRawPayload(fromText)
        MeshSeqV4Decoder.decode(
            payload = raw,
            maxTotalExpandedEvents = MeshSeqV4Decoder.DEFAULT_SYNCHRONOUS_EVENT_CAP,
        )
        return raw
    }

    fun findSequences(inText: String): List<MeshSeqTokenMatch> = parseChatMessage(inText)?.matches.orEmpty()

    fun fastDisplaySummaryText(forText: String, fallbackTitle: String): String? {
        val parsed = parseMeshSeqChat(forText) ?: return null
        val items = parsed.spans.mapNotNull { span ->
            try {
                MeshSeqV4Decoder.parseHeader(span.rawPayload)
            } catch (_: MeshSeqCodecException) {
                return@mapNotNull null
            }
            val title = MeshSeqV4Decoder.extractTitleMessage(span.rawPayload)?.trim()?.ifEmpty { null }
            (span.startUtf16.toInt() until span.endUtf16.toInt()) to title
        }
        if (items.isEmpty()) return null
        if (parsed.proseText.isEmpty() && items.size == 1) {
            val title = items[0].second
            return if (title != null) "♪ $title" else fallbackTitle
        }
        return formatSummaryReplacements(forText = forText, items = items, fallbackTitle = fallbackTitle)
    }

    fun parseChatMessage(text: String): MeshSeqChatMessageParse? {
        val parsed = parseMeshSeqChat(text) ?: return null
        val matches = parsed.spans.mapNotNull { span ->
            val song = decodeSynchronousSong(span.rawPayload) ?: return@mapNotNull null
            MeshSeqTokenMatch(
                range = span.startUtf16.toInt() until span.endUtf16.toInt(),
                canonicalText = span.canonicalText,
                rawPayload = span.rawPayload,
                song = song,
            )
        }
        if (matches.isEmpty()) return null
        return MeshSeqChatMessageParse(matches = matches, proseText = parsed.proseText)
    }

    fun parsedSequenceMessage(text: String): ParsedMeshSeqMessage? = parseChatMessage(text)?.makeParsedMessage()

    fun proseExcludingSequences(fromText: String): String = parseMeshSeqChat(fromText)?.proseText ?: fromText

    fun displaySummaryText(forText: String, parsed: MeshSeqChatMessageParse? = null, fallbackTitle: String): String {
        val resolved = parsed ?: parseChatMessage(forText) ?: return forText
        if (resolved.isPureSequenceMessage && resolved.matches.size == 1) {
            val title = trimmedTitle(resolved.matches[0])
            return if (title != null) "♪ $title" else fallbackTitle
        }
        return formatSummaryReplacements(
            forText = forText,
            items = resolved.matches.map { it.range to trimmedTitle(it) },
            fallbackTitle = fallbackTitle,
        )
    }

    private fun formatSummaryReplacements(
        forText: String,
        items: List<Pair<IntRange, String?>>,
        fallbackTitle: String,
    ): String {
        val output = StringBuilder(forText.length)
        var cursor = 0
        for ((range, title) in items) {
            output.append(forText, cursor, range.first)
            when {
                title != null -> output.append("♪ ").append(title)
                fallbackTitle.isNotEmpty() -> {
                    output.append(if (fallbackTitle == "♪") "♪" else "♪ $fallbackTitle")
                }
                else -> output.append('♪')
            }
            cursor = range.last + 1
        }
        output.append(forText, cursor, forText.length)
        return trimMeshSeqTextEdges(output.toString())
    }

    internal fun parsePasted(text: String): PastedParse? {
        if (!text.contains(TEXT_PREFIX)) return null
        return when (val pasted = parseMeshSeqPasted(text, MAXIMUM_INSPECTABLE_BODY_CHARS.toUInt())) {
            null -> null
            is MeshSeqPastedBody.Oversized -> PastedParse.Oversized(pasted.cleanedBodyBytes.toInt())
            is MeshSeqPastedBody.Valid -> {
                val song = decodeSynchronousSong(pasted.rawPayload) ?: return null
                PastedParse.Decoded(
                    canonicalText = pasted.canonicalText,
                    rawPayload = pasted.rawPayload,
                    song = song,
                )
            }
        }
    }

    internal fun decodeSynchronousSong(rawPayload: ByteArray): MeshSeqSong? = try {
        MeshSeqV4Decoder.decode(
            payload = rawPayload,
            maxTotalExpandedEvents = MeshSeqV4Decoder.DEFAULT_SYNCHRONOUS_EVENT_CAP,
        )
    } catch (_: MeshSeqCodecException) {
        null
    } catch (_: MeshSeqV4Decoder.ExceededTotalEventCapException) {
        null
    }

    private fun trimmedTitle(match: MeshSeqTokenMatch): String? {
        val raw = match.song.message?.trim() ?: return null
        return raw.ifEmpty { null }
    }

    private fun strictPastedRawPayload(fromText: String): ByteArray =
        when (val body = parseMeshSeqPasted(fromText, null)) {
            is MeshSeqPastedBody.Valid -> body.rawPayload
            is MeshSeqPastedBody.Oversized, null -> throw MeshSeqCodecException.Damaged
        }
}
