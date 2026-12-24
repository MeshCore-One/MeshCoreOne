package one.meshcore.tools

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import one.meshcore.backup.ContactDto
import one.meshcore.chat.RegionMatchResult
import one.meshcore.chat.RegionScopeSemantics
import one.meshcore.chat.pathdetail.ChannelMessageFormat
import one.meshcore.chat.pathdetail.PathEncoding
import one.meshcore.chat.ui.TimestampFormatter
import one.meshcore.contact.displayName
import one.meshcore.map.SnrQuality
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import one.meshcore.map.snrQuality
import one.meshcore.model.RouteType
import one.meshcore.model.Uuid
import one.meshcore.model.decodeAsciiHex
import one.meshcore.model.toUppercaseHex

val RxLogEntry.pathHashSize: Int
    get() = summary?.pathHashSize ?: (PathEncoding.decodePathLen(pathLength)?.hashSize ?: 1)

val RxLogEntry.hopCount: Int
    get() = summary?.hopCount ?: (PathEncoding.decodePathLen(pathLength)?.hopCount ?: 0)

fun RxLogEntry.pathHopChunks(): List<ByteArray> = PathEncoding.pathHopChunks(pathNodes, pathHashSize)

val RxLogEntry.entrySnrQuality: SnrQuality
    get() = snrQuality(snr)

val RxLogEntry.isDirectTextMessage: Boolean
    get() {
        if (payloadType != RxLogPayloadType.TEXT_MESSAGE) return false
        val route = RouteType.fromRaw(routeType)
        return route == RouteType.DIRECT || route == RouteType.TC_DIRECT
    }

val RxLogEntry.senderPrefix: ByteArray?
    get() = summary?.senderPrefix

val RxLogEntry.recipientPrefix: ByteArray?
    get() = summary?.recipientPrefix

val RxLogEntry.advertPublicKey: ByteArray?
    get() = summary?.advertPublicKey

val RxLogEntry.channelSenderName: String?
    get() {
        if (payloadType != RxLogPayloadType.GROUP_TEXT) return null
        val text = decodedText ?: return null
        return ChannelMessageFormat.parse(text)?.senderName?.takeIf { it.isNotEmpty() }
    }

val RxLogEntry.messageBody: String?
    get() {
        val text = decodedText ?: return null
        if (payloadType != RxLogPayloadType.GROUP_TEXT) return text
        return ChannelMessageFormat.parse(text)?.messageText ?: text
    }

val RxLogEntry.channelHashByte: Int?
    get() {
        if (decryptStatus != DecryptStatus.SUCCESS) return null
        if (channelIndex == null) return null
        if (packetPayload.isEmpty()) return null
        return packetPayload[0].toInt() and BYTE_MASK
    }

fun RxLogEntry.rawPayloadHex(): String = rawPayload.joinToString(HEX_BYTE_SEPARATOR) { byte ->
    byteArrayOf(byte).toUppercaseHex()
}

private val PAYLOAD_TYPE_NAMES: Map<Int, String> = mapOf(
    RxLogPayloadType.REQUEST to "REQUEST",
    RxLogPayloadType.RESPONSE to "RESPONSE",
    RxLogPayloadType.TEXT_MESSAGE to "TEXT_MSG",
    RxLogPayloadType.ACK to "ACK",
    RxLogPayloadType.ADVERT to "ADVERT",
    RxLogPayloadType.GROUP_TEXT to "GROUP_TEXT",
    RxLogPayloadType.GROUP_DATA to "GROUP_DATA",
    RxLogPayloadType.ANON_REQUEST to "ANON_REQ",
    RxLogPayloadType.PATH to "PATH",
    RxLogPayloadType.TRACE to "TRACE",
    RxLogPayloadType.MULTIPART to "MULTIPART",
    RxLogPayloadType.CONTROL to "CONTROL",
    RxLogPayloadType.RAW_CUSTOM to "RAW_CUSTOM",
)

val RX_LOG_FILTERABLE_PAYLOAD_TYPES: List<Int> = PAYLOAD_TYPE_NAMES.keys.sorted() + RxLogPayloadType.UNKNOWN

fun rxLogPayloadTypeName(payloadType: Int): String = PAYLOAD_TYPE_NAMES[payloadType] ?: UNKNOWN_PAYLOAD_TYPE_NAME

private const val UNKNOWN_PAYLOAD_TYPE_NAME = "UNKNOWN"

val RxLogEntry.payloadTypeName: String
    get() = rxLogPayloadTypeName(payloadType)

fun RxLogEntry.traceTargetHashes(): List<ByteArray>? = summary?.traceTargetHashes

fun RxLogEntry.pathHopLabels(localPublicKeyPrefix: ByteArray?, youLabel: String): List<String> {
    if (payloadType == RxLogPayloadType.TRACE) {
        val targets = traceTargetHashes() ?: return emptyList()
        return targets.map { chunk ->
            if (localPublicKeyPrefix != null && localPublicKeyPrefix.startsWithBytes(chunk)) {
                youLabel
            } else {
                chunk.toUppercaseHex()
            }
        }
    }
    return pathHopChunks().map { hop ->
        if (localPublicKeyPrefix != null && localPublicKeyPrefix.startsWithBytes(hop)) {
            youLabel
        } else {
            hop.toUppercaseHex()
        }
    }
}

fun resolveHashLabel(
    hashBytes: ByteArray,
    localPublicKeyPrefix: ByteArray?,
    nodeNames: Map<String, String>,
    youLabel: String,
): String {
    if (localPublicKeyPrefix != null && localPublicKeyPrefix.startsWithBytes(hashBytes)) {
        return youLabel
    }
    val hex = hashBytes.toUppercaseHex()
    return nodeNames[hex] ?: hex
}

fun buildRxLogNodeNames(contacts: List<ContactDto>): Map<String, String> {
    val map = mutableMapOf<String, String>()
    for (prefixLength in 1..NODE_NAME_MAX_PREFIX) {
        val counts = mutableMapOf<String, Pair<String, Int>>()
        for (contact in contacts) {
            if (contact.publicKey.size < prefixLength) continue
            val prefix = contact.publicKey.copyOfRange(0, prefixLength).toUppercaseHex()
            val existing = counts[prefix]
            counts[prefix] = if (existing == null) {
                contact.displayName to 1
            } else {
                existing.first to (existing.second + 1)
            }
        }
        for ((prefix, entry) in counts) {
            if (entry.second == 1) map[prefix] = entry.first
        }
    }
    return map
}

private const val NODE_NAME_MAX_PREFIX = 3

fun rxLogRegionLabel(scope: String?, matches: List<String>, unresolved: String): String =
    when (val match = RegionScopeSemantics.coalesce(scope, matches)) {
        RegionMatchResult.None -> unresolved
        is RegionMatchResult.Unique -> match.name
        is RegionMatchResult.Ambiguous -> match.names.joinToString(RX_LOG_REGION_JOIN)
    }

private const val RX_LOG_REGION_JOIN = ", "

fun isUnscopedTransportCode(transportCode: ByteArray): Boolean =
    transportCode.size >= UNSCOPED_CODE_BYTES && transportCode[0].toInt() == 0 && transportCode[1].toInt() == 0

private const val UNSCOPED_CODE_BYTES = 2

fun rxLogReceivedLabel(receivedAtEpochMs: Long, formatter: TimestampFormatter): String {
    val epochSeconds = (receivedAtEpochMs.toDouble() / MILLIS_PER_SECOND).toLong()
    val date = formatter.date(epochSeconds)
    val clock = formatter.clockWithSeconds(epochSeconds)
    return if (date != null && clock != null) "$date $clock" else formatter.unavailable
}

private const val MILLIS_PER_SECOND = 1000.0

fun rxLogGroupCounts(entries: List<RxLogEntry>): Map<String, Int> {
    if (entries.isEmpty()) return emptyMap()
    val counts = mutableMapOf<String, Int>()
    for (entry in entries) {
        counts[entry.packetHash] = (counts[entry.packetHash] ?: 0) + 1
    }
    return counts
}

fun displayRxLogEntries(entries: List<RxLogEntry>, groupDuplicates: Boolean): List<RxLogEntry> {
    if (!groupDuplicates) return entries
    val seen = mutableSetOf<String>()
    return entries.filter { entry ->
        if (entry.packetHash in seen) {
            false
        } else {
            seen += entry.packetHash
            true
        }
    }
}

private fun ByteArray.startsWithBytes(chunk: ByteArray): Boolean {
    if (chunk.isEmpty() || size < chunk.size) return false
    for (i in chunk.indices) {
        if (this[i] != chunk[i]) return false
    }
    return true
}

private const val HEX_BYTE_SEPARATOR = " "
private const val BYTE_MASK = 0xFF

@Serializable
enum class RxLogRouteFilter {
    @SerialName("all")
    ALL,

    @SerialName("floodOnly")
    FLOOD_ONLY,

    @SerialName("directOnly")
    DIRECT_ONLY,
    ;

    fun matches(entry: RxLogEntry): Boolean = when (this) {
        ALL -> true
        FLOOD_ONLY -> entry.isFlood
        DIRECT_ONLY -> !entry.isFlood
    }
}

@Serializable
enum class RxLogDecryptFilter {
    @SerialName("all")
    ALL,

    @SerialName("decrypted")
    DECRYPTED,

    @SerialName("failed")
    FAILED,
    ;

    fun matches(entry: RxLogEntry): Boolean = when (this) {
        ALL -> true
        DECRYPTED -> entry.decryptStatus == DecryptStatus.SUCCESS
        FAILED -> entry.decryptStatus.isFailed
    }
}

@Serializable
data class RxLogFilter(
    val route: RxLogRouteFilter = RxLogRouteFilter.ALL,
    val decrypt: RxLogDecryptFilter = RxLogDecryptFilter.ALL,
    val hiddenPayloadTypeRawValues: Set<Int> = emptySet(),
    val groupsArrivals: Boolean = false,
) {
    val hidesPackets: Boolean
        get() = route != RxLogRouteFilter.ALL ||
            decrypt != RxLogDecryptFilter.ALL ||
            hiddenPayloadTypeRawValues.isNotEmpty()

    fun isHidden(payloadType: Int): Boolean = payloadType in hiddenPayloadTypeRawValues

    fun withHidden(payloadType: Int, hidden: Boolean): RxLogFilter = copy(
        hiddenPayloadTypeRawValues = if (hidden) {
            hiddenPayloadTypeRawValues + payloadType
        } else {
            hiddenPayloadTypeRawValues - payloadType
        },
    )

    fun matches(entry: RxLogEntry): Boolean =
        route.matches(entry) && decrypt.matches(entry) && !isHidden(entry.payloadType)

    fun storageString(): String = storageJson.encodeToString(serializer(), this)

    companion object {
        private val storageJson = Json { encodeDefaults = true }

        fun fromStorageString(text: String?): RxLogFilter? {
            if (text.isNullOrEmpty()) return null
            val fields = runCatching { storageJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
            val defaults = RxLogFilter()
            return RxLogFilter(
                route = fields.decodeOrNull<RxLogRouteFilter>("route") ?: defaults.route,
                decrypt = fields.decodeOrNull<RxLogDecryptFilter>("decrypt") ?: defaults.decrypt,
                hiddenPayloadTypeRawValues = fields.decodeOrNull<Set<Int>>("hiddenPayloadTypeRawValues")
                    ?: defaults.hiddenPayloadTypeRawValues,
                groupsArrivals =
                fields["groupsArrivals"]?.let { runCatching { it.jsonPrimitive.booleanOrNull }.getOrNull() }
                    ?: defaults.groupsArrivals,
            )
        }

        private inline fun <reified T> JsonObject.decodeOrNull(key: String): T? {
            val element: JsonElement = this[key] ?: return null
            return runCatching { storageJson.decodeFromJsonElement<T>(element) }.getOrNull()
        }
    }
}

fun rxLogRowsAfterLoad(
    load: suspend () -> List<RxLogEntry>,
    snapshots: Flow<List<RxLogEntry>>,
): Flow<List<RxLogEntry>> = flow {
    val loaded = load()
    currentCoroutineContext().ensureActive()
    emit(loaded)
    emitAll(snapshots)
}

data class RxLogLiveView(val shown: List<RxLogEntry>, val held: List<RxLogEntry>)

fun rxLogLiveView(live: List<RxLogEntry>, frozen: List<RxLogEntry>?): RxLogLiveView {
    if (frozen == null) return RxLogLiveView(shown = live, held = emptyList())
    val known = frozen.mapTo(HashSet()) { it.id }
    return RxLogLiveView(shown = frozen, held = live.filter { it.id !in known })
}

fun rxLogVisibleRows(rows: List<RxLogEntry>, filter: RxLogFilter, search: RxLogSearch): List<RxLogEntry> =
    displayRxLogEntries(rows.filter { filter.matches(it) && search.matches(it) }, filter.groupsArrivals)

fun rxLogArrivals(entry: RxLogEntry, rows: List<RxLogEntry>): List<RxLogEntry> =
    rows.filter { it.packetHash == entry.packetHash }.takeIf { it.size > 1 }.orEmpty()

class RxLogSearch(query: String, nodeNames: Map<String, String> = emptyMap()) {
    private class HexPrefix(val fullBytes: ByteArray, val trailingNibble: Int?) {
        fun matches(data: ByteArray): Boolean {
            val requiredCount = fullBytes.size + if (trailingNibble == null) 0 else 1
            if (data.size < requiredCount) return false
            for (index in fullBytes.indices) {
                if (data[index] != fullBytes[index]) return false
            }
            if (trailingNibble != null) {
                val highNibble = (data[fullBytes.size].toInt() and BYTE_MASK) ushr HIGH_NIBBLE_SHIFT
                if (highNibble != trailingNibble) return false
            }
            return true
        }

        companion object {
            private const val HIGH_NIBBLE_SHIFT = 4
            private const val HEX_LETTER_OFFSET = 10

            fun parse(query: String): HexPrefix? {
                if (query.isEmpty()) return null
                val bytes = ArrayList<Byte>(query.length / 2)
                var highNibble: Int? = null
                for (ch in query) {
                    val nibble = nibble(ch) ?: return null
                    if (highNibble != null) {
                        bytes += ((highNibble shl HIGH_NIBBLE_SHIFT) or nibble).toByte()
                        highNibble = null
                    } else {
                        highNibble = nibble
                    }
                }
                return HexPrefix(bytes.toByteArray(), highNibble)
            }

            private fun nibble(ch: Char): Int? = when (ch) {
                in '0'..'9' -> ch.code - '0'.code
                in 'A'..'F' -> ch.code - 'A'.code + HEX_LETTER_OFFSET
                in 'a'..'f' -> ch.code - 'a'.code + HEX_LETTER_OFFSET
                else -> null
            }
        }
    }

    private val query = query.trim()
    private val hexPrefix: HexPrefix? = HexPrefix.parse(this.query)
    private val matchingNodePrefixes: List<ByteArray> = if (this.query.isEmpty()) {
        emptyList()
    } else {
        nodeNames.filterValues { it.containsIgnoringCaseAndDiacritics(this.query) }.keys.mapNotNull(::decodeAsciiHex)
    }

    val isActive: Boolean get() = query.isNotEmpty()

    fun matches(entry: RxLogEntry): Boolean {
        if (query.isEmpty()) return true
        if (entry.packetHash.startsWith(query, ignoreCase = true)) return true
        val textFields = listOf(entry.decodedText, entry.channelName, entry.payloadTypeName)
        if (textFields.any { it?.containsIgnoringCaseAndDiacritics(query) == true }) return true
        if (hexPrefix == null && matchingNodePrefixes.isEmpty()) return false
        val hops = RxLogPathFraming.from(entry).hopHashes(entry)
        if (hops.any(::matchesNode)) return true
        if (entry.senderPrefix?.let(::matchesNode) == true) return true
        if (entry.recipientPrefix?.let(::matchesNode) == true) return true
        if (entry.advertPublicKey?.let(::matchesNode) == true) return true
        return false
    }

    private fun matchesNode(hash: ByteArray): Boolean {
        if (hexPrefix?.matches(hash) == true) return true
        if (matchingNodePrefixes.isEmpty()) return false
        val lookupKey = if (hash.size <= NODE_NAME_MAX_PREFIX) {
            hash
        } else {
            hash.copyOf(NODE_NAME_MAX_PREFIX)
        }
        return matchingNodePrefixes.any { it.contentEquals(lookupKey) }
    }
}

interface RxLogStore {
    val snapshot: StateFlow<List<RxLogEntry>>

    suspend fun list(radioID: Uuid): List<RxLogEntry>

    suspend fun clear(radioID: Uuid)
}
