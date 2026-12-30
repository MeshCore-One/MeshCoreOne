package one.meshcore.contact

import androidx.compose.runtime.Immutable
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ChatConstants
import one.meshcore.chat.pathdetail.PathEncoding
import one.meshcore.chat.pathdetail.PathHop
import one.meshcore.map.LatLng
import one.meshcore.map.formatRoadDistanceMeters
import one.meshcore.map.hasUsableCoordinate
import one.meshcore.map.haversineMeters
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.prefixHex
import one.meshcore.model.toUppercaseHex
import one.meshcore.remotenode.LocalizedLengthSymbols
import one.meshcore.remotenode.MeasurementSystem
import one.meshcore.text.codePointAt
import one.meshcore.text.firstGrapheme
import one.meshcore.text.graphemeEndOffsets
import one.meshcore.text.isEmojiScalar
import one.meshcore.text.scalarWidth
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

sealed interface AddContactError {
    data object NotConnected : AddContactError

    data object InvalidFormat : AddContactError

    data object InvalidSize : AddContactError

    data class NodeListFull(val maxContacts: Int?) : AddContactError

    data class ServiceMessage(val message: String) : AddContactError
}

@Immutable
sealed interface PrefixMatch {
    @Immutable
    data object None : PrefixMatch

    @Immutable
    data class Unique(val contact: ContactDto) : PrefixMatch

    @Immutable
    data object Ambiguous : PrefixMatch
}

@Immutable
sealed interface FieldPatch<out T> {
    @Immutable
    data object Unchanged : FieldPatch<Nothing>

    @Immutable
    data object Clear : FieldPatch<Nothing>

    @Immutable
    data class Set<T>(val value: T) : FieldPatch<T>

    companion object {
        fun ofNullable(value: String?): FieldPatch<String> =
            value?.trim()?.takeIf { it.isNotEmpty() }?.let(::Set) ?: Clear
    }
}

@Immutable
data class ContactOcvPatchValue(val preset: String?, val customArray: String?)

internal fun firstEmojiOrNull(text: String): String? {
    var index = 0
    while (index < text.length) {
        val end = emojiClusterEnd(text, index)
        if (end != null) return text.substring(index, end)
        index += scalarWidth(codePointAt(text, index))
    }
    return null
}

private fun emojiClusterEnd(text: String, start: Int): Int? {
    val keycap = keycapEnd(text, start)
    return keycap ?: emojiBaseEnd(text, start)?.let { extendCluster(text, it) }
}

private fun keycapEnd(text: String, start: Int): Int? {
    val base = text.getOrNull(start)
    var index = start + 1
    if (index < text.length && text[index].code == VARIATION_SELECTOR_16) index += 1
    val marked = index < text.length && text[index].code == COMBINING_KEYCAP
    val isBase = base != null && (base in '0'..'9' || base == '#' || base == '*')
    return if (isBase && marked) index + 1 else null
}

private fun emojiBaseEnd(text: String, start: Int): Int? {
    if (start >= text.length) return null
    val codePoint = codePointAt(text, start)
    val after = start + scalarWidth(codePoint)
    val paired = if (after < text.length) codePointAt(text, after) else -1
    return when {
        !isEmojiScalar(codePoint) -> null
        codePoint in REGIONAL_INDICATOR_START..REGIONAL_INDICATOR_END &&
            paired in REGIONAL_INDICATOR_START..REGIONAL_INDICATOR_END -> after + scalarWidth(paired)
        else -> after
    }
}

private fun extendCluster(text: String, start: Int): Int {
    var index = start
    while (index < text.length) {
        val next = nextClusterIndex(text, index)
        if (next == index) return index
        index = next
    }
    return index
}

private fun nextClusterIndex(text: String, index: Int): Int {
    val codePoint = codePointAt(text, index)
    val width = scalarWidth(codePoint)
    val joined = if (codePoint == ZERO_WIDTH_JOINER) emojiBaseEnd(text, index + width) else null
    return when {
        codePoint == VARIATION_SELECTOR_16 ||
            codePoint in SKIN_TONE_START..SKIN_TONE_END ||
            codePoint in TAG_START..TAG_END -> index + width
        joined != null -> joined
        else -> index
    }
}

private const val VARIATION_SELECTOR_16 = 0xFE0F
private const val ZERO_WIDTH_JOINER = 0x200D
private const val COMBINING_KEYCAP = 0x20E3
private const val SKIN_TONE_START = 0x1F3FB
private const val SKIN_TONE_END = 0x1F3FF
private const val TAG_START = 0xE0020
private const val TAG_END = 0xE007F
private const val REGIONAL_INDICATOR_START = 0x1F1E6
private const val REGIONAL_INDICATOR_END = 0x1F1FF

// Firmware ProtocolError wire sub-codes; do not renumber.
object ContactProtocolErrorCode {
    const val NOT_FOUND: Int = 0x02
    const val TABLE_FULL: Int = 0x03
}

class ContactDeviceException(val firmwareCode: Int) : Exception("device error $firmwareCode")

const val CONTACT_FLOOD_PATH_SENTINEL: Int = 0xFF

data class ContactFrame(
    val publicKey: ByteArray,
    val type: ContactType,
    val flags: Int,
    val outPathLength: Int,
    val outPath: ByteArray,
    val name: String,
    val lastAdvertTimestamp: Long,
    val latitude: Double,
    val longitude: Double,
    val lastModified: Long,
    val typeRawValue: Int = type.raw,
) {
    override fun equals(other: Any?): Boolean = this === other ||
        (
            other is ContactFrame &&
                publicKey.contentEquals(other.publicKey) &&
                type == other.type &&
                typeRawValue == other.typeRawValue &&
                flags == other.flags &&
                outPathLength == other.outPathLength &&
                outPath.contentEquals(other.outPath) &&
                name == other.name &&
                lastAdvertTimestamp == other.lastAdvertTimestamp &&
                latitude == other.latitude &&
                longitude == other.longitude &&
                lastModified == other.lastModified
            )

    override fun hashCode(): Int {
        var result = publicKey.contentHashCode()
        result = 31 * result + typeRawValue
        result = 31 * result + flags
        result = 31 * result + outPathLength
        result = 31 * result + outPath.contentHashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + lastAdvertTimestamp.hashCode()
        result = 31 * result + latitude.hashCode()
        result = 31 * result + longitude.hashCode()
        result = 31 * result + lastModified.hashCode()
        return result
    }
}

fun ContactDto.floodedContactFrame(asOf: Long): ContactFrame = ContactFrame(
    publicKey = publicKey,
    type = ContactType.fromRaw(typeRawValue) ?: ContactType.CHAT,
    typeRawValue = typeRawValue,
    flags = flags,
    outPathLength = CONTACT_FLOOD_PATH_SENTINEL,
    outPath = ByteArray(0),
    name = name,
    lastAdvertTimestamp = lastAdvertTimestamp,
    latitude = latitude,
    longitude = longitude,
    lastModified = asOf,
)

sealed interface ContactListError {
    data object ConnectToDelete : ContactListError

    data object RemoveTimedOut : ContactListError

    data object CannotRefresh : ContactListError

    data class ServiceMessage(val message: String) : ContactListError

    data class ServiceFailure(val cause: Throwable) : ContactListError
}

val ContactDto.pathHashSize: Int get() = decodedPathHashSize(outPathLength)

val ContactDto.pathByteLength: Int get() = decodedPathBytes(outPathLength)

val ContactDto.pathHops: List<PathHop> get() = decodedPathHops(outPathLength, outPath)

val ContactDto.pathString: String
    get() = pathHops.joinToString(separator = PATH_ARROW) { it.hex }

fun ContactDto.pathString(resolveName: (ByteArray) -> String?): String =
    pathHops.joinToString(separator = PATH_ARROW) { resolveName(it.raw) ?: it.hex }

private const val PATH_ARROW = " \u2192 "

fun floodPath(outPathLength: Int): Boolean = outPathLength == CONTACT_FLOOD_PATH_SENTINEL

fun decodedPathHopCount(outPathLength: Int): Int = PathEncoding.decodePathLen(outPathLength)?.hopCount ?: 0

fun decodedPathHashSize(outPathLength: Int): Int = PathEncoding.decodePathLen(outPathLength)?.hashSize ?: 1

fun decodedPathBytes(outPathLength: Int): Int = PathEncoding.decodePathLen(outPathLength)?.byteLength ?: 0

fun decodedPathHops(outPathLength: Int, outPath: ByteArray): List<PathHop> {
    val byteLength = decodedPathBytes(outPathLength)
    if (floodPath(outPathLength) || byteLength <= 0) return emptyList()
    val usable = outPath.copyOf(minOf(byteLength, outPath.size))
    return PathEncoding.pathHops(usable, decodedPathHashSize(outPathLength))
}

sealed class ContactPingResult {
    data class Success(val latencyMs: Int, val snrThere: Double, val snrBack: Double) : ContactPingResult()
    data class Failure(val message: String) : ContactPingResult()

    data object SendFailed : ContactPingResult()

    data object NoResponse : ContactPingResult()
}

val ContactDto.recencyTimestamp: Long
    get() = maxOf(lastModified, lastHeardTimestamp ?: 0L)

fun ContactDto.nodeListTimestamp(relativeToSeconds: Long): Long? {
    val upperBound = relativeToSeconds + NODE_LIST_FUTURE_TOLERANCE_SECONDS
    val advertIsListAge =
        lastAdvertTimestamp >= NODE_LIST_MINIMUM_ADVERT_TIMESTAMP && lastAdvertTimestamp <= upperBound
    val heard = lastHeardTimestamp
    return when {
        advertIsListAge -> lastAdvertTimestamp
        heard != null && heard > 0L -> heard
        else -> null
    }
}

sealed class ContactServiceError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class NotConnected : ContactServiceError("Not connected to radio")

    class SendFailed : ContactServiceError("Failed to send message")

    class InvalidResponse : ContactServiceError("Invalid response from device")

    class SyncInterrupted : ContactServiceError("Sync was interrupted")

    class ContactNotFound : ContactServiceError("Contact not found on device")

    class ContactTableFull : ContactServiceError("Device node list is full")

    class ShareContactUnavailable :
        ContactServiceError("Unable to share node. The node's advertisement may be missing or too old.")

    class RemoveFromWatchlistBeforeUnfavorite :
        ContactServiceError("Remove from your Watchlist before turning off Favorite.")

    class VirtualLocalCliNotAllowed :
        ContactServiceError("This action is not allowed for the virtual local CLI contact.")

    class SessionError(cause: Throwable) : ContactServiceError(cause.message ?: "Session error", cause)
}

val ContactDto.displayName: String get() = nickname ?: name

val ContactDto.heardOnAirSeconds: Long?
    get() = lastHeardTimestamp?.takeIf { it > 0 }

const val PUBLIC_KEY_HEX_LENGTH: Int = ChatConstants.PUBLIC_KEY_SIZE_BYTES * 2

val ContactDto.publicKeyHex: String get() = publicKey.toUppercaseHex()

val ContactDto.contactType: ContactType get() = ContactType.fromRaw(typeRawValue) ?: ContactType.CHAT

fun ContactDto.showsRemoteCli(localRadioSupportsCli: Boolean): Boolean =
    localRadioSupportsCli && typeRawValue == ContactType.CHAT.raw && !isBlocked

fun ContactDto.idPrefixHex(hashSize: Int = DEFAULT_HASH_SIZE): String = publicKey.prefixHex(hashSize)

val ContactDto.isFloodRouted: Boolean get() = floodPath(outPathLength)

val ContactDto.pathHopCount: Int get() = decodedPathHopCount(outPathLength)

fun ContactDto.displayedHopCount(inboundHopCount: Int?): Int? =
    displayedHopCount(isFloodRouted, pathHopCount, inboundHopCount)

val ContactDto.hasLocation: Boolean
    get() = hasUsableCoordinate(latitude, longitude)

val ContactDto.avatarInitials: String get() = avatarInitials(displayName)

fun avatarInitials(name: String): String {
    firstEmojiOrNull(name)?.let { return it }
    val words = name.split(' ').filter { it.isNotEmpty() }
    return if (words.size >= 2) {
        (firstGrapheme(words[0]) + firstGrapheme(words[1])).uppercase()
    } else {
        firstGrapheme(name).uppercase()
    }
}

sealed interface ContactRouteKind {
    data object Direct : ContactRouteKind
    data class Hops(val count: Int) : ContactRouteKind
    data object Flood : ContactRouteKind
}

internal fun displayedHopCount(floodRouted: Boolean, hopCount: Int, inboundHopCount: Int?): Int? =
    if (floodRouted) inboundHopCount else hopCount

internal fun routeKindFor(floodRouted: Boolean, hopCount: Int, displayedHopCount: Int?): ContactRouteKind = when {
    !floodRouted && hopCount == 0 -> ContactRouteKind.Direct
    else -> displayedHopCount?.let { ContactRouteKind.Hops(it) } ?: ContactRouteKind.Flood
}

fun ContactDto.routeKind(inboundHopCount: Int?): ContactRouteKind =
    routeKindFor(isFloodRouted, pathHopCount, displayedHopCount(inboundHopCount))

sealed interface RelativeAge {
    data object Now : RelativeAge
    data class Minutes(val count: Long) : RelativeAge
    data class Hours(val count: Long) : RelativeAge
    data class Days(val count: Long) : RelativeAge
    data object OlderThanAWeek : RelativeAge
}

fun relativeAge(timestampSeconds: Long, nowSeconds: Long): RelativeAge {
    val elapsed = (nowSeconds - timestampSeconds).coerceAtLeast(0)
    return when {
        elapsed < SECONDS_PER_MINUTE -> RelativeAge.Now
        elapsed < SECONDS_PER_HOUR -> RelativeAge.Minutes(elapsed / SECONDS_PER_MINUTE)
        elapsed < SECONDS_PER_DAY -> RelativeAge.Hours(elapsed / SECONDS_PER_HOUR)
        elapsed < SECONDS_PER_WEEK -> RelativeAge.Days(elapsed / SECONDS_PER_DAY)
        else -> RelativeAge.OlderThanAWeek
    }
}

data class UserLocation(val latitude: Double, val longitude: Double)

fun ContactDto.distanceMeters(from: UserLocation): Double =
    haversineMeters(LatLng(from.latitude, from.longitude), LatLng(latitude, longitude))

fun formatRoadDistance(
    meters: Double,
    system: MeasurementSystem,
    symbols: LocalizedLengthSymbols = LocalizedLengthSymbols.LATIN,
): String = formatRoadDistanceMeters(meters, system, symbols)

fun ContactDto.distanceLabel(
    userLocation: UserLocation?,
    system: MeasurementSystem = MeasurementSystem.METRIC,
    symbols: LocalizedLengthSymbols = LocalizedLengthSymbols.LATIN,
): String? {
    if (userLocation == null || !hasLocation) return null
    return formatRoadDistance(distanceMeters(userLocation), system, symbols)
}

const val DEFAULT_HASH_SIZE = 1

private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L
private const val SECONDS_PER_DAY = 86_400L
private const val SECONDS_PER_WEEK = 604_800L

private const val FAVORITE_FLAG: Int = 0x01

object ContactUpsert {
    fun insert(radioID: Uuid, id: Uuid, frame: ContactFrame): ContactDto = ContactDto(
        id = id,
        radioID = radioID,
        publicKey = frame.publicKey,
        name = frame.name,
        typeRawValue = frame.typeRawValue,
        flags = frame.flags,
        outPathLength = frame.outPathLength,
        outPath = frame.outPath,
        lastAdvertTimestamp = frame.lastAdvertTimestamp,
        latitude = frame.latitude,
        longitude = frame.longitude,
        lastModified = frame.lastModified,
        isBlocked = false,
        isMuted = false,
        isFavorite = (frame.flags and FAVORITE_FLAG) != 0,
        unreadCount = 0,
    )

    fun insertSynced(radioID: Uuid, id: Uuid, frame: ContactFrame): ContactDto {
        val row = insert(radioID = radioID, id = id, frame = frame)
        return row.copy(lastHeardTimestamp = syncedLastHeard(stored = null, advert = frame.lastAdvertTimestamp))
    }

    fun merge(existing: ContactDto, frame: ContactFrame): ContactDto = existing.copy(
        name = frame.name,
        typeRawValue = frame.typeRawValue,
        flags = (existing.flags and FAVORITE_FLAG) or (frame.flags and FAVORITE_FLAG.inv()),
        outPathLength = frame.outPathLength,
        outPath = frame.outPath,
        lastAdvertTimestamp = frame.lastAdvertTimestamp,
        latitude = frame.latitude,
        longitude = frame.longitude,
        lastModified = frame.lastModified,
    )

    fun mergeSynced(existing: ContactDto, frame: ContactFrame): ContactDto {
        val merged = merge(existing, frame)
        val radioFavorite = frame.flags and FAVORITE_FLAG
        val flags = (merged.flags and FAVORITE_FLAG.inv()) or radioFavorite
        return merged.copy(
            flags = flags,
            isFavorite = radioFavorite != 0,
            lastHeardTimestamp = syncedLastHeard(existing.lastHeardTimestamp, frame.lastAdvertTimestamp),
        )
    }

    @OptIn(ExperimentalTime::class)
    private fun syncedLastHeard(stored: Long?, advert: Long): Long? {
        val nowEpochSeconds = Clock.System.now().epochSeconds
        val latestPlausible = nowEpochSeconds + NODE_LIST_FUTURE_TOLERANCE_SECONDS
        val plausible = advert >= NODE_LIST_MINIMUM_ADVERT_TIMESTAMP && advert <= latestPlausible
        if (!plausible) return stored
        return maxOf(stored ?: 0L, advert)
    }

    fun apply(existing: ContactDto, dto: ContactDto): ContactDto = dto.copy(
        id = existing.id,
        radioID = existing.radioID,
        publicKey = existing.publicKey,
        isPinned = existing.isPinned,
        textRulesId = existing.textRulesId,
        isMyNode = existing.isMyNode,
        myNodeFirmwareVersion = existing.myNodeFirmwareVersion,
    )
}

fun DiscoveredNodeRecord.idPrefixHex(hashSize: Int = DEFAULT_HASH_SIZE): String = publicKey.prefixHex(hashSize)

val DiscoveredNodeRecord.isFloodRouted: Boolean get() = floodPath(outPathLength)

val DiscoveredNodeRecord.pathHopCount: Int get() = decodedPathHopCount(outPathLength)

val DiscoveredNodeRecord.displayedHopCount: Int? get() = displayedHopCount(isFloodRouted, pathHopCount, inboundHopCount)

val DiscoveredNodeRecord.routeKind: ContactRouteKind
    get() = routeKindFor(isFloodRouted, pathHopCount, displayedHopCount)

val DiscoveredNodeRecord.pathHashSize: Int get() = decodedPathHashSize(outPathLength)

val DiscoveredNodeRecord.pathByteLength: Int get() = decodedPathBytes(outPathLength)

val DiscoveredNodeRecord.pathNodesHex: List<String> get() = decodedPathHops(outPathLength, outPath).map { it.hex }

fun ContactRouteKind.discoveryHopLabel(): String? = (this as? ContactRouteKind.Hops)?.count?.toString()

val DiscoveredNodeRecord.showsDiscoveryPathIcon: Boolean
    get() = !isFloodRouted && pathNodesHex.isNotEmpty()

fun formatDiscoveryPath(hops: List<String>): String {
    if (hops.size <= MAX_INLINE_PATH_HOPS) return hops.joinToString(separator = PATH_SEPARATOR)
    val head = hops.take(PATH_ELISION_EDGE).joinToString(separator = PATH_SEPARATOR)
    val tail = hops.takeLast(PATH_ELISION_EDGE).joinToString(separator = PATH_SEPARATOR)
    return "$head$PATH_ELLIPSIS$tail"
}

private const val MAX_INLINE_PATH_HOPS = 6
private const val PATH_ELISION_EDGE = 3
private const val PATH_SEPARATOR = ","
private const val PATH_ELLIPSIS = "…"

val DiscoveredNodeRecord.hasLocation: Boolean
    get() = hasUsableCoordinate(latitude, longitude)

fun DiscoveredNodeRecord.distanceMeters(from: UserLocation): Double =
    haversineMeters(LatLng(from.latitude, from.longitude), LatLng(latitude, longitude))

const val NODE_LIST_MINIMUM_ADVERT_TIMESTAMP: Long = 1_577_836_800L

const val NODE_LIST_FUTURE_TOLERANCE_SECONDS: Long = 5L * 60L

data class DiscoveredNodeRecord(
    val id: Uuid,
    val radioID: Uuid,
    val publicKey: ByteArray,
    val name: String,
    val typeRawValue: Int,
    val lastHeardEpochSeconds: Long,
    val lastAdvertTimestamp: Long = 0L,
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val outPathLength: Int = CONTACT_FLOOD_PATH_SENTINEL,
    val outPath: ByteArray = ByteArray(0),
    val inboundHopCount: Int? = null,
    val inboundHopAdvertTimestamp: Long? = null,
) {
    val contactType: ContactType
        get() = ContactType.entries.firstOrNull { it.raw == typeRawValue } ?: ContactType.CHAT

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DiscoveredNodeRecord) return false
        return sameIdentity(other) && sameAdvert(other) && sameRoute(other)
    }

    private fun sameIdentity(other: DiscoveredNodeRecord): Boolean =
        id == other.id && radioID == other.radioID && publicKey.contentEquals(other.publicKey)

    private fun sameAdvert(other: DiscoveredNodeRecord): Boolean = name == other.name &&
        typeRawValue == other.typeRawValue &&
        lastHeardEpochSeconds == other.lastHeardEpochSeconds

    private fun sameRoute(other: DiscoveredNodeRecord): Boolean = samePlace(other) && samePath(other) && sameHop(other)

    private fun samePlace(other: DiscoveredNodeRecord): Boolean = lastAdvertTimestamp == other.lastAdvertTimestamp &&
        latitude == other.latitude &&
        longitude == other.longitude

    private fun samePath(other: DiscoveredNodeRecord): Boolean = outPathLength == other.outPathLength &&
        outPath.contentEquals(other.outPath) &&
        inboundHopCount == other.inboundHopCount

    private fun sameHop(other: DiscoveredNodeRecord): Boolean =
        inboundHopAdvertTimestamp == other.inboundHopAdvertTimestamp

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + radioID.hashCode()
        result = 31 * result + publicKey.contentHashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + typeRawValue
        result = 31 * result + lastHeardEpochSeconds.hashCode()
        result = 31 * result + lastAdvertTimestamp.hashCode()
        result = 31 * result + latitude.hashCode()
        result = 31 * result + longitude.hashCode()
        result = 31 * result + outPathLength
        result = 31 * result + outPath.contentHashCode()
        result = 31 * result + (inboundHopCount ?: 0)
        result = 31 * result + inboundHopAdvertTimestamp.hashCode()
        return result
    }
}

enum class NodeSegment(val raw: String) {
    FAVORITES("favorites"),
    CONTACTS("contacts"),
    REPEATERS("repeaters"),
    ROOMS("rooms"),
    SENSORS("sensors"),
}

enum class NodeSortOrder(val raw: String) {
    LAST_HEARD("lastHeard"),
    NAME("name"),
    DISTANCE("distance"),
    HOPS("hops"),
    ;

    companion object {
        fun fromRaw(raw: String?): NodeSortOrder = entries.firstOrNull { it.raw == raw } ?: LAST_HEARD

        const val SORT_ORDER_PREFERENCE_KEY: String = "nodesSortOrder"

        const val DISCOVERY_SORT_ORDER_PREFERENCE_KEY: String = "discoverySortOrder"
    }
}

sealed interface ScanContactError {
    data object InvalidFormat : ScanContactError

    data object NotConnected : ScanContactError

    data class NodeListFull(val maxContacts: Int?) : ScanContactError

    data class ImportFailed(val message: String) : ScanContactError
}

fun String.utf8BytePrefix(maxBytes: Int): String {
    if (maxBytes <= 0 || isEmpty()) return ""
    if (encodeToByteArray().size <= maxBytes) return this
    var byteCount = 0
    var start = 0
    var end = 0
    for (boundary in graphemeEndOffsets(this)) {
        val charBytes = substring(start, boundary).encodeToByteArray().size
        if (byteCount + charBytes > maxBytes) break
        byteCount += charBytes
        end = boundary
        start = boundary
    }
    return substring(0, end)
}
