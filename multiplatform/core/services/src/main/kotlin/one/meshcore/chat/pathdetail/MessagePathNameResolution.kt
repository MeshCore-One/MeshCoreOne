package one.meshcore.chat.pathdetail

import one.meshcore.backup.ContactDto
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessageRepeatDto
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.chat.NodeNameResolution
import one.meshcore.chat.SenderContactMatcher
import one.meshcore.chat.isOutgoing
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.UserLocation
import one.meshcore.contact.hasLocation
import one.meshcore.map.LatLng
import one.meshcore.map.SnrQuality
import one.meshcore.map.snrQuality
import one.meshcore.model.startsWithPrefix
import one.meshcore.model.toUppercaseHex
import one.meshcore.pathedit.HopResolution
import one.meshcore.remotenode.FixedRoundingMode
import one.meshcore.remotenode.formatFixed
import one.meshcore.remotenode.ui.NeighborPrefixResolver
import one.meshcore.runExceptionFallback
import one.meshcore.tools.RxLogEntry
import one.meshcore.tools.RxLogPayloadType
import one.meshcore.tools.advertPublicKey
import one.meshcore.tools.channelSenderName
import one.meshcore.tools.senderPrefix

object MessagePathNameResolution {
    fun sender(message: MessageDto, contacts: List<ContactDto>, unknownLabel: String): NodeNameResolution {
        val channelName = message.senderNodeName?.takeIf { message.isChannelMessage && it.isNotEmpty() }
        if (channelName != null) return NodeNameResolution(channelName, NodeNameMatchKind.EXACT)
        val located = message.senderKeyPrefix?.takeIf { it.isNotEmpty() }
            ?.let { NeighborPrefixResolver.resolveLocated(it, contacts, emptyList()) }
        return located?.let { NodeNameResolution(it.displayName, it.matchKind) }
            ?: NodeNameResolution(unknownLabel, NodeNameMatchKind.UNRESOLVED)
    }

    fun sender(
        sender: MessagePathSender,
        contacts: List<ContactDto>,
        localDeviceName: String,
        unknownLabel: String,
    ): NodeNameResolution = when (sender) {
        MessagePathSender.LocalDevice -> NodeNameResolution(localDeviceName, NodeNameMatchKind.EXACT)
        is MessagePathSender.ChannelName -> NodeNameResolution(sender.name, NodeNameMatchKind.EXACT)
        is MessagePathSender.Contact -> {
            val located = sender.keyPrefix.takeIf { it.isNotEmpty() }
                ?.let { NeighborPrefixResolver.resolveLocated(it, contacts, emptyList()) }
            located?.let { NodeNameResolution(it.displayName, it.matchKind) }
                ?: NodeNameResolution(unknownLabel, NodeNameMatchKind.UNRESOLVED)
        }
        MessagePathSender.Unknown -> NodeNameResolution(unknownLabel, NodeNameMatchKind.UNRESOLVED)
    }

    fun senderNodeID(sender: MessagePathSender): String? = when (sender) {
        is MessagePathSender.Contact -> sender.keyPrefix.firstOrNull()?.let { firstByte ->
            byteArrayOf(firstByte).toUppercaseHex()
        }
        else -> null
    }

    fun repeater(
        hashBytes: ByteArray,
        repeaters: List<ContactDto>,
        discovered: List<DiscoveredNodeRecord>,
        userLocation: UserLocation?,
        unknownLabel: String,
    ): NodeNameResolution {
        val located = NeighborPrefixResolver.resolveLocated(hashBytes, repeaters, discovered, userLocation)
            ?: return NodeNameResolution(unknownLabel, NodeNameMatchKind.UNRESOLVED)
        return NodeNameResolution(located.displayName, located.matchKind)
    }
}

fun pathReceiverLocation(deviceLocation: LatLng?, phoneLocation: LatLng?): LatLng? = deviceLocation ?: phoneLocation

val SnrQuality.barLevel: Double
    get() = when (this) {
        SnrQuality.EXCELLENT -> BAR_LEVEL_EXCELLENT
        SnrQuality.GOOD -> BAR_LEVEL_GOOD
        SnrQuality.FAIR -> BAR_LEVEL_FAIR
        SnrQuality.POOR -> BAR_LEVEL_POOR
        SnrQuality.UNKNOWN -> BAR_LEVEL_UNKNOWN
    }

private const val BAR_LEVEL_EXCELLENT = 1.0
private const val BAR_LEVEL_GOOD = 0.75
private const val BAR_LEVEL_FAIR = 0.5
private const val BAR_LEVEL_POOR = 0.25
private const val BAR_LEVEL_UNKNOWN = 0.0

sealed interface MessagePathSender {
    data object LocalDevice : MessagePathSender

    class Contact(val keyPrefix: ByteArray) : MessagePathSender {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Contact && keyPrefix.contentEquals(other.keyPrefix))

        override fun hashCode(): Int = keyPrefix.contentHashCode()
    }

    data class ChannelName(val name: String) : MessagePathSender

    data object Unknown : MessagePathSender

    companion object {
        private const val PUBLIC_KEY_PREFIX_SIZE = 6

        fun from(message: MessageDto): MessagePathSender {
            val keyPrefix = message.senderKeyPrefix
            val senderName = message.senderNodeName
            return when {
                message.isOutgoing -> LocalDevice
                keyPrefix != null && keyPrefix.isNotEmpty() -> Contact(keyPrefix)
                message.isChannelMessage && !senderName.isNullOrEmpty() -> ChannelName(senderName)
                else -> Unknown
            }
        }

        fun from(entry: RxLogEntry, localPublicKey: ByteArray?): MessagePathSender = when (entry.payloadType) {
            RxLogPayloadType.ADVERT -> {
                val advertKey = entry.advertPublicKey
                when {
                    advertKey == null -> Unknown
                    localPublicKey != null && advertKey.contentEquals(localPublicKey) -> LocalDevice
                    else -> Contact(advertKey.copyOf(minOf(PUBLIC_KEY_PREFIX_SIZE, advertKey.size)))
                }
            }
            RxLogPayloadType.GROUP_TEXT -> {
                val name = entry.channelSenderName?.takeIf { it.isNotEmpty() }
                if (name != null) ChannelName(name) else Unknown
            }
            RxLogPayloadType.TEXT_MESSAGE -> {
                val prefix = entry.senderPrefix?.takeIf { it.isNotEmpty() }
                if (prefix != null) Contact(prefix) else Unknown
            }
            else -> Unknown
        }
    }
}

val MessageRepeatDto.hashSize: Int
    get() = PathEncoding.decodePathLen(pathLength)?.hashSize ?: 1

val MessageRepeatDto.repeaterHash: ByteArray?
    get() {
        if (pathNodes.isEmpty()) return null
        val size = hashSize
        if (pathNodes.size < size) return pathNodes
        return pathNodes.copyOfRange(pathNodes.size - size, pathNodes.size)
    }

val MessageRepeatDto.hopCount: Int
    get() {
        val size = hashSize
        return if (size > 0) pathNodes.size / size else pathNodes.size
    }

val MessageRepeatDto.repeaterHashFormatted: String
    get() = repeaterHash?.toUppercaseHex() ?: MISSING_REPEATER_HASH

val MessageRepeatDto.pathNodesHex: List<String>
    get() = PathEncoding.pathHops(pathNodes, hashSize).map { it.hex }

val MessageRepeatDto.snrQuality: SnrQuality
    get() = snrQuality(snr)

val MessageRepeatDto.snrLevel: Double
    get() = snrQuality.barLevel

fun MessageRepeatDto.rssiFormatted(unit: String): String = rssi?.let { "$it $unit" } ?: MISSING_VALUE_PLACEHOLDER

fun MessageRepeatDto.snrFormatted(unit: String): String =
    snr?.let { "${formatOneFractionDigit(it)} $unit" } ?: MISSING_VALUE_PLACEHOLDER

private const val MISSING_REPEATER_HASH = "00"

private const val MISSING_VALUE_PLACEHOLDER = "—"

private fun formatOneFractionDigit(value: Double): String = formatFixed(value, 1, FixedRoundingMode.HALF_UP)

suspend fun loadRepeatDetails(fetch: suspend () -> List<MessageRepeatDto>): List<MessageRepeatDto>? =
    runExceptionFallback({ null }, fetch)

fun repeatRowResolution(
    repeaterHash: ByteArray?,
    contacts: List<ContactDto>,
    discovered: List<DiscoveredNodeRecord> = emptyList(),
    userLocation: UserLocation? = null,
    unknownName: String,
): NodeNameResolution {
    if (repeaterHash == null || repeaterHash.isEmpty()) {
        return NodeNameResolution(displayName = unknownName, matchKind = NodeNameMatchKind.UNRESOLVED)
    }
    val resolved = NeighborPrefixResolver.resolve(repeaterHash, contacts, discovered, userLocation)
    return if (resolved.matchKind == NodeNameMatchKind.UNRESOLVED) {
        NodeNameResolution(displayName = unknownName, matchKind = NodeNameMatchKind.UNRESOLVED)
    } else {
        resolved
    }
}

fun repeatRowTitle(resolution: NodeNameResolution, unknown: String): String =
    if (resolution.matchKind == NodeNameMatchKind.UNRESOLVED) unknown else resolution.displayName

private const val SENDER_PIN_PREFIX_SIZE = 6

fun resolveSenderLocation(
    senderKeyPrefix: ByteArray?,
    contacts: List<ContactDto>,
    senderNodeName: String? = null,
    isChannelMessage: Boolean = false,
): LatLng? {
    val prefix = senderKeyPrefix?.takeIf { it.isNotEmpty() }
    if (prefix != null) {
        return HopResolution.resolveLocation(prefix, contacts, emptyList())
    }
    val sender = senderNodeName?.takeIf { isChannelMessage && it.isNotEmpty() }
        ?.let { SenderContactMatcher.filter(contacts = contacts, senderName = it).singleOrNull() }
        ?.takeIf { it.hasLocation }
    return sender?.let { LatLng(it.latitude, it.longitude) }
}

fun resolveSenderLocation(sender: MessagePathSender, contacts: List<ContactDto>): LatLng? = when (sender) {
    is MessagePathSender.Contact ->
        sender.keyPrefix.takeIf { it.size == SENDER_PIN_PREFIX_SIZE }
            ?.let { prefix -> contacts.firstOrNull { it.publicKey.startsWithPrefix(prefix) && it.hasLocation } }
            ?.let { LatLng(it.latitude, it.longitude) }
    is MessagePathSender.ChannelName ->
        sender.name.takeIf { it.isNotEmpty() }
            ?.let { SenderContactMatcher.filter(contacts = contacts, senderName = it).singleOrNull() }
            ?.takeIf { it.hasLocation }
            ?.let { LatLng(it.latitude, it.longitude) }
    MessagePathSender.LocalDevice, MessagePathSender.Unknown -> null
}
