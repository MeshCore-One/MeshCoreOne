package one.meshcore.contact

import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.testing.testContactDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContactListFilteringTest {
    private val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000001")

    @Suppress("LongParameterList")
    private fun contact(
        keyByte: Int,
        name: String,
        type: ContactType = ContactType.CHAT,
        isFavorite: Boolean = false,
        outPathLength: Int = 0,
        lastModified: Long = 0,
        lastAdvertTimestamp: Long = 0,
        lastHeardTimestamp: Long? = null,
    ) = testContactDto(
        id = Uuid.random(),
        radioID = radio,
        publicKey = ByteArray(32) { keyByte.toByte() },
        name = name,
        typeRawValue = type.raw,
        isFavorite = isFavorite,
        outPathLength = outPathLength,
        lastModified = lastModified,
        lastAdvertTimestamp = lastAdvertTimestamp,
        lastHeardTimestamp = lastHeardTimestamp,
    )

    @Suppress("LongParameterList")
    private fun filter(
        contacts: List<one.meshcore.backup.ContactDto>,
        searchText: String = "",
        segment: NodeSegment = NodeSegment.CONTACTS,
        sortOrder: NodeSortOrder = NodeSortOrder.NAME,
        userLocation: UserLocation? = null,
        inboundHopByKey: Map<String, Int> = emptyMap(),
        pendingRemovalIds: Set<one.meshcore.model.Uuid> = emptySet(),
        referenceSeconds: Long = 1_700_000_000L,
    ) = ContactListFiltering.filteredContacts(
        ContactListFiltering.Inputs(
            contacts = contacts,
            searchText = searchText,
            segment = segment,
            sortOrder = sortOrder,
            userLocation = userLocation,
            inboundHopByKey = inboundHopByKey,
            pendingRemovalIds = pendingRemovalIds,
        ),
        referenceSeconds,
    )

    @Test
    fun searchIgnoresSegmentAndMatchesNameCaseInsensitively() {
        val alice = contact(0x01, "Alice", type = ContactType.CHAT)
        val bob = contact(0x02, "Bob", type = ContactType.REPEATER)
        val result = filter(listOf(alice, bob), searchText = "ali", segment = NodeSegment.ROOMS)
        assertEquals(listOf("Alice"), result.map { it.name })
    }

    @Test
    fun searchMatchesNameIgnoringDiacritics() {
        val jose = contact(0x01, "José", type = ContactType.CHAT)
        val bob = contact(0x02, "Bob", type = ContactType.REPEATER)
        val result = filter(listOf(jose, bob), searchText = "jose", segment = NodeSegment.ROOMS)
        assertEquals(listOf("José"), result.map { it.name })
    }

    @Test
    fun searchMatchesPublicKeyHexPrefix() {
        val alice = contact(0xAB, "Alice")
        val bob = contact(0xCD, "Bob")
        val result = filter(listOf(alice, bob), searchText = "abab")
        assertEquals(listOf("Alice"), result.map { it.name })
    }

    @Test
    fun segmentFiltersByType() {
        val chat = contact(0x01, "Chat", type = ContactType.CHAT)
        val repeater = contact(0x02, "Repeater", type = ContactType.REPEATER)
        val room = contact(0x03, "Room", type = ContactType.ROOM)
        val all = listOf(chat, repeater, room)
        assertEquals(listOf("Chat"), filter(all, segment = NodeSegment.CONTACTS).map { it.name })
        assertEquals(listOf("Repeater"), filter(all, segment = NodeSegment.REPEATERS).map { it.name })
        assertEquals(listOf("Room"), filter(all, segment = NodeSegment.ROOMS).map { it.name })
    }

    @Test
    fun favoritesSegmentKeepsOnlyFavorites() {
        val fav = contact(0x01, "Fav", type = ContactType.REPEATER, isFavorite = true)
        val plain = contact(0x02, "Plain", type = ContactType.CHAT, isFavorite = false)
        assertEquals(listOf("Fav"), filter(listOf(fav, plain), segment = NodeSegment.FAVORITES).map { it.name })
    }

    @Test
    fun nameSortIsCaseInsensitiveAscending() {
        val contacts = listOf(contact(0x01, "charlie"), contact(0x02, "Alice"), contact(0x03, "bob"))
        assertEquals(
            listOf("Alice", "bob", "charlie"),
            filter(contacts, sortOrder = NodeSortOrder.NAME).map { it.name },
        )
    }

    @Test
    fun lastHeardSortIsDescending() {
        val contacts = listOf(
            contact(0x01, "Old", lastModified = 900, lastAdvertTimestamp = 1_600_000_000),
            contact(0x02, "New", lastModified = 100, lastAdvertTimestamp = 1_699_000_000),
            contact(0x03, "Mid", lastModified = 500, lastAdvertTimestamp = 1_650_000_000),
        )
        assertEquals(
            listOf("New", "Mid", "Old"),
            filter(contacts, sortOrder = NodeSortOrder.LAST_HEARD).map { it.name },
        )
    }

    @Test
    fun lastHeardSortPrefersAValidAdvertOverNewerHeardAndModified() {
        val olderAdvert = contact(
            0x01,
            "Older",
            lastModified = 1_700_000_010,
            lastAdvertTimestamp = 1_699_990_000,
            lastHeardTimestamp = 1_700_000_000,
        )
        val newerAdvert = contact(0x02, "Newer", lastAdvertTimestamp = 1_699_999_000)
        assertEquals(
            listOf("Newer", "Older"),
            filter(listOf(olderAdvert, newerAdvert), sortOrder = NodeSortOrder.LAST_HEARD).map { it.name },
        )
    }

    @Test
    fun invalidAdvertFallsBackToLastHeardAndUnknownsSortLast() {
        val futureAdvert = contact(
            0x01,
            "Future",
            lastModified = UInt.MAX_VALUE.toLong(),
            lastAdvertTimestamp = UInt.MAX_VALUE.toLong(),
            lastHeardTimestamp = 1_600_000_000,
        )
        val heard = contact(0x02, "Heard", lastHeardTimestamp = 1_650_000_000)
        val unknown = contact(0x03, "Unknown", lastModified = UInt.MAX_VALUE.toLong())
        val zeroHeard = contact(
            0x04,
            "ZeroHeard",
            lastModified = UInt.MAX_VALUE.toLong(),
            lastHeardTimestamp = 0,
        )
        assertEquals(
            listOf("Heard", "Future", "Unknown", "ZeroHeard"),
            filter(
                listOf(unknown, futureAdvert, zeroHeard, heard),
                sortOrder = NodeSortOrder.LAST_HEARD,
            ).map { it.name },
        )
    }

    @Test
    fun equalAdvertTimestampsKeepInputOrder() {
        val knownZ = contact(0x01, "Known Z", lastAdvertTimestamp = 1_699_999_990)
        val knownA = contact(
            0x02,
            "Known A",
            lastModified = UInt.MAX_VALUE.toLong(),
            lastAdvertTimestamp = 1_699_999_990,
        )
        val unknownZ = contact(0x03, "Unknown Z")
        val unknownA = contact(0x04, "Unknown A", lastHeardTimestamp = 0)
        assertEquals(
            listOf("Known Z", "Known A", "Unknown Z", "Unknown A"),
            filter(
                listOf(unknownZ, knownZ, unknownA, knownA),
                sortOrder = NodeSortOrder.LAST_HEARD,
            ).map { it.name },
        )
    }

    @Test
    fun nodeListTimestampFollowsTheAdvertWindow() {
        val reference = 1_700_000_000L
        val valid = contact(
            0x01,
            "Valid",
            lastModified = UInt.MAX_VALUE.toLong(),
            lastAdvertTimestamp = 1_600_000_000,
            lastHeardTimestamp = 1_700_000_600,
        )
        val belowFloor = contact(
            0x02,
            "Below",
            lastAdvertTimestamp = 1_577_836_799,
            lastHeardTimestamp = 1_700_000_600,
        )
        val atFloor = contact(
            0x03,
            "Floor",
            lastAdvertTimestamp = 1_577_836_800,
            lastHeardTimestamp = 1_700_000_600,
        )
        val atUpper = contact(0x04, "Upper", lastAdvertTimestamp = 1_700_000_300, lastHeardTimestamp = 50)
        val pastUpper = contact(
            0x05,
            "Past",
            lastAdvertTimestamp = 1_700_000_301,
            lastHeardTimestamp = 1_700_000_600,
        )
        val zeroHeard = contact(
            0x06,
            "Zero",
            lastModified = UInt.MAX_VALUE.toLong(),
            lastHeardTimestamp = 0,
        )
        assertEquals(1_600_000_000L, valid.nodeListTimestamp(reference))
        assertEquals(1_700_000_600L, belowFloor.nodeListTimestamp(reference))
        assertEquals(1_577_836_800L, atFloor.nodeListTimestamp(reference))
        assertEquals(1_700_000_300L, atUpper.nodeListTimestamp(reference))
        assertEquals(1_700_000_600L, pastUpper.nodeListTimestamp(reference))
        assertNull(zeroHeard.nodeListTimestamp(reference))
        assertNull(contact(0x07, "Missing", lastModified = UInt.MAX_VALUE.toLong()).nodeListTimestamp(reference))
    }

    @Test
    fun sortUsesInclusiveAdvertValidityBounds() {
        val reference = 1_700_000_000L
        fun names(advert: Long) = filter(
            listOf(
                contact(
                    0x01,
                    "Subject",
                    lastModified = UInt.MAX_VALUE.toLong(),
                    lastAdvertTimestamp = advert,
                    lastHeardTimestamp = 1_577_836_797,
                ),
                contact(0x02, "Other", lastHeardTimestamp = 1_577_836_798),
            ),
            sortOrder = NodeSortOrder.LAST_HEARD,
            referenceSeconds = reference,
        ).map { it.name }

        assertEquals(listOf("Other", "Subject"), names(1_577_836_799))
        assertEquals(listOf("Subject", "Other"), names(1_577_836_800))
        assertEquals(listOf("Subject", "Other"), names(1_700_000_300))
        assertEquals(listOf("Other", "Subject"), names(1_700_000_301))
    }

    @Test
    fun aLaterListClockAcceptsAnAdvertThatWasJustAhead() {
        val late = contact(
            0x01,
            "Late",
            lastAdvertTimestamp = 1_700_000_301,
            lastHeardTimestamp = 1_699_913_600,
        )
        val other = contact(0x02, "Other", lastAdvertTimestamp = 1_699_996_400)
        assertEquals(
            listOf("Other", "Late"),
            filter(listOf(late, other), sortOrder = NodeSortOrder.LAST_HEARD, referenceSeconds = 1_700_000_000)
                .map { it.name },
        )
        assertEquals(1_699_913_600L, late.nodeListTimestamp(1_700_000_000))
        assertEquals(
            listOf("Late", "Other"),
            filter(listOf(late, other), sortOrder = NodeSortOrder.LAST_HEARD, referenceSeconds = 1_700_000_120)
                .map { it.name },
        )
        assertEquals(1_700_000_301L, late.nodeListTimestamp(1_700_000_120))
        assertNull(late.copy(lastHeardTimestamp = null).nodeListTimestamp(1_700_000_000))
        assertNull(late.copy(lastHeardTimestamp = 0).nodeListTimestamp(1_700_000_000))
    }

    @Test
    fun stalePruneUsesRecencyAndExemptsFavorites() {
        val cutoff = 1_000L
        val stale = contact(0x01, "Stale", lastModified = 100)
        val heardFresh = contact(0x02, "HeardFresh", lastModified = 100).copy(lastHeardTimestamp = 2_000)
        val favorite = contact(0x03, "Favorite", lastModified = 100).copy(isFavorite = true)
        assertTrue(stale.matchesStaleNodePrune(cutoff))
        assertFalse(heardFresh.matchesStaleNodePrune(cutoff))
        assertFalse(favorite.matchesStaleNodePrune(cutoff))
    }

    @Test
    fun recencyTimestampPrefersPhoneClockHeardOverRadioModified() {
        val radioOld = contact(0x01, "RadioOld", lastModified = 100)
        val heardNew = contact(0x02, "HeardNew", lastModified = 100).copy(lastHeardTimestamp = 400)
        assertEquals(100L, radioOld.recencyTimestamp)
        assertEquals(400L, heardNew.recencyTimestamp)
    }

    @Test
    fun heardOnAirSecondsHidesAMissingOrZeroStamp() {
        assertNull(contact(0x01, "Never").heardOnAirSeconds)
        assertNull(contact(0x02, "Zero").copy(lastHeardTimestamp = 0).heardOnAirSeconds)
        assertEquals(1_700L, contact(0x03, "Heard").copy(lastHeardTimestamp = 1_700).heardOnAirSeconds)
    }

    @Test
    fun lastHeardSortUsesPhoneClockWhenNewerThanRadioModified() {
        val radioOld = contact(0x01, "RadioOld", lastModified = 300)
        val heardNew = contact(0x02, "HeardNew", lastModified = 100).copy(lastHeardTimestamp = 400)
        assertEquals(
            listOf("HeardNew", "RadioOld"),
            filter(listOf(radioOld, heardNew), sortOrder = NodeSortOrder.LAST_HEARD).map { it.name },
        )
    }

    @Test
    fun hopsSortOrdersByHopCountWithUnknownLast() {
        val oneHop = contact(0x01, "OneHop", outPathLength = 0x01)
        val threeHops = contact(0x02, "ThreeHops", outPathLength = 0x03)
        val floodUnknown = contact(0x03, "Flood", outPathLength = CONTACT_FLOOD_PATH_SENTINEL)
        val result = filter(listOf(floodUnknown, threeHops, oneHop), sortOrder = NodeSortOrder.HOPS)
        assertEquals(listOf("OneHop", "ThreeHops", "Flood"), result.map { it.name })
    }

    @Test
    fun distanceSortFallsBackToLastHeardWithoutLocation() {
        val contacts = listOf(
            contact(0x01, "Old", lastHeardTimestamp = 100),
            contact(0x02, "New", lastHeardTimestamp = 300),
        )
        assertEquals(
            listOf("New", "Old"),
            filter(contacts, sortOrder = NodeSortOrder.DISTANCE, userLocation = null).map { it.name },
        )
    }

    @Test
    fun distanceSortPutsLocatedNodesNearestFirst() {
        val here = UserLocation(latitude = 0.0, longitude = 0.0)
        val near = contact(0x01, "Near").copy(latitude = 0.1, longitude = 0.1)
        val far = contact(0x02, "Far").copy(latitude = 5.0, longitude = 5.0)
        val noLocation = contact(0x03, "NoLocation")
        val result = filter(
            listOf(far, noLocation, near),
            sortOrder = NodeSortOrder.DISTANCE,
            userLocation = here,
        )
        assertEquals(listOf("Near", "Far", "NoLocation"), result.map { it.name })
    }

    @Test
    fun pendingRemovalMaskDropsRows() {
        val kept = contact(0x01, "Kept")
        val removed = contact(0x02, "Removed")
        val result = filter(listOf(kept, removed), pendingRemovalIds = setOf(removed.id))
        assertEquals(listOf("Kept"), result.map { it.name })
    }
}
