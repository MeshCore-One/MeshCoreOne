package one.meshcore.quickreplies

import androidx.compose.runtime.Immutable
import one.meshcore.chat.text.MentionUtilities
import one.meshcore.map.MaidenheadLocator
import one.meshcore.remotenode.LocationReportFormat
import one.meshcore.remotenode.MeasurementSystem
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.round

object QuickReplyResolver {
    @Immutable
    sealed interface Resolution {
        val text: String?
            get() = null

        data class Resolved(override val text: String) : Resolution

        data class Unavailable(val missingToken: QuickReplyToken?) : Resolution
    }

    private const val SINGULAR_HOP_COUNT = 1
    private const val SINGULAR_HOP_LABEL = "hop"
    private const val PLURAL_HOP_LABEL = "hops"
    private const val SNR_SCALE = 10.0
    private const val MIN_LATITUDE = -90.0
    private const val MAX_LATITUDE = 90.0
    private const val MIN_LONGITUDE = -180.0
    private const val MAX_LONGITUDE = 180.0

    private val CLOCK_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    private val ISO_DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

    fun resolve(template: QuickReplyTemplate, context: QuickReplyContext, format: QuickReplyPathFormat): String? =
        resolveDetailed(template, context, format).text

    fun resolveDetailed(
        template: QuickReplyTemplate,
        context: QuickReplyContext,
        format: QuickReplyPathFormat,
    ): Resolution {
        val output = StringBuilder()
        for (segment in template.segments) {
            when (segment) {
                is QuickReplySegment.Text -> output.append(segment.value)
                is QuickReplySegment.Token -> {
                    val resolved = resolveToken(segment.value, context, format)
                        ?: return Resolution.Unavailable(segment.value)
                    output.append(resolved)
                }
            }
        }
        val trimmed = output.toString().trim()
        if (trimmed.isEmpty()) return Resolution.Unavailable(null)
        return Resolution.Resolved(trimmed)
    }

    fun maidenheadGrid(latitude: Double, longitude: Double): String? =
        MaidenheadLocator.encode(latitude, longitude, MaidenheadLocator.Precision.SUBSQUARE)

    private fun resolveToken(
        token: QuickReplyToken,
        context: QuickReplyContext,
        format: QuickReplyPathFormat,
    ): String? = if (token.requiresMessageContext) {
        resolveMessageToken(token, context, format)
    } else {
        resolveSharedToken(token, context)
    }

    private fun resolveMessageToken(
        token: QuickReplyToken,
        context: QuickReplyContext,
        format: QuickReplyPathFormat,
    ): String? {
        if (!context.hasMessageContext) return null
        return when (token) {
            QuickReplyToken.PATH -> resolvePath(context, format)
            QuickReplyToken.HOPS -> {
                if (context.isPathUnavailable) return null
                if (context.isZeroHop || context.pathHops.isEmpty()) {
                    formatHopCount(0)
                } else {
                    formatHopCount(context.pathHops.size)
                }
            }
            QuickReplyToken.FIRST_HOP -> resolveSingleHop(context.pathHops.firstOrNull(), context, format)
            QuickReplyToken.LAST_HOP -> resolveSingleHop(context.pathHops.lastOrNull(), context, format)
            QuickReplyToken.FIRST_HOP_NAME ->
                resolveNamedHop(context.firstHopName, context.pathHops.firstOrNull(), context, format)
            QuickReplyToken.LAST_HOP_NAME ->
                resolveNamedHop(context.lastHopName, context.pathHops.lastOrNull(), context, format)
            QuickReplyToken.SENDER -> trimmedNonEmpty(context.senderName)?.let(MentionUtilities::createMention)
            QuickReplyToken.SNR -> context.snr?.takeIf { it.isFinite() }?.let(::formatSnr)
            QuickReplyToken.RSSI -> context.rssi?.let { "$it dBm" }
            QuickReplyToken.MSG_TIME -> context.messageReceivedAt?.let { formatClockTime(it, context.zoneId) }
            QuickReplyToken.ARRIVALS -> context.arrivalCount?.takeIf { it > 0 }?.toString()
            QuickReplyToken.TIME,
            QuickReplyToken.UTC,
            QuickReplyToken.DATE,
            QuickReplyToken.BATTERY,
            QuickReplyToken.VOLTAGE,
            QuickReplyToken.REGION,
            QuickReplyToken.GRID,
            QuickReplyToken.COORDS,
            QuickReplyToken.ALTITUDE,
            -> null
        }
    }

    private fun resolveSharedToken(token: QuickReplyToken, context: QuickReplyContext): String? = when (token) {
        QuickReplyToken.TIME -> formatClockTime(context.now, context.zoneId)
        QuickReplyToken.UTC -> "${formatClockTime(context.now, ZoneOffset.UTC)}Z"
        QuickReplyToken.DATE -> formatIsoDate(context.now, context.zoneId)
        QuickReplyToken.BATTERY -> context.batteryPercent?.let { "$it%" }
        QuickReplyToken.VOLTAGE -> context.batteryVoltage?.takeIf { it.isFinite() }?.let {
            String.format(Locale.US, "%.2fV", it)
        }
        QuickReplyToken.REGION -> trimmedNonEmpty(context.region)
        QuickReplyToken.GRID -> {
            val lat = context.latitude ?: return null
            val lon = context.longitude ?: return null
            maidenheadGrid(lat, lon)
        }
        QuickReplyToken.COORDS -> {
            val lat = context.latitude ?: return null
            val lon = context.longitude ?: return null
            if (!isValidCoordinate(lat, lon)) return null
            String.format(Locale.US, "%.6f, %.6f", lat, lon)
        }
        QuickReplyToken.ALTITUDE ->
            context.altitudeMeters?.takeIf { it.isFinite() }?.let { formatAltitude(it, context.locale) }
        QuickReplyToken.PATH,
        QuickReplyToken.SENDER,
        QuickReplyToken.HOPS,
        QuickReplyToken.SNR,
        QuickReplyToken.RSSI,
        QuickReplyToken.LAST_HOP,
        QuickReplyToken.LAST_HOP_NAME,
        QuickReplyToken.FIRST_HOP,
        QuickReplyToken.FIRST_HOP_NAME,
        QuickReplyToken.MSG_TIME,
        QuickReplyToken.ARRIVALS,
        -> null
    }

    private fun resolvePath(context: QuickReplyContext, format: QuickReplyPathFormat): String? {
        if (context.isPathUnavailable) return null
        if (context.isZeroHop || context.pathHops.isEmpty()) {
            return format.zeroHopStyle.wireText
        }
        return context.pathHops.joinToString(separator = format.separator.separatorText) { hop ->
            formatHex(hop, format.uppercaseHex)
        }
    }

    private fun resolveSingleHop(hop: String?, context: QuickReplyContext, format: QuickReplyPathFormat): String? {
        if (context.isPathUnavailable || context.isZeroHop || hop == null) return null
        return formatHex(hop, format.uppercaseHex)
    }

    private fun resolveNamedHop(
        name: String?,
        fallbackHop: String?,
        context: QuickReplyContext,
        format: QuickReplyPathFormat,
    ): String? {
        if (context.isPathUnavailable || context.isZeroHop || fallbackHop == null) return null
        return trimmedNonEmpty(name) ?: formatHex(fallbackHop, format.uppercaseHex)
    }

    private fun trimmedNonEmpty(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() }

    private fun isValidCoordinate(latitude: Double, longitude: Double): Boolean = latitude.isFinite() &&
        longitude.isFinite() &&
        latitude in MIN_LATITUDE..MAX_LATITUDE &&
        longitude in MIN_LONGITUDE..MAX_LONGITUDE

    private fun formatHex(hop: String, uppercase: Boolean): String =
        if (uppercase) hop.uppercase(Locale.ROOT) else hop.lowercase(Locale.ROOT)

    private fun formatClockTime(instant: Instant, zoneId: ZoneId): String =
        CLOCK_FORMATTER.format(instant.atZone(zoneId))

    private fun formatIsoDate(instant: Instant, zoneId: ZoneId): String =
        ISO_DATE_FORMATTER.format(instant.atZone(zoneId))

    private fun formatAltitude(meters: Double, locale: Locale): String {
        val system = MeasurementSystem.forLocaleRegion(locale.country)
        return LocationReportFormat.altitude(meters, system)
    }

    private fun formatHopCount(count: Int): String {
        val label = if (count == SINGULAR_HOP_COUNT) SINGULAR_HOP_LABEL else PLURAL_HOP_LABEL
        return "$count $label"
    }

    private fun formatSnr(snr: Double): String {
        val rounded = round(snr * SNR_SCALE) / SNR_SCALE
        if (rounded == 0.0) return "0.0 dB"
        val sign = if (rounded > 0.0) "+" else ""
        return "$sign${String.format(Locale.US, "%.1f", rounded)} dB"
    }
}

object QuickReplyTextCodec {
    private val tokensByLowercaseName: Map<String, QuickReplyToken> =
        QuickReplyToken.entries.associateBy { it.rawValue.lowercase(Locale.ROOT) }

    fun formatForEditor(segments: List<QuickReplySegment>): String = buildString {
        for (segment in segments) {
            when (segment) {
                is QuickReplySegment.Text -> append(segment.value)
                is QuickReplySegment.Token -> append(segment.value.placeholder)
            }
        }
    }

    fun parse(text: String, allowedTokens: List<QuickReplyToken> = QuickReplyToken.entries): List<QuickReplySegment> {
        val allowedSet: Set<QuickReplyToken>? = if (allowedTokens.size == QuickReplyToken.entries.size) {
            null
        } else {
            allowedTokens.toSet()
        }
        val segments = mutableListOf<QuickReplySegment>()
        val literalBuffer = StringBuilder()

        fun flushLiteral() {
            if (literalBuffer.isEmpty()) return
            val chunk = literalBuffer.toString()
            literalBuffer.setLength(0)
            val last = segments.lastOrNull()
            if (last is QuickReplySegment.Text) {
                segments[segments.lastIndex] = QuickReplySegment.Text(last.value + chunk)
            } else {
                segments.add(QuickReplySegment.Text(chunk))
            }
        }

        var cursor = 0
        while (cursor < text.length) {
            val ch = text[cursor]
            if (ch == '{') {
                val closing = text.indexOf('}', startIndex = cursor + 1)
                if (closing != -1) {
                    val candidate = text.substring(cursor + 1, closing)
                    val token = matchToken(candidate, allowedSet)
                    if (token != null) {
                        flushLiteral()
                        segments.add(QuickReplySegment.Token(token))
                        cursor = closing + 1
                        continue
                    }
                }
            }
            literalBuffer.append(ch)
            cursor += 1
        }
        flushLiteral()
        return segments
    }

    private fun matchToken(raw: String, allowedSet: Set<QuickReplyToken>?): QuickReplyToken? {
        val token = tokensByLowercaseName[raw.lowercase(Locale.ROOT)] ?: return null
        if (allowedSet != null && token !in allowedSet) return null
        return token
    }
}
