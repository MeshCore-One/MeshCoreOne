package one.meshcore.whatsnew

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class WhatsNewStoreTest {
    @Test
    fun upgradingFrom18Shows19OnceAndPreservesOtherPreferences() = runTest {
        val initial = mapOf(
            LAST_SHOWN_WHATS_NEW_VERSION to "1.8",
            PersistenceKeys.HAS_COMPLETED_ONBOARDING to true,
            PersistenceKeys.IS_SCREENSHOT_MODE_ENABLED to false,
        )
        val prefs = InMemoryPreferencesStore(initial)
        val store = WhatsNewStore(prefs, this)

        store.evaluateStoredInstallState()
        advanceUntilIdle()

        assertEquals(WhatsNewVersion(1, 9), store.pendingRelease.value?.version)
        assertEquals(initial, prefs.snapshot())

        store.markShown()
        assertNull(store.pendingRelease.value)
        advanceUntilIdle()
        val dismissed = initial + (LAST_SHOWN_WHATS_NEW_VERSION to "1.9")
        assertEquals(dismissed, prefs.snapshot())

        val recreated = WhatsNewStore(prefs, this)
        recreated.evaluateStoredInstallState()
        advanceUntilIdle()
        assertNull(recreated.pendingRelease.value)
        assertEquals(dismissed, prefs.snapshot())
    }

    @Test
    fun screenshotModeAndEmptyMarkShownLeavePrefsEmpty() = runTest {
        val prefs = InMemoryPreferencesStore()
        val store = WhatsNewStore(prefs, this)

        store.evaluate(isOnboarded = true, isScreenshotMode = true)
        store.markShown()
        advanceUntilIdle()

        assertNull(store.pendingRelease.value)
        assertEquals(emptyMap(), prefs.snapshot())
    }

    @Test
    fun persistedScreenshotModeSuppressesLaunchEvaluation() = runTest {
        val initial = mapOf(
            PersistenceKeys.HAS_COMPLETED_ONBOARDING to true,
            PersistenceKeys.IS_SCREENSHOT_MODE_ENABLED to true,
        )
        val prefs = InMemoryPreferencesStore(initial)
        val store = WhatsNewStore(prefs, this)

        store.evaluateStoredInstallState()
        advanceUntilIdle()

        assertNull(store.pendingRelease.value)
        assertEquals(initial, prefs.snapshot())
    }
}
