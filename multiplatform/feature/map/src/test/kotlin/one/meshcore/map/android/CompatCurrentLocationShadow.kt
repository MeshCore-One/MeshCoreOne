package one.meshcore.map.android

import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import one.meshcore.map.clear
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLocationManager
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.function.Consumer

@Implements(LocationManager::class)
class CompatCurrentLocationShadow : ShadowLocationManager() {
    @Implementation(minSdk = 30)
    override fun getCurrentLocation(
        provider: String,
        cancellationSignal: CancellationSignal?,
        executor: Executor,
        consumer: Consumer<Location>,
    ) {
        observedProvider = provider
        observedProviders.add(provider)
        currentLocationSawCompat = stackHasLocationManagerCompat()
        heldSignal = cancellationSignal
        arrived.countDown()
        val effectiveMode = providerModes[provider] ?: mode
        when (effectiveMode) {
            Mode.Platform -> super.getCurrentLocation(provider, cancellationSignal, executor, consumer)
            // The platform documents a null fix. Kotlin sees Consumer<Location> as non-null.
            Mode.NullFix -> executor.execute { CONSUMER_ACCEPT.invoke(consumer, null) }
            Mode.Hold -> Unit
            Mode.Revoked -> throw SecurityException("location permission revoked")
        }
    }

    @Implementation
    override fun getLastKnownLocation(provider: String): Location? {
        if (recordLastKnownCaller) {
            lastKnownSawCompat = stackHasLocationManagerCompat()
            lastKnownProvider = provider
            lastKnownProviders.add(provider)
        }
        return super.getLastKnownLocation(provider)
    }

    enum class Mode {
        Platform,
        NullFix,
        Hold,
        Revoked,
    }

    companion object {
        var mode: Mode = Mode.Platform
        val providerModes: MutableMap<String, Mode> = mutableMapOf()
        var currentLocationSawCompat: Boolean = false
        var lastKnownSawCompat: Boolean = false
        var recordLastKnownCaller: Boolean = false
        var observedProvider: String? = null
        val observedProviders: MutableList<String> = Collections.synchronizedList(mutableListOf())
        var lastKnownProvider: String? = null
        val lastKnownProviders: MutableList<String> = Collections.synchronizedList(mutableListOf())
        var heldSignal: CancellationSignal? = null
        var arrived: CountDownLatch = CountDownLatch(1)

        fun reset() {
            mode = Mode.Platform
            providerModes.clear()
            currentLocationSawCompat = false
            lastKnownSawCompat = false
            recordLastKnownCaller = false
            observedProvider = null
            observedProviders.clear()
            lastKnownProvider = null
            lastKnownProviders.clear()
            heldSignal = null
            arrived = CountDownLatch(1)
        }

        private fun stackHasLocationManagerCompat(): Boolean = Thread.currentThread().stackTrace.any { frame ->
            frame.className.startsWith(LOCATION_MANAGER_COMPAT)
        }
    }
}

private const val LOCATION_MANAGER_COMPAT = "androidx.core.location.LocationManagerCompat"

private val CONSUMER_ACCEPT = Consumer::class.java.getMethod("accept", Any::class.java)
