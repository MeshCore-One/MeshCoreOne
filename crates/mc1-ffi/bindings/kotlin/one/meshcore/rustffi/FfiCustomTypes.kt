package one.meshcore.rustffi

import java.util.UUID

private fun readLongBe(bytes: ByteArray, offset: Int): Long {
    var acc = 0L
    for (i in 0 until 8) {
        acc = (acc shl 8) or (bytes[offset + i].toLong() and 0xFFL)
    }
    return acc
}

private fun uuidToBytes(msb: Long, lsb: Long): ByteArray {
    val out = ByteArray(16)
    for (i in 0 until 8) {
        out[i] = ((msb ushr (56 - i * 8)) and 0xFFL).toByte()
        out[8 + i] = ((lsb ushr (56 - i * 8)) and 0xFFL).toByte()
    }
    return out
}

private fun copyExact(bytes: ByteArray, expected: Int, typeName: String): ByteArray {
    require(bytes.size == expected) { "$typeName must be $expected bytes, got ${bytes.size}" }
    return bytes.copyOf()
}

private const val HEX_LOWER: String = "0123456789abcdef"
private const val HEX_UPPER: String = "0123456789ABCDEF"

private fun bytesToHexLower(bytes: ByteArray): String {
    val chars = CharArray(bytes.size * 2)
    for (i in bytes.indices) {
        val v = bytes[i].toInt() and 0xFF
        chars[i * 2] = HEX_LOWER[v ushr 4]
        chars[i * 2 + 1] = HEX_LOWER[v and 0x0F]
    }
    return String(chars)
}

private fun bytesToColonHexUpper(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val chars = CharArray(bytes.size * 3 - 1)
    for (i in bytes.indices) {
        val v = bytes[i].toInt() and 0xFF
        val base = i * 3
        chars[base] = HEX_UPPER[v ushr 4]
        chars[base + 1] = HEX_UPPER[v and 0x0F]
        if (i + 1 < bytes.size) {
            chars[base + 2] = ':'
        }
    }
    return String(chars)
}

public class RadioId(
    public val msb: Long,
    public val lsb: Long,
) : Comparable<RadioId> {
    public constructor(uuid: UUID) : this(uuid.mostSignificantBits, uuid.leastSignificantBits)

    public fun toUuid(): UUID = UUID(msb, lsb)

    public fun toBytes(): ByteArray = uuidToBytes(msb, lsb)

    override fun compareTo(other: RadioId): Int {
        val hi = msb.toULong().compareTo(other.msb.toULong())
        return if (hi != 0) hi else lsb.toULong().compareTo(other.lsb.toULong())
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is RadioId && msb == other.msb && lsb == other.lsb)

    override fun hashCode(): Int = 31 * msb.hashCode() + lsb.hashCode()

    override fun toString(): String = toUuid().toString().uppercase()

    public companion object {
        public const val BYTE_LENGTH: Int = 16

        public fun fromBytes(bytes: ByteArray): RadioId {
            require(bytes.size == BYTE_LENGTH) { "RadioId must be $BYTE_LENGTH bytes, got ${bytes.size}" }
            return RadioId(readLongBe(bytes, 0), readLongBe(bytes, 8))
        }

        public fun fromUuid(uuid: UUID): RadioId = RadioId(uuid)

        public fun fromString(uuidString: String): RadioId = RadioId(UUID.fromString(uuidString))
    }
}

public class DeviceId(
    public val msb: Long,
    public val lsb: Long,
) : Comparable<DeviceId> {
    public constructor(uuid: UUID) : this(uuid.mostSignificantBits, uuid.leastSignificantBits)

    public fun toUuid(): UUID = UUID(msb, lsb)

    public fun toBytes(): ByteArray = uuidToBytes(msb, lsb)

    override fun compareTo(other: DeviceId): Int {
        val hi = msb.toULong().compareTo(other.msb.toULong())
        return if (hi != 0) hi else lsb.toULong().compareTo(other.lsb.toULong())
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is DeviceId && msb == other.msb && lsb == other.lsb)

    override fun hashCode(): Int = 31 * msb.hashCode() + lsb.hashCode()

    override fun toString(): String = toUuid().toString().uppercase()

    public companion object {
        public const val BYTE_LENGTH: Int = 16

        public fun fromBytes(bytes: ByteArray): DeviceId {
            require(bytes.size == BYTE_LENGTH) { "DeviceId must be $BYTE_LENGTH bytes, got ${bytes.size}" }
            return DeviceId(readLongBe(bytes, 0), readLongBe(bytes, 8))
        }

        public fun fromUuid(uuid: UUID): DeviceId = DeviceId(uuid)

        public fun fromString(uuidString: String): DeviceId = DeviceId(UUID.fromString(uuidString))
    }
}

public class ChannelId(
    public val msb: Long,
    public val lsb: Long,
) : Comparable<ChannelId> {
    public constructor(uuid: UUID) : this(uuid.mostSignificantBits, uuid.leastSignificantBits)

    public fun toUuid(): UUID = UUID(msb, lsb)

    public fun toBytes(): ByteArray = uuidToBytes(msb, lsb)

    override fun compareTo(other: ChannelId): Int {
        val hi = msb.toULong().compareTo(other.msb.toULong())
        return if (hi != 0) hi else lsb.toULong().compareTo(other.lsb.toULong())
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is ChannelId && msb == other.msb && lsb == other.lsb)

    override fun hashCode(): Int = 31 * msb.hashCode() + lsb.hashCode()

    override fun toString(): String = toUuid().toString().uppercase()

    public companion object {
        public const val BYTE_LENGTH: Int = 16

        public fun fromBytes(bytes: ByteArray): ChannelId {
            require(bytes.size == BYTE_LENGTH) { "ChannelId must be $BYTE_LENGTH bytes, got ${bytes.size}" }
            return ChannelId(readLongBe(bytes, 0), readLongBe(bytes, 8))
        }

        public fun fromUuid(uuid: UUID): ChannelId = ChannelId(uuid)

        public fun fromString(uuidString: String): ChannelId = ChannelId(UUID.fromString(uuidString))
    }
}

public class ContactId(
    public val msb: Long,
    public val lsb: Long,
) : Comparable<ContactId> {
    public constructor(uuid: UUID) : this(uuid.mostSignificantBits, uuid.leastSignificantBits)

    public fun toUuid(): UUID = UUID(msb, lsb)

    public fun toBytes(): ByteArray = uuidToBytes(msb, lsb)

    override fun compareTo(other: ContactId): Int {
        val hi = msb.toULong().compareTo(other.msb.toULong())
        return if (hi != 0) hi else lsb.toULong().compareTo(other.lsb.toULong())
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is ContactId && msb == other.msb && lsb == other.lsb)

    override fun hashCode(): Int = 31 * msb.hashCode() + lsb.hashCode()

    override fun toString(): String = toUuid().toString().uppercase()

    public companion object {
        public const val BYTE_LENGTH: Int = 16

        public fun fromBytes(bytes: ByteArray): ContactId {
            require(bytes.size == BYTE_LENGTH) { "ContactId must be $BYTE_LENGTH bytes, got ${bytes.size}" }
            return ContactId(readLongBe(bytes, 0), readLongBe(bytes, 8))
        }

        public fun fromUuid(uuid: UUID): ContactId = ContactId(uuid)

        public fun fromString(uuidString: String): ContactId = ContactId(UUID.fromString(uuidString))
    }
}

public class PublicKey(bytes: ByteArray) {
    private val raw: ByteArray = copyExact(bytes, BYTE_LENGTH, "PublicKey")

    public fun toBytes(): ByteArray = raw.copyOf()

    public fun prefix6(): ByteArray = raw.copyOfRange(0, 6)

    public fun toHexString(): String = bytesToHexLower(raw)

    override fun equals(other: Any?): Boolean =
        this === other || (other is PublicKey && raw.contentEquals(other.raw))

    override fun hashCode(): Int = raw.contentHashCode()

    override fun toString(): String = toHexString()

    public companion object {
        public const val BYTE_LENGTH: Int = 32

        public fun fromBytes(bytes: ByteArray): PublicKey = PublicKey(bytes)
    }
}

public class ChannelSecret16(bytes: ByteArray) {
    private val raw: ByteArray = copyExact(bytes, BYTE_LENGTH, "ChannelSecret16")

    public fun toBytes(): ByteArray = raw.copyOf()

    override fun equals(other: Any?): Boolean =
        this === other || (other is ChannelSecret16 && raw.contentEquals(other.raw))

    override fun hashCode(): Int = raw.contentHashCode()

    override fun toString(): String = "ChannelSecret16([REDACTED])"

    public companion object {
        public const val BYTE_LENGTH: Int = 16

        public fun fromBytes(bytes: ByteArray): ChannelSecret16 = ChannelSecret16(bytes)
    }
}

public class Seed32(bytes: ByteArray) {
    private val raw: ByteArray = copyExact(bytes, BYTE_LENGTH, "Seed32")

    public fun toBytes(): ByteArray = raw.copyOf()

    override fun equals(other: Any?): Boolean =
        this === other || (other is Seed32 && raw.contentEquals(other.raw))

    override fun hashCode(): Int = raw.contentHashCode()

    override fun toString(): String = "Seed32([REDACTED])"

    public companion object {
        public const val BYTE_LENGTH: Int = 32

        public fun fromBytes(bytes: ByteArray): Seed32 = Seed32(bytes)
    }
}

public class BleMacBytes(bytes: ByteArray) {
    private val raw: ByteArray = copyExact(bytes, BYTE_LENGTH, "BleMacBytes")

    public fun toBytes(): ByteArray = raw.copyOf()

    public fun toFormattedString(): String = bytesToColonHexUpper(raw)

    override fun equals(other: Any?): Boolean =
        this === other || (other is BleMacBytes && raw.contentEquals(other.raw))

    override fun hashCode(): Int = raw.contentHashCode()

    override fun toString(): String = toFormattedString()

    public companion object {
        public const val BYTE_LENGTH: Int = 6

        public fun fromBytes(bytes: ByteArray): BleMacBytes = BleMacBytes(bytes)
    }
}
