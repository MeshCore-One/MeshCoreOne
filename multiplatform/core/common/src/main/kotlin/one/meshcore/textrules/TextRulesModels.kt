package one.meshcore.textrules

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.backup.RoomMessageDto
import one.meshcore.model.Uuid

data class RecentlyBlockedMessageDto(
    val id: Uuid = Uuid.random(),
    val identity: Identity,
    val arrivedAt: Double,
    val body: String,
    val sender: String?,
    val conversationName: String?,
    val radioName: String?,
    val match: TextRulesPreference.RuleMatch,
    val contactId: Uuid? = null,
) {
    data class Identity(
        val radioId: Uuid,
        val conversationId: Uuid?,
        val senderPrefix: ByteArray?,
        val senderTimestamp: Long,
        val textType: Int?,
        val wireText: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean = other is Identity &&
            radioId == other.radioId &&
            conversationId == other.conversationId &&
            senderPrefix.contentEquals(other.senderPrefix) &&
            senderTimestamp == other.senderTimestamp &&
            textType == other.textType &&
            wireText.contentEquals(other.wireText)

        override fun hashCode(): Int {
            var result = radioId.hashCode()
            result = 31 * result + (conversationId?.hashCode() ?: 0)
            result = 31 * result + (senderPrefix?.contentHashCode() ?: 0)
            result = 31 * result + senderTimestamp.hashCode()
            result = 31 * result + (textType ?: 0)
            return 31 * result + wireText.contentHashCode()
        }
    }
}

interface RoomTextRulesFilter {
    val preference: TextRulesPreference?

    suspend fun shouldSuppressRoom(
        message: RoomMessageDto,
        room: RemoteNodeSessionDto,
        preference: TextRulesPreference?,
    ): Boolean
}

@Serializable
data class TextRulesPreference(
    val rules: List<Rule> = emptyList(),
    private val selections: Map<Kind, Selection> = Kind.entries.associateWith {
        if (it == Kind.PUBLIC_CHANNEL || it == Kind.HASHTAG_CHANNEL) Selection.All else Selection.Off
    },
) {
    @Serializable
    enum class Kind {
        @SerialName("publicChannel")
        PUBLIC_CHANNEL,

        @SerialName("hashtagChannel")
        HASHTAG_CHANNEL,

        @SerialName("privateChannel")
        PRIVATE_CHANNEL,

        @SerialName("directMessage")
        DIRECT_MESSAGE,

        @SerialName("room")
        ROOM,
    }

    @Serializable
    data class Key(
        @SerialName("radioID")
        val radioId: Uuid,
        @SerialName("conversationID")
        val conversationId: Uuid,
    )

    data class Conversation(
        val key: Key,
        val kind: Kind,
        val name: String,
        val radioName: String,
        val override: Override,
    )

    @Serializable
    sealed interface Selection {
        @Serializable
        @SerialName("off")
        data object Off : Selection

        @Serializable
        @SerialName("all")
        data object All : Selection

        @Serializable
        @SerialName("fixed")
        data class Fixed(val keys: Set<Key>) : Selection

        val isOn: Boolean get() = this != Off

        fun includes(key: Key): Boolean = when (this) {
            Off -> false
            All -> true
            is Fixed -> key in keys
        }
    }

    @Serializable
    enum class Override(val rawValue: String) {
        @SerialName("inherit")
        INHERIT("inherit"),

        @SerialName("on")
        ON("on"),

        @SerialName("off")
        OFF("off"),
        ;

        companion object {
            fun fromRaw(rawValue: String): Override = entries.firstOrNull { it.rawValue == rawValue } ?: INHERIT
        }
    }

    data class Effective(val isOn: Boolean, val source: Source) {
        enum class Source { TYPE, FIXED_EXCLUSION, EXPLICIT }
    }

    @Serializable
    data class Rule(val id: Uuid = Uuid.random(), val phrase: String, val lookIn: LookIn, val match: Match) {
        @Serializable
        enum class LookIn {
            @SerialName("message")
            MESSAGE,

            @SerialName("sender")
            SENDER,

            @SerialName("messageOrSender")
            MESSAGE_OR_SENDER,
        }

        @Serializable
        enum class Match {
            @SerialName("contains")
            CONTAINS,

            @SerialName("wholeField")
            WHOLE_FIELD,
        }

        val isValid: Boolean get() = phrase.isNotBlank()
    }

    @Serializable
    data class RuleMatch(val rule: Rule, val bodyHighlights: List<Highlight>, val senderHighlights: List<Highlight>) {
        @Serializable
        data class Highlight(val location: Int, val length: Int)
    }

    val isValid: Boolean get() = selections.keys == Kind.entries.toSet() &&
        rules.all { it.isValid } &&
        rules.map { it.id }.distinct().size == rules.size

    fun selection(kind: Kind): Selection = selections[kind] ?: Selection.Off

    fun withSelection(kind: Kind, selection: Selection): TextRulesPreference =
        copy(selections = selections + (kind to selection))

    fun withRule(rule: Rule): TextRulesPreference = copy(rules = rules + rule)

    fun withoutRule(id: Uuid): TextRulesPreference = copy(rules = rules.filterNot { it.id == id })

    fun effective(kind: Kind, key: Key?, override: Override): Effective = when (override) {
        Override.ON -> Effective(true, Effective.Source.EXPLICIT)
        Override.OFF -> Effective(false, Effective.Source.EXPLICIT)
        Override.INHERIT -> when (val selection = selection(kind)) {
            Selection.Off -> Effective(false, Effective.Source.TYPE)
            Selection.All -> Effective(true, Effective.Source.TYPE)
            is Selection.Fixed -> if (key != null && key in selection.keys) {
                Effective(true, Effective.Source.TYPE)
            } else {
                Effective(false, Effective.Source.FIXED_EXCLUSION)
            }
        }
    }

    companion object {
        fun channelKind(isPublic: Boolean, name: String): Kind = when {
            isPublic -> Kind.PUBLIC_CHANNEL
            name.startsWith('#') -> Kind.HASHTAG_CHANNEL
            else -> Kind.PRIVATE_CHANNEL
        }
    }
}
