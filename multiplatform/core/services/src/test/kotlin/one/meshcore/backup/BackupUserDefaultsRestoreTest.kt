package one.meshcore.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import one.meshcore.chat.DMSendBudget
import one.meshcore.model.Uuid
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferenceWrite
import one.meshcore.prefs.PreferencesStore
import one.meshcore.remotenode.RemoteFloodFallback
import one.meshcore.rust.roundTripBackupJsonObjectViaRust
import one.meshcore.settings.RegionSelectionStore
import one.meshcore.testing.backup.backupJson
import one.meshcore.testing.backup.loadBackupFixture
import one.meshcore.testing.backup.toBackupJsonObject
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.tools.RxLogDecryptFilter
import one.meshcore.tools.RxLogFilter
import one.meshcore.tools.RxLogRouteFilter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class BackupUserDefaultsRestoreTest {
    @Test
    fun directMessageAttemptsPreserveExplicitZeroAndExistingPreferences() = runTest {
        val source = InMemoryPreferencesStore()
        assertEquals(4, DMSendBudget.current(source).directAttempts)
        assertEquals(4, DMSendBudget.current(source).floodAttempts)
        source.putInt(PersistenceKeys.DM_DIRECT_ATTEMPTS, 2)
        source.putInt(PersistenceKeys.DM_FLOOD_ATTEMPTS, 0)
        val snapshot = source.backupUserDefaultsSnapshot()
        assertEquals(2L, snapshot.dmDirectAttempts)
        assertEquals(0L, snapshot.dmFloodAttempts)

        val destination = InMemoryPreferencesStore()
        snapshot.restoreInto(destination) {}
        assertEquals(2, DMSendBudget.current(destination).directAttempts)
        assertEquals(0, DMSendBudget.current(destination).floodAttempts)
        destination.putInt(PersistenceKeys.DM_DIRECT_ATTEMPTS, 3)
        destination.putInt(PersistenceKeys.DM_FLOOD_ATTEMPTS, 1)
        assertTrue(snapshot.restoreInto(destination) {}.isEmpty())
        assertEquals(3, DMSendBudget.current(destination).directAttempts)
        assertEquals(1, DMSendBudget.current(destination).floodAttempts)
    }

    @Test
    fun pathFallbackFalseRoundTripsAndAMissingKeyStaysOn() = runTest {
        val source = InMemoryPreferencesStore()
        source.putBoolean(PersistenceKeys.REMOTE_FLOOD_FALLBACK, false)
        val snapshot = source.backupUserDefaultsSnapshot()
        assertEquals(false, snapshot.remoteFloodFallback)

        val destination = InMemoryPreferencesStore()
        snapshot.restoreInto(destination) {}
        assertEquals(false, destination.getBoolean(PersistenceKeys.REMOTE_FLOOD_FALLBACK))
        assertFalse(RemoteFloodFallback.isEnabled(destination))

        val untouched = InMemoryPreferencesStore()
        backupUserDefaultsDto().restoreInto(untouched) {}
        assertNull(untouched.getBoolean(PersistenceKeys.REMOTE_FLOOD_FALLBACK))
        assertTrue(RemoteFloodFallback.isEnabled(untouched))
    }

    @Test
    fun aPersistFaultOnRestoreDoesNotThrow() = runTest {
        val warnings = mutableListOf<String>()
        val written = backupUserDefaultsDto(
            hasCompletedOnboarding = true,
            replyWithQuote = true,
            autoDeleteStaleNodesDays = 30L,
        ).restoreInto(ThrowingPreferencesStore(), warnings::add)

        assertTrue(written.isEmpty())
        assertEquals(listOf("Preferences restore failed: disk full"), warnings)
    }

    @Test
    fun aCancelledRestorePropagates() = runTest {
        val cancelled = CancellationException("stopped")
        val warnings = mutableListOf<String>()
        val thrown = assertFailsWith<CancellationException> {
            backupUserDefaultsDto(hasCompletedOnboarding = true).restoreInto(
                CancelingPreferencesStore(cancelled),
                warnings::add,
            )
        }
        assertSame(cancelled, thrown)
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun restoreWritesMapFilterKeysWhenAbsent() = runTest {
        val store = InMemoryPreferencesStore()
        val written = backupUserDefaultsDto(
            mapFilterMainMap = MAIN,
            mapFilterTracePath = TRACE,
            mapFilterNeighborSnr = SNR,
        ).restoreInto(store) {}

        assertEquals(MAIN, store.getString(PersistenceKeys.MAP_FILTER_MAIN_MAP))
        assertEquals(TRACE, store.getString(PersistenceKeys.MAP_FILTER_TRACE_PATH))
        assertEquals(SNR, store.getString(PersistenceKeys.MAP_FILTER_NEIGHBOR_SNR))
        assertEquals(
            listOf(
                PersistenceKeys.MAP_FILTER_MAIN_MAP,
                PersistenceKeys.MAP_FILTER_TRACE_PATH,
                PersistenceKeys.MAP_FILTER_NEIGHBOR_SNR,
            ),
            written,
        )
    }

    @Test
    fun theRxLogFilterRoundTripsAndKeepsALocalFilter() = runTest {
        val saved = RxLogFilter(route = RxLogRouteFilter.FLOOD_ONLY, groupsArrivals = true).storageString()
        val source = InMemoryPreferencesStore()
        source.putString(PersistenceKeys.RX_LOG_FILTER, saved)
        val snapshot = source.backupUserDefaultsSnapshot()
        assertEquals(saved, snapshot.rxLogFilter)

        val destination = InMemoryPreferencesStore()
        snapshot.restoreInto(destination) {}
        assertEquals(saved, destination.getString(PersistenceKeys.RX_LOG_FILTER))

        val local = RxLogFilter(decrypt = RxLogDecryptFilter.FAILED).storageString()
        val existing = InMemoryPreferencesStore()
        existing.putString(PersistenceKeys.RX_LOG_FILTER, local)
        snapshot.restoreInto(existing) {}
        assertEquals(local, existing.getString(PersistenceKeys.RX_LOG_FILTER))
    }

    @Test
    fun aLegacyBackupWithoutAnRxLogFilterDecodes() {
        val legacy = """{"mapFilterMainMap":"x"}"""
        val root = backupJson.parseToJsonElement(loadBackupFixture("full-envelope.json")).jsonObject
        val withLegacyDefaults = JsonObject(root + ("userDefaults" to backupJson.parseToJsonElement(legacy)))
        val restored = roundTripBackupJsonObjectViaRust(
            withLegacyDefaults.toString(),
            localUserDefaults = backupUserDefaultsDto(),
        )
        assertNull(restored.getValue("userDefaults").jsonObject["rxLogFilter"])
    }

    @Test
    fun restoreWritesMapClusteringWhenAbsent() = runTest {
        val store = InMemoryPreferencesStore()
        val written = backupUserDefaultsDto(mapClusteringEnabled = false).restoreInto(store) {}

        assertEquals(false, store.getBoolean(PersistenceKeys.MAP_CLUSTERING_ENABLED))
        assertEquals(listOf(PersistenceKeys.MAP_CLUSTERING_ENABLED), written)
    }

    @Test
    fun incomingHeardCountBacksUpAndRestoresOnlyWhenUnset() = runTest {
        val source = InMemoryPreferencesStore()
        source.putBoolean(PersistenceKeys.SHOW_INCOMING_HEARD_COUNT, true)
        val snapshot = source.backupUserDefaultsSnapshot()
        assertEquals(true, snapshot.showIncomingHeardCount)

        val destination = InMemoryPreferencesStore()
        assertEquals(
            listOf(PersistenceKeys.SHOW_INCOMING_HEARD_COUNT),
            snapshot.restoreInto(destination) {},
        )
        assertEquals(true, destination.getBoolean(PersistenceKeys.SHOW_INCOMING_HEARD_COUNT))
        destination.putBoolean(PersistenceKeys.SHOW_INCOMING_HEARD_COUNT, false)
        assertTrue(snapshot.restoreInto(destination) {}.isEmpty())
        assertEquals(false, destination.getBoolean(PersistenceKeys.SHOW_INCOMING_HEARD_COUNT))
    }

    @Test
    fun restoreWritesTranslationTargetKeysWhenAbsent() = runTest {
        val store = InMemoryPreferencesStore()
        val written = backupUserDefaultsDto(
            translationTargetPreference = uniffi.mc1_store.TranslationTargetPreference.SystemOverlay,
            translationOffersEnabled = false,
        ).restoreInto(store) {}

        assertEquals("app", store.getString(PersistenceKeys.TRANSLATION_TARGET_LANGUAGE))
        assertEquals(true, store.getBoolean(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP))
        assertEquals(false, store.getBoolean(PersistenceKeys.TRANSLATION_OFFERS_ENABLED))
        assertEquals(
            listOf(
                PersistenceKeys.TRANSLATION_OFFERS_ENABLED,
                PersistenceKeys.USE_DEFAULT_TRANSLATION_APP,
                PersistenceKeys.TRANSLATION_TARGET_LANGUAGE,
            ),
            written,
        )

        val languageStore = InMemoryPreferencesStore()
        backupUserDefaultsDto(
            translationTargetPreference = uniffi.mc1_store.TranslationTargetPreference.Language("da"),
        ).restoreInto(languageStore) {}
        assertEquals("da", languageStore.getString(PersistenceKeys.TRANSLATION_TARGET_LANGUAGE))
        assertEquals(false, languageStore.getBoolean(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP))
    }

    @Test
    fun restoreSkipsTranslationTargetPreferenceWhenEitherKeyIsAlreadySet() = runTest {
        val languageOnlyStore = InMemoryPreferencesStore()
        languageOnlyStore.putString(PersistenceKeys.TRANSLATION_TARGET_LANGUAGE, "fr")
        val languageOnlyWritten = backupUserDefaultsDto(
            translationTargetPreference = uniffi.mc1_store.TranslationTargetPreference.SystemOverlay,
            translationOffersEnabled = true,
        ).restoreInto(languageOnlyStore) {}
        assertEquals("fr", languageOnlyStore.getString(PersistenceKeys.TRANSLATION_TARGET_LANGUAGE))
        assertNull(languageOnlyStore.getBoolean(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP))
        assertEquals(listOf(PersistenceKeys.TRANSLATION_OFFERS_ENABLED), languageOnlyWritten)

        val defaultOnlyStore = InMemoryPreferencesStore()
        defaultOnlyStore.putBoolean(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP, true)
        val defaultOnlyWritten = backupUserDefaultsDto(
            translationTargetPreference = uniffi.mc1_store.TranslationTargetPreference.Language("de"),
            translationOffersEnabled = false,
        ).restoreInto(defaultOnlyStore) {}
        assertNull(defaultOnlyStore.getString(PersistenceKeys.TRANSLATION_TARGET_LANGUAGE))
        assertEquals(true, defaultOnlyStore.getBoolean(PersistenceKeys.USE_DEFAULT_TRANSLATION_APP))
        assertEquals(listOf(PersistenceKeys.TRANSLATION_OFFERS_ENABLED), defaultOnlyWritten)
    }

    @Test
    fun showInlineImagesRoundTripsWithoutTouchingLinkPreviewsEnabled() = runTest {
        val source = InMemoryPreferencesStore()
        source.putBoolean(PersistenceKeys.SHOW_INLINE_IMAGES, false)
        val snapshot = source.backupUserDefaultsSnapshot()
        assertEquals(false, snapshot.showInlineImages)
        assertNull(snapshot.linkPreviewsEnabled)

        val destination = InMemoryPreferencesStore()
        val written = snapshot.restoreInto(destination) {}
        assertEquals(listOf(PersistenceKeys.SHOW_INLINE_IMAGES), written)
        assertEquals(false, destination.getBoolean(PersistenceKeys.SHOW_INLINE_IMAGES))
        assertNull(destination.getBoolean(PersistenceKeys.LINK_PREVIEWS_ENABLED))

        destination.putBoolean(PersistenceKeys.SHOW_INLINE_IMAGES, true)
        assertTrue(snapshot.restoreInto(destination) {}.isEmpty())
        assertEquals(true, destination.getBoolean(PersistenceKeys.SHOW_INLINE_IMAGES))
    }
}

private const val MAIN = """{"contacts":true}"""
private const val TRACE = """{"repeaters":false}"""
private const val SNR = """{"rooms":true}"""

private class ThrowingPreferencesStore : PreferencesStore {
    override suspend fun getString(key: String): String? = null
    override suspend fun getBoolean(key: String): Boolean? = null
    override suspend fun getInt(key: String): Int? = null
    override suspend fun getDouble(key: String): Double? = null
    override suspend fun putString(key: String, value: String) = error("disk full")
    override suspend fun putBoolean(key: String, value: Boolean) = error("disk full")
    override suspend fun putInt(key: String, value: Int) = error("disk full")
    override suspend fun putDouble(key: String, value: Double) = error("disk full")
    override suspend fun remove(key: String) = error("disk full")
    override suspend fun snapshot(): Map<String, Any> = emptyMap()
}

private class CancelingPreferencesStore(private val cancelled: CancellationException) : PreferencesStore {
    override suspend fun getString(key: String): String? = null
    override suspend fun getBoolean(key: String): Boolean? = null
    override suspend fun getInt(key: String): Int? = null
    override suspend fun getDouble(key: String): Double? = null
    override suspend fun putString(key: String, value: String) = throw cancelled
    override suspend fun putBoolean(key: String, value: Boolean) = throw cancelled
    override suspend fun putInt(key: String, value: Int) = throw cancelled
    override suspend fun putDouble(key: String, value: Double) = throw cancelled
    override suspend fun remove(key: String) = throw cancelled
    override suspend fun snapshot(): Map<String, Any> = emptyMap()
}

class BackupPreferenceRestoreRaceTest {
    @Test
    fun restoreKeepsABooleanWrittenBeforeTheFillCommits() = runTest {
        val backing = InMemoryPreferencesStore()
        val store = gatingStore(backing, PersistenceKeys.MAP_CLUSTERING_ENABLED)
        val restore = async {
            backupUserDefaultsDto(mapClusteringEnabled = false).restoreInto(store) {}
        }
        store.entered.await()
        backing.putBoolean(PersistenceKeys.MAP_CLUSTERING_ENABLED, true)
        store.release.complete(Unit)
        restore.await()
        assertEquals(true, backing.getBoolean(PersistenceKeys.MAP_CLUSTERING_ENABLED))
    }

    @Test
    fun restoreFillsABooleanRemovedBeforeTheFillCommits() = runTest {
        val backing = InMemoryPreferencesStore()
        val store = gatingStore(backing, PersistenceKeys.MAP_CLUSTERING_ENABLED)
        val restore = async {
            backupUserDefaultsDto(mapClusteringEnabled = false).restoreInto(store) {}
        }
        store.entered.await()
        backing.putBoolean(PersistenceKeys.MAP_CLUSTERING_ENABLED, true)
        backing.remove(PersistenceKeys.MAP_CLUSTERING_ENABLED)
        store.release.complete(Unit)
        restore.await()
        assertEquals(false, backing.getBoolean(PersistenceKeys.MAP_CLUSTERING_ENABLED))
    }

    @Test
    fun restoreWritesABooleanThatIsStillAbsent() = runTest {
        val store = InMemoryPreferencesStore()
        val written = backupUserDefaultsDto(mapClusteringEnabled = false).restoreInto(store) {}
        assertEquals(false, store.getBoolean(PersistenceKeys.MAP_CLUSTERING_ENABLED))
        assertEquals(listOf(PersistenceKeys.MAP_CLUSTERING_ENABLED), written)
    }

    @Test
    fun restoreKeepsARegionWrittenBeforeTheFillCommits() = runTest {
        val backing = InMemoryPreferencesStore()
        val store = gatingStore(backing, PersistenceKeys.REGION_SELECTION)
        val restore = async {
            backupUserDefaultsDto(presetLocation = BACKUP_REGION.toFfi()).restoreInto(store) {}
        }
        store.entered.await()
        RegionSelectionStore.save(backing, CHOSEN_REGION)
        store.release.complete(Unit)
        restore.await()
        assertEquals(CHOSEN_REGION, RegionSelectionStore.load(backing))
    }

    @Test
    fun restoreWritesARegionThatIsStillAbsent() = runTest {
        val store = InMemoryPreferencesStore()
        val written = backupUserDefaultsDto(presetLocation = BACKUP_REGION.toFfi()).restoreInto(store) {}
        assertEquals(BACKUP_REGION, RegionSelectionStore.load(store))
        assertEquals(listOf(PersistenceKeys.REGION_SELECTION), written)
    }
}

private class GatingPreferencesStore(private val backing: InMemoryPreferencesStore, private val gatedKey: String) :
    PreferencesStore by backing {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()

    override suspend fun putIfAbsent(key: String, value: PreferenceWrite): Boolean {
        if (key == gatedKey) {
            entered.complete(Unit)
            release.await()
        }
        return backing.putIfAbsent(key, value)
    }

    override suspend fun putAllIfAbsent(entries: Map<String, PreferenceWrite>): List<String> {
        if (gatedKey in entries) {
            entered.complete(Unit)
            release.await()
        }
        return backing.putAllIfAbsent(entries)
    }
}

private fun gatingStore(backing: InMemoryPreferencesStore, key: String) = GatingPreferencesStore(backing, key)

private val BACKUP_REGION = RegionSelection(countryCode = "DE", source = RegionSource.MANUAL)
private val CHOSEN_REGION = RegionSelection(countryCode = "US", source = RegionSource.MANUAL)

class BackupUserDefaultsTest {
    @Test
    fun mapAndDirectMessagePreferenceKeysSurviveDecodeAndReencode() {
        val root = backupJson.parseToJsonElement(loadBackupFixture("full-envelope.json")).jsonObject
        val userDefaults =
            JsonObject(
                root.getValue("userDefaults").jsonObject +
                    mapOf(
                        "showDiscoveredNodesOnMap" to JsonPrimitive(true),
                        "mapColorSchemePreference" to JsonPrimitive("dark"),
                        "mapClusteringEnabled" to JsonPrimitive(false),
                        "dmDirectAttempts" to JsonPrimitive(2),
                        "dmFloodAttempts" to JsonPrimitive(0),
                        "remoteFloodFallback" to JsonPrimitive(false),
                    ),
            )
        val withKeys = JsonObject(root + mapOf("userDefaults" to userDefaults))
        val source = withKeys.toString()

        val restored = roundTripBackupJsonObjectViaRust(
            source,
            localUserDefaults = backupUserDefaultsDto(),
        ).getValue("userDefaults").jsonObject
        assertEquals(true, restored["showDiscoveredNodesOnMap"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("dark", restored["mapColorSchemePreference"]?.jsonPrimitive?.contentOrNull)
        assertEquals(false, restored["mapClusteringEnabled"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(2, restored["dmDirectAttempts"]?.jsonPrimitive?.intOrNull)
        assertEquals(0, restored["dmFloodAttempts"]?.jsonPrimitive?.intOrNull)
        assertEquals(false, restored["remoteFloodFallback"]?.jsonPrimitive?.booleanOrNull)
    }

    @Test
    fun absentPreferenceKeysStayAbsentOnReencode() {
        val restored = roundTripBackupJsonObjectViaRust(
            loadBackupFixture("full-envelope.json"),
            localUserDefaults = backupUserDefaultsDto(),
        ).getValue("userDefaults").jsonObject
        assertFalse("showDiscoveredNodesOnMap" in restored)
        assertFalse("mapColorSchemePreference" in restored)
        assertFalse("mapClusteringEnabled" in restored)
        assertFalse("dmDirectAttempts" in restored)
        assertFalse("dmFloodAttempts" in restored)
        assertFalse("remoteFloodFallback" in restored)
        assertFalse("translationTargetPreference" in restored)
        assertFalse("translationTargetLanguage" in restored)
        assertFalse("useDefaultTranslationApp" in restored)
        assertFalse("translationOffersEnabled" in restored)
    }

    @Test
    fun translationTargetKeysSurviveDecodeAndReencode() {
        val root = backupJson.parseToJsonElement(loadBackupFixture("full-envelope.json")).jsonObject
        val userDefaults =
            JsonObject(
                root.getValue("userDefaults").jsonObject +
                    mapOf(
                        "translationTargetLanguage" to JsonPrimitive("da"),
                        "useDefaultTranslationApp" to JsonPrimitive(true),
                        "translationOffersEnabled" to JsonPrimitive(false),
                    ),
            )
        val withKeys = JsonObject(root + mapOf("userDefaults" to userDefaults))
        val source = withKeys.toString()
        val restored = roundTripBackupJsonObjectViaRust(
            source,
            localUserDefaults = backupUserDefaultsDto(),
        ).getValue("userDefaults").jsonObject
        val pref = restored["translationTargetPreference"]?.jsonObject
        assertEquals("systemOverlay", pref?.get("kind")?.jsonPrimitive?.contentOrNull)
        assertEquals(false, restored["translationOffersEnabled"]?.jsonPrimitive?.booleanOrNull)
    }
}

class ContactWatchlistBackupTest {
    @Test
    fun encodeOmitsNullFirmwareAndEmitsEmptyAndVersion() {
        val unchecked = contact(name = "Unchecked")
        val unknown = contact(name = "Unknown").copy(isMyNode = true, myNodeFirmwareVersion = "")
        val versioned = contact(name = "Firmware").copy(isMyNode = true, myNodeFirmwareVersion = "1.2.3")

        val uncheckedJson = json(unchecked)
        assertEquals(false, uncheckedJson.getValue("isMyNode").jsonPrimitive.boolean)
        assertFalse("myNodeFirmwareVersion" in uncheckedJson)

        val unknownJson = json(unknown)
        assertEquals(true, unknownJson.getValue("isMyNode").jsonPrimitive.boolean)
        assertEquals("", unknownJson.getValue("myNodeFirmwareVersion").jsonPrimitive.content)

        val versionedJson = json(versioned)
        assertEquals("1.2.3", versionedJson.getValue("myNodeFirmwareVersion").jsonPrimitive.content)

        assertNull(roundTripJson(unchecked)["myNodeFirmwareVersion"]?.jsonPrimitive?.contentOrNull)
        assertEquals("", roundTripJson(unknown)["myNodeFirmwareVersion"]?.jsonPrimitive?.contentOrNull)
        assertEquals("1.2.3", roundTripJson(versioned)["myNodeFirmwareVersion"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun decodeTreatsMissingWatchlistKeysAsUnchecked() {
        val marked = contact(name = "Unchecked").copy(isMyNode = true, myNodeFirmwareVersion = "1.2.3")
        val legacy = JsonObject(json(marked).filterKeys { it != "isMyNode" && it != "myNodeFirmwareVersion" })
        val device = testDeviceDto(radioID = Uuid.normalized("A0000000-0000-0000-0000-0000000000A1"))
        val root = backupJson.parseToJsonElement(
            one.meshcore.testing.backup.buildBackupFixtureJson(devices = listOf(device)),
        ).jsonObject
        val envelope = JsonObject(
            root + mapOf(
                "manifest" to JsonObject(root.getValue("manifest").jsonObject + ("contactCount" to JsonPrimitive(1))),
                "contacts" to kotlinx.serialization.json.JsonArray(listOf(legacy)),
            ),
        ).toString()
        val decoded = roundTripBackupJsonObjectViaRust(envelope)
            .getValue("contacts").jsonArray.single().jsonObject
        assertFalse(decoded.getValue("isMyNode").jsonPrimitive.boolean)
        assertNull(decoded["myNodeFirmwareVersion"])
        assertEquals("Unchecked", decoded.getValue("name").jsonPrimitive.content)
    }

    private fun roundTripJson(contact: ContactDto): JsonObject {
        val device = testDeviceDto(radioID = contact.radioID)
        val jsonText = one.meshcore.testing.backup.buildBackupFixtureJson(
            devices = listOf(device),
            contacts = listOf(contact),
        )
        return roundTripBackupJsonObjectViaRust(jsonText).getValue("contacts").jsonArray.single().jsonObject
    }

    private fun json(contact: ContactDto) = contact.toBackupJsonObject()

    private fun contact(name: String) = testContactDto(
        id = Uuid.normalized("C0000000-0000-0000-0000-0000000000C1"),
        radioID = Uuid.normalized("A0000000-0000-0000-0000-0000000000A1"),
        publicKey = ByteArray(PUBLIC_KEY_LENGTH) { KEY_FILL.toByte() },
        name = name,
        typeRawValue = 1,
        outPathLength = FLOOD_OUT_PATH_LENGTH,
    )

    private companion object {
        const val PUBLIC_KEY_LENGTH = 32
        const val KEY_FILL = 0x31
        const val FLOOD_OUT_PATH_LENGTH = 255
    }
}
