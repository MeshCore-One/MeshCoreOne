package one.meshcore.tools.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import one.meshcore.contact.hasLocation
import one.meshcore.map.LatLng
import one.meshcore.map.MapFilterHost
import one.meshcore.map.MapFilterState
import one.meshcore.map.MapPoint
import one.meshcore.map.PinStyle
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.pathedit.DiscoveredNode
import one.meshcore.pathedit.PathHop
import one.meshcore.pathedit.PickerNode
import one.meshcore.testing.testContactDto
import one.meshcore.trace.RepeaterPathInfo
import one.meshcore.trace.TracePathBuilder
import one.meshcore.trace.TracePathCandidateMapBuilder
import one.meshcore.trace.TracePathHopSelection
import one.meshcore.trace.TracePathMapPinFilter
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TracePathMapTapTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun contactTapAddsOneHopThenRemovesIt() = runTest {
        val contact = repeaterContact()
        val node = discoveredRepeater()
        val builder = TracePathBuilder(
            scope = backgroundScope,
            dependencies = TracePathBuilder.Dependencies(
                contactService = { null },
                radioId = { null },
            ),
        )
        var appendedContact = false
        var appendedDiscovered = false
        var removed = false
        var rejected = false

        fun tap(pathState: Map<Uuid, RepeaterPathInfo>) {
            applyTracePathMapTap(
                TracePathMapTap(
                    id = contact.id.value,
                    isRunning = false,
                    contacts = listOf(contact),
                    discovered = listOf(node),
                    pathState = pathState,
                    onAppendContact = { appended ->
                        appendedContact = true
                        builder.appendHop(PickerNode.Contact(appended))
                    },
                    onAppendDiscovered = { appendedDiscovered = true },
                    onRemoveLast = {
                        removed = true
                        builder.removeHop(builder.outboundPath.lastIndex)
                    },
                    onRejected = { rejected = true },
                    onApplied = {},
                ),
            )
        }

        tap(TracePathHopSelection.pathState(emptyList(), listOf(contact), listOf(node)))

        assertTrue(appendedContact)
        assertFalse(appendedDiscovered)
        assertFalse(removed)
        assertFalse(rejected)
        assertEquals(1, builder.outboundPath.size)
        assertContentEquals(contact.publicKey, builder.outboundPath.single().publicKey)
        val added = TracePathHopSelection.pathState(builder.outboundPath, listOf(contact), listOf(node))
        assertEquals(true, added[contact.id]?.inPath)
        assertEquals(true, added[contact.id]?.isLastHop)
        assertNull(added[node.id])

        appendedContact = false
        tap(added)

        assertFalse(appendedContact)
        assertFalse(appendedDiscovered)
        assertTrue(removed)
        assertFalse(rejected)
        assertTrue(builder.outboundPath.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun favoritesTapIgnoresNonFavoriteAndAddsFavorite() = runTest {
        val nonFavorite = repeaterContact(id = NON_FAVORITE_ID, key = NON_FAVORITE_KEY, favorite = false)
        val favorite = repeaterContact(id = FAVORITE_ID, key = FAVORITE_KEY, favorite = true)
        val located = listOf(nonFavorite, favorite).filter { it.hasLocation }
        val filter = MapFilterState.seed(MapFilterHost.TRACE_PATH).setFavoritesOnly(true)
        val visible = TracePathMapPinFilter.visibleContacts(
            candidates = located,
            pathMemberIds = TracePathMapPinFilter.pathMemberIds(emptyList(), located, emptyList()),
            filter = filter,
        )
        val builder = TracePathBuilder(
            scope = backgroundScope,
            dependencies = TracePathBuilder.Dependencies(
                contactService = { null },
                radioId = { null },
            ),
        )
        var appendedContact = false
        var appendedDiscovered = false
        var removed = false
        var rejected = false

        fun tap(id: Uuid) {
            applyTracePathMapTap(
                TracePathMapTap(
                    id = id.value,
                    isRunning = false,
                    contacts = visible,
                    discovered = emptyList(),
                    pathState = TracePathHopSelection.pathState(builder.outboundPath, visible),
                    onAppendContact = { appended ->
                        appendedContact = true
                        builder.appendHop(PickerNode.Contact(appended))
                    },
                    onAppendDiscovered = { appendedDiscovered = true },
                    onRemoveLast = { removed = true },
                    onRejected = { rejected = true },
                    onApplied = {},
                ),
            )
        }

        tap(nonFavorite.id)

        assertFalse(appendedContact)
        assertFalse(appendedDiscovered)
        assertFalse(removed)
        assertFalse(rejected)
        assertTrue(builder.outboundPath.isEmpty())

        tap(favorite.id)

        assertTrue(appendedContact)
        assertFalse(appendedDiscovered)
        assertFalse(removed)
        assertFalse(rejected)
        assertEquals(1, builder.outboundPath.size)
        assertContentEquals(favorite.publicKey, builder.outboundPath.single().publicKey)
    }

    @Test
    fun unlocatedKnownKeyDoesNotBindPrefixCollision() {
        val sharedPrefix = SHARED_PREFIX.toByte()
        val unlocatedKey = ByteArray(PUBLIC_KEY_LENGTH) { UNLOCATED_FILL.toByte() }.also { it[0] = sharedPrefix }
        val collisionKey = ByteArray(PUBLIC_KEY_LENGTH) { COLLISION_FILL.toByte() }.also { it[0] = sharedPrefix }
        assertEquals(unlocatedKey[0], collisionKey[0])
        assertFalse(unlocatedKey.contentEquals(collisionKey))
        val unlocated = repeaterContact(
            id = UNLOCATED_ID,
            name = "Unlocated",
            latitude = 0.0,
            longitude = 0.0,
            publicKey = unlocatedKey,
        )
        val collision = repeaterContact(id = COLLISION_ID, name = "Located", publicKey = collisionKey)
        val located = listOf(unlocated, collision).filter { it.hasLocation }
        val hop = PathHop(
            hashBytes = byteArrayOf(sharedPrefix),
            publicKey = unlocatedKey,
            resolvedName = unlocated.name,
        )
        val pathState = TracePathHopSelection.pathState(listOf(hop), located)
        val coordinates = TracePathCandidateMapBuilder.orderedHopCoordinates(listOf(hop), located)
        val lines = TracePathCandidateMapBuilder.lines(coordinates)

        assertEquals(listOf(collision.id), located.map { it.id })
        assertNotEquals(true, pathState[unlocated.id]?.inPath)
        assertNotEquals(true, pathState[collision.id]?.inPath)
        assertTrue(coordinates.isEmpty())
        assertTrue(lines.isEmpty())
    }

    @Test
    fun exactDiscoveredKeyBeatsContactPrefix() {
        val sharedPrefix = EXACT_SHARED_PREFIX.toByte()
        val contactKey = ByteArray(PUBLIC_KEY_LENGTH) { EXACT_CONTACT_FILL.toByte() }
        contactKey[0] = sharedPrefix
        val discoveredKey = ByteArray(PUBLIC_KEY_LENGTH) { EXACT_DISCOVERED_FILL.toByte() }
        discoveredKey[0] = sharedPrefix
        assertEquals(contactKey[0], discoveredKey[0])
        assertFalse(contactKey.contentEquals(discoveredKey))
        val contact = repeaterContact(id = EXACT_CONTACT_ID, publicKey = contactKey)
        val node = discoveredRepeater(
            id = EXACT_DISCOVERED_ID,
            latitude = EXACT_DISCOVERED_LATITUDE,
            longitude = EXACT_DISCOVERED_LONGITUDE,
            publicKey = discoveredKey,
        )
        val located = listOf(contact).filter { it.hasLocation }
        val discovered = listOf(node)
        val hop = PathHop(
            hashBytes = byteArrayOf(sharedPrefix),
            publicKey = discoveredKey,
            resolvedName = node.name,
        )
        val hops = listOf(hop)
        val filter = MapFilterState.seed(MapFilterHost.TRACE_PATH)
        val pathState = TracePathHopSelection.pathState(hops, located, discovered)
        val visible = TracePathMapPinFilter.visibleDiscovered(
            discovered = discovered,
            contactKeys = located.map { it.publicKey.toUppercaseHex() }.toSet(),
            pathMemberIds = TracePathMapPinFilter.pathMemberIds(hops, located, discovered),
            filter = filter,
        )
        val points = TracePathCandidateMapBuilder.points(located, pathState, showLabels = true) +
            TracePathCandidateMapBuilder.discoveredPoints(visible, pathState, showLabels = true)
        val user = LatLng(USER_LATITUDE, USER_LONGITUDE)
        val lines = TracePathCandidateMapBuilder.lines(
            TracePathCandidateMapBuilder.orderedHopCoordinates(hops, located, discovered, start = user),
        )
        val nodeLatitude = assertNotNull(node.location).latitude

        assertEquals(true, pathState[node.id]?.inPath)
        assertNotEquals(true, pathState[contact.id]?.inPath)
        assertTrue(points.any { it.id == node.id.value && it.hopIndex == 1 })
        assertTrue(lines.isNotEmpty())
        assertEquals(2, lines[0].coordinates.size)
        assertTrue(abs(lines[0].coordinates[1].latitude - nodeLatitude) < LINE_LATITUDE_TOLERANCE)
    }

    @Test
    fun hashOnlyPrefixBindsTheContact() {
        val sharedPrefix = HASH_ONLY_PREFIX.toByte()
        val contactKey = ByteArray(PUBLIC_KEY_LENGTH) { HASH_ONLY_CONTACT_FILL.toByte() }
        contactKey[0] = sharedPrefix
        val discoveredKey = ByteArray(PUBLIC_KEY_LENGTH) { HASH_ONLY_DISCOVERED_FILL.toByte() }
        discoveredKey[0] = sharedPrefix
        assertEquals(contactKey[0], discoveredKey[0])
        assertFalse(contactKey.contentEquals(discoveredKey))
        val contact = repeaterContact(id = HASH_ONLY_CONTACT_ID, publicKey = contactKey)
        val node = discoveredRepeater(
            id = HASH_ONLY_DISCOVERED_ID,
            latitude = HASH_ONLY_DISCOVERED_LATITUDE,
            longitude = HASH_ONLY_DISCOVERED_LONGITUDE,
            publicKey = discoveredKey,
        )
        val located = listOf(contact).filter { it.hasLocation }
        val discovered = listOf(node)
        val hop = PathHop(hashBytes = byteArrayOf(sharedPrefix), publicKey = null, resolvedName = null)
        val hops = listOf(hop)
        val pathState = TracePathHopSelection.pathState(hops, located, discovered)
        val coordinates = TracePathCandidateMapBuilder.orderedHopCoordinates(hops, located, discovered)
        val contactLatitude = contact.latitude
        val nodeLatitude = assertNotNull(node.location).latitude

        assertEquals(true, pathState[contact.id]?.inPath)
        assertNotEquals(true, pathState[node.id]?.inPath)
        assertEquals(contactLatitude, coordinates.single().latitude)
        assertTrue(abs(coordinates.single().latitude - nodeLatitude) > LINE_LATITUDE_TOLERANCE)
    }

    @Test
    fun lateDiscoveredHopDrawsTheLine() {
        val key = ByteArray(PUBLIC_KEY_LENGTH) { LATE_FILL.toByte() }
        val node = discoveredRepeater(
            id = LATE_DISCOVERED_ID,
            latitude = LATE_LATITUDE,
            longitude = LATE_LONGITUDE,
            publicKey = key,
        )
        val hop = PathHop(
            hashBytes = byteArrayOf(key[0]),
            publicKey = key,
            resolvedName = node.name,
        )
        val hops = listOf(hop)
        val user = LatLng(USER_LATITUDE, USER_LONGITUDE)

        fun linesFor(nodes: List<DiscoveredNode>) = TracePathCandidateMapBuilder.lines(
            TracePathCandidateMapBuilder.orderedHopCoordinates(hops, emptyList(), nodes, start = user),
        )

        assertTrue(linesFor(emptyList()).isEmpty())

        val lines = linesFor(listOf(node))
        val pathState = TracePathHopSelection.pathState(hops, emptyList(), listOf(node))
        val nodeLatitude = assertNotNull(node.location).latitude

        assertEquals(true, pathState[node.id]?.inPath)
        assertTrue(lines.isNotEmpty())
        assertEquals(2, lines[0].coordinates.size)
        assertTrue(abs(lines[0].coordinates[1].latitude - nodeLatitude) < LINE_LATITUDE_TOLERANCE)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun discoveredTapAddsHopThenRejectsMiddle() = runTest {
        val first = discoveredRepeater(id = FIRST_DISCOVERED_ID, key = FIRST_DISCOVERED_KEY)
        val second = discoveredRepeater(
            id = SECOND_DISCOVERED_ID,
            key = SECOND_DISCOVERED_KEY,
            latitude = SECOND_LATITUDE,
            longitude = SECOND_LONGITUDE,
        )
        val filter = MapFilterState.seed(MapFilterHost.TRACE_PATH)
        val user = LatLng(USER_LATITUDE, USER_LONGITUDE)
        val builder = TracePathBuilder(
            scope = backgroundScope,
            dependencies = TracePathBuilder.Dependencies(
                contactService = { null },
                radioId = { null },
            ),
        )
        var appendedDiscovered = false
        var removed = false
        var rejected = false

        fun tap(id: Uuid, nodes: List<DiscoveredNode>) {
            val path = builder.outboundPath
            val visible = TracePathMapPinFilter.visibleDiscovered(
                discovered = nodes,
                contactKeys = emptySet(),
                pathMemberIds = TracePathMapPinFilter.pathMemberIds(path, emptyList(), nodes),
                filter = filter,
            )
            applyTracePathMapTap(
                TracePathMapTap(
                    id = id.value,
                    isRunning = false,
                    contacts = emptyList(),
                    discovered = visible,
                    pathState = TracePathHopSelection.pathState(path, emptyList(), nodes),
                    onAppendContact = {},
                    onAppendDiscovered = { node ->
                        appendedDiscovered = true
                        builder.appendHop(PickerNode.Discovered(node))
                    },
                    onRemoveLast = {
                        removed = true
                        builder.removeHop(path.lastIndex)
                    },
                    onRejected = { rejected = true },
                    onApplied = {},
                ),
            )
        }

        fun linesFor(nodes: List<DiscoveredNode>) = TracePathCandidateMapBuilder.lines(
            TracePathCandidateMapBuilder.orderedHopCoordinates(
                builder.outboundPath,
                emptyList(),
                nodes,
                start = user,
            ),
        )

        val seeded = TracePathMapPinFilter.visibleDiscovered(
            discovered = listOf(first),
            contactKeys = emptySet(),
            pathMemberIds = emptySet(),
            filter = filter,
        )
        assertTrue(seeded.any { it.id == first.id })

        tap(first.id, listOf(first))

        assertTrue(appendedDiscovered)
        assertFalse(removed)
        assertFalse(rejected)
        assertEquals(1, builder.outboundPath.size)
        assertContentEquals(first.publicKey, builder.outboundPath.single().publicKey)
        val added = TracePathHopSelection.pathState(builder.outboundPath, emptyList(), listOf(first))
        assertEquals(true, added[first.id]?.inPath)
        assertEquals(true, added[first.id]?.isLastHop)
        val firstLines = linesFor(listOf(first))
        assertTrue(firstLines.isNotEmpty())
        val firstLine = firstLines[0]
        val nodeLatitude = assertNotNull(first.location).latitude
        assertEquals(2, firstLine.coordinates.size)
        assertTrue(abs(firstLine.coordinates[0].latitude - user.latitude) < LINE_LATITUDE_TOLERANCE)
        assertTrue(abs(firstLine.coordinates[1].latitude - nodeLatitude) < LINE_LATITUDE_TOLERANCE)

        appendedDiscovered = false
        tap(second.id, listOf(first, second))

        assertTrue(appendedDiscovered)
        assertFalse(rejected)
        assertEquals(2, builder.outboundPath.size)
        assertContentEquals(first.publicKey, builder.outboundPath[0].publicKey)
        assertContentEquals(second.publicKey, builder.outboundPath[1].publicKey)
        assertTrue(linesFor(listOf(first, second)).size >= 2)

        rejected = false
        tap(first.id, listOf(first, second))

        assertTrue(rejected)
        assertFalse(removed)
        assertEquals(2, builder.outboundPath.size)

        rejected = false
        tap(second.id, listOf(first, second))

        assertFalse(rejected)
        assertTrue(removed)
        assertEquals(1, builder.outboundPath.size)
        assertContentEquals(first.publicKey, builder.outboundPath.single().publicKey)
    }

    @Test
    fun unknownPointIdIsIgnored() {
        val contact = repeaterContact()
        val node = discoveredRepeater()
        val unknown = Uuid.normalized(UNKNOWN_POINT_ID)
        assertNotEquals(contact.id, unknown)
        assertNotEquals(node.id, unknown)
        var appendedContact = false
        var appendedDiscovered = false
        var removed = false
        var rejected = false
        var applied = false

        applyTracePathMapTap(
            TracePathMapTap(
                id = unknown.value,
                isRunning = false,
                contacts = listOf(contact),
                discovered = listOf(node),
                pathState = emptyMap(),
                onAppendContact = { appendedContact = true },
                onAppendDiscovered = { appendedDiscovered = true },
                onRemoveLast = { removed = true },
                onRejected = { rejected = true },
                onApplied = { applied = true },
            ),
        )

        assertFalse(appendedContact)
        assertFalse(appendedDiscovered)
        assertFalse(removed)
        assertFalse(rejected)
        assertFalse(applied)
    }

    @Test
    fun traceCandidateFitExcludesDistantOutliersAndProvidesFullRegion() {
        val localA = MapPoint("a", LatLng(37.33, -122.03), PinStyle.REPEATER, "Local A", isClusterable = true)
        val localB = MapPoint("b", LatLng(37.77, -122.42), PinStyle.REPEATER, "Local B", isClusterable = true)
        val distant = MapPoint("far", LatLng(51.50, -0.12), PinStyle.REPEATER, "London", isClusterable = true)

        val fit = assertNotNull(
            traceCandidateFit(
                points = listOf(localA, localB, distant),
                userLocation = LatLng(37.40, -122.10),
            ),
        )

        assertEquals(1, fit.excludedCount)
        assertTrue(fit.hasExcludedOutliers)
        assertTrue(fit.region.spanLonDeg < 10.0)
        assertTrue(fit.fullRegion.spanLonDeg > 90.0)
    }

    @Test
    fun traceCameraFitPreservesExplicitHopsWithoutOutlierExclusion() {
        val localHop = LatLng(37.33, -122.03)
        val distantHop = LatLng(51.50, -0.12)
        val points = listOf(
            MapPoint("a", localHop, PinStyle.REPEATER, "Local", isClusterable = false),
            MapPoint("b", distantHop, PinStyle.REPEATER, "London", isClusterable = false),
        )

        val region = assertNotNull(
            traceCameraFit(
                hopCoordinates = listOf(localHop, distantHop),
                points = points,
                userLocation = LatLng(37.40, -122.10),
            ),
        )

        assertTrue(region.spanLonDeg > 90.0)
    }

    private fun repeaterContact(
        id: String = CONTACT_ID,
        key: Int = CONTACT_KEY,
        favorite: Boolean = false,
        latitude: Double = CONTACT_LATITUDE,
        longitude: Double = CONTACT_LONGITUDE,
        name: String = "Node",
        publicKey: ByteArray = ByteArray(PUBLIC_KEY_LENGTH) { key.toByte() },
    ) = testContactDto(
        id = Uuid.normalized(id),
        radioID = Uuid.normalized(RADIO_ID),
        publicKey = publicKey,
        name = name,
        typeRawValue = ContactType.REPEATER.raw,
        latitude = latitude,
        longitude = longitude,
        isFavorite = favorite,
    )

    private fun discoveredRepeater(
        id: String = NODE_ID,
        key: Int = NODE_KEY,
        latitude: Double = NODE_LATITUDE,
        longitude: Double = NODE_LONGITUDE,
        publicKey: ByteArray = ByteArray(PUBLIC_KEY_LENGTH) { key.toByte() },
    ) = DiscoveredNode(
        id = Uuid.normalized(id),
        publicKey = publicKey,
        name = "Discovered",
        location = LatLng(latitude, longitude),
    )
}

private const val CONTACT_ID = "A0000000-0000-0000-0000-000000000011"
private const val NON_FAVORITE_ID = "E0000000-0000-0000-0000-000000000044"
private const val FAVORITE_ID = "F0000000-0000-0000-0000-000000000055"
private const val UNLOCATED_ID = "10000000-0000-0000-0000-000000000066"
private const val COLLISION_ID = "20000000-0000-0000-0000-000000000077"
private const val FIRST_DISCOVERED_ID = "30000000-0000-0000-0000-000000000088"
private const val SECOND_DISCOVERED_ID = "40000000-0000-0000-0000-000000000099"
private const val NODE_ID = "C0000000-0000-0000-0000-000000000022"
private const val UNKNOWN_POINT_ID = "D0000000-0000-0000-0000-000000000033"
private const val RADIO_ID = "B0000000-0000-0000-0000-000000000001"
private const val PUBLIC_KEY_LENGTH = 32
private const val CONTACT_KEY = 0x11
private const val NON_FAVORITE_KEY = 0xC2
private const val FAVORITE_KEY = 0xC3
private const val SHARED_PREFIX = 0xAD
private const val UNLOCATED_FILL = 0x41
private const val COLLISION_FILL = 0x42
private const val FIRST_DISCOVERED_KEY = 0x99
private const val SECOND_DISCOVERED_KEY = 0x9A
private const val NODE_KEY = 0x22
private const val USER_LATITUDE = 36.5
private const val USER_LONGITUDE = -122.5
private const val SECOND_LATITUDE = 39.0
private const val SECOND_LONGITUDE = -121.0
private const val LINE_LATITUDE_TOLERANCE = 1e-9
private const val EXACT_CONTACT_ID = "50000000-0000-0000-0000-0000000000AA"
private const val EXACT_DISCOVERED_ID = "60000000-0000-0000-0000-0000000000BB"
private const val EXACT_SHARED_PREFIX = 0xAB
private const val EXACT_CONTACT_FILL = 0x11
private const val EXACT_DISCOVERED_FILL = 0x22
private const val EXACT_DISCOVERED_LATITUDE = 40.0
private const val EXACT_DISCOVERED_LONGITUDE = -121.0
private const val HASH_ONLY_CONTACT_ID = "70000000-0000-0000-0000-0000000000CC"
private const val HASH_ONLY_DISCOVERED_ID = "80000000-0000-0000-0000-0000000000DD"
private const val HASH_ONLY_PREFIX = 0xAC
private const val HASH_ONLY_CONTACT_FILL = 0x31
private const val HASH_ONLY_DISCOVERED_FILL = 0x32
private const val HASH_ONLY_DISCOVERED_LATITUDE = 41.0
private const val HASH_ONLY_DISCOVERED_LONGITUDE = -120.0
private const val LATE_DISCOVERED_ID = "A3000000-0000-0000-0000-0000000000CD"
private const val LATE_FILL = 0xCD
private const val LATE_LATITUDE = 42.0
private const val LATE_LONGITUDE = -120.0
private const val CONTACT_LATITUDE = 37.0
private const val CONTACT_LONGITUDE = -122.0
private const val NODE_LATITUDE = 38.0
private const val NODE_LONGITUDE = -122.0
