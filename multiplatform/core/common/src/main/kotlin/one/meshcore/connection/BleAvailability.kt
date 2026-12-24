package one.meshcore.connection

import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class BleAvailability {
    READY,
    POWERED_OFF,
    UNAUTHORIZED,
    LOCATION_SERVICES_OFF,
}

interface BleScanController {
    val availability: StateFlow<BleAvailability>
    val devices: StateFlow<List<ScannedDevice>>

    fun startScan()

    fun stopScan()

    fun setForeground(foreground: Boolean) = Unit
}

enum class BleSignalTier {
    STRONG,
    MEDIUM,
    WEAK,
}

const val STRONG_RSSI_THRESHOLD: Int = -60

const val MEDIUM_RSSI_THRESHOLD: Int = -80

const val UNAVAILABLE_RSSI: Int = -127

const val RSSI_TIER_HYSTERESIS: Int = 3

const val RSSI_SMOOTHING_NEW_WEIGHT: Double = 0.2

const val RSSI_STALE_WINDOW_MS: Long = 4_000L

const val RSSI_EXPIRY_TICK_MS: Long = 2_000L

fun rssiIsUsable(rssi: Int): Boolean = rssi < 0 && rssi != UNAVAILABLE_RSSI

fun smoothRssi(newRssi: Int, previousRssi: Int?): Int {
    if (previousRssi == null) return newRssi
    return (RSSI_SMOOTHING_NEW_WEIGHT * newRssi + (1.0 - RSSI_SMOOTHING_NEW_WEIGHT) * previousRssi).toInt()
}

fun bleSignalTier(rssi: Int, current: BleSignalTier? = null): BleSignalTier = if (current == null) {
    bleSignalTierFromRssi(rssi)
} else {
    when (current) {
        BleSignalTier.STRONG -> strongSignalTier(rssi)
        BleSignalTier.MEDIUM -> mediumSignalTier(rssi)
        BleSignalTier.WEAK -> weakSignalTier(rssi)
    }
}

private fun bleSignalTierFromRssi(rssi: Int): BleSignalTier = when {
    rssi >= STRONG_RSSI_THRESHOLD -> BleSignalTier.STRONG
    rssi >= MEDIUM_RSSI_THRESHOLD -> BleSignalTier.MEDIUM
    else -> BleSignalTier.WEAK
}

private fun strongSignalTier(rssi: Int): BleSignalTier = when {
    rssi < MEDIUM_RSSI_THRESHOLD - RSSI_TIER_HYSTERESIS -> BleSignalTier.WEAK
    rssi < STRONG_RSSI_THRESHOLD - RSSI_TIER_HYSTERESIS -> BleSignalTier.MEDIUM
    else -> BleSignalTier.STRONG
}

private fun mediumSignalTier(rssi: Int): BleSignalTier = when {
    rssi >= STRONG_RSSI_THRESHOLD + RSSI_TIER_HYSTERESIS -> BleSignalTier.STRONG
    rssi < MEDIUM_RSSI_THRESHOLD - RSSI_TIER_HYSTERESIS -> BleSignalTier.WEAK
    else -> BleSignalTier.MEDIUM
}

private fun weakSignalTier(rssi: Int): BleSignalTier = when {
    rssi >= STRONG_RSSI_THRESHOLD + RSSI_TIER_HYSTERESIS -> BleSignalTier.STRONG
    rssi >= MEDIUM_RSSI_THRESHOLD + RSSI_TIER_HYSTERESIS -> BleSignalTier.MEDIUM
    else -> BleSignalTier.WEAK
}

class RssiScanTracker(private val nowMillis: () -> Long) {
    private val lock = ReentrantLock()
    private val devicesById = linkedMapOf<String, ScannedDevice>()
    private val tiers = mutableMapOf<String, BleSignalTier>()
    private val lastSeenMillis = mutableMapOf<String, Long>()

    fun devices(): List<ScannedDevice> = lock.withLock { devicesById.values.toList() }

    fun signalTier(id: String): BleSignalTier? = lock.withLock { tiers[id] }

    fun ingest(discovery: ScannedDevice) {
        val rssi = discovery.rssi ?: return
        if (!rssiIsUsable(rssi)) return
        lock.withLock {
            val previous = devicesById[discovery.id]
            val smoothed = smoothRssi(rssi, previous?.rssi)
            val name = discovery.name ?: previous?.name
            devicesById[discovery.id] = ScannedDevice(id = discovery.id, name = name, rssi = smoothed)
            tiers[discovery.id] = bleSignalTier(smoothed, tiers[discovery.id])
            lastSeenMillis[discovery.id] = nowMillis()
        }
    }

    fun expireStale(asOfMillis: Long = nowMillis()) {
        lock.withLock {
            val cutoff = asOfMillis - RSSI_STALE_WINDOW_MS
            val stale = lastSeenMillis.filter { it.value < cutoff }.keys.toList()
            for (id in stale) {
                lastSeenMillis.remove(id)
                devicesById.remove(id)
                tiers.remove(id)
            }
        }
    }

    fun clear() {
        lock.withLock {
            devicesById.clear()
            tiers.clear()
            lastSeenMillis.clear()
        }
    }
}

data class ScannedDevice(val id: String, val name: String?, val rssi: Int?)
