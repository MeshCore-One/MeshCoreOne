package one.meshcore.map.android

import android.Manifest
import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import one.meshcore.map.LatLng
import one.meshcore.map.LocationServiceError
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], shadows = [CompatCurrentLocationShadow::class])
class AndroidLocationServiceAndroidHostTest {
    private val scope = CoroutineScope(SupervisorJob())

    @Before
    fun resetShadow() {
        CompatCurrentLocationShadow.reset()
    }

    @After
    fun cancelScope() {
        scope.cancel()
    }

    @Test
    fun currentFixIsPublishedFromTheCompatCall() {
        val service = grantedService()
        val shadow = locationShadow()
        enableGps(shadow)
        rememberFix(shadow)

        val fix = requestFix(service)

        assertEquals(FIX_LATITUDE, fix.latitude)
        assertEquals(FIX_LONGITUDE, fix.longitude)
        assertEquals(LatLng(FIX_LATITUDE, FIX_LONGITUDE), service.currentLocation.value)
        assertNull(service.currentAltitudeMeters.value)
        assertEquals(LocationManager.GPS_PROVIDER, CompatCurrentLocationShadow.observedProvider)
        assertTrue(CompatCurrentLocationShadow.currentLocationSawCompat)
        assertFalse(service.isRequestingLocation.value)
    }

    @Test
    fun currentFixPublishesAltitudeWhenPresentAndClearsWhenAbsent() {
        val service = grantedService()
        val shadow = locationShadow()
        enableGps(shadow)
        shadow.setLastKnownLocation(
            LocationManager.GPS_PROVIDER,
            freshFix().apply { altitude = 412.5 },
        )

        requestFix(service)
        assertEquals(412.5, service.currentAltitudeMeters.value)

        shadow.setLastKnownLocation(LocationManager.GPS_PROVIDER, freshFix())
        requestFix(service)
        assertNull(service.currentAltitudeMeters.value)
    }

    @Test
    fun nullFixFailsTheRequest() {
        CompatCurrentLocationShadow.mode = CompatCurrentLocationShadow.Mode.NullFix
        val service = grantedService()
        enableGps(locationShadow())

        val error = assertFailsWith<LocationServiceError.RequestFailed> {
            requestFix(service)
        }

        assertEquals(NO_FIX_REASON, error.reason)
        assertNull(service.currentLocation.value)
        assertTrue(CompatCurrentLocationShadow.currentLocationSawCompat)
        assertFalse(service.isRequestingLocation.value)
    }

    @Test
    fun noEnabledProviderFailsBeforeTheCompatCall() {
        val service = grantedService()
        val shadow = locationShadow()
        shadow.setLocationEnabled(false)

        val error = assertFailsWith<LocationServiceError.RequestFailed> {
            runBlocking { service.requestCurrentLocation(REQUEST_TIMEOUT) }
        }

        assertEquals(NO_PROVIDER_REASON, error.reason)
        assertFalse(CompatCurrentLocationShadow.currentLocationSawCompat)
        assertNull(CompatCurrentLocationShadow.observedProvider)
    }

    @Test
    fun cancellingTheRequestCancelsThePlatformSignal() {
        CompatCurrentLocationShadow.mode = CompatCurrentLocationShadow.Mode.Hold
        val service = grantedService()
        enableGps(locationShadow())
        val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val job = requestScope.launch {
                service.requestCurrentLocation(REQUEST_TIMEOUT)
            }
            assertTrue(CompatCurrentLocationShadow.arrived.await(SIGNAL_WAIT_SECONDS, TimeUnit.SECONDS))
            val signal = CompatCurrentLocationShadow.heldSignal
            assertNotNull(signal)
            job.cancel()
            runBlocking { job.join() }
            assertTrue(signal.isCanceled)
            assertTrue(CompatCurrentLocationShadow.currentLocationSawCompat)
        } finally {
            requestScope.cancel()
        }
    }

    @Test
    fun aRevokedGrantFailsAsNotAuthorized() {
        CompatCurrentLocationShadow.mode = CompatCurrentLocationShadow.Mode.Revoked
        val service = grantedService()
        enableGps(locationShadow())

        assertFailsWith<LocationServiceError.NotAuthorized> {
            requestFix(service)
        }

        assertFalse(service.isRequestingLocation.value)
    }

    @Test
    fun anOverlappingRequestKeepsTheRequestingFlagUntilItFinishes() {
        CompatCurrentLocationShadow.mode = CompatCurrentLocationShadow.Mode.Hold
        CompatCurrentLocationShadow.arrived = java.util.concurrent.CountDownLatch(2)
        val service = grantedService()
        enableGps(locationShadow())
        val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val first = requestScope.launch { service.requestCurrentLocation(REQUEST_TIMEOUT) }
            val second = requestScope.launch { service.requestCurrentLocation(REQUEST_TIMEOUT) }
            assertTrue(CompatCurrentLocationShadow.arrived.await(SIGNAL_WAIT_SECONDS, TimeUnit.SECONDS))

            runBlocking { first.cancelAndJoin() }
            assertTrue(service.isRequestingLocation.value)

            runBlocking { second.cancelAndJoin() }
            assertFalse(service.isRequestingLocation.value)
        } finally {
            requestScope.cancel()
        }
    }

    @Test
    @Config(sdk = [28], shadows = [CompatCurrentLocationShadow::class])
    fun pre30FreshLastKnownFixStillComesThroughCompat() {
        CompatCurrentLocationShadow.recordLastKnownCaller = true
        val service = grantedService()
        val shadow = locationShadow()
        enableGps(shadow)
        rememberFix(shadow)

        val fix = requestFix(service)

        assertEquals(LatLng(FIX_LATITUDE, FIX_LONGITUDE), fix)
        assertTrue(LocationManager.GPS_PROVIDER in CompatCurrentLocationShadow.lastKnownProviders)
        assertTrue(CompatCurrentLocationShadow.lastKnownSawCompat)
    }

    @Test
    @Config(sdk = [30], shadows = [CompatCurrentLocationShadow::class])
    fun pre31RacesGpsAndNetworkAndTakesNetworkFixWhenGpsHangs() {
        CompatCurrentLocationShadow.providerModes[LocationManager.GPS_PROVIDER] = CompatCurrentLocationShadow.Mode.Hold
        CompatCurrentLocationShadow.providerModes[LocationManager.NETWORK_PROVIDER] =
            CompatCurrentLocationShadow.Mode.Platform
        CompatCurrentLocationShadow.arrived = java.util.concurrent.CountDownLatch(2)
        val service = grantedService()
        val shadow = locationShadow()
        shadow.setLocationEnabled(true)
        shadow.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadow.setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
        @Suppress("DEPRECATION")
        shadow.setLastKnownLocation(
            LocationManager.NETWORK_PROVIDER,
            Location(LocationManager.NETWORK_PROVIDER).apply {
                latitude = FIX_LATITUDE
                longitude = FIX_LONGITUDE
                time = System.currentTimeMillis()
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            },
        )

        val fix = requestFix(service)

        assertEquals(LatLng(FIX_LATITUDE, FIX_LONGITUDE), fix)
        assertTrue(LocationManager.GPS_PROVIDER in CompatCurrentLocationShadow.observedProviders)
        assertTrue(LocationManager.NETWORK_PROVIDER in CompatCurrentLocationShadow.observedProviders)
    }

    @Test
    fun detachedBridgeDoesNotConsumePromptFlag() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val service = AndroidLocationService(
            context = context,
            scope = scope,
            requestSystemPermission = { false },
            hasAskedLocation = { false },
        )

        service.requestPermissionIfNeeded()

        var prompted = false
        val reattached = AndroidLocationService(
            context = context,
            scope = scope,
            requestSystemPermission = {
                prompted = true
                true
            },
            hasAskedLocation = { false },
        )
        reattached.requestPermissionIfNeeded()
        assertTrue(prompted)
    }

    @Test
    @Config(sdk = [33], shadows = [CompatCurrentLocationShadow::class])
    fun api31RacesFusedAndGpsAndFallsBackToRecentAccurateLastKnownLocation() {
        CompatCurrentLocationShadow.providerModes[LocationManager.FUSED_PROVIDER] =
            CompatCurrentLocationShadow.Mode.Hold
        CompatCurrentLocationShadow.providerModes[LocationManager.GPS_PROVIDER] =
            CompatCurrentLocationShadow.Mode.Platform
        CompatCurrentLocationShadow.arrived = java.util.concurrent.CountDownLatch(2)
        val service = grantedService()
        val shadow = locationShadow()
        shadow.setLocationEnabled(true)
        shadow.setProviderEnabled(LocationManager.FUSED_PROVIDER, true)
        shadow.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        @Suppress("DEPRECATION")
        shadow.setLastKnownLocation(
            LocationManager.GPS_PROVIDER,
            freshFix().apply { accuracy = 25f },
        )

        val raced = requestFix(service)
        assertEquals(LatLng(FIX_LATITUDE, FIX_LONGITUDE), raced)
        assertTrue(LocationManager.FUSED_PROVIDER in CompatCurrentLocationShadow.observedProviders)
        assertTrue(LocationManager.GPS_PROVIDER in CompatCurrentLocationShadow.observedProviders)

        shadow.setProviderEnabled(LocationManager.FUSED_PROVIDER, false)
        shadow.setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        shadow.setProviderEnabled(LocationManager.NETWORK_PROVIDER, false)
        shadow.setProviderEnabled(LocationManager.PASSIVE_PROVIDER, false)
        val cached = requestFix(service)
        assertEquals(LatLng(FIX_LATITUDE, FIX_LONGITUDE), cached)

        @Suppress("DEPRECATION")
        shadow.setLastKnownLocation(
            LocationManager.GPS_PROVIDER,
            freshFix().apply {
                accuracy = 800f
            },
        )
        try {
            requestFix(service)
            kotlin.test.fail("Expected coarse (>500m) lastKnownLocation to be rejected")
        } catch (_: LocationServiceError) {
        }
    }

    @Test
    fun pausedWarmupAvoidsUnwarmedRefusalMisclassificationUntilWarmupCompletes() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val warmed = java.util.concurrent.atomic.AtomicBoolean(false)
        val askedOnDisk = java.util.concurrent.atomic.AtomicBoolean(false)
        val warmupGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val service = AndroidLocationService(
            context = context,
            scope = scope,
            hasAskedLocation = { askedOnDisk.get() },
            isAskedWarmed = { warmed.get() },
            awaitAskedWarmup = { warmupGate.await() },
        )

        service.refreshAuthorization()
        assertEquals(one.meshcore.map.LocationAuthorizationStatus.NOT_DETERMINED, service.authorizationStatus.value)

        askedOnDisk.set(true)
        warmed.set(true)
        warmupGate.complete(Unit)
        service.awaitWarmup()
        assertEquals(one.meshcore.map.LocationAuthorizationStatus.DENIED, service.authorizationStatus.value)
    }

    @Test
    fun requestCurrentLocationFailsImmediatelyWhenPermissionPromptDoesNotLaunch() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var attempts = 0
        val service = AndroidLocationService(
            context = context,
            scope = scope,
            requestSystemPermission = {
                attempts += 1
                false
            },
            hasAskedLocation = { false },
        )

        val error = withTimeout(1.seconds) {
            assertFailsWith<LocationServiceError.NotAuthorized> {
                service.requestCurrentLocation(REQUEST_TIMEOUT)
            }
        }

        assertEquals(1, attempts)
        assertEquals(one.meshcore.map.LocationAuthorizationStatus.NOT_DETERMINED, error.status)
    }

    private fun grantedService(): AndroidLocationService {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Shadows.shadowOf(context as Application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        return AndroidLocationService(context, scope, hasAskedLocation = { false })
    }

    private fun locationShadow(): CompatCurrentLocationShadow {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return Shadows.shadowOf(manager) as CompatCurrentLocationShadow
    }

    private fun enableGps(shadow: CompatCurrentLocationShadow) {
        shadow.setLocationEnabled(true)
        shadow.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        shadow.setProviderEnabled(LocationManager.NETWORK_PROVIDER, false)
        shadow.setProviderEnabled(LocationManager.PASSIVE_PROVIDER, false)
    }

    private fun requestFix(service: AndroidLocationService): LatLng = runBlocking {
        val result = async(Dispatchers.Default) {
            service.requestCurrentLocation(REQUEST_TIMEOUT)
        }
        withTimeout(SIGNAL_WAIT_SECONDS.seconds) {
            while (!result.isCompleted) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                if (!result.isCompleted) delay(LOOPER_POLL_MS)
            }
            result.await()
        }
    }

    @Suppress("DEPRECATION")
    private fun rememberFix(shadow: CompatCurrentLocationShadow) {
        shadow.setLastKnownLocation(LocationManager.GPS_PROVIDER, freshFix())
    }

    private fun freshFix(): Location = Location(LocationManager.GPS_PROVIDER).apply {
        latitude = FIX_LATITUDE
        longitude = FIX_LONGITUDE
        time = System.currentTimeMillis()
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }

    private companion object {
        const val FIX_LATITUDE = 47.61
        const val FIX_LONGITUDE = -122.33
        const val NO_FIX_REASON = "no location fix"
        const val NO_PROVIDER_REASON = "no enabled location provider"
        const val SIGNAL_WAIT_SECONDS = 5L
        const val LOOPER_POLL_MS = 10L
        val REQUEST_TIMEOUT = 5.seconds
    }
}
