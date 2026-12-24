package one.meshcore.remotenode

import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RemoteNodeSessionDto
import one.meshcore.chat.ui.TimestampFormatter
import one.meshcore.chat.ui.toTimestampEpochSecondOrNull
import one.meshcore.map.LatLng
import one.meshcore.model.NotificationLevel
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.toUppercaseHex
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToLong

enum class CLIOutputType {
    COMMAND,
    RESPONSE,
    ERROR,
    SUCCESS,
}

data class CLIOutputLine(val id: Long, val text: String, val type: CLIOutputType)

fun List<CLIOutputLine>.responseBlock(line: CLIOutputLine): String {
    val index = indexOfFirst { it.id == line.id }
    if (index < 0) return line.text
    return if (line.type == CLIOutputType.COMMAND) {
        val marker = line.text.indexOf("> ")
        if (marker >= 0) line.text.substring(marker + 2) else line.text
    } else {
        var start = index
        while (start > 0 && this[start - 1].type != CLIOutputType.COMMAND) start--
        var end = index
        while (end < size - 1 && this[end + 1].type != CLIOutputType.COMMAND) end++
        subList(start, end + 1)
            .joinToString("\n") { if (it.text.startsWith("> ")) it.text.substring(2) else it.text }
    }
}

data class NodeCliMessages(
    val bannerConnected: (name: String) -> String,
    val bannerHint: String,
    val cancelled: String,
    val rebootSent: String,
    val powerOffSent: String,
    val promptSuffix: String,
    val help: List<String>,
)

private const val FORMAT_FIXED_RADIX_TEN = 10L
private const val MAX_DECIMAL_DIGITS = 18

fun formatFixed(
    value: Double,
    fractionDigits: Int,
    rounding: FixedRoundingMode = FixedRoundingMode.HALF_EVEN,
    preserveNegativeZero: Boolean = false,
): String {
    if (!value.isFinite()) return value.toString()
    if (fractionDigits <= 0) {
        if (abs(value) >= Long.MAX_VALUE.toDouble()) return value.toString()
        val scaled = scaleRounded(value, rounding)
        val prefix = if (scaled == 0L && preserveNegativeZero && value < 0.0) "-" else ""
        return "$prefix$scaled"
    }
    val digits = fractionDigits.coerceAtMost(MAX_DECIMAL_DIGITS)
    val scale = pow10(digits)
    val scaledInput = value * scale
    if (!scaledInput.isFinite() || abs(scaledInput) >= Long.MAX_VALUE.toDouble()) {
        return value.toString()
    }
    val scaled = scaleRounded(scaledInput, rounding)
    val negative = scaled < 0L || (preserveNegativeZero && value < 0.0)
    val whole = abs(scaled / scale)
    val frac = abs(scaled % scale).toString().padStart(digits, '0')
    val sign = if (negative) "-" else ""
    return "$sign$whole.$frac"
}

private fun scaleRounded(value: Double, mode: FixedRoundingMode): Long = when (mode) {
    FixedRoundingMode.HALF_EVEN -> round(value).toLong()
    FixedRoundingMode.HALF_UP -> value.roundToLong()
    FixedRoundingMode.HALF_AWAY_FROM_ZERO -> {
        val mag = abs(value).roundToLong()
        if (value < 0.0) -mag else mag
    }
    FixedRoundingMode.TRUNCATE_TOWARD_ZERO -> value.toLong()
}

private fun pow10(n: Int): Long {
    var result = 1L
    repeat(n) { result *= FORMAT_FIXED_RADIX_TEN }
    return result
}

enum class FixedRoundingMode {
    HALF_EVEN,
    HALF_UP,
    HALF_AWAY_FROM_ZERO,
    TRUNCATE_TOWARD_ZERO,
}

fun formatAbbreviatedDateTime(epochSeconds: Long): String {
    val formatter = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT, FormatStyle.SHORT)
        .withLocale(Locale.getDefault())
        .withZone(ZoneId.systemDefault())
    return formatter.format(Instant.ofEpochSecond(epochSeconds))
}

fun formatGroupedNumber(value: Double, fractionDigits: Int, language: String, region: String): String {
    val digits = fractionDigits.coerceAtLeast(0)
    val languageTag = localeLanguageTag(language, region)
    val format = NumberFormat.getNumberInstance(Locale.forLanguageTag(languageTag))
    format.minimumFractionDigits = digits
    format.maximumFractionDigits = digits
    format.isGroupingUsed = true
    if (format is DecimalFormat) format.roundingMode = RoundingMode.HALF_UP
    return format.format(value)
}

private fun localeLanguageTag(language: String, region: String): String {
    val languageCode = language.trim().ifEmpty { UNKNOWN_LOCALE_LANGUAGE }
    val regionCode = region.trim()
    return if (regionCode.isEmpty()) languageCode else "$languageCode-$regionCode"
}

private const val UNKNOWN_LOCALE_LANGUAGE = "und"

data class LocalizedLengthSymbols(val kilometer: String, val meter: String, val mile: String, val foot: String) {
    companion object {
        val LATIN = LocalizedLengthSymbols(
            kilometer = "km",
            meter = "m",
            mile = "mi",
            foot = "ft",
        )
    }
}

fun NodeStatusSnapshotDto.validCoordinate(): LatLng? {
    val lat = latitude ?: return null
    val lon = longitude ?: return null
    if (!NodeLocationFix.isValidFix(lat, lon)) return null
    return LatLng(lat, lon)
}

enum class RecencyUnit { SECONDS, MINUTES, HOURS, DAYS }

data class Recency(val unit: RecencyUnit, val value: Int)

object LocationReportFormat {
    const val SEPARATOR = " · "

    private const val COORDINATE_DECIMALS = 4

    private const val SECONDS_PER_MINUTE = 60.0
    private const val SECONDS_PER_HOUR = 3600.0
    private const val SECONDS_PER_DAY = 86_400.0

    fun relativeRecency(deltaSeconds: Double): Recency {
        val delta = deltaSeconds.coerceAtLeast(0.0)
        return when {
            delta < SECONDS_PER_MINUTE -> Recency(RecencyUnit.SECONDS, delta.toInt())
            delta < SECONDS_PER_HOUR -> Recency(RecencyUnit.MINUTES, (delta / SECONDS_PER_MINUTE).toInt())
            delta < SECONDS_PER_DAY -> Recency(RecencyUnit.HOURS, (delta / SECONDS_PER_HOUR).toInt())
            else -> Recency(RecencyUnit.DAYS, (delta / SECONDS_PER_DAY).toInt())
        }
    }

    fun coordinates(latitude: Double, longitude: Double): String = "${fixed(latitude)}, ${fixed(longitude)}"

    fun altitude(
        meters: Double,
        system: MeasurementSystem = MeasurementSystem.METRIC,
        symbols: LocalizedLengthSymbols = LocalizedLengthSymbols.LATIN,
    ): String {
        val converted = LPPSensorType.ALTITUDE.convertedValue(meters, system)
        val unit = LPPSensorType.ALTITUDE.localizedUnitSymbol(system, symbols)
        return "${converted.roundToLong()} $unit"
    }

    fun absoluteTime(epochSeconds: Double, formatter: TimestampFormatter): String {
        val epoch = epochSeconds.toTimestampEpochSecondOrNull() ?: return formatter.unavailable
        return formatter.monthDayClock(epoch) ?: formatter.unavailable
    }

    private fun fixed(value: Double): String = formatFixed(
        value = value,
        fractionDigits = COORDINATE_DECIMALS,
        rounding = FixedRoundingMode.HALF_AWAY_FROM_ZERO,
        preserveNegativeZero = true,
    )
}

fun locationReports(snapshots: List<NodeStatusSnapshotDto>): List<NodeStatusSnapshotDto> =
    snapshots.filter { it.validCoordinate() != null }.reversed()

enum class NodeAuthPurpose {
    JOIN,
    MANAGE,
    TELEMETRY,
    WATCHLIST,
}

enum class PostLoginDestination {
    ROOM,
    SETTINGS,
    STATUS,
    DISMISS,
}

fun postLoginDestination(role: RemoteNodeRole, isAdmin: Boolean, purpose: NodeAuthPurpose): PostLoginDestination {
    if (purpose == NodeAuthPurpose.WATCHLIST) {
        return PostLoginDestination.DISMISS
    }
    if (purpose == NodeAuthPurpose.TELEMETRY) {
        return PostLoginDestination.STATUS
    }
    if (purpose == NodeAuthPurpose.JOIN) {
        return if (role == RemoteNodeRole.ROOM_SERVER) {
            PostLoginDestination.ROOM
        } else {
            PostLoginDestination.STATUS
        }
    }
    return if (isAdmin) PostLoginDestination.SETTINGS else PostLoginDestination.STATUS
}

data class NodeLocationFix(val latitude: Double, val longitude: Double, val altitude: Double? = null) {
    companion object {
        private val ALTITUDE_RANGE = -500.0..10_000.0
        private val LATITUDE_RANGE = -90.0..90.0
        private val LONGITUDE_RANGE = -180.0..180.0

        fun isValidFix(latitude: Double, longitude: Double): Boolean =
            latitude in LATITUDE_RANGE && longitude in LONGITUDE_RANGE && !(latitude == 0.0 && longitude == 0.0)

        fun primaryFix(dataPoints: List<LPPDataPoint>): NodeLocationFix? {
            val gps = dataPoints.firstNotNullOfOrNull { it.value as? LPPValue.Gps }
            if (gps == null || !isValidFix(gps.latitude, gps.longitude)) return null
            return NodeLocationFix(
                latitude = gps.latitude,
                longitude = gps.longitude,
                altitude = gps.altitude.takeIf { it in ALTITUDE_RANGE },
            )
        }
    }
}

const val MAX_REMOTE_PASSWORD_BYTES = 15

fun passwordFitsByteLimit(password: String): Boolean = password.encodeToByteArray().size <= MAX_REMOTE_PASSWORD_BYTES

sealed interface NodePasswordLoadOutcome {
    data class Found(val password: String) : NodePasswordLoadOutcome {
        override fun toString(): String = "Found(password=[REDACTED])"
    }

    data object NotFound : NodePasswordLoadOutcome
    data object DeviceLocked : NodePasswordLoadOutcome
    data class IoError(val reason: String) : NodePasswordLoadOutcome
}

interface NodePasswordStore {
    suspend fun storePassword(publicKey: ByteArray, password: String)

    suspend fun retrievePassword(publicKey: ByteArray): String?

    suspend fun retrievePasswordOutcome(publicKey: ByteArray): NodePasswordLoadOutcome =
        retrievePassword(publicKey)?.let(NodePasswordLoadOutcome::Found) ?: NodePasswordLoadOutcome.NotFound

    suspend fun deletePassword(publicKey: ByteArray)

    suspend fun hasPassword(publicKey: ByteArray): Boolean
}

const val PUBLIC_KEY_PREFIX_LENGTH: Int = 6

private const val LATITUDE_LIMIT = 90.0
private const val LONGITUDE_LIMIT = 180.0

data class NodeCoordinate(val latitude: Double, val longitude: Double)

fun ByteArray.addressingPrefix(): ByteArray = copyOf(minOf(PUBLIC_KEY_PREFIX_LENGTH, size))

val RemoteNodeSessionDto.publicKeyPrefix: ByteArray
    get() = publicKey.addressingPrefix()

val RemoteNodeSessionDto.publicKeyHex: String
    get() = publicKey.toUppercaseHex()

val RemoteNodeSessionDto.isRoom: Boolean
    get() = role == RemoteNodeRole.ROOM_SERVER

val RemoteNodeSessionDto.isRepeater: Boolean
    get() = role == RemoteNodeRole.REPEATER

val RemoteNodeSessionDto.isSensor: Boolean
    get() = role == RemoteNodeRole.SENSOR

// Declaration order is GUEST < READ_WRITE < ADMIN, which the reconnect degrade check relies on, so `>=` is used.

val RoomPermissionLevel.canPost: Boolean
    get() = this >= RoomPermissionLevel.READ_WRITE

val RoomPermissionLevel.isAdmin: Boolean
    get() = this == RoomPermissionLevel.ADMIN

val RemoteNodeSessionDto.canPost: Boolean
    get() = isRoom && permissionLevel.canPost

val RemoteNodeSessionDto.isAdmin: Boolean
    get() = permissionLevel.isAdmin

val RemoteNodeSessionDto.isMuted: Boolean
    get() = notificationLevel == NotificationLevel.MUTED

val RemoteNodeSessionDto.hasLocation: Boolean
    get() {
        val hasNonZero = latitude != 0.0 || longitude != 0.0
        if (!hasNonZero) return false
        return isValidCoordinate(latitude, longitude)
    }

val RemoteNodeSessionDto.coordinate: NodeCoordinate?
    get() = if (hasLocation) NodeCoordinate(latitude, longitude) else null

private fun isValidCoordinate(latitude: Double, longitude: Double): Boolean {
    if (latitude.isNaN() || longitude.isNaN()) return false
    return latitude in -LATITUDE_LIMIT..LATITUDE_LIMIT && longitude in -LONGITUDE_LIMIT..LONGITUDE_LIMIT
}

data class TelemetryLocale(val language: String, val region: String)

const val WILDCARD_REGION_NAME: String = "*"

const val MAX_REGION_NAME_BYTES: Int = 30

const val FIRMWARE_REGION_DUMP_MAX_PAYLOAD_BYTES: Int = 159

const val FIRMWARE_NULL_TOKEN: String = "<null>"

data class RepeaterRegionEntry(
    val name: String,
    val parentName: String?,
    val depth: Int,
    val floodAllowed: Boolean,
    val isHome: Boolean,
) {
    val isWildcard: Boolean get() = name == WILDCARD_REGION_NAME
    val isUnscoped: Boolean get() = name == WILDCARD_REGION_NAME

    val namedParent: String?
        get() = parentName?.takeUnless { it == WILDCARD_REGION_NAME }

    sealed interface Parent {
        data object Unscoped : Parent
        data class Named(val name: String) : Parent
    }
}

sealed interface RegionFloodSpokenLabel {
    data object Unscoped : RegionFloodSpokenLabel
    data class NameOnly(val name: String) : RegionFloodSpokenLabel
    data class ChildOfNamed(val name: String, val parent: String) : RegionFloodSpokenLabel
    data class ChildOfUnscoped(val name: String) : RegionFloodSpokenLabel
}

fun regionFloodSpokenLabel(region: RepeaterRegionEntry): RegionFloodSpokenLabel {
    if (region.isUnscoped) return RegionFloodSpokenLabel.Unscoped
    val named = region.namedParent
    return when {
        region.parentName == null -> RegionFloodSpokenLabel.NameOnly(region.name)
        named == null -> RegionFloodSpokenLabel.ChildOfUnscoped(region.name)
        else -> RegionFloodSpokenLabel.ChildOfNamed(region.name, named)
    }
}

fun regionDeleteBlockedByChildren(name: String, regions: List<RepeaterRegionEntry>): Boolean =
    regions.any { it.parentName == name }

fun addChildParentFor(region: RepeaterRegionEntry): RepeaterRegionEntry.Parent =
    if (region.isUnscoped) RepeaterRegionEntry.Parent.Unscoped else RepeaterRegionEntry.Parent.Named(region.name)

fun parentPickerShowsWildcardDisplay(parent: RepeaterRegionEntry.Parent): Boolean = when (parent) {
    RepeaterRegionEntry.Parent.Unscoped -> true
    is RepeaterRegionEntry.Parent.Named -> parent.name == WILDCARD_REGION_NAME
}

fun parentPickerNamedLabel(parent: RepeaterRegionEntry.Parent): String? =
    (parent as? RepeaterRegionEntry.Parent.Named)?.name?.takeUnless { parentPickerShowsWildcardDisplay(parent) }

fun regionMutationsAllowed(regionsLoaded: Boolean, isLoadingRegions: Boolean, isSavingRegions: Boolean): Boolean =
    regionsLoaded && !isLoadingRegions && !isSavingRegions

fun resolvedAddParent(parent: RepeaterRegionEntry.Parent): RepeaterRegionEntry.Parent = when (parent) {
    RepeaterRegionEntry.Parent.Unscoped -> parent
    is RepeaterRegionEntry.Parent.Named ->
        if (parent.name == WILDCARD_REGION_NAME) RepeaterRegionEntry.Parent.Unscoped else parent
}

fun String.isPrivateRegion(): Boolean = startsWith("$")

object RegionNameValidator {
    sealed interface ValidationError {
        data object Empty : ValidationError
        data object InvalidCharacters : ValidationError
        data class TooLong(val maxBytes: Int) : ValidationError
        data object Duplicate : ValidationError
    }

    fun validate(name: String, existingRegions: List<String>): ValidationError? {
        val trimmed = name.trim()
        return when {
            trimmed.isEmpty() -> ValidationError.Empty
            !trimmed.all(::isRegionNameChar) -> ValidationError.InvalidCharacters
            trimmed.encodeToByteArray().size > MAX_REGION_NAME_BYTES -> ValidationError.TooLong(MAX_REGION_NAME_BYTES)
            trimmed in existingRegions -> ValidationError.Duplicate
            else -> null
        }
    }

    fun isValid(name: String, existingRegions: List<String>): Boolean = validate(name, existingRegions) == null

    fun inlineError(name: String, existingRegions: List<String>): ValidationError? =
        validate(name, existingRegions)?.takeUnless { it is ValidationError.Empty }

    fun parseRegionTree(response: String): List<RepeaterRegionEntry> {
        if (!isCompleteRegionDump(response)) return emptyList()
        val lines = response.replace("\r\n", "\n").split('\n').filter { it.isNotEmpty() }
        val entries = ArrayList<RepeaterRegionEntry>(lines.size)
        val stack = ArrayList<String>()
        for (line in lines) {
            val parsed = parseRegionLine(line)
            if (parsed == null || parsed.depth > stack.size) return emptyList()
            while (stack.size > parsed.depth) {
                stack.removeAt(stack.lastIndex)
            }
            stack.add(parsed.name)
            val parentName = if (parsed.depth == 0) null else stack[parsed.depth - 1]
            entries.add(
                RepeaterRegionEntry(
                    name = parsed.name,
                    parentName = parentName,
                    depth = parsed.depth,
                    floodAllowed = parsed.floodAllowed,
                    isHome = parsed.isHome,
                ),
            )
        }
        return entries
    }

    private fun isRegionNameChar(char: Char): Boolean {
        if (char.code >= ASCII_LIMIT) return false
        return char.isLetter() || char.isDigit() || char == '-'
    }

    private fun isCompleteRegionDump(response: String): Boolean =
        response.encodeToByteArray().size < FIRMWARE_REGION_DUMP_MAX_PAYLOAD_BYTES &&
            response.lastOrNull() == '\n'

    private fun parseRegionLine(line: String): ParsedRegionLine? {
        val depth = line.takeWhile { it == ' ' }.length
        return strippedRegionLine(line.drop(depth), depth)
    }

    private fun strippedRegionLine(raw: String, depth: Int): ParsedRegionLine? {
        if (raw.isEmpty()) return null
        val floodAllowed = raw.endsWith(" F")
        val afterFlood = if (floodAllowed) raw.dropLast(FLOOD_MARKER_LENGTH) else raw
        val isHome = afterFlood.endsWith(HOME_MARKER)
        val name = if (isHome) afterFlood.dropLast(HOME_MARKER.length) else afterFlood
        if (name.isEmpty() || ' ' in name) return null
        return ParsedRegionLine(
            name = name,
            depth = depth,
            floodAllowed = floodAllowed,
            isHome = isHome,
        )
    }

    private class ParsedRegionLine(val name: String, val depth: Int, val floodAllowed: Boolean, val isHome: Boolean)

    private const val ASCII_LIMIT = 128
    private const val FLOOD_MARKER_LENGTH = 2
    private const val HOME_MARKER = "^"
}
