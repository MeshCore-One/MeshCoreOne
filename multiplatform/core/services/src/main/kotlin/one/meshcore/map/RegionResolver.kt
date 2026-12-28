package one.meshcore.map

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.backup.RegionSelection
import one.meshcore.backup.RegionSource
import one.meshcore.chat.translation.platformRegionDisplayName
import one.meshcore.settings.RadioPresets
import one.meshcore.theme.AppColorSchemePreference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

class RegionResolver(
    private val location: LocationService,
    private val geocoder: Geocoder,
    private val regionalAreas: RegionalAreasMatcher,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val cacheMutex = Mutex()
    private val cache = mutableMapOf<CacheKey, CachedResult>()

    suspend fun resolve(): RegionSelection? {
        if (!location.isAuthorized) return null
        val loc = currentLocationOrNull() ?: return null
        val key = CacheKey(loc)
        cached(key)?.let { return it }
        return selectionFor(loc)?.also { store(key, it) }
    }

    private suspend fun currentLocationOrNull(): LatLng? = locationFixOrNull {
        location.requestCurrentLocation(LOCATION_TIMEOUT)
    }

    private suspend fun selectionFor(loc: LatLng): RegionSelection? {
        val result = reverseGeocode(loc) ?: return null
        val countryCode = result.countryCode ?: return null
        val normalizedAdmin = result.administrativeArea?.let(::normalize)
        val normalizedCounty = result.subAdministrativeArea
            ?.let(::normalize)
            ?.replace(COUNTY_SUFFIX, "")
        val adminCode = regionalAreas.matchSubdivision(country = countryCode, normalized = normalizedAdmin)
        val countyKey = regionalAreas.matchCounty(
            country = countryCode,
            state = adminCode,
            normalized = normalizedCounty,
        )
        return RegionSelection(
            countryCode = countryCode,
            administrativeAreaCode = adminCode,
            countyKey = countyKey,
            source = RegionSource.LOCATION,
        )
    }

    private suspend fun reverseGeocode(loc: LatLng): GeocodeResult? = withTimeoutOrNull(GEOCODE_TIMEOUT) {
        reverseGeocodeOrNull(
            geocode = { geocoder.reverseGeocode(loc, GEOCODING_LOCALE) },
            cancelGeocode = geocoder::cancelGeocode,
        )
    }

    private fun normalize(value: String): String = foldDiacritics(value.trim().lowercase())

    private suspend fun cached(key: CacheKey): RegionSelection? = cacheMutex.withLock {
        cache[key]?.takeIf { it.isFresh }?.value
    }

    private suspend fun store(key: CacheKey, value: RegionSelection) {
        cacheMutex.withLock { cache[key] = CachedResult(value, timeSource.markNow()) }
    }

    private data class CacheKey(val lat: Int, val lng: Int) {
        constructor(loc: LatLng) : this(loc.latitude.roundToInt(), loc.longitude.roundToInt())
    }

    private inner class CachedResult(val value: RegionSelection, private val mark: TimeMark) {
        val isFresh: Boolean get() = mark.elapsedNow() < CACHE_TTL
    }

    private companion object {
        val LOCATION_TIMEOUT: Duration = 5.seconds
        val GEOCODE_TIMEOUT: Duration = 5.seconds
        val CACHE_TTL: Duration = 24.hours
        const val GEOCODING_LOCALE = "en_US"
        const val COUNTY_SUFFIX = " county"
    }
}

internal suspend fun reverseGeocodeOrNull(
    geocode: suspend () -> GeocodeResult?,
    cancelGeocode: () -> Unit,
): GeocodeResult? = try {
    geocode()
} catch (cancelled: CancellationException) {
    cancelGeocode()
    throw cancelled
} catch (_: Exception) {
    null
}

internal suspend fun locationFixOrNull(read: suspend () -> LatLng): LatLng? = try {
    read()
} catch (_: LocationServiceError) {
    null
}

object RegionalAreas : RegionalAreasMatcher {
    data class Subdivision(val id: String, val englishName: String)

    data class Country(val id: String, val subdivisions: List<Subdivision> = emptyList())

    enum class AdministrativeAreaKind { STATE, PROVINCE }

    fun administrativeAreaKind(countryCode: String?): AdministrativeAreaKind =
        if (countryCode == "CA") AdministrativeAreaKind.PROVINCE else AdministrativeAreaKind.STATE

    val countries: List<Country> by lazy {
        RadioPresets.catalog.countries.map { entry ->
            Country(
                id = entry.id,
                subdivisions = entry.subdivisions.map { Subdivision(id = it.id, englishName = it.englishName) },
            )
        }
    }

    val usSubdivisions: List<Subdivision> by lazy { subdivisions(US_COUNTRY_CODE) }

    val auSubdivisions: List<Subdivision> by lazy { subdivisions("AU") }

    val caSubdivisions: List<Subdivision> by lazy { subdivisions("CA") }

    fun showsSubdivisionPicker(countryCode: String?): Boolean = subdivisions(countryCode).size > 1

    fun subdivisions(countryCode: String?): List<Subdivision> {
        if (countryCode == null) return emptyList()
        return countries.firstOrNull { it.id == countryCode }?.subdivisions.orEmpty()
    }

    override fun matchSubdivision(country: String, normalized: String?): String? {
        if (normalized == null) return null
        return uniffi.mc1_ffi.matchSubdivision(countryCode = country, normalized = normalized)
    }

    override fun matchCounty(country: String, state: String?, normalized: String?): String? {
        if (state == null || normalized == null) return null
        return uniffi.mc1_ffi.matchCounty(countryCode = country, stateCode = state, normalized = normalized)
    }

    fun countriesSortedByLocalizedName(inLocale: String): List<Country> =
        countries.sortedBy { countryDisplayName(it.id, inLocale) }

    fun displayName(
        region: RegionSelection,
        inLocale: String,
        subdivisionNames: Map<String, String> = emptyMap(),
    ): String {
        val countryName = countryDisplayName(region.countryCode, inLocale)
        val admin = region.administrativeAreaCode ?: return countryName
        val stateName = subdivisionDisplayName(admin, subdivisionNames) ?: admin
        return if (region.countryCode == US_COUNTRY_CODE || region.countryCode == "CA") {
            stateName
        } else {
            "$stateName, $countryName"
        }
    }

    fun countryDisplayName(code: String, inLocale: String): String {
        val name = platformRegionDisplayName(code, inLocale)
        return name.ifBlank { code }
    }

    fun subdivisionDisplayName(code: String, subdivisionNames: Map<String, String> = emptyMap()): String? =
        subdivisionNames[code] ?: englishSubdivisionFallbacks[code]

    private const val US_COUNTRY_CODE = "US"

    private val englishSubdivisionFallbacks: Map<String, String> by lazy {
        (usSubdivisions + auSubdivisions + caSubdivisions).associate { it.id to it.englishName }
    }
}

fun List<LatLng>.boundingRegion(paddingMultiplier: Double = DEFAULT_PADDING_MULTIPLIER): MapCameraRegion? {
    val valid = filter { it.isValid }
    val first = valid.firstOrNull() ?: return null

    var minLat = first.latitude
    var maxLat = first.latitude
    val longitudes = DoubleArray(valid.size)
    for (index in valid.indices) {
        val coord = valid[index]
        minLat = min(minLat, coord.latitude)
        maxLat = max(maxLat, coord.latitude)
        longitudes[index] = normalizedBoundingLongitude(coord.longitude)
    }

    longitudes.sort()
    val (arcStart, arcSpan) = shortestLongitudinalArc(longitudes)
    val maxCenteredLat = MAX_LATITUDE - MIN_SPAN_DEG / 2.0
    val centerLat = ((minLat + maxLat) / 2.0).coerceIn(-maxCenteredLat, maxCenteredLat)
    var centerLon = arcStart + arcSpan / 2.0
    if (centerLon > HALF_CIRCLE_DEG) {
        centerLon -= MAX_LON_SPAN_DEG
    } else if (centerLon < -HALF_CIRCLE_DEG) {
        centerLon += MAX_LON_SPAN_DEG
    }
    centerLon = centerLon.coerceIn(-HALF_CIRCLE_DEG, HALF_CIRCLE_DEG)

    val rawLatDelta = max(MIN_SPAN_DEG, (maxLat - minLat) * paddingMultiplier)
    val rawLonDelta = max(MIN_SPAN_DEG, arcSpan * paddingMultiplier)

    val maxLatDelta = (MAX_LATITUDE - abs(centerLat)) * 2.0
    val latDelta = max(MIN_SPAN_DEG, min(rawLatDelta, maxLatDelta))
    val lonDelta = min(rawLonDelta, MAX_LON_SPAN_DEG)

    return MapCameraRegion(
        center = LatLng(latitude = centerLat, longitude = centerLon),
        spanLatDeg = latDelta,
        spanLonDeg = lonDelta,
    )
}

private fun normalizedBoundingLongitude(longitude: Double): Double {
    var wrapped = longitude % MAX_LON_SPAN_DEG
    if (wrapped >= HALF_CIRCLE_DEG) {
        wrapped -= MAX_LON_SPAN_DEG
    } else if (wrapped < -HALF_CIRCLE_DEG) {
        wrapped += MAX_LON_SPAN_DEG
    }
    return if (wrapped == HALF_CIRCLE_DEG) -HALF_CIRCLE_DEG else wrapped
}

private fun shortestLongitudinalArc(sortedLongitudes: DoubleArray): Pair<Double, Double> {
    if (sortedLongitudes.size <= 1) {
        return (sortedLongitudes.firstOrNull() ?: 0.0) to 0.0
    }
    var maxGap = (sortedLongitudes.first() + MAX_LON_SPAN_DEG) - sortedLongitudes.last()
    var arcStart = sortedLongitudes.first()
    for (index in 0 until sortedLongitudes.lastIndex) {
        val gap = sortedLongitudes[index + 1] - sortedLongitudes[index]
        if (gap > maxGap) {
            maxGap = gap
            arcStart = sortedLongitudes[index + 1]
        }
    }
    return arcStart to max(0.0, MAX_LON_SPAN_DEG - maxGap)
}

fun hasPinsForCenterAll(contactPoints: List<MapPoint>, discoveredPoints: List<MapPoint>): Boolean =
    contactPoints.isNotEmpty() || discoveredPoints.isNotEmpty()

fun centerAllRegion(contactPoints: List<MapPoint>, discoveredPoints: List<MapPoint>): MapCameraRegion? =
    (contactPoints + discoveredPoints).map { it.coordinate }.boundingRegion()

fun centerAllFit(
    contactPoints: List<MapPoint>,
    discoveredPoints: List<MapPoint>,
    radioLocation: LatLng? = null,
): MapCameraFit.Result? {
    val coords = (contactPoints + discoveredPoints).map { it.coordinate }
    val anchor = radioLocation?.let { MapCameraFit.AnchorMode.Soft(it, includeInRegion = false) }
        ?: MapCameraFit.AnchorMode.None
    return MapCameraFit.fit(coords, anchor = anchor)
}

private const val DEFAULT_PADDING_MULTIPLIER = 1.5
private const val MIN_SPAN_DEG = 0.01
private const val MAX_LON_SPAN_DEG = 360.0
private const val HALF_CIRCLE_DEG = 180.0

interface Geocoder {
    suspend fun reverseGeocode(location: LatLng, preferredLocale: String?): GeocodeResult?

    fun cancelGeocode()
}

data class GeocodeResult(val countryCode: String?, val administrativeArea: String?, val subAdministrativeArea: String?)

fun MapFilterState.activeAdvancedDimensions(host: MapFilterHost): List<MapAdvancedFilterDimension> =
    if (!host.includesAdvanced) {
        emptyList()
    } else {
        MapAdvancedFilterDimension.entries.filter {
            when (it) {
                MapAdvancedFilterDimension.LAST_HEARD -> lastHeard.isActive
                MapAdvancedFilterDimension.HOPS -> hops.isActive
            }
        }
    }

fun MapFilterState.allowsAdvanced(heardAt: Long?, hops: Int?, now: Long): Boolean =
    lastHeard.contains(heardAt, now) && this.hops.contains(hops)

fun MapFilterState.clear(dimension: MapAdvancedFilterDimension): MapFilterState = when (dimension) {
    MapAdvancedFilterDimension.LAST_HEARD -> copy(lastHeard = MapLastHeardRange.ANY)
    MapAdvancedFilterDimension.HOPS -> copy(hops = MapHopRange.ANY)
}

fun MapFilterState.resetAdvanced(): MapFilterState = copy(lastHeard = MapLastHeardRange.ANY, hops = MapHopRange.ANY)

fun resolveMapIsDark(preference: AppColorSchemePreference, systemDark: Boolean): Boolean = when (preference) {
    AppColorSchemePreference.SYSTEM -> systemDark
    AppColorSchemePreference.LIGHT -> false
    AppColorSchemePreference.DARK -> true
}

fun mapsAppearancePreference(stored: AppColorSchemePreference?): AppColorSchemePreference =
    stored ?: AppColorSchemePreference.SYSTEM

fun basemapStyleUrl(
    style: MapStyleSelection,
    preference: AppColorSchemePreference,
    systemDark: Boolean,
    isOffline: Boolean,
): String = style.styleUrl(isDarkMode = resolveMapIsDark(preference, systemDark), isOffline = isOffline)

fun mapStyleFromRaw(raw: String?): MapStyleSelection =
    MapStyleSelection.fromRaw(raw.orEmpty()) ?: MapStyleSelection.STANDARD
