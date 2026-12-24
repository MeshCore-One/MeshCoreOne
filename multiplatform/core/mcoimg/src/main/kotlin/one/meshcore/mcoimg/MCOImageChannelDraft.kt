package one.meshcore.mcoimg

import androidx.compose.runtime.Immutable
import one.meshcore.chat.ChatConstants
import uniffi.mc1_ffi.channelAppDataEnvelopeFramedLen
import uniffi.mc1_ffi.isBase91Text

@Immutable
sealed interface MCOImageChannelDraft {
    @Immutable
    data class Datagram(val content: MCOImageContent, val byteCount: Int, val maxBytes: Int) : MCOImageChannelDraft

    @Immutable
    data class GroupText(val content: MCOImageContent, val byteCount: Int, val maxBytes: Int) : MCOImageChannelDraft

    @Immutable
    data class Oversized(val byteCount: Int, val maxBytes: Int) : MCOImageChannelDraft

    @Immutable
    data class RequiresChannelDataFirmware(val content: MCOImageContent?) : MCOImageChannelDraft

    data object Damaged : MCOImageChannelDraft

    data object Unsupported : MCOImageChannelDraft

    val previewContent: MCOImageContent?
        get() = when (this) {
            is Datagram -> content
            is GroupText -> content
            is RequiresChannelDataFirmware -> content
            is Oversized, Damaged, Unsupported -> null
        }

    val isSendable: Boolean
        get() = when (this) {
            is Datagram -> byteCount <= maxBytes
            is GroupText -> byteCount <= maxBytes
            is Oversized, is RequiresChannelDataFirmware, Damaged, Unsupported -> false
        }

    val isOverLimit: Boolean
        get() = when (this) {
            is Datagram -> byteCount > maxBytes
            is GroupText -> byteCount > maxBytes
            is Oversized -> true
            is RequiresChannelDataFirmware, Damaged, Unsupported -> false
        }

    companion object {
        private const val V3_VERSION = 3
        private const val V4_VERSION = 4
        private const val MAXIMUM_INSPECTABLE_BODY_CHARS = 240
        private const val BASE91_PAIR_CHARS = 2
        private const val BASE91_MINIMUM_PAIR_BITS = 13
        private const val BITS_PER_BYTE = 8
        private const val V4_SUBTYPE_HEADER_BYTES = 1
        private const val TEXT_PREFIX_LENGTH = 2
        private const val MAXIMUM_VERSION_DIGITS = 2
        private const val VERSION_MASK = 0x0F

        private data class ParsedPrefix(val trimmed: String, val version: Int, val body: String)

        fun evaluate(text: String, senderNameByteCount: Int, supportsChannelData: Boolean?): MCOImageChannelDraft? {
            val parsed = parsePrefix(text) ?: return null
            if (parsed.version != V3_VERSION && parsed.version != V4_VERSION) return Unsupported

            val safeNameBytes = maxOf(0, senderNameByteCount)
            val bodyCharCount = parsed.body.encodeToByteArray().size
            if (bodyCharCount > MAXIMUM_INSPECTABLE_BODY_CHARS) {
                return evaluateOversized(
                    version = parsed.version,
                    trimmedUtf8Count = parsed.trimmed.encodeToByteArray().size,
                    bodyCharCount = bodyCharCount,
                    senderNameByteCount = safeNameBytes,
                    supportsChannelData = supportsChannelData,
                )
            }

            val decoded = try {
                decodeForChannel(version = parsed.version, trimmed = parsed.trimmed)
            } catch (_: MCOImageCodecException.Unsupported) {
                return Unsupported
            } catch (_: MCOImageCodecException) {
                return Damaged
            }

            if (parsed.version == V4_VERSION) {
                if (supportsChannelData == false) {
                    return RequiresChannelDataFirmware(content = decoded.first)
                }
                val wireBytes = channelAppDataEnvelopeFramedLen(
                    appPayloadLen = decoded.second.size.toUInt(),
                    senderNameLen = safeNameBytes.toUInt(),
                ).toInt()
                return Datagram(
                    content = decoded.first,
                    byteCount = wireBytes,
                    maxBytes = ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES,
                )
            }

            if (supportsChannelData == true && decoded.first is MCOImageContent.Raster) {
                val wrappedBody = MCOImageV4Codec.wrappingV3Body(decoded.second.copyOfRange(1, decoded.second.size))
                val wireBytes = channelAppDataEnvelopeFramedLen(
                    appPayloadLen = (V4_SUBTYPE_HEADER_BYTES + wrappedBody.size).toUInt(),
                    senderNameLen = safeNameBytes.toUInt(),
                ).toInt()
                return Datagram(
                    content = decoded.first,
                    byteCount = wireBytes,
                    maxBytes = ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES,
                )
            }

            return GroupText(
                content = decoded.first,
                byteCount = parsed.trimmed.encodeToByteArray().size,
                maxBytes = ChatConstants.maxChannelMessageLength(safeNameBytes),
            )
        }

        private fun parsePrefix(text: String): ParsedPrefix? {
            val trimmed = text.trim { it.isWhitespace() }
            if (!trimmed.startsWith("im")) return null
            val colon = trimmed.indexOf(':')
            if (colon < TEXT_PREFIX_LENGTH) return null
            val digits = trimmed.substring(TEXT_PREFIX_LENGTH, colon)
            if (digits.isEmpty() || digits.length > MAXIMUM_VERSION_DIGITS || !digits.all { it in '0'..'9' }) {
                return null
            }
            val version = digits.toIntOrNull()?.takeIf { it in 0..VERSION_MASK } ?: return null
            val body = trimmed.substring(colon + 1)
            if (!isBase91Text(body)) return null
            return ParsedPrefix(trimmed = trimmed, version = version, body = body)
        }

        private fun decodeForChannel(version: Int, trimmed: String): Pair<MCOImageContent, ByteArray> {
            if (version != V3_VERSION && version != V4_VERSION) throw MCOImageCodecException.Unsupported
            val payload = MCOImageCodec.appPayload(fromText = trimmed)
            val decodedBody = payload.copyOfRange(1, payload.size)
            val content = when (version) {
                V3_VERSION -> MCOImageContent.Raster(MCOImageV3Codec.decodeBody(decodedBody))
                V4_VERSION -> MCOImageContent.Document(MCOImageV4Codec.decodeBody(decodedBody))
                else -> throw MCOImageCodecException.Unsupported
            }
            return content to payload
        }

        private fun evaluateOversized(
            version: Int,
            trimmedUtf8Count: Int,
            bodyCharCount: Int,
            senderNameByteCount: Int,
            supportsChannelData: Boolean?,
        ): MCOImageChannelDraft {
            if (version == V4_VERSION && supportsChannelData == false) {
                return RequiresChannelDataFirmware(content = null)
            }
            if (version == V3_VERSION && supportsChannelData != true) {
                return Oversized(
                    byteCount = trimmedUtf8Count,
                    maxBytes = ChatConstants.maxChannelMessageLength(senderNameByteCount),
                )
            }
            val pairs = bodyCharCount / BASE91_PAIR_CHARS
            val bitsLong = pairs.toLong() * BASE91_MINIMUM_PAIR_BITS.toLong()
            val lowerBoundBytes = if (bitsLong > Int.MAX_VALUE.toLong()) {
                Int.MAX_VALUE
            } else {
                (bitsLong / BITS_PER_BYTE.toLong()).toInt()
            }
            val payloadLowerBound = if (version == V4_VERSION) {
                if (lowerBoundBytes == Int.MAX_VALUE) Int.MAX_VALUE else lowerBoundBytes + V4_SUBTYPE_HEADER_BYTES
            } else {
                lowerBoundBytes
            }
            val wireLowerBound = channelAppDataEnvelopeFramedLen(
                appPayloadLen = payloadLowerBound.toUInt(),
                senderNameLen = senderNameByteCount.toUInt(),
            ).toInt()
            return Oversized(
                byteCount = wireLowerBound,
                maxBytes = ChatConstants.MAXIMUM_CHANNEL_DATA_BYTES,
            )
        }
    }
}
