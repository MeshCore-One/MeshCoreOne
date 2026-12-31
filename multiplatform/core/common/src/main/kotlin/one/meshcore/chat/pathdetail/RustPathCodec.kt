package one.meshcore.chat.pathdetail

import uniffi.mc1_ffi.extractChannelMessageOriginalFields
import uniffi.mc1_ffi.maxHopsForHashSize
import uniffi.mc1_ffi.parseChannelMessage
import uniffi.mc1_ffi.decodePathLen as ffiDecodePathLen
import uniffi.mc1_ffi.encodePathLen as ffiEncodePathLen
import uniffi.mc1_ffi.pathHashMode as ffiPathHashMode
import uniffi.mc1_ffi.pathHopChunks as ffiPathHopChunks
import uniffi.mc1_ffi.pathHops as ffiPathHops
import uniffi.mc1_ffi.tryEncodePathLen as ffiTryEncodePathLen
import uniffi.mc1_ffi.validatePathLen as ffiValidatePathLen

data class ChannelMessageParts(val senderName: String, val messageText: String)

data class ChannelMessageOriginalFields(val sender: String?, val body: String)

object ChannelMessageFormat {
    fun parse(text: String): ChannelMessageParts? = parseChannelMessage(text)?.let {
        ChannelMessageParts(senderName = it.senderName, messageText = it.messageText)
    }

    fun originalFields(text: String): ChannelMessageOriginalFields = extractChannelMessageOriginalFields(text).let {
        ChannelMessageOriginalFields(sender = it.sender, body = it.body)
    }
}

object PathEncoding {
    const val MAX_PATH_HASH_MODE: Int = 2
    const val MAX_HOP_COUNT: Int = 63
    const val MAX_PATH_BYTES: Int = 64
    const val RESERVED_HASH_MODE: Int = 3

    fun maxHops(forHashSize: Int): Int? {
        if (forHashSize !in 0..UByte.MAX_VALUE.toInt()) return null
        return maxHopsForHashSize(forHashSize.toUByte())?.toInt()
    }

    fun decodePathLen(encoded: Int): PathLenDecoded? = ffiDecodePathLen(encoded.toUByte().toUInt())?.let {
        PathLenDecoded(
            hashSize = it.hashSize.toInt(),
            hopCount = it.hopCount.toInt(),
            byteLength = it.byteLength.toInt(),
        )
    }

    fun validatePathLen(hashSize: Int, hopCount: Int): PathLenDecoded {
        val decoded = ffiValidatePathLen(
            hashSize = hashSize.coerceIn(0, UByte.MAX_VALUE.toInt()).toUByte(),
            hopCount = hopCount.coerceAtLeast(0).toUInt(),
        )
        return PathLenDecoded(
            hashSize = decoded.hashSize.toInt(),
            hopCount = decoded.hopCount.toInt(),
            byteLength = decoded.byteLength.toInt(),
        )
    }

    fun tryEncodePathLen(hashSize: Int, hopCount: Int): Int = ffiTryEncodePathLen(
        hashSize = hashSize.coerceIn(0, UByte.MAX_VALUE.toInt()).toUByte(),
        hopCount = hopCount.coerceAtLeast(0).toUInt(),
    ).toInt()

    fun encodePathLen(hashSize: Int, hopCount: Int): Int = requireNotNull(
        ffiEncodePathLen(
            hashSize = hashSize.coerceIn(0, UByte.MAX_VALUE.toInt()).toUByte(),
            hopCount = hopCount.coerceAtLeast(0).toUInt(),
        ),
    ) { "hashSize must be 1, 2, or 3" }.toInt()

    fun pathHashMode(encoded: Int): Int = ffiPathHashMode(encoded.toUByte().toUInt()).toInt()

    fun pathHops(bytes: ByteArray, hashSize: Int): List<PathHop> {
        if (hashSize !in 0..UByte.MAX_VALUE.toInt()) return emptyList()
        return ffiPathHops(bytes = bytes, hashSize = hashSize.toUByte()).map {
            PathHop(raw = it.raw, hex = it.hex)
        }
    }

    fun pathHopChunks(bytes: ByteArray, hashSize: Int): List<ByteArray> {
        if (hashSize !in 0..UByte.MAX_VALUE.toInt()) return emptyList()
        return ffiPathHopChunks(bytes = bytes, hashSize = hashSize.toUByte())
    }
}

data class PathLenDecoded(val hashSize: Int, val hopCount: Int, val byteLength: Int)

class PathHop(val raw: ByteArray, val hex: String) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is PathHop && raw.contentEquals(other.raw) && hex == other.hex)

    override fun hashCode(): Int = 31 * raw.contentHashCode() + hex.hashCode()

    override fun toString(): String = "PathHop($hex)"
}
