package one.meshcore.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MainActivitySplashTest {
    @Test
    fun resolveSplashOnboardingCompleteUsesPreferenceWhenAvailable() = runTest {
        var deviceChecked = false
        val result = resolveSplashOnboardingComplete(
            awaitOfflineData = {},
            readOnboardingComplete = { true },
            hasAnyDevice = {
                deviceChecked = true
                false
            },
            onOfflineDataFailure = {},
            timeoutMs = 1_000L,
        )
        assertTrue(result)
        assertFalse(deviceChecked)
    }

    @Test
    fun resolveSplashOnboardingCompleteFallsBackToHasAnyDeviceOnReadTimeout() = runTest {
        val result = resolveSplashOnboardingComplete(
            awaitOfflineData = {},
            readOnboardingComplete = {
                delay(500L)
                false
            },
            hasAnyDevice = { true },
            onOfflineDataFailure = {},
            timeoutMs = 20L,
            fallbackTimeoutMs = 1_000L,
        )
        assertTrue(result)
    }

    @Test
    fun resolveSplashOnboardingCompleteFailsClosedWhenFallbackThrowsOrTimesOut() = runTest {
        val thrownFallback = resolveSplashOnboardingComplete(
            awaitOfflineData = {},
            readOnboardingComplete = { throw IOException("prefs wedged") },
            hasAnyDevice = { throw IOException("db locked") },
            onOfflineDataFailure = {},
            timeoutMs = 1_000L,
            fallbackTimeoutMs = 1_000L,
        )
        assertFalse(thrownFallback)

        val timedOutFallback = resolveSplashOnboardingComplete(
            awaitOfflineData = {},
            readOnboardingComplete = { throw IOException("prefs wedged") },
            hasAnyDevice = {
                delay(500L)
                true
            },
            onOfflineDataFailure = {},
            timeoutMs = 1_000L,
            fallbackTimeoutMs = 20L,
        )
        assertFalse(timedOutFallback)
    }

    @Test(expected = CancellationException::class)
    fun resolveSplashOnboardingCompleteRethrowsCancellation() = runTest {
        resolveSplashOnboardingComplete(
            awaitOfflineData = { throw CancellationException("cancelled") },
            readOnboardingComplete = { true },
            hasAnyDevice = { true },
            onOfflineDataFailure = {},
            timeoutMs = 1_000L,
        )
    }
}
