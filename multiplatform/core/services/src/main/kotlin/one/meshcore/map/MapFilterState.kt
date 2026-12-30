package one.meshcore.map

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import one.meshcore.backup.ContactDto
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.displayedHopCount
import one.meshcore.contact.recencyTimestamp
import one.meshcore.di.AppCoroutineScope
import one.meshcore.model.ContactNodeType
import one.meshcore.model.ContactType
import one.meshcore.model.toUppercaseHex
import one.meshcore.prefs.ObservedPref
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.theme.AppColorSchemePreference

enum class MapFilterHost {
    MAIN_MAP,
    TRACE_PATH,
    NEIGHBOR_SNR,
    ;

    val includesTypes: Boolean get() = this == MAIN_MAP
    val includesAdvanced: Boolean get() = this == MAIN_MAP
}

data class MapFilterState(
    val favoritesOnly: Boolean = false,
    val showDiscovered: Boolean = false,
    val showChat: Boolean = true,
    val showRepeater: Boolean = true,
    val showRoom: Boolean = true,
    val lastHeard: MapLastHeardRange = MapLastHeardRange.ANY,
    val hops: MapHopRange = MapHopRange.ANY,
) {
    val effectiveShowDiscovered: Boolean
        get() = !favoritesOnly && showDiscovered

    fun seedEquals(host: MapFilterHost): Boolean {
        val defaults = seed(host)
        return favoritesOnly == defaults.favoritesOnly &&
            showDiscovered == defaults.showDiscovered &&
            (!host.includesTypes || (showChat && showRepeater && showRoom)) &&
            (!host.includesAdvanced || (!lastHeard.isActive && !hops.isActive))
    }

    fun setFavoritesOnly(value: Boolean): MapFilterState = copy(favoritesOnly = value)

    fun setShowDiscovered(value: Boolean): MapFilterState = if (favoritesOnly) this else copy(showDiscovered = value)

    fun setShowChat(value: Boolean, host: MapFilterHost): MapFilterState = setType(value, host) { copy(showChat = it) }

    fun setShowRepeater(value: Boolean, host: MapFilterHost): MapFilterState =
        setType(value, host) { copy(showRepeater = it) }

    fun setShowRoom(value: Boolean, host: MapFilterHost): MapFilterState = setType(value, host) { copy(showRoom = it) }

    fun allowsContactType(type: ContactType): Boolean = allowsContactNodeType(ContactNodeType.fromRaw(type.raw))

    fun allowsContactNodeType(type: ContactNodeType): Boolean {
        if (favoritesOnly) return true
        return when (type) {
            ContactNodeType.Chat, ContactNodeType.Sensor -> showChat
            ContactNodeType.Repeater -> showRepeater
            ContactNodeType.Room -> showRoom
            is ContactNodeType.Unknown -> false
        }
    }

    fun sanitized(host: MapFilterHost): MapFilterState {
        val advanced = if (host.includesAdvanced) this else resetAdvanced()
        if (!host.includesTypes || hasAtLeastOneEnabledType) return advanced
        return advanced.copy(showChat = true, showRepeater = true, showRoom = true)
    }

    fun toStorageString(): String = encodeMapFilter(this)

    private fun setType(value: Boolean, host: MapFilterHost, copyWith: (Boolean) -> MapFilterState): MapFilterState {
        if (favoritesOnly) return this
        if (!host.includesTypes) return this
        if (!value) {
            val probe = copyWith(false)
            if (!probe.hasAtLeastOneEnabledType) return this
        }
        return copyWith(value)
    }

    private val hasAtLeastOneEnabledType: Boolean
        get() = showChat || showRepeater || showRoom

    companion object {
        fun seed(host: MapFilterHost): MapFilterState = when (host) {
            MapFilterHost.TRACE_PATH -> MapFilterState(showDiscovered = true)
            MapFilterHost.MAIN_MAP, MapFilterHost.NEIGHBOR_SNR -> MapFilterState()
        }

        fun fromStorageString(raw: String): MapFilterState? {
            if (raw.isEmpty()) return null
            return decodeMapFilter(raw)
        }

        fun fromRaw(raw: String?, host: MapFilterHost): MapFilterState =
            raw?.let(::fromStorageString)?.sanitized(host) ?: seed(host).sanitized(host)

        fun resolveMainMap(raw: String?, legacyShowDiscovered: Boolean?): MapFilterState {
            val decoded = raw?.let(::fromStorageString)?.sanitized(MapFilterHost.MAIN_MAP)
            if (decoded != null) return decoded
            val seed = seed(MapFilterHost.MAIN_MAP)
            return if (legacyShowDiscovered == true) seed.copy(showDiscovered = true) else seed
        }
    }
}

@Inject
@SingleIn(AppScope::class)
class MapDisplayPreferencesStore(
    private val preferences: PreferencesStore,
    @param:AppCoroutineScope private val scope: CoroutineScope,
) {
    private val discoveredNodesPref = boolPref(
        PersistenceKeys.SHOW_DISCOVERED_NODES_ON_MAP,
        PersistenceKeys.DEFAULT_SHOW_DISCOVERED_NODES_ON_MAP,
    )
    val showDiscoveredNodesOnMap: StateFlow<Boolean> = discoveredNodesPref.state

    private val colorSchemePref = ObservedPref(
        initial = AppColorSchemePreference.SYSTEM,
        scope = scope,
        flow = preferences.observeString(PersistenceKeys.MAP_COLOR_SCHEME_PREFERENCE)
            .map(AppColorSchemePreference::fromRaw),
        write = { preferences.putString(PersistenceKeys.MAP_COLOR_SCHEME_PREFERENCE, it.rawValue) },
    )
    val mapColorScheme: StateFlow<AppColorSchemePreference> = colorSchemePref.state

    private val labelsPref = boolPref(PersistenceKeys.MAP_SHOW_LABELS, PersistenceKeys.DEFAULT_MAP_SHOW_LABELS)
    val mapShowLabels: StateFlow<Boolean> = labelsPref.state

    private val gridPref = boolPref(PersistenceKeys.MAP_SHOW_GRID, PersistenceKeys.DEFAULT_MAP_SHOW_GRID)
    val mapShowGrid: StateFlow<Boolean> = gridPref.state

    private val clusteringPref = boolPref(
        PersistenceKeys.MAP_CLUSTERING_ENABLED,
        PersistenceKeys.DEFAULT_MAP_CLUSTERING_ENABLED,
    )
    val mapClusteringEnabled: StateFlow<Boolean> = clusteringPref.state

    private val northLockedPref = boolPref(
        PersistenceKeys.MAP_NORTH_LOCKED,
        PersistenceKeys.DEFAULT_MAP_NORTH_LOCKED,
    )
    val mapNorthLocked: StateFlow<Boolean> = northLockedPref.state

    private val stylePref = ObservedPref(
        initial = MapStyleSelection.STANDARD,
        scope = scope,
        flow = preferences.observeString(PersistenceKeys.MAP_STYLE_SELECTION).map(::mapStyleFromRaw),
        write = { preferences.putString(PersistenceKeys.MAP_STYLE_SELECTION, it.rawValue) },
    )
    val mapStyle: StateFlow<MapStyleSelection> = stylePref.state

    private fun boolPref(key: String, default: Boolean): ObservedPref<Boolean> = ObservedPref(
        initial = default,
        scope = scope,
        flow = preferences.observeBoolean(key).map { it ?: default },
        write = { preferences.putBoolean(key, it) },
    )

    fun setShowDiscoveredNodesOnMap(enabled: Boolean) = discoveredNodesPref.set(enabled)

    fun setMapColorScheme(preference: AppColorSchemePreference) = colorSchemePref.set(preference)

    fun setMapShowLabels(enabled: Boolean) = labelsPref.set(enabled)

    fun setMapShowGrid(enabled: Boolean) = gridPref.set(enabled)

    fun setMapClusteringEnabled(enabled: Boolean) = clusteringPref.set(enabled)

    fun setMapNorthLocked(enabled: Boolean) = northLockedPref.set(enabled)

    fun setMapStyle(style: MapStyleSelection) = stylePref.set(style)
}

enum class MapDurationUnit(val raw: String, val seconds: Long) {
    MINUTES("minutes", 60L),
    HOURS("hours", 3_600L),
    DAYS("days", 86_400L),
}

class MapDuration(value: Int, val unit: MapDurationUnit) {
    val value: Int = value.coerceIn(VALUE_RANGE)
    val seconds: Long get() = value * unit.seconds

    override fun equals(other: Any?): Boolean = other is MapDuration && value == other.value && unit == other.unit
    override fun hashCode(): Int = value.hashCode() * RANGE_HASH_MULTIPLIER + unit.hashCode()

    companion object {
        val VALUE_RANGE: IntRange = 1..9_999
    }
}

class MapLastHeardRange(minAge: MapDuration? = null, maxAge: MapDuration? = null) {
    val minAge: MapDuration? = minAge
    val maxAge: MapDuration? = if (minAge != null &&
        maxAge != null &&
        minAge.seconds > maxAge.seconds
    ) {
        minAge
    } else {
        maxAge
    }
    val isActive: Boolean get() = minAge != null || maxAge != null

    fun contains(heardAt: Long?, now: Long): Boolean {
        if (!isActive) return true
        if (heardAt == null) return false
        val age = (now.toDouble() - heardAt.toDouble()).coerceAtLeast(0.0)
        return (minAge == null || age >= minAge.seconds) && (maxAge == null || age <= maxAge.seconds)
    }

    fun withMinAge(value: MapDuration?): MapLastHeardRange = MapLastHeardRange(value, maxAge)

    fun withMaxAge(value: MapDuration?): MapLastHeardRange {
        val minimum = if (value != null && minAge != null && minAge.seconds > value.seconds) value else minAge
        return MapLastHeardRange(minimum, value)
    }

    override fun equals(other: Any?): Boolean =
        other is MapLastHeardRange && minAge == other.minAge && maxAge == other.maxAge

    override fun hashCode(): Int = minAge.hashCode() * RANGE_HASH_MULTIPLIER + maxAge.hashCode()

    companion object {
        val ANY = MapLastHeardRange()
        val PRESETS = listOf(
            ANY,
            within(MapDuration(15, MapDurationUnit.MINUTES)),
            within(MapDuration(1, MapDurationUnit.HOURS)),
            within(MapDuration(2, MapDurationUnit.HOURS)),
            within(MapDuration(6, MapDurationUnit.HOURS)),
            within(MapDuration(24, MapDurationUnit.HOURS)),
            within(MapDuration(3, MapDurationUnit.DAYS)),
            within(MapDuration(7, MapDurationUnit.DAYS)),
        )

        fun within(duration: MapDuration): MapLastHeardRange = MapLastHeardRange(maxAge = duration)
    }
}

class MapHopRange(min: Int = HOP_DOMAIN.first, max: Int? = null) {
    val min: Int = min.coerceIn(HOP_DOMAIN)
    val max: Int? = max?.coerceIn(HOP_DOMAIN)?.coerceAtLeast(this.min)?.takeUnless { it == HOP_DOMAIN.last }
    val isActive: Boolean get() = min > HOP_DOMAIN.first || max != null

    fun contains(hops: Int?): Boolean {
        if (!isActive) return true
        if (hops == null) return false
        return hops >= min && (max == null || hops <= max)
    }

    fun withMin(value: Int): MapHopRange = MapHopRange(value, max)

    fun withMax(value: Int?): MapHopRange {
        val maximum = value?.coerceIn(HOP_DOMAIN)
        return MapHopRange(if (maximum != null && min > maximum) maximum else min, maximum)
    }

    override fun equals(other: Any?): Boolean = other is MapHopRange && min == other.min && max == other.max
    override fun hashCode(): Int = min.hashCode() * RANGE_HASH_MULTIPLIER + max.hashCode()

    companion object {
        val HOP_DOMAIN: IntRange = 0..63
        val ANY = MapHopRange()
        val DIRECT = MapHopRange(max = HOP_DOMAIN.first)
        val PRESETS = listOf(ANY, DIRECT, MapHopRange(max = 1), MapHopRange(max = 2), MapHopRange(max = 3))
    }
}

enum class MapAdvancedFilterDimension {
    LAST_HEARD,
    HOPS,
}

private const val RANGE_HASH_MULTIPLIER = 31

internal fun encodeMapFilter(state: MapFilterState): String = buildJsonObject {
    put("favoritesOnly", state.favoritesOnly)
    put("showDiscovered", state.showDiscovered)
    put("showChat", state.showChat)
    put("showRepeater", state.showRepeater)
    put("showRoom", state.showRoom)
    put(
        "lastHeard",
        buildJsonObject {
            state.lastHeard.minAge?.let { put("minAge", it.toJson()) }
            state.lastHeard.maxAge?.let { put("maxAge", it.toJson()) }
        },
    )
    put(
        "hops",
        buildJsonObject {
            put("min", state.hops.min)
            state.hops.max?.let { put("max", it) }
        },
    )
}.toString()

internal fun decodeMapFilter(raw: String): MapFilterState? = runCatching {
    val root = requireNotNull(Json.parseToJsonElement(raw) as? JsonObject)
    MapFilterState(
        favoritesOnly = root.boolean("favoritesOnly", false),
        showDiscovered = root.boolean("showDiscovered", false),
        showChat = root.boolean("showChat", true),
        showRepeater = root.boolean("showRepeater", true),
        showRoom = root.boolean("showRoom", true),
        lastHeard = (root["lastHeard"] as? JsonObject)?.let {
            MapLastHeardRange(it["minAge"].duration(), it["maxAge"].duration())
        } ?: MapLastHeardRange.ANY,
        hops = (root["hops"] as? JsonObject)?.let {
            MapHopRange(
                min = it["min"].boundedInteger(MapHopRange.HOP_DOMAIN) ?: MapHopRange.HOP_DOMAIN.first,
                max = it["max"].boundedInteger(MapHopRange.HOP_DOMAIN),
            )
        } ?: MapHopRange.ANY,
    )
}.getOrNull()

private fun JsonObject.boolean(key: String, default: Boolean): Boolean {
    val element = this[key]
    if (element == null || element == JsonNull) return default
    val primitive = element as? JsonPrimitive
    require(primitive != null && !primitive.isString && primitive.booleanOrNull != null)
    return requireNotNull(primitive.booleanOrNull)
}

private fun JsonElement?.boundedInteger(range: IntRange): Int? {
    val primitive = this as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    val decimalInteger = primitive.content.takeIf {
        '.' in it && it.substringAfter('.').all { digit -> digit == '0' }
    }?.substringBefore('.')?.toLongOrNull()?.takeUnless { it == Long.MIN_VALUE || it == Long.MAX_VALUE }
    val integer = primitive.longOrNull ?: decimalInteger ?: primitive.doubleOrNull?.takeIf {
        it.isFinite() && it % 1.0 == 0.0 && it > Long.MIN_VALUE.toDouble() && it < Long.MAX_VALUE.toDouble()
    }?.toLong()
    return integer?.coerceIn(range.first.toLong(), range.last.toLong())?.toInt()
}

private fun JsonElement?.duration(): MapDuration? {
    val objectValue = this as? JsonObject ?: return null
    val value = objectValue["value"].boundedInteger(MapDuration.VALUE_RANGE) ?: return null
    val unitValue = objectValue["unit"] as? JsonPrimitive ?: return null
    if (!unitValue.isString) return null
    val unit = MapDurationUnit.entries.firstOrNull { it.raw == unitValue.content } ?: return null
    return MapDuration(value, unit)
}

private fun MapDuration.toJson(): JsonObject = buildJsonObject {
    put("value", value)
    put("unit", unit.raw)
}

enum class MapPinAnchor(val rawValue: String) {
    CENTER("center"),

    BOTTOM("bottom"),
}

fun PinStyle.mapPinAnchor(): MapPinAnchor = when (this) {
    PinStyle.CROSSHAIR,
    PinStyle.OBSTRUCTION,
    PinStyle.LOCATION_FIX,
    PinStyle.REPEATER_DOT,
    PinStyle.REPEATER_DOT_SELECTED,
    PinStyle.RADIO_DOT,
    -> MapPinAnchor.CENTER
    else -> MapPinAnchor.BOTTOM
}

val PinStyle.usesExpandedHitTarget: Boolean
    get() = this == PinStyle.LOCATION_FIX ||
        this == PinStyle.REPEATER_DOT ||
        this == PinStyle.REPEATER_DOT_SELECTED

object MapPinFilter {
    fun contacts(
        contacts: List<ContactDto>,
        filter: MapFilterState,
        now: Long,
        inboundHopByKey: Map<String, Int> = emptyMap(),
    ): List<ContactDto> = contacts.filter {
        val allowedByWho = if (filter.favoritesOnly) {
            it.isFavorite
        } else {
            filter.allowsContactNodeType(ContactNodeType.fromRaw(it.typeRawValue))
        }
        allowedByWho &&
            filter.allowsAdvanced(
                heardAt = it.recencyTimestamp.takeIf { timestamp -> timestamp > 0L },
                hops = it.displayedHopCount(inboundHopByKey[it.publicKey.toUppercaseHex()]),
                now = now,
            )
    }

    fun discovered(nodes: List<DiscoveredNodeRecord>, filter: MapFilterState, now: Long): List<DiscoveredNodeRecord> {
        if (!filter.effectiveShowDiscovered) return emptyList()
        return nodes.filter {
            filter.allowsContactNodeType(ContactNodeType.fromRaw(it.typeRawValue)) &&
                filter.allowsAdvanced(
                    heardAt = it.lastHeardEpochSeconds,
                    hops = it.displayedHopCount,
                    now = now,
                )
        }
    }
}

enum class MapPinShape {
    CHAT_TEARDROP,

    REPEATER_DIAMOND,

    ROOM_HEXAGON,

    SENSOR,

    DROPPED_PIN,
}

fun PinStyle.mapPinShape(): MapPinShape? = when (this) {
    PinStyle.CONTACT_CHAT -> MapPinShape.CHAT_TEARDROP
    PinStyle.CONTACT_REPEATER, PinStyle.REPEATER -> MapPinShape.REPEATER_DIAMOND
    PinStyle.CONTACT_ROOM -> MapPinShape.ROOM_HEXAGON
    PinStyle.CONTACT_SENSOR -> MapPinShape.SENSOR
    PinStyle.DROPPED_PIN -> MapPinShape.DROPPED_PIN
    else -> null
}

object MapPinIcon {
    const val CHAT = "mc1-pin-chat"
    const val REPEATER = "mc1-pin-repeater"
    const val ROOM = "mc1-pin-room"
    const val SENSOR = "mc1-pin-sensor"
    const val DROPPED = "mc1-pin-dropped"
    const val REPEATER_RING_BLUE = "mc1-pin-repeater-ring-blue"
    const val REPEATER_RING_GREEN = "mc1-pin-repeater-ring-green"
    const val REPEATER_RING_WHITE = "mc1-pin-repeater-ring-white"
    const val POINT_A = "mc1-pin-point-a"
    const val POINT_B = "mc1-pin-point-b"
    const val CROSSHAIR = "mc1-pin-crosshair"
    const val OBSTRUCTION = "mc1-pin-obstruction"

    const val REPEATER_HOP_PREFIX = "mc1-pin-repeater-hop-"

    const val REPEATER_RING_WHITE_HOP_PREFIX = "mc1-pin-repeater-ring-white-hop-"

    const val BADGE = "mc1-pin-badge"

    const val LOCATION_FIX_PREFIX = "mc1-pin-location-fix-"

    const val LOCATION_LATEST = "mc1-pin-location-latest"

    const val REPEATER_DOT = "mc1-pin-repeater-dot"

    const val REPEATER_DOT_SELECTED = "mc1-pin-repeater-dot-selected"

    const val RADIO_DOT = "mc1-pin-radio-dot"

    const val NONE = ""

    const val MAX_HOP_BADGE = 64

    const val RECENCY_BUCKET_COUNT = 5
}

fun mapLocationFixBucket(hopIndex: Int?): Int = (hopIndex ?: 0).coerceIn(0, MapPinIcon.RECENCY_BUCKET_COUNT - 1)

fun mapPinHopBadge(pinStyle: PinStyle, hopIndex: Int?): Int? {
    val badged = pinStyle == PinStyle.REPEATER_HOP || pinStyle == PinStyle.REPEATER_RING_WHITE
    val hop = hopIndex ?: 0
    return if (badged && hop >= 1) hop.coerceAtMost(MapPinIcon.MAX_HOP_BADGE) else null
}

fun mapPinIconName(pinStyle: PinStyle, hopIndex: Int? = null): String =
    numberedHopIconName(pinStyle, hopIndex) ?: when (pinStyle) {
        PinStyle.REPEATER_RING_BLUE -> MapPinIcon.REPEATER_RING_BLUE
        PinStyle.REPEATER_RING_GREEN -> MapPinIcon.REPEATER_RING_GREEN
        PinStyle.POINT_A -> MapPinIcon.POINT_A
        PinStyle.POINT_B -> MapPinIcon.POINT_B
        PinStyle.CROSSHAIR -> MapPinIcon.CROSSHAIR
        PinStyle.OBSTRUCTION -> MapPinIcon.OBSTRUCTION
        PinStyle.BADGE -> MapPinIcon.BADGE
        PinStyle.LOCATION_FIX -> "${MapPinIcon.LOCATION_FIX_PREFIX}${mapLocationFixBucket(hopIndex)}"
        PinStyle.LOCATION_FIX_LATEST -> MapPinIcon.LOCATION_LATEST
        PinStyle.REPEATER_DOT -> MapPinIcon.REPEATER_DOT
        PinStyle.REPEATER_DOT_SELECTED -> MapPinIcon.REPEATER_DOT_SELECTED
        PinStyle.RADIO_DOT -> MapPinIcon.RADIO_DOT
        else -> shapeIconName(pinStyle)
    }

private fun numberedHopIconName(pinStyle: PinStyle, hopIndex: Int?): String? {
    val badge = mapPinHopBadge(pinStyle, hopIndex)
    return when (pinStyle) {
        PinStyle.REPEATER_HOP -> badge?.let { "${MapPinIcon.REPEATER_HOP_PREFIX}$it" } ?: MapPinIcon.REPEATER
        PinStyle.REPEATER_RING_WHITE ->
            badge?.let { "${MapPinIcon.REPEATER_RING_WHITE_HOP_PREFIX}$it" } ?: MapPinIcon.REPEATER_RING_WHITE
        else -> null
    }
}

private fun shapeIconName(pinStyle: PinStyle): String = when (pinStyle.mapPinShape()) {
    MapPinShape.CHAT_TEARDROP -> MapPinIcon.CHAT
    MapPinShape.REPEATER_DIAMOND -> MapPinIcon.REPEATER
    MapPinShape.ROOM_HEXAGON -> MapPinIcon.ROOM
    MapPinShape.SENSOR -> MapPinIcon.SENSOR
    MapPinShape.DROPPED_PIN -> MapPinIcon.DROPPED
    null -> MapPinIcon.NONE
}

internal const val MAP_LABEL_SOURCE = "openmaptiles"

const val MAP_LABEL_ENGLISH = "en"

private const val GERMAN = "de"
private const val LOCAL_NAME = "name"
private const val ENGLISH_NAME = "name_en"
private const val LEGACY_GERMAN_NAME = "name_de"
private const val LATIN_NAME = "name:latin"
private const val NONLATIN_NAME = "name:nonlatin"
private const val NAME_PREFIX = "name:"
private const val SIMPLIFIED_CHINESE = "zh-Hans"
private const val TRADITIONAL_CHINESE = "zh-Hant"
private const val SPACE_SEPARATOR = " "
private const val NEWLINE_SEPARATOR = "\n"
private const val CASE_BRANCH_COUNT = 3

private val englishNameFallback = MapLabelText.Coalesce(
    listOf(MapLabelText.Get(ENGLISH_NAME), MapLabelText.Get(LOCAL_NAME)),
)

private val originalNameExpressions: Set<MapLabelText> = setOf(
    englishNameFallback,
    bilingualName(SPACE_SEPARATOR),
    bilingualName(NEWLINE_SEPARATOR),
)

fun mapLabelLanguageCode(localeTag: String): String {
    val lower = localeTag.trim().replace('_', '-').lowercase()
    if (lower.isEmpty()) return MAP_LABEL_ENGLISH
    return when {
        lower == "zh" || lower.startsWith("zh-hans") || lower.startsWith("zh-cn") || lower.startsWith("zh-sg") ->
            SIMPLIFIED_CHINESE
        lower.startsWith("zh-hant") ||
            lower.startsWith("zh-tw") ||
            lower.startsWith("zh-hk") ||
            lower.startsWith("zh-mo") -> TRADITIONAL_CHINESE
        else -> lower.substringBefore('-')
    }
}

fun localizedMapLabel(sourceId: String, text: MapLabelText?, languageCode: String): MapLabelText? {
    val fields = replacementFields(sourceId, text, languageCode) ?: return text
    return MapLabelText.Coalesce(fields.map { MapLabelText.Get(it) })
}

fun mapLabelTextFrom(value: Any?): MapLabelText? = when (value) {
    null -> null
    is String -> MapLabelText.Literal(value)
    is List<*> -> parseItems(value)
    is Array<*> -> parseItems(value.asList())
    else -> null
}

private fun parseItems(items: List<*>): MapLabelText? {
    if (items.isEmpty()) return null
    val operator = items[0] as? String ?: return null
    val args = items.subList(1, items.size)
    return when (operator) {
        "get" -> singleString(args)?.let(MapLabelText::Get)
        "has" -> singleString(args)?.let(MapLabelText::Has)
        "literal" -> singleString(args)?.let(MapLabelText::Literal)
        "to-string" -> singleNode(args)?.let(MapLabelText::ToString)
        "coalesce" -> childNodes(args)?.let(MapLabelText::Coalesce)
        "concat" -> childNodes(args)?.let(MapLabelText::Concat)
        "case" -> parseCase(args)
        else -> MapLabelText.Other(operator)
    }
}

private fun bilingualName(separator: String): MapLabelText = MapLabelText.Case(
    condition = MapLabelText.Has(NONLATIN_NAME),
    matched = MapLabelText.Concat(
        listOf(
            MapLabelText.Get(LATIN_NAME),
            MapLabelText.Literal(separator),
            MapLabelText.Get(NONLATIN_NAME),
        ),
    ),
    fallback = englishNameFallback,
)

private fun replacementFields(sourceId: String, text: MapLabelText?, languageCode: String): List<String>? {
    val code = mapLabelLanguageCode(languageCode)
    val recognized = code != MAP_LABEL_ENGLISH && sourceId == MAP_LABEL_SOURCE && text in originalNameExpressions
    if (!recognized) return null
    return buildList {
        add(NAME_PREFIX + code)
        if (code == GERMAN) add(LEGACY_GERMAN_NAME)
        add(LOCAL_NAME)
    }
}

private fun childNodes(args: List<*>): List<MapLabelText>? = buildList {
    for (arg in args) add(mapLabelTextFrom(arg) ?: return null)
}

private fun singleNode(args: List<*>): MapLabelText? {
    if (args.size != 1) return null
    return mapLabelTextFrom(args[0])
}

private fun singleString(args: List<*>): String? {
    if (args.size != 1) return null
    return args[0] as? String
}

private fun parseCase(args: List<*>): MapLabelText? {
    if (args.size != CASE_BRANCH_COUNT) return MapLabelText.Other("case")
    val condition = mapLabelTextFrom(args[0]) ?: return null
    val matched = mapLabelTextFrom(args[1]) ?: return null
    val fallback = mapLabelTextFrom(args[2]) ?: return null
    return MapLabelText.Case(condition, matched, fallback)
}
