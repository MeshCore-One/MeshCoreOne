package one.meshcore.map

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import one.meshcore.backup.ContactDto
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.hasLocation
import one.meshcore.model.ContactType
import one.meshcore.model.toUppercaseHex
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.LocalizedLengthSymbols
import one.meshcore.remotenode.MeasurementSystem
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round

object MapClustering {
    const val CLUSTER_RADIUS_PX = 44

    const val MAX_ZOOM_FOR_CLUSTERING = 14

    const val EXPANSION_ZOOM_BOOST = 2.0

    const val CLUSTER_HIT_HALF_EDGE_PX = CLUSTER_RADIUS_PX / 2

    const val CIRCLE_RADIUS_STOP_COUNT = 4

    val CIRCLE_RADIUS_STEPS: List<ClusterRadiusStep> = listOf(
        ClusterRadiusStep(pointCount = 0, radiusPx = 18f),
        ClusterRadiusStep(pointCount = 50, radiusPx = 24f),
        ClusterRadiusStep(pointCount = 100, radiusPx = 30f),
        ClusterRadiusStep(pointCount = 200, radiusPx = 38f),
    )

    fun expansionZoom(clusterExpansionZoom: Int): Double? =
        if (clusterExpansionZoom < 0) null else clusterExpansionZoom + EXPANSION_ZOOM_BOOST
}

data class ClusterRadiusStep(val pointCount: Int, val radiusPx: Float)

data class MapPointPartition(val clusterable: List<MapPoint>, val fixed: List<MapPoint>)

fun List<MapPoint>.partitionByClusterable(clusteringEnabled: Boolean = true): MapPointPartition {
    val (clusterable, fixed) = partition { clusteringEnabled && it.isClusterable }
    return MapPointPartition(clusterable = clusterable, fixed = fixed)
}

data class MapContent(val styleUrl: String, val points: List<MapPoint>, val lines: List<MapLine>)

// Record points/lines only after a live style exists; recording earlier leaves sources empty.
data class AppliedMapContent(
    val styleUrl: String? = null,
    val points: List<MapPoint>? = null,
    val lines: List<MapLine>? = null,
)

enum class MapContentApplyAction {
    SKIP,

    LOAD_STYLE,

    APPLY_CONTENT,

    AWAIT_STYLE,
}

fun mapContentApplyAction(
    requested: MapContent,
    applied: AppliedMapContent,
    hasLiveStyle: Boolean,
    hasFramed: Boolean,
): MapContentApplyAction {
    if (applied.styleUrl != requested.styleUrl) return MapContentApplyAction.LOAD_STYLE
    val contentChanged = applied.points != requested.points || applied.lines != requested.lines
    if (!contentChanged && hasFramed) return MapContentApplyAction.SKIP
    return if (hasLiveStyle) MapContentApplyAction.APPLY_CONTENT else MapContentApplyAction.AWAIT_STYLE
}

// Do not latch initial camera framing on an empty pass; pins often arrive after style load.
fun canFrameInitialCamera(initialCamera: MapCameraRegion?, points: List<MapPoint>): Boolean =
    initialCamera?.validatedBounds() != null || points.isNotEmpty()

data class MapPointFeatureProperties(
    val id: String,
    val pinStyle: String,
    val icon: String,
    val anchor: String,
    val label: String,
    val hopIndex: Int?,
    val badgeText: String?,
)

fun MapPoint.featureProperties(): MapPointFeatureProperties = MapPointFeatureProperties(
    id = id,
    pinStyle = pinStyle.rawValue,
    icon = mapPinIconName(pinStyle, hopIndex),
    anchor = pinStyle.mapPinAnchor().rawValue,
    label = label.orEmpty(),
    hopIndex = hopIndex,
    badgeText = badgeText,
)

data class MapLineFeatureProperties(
    val id: String,
    val lineStyle: String,
    val opacity: Double,
    val colorHex: String? = null,
)

fun MapLine.featureProperties(): MapLineFeatureProperties = MapLineFeatureProperties(
    id = id,
    lineStyle = style.rawValue,
    opacity = if (opacity.isFinite()) opacity.coerceIn(0.0, FULLY_OPAQUE) else FULLY_OPAQUE,
    colorHex = colorHex,
)

private const val FULLY_OPAQUE = 1.0

object MapFilterPreferences {
    data class Outcome(val state: MapFilterState, val didWrite: Boolean)

    fun ensureMigrated(raw: String, host: MapFilterHost, storedRaw: String?, legacyShowDiscovered: Boolean?): Outcome {
        val decoded = MapFilterState.fromStorageString(raw)
        if (decoded != null) {
            val sanitized = decoded.sanitized(host)
            return if (sanitized != decoded) Outcome(sanitized, didWrite = true) else Outcome(decoded, didWrite = false)
        }
        return resolveMigrating(host, storedRaw, legacyShowDiscovered)
    }

    fun resolveMigrating(host: MapFilterHost, storedRaw: String?, legacyShowDiscovered: Boolean?): Outcome =
        if (storedRaw != null) {
            val decoded = MapFilterState.fromStorageString(storedRaw)
            if (decoded == null) {
                Outcome(MapFilterState.seed(host).sanitized(host), didWrite = true)
            } else {
                val sanitized = decoded.sanitized(host)
                Outcome(sanitized, didWrite = sanitized != decoded)
            }
        } else {
            val useLegacy = host == MapFilterHost.MAIN_MAP && legacyShowDiscovered != null
            val seed = if (useLegacy) {
                MapFilterState.seed(host).setShowDiscovered(legacyShowDiscovered == true)
            } else {
                MapFilterState.seed(host)
            }
            Outcome(seed.sanitized(host), didWrite = useLegacy)
        }

    suspend fun applyMainMap(preferences: PreferencesStore): MapFilterState {
        val storedRaw = preferences.getString(PersistenceKeys.MAP_FILTER_MAIN_MAP)
        val outcome = ensureMigrated(
            raw = storedRaw.orEmpty(),
            host = MapFilterHost.MAIN_MAP,
            storedRaw = storedRaw,
            legacyShowDiscovered = preferences.getBoolean(PersistenceKeys.SHOW_DISCOVERED_NODES_ON_MAP),
        )
        if (outcome.didWrite) {
            preferences.putString(PersistenceKeys.MAP_FILTER_MAIN_MAP, outcome.state.toStorageString())
        }
        return outcome.state
    }
}

sealed interface MapLabelText {
    data class Get(val key: String) : MapLabelText
    data class Has(val key: String) : MapLabelText
    data class Literal(val value: String) : MapLabelText
    data class Coalesce(val values: List<MapLabelText>) : MapLabelText
    data class Concat(val values: List<MapLabelText>) : MapLabelText
    data class Case(val condition: MapLabelText, val matched: MapLabelText, val fallback: MapLabelText) : MapLabelText
    data class ToString(val value: MapLabelText) : MapLabelText

    data class KeyPath(val key: String) : MapLabelText
    data class Other(val operator: String) : MapLabelText
}

fun MapLabelText.nameFields(): List<String>? {
    val coalesce = this as? MapLabelText.Coalesce ?: return null
    return coalesce.values.map { value -> (value as? MapLabelText.Get)?.key ?: return null }
}

data class MapCameraRegion(val center: LatLng, val spanLatDeg: Double, val spanLonDeg: Double)

const val USER_LOCATE_SPAN_DEG = 0.01

const val CENTER_ON_USER_SPAN_DEG = 0.02

fun userLocateCameraRegion(center: LatLng, spanDeg: Double = USER_LOCATE_SPAN_DEG): MapCameraRegion =
    MapCameraRegion(center = center, spanLatDeg = spanDeg, spanLonDeg = spanDeg)

data class CoordinateBounds(val sw: LatLng, val ne: LatLng)

fun CoordinateBounds.overlaps(other: CoordinateBounds): Boolean {
    if (sw.latitude > other.ne.latitude || ne.latitude < other.sw.latitude) return false
    val east = unwrappedEast()
    val otherEast = other.unwrappedEast()
    val coversWorld = east - sw.longitude >= FULL_LONGITUDE_DEG ||
        otherEast - other.sw.longitude >= FULL_LONGITUDE_DEG
    val center = (sw.longitude + east) / 2.0
    val otherCenter = (other.sw.longitude + otherEast) / 2.0
    val copies = round((center - otherCenter) / FULL_LONGITUDE_DEG)
    val shift = copies * FULL_LONGITUDE_DEG
    val sharesLongitude = sw.longitude <= otherEast + shift && east >= other.sw.longitude + shift
    return coversWorld || sharesLongitude
}

private fun CoordinateBounds.unwrappedEast(): Double =
    if (ne.longitude < sw.longitude) ne.longitude + FULL_LONGITUDE_DEG else ne.longitude

private const val FULL_LONGITUDE_DEG = 360.0

fun MapCameraRegion.validatedBounds(): CoordinateBounds? {
    if (!center.isValid) return null
    if (!spanLatDeg.isFinite() || !spanLonDeg.isFinite()) return null
    val swLat = (center.latitude - spanLatDeg / 2).coerceIn(-LATITUDE_LIMIT, LATITUDE_LIMIT)
    val neLat = (center.latitude + spanLatDeg / 2).coerceIn(-LATITUDE_LIMIT, LATITUDE_LIMIT)
    return CoordinateBounds(
        sw = LatLng(swLat, center.longitude - spanLonDeg / 2),
        ne = LatLng(neLat, center.longitude + spanLonDeg / 2),
    )
}

// decode is the trust boundary: invalid centers or non-positive/non-finite spans abort MapLibre.
object MapCameraStore {
    fun encode(region: MapCameraRegion): String = listOf(
        region.center.latitude,
        region.center.longitude,
        region.spanLatDeg,
        region.spanLonDeg,
    ).joinToString(SEPARATOR) { it.toString() }

    fun decode(value: String): MapCameraRegion? {
        val parts = value.split(SEPARATOR).mapNotNull { it.toDoubleOrNull() }
        if (parts.size != COMPONENT_COUNT) return null

        val center = LatLng(latitude = parts[LATITUDE_INDEX], longitude = parts[LONGITUDE_INDEX])
        val spanLat = parts[SPAN_LAT_INDEX]
        val spanLon = parts[SPAN_LON_INDEX]
        val valid = center.isValid &&
            spanLat.isFinite() &&
            spanLon.isFinite() &&
            spanLat > 0 &&
            spanLon > 0

        return if (valid) MapCameraRegion(center = center, spanLatDeg = spanLat, spanLonDeg = spanLon) else null
    }

    private const val SEPARATOR = ","

    private const val COMPONENT_COUNT = 4
    private const val LATITUDE_INDEX = 0
    private const val LONGITUDE_INDEX = 1
    private const val SPAN_LAT_INDEX = 2
    private const val SPAN_LON_INDEX = 3
}

data class MapCameraTarget(val region: MapCameraRegion? = null, val version: Int = 0) {
    fun requesting(region: MapCameraRegion): MapCameraTarget = MapCameraTarget(region, version + 1)
}

// Record version even for an unusable region so an invalid target does not retry forever.
fun shouldApplyCameraTarget(
    target: MapCameraRegion?,
    version: Int,
    lastTarget: MapCameraRegion?,
    lastVersion: Int,
): Boolean {
    if (target == null) return false
    if (version != lastVersion) return true
    return target != lastTarget
}

// Plain class excluding pathIndex from equals so draw-order churn avoids GeoJSON rebuilds.
class MapLine(
    val id: String,
    val coordinates: List<LatLng>,
    val style: LineStyle,
    val opacity: Double,
    val pathIndex: Int? = null,
    val colorHex: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MapLine) return false
        return id == other.id &&
            style == other.style &&
            opacity == other.opacity &&
            colorHex == other.colorHex &&
            coordinates == other.coordinates
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + style.hashCode()
        result = 31 * result + opacity.hashCode()
        result = 31 * result + (colorHex?.hashCode() ?: 0)
        result = 31 * result + coordinates.hashCode()
        return result
    }
}

enum class LineStyle(val rawValue: String) {
    LOS("los"),
    TRACE_UNTRACED("traceUntraced"),
    TRACE_WEAK("traceWeak"),
    TRACE_MEDIUM("traceMedium"),
    TRACE_GOOD("traceGood"),
    MESSAGE_PATH("messagePath"),

    LOCATION_TRAIL("locationTrail"),

    LIVE_TRAIL_SOLID("liveTrailSolid"),

    LIVE_TRAIL_DASHED("liveTrailDashed"),
}

val LineStyle.isLiveTrail: Boolean
    get() = this == LineStyle.LIVE_TRAIL_SOLID || this == LineStyle.LIVE_TRAIL_DASHED

data class MapLinePaint(val width: Float, val dash: List<Float>?, val casingWidth: Float, val casingDash: List<Float>?)

fun LineStyle.mapLinePaint(): MapLinePaint = when (this) {
    LineStyle.LOS -> MapLinePaint(
        width = LINE_WIDTH_STANDARD,
        dash = DASH_LOS_AND_WEAK,
        casingWidth = CASING_WIDTH_STANDARD,
        casingDash = DASH_CASING,
    )
    LineStyle.TRACE_UNTRACED -> MapLinePaint(
        width = LINE_WIDTH_UNTRACED,
        dash = DASH_UNTRACED,
        casingWidth = CASING_WIDTH_UNTRACED,
        casingDash = DASH_CASING,
    )
    LineStyle.TRACE_WEAK, LineStyle.TRACE_MEDIUM -> MapLinePaint(
        width = LINE_WIDTH_STANDARD,
        dash = DASH_LOS_AND_WEAK,
        casingWidth = CASING_WIDTH_STANDARD,
        casingDash = DASH_CASING,
    )
    LineStyle.TRACE_GOOD -> MapLinePaint(
        width = LINE_WIDTH_GOOD,
        dash = null,
        casingWidth = CASING_WIDTH_GOOD,
        casingDash = null,
    )
    LineStyle.MESSAGE_PATH -> MapLinePaint(
        width = LINE_WIDTH_STANDARD,
        dash = null,
        casingWidth = CASING_WIDTH_STANDARD,
        casingDash = null,
    )
    LineStyle.LOCATION_TRAIL -> MapLinePaint(
        width = LINE_WIDTH_TRAIL,
        dash = DASH_TRAIL,
        casingWidth = CASING_WIDTH_UNTRACED,
        casingDash = DASH_TRAIL_CASING,
    )
    LineStyle.LIVE_TRAIL_SOLID -> MapLinePaint(
        width = LINE_WIDTH_UNTRACED,
        dash = null,
        casingWidth = 0f,
        casingDash = null,
    )
    LineStyle.LIVE_TRAIL_DASHED -> MapLinePaint(
        width = LINE_WIDTH_UNTRACED,
        dash = DASH_LIVE_TRAIL,
        casingWidth = 0f,
        casingDash = null,
    )
}

private const val LINE_WIDTH_STANDARD = 3f
private const val LINE_WIDTH_UNTRACED = 2f
private const val LINE_WIDTH_GOOD = 4f
private const val LINE_WIDTH_TRAIL = 2.5f
private const val CASING_WIDTH_STANDARD = 6f
private const val CASING_WIDTH_UNTRACED = 5f
private const val CASING_WIDTH_GOOD = 7f

private val DASH_CASING = listOf(0.7f, 1.3f)
private val DASH_LOS_AND_WEAK = listOf(1.4f, 2.6f)
private val DASH_UNTRACED = listOf(1.75f, 3.25f)
private val DASH_TRAIL = listOf(1.6f, 2.8f)
private val DASH_TRAIL_CASING = listOf(0.8f, 1.4f)
private val DASH_LIVE_TRAIL = listOf(1.5f, 2.5f)

fun lineStyleForSnr(snr: Double?): LineStyle = when (snrQuality(snr)) {
    SnrQuality.EXCELLENT, SnrQuality.GOOD -> LineStyle.TRACE_GOOD
    SnrQuality.FAIR -> LineStyle.TRACE_MEDIUM
    SnrQuality.POOR -> LineStyle.TRACE_WEAK
    SnrQuality.UNKNOWN -> LineStyle.TRACE_UNTRACED
}

fun snrBadgeText(distanceMeters: Double, snr: Double, formatter: SnrBadgeFormatter): String {
    val distance = formatter.formatDistance(distanceMeters)
    val snrValue = formatter.formatSnr(snr)
    return "$distance, $snrValue ${formatter.snrUnit}"
}

fun snrBadge(id: String, from: LatLng, to: LatLng, snr: Double, formatter: SnrBadgeFormatter): MapPoint = MapPoint(
    id = id,
    coordinate = snrBadgeMidpoint(from, to),
    pinStyle = PinStyle.BADGE,
    label = null,
    isClusterable = false,
    hopIndex = null,
    badgeText = snrBadgeText(distanceMeters = haversineMeters(from, to), snr = snr, formatter = formatter),
)

fun snrBadgeMidpoint(from: LatLng, to: LatLng): LatLng {
    var lon1 = from.longitude
    var lon2 = to.longitude
    if (abs(lon1 - lon2) > ANTIMERIDIAN_DELTA) {
        if (lon1 < lon2) lon1 += FULL_LONGITUDE else lon2 += FULL_LONGITUDE
    }
    var midLongitude = (lon1 + lon2) / 2
    if (midLongitude > MAX_LONGITUDE) midLongitude -= FULL_LONGITUDE
    return LatLng(
        latitude = (from.latitude + to.latitude) / 2,
        longitude = midLongitude,
    )
}

private const val ANTIMERIDIAN_DELTA = 180.0
private const val FULL_LONGITUDE = 360.0

object MapNodesBuilder {
    private const val ZERO_EPSILON = 1e-9

    fun pointsFromContacts(contacts: List<ContactDto>): List<MapPoint> = contacts.mapNotNull { contact ->
        val coordinate = LatLng(contact.latitude, contact.longitude)
        if (!coordinate.isValid) return@mapNotNull null
        if (abs(coordinate.latitude) < ZERO_EPSILON && abs(coordinate.longitude) < ZERO_EPSILON) {
            return@mapNotNull null
        }
        MapPoint(
            id = contact.id.value,
            coordinate = coordinate,
            pinStyle = pinStyleFor(contact),
            label = contact.nickname?.takeIf { it.isNotEmpty() } ?: contact.name,
            isClusterable = true,
        )
    }

    fun pointsFromDiscovered(nodes: List<DiscoveredNodeRecord>, existingContactKeyHexes: Set<String>): List<MapPoint> {
        return nodes.mapNotNull { node ->
            if (!node.hasLocation) return@mapNotNull null
            if (node.publicKey.toUppercaseHex() in existingContactKeyHexes) return@mapNotNull null
            MapPoint(
                id = node.id.value,
                coordinate = LatLng(node.latitude, node.longitude),
                pinStyle = pinStyleFor(node.contactType),
                label = node.name,
                isClusterable = true,
            )
        }
    }

    private fun pinStyleFor(contact: ContactDto): PinStyle = pinStyleFor(ContactType.fromRaw(contact.typeRawValue))

    private fun pinStyleFor(type: ContactType?): PinStyle = when (type) {
        ContactType.REPEATER -> PinStyle.CONTACT_REPEATER
        ContactType.ROOM -> PinStyle.CONTACT_ROOM
        ContactType.SENSOR -> PinStyle.CONTACT_SENSOR
        else -> PinStyle.CONTACT_CHAT
    }
}

data class MapPoint(
    val id: String,
    val coordinate: LatLng,
    val pinStyle: PinStyle,
    val label: String?,
    val isClusterable: Boolean,
    val hopIndex: Int? = null,
    val badgeText: String? = null,
)

enum class PinStyle(val rawValue: String) {
    CONTACT_CHAT("contactChat"),
    CONTACT_REPEATER("contactRepeater"),
    CONTACT_ROOM("contactRoom"),
    CONTACT_SENSOR("contactSensor"),
    REPEATER("repeater"),
    REPEATER_RING_BLUE("repeaterRingBlue"),
    REPEATER_RING_GREEN("repeaterRingGreen"),
    REPEATER_RING_WHITE("repeaterRingWhite"),
    REPEATER_HOP("repeaterHop"),
    POINT_A("pointA"),
    POINT_B("pointB"),
    CROSSHAIR("crosshair"),
    OBSTRUCTION("obstruction"),
    BADGE("badge"),
    DROPPED_PIN("droppedPin"),

    LOCATION_FIX("locationFix"),

    LOCATION_FIX_LATEST("locationFixLatest"),

    REPEATER_DOT("repeaterDot"),

    REPEATER_DOT_SELECTED("repeaterDotSelected"),

    RADIO_DOT("radioDot"),
}

// Pin provider zoom ceilings so MapLibre overzooms instead of requesting nonexistent tiles.
object MapRasterMaxZoom {
    const val SATELLITE = 19
    const val TOPO = 17
}

fun MapStyleSelection.rasterMaxZoom(): Int? = when (this) {
    MapStyleSelection.STANDARD -> null
    MapStyleSelection.SATELLITE -> MapRasterMaxZoom.SATELLITE
    MapStyleSelection.TOPO -> MapRasterMaxZoom.TOPO
}

data class MapScaleBarModel(val label: String, val fractionOfViewport: Float)

// Raster sources are XYZ (Y increases southward), except Esri which uses {z}/{y}/{x}.
object MapTileUrls {
    const val OPEN_FREE_MAP_LIBERTY = "https://tiles.openfreemap.org/styles/liberty"
    const val OPEN_FREE_MAP_DARK = "https://tiles.openfreemap.org/styles/dark"
    const val ESRI_WORLD_IMAGERY =
        "https://server.arcgisonline.com/arcgis/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"
    const val OPEN_TOPO_MAP_A = "https://a.tile.opentopomap.org/{z}/{x}/{y}.png"
    const val OPEN_TOPO_MAP_B = "https://b.tile.opentopomap.org/{z}/{x}/{y}.png"
    const val OPEN_TOPO_MAP_C = "https://c.tile.opentopomap.org/{z}/{x}/{y}.png"
}

class MetricSnrBadgeFormatter(
    override val snrUnit: String = "dB",
    private val system: MeasurementSystem = MeasurementSystem.METRIC,
    private val symbols: LocalizedLengthSymbols = LocalizedLengthSymbols.LATIN,
) : SnrBadgeFormatter {
    override fun formatDistance(meters: Double): String = formatRoadDistanceMeters(meters, system, symbols)

    override fun formatSnr(snr: Double): String = formatOneDecimal(snr)

    private fun formatOneDecimal(value: Double): String {
        val scaled = round(value * ONE_DECIMAL_SCALE) / ONE_DECIMAL_SCALE
        val asInt = scaled.toInt()
        return if (scaled == asInt.toDouble()) {
            "$asInt.0"
        } else {
            scaled.toString()
        }
    }

    companion object {
        private const val ONE_DECIMAL_SCALE = 10.0
    }
}

fun isNetworkOfflineFromInternetCapability(hasInternet: Boolean?): Boolean = hasInternet != true

// Startup active-network probe must not overwrite an earlier capability callback report.
class NetworkOfflineState(initialHasInternet: Boolean?) {
    private var reportedInternet = false
    private val offline = MutableStateFlow(isNetworkOfflineFromInternetCapability(initialHasInternet))
    val isOffline: StateFlow<Boolean> = offline.asStateFlow()

    fun onReportedInternet(hasInternet: Boolean) {
        reportedInternet = true
        offline.value = isNetworkOfflineFromInternetCapability(hasInternet)
    }

    fun onStartupProbe(hasInternet: Boolean?) {
        if (reportedInternet) return
        offline.value = isNetworkOfflineFromInternetCapability(hasInternet)
    }

    fun onRouteLost(hasInternet: Boolean?) {
        reportedInternet = false
        offline.value = isNetworkOfflineFromInternetCapability(hasInternet)
    }
}

interface RegionalAreasMatcher {
    fun matchSubdivision(country: String, normalized: String?): String?

    fun matchCounty(country: String, state: String?, normalized: String?): String?
}

fun mapScaleBarModel(
    region: MapCameraRegion,
    useMetric: Boolean,
    symbols: LocalizedLengthSymbols = LocalizedLengthSymbols.LATIN,
): MapScaleBarModel? {
    val viewportMeters = visibleWidthMeters(region) ?: return null
    if (viewportMeters < MIN_VIEWPORT_METERS) return null
    return if (useMetric) {
        metricScale(viewportMeters, symbols)
    } else {
        imperialScale(viewportMeters, symbols)
    }
}

private fun visibleWidthMeters(region: MapCameraRegion): Double? {
    if (!region.spanLonDeg.isFinite() || region.spanLonDeg <= 0.0) return null
    if (!region.center.latitude.isFinite()) return null
    val latRad = region.center.latitude * PI / DEGREES_PER_HALF_TURN
    val meters = region.spanLonDeg * METERS_PER_DEGREE * abs(cos(latRad))
    return meters.takeIf { it.isFinite() && it > 0.0 }
}

private fun metricScale(viewportMeters: Double, symbols: LocalizedLengthSymbols): MapScaleBarModel? {
    val nice = niceNumberAtMost(viewportMeters * TARGET_FRACTION) ?: return null
    val fraction = (nice / viewportMeters).toFloat()
    if (fraction <= 0f) return null
    val label = if (nice >= METERS_PER_KM) {
        "${formatWhole(nice / METERS_PER_KM)} ${symbols.kilometer}"
    } else {
        "${formatWhole(nice)} ${symbols.meter}"
    }
    return MapScaleBarModel(label = label, fractionOfViewport = fraction)
}

private fun imperialScale(viewportMeters: Double, symbols: LocalizedLengthSymbols): MapScaleBarModel? {
    val viewportMiles = viewportMeters / METERS_PER_MILE
    val useMiles = viewportMiles * TARGET_FRACTION >= 1.0
    val viewport = if (useMiles) viewportMiles else viewportMeters / METERS_PER_FOOT
    val unit = if (useMiles) symbols.mile else symbols.foot
    val nice = niceNumberAtMost(viewport * TARGET_FRACTION) ?: return null
    val fraction = (nice / viewport).toFloat()
    return if (fraction > 0f) {
        MapScaleBarModel(label = "${formatWhole(nice)} $unit", fractionOfViewport = fraction)
    } else {
        null
    }
}

internal fun niceNumberAtMost(max: Double): Double? {
    if (max <= 0.0 || !max.isFinite()) return null
    var nice = niceNumber(max)
    if (nice > max) {
        nice = niceNumber(max / 2.0)
    }
    return nice.takeIf { it > 0.0 && it <= max }
}

private fun niceNumber(raw: Double): Double {
    val exp = 10.0.pow(floor(log10(raw)))
    val mantissa = raw / exp
    val niceMantissa = when {
        mantissa < ONE_TO_TWO_CUTOFF -> 1.0
        mantissa < TWO_TO_FIVE_CUTOFF -> 2.0
        mantissa < FIVE_TO_TEN_CUTOFF -> FIVE_MANTISSA
        else -> TEN_MANTISSA
    }
    return niceMantissa * exp
}

private fun formatWhole(value: Double): String {
    val asLong = value.toLong()
    return if (value == asLong.toDouble()) asLong.toString() else value.toString()
}

private val IMPERIAL_SCALE_REGIONS = setOf("US", "LR", "MM", "GB")
private const val METERS_PER_DEGREE = 111_320.0
private const val METERS_PER_KM = 1000.0
private const val METERS_PER_MILE = 1609.344
private const val METERS_PER_FOOT = 0.3048
private const val TARGET_FRACTION = 1.0 / 3.0
private const val DEGREES_PER_HALF_TURN = 180.0
private const val ONE_TO_TWO_CUTOFF = 1.5
private const val TWO_TO_FIVE_CUTOFF = 3.5
private const val FIVE_TO_TEN_CUTOFF = 7.5
private const val FIVE_MANTISSA = 5.0
private const val TEN_MANTISSA = 10.0
private const val MIN_VIEWPORT_METERS = 1.0
