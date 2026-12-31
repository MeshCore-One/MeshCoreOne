package one.meshcore.remotenode

import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.UserLocation
import one.meshcore.map.LatLng
import one.meshcore.map.LineStyle
import one.meshcore.map.MapCameraRegion
import one.meshcore.map.MapFilterState
import one.meshcore.map.PinStyle
import one.meshcore.map.lineStyleForSnr
import one.meshcore.meshcore.Neighbour
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.model.ContactType
import one.meshcore.remotenode.ui.NeighborPrefixResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NeighborSnrMapBuilderTest {
    @Test
    fun exactLocatedMatchDrawsSnrLineAndBadge() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val prefix = ByteArray(6) { 0x42 }
        val contact = testContact(
            publicKey = prefix + ByteArray(26) { 0x00 },
            latitude = 37.1,
            longitude = -122.1,
        )
        val neighbor = Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = 30, snr = 9.0)

        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(neighbor),
            contacts = listOf(contact),
        )

        assertEquals(1, plot.lines.size)
        assertEquals(LineStyle.TRACE_GOOD, plot.lines[0].style)
        assertTrue(plot.points.any { it.pinStyle == PinStyle.REPEATER_RING_WHITE })
        assertTrue(plot.points.any { it.pinStyle == PinStyle.REPEATER })
        assertTrue(plot.points.any { it.pinStyle == PinStyle.BADGE })
        assertTrue(plot.points.filter { it.pinStyle != PinStyle.BADGE }.all { it.isClusterable })
        assertTrue(plot.points.filter { it.pinStyle == PinStyle.BADGE }.none { it.isClusterable })
        assertTrue(plot.unplottable.isEmpty())
        assertNotNull(plot.region)
    }

    @Test
    fun locatedNeighborAtMediumSnrDrawsTheLineFromCenterToNeighbor() {
        val centerLatitude = 37.0
        val centerLongitude = -122.0
        val neighborLatitude = 37.1
        val neighborLongitude = -122.1
        val mediumSnr = -3.0
        val session = testSession().copy(latitude = centerLatitude, longitude = centerLongitude)
        val prefix = ByteArray(EXACT_PREFIX_LENGTH) { EXACT_PREFIX_BYTE.toByte() }
        val contact = testContact(
            publicKey = prefix + ByteArray(KEY_TAIL_LENGTH),
            name = NEIGHBOR_NAME,
            latitude = neighborLatitude,
            longitude = neighborLongitude,
        )
        val neighbor =
            Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = HEARD_SECONDS_AGO, snr = mediumSnr)
        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(neighbor),
            contacts = listOf(contact),
        )

        assertEquals(1, plot.points.count { it.pinStyle == PinStyle.REPEATER_RING_WHITE })
        assertEquals(1, plot.points.count { it.pinStyle == PinStyle.REPEATER })
        assertEquals(1, plot.points.count { it.pinStyle == PinStyle.BADGE })
        assertTrue(plot.unplottable.isEmpty())
        assertEquals(NEIGHBOR_NAME, plot.points.first { it.pinStyle == PinStyle.REPEATER }.label)
        val line = plot.lines.single()
        assertEquals(lineStyleForSnr(mediumSnr), line.style)
        assertEquals(LineStyle.TRACE_MEDIUM, line.style)
        assertEquals(
            listOf(
                LatLng(centerLatitude, centerLongitude),
                LatLng(neighborLatitude, neighborLongitude),
            ),
            line.coordinates,
        )
        val region = assertNotNull(plot.region)
        assertTrue(region.covers(centerLatitude, centerLongitude))
        assertTrue(region.covers(neighborLatitude, neighborLongitude))
    }

    @Test
    fun twoLocatedNeighborsDrawARingTwoPinsTwoBadgesAndTwoLines() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val ridgePrefix = ByteArray(6) { 0x42 }
        val valleyPrefix = ByteArray(6) { 0x43 }
        val ridge = testContact(
            publicKey = ridgePrefix + ByteArray(26),
            name = "Ridge",
            latitude = 37.1,
            longitude = -122.1,
        )
        val valley = testContact(
            publicKey = valleyPrefix + ByteArray(26),
            name = "Valley",
            latitude = 37.2,
            longitude = -121.9,
        )
        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(
                Neighbour(publicKeyPrefix = ridgePrefix.toImmutableBytes(), secondsAgo = 30, snr = 9.0),
                Neighbour(publicKeyPrefix = valleyPrefix.toImmutableBytes(), secondsAgo = 30, snr = 9.0),
            ),
            contacts = listOf(ridge, valley),
        )

        assertEquals(1, plot.points.count { it.pinStyle == PinStyle.REPEATER_RING_WHITE })
        assertEquals(2, plot.points.count { it.pinStyle == PinStyle.REPEATER })
        assertEquals(2, plot.points.count { it.pinStyle == PinStyle.BADGE })
        assertEquals(2, plot.lines.size)
        assertTrue(plot.unplottable.isEmpty())
        assertEquals(
            setOf("Ridge", "Valley"),
            plot.points.filter { it.pinStyle == PinStyle.REPEATER }.map { it.label }.toSet(),
        )
        val region = assertNotNull(plot.region)
        assertTrue(region.covers(37.0, -122.0))
        assertTrue(region.covers(37.1, -122.1))
        assertTrue(region.covers(37.2, -121.9))
    }

    @Test
    fun anUnlocatedCenterDrawsTheNeighborPinWithoutARingBadgeOrLine() {
        val session = testSession().copy(latitude = 0.0, longitude = 0.0)
        val prefix = ByteArray(6) { 0x42 }
        val contact = testContact(
            publicKey = prefix + ByteArray(26),
            name = "Ridge",
            latitude = 37.1,
            longitude = -122.1,
        )
        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = 30, snr = 9.0)),
            contacts = listOf(contact),
        )

        assertEquals(0, plot.points.count { it.pinStyle == PinStyle.REPEATER_RING_WHITE })
        assertEquals(1, plot.points.count { it.pinStyle == PinStyle.REPEATER })
        assertEquals(0, plot.points.count { it.pinStyle == PinStyle.BADGE })
        assertEquals(0, plot.lines.size)
        assertTrue(plot.unplottable.isEmpty())
        assertEquals("Ridge", plot.points.first { it.pinStyle == PinStyle.REPEATER }.label)
    }

    @Test
    fun anAmbiguousNeighborIsLeftUnplottedAndListedAsAFallback() {
        val session = testSession().copy(latitude = 0.0, longitude = 0.0)
        val prefix = byteArrayOf(0xAB.toByte())
        val saved = testContact(
            publicKey = prefix + byteArrayOf(0xCD.toByte()) + ByteArray(30),
            name = "Saved",
            latitude = 37.1,
            longitude = -122.1,
        )
        val advert = DiscoveredNodeRecord(
            id = testUuid(71),
            radioID = testUuid(99),
            publicKey = prefix + byteArrayOf(0xEF.toByte()) + ByteArray(30),
            name = "Advert",
            typeRawValue = ContactType.REPEATER.raw,
            lastHeardEpochSeconds = 0,
            latitude = 38.0,
            longitude = -123.0,
        )
        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = 30, snr = 9.0)),
            contacts = listOf(saved),
            options = NeighborSnrMapBuilder.Options(
                discovered = listOf(advert),
                filter = MapFilterState(showDiscovered = true),
            ),
        )

        assertEquals(0, plot.points.count { it.pinStyle == PinStyle.REPEATER })
        assertEquals(0, plot.lines.size)
        assertEquals(1, plot.unplottable.size)
        assertEquals(NodeNameMatchKind.FALLBACK, plot.unplottable[0].matchKind)
        assertEquals(NeighborSnrMapBuilder.UnplottableReason.AMBIGUOUS, plot.unplottable[0].reason)
    }

    @Test
    fun anOutOfRangeNeighborCoordinateStaysUnplotted() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val prefix = ByteArray(6) { 0x42 }
        val heard = DiscoveredNodeRecord(
            id = testUuid(72),
            radioID = testUuid(99),
            publicKey = prefix + ByteArray(26),
            name = "Bad GPS",
            typeRawValue = ContactType.REPEATER.raw,
            lastHeardEpochSeconds = 0,
            latitude = 200.0,
            longitude = -122.1,
        )
        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = 30, snr = 9.0)),
            contacts = emptyList(),
            options = NeighborSnrMapBuilder.Options(
                discovered = listOf(heard),
                filter = MapFilterState(showDiscovered = true),
            ),
        )

        assertEquals(0, plot.points.count { it.pinStyle == PinStyle.REPEATER })
        assertEquals(0, plot.lines.size)
        assertEquals(1, plot.unplottable.size)
        assertEquals(NodeNameMatchKind.EXACT, plot.unplottable[0].matchKind)
        assertEquals("Bad GPS", plot.unplottable[0].displayName)
    }

    @Test
    fun twoUnresolvedNeighborsLeaveOnlyTheCenterPinAndListBoth() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val first = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte(), 0x00, 0x01)
        val second = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte(), 0x00, 0x02)
        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(
                Neighbour(publicKeyPrefix = first.toImmutableBytes(), secondsAgo = 30, snr = 9.0),
                Neighbour(publicKeyPrefix = second.toImmutableBytes(), secondsAgo = 30, snr = 9.0),
            ),
            contacts = emptyList(),
        )

        assertEquals(1, plot.points.size)
        assertEquals(PinStyle.REPEATER_RING_WHITE, plot.points.first().pinStyle)
        assertEquals(0, plot.lines.size)
        assertNotNull(plot.region)
        assertEquals(2, plot.unplottable.size)
    }

    @Test
    fun anUnresolvedNeighborWithNoCenterLeavesNoMapRegion() {
        val session = testSession().copy(latitude = 0.0, longitude = 0.0)
        val prefix = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte(), 0x00, 0x01)
        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = 30, snr = 9.0)),
            contacts = emptyList(),
        )

        assertTrue(plot.points.isEmpty())
        assertNull(plot.region)
        assertEquals(1, plot.unplottable.size)
    }

    @Test
    fun theSameNeighborInputsTwiceProduceEqualPointsAndLineIds() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val prefix = ByteArray(6) { 0x42 }
        val contact = testContact(
            publicKey = prefix + ByteArray(26),
            name = "Ridge",
            latitude = 37.1,
            longitude = -122.1,
        )
        val neighbor = Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = 30, snr = 9.0)
        val first = NeighborSnrMapBuilder.build(session, listOf(neighbor), contacts = listOf(contact))
        val second = NeighborSnrMapBuilder.build(session, listOf(neighbor), contacts = listOf(contact))

        assertEquals(first.points, second.points)
        assertEquals(first.lines.map { it.id }, second.lines.map { it.id })
    }

    @Test
    fun centerRepeaterAndBadgeIdsStayDistinct() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val prefix = ByteArray(6) { 0x42 }
        val contact = testContact(
            publicKey = prefix + ByteArray(26),
            name = "Ridge",
            latitude = 37.1,
            longitude = -122.1,
        )
        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = 30, snr = 9.0)),
            contacts = listOf(contact),
        )
        val center = plot.points.first { it.pinStyle == PinStyle.REPEATER_RING_WHITE }.id
        val repeater = plot.points.first { it.pinStyle == PinStyle.REPEATER }.id
        val badge = plot.points.first { it.pinStyle == PinStyle.BADGE }.id

        assertEquals(3, setOf(center, repeater, badge).size)
    }

    @Test
    fun unresolvedNeighborIsUnplottable() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val neighbor = Neighbour(publicKeyPrefix = ByteArray(6) { 0x01 }.toImmutableBytes(), secondsAgo = 10, snr = 1.0)

        val plot = NeighborSnrMapBuilder.build(session, listOf(neighbor), contacts = emptyList())

        assertEquals(1, plot.unplottable.size)
        assertEquals(NeighborSnrMapBuilder.UnplottableReason.UNRESOLVED, plot.unplottable[0].reason)
        assertEquals(NodeNameMatchKind.UNRESOLVED, plot.unplottable[0].matchKind)
        assertTrue(plot.lines.isEmpty())
    }

    @Test
    fun unresolvedNeighborIsListedUnderTheFallbackHexName() {
        val centerLatitude = 37.0
        val centerLongitude = -122.0
        val unresolvedSnr = -3.0
        val session = testSession().copy(latitude = centerLatitude, longitude = centerLongitude)
        val prefix = byteArrayOf(
            UNRESOLVED_DE.toByte(),
            UNRESOLVED_AD.toByte(),
            UNRESOLVED_BE.toByte(),
            UNRESOLVED_EF.toByte(),
            UNRESOLVED_ZERO.toByte(),
            UNRESOLVED_ONE.toByte(),
        )
        val byteCount = NeighborPrefixResolver.MIN_KEY_DISPLAY_BYTE_COUNT
        val neighbor =
            Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = HEARD_SECONDS_AGO, snr = unresolvedSnr)
        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(neighbor),
            contacts = emptyList(),
            options = NeighborSnrMapBuilder.Options(keyDisplayByteCount = byteCount),
        )

        assertEquals(0, plot.points.count { it.pinStyle == PinStyle.REPEATER })
        val listed = plot.unplottable.single()
        val expected = NeighborPrefixResolver.fallbackName(prefix, byteCount)
        assertEquals(NodeNameMatchKind.UNRESOLVED, listed.matchKind)
        assertEquals(expected, listed.displayName)
        assertEquals(byteCount * HEX_CHARS_PER_BYTE, expected.length)
    }

    @Test
    fun aSixByteCollisionPlotsTheNearestNode() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val prefix = ByteArray(6) { 0x11 }
        val far = testContact(publicKey = prefix + ByteArray(26) { 0x01 }, latitude = 40.0, longitude = -122.0)
        val near = testContact(publicKey = prefix + ByteArray(26) { 0x02 }, latitude = 37.1, longitude = -122.0)
        val neighbor = Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = 10, snr = 2.0)

        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(neighbor),
            contacts = listOf(far, near),
            options = NeighborSnrMapBuilder.Options(
                userLocation = UserLocation(latitude = 37.0, longitude = -122.0),
            ),
        )

        assertTrue(plot.unplottable.isEmpty())
        assertEquals(37.1, plot.points.first { it.pinStyle == PinStyle.REPEATER }.coordinate.latitude)
    }

    @Test
    fun aNeighborKnownOnlyFromAnAdvertIsPlottedFromItsDiscoveredRow() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val prefix = ByteArray(6) { 0x21 }
        val heard = DiscoveredNodeRecord(
            id = testUuid(70),
            radioID = testUuid(99),
            publicKey = prefix + ByteArray(26) { 0x07 },
            name = "Ridge Relay",
            typeRawValue = ContactType.REPEATER.raw,
            lastHeardEpochSeconds = 0,
            latitude = 37.3,
            longitude = -122.3,
        )
        val neighbor = Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = 10, snr = 5.0)

        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(neighbor),
            contacts = emptyList(),
            options = NeighborSnrMapBuilder.Options(
                discovered = listOf(heard),
                filter = MapFilterState(showDiscovered = true),
            ),
        )

        assertTrue(plot.unplottable.isEmpty())
        assertEquals("Ridge Relay", plot.points.first { it.pinStyle == PinStyle.REPEATER }.label)
        assertEquals(1, plot.lines.size)
    }

    @Test
    fun aResolvedNeighborWithNoCoordinateIsUnplottable() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val prefix = ByteArray(6) { 0x31 }
        val contact = testContact(publicKey = prefix + ByteArray(26) { 0x03 }, name = "No Fix")
        val neighbor = Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = 10, snr = 2.0)

        val plot = NeighborSnrMapBuilder.build(session, listOf(neighbor), contacts = listOf(contact))

        assertEquals(1, plot.unplottable.size)
        assertEquals(NeighborSnrMapBuilder.UnplottableReason.NO_LOCATION, plot.unplottable[0].reason)
        assertEquals(NodeNameMatchKind.EXACT, plot.unplottable[0].matchKind)
        assertEquals("No Fix", plot.unplottable[0].displayName)
    }

    @Test
    fun favoritesOnlyKeepsTheSessionPinAndDropsANonFavoriteNeighbor() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val favoritePrefix = ByteArray(6) { 0x42 }
        val otherPrefix = ByteArray(6) { 0x43 }
        val favorite = testContact(
            publicKey = favoritePrefix + ByteArray(26) { 0x00 },
            name = "Fav",
            latitude = 37.1,
            longitude = -122.1,
            isFavorite = true,
        )
        val other = testContact(
            publicKey = otherPrefix + ByteArray(26) { 0x00 },
            name = "Other",
            latitude = 37.2,
            longitude = -121.9,
            isFavorite = false,
        )
        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(
                Neighbour(publicKeyPrefix = favoritePrefix.toImmutableBytes(), secondsAgo = 10, snr = 4.0),
                Neighbour(publicKeyPrefix = otherPrefix.toImmutableBytes(), secondsAgo = 10, snr = 3.0),
            ),
            contacts = listOf(favorite, other),
            options = NeighborSnrMapBuilder.Options(filter = MapFilterState(favoritesOnly = true)),
        )

        assertEquals(1, plot.points.count { it.pinStyle == PinStyle.REPEATER_RING_WHITE })
        assertEquals(1, plot.points.count { it.pinStyle == PinStyle.REPEATER })
        assertTrue(plot.points.any { it.pinStyle == PinStyle.REPEATER && it.label == "Fav" })
        assertEquals(1, plot.unplottable.size)
        assertEquals(NeighborSnrMapBuilder.UnplottableReason.UNRESOLVED, plot.unplottable[0].reason)
        assertTrue(plot.unplottable[0].neighbor.publicKeyPrefix.contentEquals(otherPrefix))
    }

    @Test
    fun discoveredOffDropsADiscoveredOnlyNeighborIntoUnplottable() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val prefix = ByteArray(6) { 0x21 }
        val heard = DiscoveredNodeRecord(
            id = testUuid(70),
            radioID = testUuid(99),
            publicKey = prefix + ByteArray(26) { 0x07 },
            name = "Heard",
            typeRawValue = ContactType.REPEATER.raw,
            lastHeardEpochSeconds = 0,
            latitude = 37.1,
            longitude = -122.1,
        )
        val neighbor = Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = 10, snr = 5.0)

        val withDiscovered = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(neighbor),
            contacts = emptyList(),
            options = NeighborSnrMapBuilder.Options(
                discovered = listOf(heard),
                filter = MapFilterState(showDiscovered = true),
            ),
        )
        assertEquals(1, withDiscovered.points.count { it.pinStyle == PinStyle.REPEATER })

        val withoutDiscovered = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(neighbor),
            contacts = emptyList(),
            options = NeighborSnrMapBuilder.Options(
                discovered = listOf(heard),
                filter = MapFilterState(showDiscovered = false),
            ),
        )
        assertEquals(0, withoutDiscovered.points.count { it.pinStyle == PinStyle.REPEATER })
        assertEquals(1, withoutDiscovered.points.count { it.pinStyle == PinStyle.REPEATER_RING_WHITE })
        assertEquals(1, withoutDiscovered.unplottable.size)
    }

    @Test
    fun favoritesWithDiscoveredTrueStillDropsADiscoveredOnlyNeighbor() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val prefix = ByteArray(6) { 0x21 }
        val heard = DiscoveredNodeRecord(
            id = testUuid(70),
            radioID = testUuid(99),
            publicKey = prefix + ByteArray(26) { 0x07 },
            name = "Heard",
            typeRawValue = ContactType.REPEATER.raw,
            lastHeardEpochSeconds = 0,
            latitude = 37.1,
            longitude = -122.1,
        )
        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = 10, snr = 5.0)),
            contacts = emptyList(),
            options = NeighborSnrMapBuilder.Options(
                discovered = listOf(heard),
                filter = MapFilterState(favoritesOnly = true, showDiscovered = true),
            ),
        )

        assertEquals(1, plot.points.count { it.pinStyle == PinStyle.REPEATER_RING_WHITE })
        assertEquals(0, plot.points.count { it.pinStyle == PinStyle.REPEATER })
        assertEquals(1, plot.unplottable.size)
    }

    @Test
    fun typeGatesDoNotHideNeighborPins() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val prefix = ByteArray(6) { 0x42 }
        val contact = testContact(
            publicKey = prefix + ByteArray(26) { 0x00 },
            latitude = 37.1,
            longitude = -122.1,
        )
        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(Neighbour(publicKeyPrefix = prefix.toImmutableBytes(), secondsAgo = 30, snr = 9.0)),
            contacts = listOf(contact),
            options = NeighborSnrMapBuilder.Options(filter = MapFilterState(showRepeater = false)),
        )

        assertEquals(1, plot.points.count { it.pinStyle == PinStyle.REPEATER })
        assertTrue(plot.unplottable.isEmpty())
    }

    @Test
    fun unresolvedTitleUsesClampedKeyBytes() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val neighbor = Neighbour(
            publicKeyPrefix = byteArrayOf(
                0xDE.toByte(),
                0xAD.toByte(),
                0xBE.toByte(),
                0xEF.toByte(),
            ).toImmutableBytes(),
            secondsAgo = 10,
            snr = 1.0,
        )
        val two = NeighborSnrMapBuilder.build(
            session,
            listOf(neighbor),
            contacts = emptyList(),
            options = NeighborSnrMapBuilder.Options(keyDisplayByteCount = 2),
        )
        assertEquals("DEAD", two.unplottable.single().displayName)
        val three = NeighborSnrMapBuilder.build(
            session,
            listOf(neighbor),
            contacts = emptyList(),
            options = NeighborSnrMapBuilder.Options(keyDisplayByteCount = 3),
        )
        assertEquals("DEADBE", three.unplottable.single().displayName)
    }

    @Test
    fun collidingUnresolvedTitlesWidenToTheFullPrefix() {
        val session = testSession().copy(latitude = 37.0, longitude = -122.0)
        val first = Neighbour(
            publicKeyPrefix = byteArrayOf(
                0xDE.toByte(),
                0xAD.toByte(),
                0xBE.toByte(),
                0xEF.toByte(),
                0x00,
                0x01,
            ).toImmutableBytes(),
            secondsAgo = 10,
            snr = 1.0,
        )
        val second = Neighbour(
            publicKeyPrefix = byteArrayOf(
                0xDE.toByte(),
                0xAD.toByte(),
                0x01,
                0x02,
                0x03,
                0x04,
            ).toImmutableBytes(),
            secondsAgo = 10,
            snr = 1.0,
        )
        val distinct = Neighbour(
            publicKeyPrefix = byteArrayOf(
                0xAA.toByte(),
                0xBB.toByte(),
                0xCC.toByte(),
                0xDD.toByte(),
                0xEE.toByte(),
                0xFF.toByte(),
            ).toImmutableBytes(),
            secondsAgo = 10,
            snr = 1.0,
        )
        val plot = NeighborSnrMapBuilder.build(
            session,
            listOf(first, second, distinct),
            contacts = emptyList(),
            options = NeighborSnrMapBuilder.Options(
                keyDisplayByteCount = NeighborPrefixResolver.MIN_KEY_DISPLAY_BYTE_COUNT,
            ),
        )
        assertEquals(listOf("DEADBEEF0001", "DEAD01020304", "AABB"), plot.unplottable.map { it.displayName })
    }

    @Test
    fun excludesDistantOutlierNeighborAndKeepsRegionalWithin500Km() {
        val centerLat = 37.7749
        val centerLon = -122.4194
        val session = testSession().copy(latitude = centerLat, longitude = centerLon)
        val localPrefix = ByteArray(6) { 0x11 }
        val regionalPrefix = ByteArray(6) { 0x22 }
        val outlierPrefix = ByteArray(6) { 0x33 }
        val local = testContact(
            publicKey = localPrefix + ByteArray(26),
            name = "Local",
            latitude = 37.85,
            longitude = -122.30,
        )
        val regional = testContact(
            publicKey = regionalPrefix + ByteArray(26),
            name = "Regional",
            latitude = centerLat + 3.15,
            longitude = centerLon,
        )
        val outlier = testContact(
            publicKey = outlierPrefix + ByteArray(26),
            name = "Outlier",
            latitude = centerLat + 11.0,
            longitude = centerLon,
        )
        val neighbors = listOf(
            Neighbour(localPrefix.toImmutableBytes(), 10, 8.0),
            Neighbour(regionalPrefix.toImmutableBytes(), 20, 4.0),
            Neighbour(outlierPrefix.toImmutableBytes(), 30, -2.0),
        )

        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = neighbors,
            contacts = listOf(local, regional, outlier),
        )

        val fit = assertNotNull(plot.fit)
        assertEquals(1, fit.excludedCount)
        assertTrue(fit.region.covers(centerLat, centerLon))
        assertTrue(fit.region.covers(regional.latitude, regional.longitude))
        assertTrue(!fit.region.covers(outlier.latitude, outlier.longitude))
        assertTrue(fit.fullRegion.covers(outlier.latitude, outlier.longitude))
    }

    @Test
    fun excludes600KmNeighborUsingDirectNeighborScope() {
        val centerLat = 37.7749
        val centerLon = -122.4194
        val session = testSession().copy(latitude = centerLat, longitude = centerLon)
        val nearPrefix = ByteArray(6) { 0x11 }
        val farPrefix = ByteArray(6) { 0x22 }
        val near = testContact(
            publicKey = nearPrefix + ByteArray(26),
            name = "Near",
            latitude = 37.85,
            longitude = -122.30,
        )
        val far600Km = testContact(
            publicKey = farPrefix + ByteArray(26),
            name = "Far600",
            latitude = centerLat + 600.0 / 111.195,
            longitude = centerLon,
        )

        val plot = NeighborSnrMapBuilder.build(
            target = session,
            neighbors = listOf(
                Neighbour(nearPrefix.toImmutableBytes(), 10, 5.0),
                Neighbour(farPrefix.toImmutableBytes(), 20, 1.0),
            ),
            contacts = listOf(near, far600Km),
        )

        val fit = assertNotNull(plot.fit)
        assertEquals(1, fit.excludedCount)
        assertTrue(!fit.region.covers(far600Km.latitude, far600Km.longitude))
    }
}

private const val EXACT_PREFIX_LENGTH = 6
private const val EXACT_PREFIX_BYTE = 0x42
private const val KEY_TAIL_LENGTH = 26
private const val HEARD_SECONDS_AGO = 0L
private const val NEIGHBOR_NAME = "Ridge"
private const val UNRESOLVED_DE = 0xDE
private const val UNRESOLVED_AD = 0xAD
private const val UNRESOLVED_BE = 0xBE
private const val UNRESOLVED_EF = 0xEF
private const val UNRESOLVED_ZERO = 0
private const val UNRESOLVED_ONE = 1
private const val HEX_CHARS_PER_BYTE = 2

private fun MapCameraRegion.covers(latitude: Double, longitude: Double): Boolean {
    val latOk = latitude >= center.latitude - spanLatDeg / 2 && latitude <= center.latitude + spanLatDeg / 2
    val lonOk = longitude >= center.longitude - spanLonDeg / 2 && longitude <= center.longitude + spanLonDeg / 2
    return latOk && lonOk
}
