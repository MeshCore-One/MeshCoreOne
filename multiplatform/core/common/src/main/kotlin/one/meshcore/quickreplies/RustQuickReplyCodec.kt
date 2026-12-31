package one.meshcore.quickreplies

import androidx.compose.runtime.Immutable
import one.meshcore.model.PacketPath
import one.meshcore.model.Uuid
import uniffi.mc1_codecs.QuickReplyCodecPathSeparator
import uniffi.mc1_codecs.QuickReplyCodecTemplateKind
import uniffi.mc1_codecs.QuickReplyCodecToken
import uniffi.mc1_codecs.QuickReplyCodecZeroHopStyle
import uniffi.mc1_codecs.QuickReplyEnvironmentInput
import uniffi.mc1_codecs.QuickReplyResolution
import uniffi.mc1_codecs.QuickReplyRoutingInput
import uniffi.mc1_codecs.QuickReplyTokenMetadata
import uniffi.mc1_ffi.allQuickReplyTokens
import uniffi.mc1_ffi.availableQuickReplyTokens
import uniffi.mc1_ffi.decodeQuickRepliesPreferencesJson
import uniffi.mc1_ffi.decodeQuickReplyTemplateJson
import uniffi.mc1_ffi.defaultQuickRepliesPreferences
import uniffi.mc1_ffi.encodeQuickRepliesPreferencesJson
import uniffi.mc1_ffi.encodeQuickReplyTemplateJson
import uniffi.mc1_ffi.formatQuickReplyForEditor
import uniffi.mc1_ffi.makeQuickReplyContextFromRouting
import uniffi.mc1_ffi.makeStandaloneQuickReplyContext
import uniffi.mc1_ffi.measurementSystemForLocale
import uniffi.mc1_ffi.parseQuickReplyText
import uniffi.mc1_ffi.quickReplyTokenMetadata
import uniffi.mc1_ffi.resolveQuickReply
import uniffi.mc1_ffi.resolveQuickReplyDetailed
import uniffi.mc1_ffi.resolveQuickReplySegmentsDetailed
import uniffi.mc1_ffi.sampleQuickReplyContext
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import uniffi.mc1_codecs.MeasurementSystem as RustMeasurementSystem
import uniffi.mc1_codecs.QuickRepliesPreferences as RustQuickRepliesPreferences
import uniffi.mc1_codecs.QuickReplyContext as RustQuickReplyContext
import uniffi.mc1_codecs.QuickReplyPathFormat as RustQuickReplyPathFormat
import uniffi.mc1_codecs.QuickReplySegment as RustQuickReplySegment
import uniffi.mc1_codecs.QuickReplyTemplate as RustQuickReplyTemplate

enum class QuickReplyMeasurementSystem {
    METRIC,
    IMPERIAL,
    ;

    internal fun toFfi(): RustMeasurementSystem = when (this) {
        METRIC -> RustMeasurementSystem.METRIC
        IMPERIAL -> RustMeasurementSystem.IMPERIAL
    }

    companion object {
        fun forLocale(locale: Locale): QuickReplyMeasurementSystem =
            when (measurementSystemForLocale(locale.toLanguageTag())) {
                RustMeasurementSystem.METRIC -> METRIC
                RustMeasurementSystem.IMPERIAL -> IMPERIAL
            }
    }
}

enum class QuickReplyPathSeparator(val rawValue: String) {
    COMMA("comma"),
    ARROW("arrow"),
    SPACE("space"),
    ;

    val separatorText: String
        get() = when (this) {
            COMMA -> ","
            ARROW -> " → "
            SPACE -> " "
        }

    internal fun toFfi(): QuickReplyCodecPathSeparator = when (this) {
        COMMA -> QuickReplyCodecPathSeparator.COMMA
        ARROW -> QuickReplyCodecPathSeparator.ARROW
        SPACE -> QuickReplyCodecPathSeparator.SPACE
    }

    companion object {
        internal fun fromFfi(value: QuickReplyCodecPathSeparator): QuickReplyPathSeparator = when (value) {
            QuickReplyCodecPathSeparator.COMMA -> COMMA
            QuickReplyCodecPathSeparator.ARROW -> ARROW
            QuickReplyCodecPathSeparator.SPACE -> SPACE
        }

        fun fromRaw(raw: String): QuickReplyPathSeparator? = entries.firstOrNull { it.rawValue == raw }
    }
}

enum class QuickReplyZeroHopStyle(val rawValue: String) {
    DIRECT("direct"),
    ZERO_HOP("zeroHop"),
    ;

    val wireText: String
        get() = when (this) {
            DIRECT -> "direct"
            ZERO_HOP -> "0-hop"
        }

    internal fun toFfi(): QuickReplyCodecZeroHopStyle = when (this) {
        DIRECT -> QuickReplyCodecZeroHopStyle.DIRECT
        ZERO_HOP -> QuickReplyCodecZeroHopStyle.ZERO_HOP
    }

    companion object {
        internal fun fromFfi(value: QuickReplyCodecZeroHopStyle): QuickReplyZeroHopStyle = when (value) {
            QuickReplyCodecZeroHopStyle.DIRECT -> DIRECT
            QuickReplyCodecZeroHopStyle.ZERO_HOP -> ZERO_HOP
        }

        fun fromRaw(raw: String): QuickReplyZeroHopStyle? = entries.firstOrNull { it.rawValue == raw }
    }
}

@Immutable
data class QuickReplyPathFormat(
    val separator: QuickReplyPathSeparator = DEFAULT.separator,
    val uppercaseHex: Boolean = DEFAULT.uppercaseHex,
    val zeroHopStyle: QuickReplyZeroHopStyle = DEFAULT.zeroHopStyle,
) {
    internal fun toFfi(): RustQuickReplyPathFormat = RustQuickReplyPathFormat(
        separator = separator.toFfi(),
        uppercaseHex = uppercaseHex,
        zeroHopStyle = zeroHopStyle.toFfi(),
    )

    companion object {
        val DEFAULT: QuickReplyPathFormat = fromFfi(defaultQuickRepliesPreferences().pathFormat)

        internal fun fromFfi(value: RustQuickReplyPathFormat): QuickReplyPathFormat = QuickReplyPathFormat(
            separator = QuickReplyPathSeparator.fromFfi(value.separator),
            uppercaseHex = value.uppercaseHex,
            zeroHopStyle = QuickReplyZeroHopStyle.fromFfi(value.zeroHopStyle),
        )
    }
}

enum class QuickReplyTemplateKind(val rawValue: String) {
    MESSAGE_REPLY("messageReply"),
    QUICK_MESSAGE("quickMessage"),
    ;

    internal fun toFfi(): QuickReplyCodecTemplateKind = when (this) {
        MESSAGE_REPLY -> QuickReplyCodecTemplateKind.MESSAGE_REPLY
        QUICK_MESSAGE -> QuickReplyCodecTemplateKind.QUICK_MESSAGE
    }

    companion object {
        internal fun fromFfi(value: QuickReplyCodecTemplateKind): QuickReplyTemplateKind = when (value) {
            QuickReplyCodecTemplateKind.MESSAGE_REPLY -> MESSAGE_REPLY
            QuickReplyCodecTemplateKind.QUICK_MESSAGE -> QUICK_MESSAGE
        }

        fun fromRaw(raw: String): QuickReplyTemplateKind? = entries.firstOrNull { it.rawValue == raw }
    }
}

enum class QuickReplyToken(val rawValue: String) {
    PATH("path"),
    SENDER("sender"),
    HOPS("hops"),
    SNR("snr"),
    RSSI("rssi"),
    LAST_HOP("lastHop"),
    LAST_HOP_NAME("lastHopName"),
    FIRST_HOP("firstHop"),
    FIRST_HOP_NAME("firstHopName"),
    MSG_TIME("msgTime"),
    ARRIVALS("arrivals"),
    TIME("time"),
    UTC("utc"),
    DATE("date"),
    BATTERY("battery"),
    VOLTAGE("voltage"),
    REGION("region"),
    GRID("grid"),
    COORDS("coords"),
    ALTITUDE("altitude"),
    ;

    private val metadata: QuickReplyTokenMetadata
        get() = quickReplyTokenMetadata(toFfi())

    val requiresPath: Boolean get() = metadata.requiresPath
    val requiresMessageContext: Boolean get() = metadata.requiresMessageContext
    val requiresLocation: Boolean get() = metadata.requiresLocation
    val requiresBattery: Boolean get() = metadata.requiresBattery
    val usesCurrentTime: Boolean get() = metadata.usesCurrentTime
    val placeholder: String get() = metadata.placeholder

    @Suppress("CyclomaticComplexMethod")
    internal fun toFfi(): QuickReplyCodecToken = when (this) {
        PATH -> QuickReplyCodecToken.PATH
        SENDER -> QuickReplyCodecToken.SENDER
        HOPS -> QuickReplyCodecToken.HOPS
        SNR -> QuickReplyCodecToken.SNR
        RSSI -> QuickReplyCodecToken.RSSI
        LAST_HOP -> QuickReplyCodecToken.LAST_HOP
        LAST_HOP_NAME -> QuickReplyCodecToken.LAST_HOP_NAME
        FIRST_HOP -> QuickReplyCodecToken.FIRST_HOP
        FIRST_HOP_NAME -> QuickReplyCodecToken.FIRST_HOP_NAME
        MSG_TIME -> QuickReplyCodecToken.MSG_TIME
        ARRIVALS -> QuickReplyCodecToken.ARRIVALS
        TIME -> QuickReplyCodecToken.TIME
        UTC -> QuickReplyCodecToken.UTC
        DATE -> QuickReplyCodecToken.DATE
        BATTERY -> QuickReplyCodecToken.BATTERY
        VOLTAGE -> QuickReplyCodecToken.VOLTAGE
        REGION -> QuickReplyCodecToken.REGION
        GRID -> QuickReplyCodecToken.GRID
        COORDS -> QuickReplyCodecToken.COORDS
        ALTITUDE -> QuickReplyCodecToken.ALTITUDE
    }

    companion object {
        @Suppress("CyclomaticComplexMethod")
        internal fun fromFfi(value: QuickReplyCodecToken): QuickReplyToken = when (value) {
            QuickReplyCodecToken.PATH -> PATH
            QuickReplyCodecToken.SENDER -> SENDER
            QuickReplyCodecToken.HOPS -> HOPS
            QuickReplyCodecToken.SNR -> SNR
            QuickReplyCodecToken.RSSI -> RSSI
            QuickReplyCodecToken.LAST_HOP -> LAST_HOP
            QuickReplyCodecToken.LAST_HOP_NAME -> LAST_HOP_NAME
            QuickReplyCodecToken.FIRST_HOP -> FIRST_HOP
            QuickReplyCodecToken.FIRST_HOP_NAME -> FIRST_HOP_NAME
            QuickReplyCodecToken.MSG_TIME -> MSG_TIME
            QuickReplyCodecToken.ARRIVALS -> ARRIVALS
            QuickReplyCodecToken.TIME -> TIME
            QuickReplyCodecToken.UTC -> UTC
            QuickReplyCodecToken.DATE -> DATE
            QuickReplyCodecToken.BATTERY -> BATTERY
            QuickReplyCodecToken.VOLTAGE -> VOLTAGE
            QuickReplyCodecToken.REGION -> REGION
            QuickReplyCodecToken.GRID -> GRID
            QuickReplyCodecToken.COORDS -> COORDS
            QuickReplyCodecToken.ALTITUDE -> ALTITUDE
        }

        val orderedTokens: List<QuickReplyToken>
            get() = allQuickReplyTokens().map(::fromFfi)

        fun availableTokens(kind: QuickReplyTemplateKind): List<QuickReplyToken> =
            availableQuickReplyTokens(kind.toFfi()).map(::fromFfi)

        fun fromRaw(raw: String): QuickReplyToken? = entries.firstOrNull { it.rawValue == raw }
    }
}

@Immutable
sealed interface QuickReplySegment {
    data class Text(val value: String) : QuickReplySegment

    data class Token(val value: QuickReplyToken) : QuickReplySegment
}

private fun QuickReplySegment.toFfi(): RustQuickReplySegment = when (this) {
    is QuickReplySegment.Text -> RustQuickReplySegment.Text(value)
    is QuickReplySegment.Token -> RustQuickReplySegment.Token(value.toFfi())
}

private fun RustQuickReplySegment.toDomain(): QuickReplySegment = when (this) {
    is RustQuickReplySegment.Text -> QuickReplySegment.Text(value)
    is RustQuickReplySegment.Token -> QuickReplySegment.Token(QuickReplyToken.fromFfi(value))
}

@Immutable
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

    fun encodeJson(): String = encodeQuickReplyTemplateJson(toFfi())

    internal fun toFfi(): RustQuickReplyTemplate = RustQuickReplyTemplate(
        id = id.value,
        kind = kind.toFfi(),
        segments = segments.map { it.toFfi() },
    )

    companion object {
        fun decodeJson(raw: String): QuickReplyTemplate? = decodeQuickReplyTemplateJson(raw)?.let(::fromFfi)

        internal fun fromFfi(value: RustQuickReplyTemplate): QuickReplyTemplate = QuickReplyTemplate(
            id = runCatching { Uuid.normalized(value.id) }.getOrElse { Uuid.random() },
            kind = QuickReplyTemplateKind.fromFfi(value.kind),
            segments = value.segments.map { it.toDomain() },
        )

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

@Immutable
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

    fun encodeJson(): String = encodeQuickRepliesPreferencesJson(toFfi())

    internal fun toFfi(): RustQuickRepliesPreferences = RustQuickRepliesPreferences(
        templates = templates.map { it.toFfi() },
        pathFormat = pathFormat.toFfi(),
    )

    companion object {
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

        val DEFAULT: QuickRepliesPreferences
            get() = fromFfi(defaultQuickRepliesPreferences())

        val DEFAULT_TEMPLATES: List<QuickReplyTemplate>
            get() = DEFAULT.templates

        fun decodeJson(raw: String): QuickRepliesPreferences =
            decodeJsonOrNull(raw) ?: throw IllegalArgumentException("Invalid quick replies preferences JSON")

        fun decodeJsonOrNull(raw: String): QuickRepliesPreferences? =
            decodeQuickRepliesPreferencesJson(raw)?.let(::fromFfi)

        internal fun fromFfi(value: RustQuickRepliesPreferences): QuickRepliesPreferences = QuickRepliesPreferences(
            templates = value.templates.map(QuickReplyTemplate::fromFfi),
            pathFormat = QuickReplyPathFormat.fromFfi(value.pathFormat),
        )
    }
}

@Immutable
data class QuickReplyEnvironment(
    val hasConnectedRadio: Boolean = false,
    val batteryPercent: Int? = null,
    val batteryVoltage: Double? = null,
    val region: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val altitudeMeters: Double? = null,
    val now: Instant = Instant.now(),
    val zoneId: ZoneId = ZoneId.systemDefault(),
    val locale: Locale = Locale.getDefault(),
) {
    internal fun toFfi(): QuickReplyEnvironmentInput = QuickReplyEnvironmentInput(
        hasConnectedRadio = hasConnectedRadio,
        batteryPercent = batteryPercent,
        batteryVoltage = batteryVoltage,
        region = region,
        latitude = latitude,
        longitude = longitude,
        altitudeMeters = altitudeMeters,
        nowUnixSeconds = now.epochSecond,
        nowUtcOffsetSeconds = zoneId.rules.getOffset(now).totalSeconds,
        measurementSystem = QuickReplyMeasurementSystem.forLocale(locale).toFfi(),
    )
}

@Immutable
data class QuickReplyRouting(
    val senderName: String? = null,
    val isFloodRouted: Boolean = false,
    val pathHops: List<String> = emptyList(),
    val isZeroHop: Boolean = false,
    val isPathUnavailable: Boolean = false,
    val snr: Double? = null,
    val rssi: Int? = null,
    val messageReceivedAt: Instant? = null,
    val arrivalCount: Int? = null,
    val firstHopName: String? = null,
    val lastHopName: String? = null,
) {
    internal fun toFfi(zoneId: ZoneId): QuickReplyRoutingInput = QuickReplyRoutingInput(
        senderName = senderName,
        isFloodRouted = isFloodRouted,
        pathHops = pathHops,
        isZeroHop = isZeroHop,
        isPathUnavailable = isPathUnavailable,
        snr = snr,
        rssi = rssi,
        messageReceivedAtUnixSeconds = messageReceivedAt?.epochSecond,
        messageReceivedAtUtcOffsetSeconds = messageReceivedAt?.let { zoneId.rules.getOffset(it).totalSeconds },
        arrivalCount = arrivalCount,
        firstHopName = firstHopName,
        lastHopName = lastHopName,
    )
}

@Immutable
class QuickReplyContext internal constructor(internal val ffiValue: RustQuickReplyContext) {
    val hasMessageContext: Boolean get() = ffiValue.hasMessageContext
    val senderName: String? get() = ffiValue.senderName
    val pathHops: List<String> get() = ffiValue.pathHops
    val isZeroHop: Boolean get() = ffiValue.isZeroHop
    val isPathUnavailable: Boolean get() = ffiValue.isPathUnavailable
    val snr: Double? get() = ffiValue.snr
    val rssi: Int? get() = ffiValue.rssi
    val arrivalCount: Int? get() = ffiValue.arrivalCount
    val firstHopName: String? get() = ffiValue.firstHopName
    val lastHopName: String? get() = ffiValue.lastHopName
    val hasConnectedRadio: Boolean get() = ffiValue.hasConnectedRadio
    val batteryPercent: Int? get() = ffiValue.batteryPercent
    val batteryVoltage: Double? get() = ffiValue.batteryVoltage
    val region: String? get() = ffiValue.region
    val latitude: Double? get() = ffiValue.latitude
    val longitude: Double? get() = ffiValue.longitude
    val altitudeMeters: Double? get() = ffiValue.altitudeMeters

    override fun equals(other: Any?): Boolean =
        this === other || (other is QuickReplyContext && ffiValue == other.ffiValue)

    override fun hashCode(): Int = ffiValue.hashCode()

    override fun toString(): String = "QuickReplyContext($ffiValue)"

    companion object {
        fun fromRouting(
            routing: QuickReplyRouting,
            environment: QuickReplyEnvironment = QuickReplyEnvironment(),
        ): QuickReplyContext = QuickReplyContext(
            makeQuickReplyContextFromRouting(
                routing = routing.toFfi(environment.zoneId),
                environment = environment.toFfi(),
            ),
        )

        fun fromPacketPath(
            senderName: String? = null,
            packetPath: PacketPath?,
            formattedHops: List<String> = emptyList(),
            snr: Double? = null,
            rssi: Int? = null,
            messageReceivedAt: Instant? = null,
            arrivalCount: Int? = null,
            firstHopName: String? = null,
            lastHopName: String? = null,
            environment: QuickReplyEnvironment = QuickReplyEnvironment(),
        ): QuickReplyContext {
            val flood = packetPath as? PacketPath.TraversedFloodHops
            val isZeroHop = flood != null && flood.hopCount == 0
            return fromRouting(
                routing = QuickReplyRouting(
                    senderName = senderName,
                    isFloodRouted = flood != null,
                    pathHops = if (flood != null && !isZeroHop) formattedHops else emptyList(),
                    isZeroHop = isZeroHop,
                    isPathUnavailable = flood == null,
                    snr = snr,
                    rssi = rssi,
                    messageReceivedAt = messageReceivedAt,
                    arrivalCount = arrivalCount,
                    firstHopName = firstHopName,
                    lastHopName = lastHopName,
                ),
                environment = environment,
            )
        }

        fun standalone(environment: QuickReplyEnvironment = QuickReplyEnvironment()): QuickReplyContext =
            QuickReplyContext(makeStandaloneQuickReplyContext(environment = environment.toFfi()))

        fun sample(
            kind: QuickReplyTemplateKind,
            zoneId: ZoneId = ZoneId.systemDefault(),
            locale: Locale = Locale.getDefault(),
        ): QuickReplyContext = QuickReplyContext(
            sampleQuickReplyContext(
                kind = kind.toFfi(),
                utcOffsetSeconds = zoneId.rules.getOffset(Instant.now()).totalSeconds,
                measurementSystem = QuickReplyMeasurementSystem.forLocale(locale).toFfi(),
            ),
        )
    }
}

object QuickReplyTextCodec {
    fun formatForEditor(segments: List<QuickReplySegment>): String =
        formatQuickReplyForEditor(segments.map { it.toFfi() })

    fun parse(text: String, allowedTokens: List<QuickReplyToken> = QuickReplyToken.entries): List<QuickReplySegment> {
        val allowed = if (allowedTokens.toSet().size == QuickReplyToken.entries.size) {
            null
        } else {
            allowedTokens.map { it.toFfi() }
        }
        return parseQuickReplyText(text = text, allowedTokens = allowed).map { it.toDomain() }
    }
}

object QuickReplyResolver {
    @Immutable
    sealed interface Resolution {
        val text: String?
            get() = null

        data class Resolved(override val text: String) : Resolution

        data class Unavailable(val missingToken: QuickReplyToken?) : Resolution

        companion object {
            internal fun fromFfi(value: QuickReplyResolution): Resolution = when (value) {
                is QuickReplyResolution.Resolved -> Resolved(value.text)
                is QuickReplyResolution.Unavailable -> Unavailable(value.missingToken?.let(QuickReplyToken::fromFfi))
            }
        }
    }

    fun resolve(template: QuickReplyTemplate, context: QuickReplyContext, format: QuickReplyPathFormat): String? =
        resolveQuickReply(
            template = template.toFfi(),
            context = context.ffiValue,
            format = format.toFfi(),
        )

    fun resolveDetailed(
        template: QuickReplyTemplate,
        context: QuickReplyContext,
        format: QuickReplyPathFormat,
    ): Resolution = Resolution.fromFfi(
        resolveQuickReplyDetailed(
            template = template.toFfi(),
            context = context.ffiValue,
            format = format.toFfi(),
        ),
    )

    fun resolveSegmentsDetailed(
        segments: List<QuickReplySegment>,
        context: QuickReplyContext,
        format: QuickReplyPathFormat,
    ): Resolution = Resolution.fromFfi(
        resolveQuickReplySegmentsDetailed(
            segments = segments.map { it.toFfi() },
            context = context.ffiValue,
            format = format.toFfi(),
        ),
    )
}
