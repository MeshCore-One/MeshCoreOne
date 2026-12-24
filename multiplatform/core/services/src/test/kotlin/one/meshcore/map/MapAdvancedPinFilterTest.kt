package one.meshcore.map

import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.testing.testContactDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class MapAdvancedPinFilterTest {
    @Test
    fun restoredDirectHopRangeHidesIndirectAndUnknownContacts() {
        val filter = assertNotNull(MapFilterState.fromStorageString("""{"hops":{"min":0,"max":0}}"""))
        val direct = contact("Direct", 0)
        val indirect = contact("Indirect", 2)
        val unknown = contact("Unknown", 255)
        assertEquals(listOf(direct), MapPinFilter.contacts(listOf(direct, indirect, unknown), filter, now = 1_000L))
    }

    @Test
    fun recencyUsesTheNewestContactStampAndStillNarrowsFavorites() {
        val recent = contact("Recent", 0).copy(lastModified = 800L, lastHeardTimestamp = 940L, isFavorite = true)
        val old = contact("Old", 0).copy(lastModified = 939L, isFavorite = true)
        val unknown = contact("Unknown", 0).copy(isFavorite = true)
        val unfavorited = recent.copy(isFavorite = false)
        val filter = MapFilterState(
            favoritesOnly = true,
            showChat = false,
            lastHeard = MapLastHeardRange.within(MapDuration(1, MapDurationUnit.MINUTES)),
        )
        assertEquals(listOf(recent), MapPinFilter.contacts(listOf(recent, old, unknown, unfavorited), filter, 1_000L))
        assertEquals(emptyList(), MapPinFilter.contacts(listOf(recent), filter, 1_001L))
    }

    @Test
    fun floodContactUsesInboundHopsEvenWithDiscoveredHidden() {
        val contact = contact("Flood", 255)
        val filter = MapFilterState(hops = MapHopRange.DIRECT)
        assertEquals(emptyList(), MapPinFilter.contacts(listOf(contact), filter, 1_000L))
        assertEquals(
            listOf(contact),
            MapPinFilter.contacts(
                listOf(contact),
                filter,
                1_000L,
                mapOf(contact.publicKey.toUppercaseHex() to 0),
            ),
        )
    }

    @Test
    fun discoveredIntersectsRecencyAndDisplayedInboundHopRanges() {
        val contact = contact("Heard", 255)
        val node = DiscoveredNodeRecord(
            id = contact.id,
            radioID = contact.radioID,
            publicKey = contact.publicKey,
            name = contact.name,
            typeRawValue = contact.typeRawValue,
            lastHeardEpochSeconds = 940L,
            inboundHopCount = 2,
        )
        val filter = MapFilterState(
            showDiscovered = true,
            lastHeard = MapLastHeardRange.within(MapDuration(1, MapDurationUnit.MINUTES)),
            hops = MapHopRange(max = 2),
        )
        assertEquals(listOf(node), MapPinFilter.discovered(listOf(node), filter, 1_000L))
        assertEquals(emptyList(), MapPinFilter.discovered(listOf(node), filter, 1_001L))
        assertEquals(emptyList(), MapPinFilter.discovered(listOf(node.copy(inboundHopCount = null)), filter, 1_000L))
        assertEquals(emptyList(), MapPinFilter.discovered(listOf(node), filter.copy(favoritesOnly = true), 1_000L))
    }

    @Test
    fun maxAgeKeepsRepeatersHeardWithinTwoHours() {
        val now = 1_800_000_000L
        val hour = 3_600L
        val recent = repeater(name = "Node 1", key = 1, heardAt = now - 30 * 60)
        val stale = repeater(name = "Node 2", key = 2, heardAt = now - 3 * hour)
        val filter = MapFilterState(
            lastHeard = MapLastHeardRange.within(MapDuration(2, MapDurationUnit.HOURS)),
        )
        assertEquals(listOf(recent), MapPinFilter.contacts(listOf(recent, stale), filter, now))
    }

    @Test
    fun minAgeKeepsOnlyQuietRepeaters() {
        val now = 1_800_000_000L
        val hour = 3_600L
        val recent = repeater(name = "Node 1", key = 1, heardAt = now - 30 * 60)
        val quiet = repeater(name = "Node 2", key = 2, heardAt = now - 3 * 24 * hour)
        val filter = MapFilterState(
            lastHeard = MapLastHeardRange(minAge = MapDuration(1, MapDurationUnit.DAYS)),
        )
        assertEquals(listOf(quiet), MapPinFilter.contacts(listOf(recent, quiet), filter, now))
    }

    @Test
    fun neverHeardRepeaterHidesOnlyWhileLastHeardIsActive() {
        val now = 1_800_000_000L
        val never = repeater(name = "Node 1", key = 1, heardAt = 0).copy(lastHeardTimestamp = null)
        assertEquals(listOf(never), MapPinFilter.contacts(listOf(never), MapFilterState(), now))
        val filtered = MapFilterState(
            lastHeard = MapLastHeardRange.within(MapDuration(9999, MapDurationUnit.DAYS)),
        )
        assertEquals(emptyList(), MapPinFilter.contacts(listOf(never), filtered, now))
    }

    @Test
    fun oneHourMaximumKeepsRecentDiscoveredRepeater() {
        val now = 1_800_000_000L
        val hour = 3_600L
        val recent = discoveredRepeater(key = 1, heardAt = now - 10 * 60)
        val stale = discoveredRepeater(key = 2, heardAt = now - 2 * hour)
        val filter = MapFilterState(
            showDiscovered = true,
            lastHeard = MapLastHeardRange.within(MapDuration(1, MapDurationUnit.HOURS)),
        )
        assertEquals(listOf(recent), MapPinFilter.discovered(listOf(recent, stale), filter, now))
    }

    @Test
    fun directHopKeepsFloodContactWithInboundZero() {
        val now = 1_800_000_000L
        val near = repeater(name = "Node 1", key = 1, heardAt = now - 60)
        val far = repeater(name = "Node 2", key = 2, heardAt = now - 60)
        val unknown = repeater(name = "Node 3", key = 3, heardAt = now - 60)
        val hops = mapOf(
            near.publicKey.toUppercaseHex() to 0,
            far.publicKey.toUppercaseHex() to 4,
        )
        val filter = MapFilterState(hops = MapHopRange.DIRECT)
        assertEquals(
            listOf(near),
            MapPinFilter.contacts(listOf(near, far, unknown), filter, now, hops),
        )
    }

    @Test
    fun routedContactKeepsSevenHopOutPath() {
        val now = 1_800_000_000L
        val routed = repeater(name = "Node 1", key = 1, heardAt = now - 60).copy(
            outPathLength = 7,
            outPath = ByteArray(7),
        )
        val hops = mapOf(routed.publicKey.toUppercaseHex() to 0)
        val filter = MapFilterState(hops = MapHopRange(min = 6, max = 10))
        assertEquals(
            listOf(routed),
            MapPinFilter.contacts(listOf(routed), filter, now, hops),
        )
    }

    @Test
    fun hopMaximumKeepsKnownDiscoveredRepeaters() {
        val now = 1_800_000_000L
        val direct = discoveredRepeater(key = 1, heardAt = now - 60).copy(inboundHopCount = 0)
        val twoHop = discoveredRepeater(key = 2, heardAt = now - 60).copy(inboundHopCount = 2)
        val unknown = discoveredRepeater(key = 3, heardAt = now - 60).copy(inboundHopCount = null)
        val filter = MapFilterState(showDiscovered = true, hops = MapHopRange(max = 2))
        assertEquals(
            listOf(direct, twoHop),
            MapPinFilter.discovered(listOf(direct, twoHop, unknown), filter, now),
        )
    }

    @Test
    fun favoritesOnlyKeepsRecentFavoriteRepeater() {
        val now = 1_800_000_000L
        val hour = 3_600L
        val recent = repeater(name = "Node 1", key = 1, heardAt = now - 60).copy(isFavorite = true)
        val stale = repeater(name = "Node 2", key = 2, heardAt = now - 5 * hour).copy(isFavorite = true)
        val other = repeater(name = "Node 3", key = 3, heardAt = now - 60)
        val filter = MapFilterState(
            favoritesOnly = true,
            lastHeard = MapLastHeardRange.within(MapDuration(1, MapDurationUnit.HOURS)),
        )
        assertEquals(
            listOf(recent),
            MapPinFilter.contacts(listOf(recent, stale, other), filter, now),
        )
    }

    @Test
    fun chatOffAndRangesKeepOneRepeater() {
        val now = 1_800_000_000L
        val hour = 3_600L
        val match = repeater(name = "Node 1", key = 1, heardAt = now - 60)
        val wrongType = repeater(name = "Node 2", key = 2, heardAt = now - 60).copy(
            typeRawValue = ContactType.CHAT.raw,
        )
        val tooFar = repeater(name = "Node 3", key = 3, heardAt = now - 60)
        val tooOld = repeater(name = "Node 4", key = 4, heardAt = now - 3 * hour)
        val hops = mapOf(
            match.publicKey.toUppercaseHex() to 1,
            wrongType.publicKey.toUppercaseHex() to 1,
            tooFar.publicKey.toUppercaseHex() to 5,
            tooOld.publicKey.toUppercaseHex() to 1,
        )
        val filter = MapFilterState(
            showChat = false,
            lastHeard = MapLastHeardRange.within(MapDuration(2, MapDurationUnit.HOURS)),
            hops = MapHopRange(max = 2),
        )
        assertEquals(
            listOf(match),
            MapPinFilter.contacts(listOf(match, wrongType, tooFar, tooOld), filter, now, hops),
        )
    }

    @Test
    fun oneHourWindowHidesRepeaterAfterClockAdvances() {
        val now = 1_800_000_000L
        val hour = 3_600L
        val recent = repeater(name = "Node 1", key = 1, heardAt = now - 30 * 60)
        val filter = MapFilterState(
            lastHeard = MapLastHeardRange.within(MapDuration(1, MapDurationUnit.HOURS)),
        )
        assertEquals(listOf(recent), MapPinFilter.contacts(listOf(recent), filter, now))
        assertEquals(emptyList(), MapPinFilter.contacts(listOf(recent), filter, now + hour))
    }

    private fun discoveredRepeater(key: Int, heardAt: Long) = DiscoveredNodeRecord(
        id = Uuid.normalized("D0000000-0000-0000-0000-00000000000$key"),
        radioID = Uuid.normalized("A0000000-0000-0000-0000-00000000000$key"),
        publicKey = ByteArray(32) { key.toByte() },
        name = "Discovered $key",
        typeRawValue = ContactType.REPEATER.raw,
        lastHeardEpochSeconds = heardAt,
        latitude = 38.0,
        longitude = -122.0,
        inboundHopCount = 1,
    )

    private fun repeater(name: String, key: Int, heardAt: Long) = contact(name, 255).copy(
        publicKey = ByteArray(32) { key.toByte() },
        typeRawValue = ContactType.REPEATER.raw,
        lastHeardTimestamp = heardAt,
    )

    private fun contact(name: String, pathLength: Int) = testContactDto(
        id = Uuid.normalized("C0000000-0000-0000-0000-000000000001"),
        radioID = Uuid.normalized("A0000000-0000-0000-0000-000000000001"),
        publicKey = ByteArray(32) { name.first().code.toByte() },
        name = name,
        typeRawValue = ContactType.CHAT.raw,
        outPathLength = pathLength,
        outPath = ByteArray(pathLength.takeIf { it < 255 } ?: 0),
        latitude = 1.0,
        longitude = 2.0,
    )
}
