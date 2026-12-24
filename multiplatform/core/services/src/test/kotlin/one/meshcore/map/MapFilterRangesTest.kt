package one.meshcore.map

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MapFilterRangesTest {
    @Test
    fun lastHeardBoundariesAreInclusiveAndUnknownOrFutureStampsFollowSwift() {
        val range = MapLastHeardRange(MapDuration(1, MapDurationUnit.MINUTES), MapDuration(2, MapDurationUnit.MINUTES))
        assertTrue(range.contains(940L, 1_000L))
        assertTrue(range.contains(880L, 1_000L))
        assertFalse(range.contains(941L, 1_000L))
        assertFalse(range.contains(879L, 1_000L))
        assertFalse(range.contains(null, 1_000L))
        assertFalse(range.contains(1_001L, 1_000L))
        assertTrue(MapLastHeardRange.within(MapDuration(1, MapDurationUnit.MINUTES)).contains(1_001L, 1_000L))
        assertTrue(MapLastHeardRange.ANY.contains(null, 1_000L))
    }

    @Test
    fun crossingAgeBoundsMovesTheOppositeBoundAndPreservesUnits() {
        val hour = MapDuration(1, MapDurationUnit.HOURS)
        val day = MapDuration(1, MapDurationUnit.DAYS)
        val range = MapLastHeardRange(hour, day)
        val raised = range.withMinAge(MapDuration(2, MapDurationUnit.DAYS))
        assertEquals(raised.minAge, raised.maxAge)
        val lowered = range.withMaxAge(MapDuration(15, MapDurationUnit.MINUTES))
        assertEquals(lowered.maxAge, lowered.minAge)
        assertEquals(MapDurationUnit.MINUTES, lowered.minAge?.unit)
        assertEquals(day, range.withMinAge(null).maxAge)
        assertEquals(hour, range.withMaxAge(null).minAge)
        assertEquals(MapDuration(1, MapDurationUnit.HOURS), MapDuration(0, MapDurationUnit.HOURS))
        assertEquals(MapDuration(9_999, MapDurationUnit.DAYS), MapDuration(Int.MAX_VALUE, MapDurationUnit.DAYS))
    }

    @Test
    fun hopsNormalizeBoundsCeilingAndUnknownValues() {
        val range = MapHopRange(min = 1, max = 3)
        assertFalse(range.contains(0))
        assertTrue(range.contains(1))
        assertTrue(range.contains(3))
        assertFalse(range.contains(4))
        assertFalse(range.contains(null))
        assertTrue(MapHopRange.ANY.contains(null))
        assertTrue(MapHopRange.DIRECT.contains(0))
        assertFalse(MapHopRange.DIRECT.contains(null))
        assertEquals(MapHopRange(5, 5), range.withMin(5))
        assertEquals(MapHopRange(0, 0), range.withMax(0))
        assertEquals(MapHopRange(63), MapHopRange(Int.MAX_VALUE, -1))
        assertEquals(MapHopRange.ANY, MapHopRange(-1, 63))
        assertFalse(MapHopRange(0, 63).isActive)
    }

    @Test
    fun favoritesStillIntersectBothAdvancedDimensionsAndUnsupportedHostsIgnoreThem() {
        val state = MapFilterState(
            favoritesOnly = true,
            showChat = false,
            lastHeard = MapLastHeardRange.within(MapDuration(1, MapDurationUnit.HOURS)),
            hops = MapHopRange.DIRECT,
        )
        assertEquals(MapAdvancedFilterDimension.entries, state.activeAdvancedDimensions(MapFilterHost.MAIN_MAP))
        assertFalse(state.allowsAdvanced(900L, 2, 1_000L))
        assertFalse(state.allowsAdvanced(null, 0, 1_000L))
        assertTrue(state.allowsAdvanced(900L, 0, 1_000L))
        for (host in listOf(MapFilterHost.TRACE_PATH, MapFilterHost.NEIGHBOR_SNR)) {
            val sanitized = state.sanitized(host)
            assertFalse(sanitized.lastHeard.isActive)
            assertFalse(sanitized.hops.isActive)
            assertTrue(sanitized.activeAdvancedDimensions(host).isEmpty())
            assertTrue(MapFilterState.seed(host).copy(showChat = false, hops = MapHopRange.DIRECT).seedEquals(host))
        }
        assertFalse(state.clear(MapAdvancedFilterDimension.HOPS).hops.isActive)
        assertTrue(state.clear(MapAdvancedFilterDimension.HOPS).lastHeard.isActive)
        assertTrue(state.resetAdvanced().activeAdvancedDimensions(MapFilterHost.MAIN_MAP).isEmpty())
    }

    @Test
    fun durationSecondsPerUnit() {
        assertEquals(900L, MapDuration(15, MapDurationUnit.MINUTES).seconds)
        assertEquals(7_200L, MapDuration(2, MapDurationUnit.HOURS).seconds)
        assertEquals(259_200L, MapDuration(3, MapDurationUnit.DAYS).seconds)
    }

    @Test
    fun durationClampsValueIntoRange() {
        assertEquals(1, MapDuration(0, MapDurationUnit.HOURS).value)
        assertEquals(1, MapDuration(-5, MapDurationUnit.HOURS).value)
        assertEquals(9_999, MapDuration(100_000, MapDurationUnit.DAYS).value)
    }

    @Test
    fun durationDecodeClampsStoredZero() {
        val raw = """{"lastHeard":{"maxAge":{"value":0,"unit":"minutes"}}}"""
        val decoded = MapFilterState.fromStorageString(raw)
        assertEquals(MapDuration(1, MapDurationUnit.MINUTES), decoded?.lastHeard?.maxAge)
    }

    @Test
    fun anyLastHeardPassesNeverHeardAndHeard() {
        val now = 1_800_000_000L
        assertFalse(MapLastHeardRange.ANY.isActive)
        assertTrue(MapLastHeardRange.ANY.contains(null, now))
        assertTrue(MapLastHeardRange.ANY.contains(now - 1_000_000L, now))
    }

    @Test
    fun twoHourMaximumIsInclusiveAtBoundary() {
        val now = 1_800_000_000L
        val range = MapLastHeardRange.within(MapDuration(2, MapDurationUnit.HOURS))
        assertTrue(range.contains(now - 7_200L, now))
        assertTrue(range.contains(now - 60L, now))
        assertFalse(range.contains(now - 7_201L, now))
    }

    @Test
    fun oneDayMinimumHidesRecentlyHeardNodes() {
        val now = 1_800_000_000L
        val range = MapLastHeardRange(minAge = MapDuration(1, MapDurationUnit.DAYS))
        assertFalse(range.contains(now - 3_600L, now))
        assertTrue(range.contains(now - 86_400L, now))
        assertTrue(range.contains(now - 86_400L * 30, now))
    }

    @Test
    fun boundedWindowKeepsOnlyTheMiddle() {
        val now = 1_800_000_000L
        val range = MapLastHeardRange(
            minAge = MapDuration(1, MapDurationUnit.HOURS),
            maxAge = MapDuration(6, MapDurationUnit.HOURS),
        )
        assertFalse(range.contains(now - 1_800L, now))
        assertTrue(range.contains(now - 3 * 3_600L, now))
        assertFalse(range.contains(now - 7 * 3_600L, now))
    }

    @Test
    fun sevenDayMaximumHidesNeverHeard() {
        val now = 1_800_000_000L
        val range = MapLastHeardRange.within(MapDuration(7, MapDurationUnit.DAYS))
        assertFalse(range.contains(null, now))
    }

    @Test
    fun futureStampCountsAsJustHeard() {
        val now = 1_800_000_000L
        val future = now + 3_600L
        assertTrue(MapLastHeardRange.within(MapDuration(15, MapDurationUnit.MINUTES)).contains(future, now))
        assertFalse(MapLastHeardRange(minAge = MapDuration(15, MapDurationUnit.MINUTES)).contains(future, now))
    }

    @Test
    fun settingMinAboveMaxRaisesMax() {
        val range = MapLastHeardRange.within(MapDuration(1, MapDurationUnit.HOURS))
            .withMinAge(MapDuration(2, MapDurationUnit.DAYS))
        assertEquals(MapDuration(2, MapDurationUnit.DAYS), range.minAge)
        assertEquals(MapDuration(2, MapDurationUnit.DAYS), range.maxAge)
    }

    @Test
    fun settingMaxBelowMinLowersMin() {
        val range = MapLastHeardRange(minAge = MapDuration(1, MapDurationUnit.DAYS))
            .withMaxAge(MapDuration(30, MapDurationUnit.MINUTES))
        assertEquals(MapDuration(30, MapDurationUnit.MINUTES), range.minAge)
        assertEquals(MapDuration(30, MapDurationUnit.MINUTES), range.maxAge)
    }

    @Test
    fun crossedStoredRangeRepairsMaxOnInit() {
        val range = MapLastHeardRange(
            minAge = MapDuration(3, MapDurationUnit.DAYS),
            maxAge = MapDuration(1, MapDurationUnit.HOURS),
        )
        assertEquals(MapDuration(3, MapDurationUnit.DAYS), range.maxAge)
    }

    @Test
    fun lastHeardPresetsStartWithAnyAndStayActive() {
        assertEquals(MapLastHeardRange.ANY, MapLastHeardRange.PRESETS.first())
        assertTrue(MapLastHeardRange.PRESETS.drop(1).all { it.isActive })
        assertTrue(
            MapLastHeardRange.PRESETS.contains(
                MapLastHeardRange.within(MapDuration(2, MapDurationUnit.HOURS)),
            ),
        )
    }

    @Test
    fun invalidStoredMinAgeDecodesAsTwoHourMaximum() {
        val raw = """{"lastHeard":{"minAge":{"value":"x"},"maxAge":{"value":2,"unit":"hours"}}}"""
        val decoded = MapFilterState.fromStorageString(raw)
        assertEquals(MapLastHeardRange.within(MapDuration(2, MapDurationUnit.HOURS)), decoded?.lastHeard)
    }

    @Test
    fun anyHopRangePassesUnknownAndCeiling() {
        assertFalse(MapHopRange.ANY.isActive)
        assertTrue(MapHopRange.ANY.contains(null))
        assertTrue(MapHopRange.ANY.contains(MapHopRange.HOP_DOMAIN.last))
    }

    @Test
    fun directHopRangePassesOnlyZero() {
        assertTrue(MapHopRange.DIRECT.contains(0))
        assertFalse(MapHopRange.DIRECT.contains(1))
        assertFalse(MapHopRange.DIRECT.contains(null))
    }

    @Test
    fun boundedHopRangeIsInclusive() {
        val range = MapHopRange(min = 6, max = 10)
        assertFalse(range.contains(5))
        assertTrue(range.contains(6))
        assertTrue(range.contains(10))
        assertFalse(range.contains(11))
    }

    @Test
    fun minOnlyHopRangeHasNoUpperLimit() {
        val range = MapHopRange(min = 3)
        assertTrue(range.isActive)
        assertFalse(range.contains(2))
        assertTrue(range.contains(MapHopRange.HOP_DOMAIN.last))
    }

    @Test
    fun hopBoundsClampToProtocolDomain() {
        val range = MapHopRange(min = -4, max = 200)
        assertEquals(0, range.min)
        assertEquals(null, range.max)
        assertEquals(MapHopRange.HOP_DOMAIN.last, MapHopRange(min = 99).min)
    }

    @Test
    fun maxAtCeilingCollapsesToNoLimit() {
        assertEquals(null, MapHopRange(max = MapHopRange.HOP_DOMAIN.last).max)
        assertEquals(MapHopRange.ANY, MapHopRange(max = 2).withMax(MapHopRange.HOP_DOMAIN.last))
    }

    @Test
    fun settingHopMinAboveMaxRaisesMax() {
        val range = MapHopRange(max = 2).withMin(5)
        assertEquals(5, range.min)
        assertEquals(5, range.max)
    }

    @Test
    fun settingHopMaxBelowMinLowersMin() {
        val range = MapHopRange(min = 8).withMax(3)
        assertEquals(3, range.min)
        assertEquals(3, range.max)
    }

    @Test
    fun hopPresetsMatchAnyDirectAndLowMaximums() {
        assertEquals(
            listOf(
                MapHopRange.ANY,
                MapHopRange.DIRECT,
                MapHopRange(max = 1),
                MapHopRange(max = 2),
                MapHopRange(max = 3),
            ),
            MapHopRange.PRESETS,
        )
    }

    @Test
    fun storedHopMaximumOfFiveHundredDecodesAsAny() {
        val raw = """{"hops":{"max":500}}"""
        val decoded = MapFilterState.fromStorageString(raw)
        assertEquals(MapHopRange.ANY, decoded?.hops)
    }
}
