package one.meshcore.trace

import one.meshcore.backup.ContactDto
import one.meshcore.map.LatLng
import one.meshcore.map.LineStyle
import one.meshcore.map.MapFilterHost
import one.meshcore.map.MapFilterState
import one.meshcore.map.PinStyle
import one.meshcore.map.lineStyleForSnr
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toLowercaseHex
import one.meshcore.model.toUppercaseHex
import one.meshcore.pathedit.DiscoveredNode
import one.meshcore.pathedit.PathHop
import one.meshcore.testing.testContactDto
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TraceComparisonTest {
    @Test
    fun comparisonReportsSlowerRun() {
        val c = rttComparison(currentMs = 150, previousMs = 100)
        assertEquals(50, c.diffMs)
        assertEquals(50.0, c.percentChange)
        assertEquals(RttTrend.INCREASED, c.trend)
    }

    @Test
    fun comparisonReportsFasterRun() {
        val c = rttComparison(currentMs = 80, previousMs = 100)
        assertEquals(-20, c.diffMs)
        assertEquals(-20.0, c.percentChange)
        assertEquals(RttTrend.DECREASED, c.trend)
    }

    @Test
    fun comparisonHandlesZeroPreviousAndEqualRuns() {
        assertEquals(0.0, rttComparison(currentMs = 100, previousMs = 0).percentChange)
        assertEquals(RttTrend.UNCHANGED, rttComparison(currentMs = 100, previousMs = 100).trend)
    }

    @Test
    fun sparklineInvertsYAndSpansTheWidth() {
        val points = sparklinePoints(values = listOf(0, 5, 10), width = 100.0, height = 50.0)
        assertEquals(3, points.size)
        assertEquals(0.0, points.first().x)
        assertEquals(100.0, points.last().x)
        assertEquals(50.0, points.first().y)
        assertEquals(0.0, points.last().y)
        assertEquals(25.0, points[1].y)
    }

    @Test
    fun sparklineDrawsFlatLineForConstantValues() {
        val points = sparklinePoints(values = listOf(7, 7, 7), width = 60.0, height = 20.0)
        assertTrue(points.all { it.y == 10.0 })
    }

    @Test
    fun sparklineDrawsFullWidthMidLineWhenEmpty() {
        val points = sparklinePoints(values = emptyList(), width = 50.0, height = 16.0)
        assertEquals(listOf(SparklinePoint(0.0, 8.0), SparklinePoint(50.0, 8.0)), points)
    }

    @Test
    fun sparklineDrawsFullWidthMidLineForOneSample() {
        val points = sparklinePoints(values = listOf(7), width = 60.0, height = 20.0)
        assertEquals(listOf(SparklinePoint(0.0, 10.0), SparklinePoint(60.0, 10.0)), points)
    }

    @Test
    fun sparklineLockedDomainKeepsASingleSampleOnTheScale() {
        val points = sparklinePoints(
            values = listOf(-100),
            width = 10.0,
            height = 70.0,
            yMin = -130.0,
            yMax = -60.0,
        )
        assertEquals(1, points.size)
        assertEquals(0.0, points.single().x)
        assertEquals(40.0, points.single().y)
    }

    @Test
    fun sparklineFromDoublesPreservesOrderAndYInvert() {
        val points = sparklinePointsFromDoubles(listOf(0.0, 2.5, 5.0), width = 100.0, height = 40.0)
        assertEquals(3, points.size)
        assertEquals(0.0, points.first().x)
        assertEquals(100.0, points.last().x)
        assertEquals(40.0, points.first().y)
        assertEquals(0.0, points.last().y)
    }

    @Test
    fun sparklineFixedDomainPlacesNoiseFloorOnTheIosScale() {
        val points = sparklinePoints(
            values = listOf(-130, -95, -60),
            width = 70.0,
            height = 70.0,
            yMin = -130.0,
            yMax = -60.0,
        )
        assertEquals(70.0, points.first().y)
        assertEquals(0.0, points.last().y)
        assertEquals(35.0, points[1].y)
        val quiet = sparklinePoints(
            values = listOf(-100, -100),
            width = 10.0,
            height = 70.0,
            yMin = -130.0,
            yMax = -60.0,
        )
        assertEquals(40.0, quiet.first().y, "a flat −100 dBm must not autoscale to mid-line")
    }
}

class TraceHopLocationTest {
    @Test
    fun hopWithARealLatitudeAndLongitudeHasALocation() {
        val hop = TraceHop(
            hashBytes = byteArrayOf(HASH_BYTE),
            resolvedName = TOWER_NAME,
            snr = TOWER_SNR,
            isStartNode = false,
            isEndNode = false,
            latitude = TOWER_LATITUDE,
            longitude = TOWER_LONGITUDE,
        )

        assertTrue(hop.hasLocation)
    }

    @Test
    fun hopAtZeroLatitudeAndLongitudeHasNoLocation() {
        val hop = TraceHop(
            hashBytes = byteArrayOf(HASH_BYTE),
            resolvedName = TOWER_NAME,
            snr = TOWER_SNR,
            isStartNode = false,
            isEndNode = false,
            latitude = ZERO_COORDINATE,
            longitude = ZERO_COORDINATE,
        )

        assertFalse(hop.hasLocation)
    }

    @Test
    fun hopWithNoLatitudeAndNoLongitudeHasNoLocation() {
        val hop = TraceHop(
            hashBytes = byteArrayOf(HASH_BYTE),
            resolvedName = TOWER_NAME,
            snr = TOWER_SNR,
            isStartNode = false,
            isEndNode = false,
            latitude = null,
            longitude = null,
        )

        assertFalse(hop.hasLocation)
    }

    @Test
    fun hopAtLatitudeFortyFiveAndLongitudeZeroHasALocation() {
        val hop = TraceHop(
            hashBytes = byteArrayOf(HASH_BYTE),
            resolvedName = TOWER_NAME,
            snr = TOWER_SNR,
            isStartNode = false,
            isEndNode = false,
            latitude = LATITUDE_ONLY,
            longitude = ZERO_COORDINATE,
        )

        assertTrue(hop.hasLocation)
    }

    @Test
    fun hopAtLatitudeZeroAndLongitudeMinusOneTwentyTwoHasALocation() {
        val hop = TraceHop(
            hashBytes = byteArrayOf(HASH_BYTE),
            resolvedName = TOWER_NAME,
            snr = TOWER_SNR,
            isStartNode = false,
            isEndNode = false,
            latitude = ZERO_COORDINATE,
            longitude = LONGITUDE_ONLY,
        )

        assertTrue(hop.hasLocation)
    }

    private companion object {
        const val HASH_BYTE: Byte = 0x3F
        const val TOWER_NAME = "Tower"
        const val TOWER_SNR = 5.0
        const val TOWER_LATITUDE = 37.7749
        const val TOWER_LONGITUDE = -122.4194
        const val ZERO_COORDINATE = 0.0
        const val LATITUDE_ONLY = 45.0
        const val LONGITUDE_ONLY = -122.0
    }
}

class TracePathCodecTest {
    private fun hop(vararg bytes: Int) = PathHop(hashBytes = bytes.map { it.toByte() }.toByteArray())

    @Test
    fun autoReturnMirrorsPathDroppingTurnaroundHop() {
        val outbound = listOf(hop(0xA), hop(0xB), hop(0xC))
        val full = buildFullPathBytes(outbound, autoReturnPath = true)
        assertEquals(listOf(0xA, 0xB, 0xC, 0xB, 0xA), full.map { it.toInt() and 0xFF })
    }

    @Test
    fun withoutAutoReturnKeepsOutboundOnly() {
        val outbound = listOf(hop(0xA), hop(0xB), hop(0xC))
        val full = buildFullPathBytes(outbound, autoReturnPath = false)
        assertEquals(listOf(0xA, 0xB, 0xC), full.map { it.toInt() and 0xFF })
    }

    @Test
    fun emptyOutboundYieldsEmptyBuffer() {
        assertEquals(0, buildFullPathBytes(emptyList(), autoReturnPath = true).size)
    }

    @Test
    fun chunkedHexPathGroupsByHashSize() {
        val bytes = byteArrayOf(0x31, 0xA7.toByte(), 0x4F, 0x09)
        assertEquals("31A7,4F09", chunkedHexPath(bytes, hashSize = 2))
        assertEquals("31,A7,4F,09", chunkedHexPath(bytes, hashSize = 1))
        assertEquals("31A74F09", chunkedHexPath(bytes, hashSize = 4))
    }

    @Test
    fun savedPathLoadKeepsALoopThatIsNotAMirror() {
        val loaded = savedPathLoad(byteArrayOf(0x0A, 0x0B, 0x0C, 0x0A), hashSize = 1, isAutoReturn = false)
        assertEquals(false, loaded.autoReturn)
        assertEquals(4, loaded.outbound.size)
        assertContentEquals(byteArrayOf(0x0C), loaded.outbound[2])
        assertContentEquals(byteArrayOf(0x0A), loaded.outbound[3])
    }

    @Test
    fun savedPathLoadRestoresTheOutboundHalfOfAPalindrome() {
        val loaded = savedPathLoad(byteArrayOf(0x0A, 0x0B, 0x0A), hashSize = 1, isAutoReturn = true)
        assertEquals(true, loaded.autoReturn)
        assertEquals(2, loaded.outbound.size)
        assertContentEquals(byteArrayOf(0x0A), loaded.outbound[0])
        assertContentEquals(byteArrayOf(0x0B), loaded.outbound[1])
    }

    @Test
    fun savedPathLoadLeavesTheToggleUnsetWhenThePathIsEmpty() {
        assertNull(savedPathLoad(ByteArray(0), hashSize = 1, isAutoReturn = false).autoReturn)
        assertNull(savedPathLoad(byteArrayOf(0x0A), hashSize = 0, isAutoReturn = true).autoReturn)
    }

    @Test
    fun outboundReconstructionRoundTripsThroughSavedFullPath() {
        val outbound = listOf(hop(0x31, 0xA7), hop(0x4F, 0x09), hop(0x11, 0x22))
        val full = buildFullPathBytes(outbound, autoReturnPath = true)
        val slices = savedPathLoad(full, hashSize = 2, isAutoReturn = true).outbound
        assertEquals(outbound.size, slices.size)
        slices.forEachIndexed { index, slice ->
            assertTrue(slice.contentEquals(outbound[index].hashBytes))
        }
    }
}

class TracePathMapInteractionTest {
    private val alpha = repeater(1, "Alpha")
    private val bravo = repeater(2, "Bravo")
    private val charlie = repeater(3, "Charlie")
    private val repeaters = listOf(alpha, bravo, charlie)

    private fun hopFor(contact: ContactDto): PathHop =
        PathHop(hashBytes = contact.publicKey.copyOf(1), publicKey = contact.publicKey, resolvedName = contact.name)

    @Test
    fun pathStateMarksHopsInOrderWithOneBasedIndex() {
        val hops = listOf(hopFor(alpha), hopFor(bravo))
        val state = TracePathHopSelection.pathState(hops, repeaters)

        assertEquals(RepeaterPathInfo(inPath = true, hopIndex = 1, isLastHop = false), state[alpha.id])
        assertEquals(RepeaterPathInfo(inPath = true, hopIndex = 2, isLastHop = true), state[bravo.id])
        assertEquals(RepeaterPathInfo(inPath = false, hopIndex = null, isLastHop = false), state[charlie.id])
    }

    @Test
    fun pathStateIsEmptyMembershipWhenNoHops() {
        val state = TracePathHopSelection.pathState(emptyList(), repeaters)
        assertTrue(state.values.all { !it.inPath })
    }

    @Test
    fun pathStateIgnoresHopsWithoutAResolvedPublicKey() {
        val unresolved = PathHop(hashBytes = byteArrayOf(0x99.toByte()))
        val state = TracePathHopSelection.pathState(listOf(unresolved), repeaters)
        assertTrue(state.values.all { !it.inPath })
    }

    @Test
    fun tappingAnAbsentRepeaterAppendsIt() {
        val hops = listOf(hopFor(alpha))
        val state = TracePathHopSelection.pathState(hops, repeaters)

        assertEquals(RepeaterTapOutcome.ADDED, TracePathHopSelection.handleTap(bravo, state))
    }

    @Test
    fun tappingTheLastHopRemovesOnlyIt() {
        val hops = listOf(hopFor(alpha), hopFor(bravo))
        val state = TracePathHopSelection.pathState(hops, repeaters)

        assertEquals(RepeaterTapOutcome.REMOVED, TracePathHopSelection.handleTap(bravo, state))
    }

    @Test
    fun tappingAMiddleHopIsRejected() {
        val hops = listOf(hopFor(alpha), hopFor(bravo), hopFor(charlie))
        val state = TracePathHopSelection.pathState(hops, repeaters)

        assertEquals(RepeaterTapOutcome.REJECTED_MIDDLE_HOP, TracePathHopSelection.handleTap(alpha, state))
    }

    @Test
    fun pointsRingTheRepeatersCurrentlyInPath() {
        val hops = listOf(hopFor(alpha))
        val state = TracePathHopSelection.pathState(hops, repeaters)
        val points = TracePathCandidateMapBuilder.points(repeaters, state, showLabels = true)

        val alphaPoint = points.first { it.id == alpha.id.value }
        val bravoPoint = points.first { it.id == bravo.id.value }
        assertEquals(PinStyle.REPEATER_RING_WHITE, alphaPoint.pinStyle)
        assertEquals(1, alphaPoint.hopIndex)
        assertEquals(PinStyle.REPEATER, bravoPoint.pinStyle)
        assertNull(bravoPoint.hopIndex)
        assertTrue(points.all { it.isClusterable })
    }

    @Test
    fun orderedHopCoordinatesFollowPathOrderNotRepeaterListOrder() {
        val hops = listOf(hopFor(bravo), hopFor(alpha))
        val coordinates = TracePathCandidateMapBuilder.orderedHopCoordinates(hops, repeaters)
        assertEquals(listOf(bravo.latitude, alpha.latitude), coordinates.map { it.latitude })
    }

    @Test
    fun orderedHopCoordinatesStartsFromTheUserLocation() {
        val hops = listOf(hopFor(alpha))
        val start = LatLng(36.5, -122.5)
        val coordinates = TracePathCandidateMapBuilder.orderedHopCoordinates(hops, repeaters, start = start)
        assertEquals(listOf(36.5, alpha.latitude), coordinates.map { it.latitude })
        val lines = TracePathCandidateMapBuilder.lines(coordinates)
        assertEquals(1, lines.size)
        assertEquals(36.5, lines[0].coordinates[0].latitude)
        assertEquals(alpha.latitude, lines[0].coordinates[1].latitude)
    }

    @Test
    fun linesConnectConsecutiveCoordinatesOnly() {
        val coordinates = TracePathCandidateMapBuilder.orderedHopCoordinates(
            listOf(hopFor(alpha), hopFor(bravo), hopFor(charlie)),
            repeaters,
        )
        val lines = TracePathCandidateMapBuilder.lines(coordinates)
        assertEquals(2, lines.size)
        assertEquals(listOf(alpha.latitude, bravo.latitude), lines[0].coordinates.map { it.latitude })
        assertEquals(listOf(bravo.latitude, charlie.latitude), lines[1].coordinates.map { it.latitude })
    }

    @Test
    fun gpsLessIntermediateHopDrawsUntracedChordWithoutShiftingSnr() {
        val startCoord = LatLng(36.5, -122.5)
        val noGpsBravo = bravo.copy(latitude = 0.0, longitude = 0.0)
        val result = TraceResult(
            hops = listOf(
                TraceHop(
                    hashBytes = null,
                    resolvedName = "Me",
                    snr = 0.0,
                    isStartNode = true,
                    isEndNode = false,
                    latitude = startCoord.latitude,
                    longitude = startCoord.longitude,
                ),
                TraceHop(
                    hashBytes = alpha.publicKey.copyOf(1),
                    resolvedName = "Alpha",
                    snr = 8.0,
                    isStartNode = false,
                    isEndNode = false,
                    latitude = alpha.latitude,
                    longitude = alpha.longitude,
                ),
                TraceHop(
                    hashBytes = noGpsBravo.publicKey.copyOf(1),
                    resolvedName = "Bravo",
                    snr = 4.0,
                    isStartNode = false,
                    isEndNode = false,
                    latitude = null,
                    longitude = null,
                ),
                TraceHop(
                    hashBytes = charlie.publicKey.copyOf(1),
                    resolvedName = "Charlie",
                    snr = -3.0,
                    isStartNode = false,
                    isEndNode = false,
                    latitude = charlie.latitude,
                    longitude = charlie.longitude,
                ),
                TraceHop(
                    hashBytes = null,
                    resolvedName = "Me",
                    snr = 2.0,
                    isStartNode = false,
                    isEndNode = true,
                    latitude = startCoord.latitude,
                    longitude = startCoord.longitude,
                ),
            ),
            durationMs = 240,
            success = true,
            errorMessage = null,
            tracedPathBytes = byteArrayOf(1, 2, 3),
            hashSize = 1,
        )

        assertEquals(4.0, result.hops[2].snr)

        val plot = TracePathMapBuilder.buildFromResult(result)
        assertEquals(listOf("trace-seg-0-1", "trace-seg-1-3", "trace-seg-3-4"), plot.lines.map { it.id })
        assertEquals(lineStyleForSnr(8.0), plot.lines[0].style)
        assertEquals(LineStyle.TRACE_UNTRACED, plot.lines[1].style)
        assertNull(plot.lines[1].pathIndex)
        assertEquals(lineStyleForSnr(2.0), plot.lines[2].style)

        val badgeIds = plot.points.filter { it.pinStyle == PinStyle.BADGE }.map { it.id }
        assertEquals(listOf("trace-badge-1", "trace-badge-4"), badgeIds)

        val indexed = TracePathCandidateMapBuilder.indexedHopCoordinates(
            hops = listOf(hopFor(alpha), hopFor(noGpsBravo), hopFor(charlie)),
            repeaters = listOf(alpha, noGpsBravo, charlie),
            start = startCoord,
        )
        val candidateLines = TracePathCandidateMapBuilder.indexedLines(indexed)
        val styled = TracePathMapBuilder.applyResultStyles(candidateLines, result)
        assertEquals(2, styled.lines.size)
        assertEquals(lineStyleForSnr(8.0), styled.lines[0].style)
        assertEquals(LineStyle.TRACE_UNTRACED, styled.lines[1].style)
        assertNull(styled.lines[1].pathIndex)
        assertEquals(listOf("trace-badge-1"), styled.points.map { it.id })
    }

    private fun repeater(seed: Byte, name: String): ContactDto = testContactDto(
        id = Uuid.normalized("A0000000-0000-0000-0000-00000000000$seed"),
        radioID = Uuid.normalized("B0000000-0000-0000-0000-000000000001"),
        publicKey = ByteArray(32) { seed },
        name = name,
        typeRawValue = ContactType.REPEATER.raw,
        latitude = 37.0 + seed,
        longitude = -122.0 - seed,
    )
}

class TracePathMapPinFilterTest {
    @Test
    fun defaultSeedTurnsDiscoveredOn() {
        assertTrue(MapFilterState.seed(MapFilterHost.TRACE_PATH).showDiscovered)
        assertTrue(MapFilterState.seed(MapFilterHost.TRACE_PATH).effectiveShowDiscovered)
    }

    @Test
    fun favoritesHidesNonFavoriteCandidatesButKeepsPathMembers() {
        val favorite = contact(seed = 0x11, isFavorite = true)
        val pathMember = contact(seed = 0x12, isFavorite = false)
        val other = contact(seed = 0x13, isFavorite = false)
        val filter = MapFilterState.seed(MapFilterHost.TRACE_PATH).setFavoritesOnly(true)

        val visible = TracePathMapPinFilter.visibleContacts(
            candidates = listOf(favorite, pathMember, other),
            pathMemberIds = setOf(pathMember.id),
            filter = filter,
        )
        assertEquals(setOf(favorite.id, pathMember.id), visible.map { it.id }.toSet())
    }

    @Test
    fun discoveredOnAddsLocatedRepeaterPinsDedupedAgainstContacts() {
        val contactKey = ByteArray(32) { 0x44 }
        val contact = contact(seed = 0x44, publicKey = contactKey)
        val discoveredDup = discovered(seed = 0x44, publicKey = contactKey)
        val discoveredNew = discovered(seed = 0x55)
        val chatDiscovered = discovered(seed = 0x66, isRepeater = false)
        val filter = MapFilterState.seed(MapFilterHost.TRACE_PATH)

        val visible = TracePathMapPinFilter.visibleDiscovered(
            discovered = listOf(discoveredDup, discoveredNew, chatDiscovered),
            contactKeys = setOf(contact.publicKey.toUppercaseHex()),
            pathMemberIds = emptySet(),
            filter = filter,
        )
        assertEquals(setOf(discoveredNew.id), visible.map { it.id }.toSet())
    }

    @Test
    fun discoveredOffHidesCandidatesButKeepsPathMembers() {
        val pathMember = discovered(seed = 0x21)
        val other = discovered(seed = 0x77)
        val filter = MapFilterState.seed(MapFilterHost.TRACE_PATH).setShowDiscovered(false)

        val visible = TracePathMapPinFilter.visibleDiscovered(
            discovered = listOf(pathMember, other),
            contactKeys = emptySet(),
            pathMemberIds = setOf(pathMember.id),
            filter = filter,
        )
        assertEquals(listOf(pathMember.id), visible.map { it.id })
    }

    @Test
    fun filterApplyShowsDiscoveredPinThenHidesIt() {
        val node = discovered(seed = 0x22)
        val nodes = listOf(node)

        fun pins(filter: MapFilterState) = run {
            val pathState = TracePathHopSelection.pathState(emptyList(), emptyList(), nodes)
            val visible = TracePathMapPinFilter.visibleDiscovered(
                discovered = nodes,
                contactKeys = emptySet(),
                pathMemberIds = emptySet(),
                filter = filter,
            )
            TracePathCandidateMapBuilder.points(emptyList(), pathState, showLabels = true) +
                TracePathCandidateMapBuilder.discoveredPoints(visible, pathState, showLabels = true)
        }

        val shown = pins(MapFilterState.seed(MapFilterHost.TRACE_PATH))
        val pin = shown.single { it.id == node.id.value }
        assertEquals(node.location, pin.coordinate)

        val hiddenFilter = MapFilterState.seed(MapFilterHost.TRACE_PATH).setShowDiscovered(false)
        assertFalse(hiddenFilter.effectiveShowDiscovered)
        val hidden = pins(hiddenFilter)
        assertFalse(hidden.any { it.id == node.id.value })
    }

    @Test
    fun favoritesKeepsDiscoveredPathMembersOnly() {
        val filter = MapFilterState(showDiscovered = true).setFavoritesOnly(true)
        assertTrue(filter.showDiscovered)
        assertFalse(filter.effectiveShowDiscovered)
        val pathMember = discovered(seed = 0x31)
        val other = discovered(seed = 0x88)

        val visible = TracePathMapPinFilter.visibleDiscovered(
            discovered = listOf(pathMember, other),
            contactKeys = emptySet(),
            pathMemberIds = setOf(pathMember.id),
            filter = filter,
        )
        assertEquals(listOf(pathMember.id), visible.map { it.id })
    }

    @Test
    fun invalidFixDiscoveredIsNotPlotted() {
        val bad = discovered(seed = 0x41, latitude = 999.0, longitude = -122.0)
        val visible = TracePathMapPinFilter.visibleDiscovered(
            discovered = listOf(bad),
            contactKeys = emptySet(),
            pathMemberIds = emptySet(),
            filter = MapFilterState.seed(MapFilterHost.TRACE_PATH),
        )
        assertTrue(visible.isEmpty())
    }

    @Test
    fun pathMemberIdsMatchExactPublicKeys() {
        val contact = contact(seed = 0x51)
        val node = discovered(seed = 0x52)
        val hops = listOf(
            PathHop(
                hashBytes = contact.publicKey.copyOf(1),
                publicKey = contact.publicKey,
                resolvedName = contact.name,
            ),
            PathHop(hashBytes = node.publicKey.copyOf(1), publicKey = node.publicKey, resolvedName = node.name),
        )
        val ids = TracePathMapPinFilter.pathMemberIds(hops, listOf(contact), listOf(node))
        assertEquals(setOf(contact.id, node.id), ids)
    }

    private fun contact(
        seed: Int,
        isFavorite: Boolean = false,
        publicKey: ByteArray = ByteArray(32) { seed.toByte() },
    ): ContactDto = testContactDto(
        id = Uuid.normalized("A0000000-0000-0000-0000-0000000000${byteArrayOf(seed.toByte()).toLowercaseHex()}"),
        radioID = Uuid.normalized("B0000000-0000-0000-0000-000000000001"),
        publicKey = publicKey,
        name = "Node",
        typeRawValue = ContactType.REPEATER.raw,
        latitude = 37.0,
        longitude = -122.0,
        isFavorite = isFavorite,
    )

    private fun discovered(
        seed: Int,
        publicKey: ByteArray = ByteArray(32) { seed.toByte() },
        isRepeater: Boolean = true,
        latitude: Double = 38.0,
        longitude: Double = -122.0,
    ): DiscoveredNode = DiscoveredNode(
        id = Uuid.normalized("C0000000-0000-0000-0000-0000000000${byteArrayOf(seed.toByte()).toLowercaseHex()}"),
        publicKey = publicKey,
        name = "Discovered",
        isRepeater = isRepeater,
        location = LatLng(latitude, longitude),
    )
}
