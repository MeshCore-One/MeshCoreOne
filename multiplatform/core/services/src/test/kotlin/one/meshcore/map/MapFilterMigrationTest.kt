package one.meshcore.map

import kotlinx.coroutines.test.runTest
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PersistenceKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MapFilterMigrationTest {
    @Test
    fun legacyOnlySeedsMainMapDiscoveredAndWrites() {
        val first = MapFilterPreferences.resolveMigrating(
            host = MapFilterHost.MAIN_MAP,
            storedRaw = null,
            legacyShowDiscovered = true,
        )
        assertTrue(first.state.showDiscovered)
        assertTrue(first.didWrite)

        val edited = first.state.setShowDiscovered(false)
        val again = MapFilterPreferences.resolveMigrating(
            host = MapFilterHost.MAIN_MAP,
            storedRaw = edited.toStorageString(),
            legacyShowDiscovered = true,
        )
        assertFalse(again.state.showDiscovered)
        assertFalse(again.didWrite)
    }

    @Test
    fun existingMapFilterWinsOverLegacyTrue() {
        val stored = MapFilterState(showDiscovered = false).toStorageString()
        val outcome = MapFilterPreferences.resolveMigrating(
            host = MapFilterHost.MAIN_MAP,
            storedRaw = stored,
            legacyShowDiscovered = true,
        )
        assertFalse(outcome.state.showDiscovered)
        assertFalse(outcome.didWrite)
    }

    @Test
    fun tracePathMissingKeySeedsDiscoveredOnWithoutWriting() {
        val outcome = MapFilterPreferences.resolveMigrating(
            host = MapFilterHost.TRACE_PATH,
            storedRaw = null,
            legacyShowDiscovered = null,
        )
        assertTrue(outcome.state.showDiscovered)
        assertFalse(outcome.didWrite)
    }

    @Test
    fun neighborSnrMissingKeySeedsDiscoveredOffWithoutWriting() {
        val outcome = MapFilterPreferences.resolveMigrating(
            host = MapFilterHost.NEIGHBOR_SNR,
            storedRaw = null,
            legacyShowDiscovered = null,
        )
        assertFalse(outcome.state.showDiscovered)
        assertFalse(outcome.state.favoritesOnly)
        assertFalse(outcome.didWrite)
    }

    @Test
    fun pureSeedLoadMatchesSanitizedMainMapSeedWithoutWriting() {
        val outcome = MapFilterPreferences.resolveMigrating(
            host = MapFilterHost.MAIN_MAP,
            storedRaw = null,
            legacyShowDiscovered = null,
        )
        assertEquals(
            MapFilterState.seed(MapFilterHost.MAIN_MAP).sanitized(MapFilterHost.MAIN_MAP),
            outcome.state,
        )
        assertFalse(outcome.didWrite)
    }

    @Test
    fun corruptStoredFilterMatchesSanitizedMainMapSeedAndWrites() {
        val outcome = MapFilterPreferences.resolveMigrating(
            host = MapFilterHost.MAIN_MAP,
            storedRaw = "{not-json",
            legacyShowDiscovered = null,
        )
        assertEquals(
            MapFilterState.seed(MapFilterHost.MAIN_MAP).sanitized(MapFilterHost.MAIN_MAP),
            outcome.state,
        )
        assertTrue(outcome.didWrite)
    }

    @Test
    fun legacyFalseSeedsMainMapDiscoveredOffAndWrites() {
        val outcome = MapFilterPreferences.resolveMigrating(
            host = MapFilterHost.MAIN_MAP,
            storedRaw = null,
            legacyShowDiscovered = false,
        )
        assertFalse(outcome.state.showDiscovered)
        assertTrue(outcome.didWrite)
    }

    @Test
    fun emptyRawEqualsSanitizedHostSeedForMainMapAndTracePath() {
        assertEquals(
            MapFilterState.seed(MapFilterHost.MAIN_MAP).sanitized(MapFilterHost.MAIN_MAP),
            MapFilterState.fromRaw("", MapFilterHost.MAIN_MAP),
        )
        assertEquals(
            MapFilterState.seed(MapFilterHost.TRACE_PATH).sanitized(MapFilterHost.TRACE_PATH),
            MapFilterState.fromRaw("", MapFilterHost.TRACE_PATH),
        )
    }

    @Test
    fun encodeSanitizesAllTypesOff() {
        val raw = MapFilterState(showChat = false, showRepeater = false, showRoom = false)
        val storedOff = MapFilterState.fromStorageString(raw.toStorageString())
        assertTrue(storedOff != null && !storedOff.showChat && !storedOff.showRepeater && !storedOff.showRoom)
        val stored = raw.sanitized(MapFilterHost.MAIN_MAP).toStorageString()
        val decoded = MapFilterState.fromStorageString(stored)
        assertTrue(decoded != null && decoded.showChat && decoded.showRepeater && decoded.showRoom)
    }

    @Test
    fun legacyFalseLeavesTracePathDiscoveredOnWithoutWriting() {
        val outcome = MapFilterPreferences.resolveMigrating(
            host = MapFilterHost.TRACE_PATH,
            storedRaw = null,
            legacyShowDiscovered = false,
        )
        assertTrue(outcome.state.showDiscovered)
        assertFalse(outcome.didWrite)
    }

    @Test
    fun legacyTrueLeavesNeighborSnrDiscoveredOffWithoutWriting() {
        val outcome = MapFilterPreferences.resolveMigrating(
            host = MapFilterHost.NEIGHBOR_SNR,
            storedRaw = null,
            legacyShowDiscovered = true,
        )
        assertFalse(outcome.state.showDiscovered)
        assertFalse(outcome.didWrite)
    }

    @Test
    fun storedAllTypesOffIsSanitizedOnLoadAndRewritten() = runTest {
        val broken = MapFilterState(showChat = false, showRepeater = false, showRoom = false)
        val preferences = InMemoryPreferencesStore(
            mapOf(PersistenceKeys.MAP_FILTER_MAIN_MAP to broken.toStorageString()),
        )
        val state = MapFilterPreferences.applyMainMap(preferences)
        assertTrue(state.showChat && state.showRepeater && state.showRoom)
        val rewritten = MapFilterState.fromStorageString(
            preferences.getString(PersistenceKeys.MAP_FILTER_MAIN_MAP).orEmpty(),
        )
        assertTrue(rewritten != null && rewritten.showChat)
    }

    @Test
    fun rowWrittenBeforeAdvancedFiltersIsKeptVerbatim() = runTest {
        val legacy =
            """{"favoritesOnly":false,"showDiscovered":true,""" +
                """"showChat":true,"showRepeater":true,"showRoom":false}"""
        val preferences = InMemoryPreferencesStore(
            mapOf(PersistenceKeys.MAP_FILTER_MAIN_MAP to legacy),
        )
        val outcome = MapFilterPreferences.resolveMigrating(
            host = MapFilterHost.MAIN_MAP,
            storedRaw = legacy,
            legacyShowDiscovered = null,
        )
        assertFalse(outcome.didWrite)
        assertTrue(outcome.state.showDiscovered)
        assertFalse(outcome.state.showRoom)
        assertFalse(outcome.state.lastHeard.isActive)
        assertFalse(outcome.state.hops.isActive)
        val loaded = MapFilterPreferences.applyMainMap(preferences)
        assertEquals(outcome.state, loaded)
        assertEquals(legacy, preferences.getString(PersistenceKeys.MAP_FILTER_MAIN_MAP))
    }

    @Test
    fun corruptStoredFilterReplacesItWithSeedWithoutRestoringLegacyToggle() {
        val outcome = MapFilterPreferences.resolveMigrating(
            host = MapFilterHost.MAIN_MAP,
            storedRaw = "{invalid",
            legacyShowDiscovered = true,
        )
        assertFalse(outcome.state.showDiscovered)
        assertTrue(outcome.didWrite)
    }

    @Test
    fun ensureMigratedLeavesEmptyRawWhenPureSeed() {
        val outcome = MapFilterPreferences.ensureMigrated(
            raw = "",
            host = MapFilterHost.MAIN_MAP,
            storedRaw = null,
            legacyShowDiscovered = null,
        )
        assertFalse(outcome.state.showDiscovered)
        assertFalse(outcome.didWrite)
    }

    @Test
    fun ensureMigratedAfterPureSeedThenLegacyRestoreSeedsDiscovered() {
        val seed = MapFilterPreferences.ensureMigrated(
            raw = "",
            host = MapFilterHost.MAIN_MAP,
            storedRaw = null,
            legacyShowDiscovered = null,
        )
        assertFalse(seed.didWrite)

        val restored = MapFilterPreferences.ensureMigrated(
            raw = "",
            host = MapFilterHost.MAIN_MAP,
            storedRaw = null,
            legacyShowDiscovered = true,
        )
        assertTrue(restored.state.showDiscovered)
        assertTrue(restored.didWrite)
    }

    @Test
    fun ensureMigratedLeavesValidRawUnchanged() {
        val original = MapFilterState(
            showDiscovered = true,
            showChat = false,
            showRepeater = true,
            showRoom = true,
        )
        val raw = original.toStorageString()
        val outcome = MapFilterPreferences.ensureMigrated(
            raw = raw,
            host = MapFilterHost.MAIN_MAP,
            storedRaw = raw,
            legacyShowDiscovered = null,
        )
        assertEquals(original, outcome.state)
        assertFalse(outcome.didWrite)
    }

    @Test
    fun ensureMigratedRewritesAllTypesOff() {
        val broken = MapFilterState(
            showDiscovered = true,
            showChat = false,
            showRepeater = false,
            showRoom = false,
        )
        val raw = broken.toStorageString()
        val outcome = MapFilterPreferences.ensureMigrated(
            raw = raw,
            host = MapFilterHost.MAIN_MAP,
            storedRaw = raw,
            legacyShowDiscovered = null,
        )
        assertTrue(outcome.state.showChat && outcome.state.showRepeater && outcome.state.showRoom)
        assertTrue(outcome.didWrite)
    }
}
