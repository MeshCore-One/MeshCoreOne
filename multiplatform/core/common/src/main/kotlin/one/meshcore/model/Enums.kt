package one.meshcore.model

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

@Serializable(with = MessageStatusSerializer::class)
enum class MessageStatus(val raw: Int) {
    PENDING(0),
    SENDING(1),
    SENT(2),
    DELIVERED(3),
    FAILED(4),
    RETRYING(5),
    ;

    companion object {
        fun fromRaw(raw: Int): MessageStatus? = entries.firstOrNull { it.raw == raw }
    }
}

object MessageStatusSerializer :
    IntEnumSerializer<MessageStatus>("MessageStatus", MessageStatus::fromRaw, { it.raw })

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
