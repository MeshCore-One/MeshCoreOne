package one.meshcore.tools

import one.meshcore.model.RouteType
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

sealed interface CliLocalCommand {
    data object Clock : CliLocalCommand
    data object ClockSync : CliLocalCommand
    data object Ver : CliLocalCommand
    data object Board : CliLocalCommand
    data class Advert(val flood: Boolean) : CliLocalCommand
    data object Reboot : CliLocalCommand
    data object PowerOff : CliLocalCommand
    data class GetKey(val key: CliLocalKey) : CliLocalCommand
    data class SetName(val name: String) : CliLocalCommand
    data class SetLatitude(val latitude: Double) : CliLocalCommand
    data class SetLongitude(val longitude: Double) : CliLocalCommand
    data class SetTxPower(val power: Int) : CliLocalCommand
    data class SetRadio(
        val frequencyMHz: Double,
        val bandwidthKHz: Double,
        val spreadingFactor: Int,
        val codingRate: Int,
    ) : CliLocalCommand

    data class SetFrequency(val frequencyMHz: Double) : CliLocalCommand
    data class SetMultiAcks(val value: Int) : CliLocalCommand
    data class SetPathHashMode(val mode: Int) : CliLocalCommand
    data object GetCustomVars : CliLocalCommand
    data class GetCustomVar(val key: String) : CliLocalCommand
    data class SetCustomVar(val key: String, val value: String) : CliLocalCommand

    val requiresConfirmation: Boolean
        get() = this is Reboot || this is PowerOff || this is SetRadio || this is SetFrequency

    val displayName: String
        get() = when (this) {
            is Reboot -> "reboot"
            is PowerOff -> "poweroff"
            is SetRadio -> "set radio"
            is SetFrequency -> "set freq"
            else -> ""
        }
}

enum class CliLocalKey(val rawValue: String) {
    NAME("name"),
    LAT("lat"),
    LON("lon"),
    TX("tx"),
    RADIO("radio"),
    FREQ("freq"),
    PUBLIC_KEY("public.key"),
    MULTI_ACKS("multi.acks"),
    PATH_HASH_MODE("path.hash.mode"),
    BAT("bat"),
    ;

    companion object {
        fun fromRaw(raw: String): CliLocalKey? = entries.firstOrNull { it.rawValue == raw }
    }
}

enum class DecryptStatus(val raw: Int) {
    NOT_APPLICABLE(0),
    NO_MATCHING_KEY(1),
    HMAC_FAILED(2),
    DECRYPT_FAILED(3),
    SUCCESS(4),
    PENDING(5),
    DM_NO_MATCHING_KEY(6),
    ;

    companion object {
        fun fromRaw(raw: Int): DecryptStatus = entries.firstOrNull { it.raw == raw } ?: NOT_APPLICABLE
    }

    val isFailed: Boolean
        get() = this == NO_MATCHING_KEY ||
            this == HMAC_FAILED ||
            this == DECRYPT_FAILED ||
            this == DM_NO_MATCHING_KEY
}

private const val DISCOVERY_UNKNOWN_KEY_PREFIX_BYTES = 4

fun unknownDiscoveredNodeName(unknownLabel: String, publicKey: ByteArray): String {
    val n = minOf(DISCOVERY_UNKNOWN_KEY_PREFIX_BYTES, publicKey.size)
    val prefix = if (n == 0) "" else publicKey.copyOfRange(0, n).toUppercaseHex()
    return "$unknownLabel ($prefix)"
}

fun storedDiscoveryName(name: String): String? = name.trim().takeIf { it.isNotEmpty() }

data class RxLogPacketSummary(
    val pathHashSize: Int = 1,
    val hopCount: Int = 0,
    val senderPrefix: ByteArray? = null,
    val recipientPrefix: ByteArray? = null,
    val advertPublicKey: ByteArray? = null,
    val traceTargetHashes: List<ByteArray>? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RxLogPacketSummary) return false
        return pathHashSize == other.pathHashSize &&
            hopCount == other.hopCount &&
            senderPrefix.contentEquals(other.senderPrefix) &&
            recipientPrefix.contentEquals(other.recipientPrefix) &&
            advertPublicKey.contentEquals(other.advertPublicKey) &&
            traceTargetHashes?.size == other.traceTargetHashes?.size &&
            (
                traceTargetHashes == null ||
                    other.traceTargetHashes == null ||
                    traceTargetHashes.zip(other.traceTargetHashes).all { (a, b) -> a.contentEquals(b) }
                )
    }

    override fun hashCode(): Int {
        var result = pathHashSize
        result = 31 * result + hopCount
        result = 31 * result + (senderPrefix?.contentHashCode() ?: 0)
        result = 31 * result + (recipientPrefix?.contentHashCode() ?: 0)
        result = 31 * result + (advertPublicKey?.contentHashCode() ?: 0)
        result = 31 * result + (traceTargetHashes?.fold(0) { acc, b -> 31 * acc + b.contentHashCode() } ?: 0)
        return result
    }
}

data class RxLogEntry(
    val id: Uuid,
    val radioID: Uuid,
    val receivedAtEpochMs: Long,
    val snr: Double?,
    val rssi: Int?,
    val routeType: Int,
    val payloadType: Int,
    val pathLength: Int,
    val packetHash: String,
    val packetPayloadSize: Int,
    val decryptStatus: DecryptStatus = DecryptStatus.NOT_APPLICABLE,
    val regionScope: String? = null,
    val regionScopeMatches: List<String> = emptyList(),
    val channelIndex: Int? = null,
    val channelName: String? = null,
    val decodedText: String? = null,
    val senderTimestamp: Long? = null,
    val rawPayload: ByteArray = ByteArray(0),
    val packetPayload: ByteArray = ByteArray(0),
    val pathNodes: ByteArray = ByteArray(0),
    val payloadVersion: Int = 0,
    val transportCode: ByteArray? = null,
    // Raw 4-bit header nibble used as firmware HMAC input; reserved nibbles are lost in payloadType.
    val payloadTypeBits: Int = 0,
    val datagramDataType: Int? = null,
    val datagramData: ByteArray? = null,
    val summary: RxLogPacketSummary? = null,
) {
    val isFlood: Boolean
        get() {
            val route = RouteType.fromRaw(routeType)
            return route == RouteType.FLOOD || route == RouteType.TC_FLOOD
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RxLogEntry) return false
        return id == other.id
    }

    override fun hashCode(): Int = id.hashCode()
}

const val MAX_RX_LOG_ENTRIES: Int = 1000

const val RX_LOG_PRUNE_THRESHOLD: Int = 100

const val RX_LOG_BATCH_SIZE: Int = 20

val RX_LOG_FLUSH_INTERVAL: Duration = 1.seconds

val RX_LOG_BACKGROUND_FLUSH_INTERVAL: Duration = 15.seconds

object RxLogPayloadType {
    const val REQUEST: Int = 0
    const val RESPONSE: Int = 1
    const val TEXT_MESSAGE: Int = 2
    const val ACK: Int = 3
    const val ADVERT: Int = 4
    const val GROUP_TEXT: Int = 5
    const val GROUP_DATA: Int = 6
    const val ANON_REQUEST: Int = 7
    const val PATH: Int = 8
    const val TRACE: Int = 9
    const val MULTIPART: Int = 10
    const val CONTROL: Int = 11
    const val RAW_CUSTOM: Int = 15

    const val UNKNOWN: Int = 255
}
