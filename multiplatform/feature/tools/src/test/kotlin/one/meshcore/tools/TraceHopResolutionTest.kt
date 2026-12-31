package one.meshcore.tools

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.map.LatLng
import one.meshcore.meshcore.TraceInfo
import one.meshcore.meshcore.TraceNode
import one.meshcore.meshcore.TraceObservation
import one.meshcore.meshcore.TraceSentInfo
import one.meshcore.meshcore.toImmutableBytes
import one.meshcore.pathedit.DiscoveredNode
import one.meshcore.pathedit.PathEditFixtures
import one.meshcore.pathedit.PathHop
import one.meshcore.trace.TraceFailureMessages
import one.meshcore.trace.TracePathMapBuilder
import one.meshcore.trace.TracePathRequest
import one.meshcore.trace.TraceResult
import one.meshcore.trace.isDistanceUsingDeviceLocationFallback
import one.meshcore.trace.runTracePath
import one.meshcore.trace.totalPathDistanceMeters
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TraceHopResolutionTest {
    private val summit = located(name = "Summit", keyPrefix = 0x11, latitude = 37.0, longitude = -122.0)
    private val ridge = located(name = "Ridge", keyPrefix = 0x22, latitude = 37.2, longitude = -122.3)

    @Test
    fun aRealTraceGainsHopCoordinatesAndFeedsDistanceAndTheMap() = runTest {
        val raw = traceOverBothRepeaters()

        assertTrue(raw.success)
        assertTrue(raw.hops.none { it.hasLocation }, "the runner cannot resolve a node from wire bytes")
        assertNull(totalPathDistanceMeters(raw.hops))
        assertTrue(TracePathMapBuilder.buildFromResult(raw).points.isEmpty())

        val resolved = resolveTraceHops(
            result = raw,
            outboundPath = outboundPath(),
            contacts = listOf(summit, ridge),
            discovered = emptyList(),
            deviceLocation = null,
        )

        val intermediates = resolved.hops.filter { !it.isStartNode && !it.isEndNode }
        assertEquals(2, intermediates.size)
        assertTrue(intermediates.all { it.hasLocation })
        assertEquals(37.0, intermediates[0].latitude)
        assertEquals(-122.0, intermediates[0].longitude)
        assertEquals("Summit", intermediates[0].resolvedName)
        assertEquals("Ridge", intermediates[1].resolvedName)

        val distance = totalPathDistanceMeters(resolved.hops)
        assertNotNull(distance, "two located repeaters give the intermediate-only distance")
        assertTrue(distance > 0.0)

        val plot = TracePathMapBuilder.buildFromResult(resolved)
        assertTrue(plot.points.isNotEmpty(), "a successful trace must draw its overlay")
        assertTrue(plot.lines.isNotEmpty())
    }

    @Test
    fun theDeviceLocationLandsOnTheStartAndEndHopsAndCompletesTheDistance() = runTest {
        val raw = traceOverBothRepeaters()
        val contacts = listOf(summit, ridge)

        val withoutDevice = resolveTraceHops(raw, outboundPath(), contacts, emptyList(), deviceLocation = null)
        val withDevice = resolveTraceHops(raw, outboundPath(), contacts, emptyList(), deviceLocation = DEVICE)

        val start = withDevice.hops.first()
        val end = withDevice.hops.last()
        assertTrue(start.isStartNode && end.isEndNode)
        assertEquals(DEVICE.latitude, start.latitude)
        assertEquals(DEVICE.longitude, start.longitude)
        assertEquals(DEVICE.latitude, end.latitude)
        assertEquals(DEVICE.longitude, end.longitude)

        assertTrue(
            isDistanceUsingDeviceLocationFallback(withoutDevice.hops),
            "with no device position the figure can only cover the repeaters between the ends",
        )
        assertFalse(isDistanceUsingDeviceLocationFallback(withDevice.hops))

        val repeatersOnly = assertNotNull(totalPathDistanceMeters(withoutDevice.hops))
        val fullPath = assertNotNull(totalPathDistanceMeters(withDevice.hops))
        assertTrue(fullPath > repeatersOnly, "the device-to-first-hop and last-hop-to-device legs are real distance")

        val plot = TracePathMapBuilder.buildFromResult(withDevice)
        val hopPins = plot.points.filter { it.id.startsWith("trace-hop-") }
        assertEquals(4, hopPins.size, "both device pins join the two repeaters")
        assertEquals(
            3,
            plot.lines.size,
            "the device-to-hop1 and hopN-to-device legs are drawn like the leg between the repeaters",
        )
        assertEquals(
            1,
            TracePathMapBuilder.buildFromResult(withoutDevice).lines.size,
            "without the device position the overlay is the single leg between the two repeaters",
        )
    }

    @Test
    fun noDeviceLocationLeavesTheEndsUnplaced() = runTest {
        val resolved = resolveTraceHops(
            result = traceOverBothRepeaters(),
            outboundPath = outboundPath(),
            contacts = listOf(summit, ridge),
            discovered = emptyList(),
            deviceLocation = null,
        )
        assertTrue(resolved.hops.first().let { it.isStartNode && !it.hasLocation })
        assertTrue(resolved.hops.last().let { it.isEndNode && !it.hasLocation })
    }

    @Test
    fun aHopWithNoKnownNodeKeepsItsHexAndStaysLocationLess() = runTest {
        val resolved = resolveTraceHops(
            result = traceOverBothRepeaters(),
            outboundPath = emptyList(),
            contacts = listOf(summit),
            discovered = emptyList(),
            deviceLocation = null,
        )
        val ridgeHop = resolved.hops.single { it.hashDisplayString == "22" }
        assertNull(ridgeHop.resolvedName)
        assertTrue(!ridgeHop.hasLocation)
    }

    @Test
    fun aCollidingPrefixResolvesToTheFreshestAdvertRatherThanBareHex() = runTest {
        val stale = PathEditFixtures.contact(
            name = "Alpha",
            publicKey = PathEditFixtures.key(0x11),
            id = PathEditFixtures.uuid(41),
        ).copy(lastAdvertTimestamp = STALE_ADVERT)
        val fresh = PathEditFixtures.contact(
            name = "Bravo",
            publicKey = PathEditFixtures.key(0x11, 0x99),
            id = PathEditFixtures.uuid(42),
        ).copy(lastAdvertTimestamp = FRESH_ADVERT)

        val resolved = resolveTraceHops(
            traceOverBothRepeaters(),
            outboundPath = emptyList(),
            contacts = listOf(stale, fresh),
            discovered = emptyList(),
            deviceLocation = null,
        )

        val hop = resolved.hops.first { it.hashBytes?.firstOrNull() == 0x11.toByte() }
        assertEquals("Bravo", hop.resolvedName)
        assertTrue(hop.isAmbiguous)
    }

    @Test
    fun uniqueOrExactKeyMatchIsNotMarkedAmbiguous() = runTest {
        val target = PathEditFixtures.contact(
            name = "Target",
            publicKey = PathEditFixtures.key(0x11, 0x01),
            id = PathEditFixtures.uuid(41),
        )
        val colliding = PathEditFixtures.contact(
            name = "Colliding",
            publicKey = PathEditFixtures.key(0x11, 0x02),
            id = PathEditFixtures.uuid(42),
        )

        val resolved = resolveTraceHops(
            traceOverBothRepeaters(),
            outboundPath = listOf(PathHop(byteArrayOf(0x11), publicKey = target.publicKey, resolvedName = null)),
            contacts = listOf(target, colliding, ridge),
            discovered = emptyList(),
            deviceLocation = null,
        )

        val exactHop = resolved.hops.first { it.hashBytes?.firstOrNull() == 0x11.toByte() }
        val uniqueHop = resolved.hops.first { it.hashBytes?.firstOrNull() == 0x22.toByte() }
        assertFalse(exactHop.isAmbiguous)
        assertFalse(uniqueHop.isAmbiguous)
    }

    @Test
    fun aCollidingPrefixPicksTheNearestNodeWhenTheDeviceHasAFix() = runTest {
        val far = PathEditFixtures.contact(
            name = "Far",
            publicKey = PathEditFixtures.key(0x11),
            id = PathEditFixtures.uuid(41),
        ).copy(latitude = 40.0, longitude = -122.0, lastAdvertTimestamp = FRESH_ADVERT)
        val near = PathEditFixtures.contact(
            name = "Near",
            publicKey = PathEditFixtures.key(0x11, 0x99),
            id = PathEditFixtures.uuid(42),
        ).copy(latitude = DEVICE.latitude, longitude = DEVICE.longitude, lastAdvertTimestamp = STALE_ADVERT)

        val resolved = resolveTraceHops(
            traceOverBothRepeaters(),
            outboundPath = emptyList(),
            contacts = listOf(far, near),
            discovered = emptyList(),
            deviceLocation = DEVICE,
        )

        val hop = resolved.hops.first { it.hashBytes?.firstOrNull() == 0x11.toByte() }
        assertEquals("Near", hop.resolvedName)
    }

    @Test
    fun aFullPublicKeyMatchIgnoresACloserAndNewerRepeater() = runTest {
        val target = PathEditFixtures.contact(
            name = "Target",
            publicKey = PathEditFixtures.key(0x11, 0x01),
            id = PathEditFixtures.uuid(41),
        ).copy(latitude = 38.0, longitude = -123.0, lastAdvertTimestamp = STALE_ADVERT)
        val closer = PathEditFixtures.contact(
            name = "Closer and Newer",
            publicKey = PathEditFixtures.key(0x11, 0x02),
            id = PathEditFixtures.uuid(42),
        ).copy(latitude = 37.0, longitude = -122.0, lastAdvertTimestamp = FRESH_ADVERT)

        val resolved = resolveTraceHops(
            traceOverBothRepeaters(),
            outboundPath = listOf(
                PathHop(
                    hashBytes = byteArrayOf(0x11),
                    publicKey = target.publicKey,
                    resolvedName = null,
                ),
            ),
            contacts = listOf(target, closer),
            discovered = emptyList(),
            deviceLocation = LatLng(latitude = 37.0005, longitude = -122.0005),
        )

        val hop = resolved.hops.first { it.hashBytes?.firstOrNull() == 0x11.toByte() }
        assertEquals("Target", hop.resolvedName)
    }

    @Test
    fun aDeletedContactKeyFallsBackToTheHashMatch() = runTest {
        val only = PathEditFixtures.contact(
            name = "Only Match",
            publicKey = PathEditFixtures.key(0x11, 0x01),
            id = PathEditFixtures.uuid(41),
        ).copy(latitude = 37.2, longitude = -122.3, lastAdvertTimestamp = STALE_ADVERT)
        val deletedKey = PathEditFixtures.key(0x11, 0xFF)

        val resolved = resolveTraceHops(
            traceOverBothRepeaters(),
            outboundPath = listOf(
                PathHop(
                    hashBytes = byteArrayOf(0x11),
                    publicKey = deletedKey,
                    resolvedName = "Deleted",
                ),
            ),
            contacts = listOf(only),
            discovered = emptyList(),
            deviceLocation = null,
        )

        val hop = resolved.hops.first { it.hashBytes?.firstOrNull() == 0x11.toByte() }
        assertEquals("Only Match", hop.resolvedName)
        assertEquals(37.2, hop.latitude)
        assertEquals(-122.3, hop.longitude)
    }

    @Test
    fun aDiscoveredPublicKeyWinsOverACloserAndNewerNode() = runTest {
        val target = DiscoveredNode(
            id = PathEditFixtures.uuid(51),
            publicKey = PathEditFixtures.key(0x11, 0x01),
            name = "Target Node",
            lastAdvertTimestamp = STALE_ADVERT,
            location = LatLng(latitude = 38.0, longitude = -123.0),
        )
        val closer = DiscoveredNode(
            id = PathEditFixtures.uuid(52),
            publicKey = PathEditFixtures.key(0x11, 0x02),
            name = "Closer and Newer",
            lastAdvertTimestamp = FRESH_ADVERT,
            location = LatLng(latitude = 37.0, longitude = -122.0),
        )

        val resolved = resolveTraceHops(
            traceOverBothRepeaters(),
            outboundPath = listOf(
                PathHop(
                    hashBytes = byteArrayOf(0x11),
                    publicKey = target.publicKey,
                    resolvedName = null,
                ),
            ),
            contacts = emptyList(),
            discovered = listOf(target, closer),
            deviceLocation = LatLng(latitude = 37.0005, longitude = -122.0005),
        )

        val hop = resolved.hops.first { it.hashBytes?.firstOrNull() == 0x11.toByte() }
        assertEquals("Target Node", hop.resolvedName)
        assertEquals(38.0, hop.latitude)
        assertEquals(-123.0, hop.longitude)
        assertFalse(hop.isAmbiguous)
    }

    @Test
    fun exactDiscoveredKeyKeepsItsNameAndCoordinatesEvenWhenAContactSharesThePrefix() = runTest {
        val discoveredTarget = DiscoveredNode(
            id = PathEditFixtures.uuid(61),
            publicKey = PathEditFixtures.key(0x11, 0x01),
            name = "Discovered Peak",
            lastAdvertTimestamp = STALE_ADVERT,
            location = LatLng(latitude = 38.25, longitude = -123.5),
        )
        val collidingContact = PathEditFixtures.contact(
            name = "Colliding Contact",
            publicKey = PathEditFixtures.key(0x11, 0x02),
            id = PathEditFixtures.uuid(62),
        ).copy(latitude = 37.0, longitude = -122.0, lastAdvertTimestamp = FRESH_ADVERT)

        val resolved = resolveTraceHops(
            traceOverBothRepeaters(),
            outboundPath = listOf(
                PathHop(hashBytes = byteArrayOf(0x11), publicKey = discoveredTarget.publicKey, resolvedName = null),
            ),
            contacts = listOf(collidingContact),
            discovered = listOf(discoveredTarget),
            deviceLocation = null,
        )

        val hop = resolved.hops.first { it.hashBytes?.firstOrNull() == 0x11.toByte() }
        assertEquals("Discovered Peak", hop.resolvedName)
        assertEquals(38.25, hop.latitude)
        assertEquals(-123.5, hop.longitude)
        assertFalse(hop.isAmbiguous)
    }

    @Test
    fun duplicatePrefixHopsResolveByHopIndexAndPreserveAmbiguityOnKeylessCollisions() = runTest {
        val nodeA = PathEditFixtures.contact(
            name = "Node A",
            publicKey = PathEditFixtures.key(0x11, 0x01),
            id = PathEditFixtures.uuid(71),
        ).copy(latitude = 37.1, longitude = -122.1, lastAdvertTimestamp = STALE_ADVERT)
        val nodeB = PathEditFixtures.contact(
            name = "Node B",
            publicKey = PathEditFixtures.key(0x11, 0x02),
            id = PathEditFixtures.uuid(72),
        ).copy(latitude = 37.9, longitude = -122.9, lastAdvertTimestamp = FRESH_ADVERT)

        val twoSamePrefixTrace = traceOverPath(listOf(byteArrayOf(0x11), byteArrayOf(0x11)))
        val mixedResolved = resolveTraceHops(
            twoSamePrefixTrace,
            outboundPath = listOf(
                PathHop(hashBytes = byteArrayOf(0x11), publicKey = nodeA.publicKey, resolvedName = null),
                PathHop(hashBytes = byteArrayOf(0x11), publicKey = null, resolvedName = null),
            ),
            contacts = listOf(nodeA, nodeB),
            discovered = emptyList(),
            deviceLocation = null,
        )
        val mixedIntermediates = mixedResolved.hops.filter { !it.isStartNode && !it.isEndNode }
        assertEquals(2, mixedIntermediates.size)
        assertEquals("Node A", mixedIntermediates[0].resolvedName)
        assertEquals(37.1, mixedIntermediates[0].latitude)
        assertFalse(mixedIntermediates[0].isAmbiguous)
        assertEquals("Node B", mixedIntermediates[1].resolvedName)
        assertTrue(mixedIntermediates[1].isAmbiguous)

        val mirroredTrace = traceOverPath(listOf(byteArrayOf(0x11), byteArrayOf(0x11), byteArrayOf(0x11)))
        val mirroredResolved = resolveTraceHops(
            mirroredTrace,
            outboundPath = listOf(
                PathHop(hashBytes = byteArrayOf(0x11), publicKey = nodeA.publicKey, resolvedName = null),
                PathHop(hashBytes = byteArrayOf(0x11), publicKey = nodeB.publicKey, resolvedName = null),
            ),
            contacts = listOf(nodeA, nodeB),
            discovered = emptyList(),
            deviceLocation = null,
        )
        val mirroredIntermediates = mirroredResolved.hops.filter { !it.isStartNode && !it.isEndNode }
        assertEquals(listOf("Node A", "Node B", "Node A"), mirroredIntermediates.map { it.resolvedName })
        assertTrue(mirroredIntermediates.none { it.isAmbiguous })
    }

    private suspend fun traceOverPath(hashes: List<ByteArray>): TraceResult {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        return runTracePath(
            TracePathRequest(
                pathBytes = hashes.fold(ByteArray(0)) { acc, next -> acc + next },
                hashSize = 1,
                flags = 0,
                events = events,
                sendTrace = { sentTag, _, _ ->
                    events.tryEmit(
                        TraceObservation.Data(
                            TraceInfo(
                                tag = sentTag,
                                authCode = 0,
                                flags = 0,
                                pathLength = hashes.size,
                                path = hashes.map { TraceNode(hashBytes = it.toImmutableBytes(), snr = 2.0) },
                            ),
                        ),
                    )
                    TraceSentInfo(expectedAck = ByteArray(0).toImmutableBytes(), suggestedTimeoutMs = 5_000)
                },
                deviceName = "Radio",
                failureMessages = TraceFailureMessages("fail", "send fail"),
                nowMs = { 1_000L },
                randomTag = { 8L },
            ),
        )
    }

    private fun outboundPath(): List<PathHop> = listOf(summit, ridge).map { contact ->
        PathHop(
            hashBytes = contact.publicKey.copyOf(1),
            publicKey = contact.publicKey,
            resolvedName = null,
        )
    }

    private suspend fun traceOverBothRepeaters(): TraceResult {
        val events = MutableSharedFlow<TraceObservation>(extraBufferCapacity = 4)
        return runTracePath(
            TracePathRequest(
                pathBytes = byteArrayOf(0x11, 0x22),
                hashSize = 1,
                flags = 0,
                events = events,
                sendTrace = { sentTag, _, _ ->
                    events.tryEmit(
                        TraceObservation.Data(
                            TraceInfo(
                                tag = sentTag,
                                authCode = 0,
                                flags = 0,
                                pathLength = 2,
                                path = listOf(
                                    TraceNode(hashBytes = byteArrayOf(0x11).toImmutableBytes(), snr = 4.0),
                                    TraceNode(hashBytes = byteArrayOf(0x22).toImmutableBytes(), snr = -0.5),
                                ),
                            ),
                        ),
                    )
                    TraceSentInfo(expectedAck = ByteArray(0).toImmutableBytes(), suggestedTimeoutMs = 5_000)
                },
                deviceName = "Radio",
                failureMessages = TraceFailureMessages("fail", "send fail"),
                nowMs = { 1_000L },
                randomTag = { 7L },
            ),
        )
    }

    private fun located(name: String, keyPrefix: Int, latitude: Double, longitude: Double): ContactDto =
        PathEditFixtures.contact(
            name = name,
            publicKey = PathEditFixtures.key(keyPrefix),
            id = PathEditFixtures.uuid(keyPrefix),
        ).copy(latitude = latitude, longitude = longitude)

    private companion object {
        val DEVICE = LatLng(latitude = 37.4, longitude = -121.8)
        const val STALE_ADVERT = 10L
        const val FRESH_ADVERT = 99L
    }
}
