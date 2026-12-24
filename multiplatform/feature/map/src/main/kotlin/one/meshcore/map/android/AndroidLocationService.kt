package one.meshcore.map.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.map.LatLng
import one.meshcore.map.LocationAuthorizationStatus
import one.meshcore.map.LocationService
import one.meshcore.map.LocationServiceError
import one.meshcore.map.isAuthorized
import one.meshcore.map.shouldPromptForLocation
import one.meshcore.settings.PersistentLogger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class AndroidLocationService(
    private val context: Context,
    private val scope: CoroutineScope,
    private val requestSystemPermission: () -> Boolean = { false },
    private val hasAskedLocation: () -> Boolean = { false },
    private val isAskedWarmed: () -> Boolean = { true },
    private val awaitAskedWarmup: suspend () -> Unit = {},
) : LocationService {
    private val _authorizationStatus = MutableStateFlow(readAuthorization())
    override val authorizationStatus: StateFlow<LocationAuthorizationStatus> = _authorizationStatus.asStateFlow()

    private val _currentLocation = MutableStateFlow<LatLng?>(null)
    override val currentLocation: StateFlow<LatLng?> = _currentLocation.asStateFlow()

    private val _currentAltitudeMeters = MutableStateFlow<Double?>(null)
    override val currentAltitudeMeters: StateFlow<Double?> = _currentAltitudeMeters.asStateFlow()

    private val _isRequestingLocation = MutableStateFlow(false)
    override val isRequestingLocation: StateFlow<Boolean> = _isRequestingLocation.asStateFlow()

    private val requestCountLock = Any()
    private var requestsInFlight = 0

    private val logger = PersistentLogger(scope, category = "LocationService")

    private val hasPrompted = AtomicBoolean(false)

    init {
        if (!isAskedWarmed()) {
            scope.launch {
                awaitAskedWarmup()
                refreshAuthorization()
            }
        }
    }

    suspend fun awaitWarmup() {
        awaitAskedWarmup()
        refreshAuthorization()
    }

    override fun refreshAuthorization() {
        _authorizationStatus.value = readAuthorization()
    }

    override fun requestPermissionIfNeeded() {
        if (!isAskedWarmed()) {
            scope.launch {
                awaitAskedWarmup()
                requestPermissionIfNeeded()
            }
            return
        }
        tryRequestPermissionIfNeeded()
    }

    private fun tryRequestPermissionIfNeeded(): Boolean {
        refreshAuthorization()
        if (!shouldPromptForLocation(_authorizationStatus.value, hasPrompted.get())) return false
        val launched = requestSystemPermission()
        if (launched) {
            hasPrompted.set(true)
        }
        return launched
    }

    @Suppress("TooGenericExceptionCaught")
    override fun requestLocation() {
        scope.launch {
            try {
                requestCurrentLocation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logger.warning("Location request failed: ${error::class.simpleName}")
            }
        }
    }

    override suspend fun requestCurrentLocation(timeout: Duration): LatLng {
        awaitAskedWarmup()
        refreshAuthorization()
        if (!_authorizationStatus.value.isAuthorized) {
            if (_authorizationStatus.value == LocationAuthorizationStatus.NOT_DETERMINED) {
                if (!tryRequestPermissionIfNeeded()) {
                    refreshAuthorization()
                    throw LocationServiceError.NotAuthorized(_authorizationStatus.value)
                }
                val decided = withTimeoutOrNull(PERMISSION_DECISION_TIMEOUT) {
                    authorizationStatus.first { it != LocationAuthorizationStatus.NOT_DETERMINED }
                }
                if (decided == null || !decided.isAuthorized) {
                    refreshAuthorization()
                    throw LocationServiceError.NotAuthorized(_authorizationStatus.value)
                }
            } else {
                throw LocationServiceError.NotAuthorized(_authorizationStatus.value)
            }
        }
        adjustRequestsInFlight(1)
        try {
            val fix = resolveCurrentFixWithFallback(timeout)
            val latLng = LatLng(fix.latitude, fix.longitude)
            _currentLocation.value = latLng
            _currentAltitudeMeters.value = if (fix.hasAltitude()) fix.altitude.takeIf { it.isFinite() } else null
            return latLng
        } finally {
            adjustRequestsInFlight(-1)
        }
    }

    private suspend fun resolveCurrentFixWithFallback(timeout: Duration): Location {
        val hasFine = hasFineLocationPermission()
        return try {
            withTimeoutOrNull(timeout) { awaitSingleFix(hasFine) }
        } catch (error: LocationServiceError.RequestFailed) {
            recentLastKnownLocation(hasFine) ?: throw error
        }
            ?: recentLastKnownLocation(hasFine)
            ?: throw LocationServiceError.LocationTimeout
    }

    private fun adjustRequestsInFlight(delta: Int) = synchronized(requestCountLock) {
        requestsInFlight += delta
        _isRequestingLocation.value = requestsInFlight > 0
    }

    @SuppressLint("MissingPermission")
    private suspend fun awaitSingleFix(hasFine: Boolean): Location {
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: throw LocationServiceError.RequestFailed(NO_PROVIDER_REASON)
        val candidateRaceProviders = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (hasFine) {
                listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER)
            } else {
                listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER)
            }
        } else if (hasFine) {
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        } else {
            listOf(LocationManager.NETWORK_PROVIDER)
        }
        val raceProviders = candidateRaceProviders
            .filter { manager.allProviders.contains(it) && manager.isProviderEnabled(it) }
        if (raceProviders.size > 1) return raceFixes(manager, raceProviders)

        val provider = raceProviders.firstOrNull()
            ?: bestEnabledProvider(manager, includeFineOnly = hasFine)
            ?: throw LocationServiceError.RequestFailed(NO_PROVIDER_REASON)
        return awaitProviderFix(manager, provider)
    }

    @SuppressLint("MissingPermission")
    private fun recentLastKnownLocation(hasFine: Boolean): Location? {
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val nowMillis = System.currentTimeMillis()
        val eligibleProviders = PROVIDER_PREFERENCE.filter { provider ->
            (provider != FUSED_PROVIDER_COMPAT || Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) &&
                (hasFine || provider != LocationManager.GPS_PROVIDER) &&
                runCatching { manager.allProviders.contains(provider) }.getOrDefault(false)
        }
        return eligibleProviders.mapNotNull { provider ->
            runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
        }.filter { fix ->
            val ageMillis = nowMillis - fix.time
            ageMillis in 0L..LAST_KNOWN_MAX_AGE_MILLIS &&
                (!fix.hasAccuracy() || fix.accuracy <= LAST_KNOWN_MAX_ACCURACY_METERS)
        }.maxByOrNull { it.time }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun raceFixes(manager: LocationManager, providers: List<String>): Location = coroutineScope {
        val winner = CompletableDeferred<Location>()
        val remaining = AtomicInteger(providers.size)
        for (provider in providers) {
            launch {
                try {
                    val fix = awaitProviderFix(manager, provider)
                    winner.complete(fix)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: LocationServiceError.NotAuthorized) {
                    if (!error.status.isAuthorized || remaining.decrementAndGet() == 0) {
                        winner.completeExceptionally(error)
                    }
                } catch (error: Exception) {
                    if (remaining.decrementAndGet() == 0) {
                        winner.completeExceptionally(error)
                    }
                }
            }
        }
        try {
            winner.await()
        } finally {
            coroutineContext.cancelChildren()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun awaitProviderFix(manager: LocationManager, provider: String): Location =
        suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            try {
                LocationManagerCompat.getCurrentLocation(
                    manager,
                    provider,
                    signal,
                    context.mainExecutor,
                ) { location ->
                    if (!continuation.isActive) return@getCurrentLocation
                    if (location != null) {
                        continuation.resume(location)
                    } else {
                        continuation.resumeWithException(LocationServiceError.RequestFailed(NO_FIX_REASON))
                    }
                }
            } catch (revoked: SecurityException) {
                refreshAuthorization()
                val denied = LocationServiceError.NotAuthorized(_authorizationStatus.value)
                denied.initCause(revoked)
                continuation.resumeWithException(denied)
            }
        }

    private fun bestEnabledProvider(manager: LocationManager, includeFineOnly: Boolean): String? =
        PROVIDER_PREFERENCE.firstOrNull { provider ->
            if (provider == FUSED_PROVIDER_COMPAT &&
                Build.VERSION.SDK_INT < Build.VERSION_CODES.S
            ) {
                return@firstOrNull false
            }
            if (!includeFineOnly && provider == LocationManager.GPS_PROVIDER) return@firstOrNull false
            manager.allProviders.contains(provider) && manager.isProviderEnabled(provider)
        }

    private fun hasFineLocationPermission(): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun readAuthorization(): LocationAuthorizationStatus =
        context.locationAuthorizationStatus(hasAsked = hasAskedLocation())

    private companion object {
        const val FUSED_PROVIDER_COMPAT = "fused"

        val PROVIDER_PREFERENCE = listOf(
            FUSED_PROVIDER_COMPAT,
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER,
        )

        const val NO_PROVIDER_REASON = "no enabled location provider"
        const val NO_FIX_REASON = "no location fix"
        const val LAST_KNOWN_MAX_AGE_MILLIS = 5 * 60_000L
        const val LAST_KNOWN_MAX_ACCURACY_METERS = 500f
        val PERMISSION_DECISION_TIMEOUT = 30.seconds
    }
}
