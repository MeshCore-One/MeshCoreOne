package one.meshcore.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import one.meshcore.trace.RoutingHashWidth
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

@Immutable
sealed interface FloodScope {
    data object Inherit : FloodScope

    data object Unscoped : FloodScope

    data class Named(val name: String) : FloodScope
}

fun ChannelFloodScope.toFloodScope(): FloodScope = when (this) {
    ChannelFloodScope.Inherit -> FloodScope.Inherit
    ChannelFloodScope.AllRegions -> FloodScope.Unscoped
    is ChannelFloodScope.Region -> FloodScope.Named(name)
}

fun FloodScope.toChannelFloodScope(): ChannelFloodScope = when (this) {
    FloodScope.Inherit -> ChannelFloodScope.Inherit
    FloodScope.Unscoped -> ChannelFloodScope.AllRegions
    is FloodScope.Named -> ChannelFloodScope.Region(name)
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

@Immutable
enum class PresetLocationSource {
    LOCATION,
    MANUAL,
}

@Immutable
data class PresetLocation(
    val countryCode: String,
    val administrativeAreaCode: String? = null,
    val countyKey: String? = null,
    val source: PresetLocationSource,
)

@Immutable
sealed interface ContactNodeType {
    data object Chat : ContactNodeType
    data object Repeater : ContactNodeType
    data object Room : ContactNodeType
    data object Sensor : ContactNodeType
    data class Unknown(val rawValue: Int) : ContactNodeType

    val raw: Int
        get() = when (this) {
            Chat -> ContactType.CHAT.raw
            Repeater -> ContactType.REPEATER.raw
            Room -> ContactType.ROOM.raw
            Sensor -> ContactType.SENSOR.raw
            is Unknown -> rawValue
        }

    fun toKnownContactType(): ContactType? = when (this) {
        Chat -> ContactType.CHAT
        Repeater -> ContactType.REPEATER
        Room -> ContactType.ROOM
        Sensor -> ContactType.SENSOR
        is Unknown -> null
    }

    companion object {
        fun fromRaw(raw: Int): ContactNodeType = when (raw) {
            ContactType.CHAT.raw -> Chat
            ContactType.REPEATER.raw -> Repeater
            ContactType.ROOM.raw -> Room
            ContactType.SENSOR.raw -> Sensor
            else -> Unknown(raw)
        }
    }
}

@Immutable
data class MeshNodeCoordinate(val latitude: Double, val longitude: Double)

@Immutable
enum class MeshNodeSource {
    SAVED_CONTACT,
    DISCOVERED_ONLY,
    MERGED,
}

@Immutable
class MeshNodeEntry(
    val radioID: Uuid,
    publicKey: ByteArray,
    val source: MeshNodeSource,
    val contactID: Uuid?,
    val discoveredNodeID: Uuid?,
    val name: String,
    val nickname: String?,
    val displayName: String,
    val nodeType: ContactNodeType,
    val coordinate: MeshNodeCoordinate?,
    val lastAdvertTimestamp: Long,
    val lastHeard: Double?,
    val outPathLength: Int,
    outPath: ByteArray,
    val inboundHopCount: Long?,
    val inboundHopAdvertTimestamp: Long?,
    val isFavorite: Boolean,
    val isBlocked: Boolean,
    val isMyNode: Boolean,
) {
    private val publicKeyBytes: ByteArray = publicKey.copyOf()
    private val outPathBytes: ByteArray = outPath.copyOf()

    val publicKey: ByteArray
        get() = publicKeyBytes.copyOf()

    val outPath: ByteArray
        get() = outPathBytes.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MeshNodeEntry) return false
        return radioID == other.radioID &&
            publicKeyBytes.contentEquals(other.publicKeyBytes) &&
            source == other.source &&
            contactID == other.contactID &&
            discoveredNodeID == other.discoveredNodeID &&
            name == other.name &&
            nickname == other.nickname &&
            displayName == other.displayName &&
            nodeType == other.nodeType &&
            coordinate == other.coordinate &&
            lastAdvertTimestamp == other.lastAdvertTimestamp &&
            lastHeard == other.lastHeard &&
            outPathLength == other.outPathLength &&
            outPathBytes.contentEquals(other.outPathBytes) &&
            inboundHopCount == other.inboundHopCount &&
            inboundHopAdvertTimestamp == other.inboundHopAdvertTimestamp &&
            isFavorite == other.isFavorite &&
            isBlocked == other.isBlocked &&
            isMyNode == other.isMyNode
    }

    override fun hashCode(): Int {
        var r = radioID.hashCode()
        r = 31 * r + publicKeyBytes.contentHashCode()
        r = 31 * r + source.hashCode()
        r = 31 * r + (contactID?.hashCode() ?: 0)
        r = 31 * r + (discoveredNodeID?.hashCode() ?: 0)
        r = 31 * r + name.hashCode()
        r = 31 * r + (nickname?.hashCode() ?: 0)
        r = 31 * r + displayName.hashCode()
        r = 31 * r + nodeType.hashCode()
        r = 31 * r + (coordinate?.hashCode() ?: 0)
        r = 31 * r + lastAdvertTimestamp.hashCode()
        r = 31 * r + (lastHeard?.hashCode() ?: 0)
        r = 31 * r + outPathLength
        r = 31 * r + outPathBytes.contentHashCode()
        r = 31 * r + (inboundHopCount?.hashCode() ?: 0)
        r = 31 * r + (inboundHopAdvertTimestamp?.hashCode() ?: 0)
        r = 31 * r + isFavorite.hashCode()
        r = 31 * r + isBlocked.hashCode()
        return 31 * r + isMyNode.hashCode()
    }

    override fun toString(): String =
        "MeshNodeEntry(radioID=$radioID, publicKey=${publicKeyBytes.prefixHex(LOG_PREFIX_BYTES)}, source=$source, " +
            "contactID=$contactID, discoveredNodeID=$discoveredNodeID, displayName=$displayName, nodeType=$nodeType)"
}

private const val LOG_PREFIX_BYTES = 4
private const val HASH_FACTOR = 31

@Immutable
data class MeshNodeDirectory(val radioID: Uuid, val entries: List<MeshNodeEntry>)

@Immutable
sealed interface MeshNodePrefixMatch {
    data object None : MeshNodePrefixMatch
    data class Unique(val entry: MeshNodeEntry) : MeshNodePrefixMatch
    data class Ambiguous(val entries: List<MeshNodeEntry>) : MeshNodePrefixMatch
}

private fun hopListsEqual(a: List<ByteArray>, b: List<ByteArray>): Boolean {
    if (a.size != b.size) return false
    for (i in a.indices) {
        if (!a[i].contentEquals(b[i])) return false
    }
    return true
}

private fun hopListHashCode(hops: List<ByteArray>): Int =
    hops.fold(1) { acc, hop -> HASH_FACTOR * acc + hop.contentHashCode() }

@Immutable
sealed interface OutboundRoute {
    data object Flood : OutboundRoute

    @Immutable
    class Direct(val hashWidth: RoutingHashWidth, hops: List<ByteArray>) : OutboundRoute {
        private val rawHops: List<ByteArray> = hops.map(ByteArray::copyOf)

        val hops: List<ByteArray>
            get() = rawHops.map(ByteArray::copyOf)

        override fun equals(other: Any?): Boolean = this === other ||
            (other is Direct && hashWidth == other.hashWidth && hopListsEqual(rawHops, other.rawHops))

        override fun hashCode(): Int = 31 * hashWidth.hashCode() + hopListHashCode(rawHops)

        override fun toString(): String = "Direct(hashWidth=$hashWidth, hops=${rawHops.map(ByteArray::toUppercaseHex)})"
    }
}

@Immutable
sealed interface PacketPath {
    @Immutable
    class TraversedFloodHops(val hashWidth: RoutingHashWidth, val hopCount: Int, hops: List<ByteArray>) : PacketPath {
        private val rawHops: List<ByteArray> = hops.map(ByteArray::copyOf)

        val hops: List<ByteArray>
            get() = rawHops.map(ByteArray::copyOf)

        override fun equals(other: Any?): Boolean = this === other ||
            (
                other is TraversedFloodHops &&
                    hashWidth == other.hashWidth &&
                    hopCount == other.hopCount &&
                    hopListsEqual(rawHops, other.rawHops)
                )

        override fun hashCode(): Int {
            var r = hashWidth.hashCode()
            r = 31 * r + hopCount
            return 31 * r + hopListHashCode(rawHops)
        }

        override fun toString(): String = "TraversedFloodHops(hashWidth=$hashWidth, hopCount=$hopCount, " +
            "hops=${rawHops.map(ByteArray::toUppercaseHex)})"
    }

    @Immutable
    class RemainingDirectHops(val hashWidth: RoutingHashWidth, val hopCount: Int, hops: List<ByteArray>) : PacketPath {
        private val rawHops: List<ByteArray> = hops.map(ByteArray::copyOf)

        val hops: List<ByteArray>
            get() = rawHops.map(ByteArray::copyOf)

        override fun equals(other: Any?): Boolean = this === other ||
            (
                other is RemainingDirectHops &&
                    hashWidth == other.hashWidth &&
                    hopCount == other.hopCount &&
                    hopListsEqual(rawHops, other.rawHops)
                )

        override fun hashCode(): Int {
            var r = hashWidth.hashCode()
            r = 31 * r + hopCount
            return 31 * r + hopListHashCode(rawHops)
        }

        override fun toString(): String = "RemainingDirectHops(hashWidth=$hashWidth, hopCount=$hopCount, " +
            "hops=${rawHops.map(ByteArray::toUppercaseHex)})"
    }

    @Immutable
    data class Outbound(val route: OutboundRoute) : PacketPath
}

@Immutable
sealed interface TraceHopEntry {
    @Immutable
    class Intermediate(hopHash: ByteArray?, val snr: Double) : TraceHopEntry {
        private val rawHopHash: ByteArray? = hopHash?.copyOf()

        val hopHash: ByteArray?
            get() = rawHopHash?.copyOf()

        override fun equals(other: Any?): Boolean = this === other ||
            (
                other is Intermediate &&
                    (
                        (rawHopHash == null && other.rawHopHash == null) ||
                            (
                                rawHopHash != null &&
                                    other.rawHopHash != null &&
                                    rawHopHash.contentEquals(other.rawHopHash)
                                )
                        ) &&
                    snr == other.snr
                )

        override fun hashCode(): Int = 31 * (rawHopHash?.contentHashCode() ?: 0) + snr.hashCode()

        override fun toString(): String = "Intermediate(hopHash=${rawHopHash?.toUppercaseHex()}, snr=$snr)"
    }

    @Immutable
    data class LocalReceiverSnr(val snr: Double) : TraceHopEntry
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
