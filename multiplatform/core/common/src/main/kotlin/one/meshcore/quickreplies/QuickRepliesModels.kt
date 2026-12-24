package one.meshcore.quickreplies

import androidx.compose.runtime.Immutable
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import one.meshcore.model.Uuid
import java.util.UUID

@Serializable
enum class QuickReplyPathSeparator(val rawValue: String) {
    @SerialName("comma")
    COMMA("comma"),

    @SerialName("arrow")
    ARROW("arrow"),

    @SerialName("space")
    SPACE("space"),
    ;

    val separatorText: String
        get() = when (this) {
            COMMA -> ","
            ARROW -> " → "
            SPACE -> " "
        }

    companion object {
        fun fromRaw(raw: String): QuickReplyPathSeparator? = entries.firstOrNull { it.rawValue == raw }
    }
}

@Serializable
enum class QuickReplyZeroHopStyle(val rawValue: String) {
    @SerialName("direct")
    DIRECT("direct"),

    @SerialName("zeroHop")
    ZERO_HOP("zeroHop"),
    ;

    val wireText: String
        get() = when (this) {
            DIRECT -> "direct"
            ZERO_HOP -> "0-hop"
        }

    companion object {
        fun fromRaw(raw: String): QuickReplyZeroHopStyle? = entries.firstOrNull { it.rawValue == raw }
    }
}

@Immutable
@Serializable(with = QuickReplyPathFormatSerializer::class)
data class QuickReplyPathFormat(
    val separator: QuickReplyPathSeparator = QuickReplyPathSeparator.COMMA,
    val uppercaseHex: Boolean = true,
    val zeroHopStyle: QuickReplyZeroHopStyle = QuickReplyZeroHopStyle.DIRECT,
) {
    companion object {
        val DEFAULT = QuickReplyPathFormat(
            separator = QuickReplyPathSeparator.COMMA,
            uppercaseHex = true,
            zeroHopStyle = QuickReplyZeroHopStyle.DIRECT,
        )
    }
}

object QuickReplyPathFormatSerializer : KSerializer<QuickReplyPathFormat> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("QuickReplyPathFormat") {
        element<String>("separator")
        element<Boolean>("uppercaseHex")
        element<String>("zeroHopStyle")
    }

    override fun serialize(encoder: Encoder, value: QuickReplyPathFormat) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("QuickReplyPathFormat requires JSON encoding")
        val obj = buildJsonObject {
            put("separator", value.separator.rawValue)
            put("uppercaseHex", value.uppercaseHex)
            put("zeroHopStyle", value.zeroHopStyle.rawValue)
        }
        jsonEncoder.encodeJsonElement(obj)
    }

    override fun deserialize(decoder: Decoder): QuickReplyPathFormat {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("QuickReplyPathFormat requires JSON decoding")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected QuickReplyPathFormat object")
        val separator = (obj["separator"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.contentOrNull
            ?.let(QuickReplyPathSeparator::fromRaw)
            ?: QuickReplyPathFormat.DEFAULT.separator
        val uppercaseHex = (obj["uppercaseHex"] as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.booleanOrNull
            ?: QuickReplyPathFormat.DEFAULT.uppercaseHex
        val zeroHopStyle = (obj["zeroHopStyle"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.contentOrNull
            ?.let(QuickReplyZeroHopStyle::fromRaw)
            ?: QuickReplyPathFormat.DEFAULT.zeroHopStyle
        return QuickReplyPathFormat(
            separator = separator,
            uppercaseHex = uppercaseHex,
            zeroHopStyle = zeroHopStyle,
        )
    }
}

@Serializable
enum class QuickReplyTemplateKind(val rawValue: String) {
    @SerialName("messageReply")
    MESSAGE_REPLY("messageReply"),

    @SerialName("quickMessage")
    QUICK_MESSAGE("quickMessage"),
    ;

    companion object {
        fun fromRaw(raw: String): QuickReplyTemplateKind? = entries.firstOrNull { it.rawValue == raw }
    }
}

@Serializable
enum class QuickReplyToken(val rawValue: String) {
    @SerialName("path")
    PATH("path"),

    @SerialName("sender")
    SENDER("sender"),

    @SerialName("hops")
    HOPS("hops"),

    @SerialName("snr")
    SNR("snr"),

    @SerialName("rssi")
    RSSI("rssi"),

    @SerialName("lastHop")
    LAST_HOP("lastHop"),

    @SerialName("lastHopName")
    LAST_HOP_NAME("lastHopName"),

    @SerialName("firstHop")
    FIRST_HOP("firstHop"),

    @SerialName("firstHopName")
    FIRST_HOP_NAME("firstHopName"),

    @SerialName("msgTime")
    MSG_TIME("msgTime"),

    @SerialName("arrivals")
    ARRIVALS("arrivals"),

    @SerialName("time")
    TIME("time"),

    @SerialName("utc")
    UTC("utc"),

    @SerialName("date")
    DATE("date"),

    @SerialName("battery")
    BATTERY("battery"),

    @SerialName("voltage")
    VOLTAGE("voltage"),

    @SerialName("region")
    REGION("region"),

    @SerialName("grid")
    GRID("grid"),

    @SerialName("coords")
    COORDS("coords"),

    @SerialName("altitude")
    ALTITUDE("altitude"),
    ;

    val requiresPath: Boolean
        get() = when (this) {
            PATH, HOPS, LAST_HOP, LAST_HOP_NAME, FIRST_HOP, FIRST_HOP_NAME -> true
            SENDER, SNR, RSSI, MSG_TIME, ARRIVALS,
            TIME, UTC, DATE, BATTERY, VOLTAGE, REGION, GRID, COORDS, ALTITUDE,
            -> false
        }

    val requiresMessageContext: Boolean
        get() = when (this) {
            PATH, SENDER, HOPS, SNR, RSSI, LAST_HOP, LAST_HOP_NAME,
            FIRST_HOP, FIRST_HOP_NAME, MSG_TIME, ARRIVALS,
            -> true
            TIME, UTC, DATE, BATTERY, VOLTAGE, REGION, GRID, COORDS, ALTITUDE -> false
        }

    val requiresLocation: Boolean
        get() = when (this) {
            GRID, COORDS, ALTITUDE -> true
            PATH, SENDER, HOPS, SNR, RSSI, LAST_HOP, LAST_HOP_NAME, FIRST_HOP,
            FIRST_HOP_NAME, MSG_TIME, ARRIVALS, TIME, UTC, DATE, BATTERY, VOLTAGE, REGION,
            -> false
        }

    val requiresBattery: Boolean
        get() = when (this) {
            BATTERY, VOLTAGE -> true
            PATH, SENDER, HOPS, SNR, RSSI, LAST_HOP, LAST_HOP_NAME, FIRST_HOP,
            FIRST_HOP_NAME, MSG_TIME, ARRIVALS, TIME, UTC, DATE, REGION, GRID, COORDS, ALTITUDE,
            -> false
        }

    val usesCurrentTime: Boolean
        get() = when (this) {
            TIME, UTC, DATE -> true
            PATH, SENDER, HOPS, SNR, RSSI, LAST_HOP, LAST_HOP_NAME, FIRST_HOP,
            FIRST_HOP_NAME, MSG_TIME, ARRIVALS, BATTERY, VOLTAGE, REGION, GRID, COORDS, ALTITUDE,
            -> false
        }

    val placeholder: String
        get() = "{$rawValue}"

    companion object {
        private val QUICK_MESSAGE_TOKENS: List<QuickReplyToken> = listOf(
            TIME,
            UTC,
            DATE,
            BATTERY,
            VOLTAGE,
            REGION,
            GRID,
            COORDS,
            ALTITUDE,
        )

        fun availableTokens(kind: QuickReplyTemplateKind): List<QuickReplyToken> = when (kind) {
            QuickReplyTemplateKind.QUICK_MESSAGE -> QUICK_MESSAGE_TOKENS
            QuickReplyTemplateKind.MESSAGE_REPLY -> entries
        }

        fun fromRaw(raw: String): QuickReplyToken? = entries.firstOrNull { it.rawValue == raw }
    }
}

@Immutable
@Serializable(with = QuickReplySegmentSerializer::class)
sealed interface QuickReplySegment {
    data class Text(val value: String) : QuickReplySegment

    data class Token(val value: QuickReplyToken) : QuickReplySegment
}

object QuickReplySegmentSerializer : KSerializer<QuickReplySegment> {
    private const val TYPE_TEXT = "text"
    private const val TYPE_TOKEN = "token"

    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("QuickReplySegment") {
        element<String>("type")
        element<String>("value")
    }

    override fun serialize(encoder: Encoder, value: QuickReplySegment) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("QuickReplySegment requires JSON encoding")
        val obj = when (value) {
            is QuickReplySegment.Text -> buildJsonObject {
                put("type", TYPE_TEXT)
                put("value", value.value)
            }
            is QuickReplySegment.Token -> buildJsonObject {
                put("type", TYPE_TOKEN)
                put("value", value.value.rawValue)
            }
        }
        jsonEncoder.encodeJsonElement(obj)
    }

    override fun deserialize(decoder: Decoder): QuickReplySegment {
        val jsonDecoder = decoder as? JsonDecoder
            ?: invalidQuickReplyPayload("QuickReplySegment requires JSON decoding")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: invalidQuickReplyPayload("Expected QuickReplySegment object")
        val type = (obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: invalidQuickReplyPayload("Missing segment type")
        val rawValue = (obj["value"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: invalidQuickReplyPayload("Missing segment value")
        return when (type) {
            TYPE_TEXT -> QuickReplySegment.Text(rawValue)
            TYPE_TOKEN -> QuickReplySegment.Token(
                QuickReplyToken.fromRaw(rawValue)
                    ?: invalidQuickReplyPayload("Unknown QuickReplyToken raw value: $rawValue"),
            )
            else -> invalidQuickReplyPayload("Unknown QuickReplySegment type: $type")
        }
    }
}

@Immutable
@Serializable(with = QuickReplyTemplateSerializer::class)
data class QuickReplyTemplate(
    val id: Uuid = Uuid.random(),
    val kind: QuickReplyTemplateKind,
    val segments: List<QuickReplySegment>,
) {
    constructor(
        id: Uuid = Uuid.random(),
        segments: List<QuickReplySegment>,
    ) : this(
        id = id,
        kind = inferredKind(segments),
        segments = segments,
    )

    val hasContextTokens: Boolean
        get() = segments.any { it is QuickReplySegment.Token }

    val tokens: Set<QuickReplyToken>
        get() = segments.mapNotNull { (it as? QuickReplySegment.Token)?.value }.toSet()

    val requiresPath: Boolean
        get() = segments.any { (it as? QuickReplySegment.Token)?.value?.requiresPath == true }

    val requiresLocation: Boolean
        get() = segments.any { (it as? QuickReplySegment.Token)?.value?.requiresLocation == true }

    val requiresBattery: Boolean
        get() = segments.any { (it as? QuickReplySegment.Token)?.value?.requiresBattery == true }

    val usesCurrentTime: Boolean
        get() = segments.any { (it as? QuickReplySegment.Token)?.value?.usesCurrentTime == true }

    val isEmpty: Boolean
        get() = segments.all { segment ->
            when (segment) {
                is QuickReplySegment.Token -> false
                is QuickReplySegment.Text -> segment.value.trim().isEmpty()
            }
        }

    val plainText: String
        get() = segments.mapNotNull { (it as? QuickReplySegment.Text)?.value }.joinToString(separator = "")

    companion object {
        internal fun inferredKind(segments: List<QuickReplySegment>): QuickReplyTemplateKind {
            val needsContext = segments.any {
                (it as? QuickReplySegment.Token)?.value?.requiresMessageContext == true
            }
            return if (needsContext) {
                QuickReplyTemplateKind.MESSAGE_REPLY
            } else {
                QuickReplyTemplateKind.QUICK_MESSAGE
            }
        }
    }
}

object QuickReplyTemplateSerializer : KSerializer<QuickReplyTemplate> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("QuickReplyTemplate") {
        element<String>("id")
        element<String>("kind")
        element("segments", ListSerializer(QuickReplySegmentSerializer).descriptor)
    }

    override fun serialize(encoder: Encoder, value: QuickReplyTemplate) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("QuickReplyTemplate requires JSON encoding")
        val json = jsonEncoder.json
        val obj = buildJsonObject {
            put("id", value.id.value)
            put("kind", value.kind.rawValue)
            put("segments", json.encodeToJsonElement(ListSerializer(QuickReplySegmentSerializer), value.segments))
        }
        jsonEncoder.encodeJsonElement(obj)
    }

    override fun deserialize(decoder: Decoder): QuickReplyTemplate {
        val jsonDecoder = decoder as? JsonDecoder
            ?: invalidQuickReplyPayload("QuickReplyTemplate requires JSON decoding")
        val json = jsonDecoder.json
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: invalidQuickReplyPayload("Expected QuickReplyTemplate object")
        val rawId = (obj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: invalidQuickReplyPayload("Missing template id")
        val parsedId = try {
            UUID.fromString(rawId)
            Uuid.normalized(rawId)
        } catch (e: IllegalArgumentException) {
            invalidQuickReplyPayload("Invalid template UUID: $rawId", e)
        }
        val segmentsElement = obj["segments"]
            ?: invalidQuickReplyPayload("Missing template segments")
        val segments = json.decodeFromJsonElement(ListSerializer(QuickReplySegmentSerializer), segmentsElement)
        val kindElement = obj["kind"]
        val kind = if (kindElement == null || kindElement !is JsonPrimitive || kindElement.contentOrNull == null) {
            QuickReplyTemplate.inferredKind(segments)
        } else {
            val rawKind = kindElement.takeIf { it.isString }?.contentOrNull
                ?: invalidQuickReplyPayload("Invalid template kind")
            QuickReplyTemplateKind.fromRaw(rawKind)
                ?: invalidQuickReplyPayload("Unknown QuickReplyTemplateKind raw value: $rawKind")
        }
        return QuickReplyTemplate(
            id = parsedId,
            kind = kind,
            segments = segments,
        )
    }
}

@Immutable
@Serializable(with = QuickRepliesPreferencesSerializer::class)
data class QuickRepliesPreferences(val templates: List<QuickReplyTemplate>, val pathFormat: QuickReplyPathFormat) {
    fun replacingUnmodifiedAckSignalTemplate(): QuickRepliesPreferences {
        val replacement = DEFAULT_TEMPLATES.firstOrNull { it.id == ACK_SIGNAL_TEMPLATE_ID } ?: return this
        val index = templates.indexOfFirst {
            it.id == ACK_SIGNAL_TEMPLATE_ID && it.segments == LEGACY_ACK_SIGNAL_SEGMENTS
        }
        if (index < 0) return this
        val updated = templates.toMutableList()
        updated[index] = replacement
        return copy(templates = updated)
    }

    fun encodeJson(): String = QUICK_REPLIES_JSON.encodeToString(serializer(), this)

    companion object {
        private val QUICK_REPLIES_JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }

        val ACK_SIGNAL_TEMPLATE_ID = Uuid.normalized("A1E0B4C2-1002-4D8E-9A11-000000000002")

        val LEGACY_ACK_SIGNAL_SEGMENTS: List<QuickReplySegment> = listOf(
            QuickReplySegment.Text("ack "),
            QuickReplySegment.Token(QuickReplyToken.PATH),
            QuickReplySegment.Text(" ("),
            QuickReplySegment.Token(QuickReplyToken.HOPS),
            QuickReplySegment.Text(", "),
            QuickReplySegment.Token(QuickReplyToken.SNR),
            QuickReplySegment.Text(")"),
        )

        val DEFAULT_TEMPLATES: List<QuickReplyTemplate> = listOf(
            QuickReplyTemplate(
                id = Uuid.normalized("A1E0B4C2-1001-4D8E-9A11-000000000001"),
                kind = QuickReplyTemplateKind.MESSAGE_REPLY,
                segments = listOf(
                    QuickReplySegment.Text("ack, "),
                    QuickReplySegment.Token(QuickReplyToken.PATH),
                ),
            ),
            QuickReplyTemplate(
                id = ACK_SIGNAL_TEMPLATE_ID,
                kind = QuickReplyTemplateKind.MESSAGE_REPLY,
                segments = listOf(
                    QuickReplySegment.Text("ack. "),
                    QuickReplySegment.Token(QuickReplyToken.HOPS),
                    QuickReplySegment.Text(", "),
                    QuickReplySegment.Token(QuickReplyToken.SNR),
                ),
            ),
            QuickReplyTemplate(
                id = Uuid.normalized("A1E0B4C2-1003-4D8E-9A11-000000000003"),
                kind = QuickReplyTemplateKind.MESSAGE_REPLY,
                segments = listOf(
                    QuickReplySegment.Token(QuickReplyToken.SENDER),
                    QuickReplySegment.Text(" heard via "),
                    QuickReplySegment.Token(QuickReplyToken.LAST_HOP),
                ),
            ),
            QuickReplyTemplate(
                id = Uuid.normalized("A1E0B4C2-1004-4D8E-9A11-000000000004"),
                kind = QuickReplyTemplateKind.QUICK_MESSAGE,
                segments = listOf(
                    QuickReplySegment.Text("test"),
                ),
            ),
        )

        val DEFAULT = QuickRepliesPreferences(
            templates = DEFAULT_TEMPLATES,
            pathFormat = QuickReplyPathFormat.DEFAULT,
        )

        fun decodeJson(raw: String): QuickRepliesPreferences = QUICK_REPLIES_JSON.decodeFromString(serializer(), raw)

        fun decodeJsonOrNull(raw: String): QuickRepliesPreferences? = try {
            decodeJson(raw)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

object QuickRepliesPreferencesSerializer : KSerializer<QuickRepliesPreferences> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("QuickRepliesPreferences") {
        element("pathFormat", QuickReplyPathFormatSerializer.descriptor)
        element("templates", ListSerializer(QuickReplyTemplateSerializer).descriptor)
    }

    override fun serialize(encoder: Encoder, value: QuickRepliesPreferences) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("QuickRepliesPreferences requires JSON encoding")
        val json = jsonEncoder.json
        val obj = buildJsonObject {
            put("pathFormat", json.encodeToJsonElement(QuickReplyPathFormatSerializer, value.pathFormat))
            put(
                "templates",
                json.encodeToJsonElement(ListSerializer(QuickReplyTemplateSerializer), value.templates),
            )
        }
        jsonEncoder.encodeJsonElement(obj)
    }

    override fun deserialize(decoder: Decoder): QuickRepliesPreferences {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("QuickRepliesPreferences requires JSON decoding")
        val json = jsonDecoder.json
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected QuickRepliesPreferences object")
        val pathFormat = obj["pathFormat"]?.let { element ->
            try {
                json.decodeFromJsonElement(QuickReplyPathFormatSerializer, element)
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        } ?: QuickReplyPathFormat.DEFAULT

        val templatesArray = obj["templates"] as? JsonArray
        val templates = if (templatesArray != null) {
            templatesArray.mapNotNull { item ->
                try {
                    json.decodeFromJsonElement(QuickReplyTemplateSerializer, item)
                } catch (_: SerializationException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
        } else {
            QuickRepliesPreferences.DEFAULT_TEMPLATES
        }

        return QuickRepliesPreferences(
            templates = templates,
            pathFormat = pathFormat,
        )
    }
}

private fun invalidQuickReplyPayload(message: String, cause: Throwable? = null): Nothing =
    throw SerializationException(message, cause)
