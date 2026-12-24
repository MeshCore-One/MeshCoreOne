package one.meshcore.settings

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.chat.translation.TranslationTargetPreference
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TranslationTargetPreferencesStoreTest {
    @Test
    fun defaultsWhenEmpty() = runTest {
        val prefs = InMemoryPreferencesStore().loadTranslationTargetPreferences()
        assertEquals(PersistenceKeys.DEFAULT_TRANSLATION_TARGET_LANGUAGE, prefs.languageRawValue)
        assertFalse(prefs.useDefaultTranslationApp)
        assertFalse(prefs.usesSystemOverlay)
        assertTrue(prefs.translationOffersEnabled)
    }

    @Test
    fun offerToggleUpdatesImmediatelyAndSurvivesReload() = runTest {
        val prefs = InMemoryPreferencesStore()
        val store = TranslationTargetPreferencesStore(prefs, backgroundScope)
        store.setTranslationOffersEnabled(false)
        assertFalse(store.state.value.translationOffersEnabled)
        runCurrent()
        assertEquals(false, prefs.getBoolean(PersistenceKeys.TRANSLATION_OFFERS_ENABLED))

        val reloaded = TranslationTargetPreferencesStore(prefs, backgroundScope)
        runCurrent()
        assertFalse(reloaded.state.value.translationOffersEnabled)
        reloaded.setTranslationOffersEnabled(true)
        runCurrent()
        assertEquals(true, prefs.getBoolean(PersistenceKeys.TRANSLATION_OFFERS_ENABLED))
    }

    @Test
    fun pickingALanguageClearsTheDefaultAppToggle() = runTest {
        val prefs = InMemoryPreferencesStore()
        prefs.putBoolean(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP, true)
        val store = TranslationTargetPreferencesStore(prefs, backgroundScope)
        runCurrent()
        store.setLanguageRawValue("da")
        runCurrent()
        assertEquals("da", store.state.value.languageRawValue)
        assertFalse(store.state.value.useDefaultTranslationApp)
        assertEquals("da", prefs.getString(PersistenceKeys.TRANSLATION_TARGET_LANGUAGE))
        assertEquals(false, prefs.getBoolean(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP))
    }

    @Test
    fun togglingDefaultTranslationAppPersistsAndRewritesOverlaySentinel() = runTest {
        val prefs = InMemoryPreferencesStore()
        val store = TranslationTargetPreferencesStore(prefs, backgroundScope)
        store.setUseDefaultTranslationApp(true)
        runCurrent()
        assertTrue(store.state.value.useDefaultTranslationApp)
        assertEquals(mapOf(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP to true), prefs.snapshot())

        prefs.putString(PersistenceKeys.TRANSLATION_TARGET_LANGUAGE, TranslationTargetPreference.SYSTEM_OVERLAY)
        val sentinelStore = TranslationTargetPreferencesStore(prefs, backgroundScope)
        runCurrent()
        assertTrue(sentinelStore.state.value.usesSystemOverlay)
        sentinelStore.setUseDefaultTranslationApp(false)
        runCurrent()
        assertEquals(TranslationTargetPreference.MATCH_APP_LANGUAGE, sentinelStore.state.value.languageRawValue)
        assertFalse(sentinelStore.state.value.useDefaultTranslationApp)
        assertEquals(
            TranslationTargetPreference.MATCH_APP_LANGUAGE,
            prefs.getString(PersistenceKeys.TRANSLATION_TARGET_LANGUAGE),
        )
    }

    @Test
    fun adoptOverlaySentinelOnlyActsWhenSentinelIsPresent() = runTest {
        val emptyPrefs = InMemoryPreferencesStore()
        val emptyStore = TranslationTargetPreferencesStore(emptyPrefs, backgroundScope)
        emptyStore.adoptOverlaySentinel()
        runCurrent()
        assertFalse(emptyStore.state.value.useDefaultTranslationApp)
        assertTrue(emptyPrefs.snapshot().isEmpty())

        val prefs = InMemoryPreferencesStore()
        prefs.putString(PersistenceKeys.TRANSLATION_TARGET_LANGUAGE, TranslationTargetPreference.SYSTEM_OVERLAY)
        val store = TranslationTargetPreferencesStore(prefs, backgroundScope)
        runCurrent()
        store.adoptOverlaySentinel()
        runCurrent()
        assertEquals(TranslationTargetPreference.MATCH_APP_LANGUAGE, store.state.value.languageRawValue)
        assertTrue(store.state.value.useDefaultTranslationApp)
        assertTrue(store.state.value.usesSystemOverlay)
    }
}

class VanityPrefixTest {
    @Test
    fun `valid short prefixes are ok`() {
        assertEquals(VanityPrefix.Validation.Ok, VanityPrefix.validate("a"))
        assertEquals(VanityPrefix.Validation.Ok, VanityPrefix.validate("2BA1"))
    }

    @Test
    fun `empty and long prefixes fail length`() {
        assertEquals(VanityPrefix.Validation.InvalidLength, VanityPrefix.validate(""))
        assertEquals(VanityPrefix.Validation.InvalidLength, VanityPrefix.validate("abcde"))
    }

    @Test
    fun `reserved prefixes are rejected`() {
        assertEquals(VanityPrefix.Validation.Reserved, VanityPrefix.validate("00"))
        assertEquals(VanityPrefix.Validation.Reserved, VanityPrefix.validate("FF"))
        assertEquals(VanityPrefix.Validation.Reserved, VanityPrefix.validate("00A1"))
        assertEquals(VanityPrefix.Validation.Reserved, VanityPrefix.validate("FFB2"))
    }

    @Test
    fun `single hex digit 0 or F is not reserved`() {
        assertEquals(VanityPrefix.Validation.Ok, VanityPrefix.validate("0"))
        assertEquals(VanityPrefix.Validation.Ok, VanityPrefix.validate("F"))
    }

    @Test
    fun sanitizeKeepsAsciiHexAndDropsUnicodeDigits() {
        assertEquals("2BA1", VanityPrefix.sanitize("2b:a1-zz"))
        assertEquals("ABCD", VanityPrefix.sanitize("abcde"))
        assertEquals("A", VanityPrefix.sanitize("A\u0661"))
    }

    @Test
    fun `non-hex fails`() {
        assertEquals(VanityPrefix.Validation.InvalidHex, VanityPrefix.validate("zz"))
    }

    @Test
    fun `matchesPrefix is case-insensitive`() {
        assertTrue(VanityPrefix.matchesPrefix("2ba1deadbeef", "2BA1"))
        assertFalse(VanityPrefix.matchesPrefix("aabb", "2BA1"))
    }
}
