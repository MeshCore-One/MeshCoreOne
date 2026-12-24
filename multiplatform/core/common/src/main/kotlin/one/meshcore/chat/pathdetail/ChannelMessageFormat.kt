package one.meshcore.chat.pathdetail

import one.meshcore.model.toUppercaseHex

data class ChannelMessageParts(val senderName: String, val messageText: String)

object ChannelMessageFormat {
    fun parse(text: String): ChannelMessageParts? {
        val colonIndex = text.indexOf(':')
        if (colonIndex <= 0) return null
        val senderName = text.substring(0, colonIndex).trim()
        val body = text.substring(colonIndex + 1).trim()
        return ChannelMessageParts(senderName = senderName, messageText = body)
    }
}

object PathEncoding {
    const val MAX_PATH_HASH_MODE: Int = 2

    const val MAX_HOP_COUNT: Int = 63

    const val MAX_PATH_BYTES: Int = 64

    const val RESERVED_HASH_MODE: Int = 3

    private const val BYTE_MASK = 0xFF
    private const val HASH_MODE_SHIFT = 6
    private const val HOP_COUNT_MASK = 0x3F
    private const val MIN_HASH_SIZE = 1
    private const val MAX_HASH_SIZE = 3

    fun decodePathLen(encoded: Int): PathLenDecoded? {
        val byte = encoded and BYTE_MASK
        val mode = byte ushr HASH_MODE_SHIFT
        if (mode > MAX_PATH_HASH_MODE) return null
        val hashSize = mode + MIN_HASH_SIZE
        val hopCount = byte and HOP_COUNT_MASK
        val byteLength = hashSize * hopCount
        if (byteLength > MAX_PATH_BYTES) return null
        return PathLenDecoded(
            hashSize = hashSize,
            hopCount = hopCount,
            byteLength = byteLength,
        )
    }

    fun encodePathLen(hashSize: Int, hopCount: Int): Int {
        require(hashSize in MIN_HASH_SIZE..MAX_HASH_SIZE) { "hashSize must be 1, 2, or 3" }
        val hops = hopCount.coerceIn(0, MAX_HOP_COUNT)
        require(hashSize * hops <= MAX_PATH_BYTES) { "path length exceeds $MAX_PATH_BYTES bytes" }
        return ((hashSize - MIN_HASH_SIZE) shl HASH_MODE_SHIFT) or hops
    }

    fun pathHashMode(encoded: Int): Int {
        val mode = (encoded and BYTE_MASK) ushr HASH_MODE_SHIFT
        return if (mode > MAX_PATH_HASH_MODE) RESERVED_HASH_MODE else mode
    }

    fun pathHops(bytes: ByteArray, hashSize: Int): List<PathHop> =
        pathHopChunks(bytes, hashSize).map { chunk -> PathHop(raw = chunk, hex = chunk.toUppercaseHex()) }

    fun pathHopChunks(bytes: ByteArray, hashSize: Int): List<ByteArray> {
        if (hashSize <= 0) return emptyList()
        val chunks = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < bytes.size) {
            chunks += bytes.copyOfRange(offset, minOf(offset + hashSize, bytes.size))
            offset += hashSize
        }
        return chunks
    }
}

data class PathLenDecoded(val hashSize: Int, val hopCount: Int, val byteLength: Int)

class PathHop(val raw: ByteArray, val hex: String) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is PathHop && raw.contentEquals(other.raw) && hex == other.hex)

    override fun hashCode(): Int = 31 * raw.contentHashCode() + hex.hashCode()

    override fun toString(): String = "PathHop($hex)"
}
