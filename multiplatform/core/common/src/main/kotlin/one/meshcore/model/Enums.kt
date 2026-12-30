package one.meshcore.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import one.meshcore.channel.ChannelSecret

// Raw values are the on-disk backup format, so a reorder must not change the stored number.
// Never use ordinal. NotificationLevel raw 1 is mentionsOnly, and a missing value is all.

@Serializable
enum class ChannelKind(val wireName: String) {
    PUBLIC("public"),
    HASHTAG("hashtag"),
    PRIVATE("private"),
    ;

    companion object {
        fun fromWireName(raw: String): ChannelKind? = entries.firstOrNull { it.wireName == raw }

        fun classify(name: String, secret: ByteArray): ChannelKind {
            if (secret.contentEquals(ChannelSecret.publicChannelSecret())) return PUBLIC
            if (name.startsWith("#") && name.length > 1) {
                val body = name.removePrefix("#")
                if (secret.contentEquals(ChannelSecret.hashtagChannelSecret(body))) return HASHTAG
                val lowerBody = body.lowercase()
                if (lowerBody != body && secret.contentEquals(ChannelSecret.hashtagChannelSecret(lowerBody))) {
                    return HASHTAG
                }
            }
            return PRIVATE
        }
    }
}

@Serializable(with = NotificationLevelSerializer::class)
enum class NotificationLevel(val raw: Int) {
    MUTED(0),
    MENTIONS_ONLY(1),
    ALL(2),
    ;

    companion object {
        fun fromRaw(raw: Int): NotificationLevel? = entries.firstOrNull { it.raw == raw }
    }
}

object NotificationLevelSerializer :
    IntEnumSerializer<NotificationLevel>("NotificationLevel", NotificationLevel::fromRaw, { it.raw })

@Serializable(with = MessageDirectionSerializer::class)
enum class MessageDirection(val raw: Int) {
    INCOMING(0),
    OUTGOING(1),
    ;

    companion object {
        fun fromRaw(raw: Int): MessageDirection? = entries.firstOrNull { it.raw == raw }
    }
}

object MessageDirectionSerializer :
    IntEnumSerializer<MessageDirection>("MessageDirection", MessageDirection::fromRaw, { it.raw })

@Immutable
@Serializable
enum class DmDeliveryStatus {
    PENDING,
    SENT,
    DELIVERED,
    FAILED,
    ;

    val isPending: Boolean get() = this == PENDING
    val isSent: Boolean get() = this == SENT
    val isDelivered: Boolean get() = this == DELIVERED
    val hasFailed: Boolean get() = this == FAILED
}

@Immutable
@Serializable
enum class BroadcastDeliveryStatus {
    PENDING,
    SENT,
    FAILED,
    ;

    val isPending: Boolean get() = this == PENDING
    val isSent: Boolean get() = this == SENT
    val hasFailed: Boolean get() = this == FAILED
}

@Immutable
@Serializable
sealed interface MessageStatus {
    @Immutable
    @Serializable
    data object Received : MessageStatus

    @Immutable
    @Serializable
    data class DmOutgoing(val delivery: DmDeliveryStatus) : MessageStatus

    @Immutable
    @Serializable
    data class ChannelOutgoing(val delivery: BroadcastDeliveryStatus) : MessageStatus

    val isReceived: Boolean get() = this is Received
    val isOutgoing: Boolean get() = !isReceived
    val isPending: Boolean
        get() = when (this) {
            Received -> false
            is DmOutgoing -> delivery.isPending
            is ChannelOutgoing -> delivery.isPending
        }
    val isSent: Boolean
        get() = when (this) {
            Received -> false
            is DmOutgoing -> delivery.isSent
            is ChannelOutgoing -> delivery.isSent
        }
    val isDelivered: Boolean
        get() = this is DmOutgoing && delivery.isDelivered
    val hasFailed: Boolean
        get() = when (this) {
            Received -> false
            is DmOutgoing -> delivery.hasFailed
            is ChannelOutgoing -> delivery.hasFailed
        }

    companion object {
        val DM_PENDING: MessageStatus = DmOutgoing(DmDeliveryStatus.PENDING)
        val DM_SENT: MessageStatus = DmOutgoing(DmDeliveryStatus.SENT)
        val DM_DELIVERED: MessageStatus = DmOutgoing(DmDeliveryStatus.DELIVERED)
        val DM_FAILED: MessageStatus = DmOutgoing(DmDeliveryStatus.FAILED)

        val CHANNEL_PENDING: MessageStatus = ChannelOutgoing(BroadcastDeliveryStatus.PENDING)
        val CHANNEL_SENT: MessageStatus = ChannelOutgoing(BroadcastDeliveryStatus.SENT)
        val CHANNEL_FAILED: MessageStatus = ChannelOutgoing(BroadcastDeliveryStatus.FAILED)

        fun defaultFor(direction: MessageDirection, isChannelMessage: Boolean): MessageStatus = when {
            direction == MessageDirection.INCOMING -> Received
            isChannelMessage -> CHANNEL_PENDING
            else -> DM_PENDING
        }

        fun pendingFor(isChannelMessage: Boolean): MessageStatus = if (isChannelMessage) CHANNEL_PENDING else DM_PENDING

        fun sentFor(isChannelMessage: Boolean): MessageStatus = if (isChannelMessage) CHANNEL_SENT else DM_SENT

        fun failedFor(isChannelMessage: Boolean): MessageStatus = if (isChannelMessage) CHANNEL_FAILED else DM_FAILED
    }
}

@Immutable
@Serializable
sealed interface RoomMessageStatus {
    @Immutable
    @Serializable
    data object Received : RoomMessageStatus

    @Immutable
    @Serializable
    data class Outgoing(val delivery: BroadcastDeliveryStatus) : RoomMessageStatus

    val isReceived: Boolean get() = this is Received
    val isOutgoing: Boolean get() = this is Outgoing
    val isPending: Boolean get() = this is Outgoing && delivery.isPending
    val isSent: Boolean get() = this is Outgoing && delivery.isSent
    val hasFailed: Boolean get() = this is Outgoing && delivery.hasFailed

    companion object {
        val PENDING: RoomMessageStatus = Outgoing(BroadcastDeliveryStatus.PENDING)
        val SENT: RoomMessageStatus = Outgoing(BroadcastDeliveryStatus.SENT)
        val FAILED: RoomMessageStatus = Outgoing(BroadcastDeliveryStatus.FAILED)
    }
}

@Serializable(with = TextTypeSerializer::class)
enum class TextType(val raw: Int) {
    PLAIN(0x00),
    CLI_DATA(0x01),
    SIGNED_PLAIN(0x02),
    CLI_COMMAND(0x03),
    ;

    companion object {
        fun fromRaw(raw: Int): TextType? = entries.firstOrNull { it.raw == raw }
    }
}

object TextTypeSerializer :
    IntEnumSerializer<TextType>("TextType", TextType::fromRaw, { it.raw })

@Serializable(with = RemoteNodeRoleSerializer::class)
enum class RemoteNodeRole(val raw: Int) {
    REPEATER(0x02),
    ROOM_SERVER(0x03),
    SENSOR(0x04),
    ;

    companion object {
        fun fromRaw(raw: Int): RemoteNodeRole? = entries.firstOrNull { it.raw == raw }
    }
}

object RemoteNodeRoleSerializer :
    IntEnumSerializer<RemoteNodeRole>("RemoteNodeRole", RemoteNodeRole::fromRaw, { it.raw })

@Serializable(with = RoomPermissionLevelSerializer::class)
enum class RoomPermissionLevel(val raw: Int) {
    GUEST(0x00),
    READ_WRITE(0x01),
    ADMIN(0x02),
    ;

    companion object {
        fun fromRaw(raw: Int): RoomPermissionLevel? = entries.firstOrNull { it.raw == raw }
    }
}

object RoomPermissionLevelSerializer :
    IntEnumSerializer<RoomPermissionLevel>("RoomPermissionLevel", RoomPermissionLevel::fromRaw, { it.raw })

@Serializable(with = RouteTypeSerializer::class)
enum class RouteType(val raw: Int) {
    TC_FLOOD(0),
    FLOOD(1),
    DIRECT(2),
    TC_DIRECT(3),
    ;

    companion object {
        fun fromRaw(raw: Int): RouteType? = entries.firstOrNull { it.raw == raw }
    }
}

object RouteTypeSerializer :
    IntEnumSerializer<RouteType>("RouteType", RouteType::fromRaw, { it.raw })

@Serializable(with = ContactTypeSerializer::class)
enum class ContactType(val raw: Int) {
    CHAT(0x01),
    REPEATER(0x02),
    ROOM(0x03),
    SENSOR(0x04),
    ;

    companion object {
        fun fromRaw(raw: Int): ContactType? = entries.firstOrNull { it.raw == raw }
    }
}

object ContactTypeSerializer :
    IntEnumSerializer<ContactType>("ContactType", ContactType::fromRaw, { it.raw })
