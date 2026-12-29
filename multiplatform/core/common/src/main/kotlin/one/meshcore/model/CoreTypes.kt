package one.meshcore.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.jvm.JvmInline
import kotlin.math.min
import kotlin.uuid.ExperimentalUuidApi

private val SPACED_UPPERCASE_HEX_FORMAT = HexFormat {
    upperCase = true
    bytes { byteSeparator = " " }
}

fun ByteArray.prefixBytes(count: Int): ByteArray = copyOfRange(0, min(count, size))

fun ByteArray.prefixHex(byteCount: Int): String = prefixBytes(byteCount).toUppercaseHex()

fun ByteArray.toUppercaseHex(): String = toHexString(HexFormat.UpperCase)

fun ByteArray.toLowercaseHex(): String = toHexString(HexFormat.Default)

fun ByteArray.toSpacedUppercaseHex(): String = toHexString(SPACED_UPPERCASE_HEX_FORMAT)

fun ByteArray.startsWithPrefix(prefix: ByteArray): Boolean {
    if (prefix.size > size) return false
    for (index in prefix.indices) if (this[index] != prefix[index]) return false
    return true
}

fun decodeAsciiHex(hex: String): ByteArray? {
    if (hex.length % HEX_CHARS_PER_BYTE != 0) return null
    return runCatching { hex.hexToByteArray() }.getOrNull()
}

fun decodeHex(hex: String): ByteArray? =
    decodeAsciiHex(hex) ?: if (hex.length % HEX_CHARS_PER_BYTE == 0) decodeUnicodeDigitHex(hex) else null

private fun decodeUnicodeDigitHex(hex: String): ByteArray? {
    val out = ByteArray(hex.length / HEX_CHARS_PER_BYTE)
    for (i in out.indices) {
        val hi = hex[i * HEX_CHARS_PER_BYTE].digitToIntOrNull(HEX_RADIX) ?: return null
        val lo = hex[i * HEX_CHARS_PER_BYTE + 1].digitToIntOrNull(HEX_RADIX) ?: return null
        out[i] = ((hi shl HIGH_NIBBLE_SHIFT) or lo).toByte()
    }
    return out
}

private const val HEX_RADIX = 16
private const val HIGH_NIBBLE_SHIFT = 4
private const val HEX_CHARS_PER_BYTE = 2

sealed interface ChannelFloodScope {
    data object Inherit : ChannelFloodScope

    data object AllRegions : ChannelFloodScope

    data class Region(val name: String) : ChannelFloodScope
}

// Mode strings are the backup wire format; do not rename.
// A specific mode with a null or empty region recomposes to Inherit.
object ChannelFloodScopeStorage {
    const val MODE_INHERIT = "inherit"
    const val MODE_ALL_REGIONS = "allRegions"
    const val MODE_SPECIFIC = "specific"

    fun recompose(modeRawValue: String, regionName: String?): ChannelFloodScope = when (modeRawValue) {
        MODE_ALL_REGIONS -> ChannelFloodScope.AllRegions
        MODE_SPECIFIC ->
            regionName
                ?.takeIf { it.isNotEmpty() }
                ?.let { ChannelFloodScope.Region(it) }
                ?: ChannelFloodScope.Inherit
        else -> ChannelFloodScope.Inherit
    }

    fun decompose(scope: ChannelFloodScope): Pair<String, String?> = when (scope) {
        ChannelFloodScope.Inherit -> MODE_INHERIT to null
        ChannelFloodScope.AllRegions -> MODE_ALL_REGIONS to null
        is ChannelFloodScope.Region -> MODE_SPECIFIC to scope.name
    }
}

@OptIn(ExperimentalEncodingApi::class)
object Base64ByteArraySerializer : KSerializer<ByteArray> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("Base64ByteArray", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: ByteArray) = encoder.encodeString(Base64.encode(value))

    override fun deserialize(decoder: Decoder): ByteArray = Base64.decode(decoder.decodeString())
}

abstract class IntEnumSerializer<T : Enum<T>>(
    serialName: String,
    private val fromRaw: (Int) -> T?,
    private val toRaw: (T) -> Int,
) : KSerializer<T> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor(serialName, PrimitiveKind.INT)

    override fun serialize(encoder: Encoder, value: T) = encoder.encodeInt(toRaw(value))

    override fun deserialize(decoder: Decoder): T {
        val raw = decoder.decodeInt()
        return fromRaw(raw) ?: throw SerializationException("Unknown $descriptor raw value: $raw")
    }
}

@Serializable(with = UuidSerializer::class)
@JvmInline
value class Uuid private constructor(val value: String) {
    companion object {
        operator fun invoke(raw: String): Uuid = normalized(raw)

        @OptIn(ExperimentalUuidApi::class)
        fun normalized(raw: String): Uuid = Uuid(kotlin.uuid.Uuid.parse(raw).toString().uppercase())

        @OptIn(ExperimentalUuidApi::class)
        fun parseOrNull(raw: String): Uuid? = runCatching { normalized(raw) }.getOrNull()

        @OptIn(ExperimentalUuidApi::class)
        fun fromBytes(bytes: ByteArray): Uuid = normalized(kotlin.uuid.Uuid.fromByteArray(bytes).toString())

        @OptIn(ExperimentalUuidApi::class)
        fun random(): Uuid = normalized(kotlin.uuid.Uuid.random().toString())
    }
}

object UuidSerializer : KSerializer<Uuid> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("Uuid", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: Uuid) = encoder.encodeString(value.value.uppercase())

    override fun deserialize(decoder: Decoder): Uuid {
        val raw = decoder.decodeString()
        return Uuid.parseOrNull(raw) ?: throw SerializationException("Invalid UUID: $raw")
    }
}
