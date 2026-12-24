package one.meshcore.map

import one.meshcore.model.ContactType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MapFilterStateTest {
    @Test
    fun defaultsMatchDesign() {
        val state = MapFilterState()
        assertFalse(state.favoritesOnly)
        assertFalse(state.showDiscovered)
        assertTrue(state.showChat && state.showRepeater && state.showRoom)
    }

    @Test
    fun settersToggleExpectedFlagsWithoutMutatingOthers() {
        val base = MapFilterState.seed(MapFilterHost.MAIN_MAP)
        assertEquals(base, base.setShowChat(true, MapFilterHost.MAIN_MAP))
        assertEquals(base, base.setShowDiscovered(false))
        assertEquals(base, base.setFavoritesOnly(false))
        assertEquals(base.copy(favoritesOnly = true), base.setFavoritesOnly(true))
        assertEquals(base.copy(showChat = false), base.setShowChat(false, MapFilterHost.MAIN_MAP))
        assertEquals(base.copy(showRepeater = false), base.setShowRepeater(false, MapFilterHost.MAIN_MAP))
        assertEquals(base.copy(showRoom = false), base.setShowRoom(false, MapFilterHost.MAIN_MAP))
        assertEquals(base.copy(showDiscovered = true), base.setShowDiscovered(true))
    }

    @Test
    fun tracePathSeedTurnsDiscoveredOn() {
        val state = MapFilterState.seed(MapFilterHost.TRACE_PATH)
        assertTrue(state.showDiscovered)
        assertFalse(state.favoritesOnly)
    }

    @Test
    fun favoritesFreezesTypeAndDiscoveredFields() {
        var state = MapFilterState(showDiscovered = true, showChat = true, showRepeater = false, showRoom = true)
        state = state.setFavoritesOnly(true)
        assertTrue(state.favoritesOnly)
        assertTrue(state.showDiscovered)
        assertFalse(state.showRepeater)
        state = state.setShowDiscovered(false)
        state = state.setShowChat(false, MapFilterHost.MAIN_MAP)
        assertTrue(state.showDiscovered)
        assertTrue(state.showChat)
        state = state.setFavoritesOnly(false)
        assertFalse(state.favoritesOnly)
        assertTrue(state.showDiscovered)
        assertFalse(state.showRepeater)
    }

    @Test
    fun cannotClearLastEnabledType() {
        var state = MapFilterState(showChat = true, showRepeater = false, showRoom = false)
        state = state.setShowChat(false, MapFilterHost.MAIN_MAP)
        assertTrue(state.showChat)
    }

    @Test
    fun sanitizedRepairsAllTypesOff() {
        val raw = MapFilterState(
            favoritesOnly = false,
            showDiscovered = true,
            showChat = false,
            showRepeater = false,
            showRoom = false,
        )
        val state = raw.sanitized(MapFilterHost.MAIN_MAP)
        assertTrue(state.showChat && state.showRepeater && state.showRoom)
    }

    @Test
    fun emptyStorageStringIsNull() {
        assertNull(MapFilterState.fromStorageString(""))
    }

    @Test
    fun cannotClearLastEnabledRepeaterOrRoom() {
        val repeaterOnly = MapFilterState(showChat = false, showRepeater = true, showRoom = false)
            .setShowRepeater(false, MapFilterHost.MAIN_MAP)
        assertTrue(repeaterOnly.showRepeater)
        val roomOnly = MapFilterState(showChat = false, showRepeater = false, showRoom = true)
            .setShowRoom(false, MapFilterHost.MAIN_MAP)
        assertTrue(roomOnly.showRoom)
    }

    @Test
    fun typeSettersAreNoOpsOnHostsWithoutTypes() {
        val start = MapFilterState()
        val afterTrace = start.setShowChat(false, MapFilterHost.TRACE_PATH)
        val afterSnr = afterTrace.setShowRepeater(false, MapFilterHost.NEIGHBOR_SNR)
        assertTrue(afterSnr.showChat && afterSnr.showRepeater && afterSnr.showRoom)
    }

    @Test
    fun jsonRoundTrip() {
        val original = MapFilterState(
            favoritesOnly = true,
            showDiscovered = true,
            showChat = false,
            showRepeater = true,
            showRoom = true,
        )
        val decoded = MapFilterState.fromStorageString(original.toStorageString())
        assertEquals(original, decoded)
        assertNotNull(decoded)
    }

    @Test
    fun allowsContactTypeBypassesUnderFavorites() {
        val state = MapFilterState(favoritesOnly = true, showChat = false, showRepeater = false, showRoom = false)
        assertTrue(state.allowsContactType(ContactType.CHAT))
        assertTrue(state.allowsContactType(ContactType.REPEATER))
        assertTrue(state.allowsContactType(ContactType.ROOM))
    }

    @Test
    fun fromRawUsesHostSeedWhenMissingOrCorrupt() {
        val seed = MapFilterState.fromRaw(null, MapFilterHost.NEIGHBOR_SNR)
        assertFalse(seed.favoritesOnly)
        assertFalse(seed.showDiscovered)
        val corrupt = MapFilterState.fromRaw("{not-json", MapFilterHost.NEIGHBOR_SNR)
        assertEquals(seed, corrupt)
        val stored = MapFilterState(favoritesOnly = true).toStorageString()
        val decoded = MapFilterState.fromRaw(stored, MapFilterHost.NEIGHBOR_SNR)
        assertTrue(decoded.favoritesOnly)
    }

    @Test
    fun resolveMainMapAdoptsLegacyDiscoveredWhenJsonMissing() {
        val migrated = MapFilterState.resolveMainMap(raw = null, legacyShowDiscovered = true)
        assertTrue(migrated.showDiscovered)
        val seed = MapFilterState.resolveMainMap(raw = null, legacyShowDiscovered = false)
        assertFalse(seed.showDiscovered)
        val stored = MapFilterState(showDiscovered = false).toStorageString()
        val prefersStored = MapFilterState.resolveMainMap(raw = stored, legacyShowDiscovered = true)
        assertFalse(prefersStored.showDiscovered)
    }

    @Test
    fun mainMapSeedEqualsItsHostUntilDiscoveredTurnsOn() {
        val defaults = MapFilterState.seed(MapFilterHost.MAIN_MAP)
        assertTrue(defaults.seedEquals(MapFilterHost.MAIN_MAP))
        val discovered = defaults.setShowDiscovered(true)
        assertFalse(discovered.seedEquals(MapFilterHost.MAIN_MAP))
    }

    @Test
    fun tracePathSeedEqualsItsHostUntilDiscoveredTurnsOff() {
        val defaults = MapFilterState.seed(MapFilterHost.TRACE_PATH)
        assertTrue(defaults.seedEquals(MapFilterHost.TRACE_PATH))
        val hidden = defaults.setShowDiscovered(false)
        assertFalse(hidden.seedEquals(MapFilterHost.TRACE_PATH))
    }

    @Test
    fun favoritesAndTypeTogglesDifferFromMainMapSeed() {
        val defaults = MapFilterState.seed(MapFilterHost.MAIN_MAP)
        assertTrue(defaults.seedEquals(MapFilterHost.MAIN_MAP))
        val favorites = defaults.setFavoritesOnly(true)
        val noChat = defaults.setShowChat(false, MapFilterHost.MAIN_MAP)
        val noRepeater = defaults.setShowRepeater(false, MapFilterHost.MAIN_MAP)
        val noRoom = defaults.setShowRoom(false, MapFilterHost.MAIN_MAP)
        assertFalse(favorites.seedEquals(MapFilterHost.MAIN_MAP))
        assertFalse(noChat.seedEquals(MapFilterHost.MAIN_MAP))
        assertFalse(noRepeater.seedEquals(MapFilterHost.MAIN_MAP))
        assertFalse(noRoom.seedEquals(MapFilterHost.MAIN_MAP))
    }

    @Test
    fun chatOffDeniesChatUntilFavoritesAllowIt() {
        val state = MapFilterState(showChat = false, showRepeater = true, showRoom = true)
        assertFalse(state.allowsContactType(ContactType.CHAT))
        assertTrue(state.allowsContactType(ContactType.REPEATER))
        val favorites = state.setFavoritesOnly(true)
        assertTrue(favorites.allowsContactType(ContactType.CHAT))
    }

    @Test
    fun lastHeardThenDirectHopsDifferFromMainMapSeed() {
        val heard = MapFilterState.seed(MapFilterHost.MAIN_MAP).copy(
            lastHeard = MapLastHeardRange.within(MapDuration(2, MapDurationUnit.HOURS)),
        )
        assertFalse(heard.seedEquals(MapFilterHost.MAIN_MAP))
        assertEquals(
            listOf(MapAdvancedFilterDimension.LAST_HEARD),
            heard.activeAdvancedDimensions(MapFilterHost.MAIN_MAP),
        )
        val both = heard.copy(hops = MapHopRange.DIRECT)
        assertEquals(
            listOf(MapAdvancedFilterDimension.LAST_HEARD, MapAdvancedFilterDimension.HOPS),
            both.activeAdvancedDimensions(MapFilterHost.MAIN_MAP),
        )
    }

    @Test
    fun clearLastHeardLeavesDirectHopsAndResetMatchesSeed() {
        val start = MapFilterState(
            lastHeard = MapLastHeardRange.within(MapDuration(1, MapDurationUnit.HOURS)),
            hops = MapHopRange.DIRECT,
        )
        val cleared = start.clear(MapAdvancedFilterDimension.LAST_HEARD)
        assertEquals(MapLastHeardRange.ANY, cleared.lastHeard)
        assertEquals(MapHopRange.DIRECT, cleared.hops)
        val restored = cleared.copy(
            lastHeard = MapLastHeardRange.within(MapDuration(1, MapDurationUnit.HOURS)),
        )
        val reset = restored.resetAdvanced()
        assertTrue(reset.activeAdvancedDimensions(MapFilterHost.MAIN_MAP).isEmpty())
        assertTrue(reset.seedEquals(MapFilterHost.MAIN_MAP))
    }

    @Test
    fun hostsWithoutAdvancedStripStoredRanges() {
        for (host in listOf(MapFilterHost.TRACE_PATH, MapFilterHost.NEIGHBOR_SNR)) {
            val stored = MapFilterState.seed(host).copy(
                lastHeard = MapLastHeardRange.within(MapDuration(1, MapDurationUnit.HOURS)),
                hops = MapHopRange.DIRECT,
            )
            assertTrue(stored.activeAdvancedDimensions(host).isEmpty())
            val sanitized = stored.sanitized(host)
            assertEquals(MapLastHeardRange.ANY, sanitized.lastHeard)
            assertEquals(MapHopRange.ANY, sanitized.hops)
            assertTrue(sanitized.seedEquals(host))
        }
    }

    @Test
    fun mainMapKeepsAdvancedRangesThroughSanitize() {
        val start = MapFilterState(
            lastHeard = MapLastHeardRange.within(MapDuration(6, MapDurationUnit.HOURS)),
            hops = MapHopRange(max = 2),
        )
        val sanitized = start.sanitized(MapFilterHost.MAIN_MAP)
        assertEquals(start.lastHeard, sanitized.lastHeard)
        assertEquals(start.hops, sanitized.hops)
    }
}
