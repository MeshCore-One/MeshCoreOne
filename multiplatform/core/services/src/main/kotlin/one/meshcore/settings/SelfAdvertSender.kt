package one.meshcore.settings

import one.meshcore.map.LatLng
import one.meshcore.map.LocationService
import one.meshcore.map.isAuthorized
import one.meshcore.suspendRunCatchingException

interface SelfAdvertRadio {
    suspend fun radioId(): String?

    suspend fun sharesLocationPublicly(): Boolean

    suspend fun writeCoordinate(latitude: Double, longitude: Double)

    suspend fun deviceGpsState(): DeviceGpsState

    suspend fun enableDeviceGps()

    suspend fun sendAdvertisement(flood: Boolean)
}

class SelfAdvertSender(
    private val preferences: DeviceLocationPreferences,
    private val locationService: () -> LocationService?,
    private val onRefreshFailure: suspend (Throwable) -> Unit = {},
) {
    suspend fun send(radio: SelfAdvertRadio, flood: Boolean, allowLocationPrompt: Boolean) {
        val source = gpsSource(radio)
        if (source != null) refreshLocation(radio, source, allowLocationPrompt)
        radio.sendAdvertisement(flood)
    }

    private suspend fun gpsSource(radio: SelfAdvertRadio): GpsSource? {
        val radioId = radio.radioId()
        if (radioId == null || !radio.sharesLocationPublicly()) return null
        return if (preferences.isAutoUpdateLocationEnabled(radioId)) preferences.gpsSource(radioId) else null
    }

    private suspend fun refreshLocation(radio: SelfAdvertRadio, source: GpsSource, allowLocationPrompt: Boolean) {
        suspendRunCatchingException {
            when (source) {
                GpsSource.PHONE -> writePhoneFix(radio, allowLocationPrompt)
                GpsSource.DEVICE -> if (!radio.deviceGpsState().isEnabled) radio.enableDeviceGps()
            }
        }.onFailure { onRefreshFailure(it) }
    }

    private suspend fun writePhoneFix(radio: SelfAdvertRadio, allowLocationPrompt: Boolean) {
        val service = locationService() ?: return
        val fix = if (allowLocationPrompt || service.isAuthorized) {
            freshOrCachedFix(service)
        } else {
            service.currentLocation.value
        }
        if (fix != null) radio.writeCoordinate(fix.latitude, fix.longitude)
    }

    private suspend fun freshOrCachedFix(service: LocationService): LatLng = suspendRunCatchingException {
        service.requestCurrentLocation()
    }.getOrElse { error ->
        service.currentLocation.value ?: throw error
    }
}
