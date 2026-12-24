package one.meshcore.di

import kotlinx.coroutines.test.runTest
import one.meshcore.chat.EnvInputs
import one.meshcore.core.resources.R
import one.meshcore.map.MapDisplayPreferencesStore
import one.meshcore.map.MapSnapshotRequest
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.settings.ChatDisplayPreferences
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.theme.AppearancePreferencesStore
import one.meshcore.theme.resolveAppIsDark
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ChatPrimeAppearanceTest {
    @Test
    fun prewarmingKeepsMapAppearanceSeparateFromChrome() = runTest {
        for (mapDark in listOf(false, true)) {
            val env = resolveChatPrimeEnvInputs(
                prefs = ChatDisplayPreferences(showMapPreviewThumbnails = true),
                currentUserName = "Me",
                chromeIsDark = !mapDark,
                mapPreference = if (mapDark) AppColorSchemePreference.DARK else AppColorSchemePreference.LIGHT,
                isOffline = false,
                string = { error("Path labels are disabled") },
            )
            assertEquals(!mapDark, env.isDark)
            assertEquals(mapDark, env.mapBasemapIsDark)
            assertTrue(env.showMapPreviews)
        }
    }

    @Test
    fun primeHookReadsLiveMapPreferencesAndResolvedChrome() = runTest {
        val store = InMemoryPreferencesStore()
        val map = MapDisplayPreferencesStore(store, backgroundScope)
        val appearance = AppearancePreferencesStore(store, backgroundScope)
        appearance.setColorScheme(AppColorSchemePreference.LIGHT)
        map.setMapColorScheme(AppColorSchemePreference.DARK)
        val produce: suspend () -> EnvInputs = {
            resolveChatPrimeEnvInputs(
                prefs = ChatDisplayPreferences(),
                currentUserName = "Me",
                chromeIsDark = resolveAppIsDark(appearance.colorScheme.value, systemDark = true, forceDark = null),
                mapPreference = map.mapColorScheme.value,
                isOffline = false,
                string = { error("Path labels are disabled") },
            )
        }
        val dark = produce()
        assertFalse(dark.isDark)
        assertTrue(dark.mapBasemapIsDark)
        map.setMapColorScheme(AppColorSchemePreference.SYSTEM)
        val light = produce()
        assertFalse(light.isDark)
        assertFalse(light.mapBasemapIsDark)
        assertNotEquals(
            MapSnapshotRequest.rounded(37.77, -122.42, dark.mapBasemapIsDark, dark.isOffline),
            MapSnapshotRequest.rounded(37.77, -122.42, light.mapBasemapIsDark, light.isOffline),
        )
        appearance.setColorScheme(AppColorSchemePreference.DARK)
        assertTrue(produce().mapBasemapIsDark)
    }

    @Test
    fun prewarmingPreservesOfflineAndLocalizedPathInputs() = runTest {
        val env = resolveChatPrimeEnvInputs(
            prefs = ChatDisplayPreferences(showIncomingPath = true, showIncomingRegion = true),
            currentUserName = "Me",
            chromeIsDark = true,
            mapPreference = AppColorSchemePreference.LIGHT,
            isOffline = true,
            string = { it.toString() },
        )
        assertTrue(env.isDark)
        assertFalse(env.mapBasemapIsDark)
        assertTrue(env.isOffline)
        assertTrue(env.showIncomingRegion)
        assertEquals(R.string.chats_message_path_direct.toString(), env.incomingPathLabels?.direct)
        assertEquals(R.string.chats_message_path_flood.toString(), env.incomingPathLabels?.flood)
    }
}
