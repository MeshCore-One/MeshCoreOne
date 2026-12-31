package one.meshcore.meshcore

import androidx.compose.runtime.Immutable

@Immutable
class ImmutableBytes private constructor(private val bytes: ByteArray) {
    val size: Int
        get() = bytes.size

    fun isEmpty(): Boolean = bytes.isEmpty()

    fun isNotEmpty(): Boolean = bytes.isNotEmpty()

    operator fun get(index: Int): Byte = bytes[index]

    fun toByteArray(): ByteArray = bytes.copyOf()

    fun copyOf(newSize: Int): ByteArray = bytes.copyOf(newSize)

    fun contentEquals(other: ByteArray?): Boolean = other != null && bytes.contentEquals(other)

    fun contentEquals(other: ImmutableBytes?): Boolean = other != null && bytes.contentEquals(other.bytes)

    fun startsWith(prefix: ByteArray): Boolean {
        if (prefix.size > bytes.size) return false
        for (i in prefix.indices) {
            if (bytes[i] != prefix[i]) return false
        }
        return true
    }

    fun toHexString(uppercase: Boolean = false): String {
        val alphabet = if (uppercase) HEX_UPPER else HEX_LOWER
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and BYTE_MASK
            chars[i * 2] = alphabet[v ushr HIGH_NIBBLE_SHIFT]
            chars[i * 2 + 1] = alphabet[v and LOW_NIBBLE_MASK]
        }
        return String(chars)
    }

    fun toUppercaseHex(): String = toHexString(uppercase = true)

    override fun equals(other: Any?): Boolean =
        this === other || (other is ImmutableBytes && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = "ImmutableBytes(${toHexString()})"

    companion object {
        val EMPTY: ImmutableBytes = ImmutableBytes(ByteArray(0))
        private const val HEX_LOWER = "0123456789abcdef"
        private const val HEX_UPPER = "0123456789ABCDEF"
        private const val BYTE_MASK = 0xFF
        private const val HIGH_NIBBLE_SHIFT = 4
        private const val LOW_NIBBLE_MASK = 0x0F

        fun of(bytes: ByteArray): ImmutableBytes = if (bytes.isEmpty()) EMPTY else ImmutableBytes(bytes.copyOf())

        fun ofOrNull(bytes: ByteArray?): ImmutableBytes? = bytes?.let(::of)
    }
}

fun ByteArray.toImmutableBytes(): ImmutableBytes = ImmutableBytes.of(this)

fun ByteArray?.toImmutableBytesOrNull(): ImmutableBytes? = ImmutableBytes.ofOrNull(this)
