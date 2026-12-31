package one.meshcore.settings.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.battery.LowBatteryAlertPolicy
import one.meshcore.notification.StoredNotificationPreferences
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.theme.AppColorSchemePreference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppearanceAndLowBatteryLogicTest {
    @Test
    fun auditioningDarkOnlyLockedThemeOverridesDisplayedSchemeWithoutChangingOwnedActiveTheme() {
        val state = resolveAppearanceDisplayState(
            activeThemeId = "default",
            previewThemeId = "ember",
            storedScheme = AppColorSchemePreference.LIGHT,
            systemDark = false,
            isThemeOwned = { it == "default" },
        )
        assertEquals("ember", state.displayedTheme.id)
        assertTrue(state.isAuditioning)
        assertTrue(state.isDarkOnly)
        assertEquals(AppColorSchemePreference.DARK, state.displayedSchemePreference)
        assertTrue(state.effectiveDarkTheme)
    }

    @Test
    fun owningAuditionedThemeExitsAuditionModeAndFollowsDualModeScheme() {
        val state = resolveAppearanceDisplayState(
            activeThemeId = "spruce",
            previewThemeId = "spruce",
            storedScheme = AppColorSchemePreference.LIGHT,
            systemDark = false,
            isThemeOwned = { true },
        )
        assertEquals("spruce", state.displayedTheme.id)
        assertFalse(state.isAuditioning)
        assertFalse(state.isDarkOnly)
        assertEquals(AppColorSchemePreference.LIGHT, state.displayedSchemePreference)
        assertFalse(state.effectiveDarkTheme)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun preferencesViewModelClampsAndPersistsLowBatteryThreshold() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val prefs = StoredNotificationPreferences(InMemoryPreferencesStore()) { 0.0 }
            val vm = PreferencesSettingsViewModel(notificationPreferences = prefs)

            vm.setLowBatteryThreshold(25)
            advanceUntilIdle()
            assertEquals(25, prefs.snapshot().lowBatteryThreshold)

            vm.setLowBatteryThreshold(42)
            advanceUntilIdle()
            assertEquals(LowBatteryAlertPolicy.MAXIMUM_THRESHOLD, prefs.snapshot().lowBatteryThreshold)

            vm.setLowBatteryThreshold(1)
            advanceUntilIdle()
            assertEquals(LowBatteryAlertPolicy.CRITICAL_FLOOR, prefs.snapshot().lowBatteryThreshold)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
