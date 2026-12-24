package one.meshcore.testing.map

import kotlinx.coroutines.flow.MutableStateFlow
import one.meshcore.map.GeoHttpClient
import one.meshcore.map.GeoHttpResponse
import one.meshcore.map.GeocodeResult
import one.meshcore.map.Geocoder
import one.meshcore.map.LatLng
import one.meshcore.map.LocationAuthorizationStatus
import one.meshcore.map.LocationService
import one.meshcore.map.RegionalAreasMatcher
import kotlin.time.Duration

class FakeLocationService(
    status: LocationAuthorizationStatus = LocationAuthorizationStatus.AUTHORIZED_WHEN_IN_USE,
    private val locationResult: () -> LatLng = { LatLng(0.0, 0.0) },
) : LocationService {
    override val authorizationStatus = MutableStateFlow(status)
    override val currentLocation = MutableStateFlow<LatLng?>(null)
    override val currentAltitudeMeters = MutableStateFlow<Double?>(null)
    override val isRequestingLocation = MutableStateFlow(false)

    var requestCount = 0
        private set

    override fun requestPermissionIfNeeded() = Unit

    override fun requestLocation() = Unit

    override suspend fun requestCurrentLocation(timeout: Duration): LatLng {
        requestCount++
        return locationResult()
    }
}

class FakeGeocoder(
    private val result: GeocodeResult? = null,
    private val onReverse: (suspend () -> GeocodeResult?)? = null,
) : Geocoder {
    var cancelCount = 0
        private set
    var lastLocale: String? = null
        private set

    override suspend fun reverseGeocode(location: LatLng, preferredLocale: String?): GeocodeResult? {
        lastLocale = preferredLocale
        return onReverse?.invoke() ?: result
    }

    override fun cancelGeocode() {
        cancelCount++
    }
}

class FakeRegionalAreasMatcher(private val subdivision: String? = null, private val county: String? = null) :
    RegionalAreasMatcher {
    var subdivisionNormalized: String? = null
        private set
    var countyNormalized: String? = null
        private set

    override fun matchSubdivision(country: String, normalized: String?): String? {
        subdivisionNormalized = normalized
        return subdivision
    }

    override fun matchCounty(country: String, state: String?, normalized: String?): String? {
        countyNormalized = normalized
        return county
    }
}

class FakeGeoHttpClient(private val responder: suspend (String) -> GeoHttpResponse) : GeoHttpClient {
    val requestedUrls = mutableListOf<String>()

    override suspend fun get(url: String): GeoHttpResponse {
        requestedUrls.add(url)
        return responder(url)
    }
}
