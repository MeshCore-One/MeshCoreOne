package one.meshcore.map.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import one.meshcore.map.GeocodeResult
import one.meshcore.map.Geocoder
import one.meshcore.map.LatLng
import one.meshcore.map.LocationAuthorizationStatus
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume

class AndroidGeocoder(private val context: Context, private val ioDispatcher: CoroutineDispatcher) : Geocoder {
    override suspend fun reverseGeocode(location: LatLng, preferredLocale: String?): GeocodeResult? {
        if (!android.location.Geocoder.isPresent()) return null
        val locale = preferredLocale
            ?.let { Locale.forLanguageTag(it.replace('_', '-')) }
            ?: Locale.getDefault()
        val geocoder = android.location.Geocoder(context, locale)
        val address = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                awaitFromLocation(geocoder, location)
            } else {
                withContext(ioDispatcher) {
                    @Suppress("DEPRECATION")
                    geocoder.getFromLocation(location.latitude, location.longitude, SINGLE_RESULT)?.firstOrNull()
                }
            }
        } catch (_: IOException) {
            null
        }
        return address?.let {
            GeocodeResult(
                countryCode = it.countryCode,
                administrativeArea = it.adminArea,
                subAdministrativeArea = it.subAdminArea,
            )
        }
    }

    override fun cancelGeocode() = Unit

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    @Suppress("RedundantSuspendModifier")
    private suspend fun awaitFromLocation(geocoder: android.location.Geocoder, location: LatLng): Address? =
        suspendCancellableCoroutine { continuation ->
            geocoder.getFromLocation(
                location.latitude,
                location.longitude,
                SINGLE_RESULT,
                object : android.location.Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) {
                        if (continuation.isActive) continuation.resume(addresses.firstOrNull())
                    }

                    override fun onError(errorMessage: String?) {
                        if (continuation.isActive) continuation.resume(null)
                    }
                },
            )
        }

    private companion object {
        const val SINGLE_RESULT = 1
    }
}

fun Context.locationAuthorizationStatus(hasAsked: Boolean = false): LocationAuthorizationStatus =
    locationAuthorizationStatus(
        fineGranted = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION),
        coarseGranted = hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION),
        hasAsked = hasAsked,
    )

private fun Context.hasPermission(permission: String): Boolean =
    checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

fun locationAuthorizationStatus(
    fineGranted: Boolean,
    coarseGranted: Boolean,
    hasAsked: Boolean = false,
): LocationAuthorizationStatus = if (fineGranted || coarseGranted) {
    LocationAuthorizationStatus.AUTHORIZED_WHEN_IN_USE
} else if (hasAsked) {
    LocationAuthorizationStatus.DENIED
} else {
    LocationAuthorizationStatus.NOT_DETERMINED
}
