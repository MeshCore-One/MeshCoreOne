package one.meshcore.trace

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TracePathDistanceTest {
    private fun hop(
        isStartNode: Boolean = false,
        isEndNode: Boolean = false,
        latitude: Double? = null,
        longitude: Double? = null,
        name: String? = "R",
        hashBytes: ByteArray? = null,
    ) = TraceHop(
        hashBytes = hashBytes ?: if (isStartNode || isEndNode) null else byteArrayOf(0x31),
        resolvedName = name,
        snr = 5.0,
        isStartNode = isStartNode,
        isEndNode = isEndNode,
        latitude = latitude,
        longitude = longitude,
    )

    @Test
    fun `fewer than two hops has no distance`() {
        assertNull(totalPathDistanceMeters(listOf(hop(isStartNode = true, latitude = 1.0, longitude = 1.0))))
    }

    @Test
    fun `full path with every location present sums the legs`() {
        val hops = listOf(
            hop(isStartNode = true, latitude = 1.0, longitude = 0.5, name = "Me"),
            hop(latitude = 0.0, longitude = 1.0),
            hop(isEndNode = true, latitude = 0.0, longitude = 2.0, name = "Dest"),
        )
        val distance = totalPathDistanceMeters(hops)
        assertTrue(distance != null && distance > 0.0)
        assertFalse(isDistanceUsingDeviceLocationFallback(hops))
    }

    @Test
    fun `full path from San Francisco through Oakland and Berkeley stays between 30 and 50 kilometers`() {
        val sanFranciscoLat = 37.7749
        val sanFranciscoLon = -122.4194
        val oaklandLat = 37.8044
        val oaklandLon = -122.2712
        val berkeleyLat = 37.8716
        val berkeleyLon = -122.2727
        val hops = listOf(
            hop(
                isStartNode = true,
                latitude = sanFranciscoLat,
                longitude = sanFranciscoLon,
                name = "Device",
            ),
            hop(latitude = oaklandLat, longitude = oaklandLon, name = "Oakland"),
            hop(latitude = berkeleyLat, longitude = berkeleyLon, name = "Berkeley"),
            hop(
                isEndNode = true,
                latitude = sanFranciscoLat,
                longitude = sanFranciscoLon,
                name = "Device",
            ),
        )
        val distance = totalPathDistanceMeters(hops)
        val minimumMeters = 30_000.0
        val maximumMeters = 50_000.0
        assertTrue(distance != null)
        val meters = requireNotNull(distance)
        assertTrue(meters > minimumMeters)
        assertTrue(meters < maximumMeters)
    }

    @Test
    fun `device without location falls back to intermediate-only distance`() {
        val hops = listOf(
            hop(isStartNode = true, latitude = null, longitude = null, name = "Me"),
            hop(latitude = 0.0, longitude = 1.0),
            hop(latitude = 0.0, longitude = 2.0),
            hop(isEndNode = true, latitude = null, longitude = null, name = "Dest"),
        )
        val distance = totalPathDistanceMeters(hops)
        assertTrue(distance != null && distance > 0.0)
        assertTrue(isDistanceUsingDeviceLocationFallback(hops))
    }

    @Test
    fun `path with no device location from Oakland to Berkeley stays between 7 and 9 kilometers`() {
        val oaklandLat = 37.8044
        val oaklandLon = -122.2712
        val berkeleyLat = 37.8716
        val berkeleyLon = -122.2727
        val hops = listOf(
            hop(isStartNode = true, latitude = null, longitude = null, name = "Device"),
            hop(latitude = oaklandLat, longitude = oaklandLon, name = "Oakland"),
            hop(latitude = berkeleyLat, longitude = berkeleyLon, name = "Berkeley"),
            hop(isEndNode = true, latitude = null, longitude = null, name = "Device"),
        )
        val distance = totalPathDistanceMeters(hops)
        val minimumMeters = 7_000.0
        val maximumMeters = 9_000.0
        assertTrue(distance != null)
        val meters = requireNotNull(distance)
        assertTrue(meters > minimumMeters)
        assertTrue(meters < maximumMeters)
    }

    @Test
    fun `a repeater with no location leaves the path distance empty`() {
        val sanFranciscoLat = 37.7749
        val sanFranciscoLon = -122.4194
        val hops = listOf(
            hop(
                isStartNode = true,
                latitude = sanFranciscoLat,
                longitude = sanFranciscoLon,
                name = "Device",
            ),
            hop(latitude = null, longitude = null, name = "Unknown"),
            hop(
                isEndNode = true,
                latitude = sanFranciscoLat,
                longitude = sanFranciscoLon,
                name = "Device",
            ),
        )
        assertNull(totalPathDistanceMeters(hops))
    }

    @Test
    fun `a repeater at latitude 0 and longitude 0 leaves the path distance empty`() {
        val sanFranciscoLat = 37.7749
        val sanFranciscoLon = -122.4194
        val hops = listOf(
            hop(
                isStartNode = true,
                latitude = sanFranciscoLat,
                longitude = sanFranciscoLon,
                name = "Device",
            ),
            hop(latitude = 0.0, longitude = 0.0, name = "Tower"),
            hop(
                isEndNode = true,
                latitude = sanFranciscoLat,
                longitude = sanFranciscoLon,
                name = "Device",
            ),
        )
        assertNull(totalPathDistanceMeters(hops))
    }

    @Test
    fun `a failed trace result leaves the path distance empty`() {
        val result = TraceResult.failure(
            message = "Timeout",
            attemptedPath = byteArrayOf(),
            hashSize = 1,
        )
        assertFalse(result.success)
        assertNull(totalPathDistanceMeters(result.hops))
    }

    @Test
    fun `one repeater out and back from San Francisco leaves a path distance`() {
        val sanFranciscoLat = 37.7749
        val sanFranciscoLon = -122.4194
        val towerLat = 37.8
        val towerLon = -122.3
        val hops = listOf(
            hop(
                isStartNode = true,
                latitude = sanFranciscoLat,
                longitude = sanFranciscoLon,
                name = "Device",
            ),
            hop(latitude = towerLat, longitude = towerLon, name = "Tower"),
            hop(
                isEndNode = true,
                latitude = sanFranciscoLat,
                longitude = sanFranciscoLon,
                name = "Device",
            ),
        )
        assertTrue(totalPathDistanceMeters(hops) != null)
    }

    @Test
    fun `one repeater with no device location leaves the path distance empty`() {
        val towerLat = 37.8
        val towerLon = -122.3
        val hops = listOf(
            hop(isStartNode = true, name = "Device"),
            hop(latitude = towerLat, longitude = towerLon, name = "Tower"),
            hop(isEndNode = true, name = "Device"),
        )
        assertNull(totalPathDistanceMeters(hops))
    }

    @Test
    fun `device location fallback stays off when the device has a location`() {
        val sanFranciscoLat = 37.7749
        val sanFranciscoLon = -122.4194
        val oaklandLat = 37.8044
        val oaklandLon = -122.2712
        val berkeleyLat = 37.8716
        val berkeleyLon = -122.2727
        val hops = listOf(
            hop(
                isStartNode = true,
                latitude = sanFranciscoLat,
                longitude = sanFranciscoLon,
                name = "Device",
            ),
            hop(latitude = oaklandLat, longitude = oaklandLon, name = "Oakland"),
            hop(latitude = berkeleyLat, longitude = berkeleyLon, name = "Berkeley"),
            hop(
                isEndNode = true,
                latitude = sanFranciscoLat,
                longitude = sanFranciscoLon,
                name = "Device",
            ),
        )
        assertTrue(totalPathDistanceMeters(hops) != null)
        assertFalse(isDistanceUsingDeviceLocationFallback(hops))
    }

    @Test
    fun `device location fallback stays on when the device has no location`() {
        val oaklandLat = 37.8044
        val oaklandLon = -122.2712
        val berkeleyLat = 37.8716
        val berkeleyLon = -122.2727
        val hops = listOf(
            hop(isStartNode = true, name = "Device"),
            hop(latitude = oaklandLat, longitude = oaklandLon, name = "Oakland"),
            hop(latitude = berkeleyLat, longitude = berkeleyLon, name = "Berkeley"),
            hop(isEndNode = true, name = "Device"),
        )
        assertTrue(isDistanceUsingDeviceLocationFallback(hops))
    }

    @Test
    fun `device location fallback stays off when the distance is empty`() {
        val hops = listOf(
            hop(isStartNode = true, name = "Device"),
            hop(name = "Tower"),
            hop(isEndNode = true, name = "Device"),
        )
        assertNull(totalPathDistanceMeters(hops))
        assertFalse(isDistanceUsingDeviceLocationFallback(hops))
    }

    @Test
    fun `repeaters without a location name Tower A and Tower C and leave out Tower B`() {
        val sanFranciscoLat = 37.7749
        val sanFranciscoLon = -122.4194
        val hops = listOf(
            hop(
                isStartNode = true,
                latitude = sanFranciscoLat,
                longitude = sanFranciscoLon,
                name = "Device",
            ),
            hop(name = "Tower A"),
            hop(latitude = 37.8, longitude = -122.3, name = "Tower B"),
            hop(latitude = 0.0, longitude = 0.0, name = "Tower C"),
            hop(
                isEndNode = true,
                latitude = sanFranciscoLat,
                longitude = sanFranciscoLon,
                name = "Device",
            ),
        )
        assertEquals(listOf("Tower A", "Tower C"), repeatersWithoutLocation(hops))
    }

    @Test
    fun `an unresolved repeater with hash 3F is listed as 3F`() {
        val sanFranciscoLat = 37.7749
        val sanFranciscoLon = -122.4194
        val hops = listOf(
            hop(
                isStartNode = true,
                latitude = sanFranciscoLat,
                longitude = sanFranciscoLon,
                name = "Device",
            ),
            hop(name = null, hashBytes = byteArrayOf(0x3F)),
            hop(
                isEndNode = true,
                latitude = sanFranciscoLat,
                longitude = sanFranciscoLon,
                name = "Device",
            ),
        )
        assertEquals(listOf("3F"), repeatersWithoutLocation(hops))
    }

    @Test
    fun `start and end nodes are left out of repeaters without a location`() {
        val hops = listOf(
            hop(isStartNode = true, name = "Device"),
            hop(latitude = 37.8, longitude = -122.3, name = "Tower", hashBytes = byteArrayOf(0x3F)),
            hop(isEndNode = true, name = "Device"),
        )
        assertEquals(emptyList(), repeatersWithoutLocation(hops))
    }

    @Test
    fun `a missing device location with one located repeater leaves the missing list empty`() {
        val hops = listOf(
            hop(isStartNode = true, name = "My Device"),
            hop(latitude = 37.8, longitude = -122.3, name = "Tower", hashBytes = byteArrayOf(0x3F)),
            hop(isEndNode = true, name = "My Device"),
        )
        assertEquals(emptyList(), repeatersWithoutLocation(hops))
    }

    @Test
    fun `a repeater missing location makes the distance unavailable`() {
        val hops = listOf(
            hop(isStartNode = true, latitude = 1.0, longitude = 0.5, name = "Me"),
            hop(latitude = null, longitude = null, name = "Ghost"),
            hop(isEndNode = true, latitude = 0.0, longitude = 2.0, name = "Dest"),
        )
        assertNull(totalPathDistanceMeters(hops))
        assertEquals(listOf("Ghost"), repeatersWithoutLocation(hops))
    }
}
