package one.meshcore.remotenode

import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.model.NotificationLevel
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.rust.roundTripBackupJsonObjectViaRust
import one.meshcore.testing.backup.buildBackupFixtureJson
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testRoomMembershipDto
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RemoteNodeDomainTest {

    @Test
    fun loginResultPermissionLevelHandlesSensorAndRoomRoles() {
        val admin = LoginResult(
            success = true,
            isAdmin = true,
            permissionLevel = RoomPermissionLevel.ADMIN,
            publicKeyPrefix = testPublicKey(),
        )
        assertEquals(RoomPermissionLevel.ADMIN, admin.permissionLevel)
        assertEquals(RoomPermissionLevel.ADMIN, admin.permissionLevel(RemoteNodeRole.SENSOR))

        val member = LoginResult(
            success = true,
            isAdmin = false,
            permissionLevel = RoomPermissionLevel.READ_WRITE,
            publicKeyPrefix = testPublicKey(),
        )
        assertEquals(RoomPermissionLevel.READ_WRITE, member.permissionLevel)
        assertEquals(RoomPermissionLevel.READ_WRITE, member.permissionLevel(RemoteNodeRole.ROOM_SERVER))
        assertEquals(RoomPermissionLevel.GUEST, member.permissionLevel(RemoteNodeRole.SENSOR))

        val guest = LoginResult(
            success = false,
            isAdmin = false,
            permissionLevel = RoomPermissionLevel.GUEST,
            publicKeyPrefix = testPublicKey(),
        )
        assertEquals(RoomPermissionLevel.GUEST, guest.permissionLevel)
    }

    @Test
    fun telemetryModesPackRoundTrip() {
        val modes = TelemetryModes(base = 1, location = 2, environment = 3)
        assertEquals((3 shl 4) or (2 shl 2) or 1, modes.packed)
        assertEquals(modes, TelemetryModes.fromPacked(modes.packed))
        assertEquals(
            TelemetryModes(base = 1, location = 0, environment = 1),
            TelemetryModes.masked(0b101, 0b100, 0b101),
        )
    }

    @Test
    fun sessionPrefixAndRoleHelpers() {
        val repeater = testSession(role = RemoteNodeRole.REPEATER, permissionLevel = RoomPermissionLevel.ADMIN)
        assertContentEquals(repeater.publicKey.copyOf(6), repeater.publicKeyPrefix)
        assertTrue(repeater.isRepeater)
        assertFalse(repeater.isRoom)
        assertTrue(repeater.isAdmin)

        val room = testRoomMembershipDto(permissionLevel = RoomPermissionLevel.READ_WRITE)
        assertTrue(room.canPost)
    }

    @Test
    fun sessionLocationSentinel() {
        val noGps = testSession().copy(latitude = 0.0, longitude = 0.0)
        assertFalse(noGps.hasLocation)
        assertNull(noGps.coordinate)

        val located = testSession().copy(latitude = 37.33, longitude = -122.03)
        assertTrue(located.hasLocation)
        assertEquals(NodeCoordinate(37.33, -122.03), located.coordinate)

        val invalid = testSession().copy(latitude = 200.0, longitude = 10.0)
        assertFalse(invalid.hasLocation)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun roomMembershipDtoBackupRoundTrip() {
        val dto = testRoomMembershipDto(
            radioID = testUuid(99),
            publicKey = testPublicKey(),
            permissionLevel = RoomPermissionLevel.ADMIN,
            lastSyncTimestamp = 42,
            lastMessageDate = 1_700_000_000.0,
            notificationLevel = NotificationLevel.MENTIONS_ONLY,
        )
        val exported = roundTripBackupJsonObjectViaRust(
            buildBackupFixtureJson(
                devices = listOf(testDeviceDto(radioID = dto.radioID)),
                roomMemberships = listOf(dto),
            ),
        ).getValue("roomMemberships").jsonArray.single().jsonObject
        assertContentEquals(dto.publicKey, Base64.decode(exported.getValue("publicKey").jsonPrimitive.content))
        assertEquals(dto.permissionLevel.raw, exported.getValue("permissionLevel").jsonPrimitive.int)
        assertEquals(dto.notificationLevel.raw, exported.getValue("notificationLevel").jsonPrimitive.int)
        assertEquals(
            (dto.lastMessageDate!! * 1_000.0).toLong(),
            exported.getValue("lastMessageDateMs").jsonPrimitive.long,
        )
    }

    @Test
    fun nodeStatusSnapshotDtoBackupRoundTrip() {
        val dto = NodeStatusSnapshotDto(
            id = testUuid(7),
            timestamp = 1_700_000_000.0,
            nodePublicKey = testPublicKey(),
            batteryMillivolts = 3850,
            uptimeSeconds = 3600,
            directDuplicates = 11,
            floodDuplicates = 22,
        )
        val exported = roundTripBackupJsonObjectViaRust(
            buildBackupFixtureJson(nodeStatusSnapshots = listOf(dto)),
        ).getValue("nodeStatusSnapshots").jsonArray.single().jsonObject
        assertEquals(dto.batteryMillivolts, exported.getValue("batteryMillivolts").jsonPrimitive.int)
        assertEquals(dto.uptimeSeconds, exported.getValue("uptimeSeconds").jsonPrimitive.long)
    }
}

class TelemetryConsumerTest {
    private fun point(channel: Int, type: LPPSensorType, value: LPPValue) = LPPDataPoint(channel, type, value)

    @Test
    fun displayablePointsDropChannelZeroKeepChannelOne() {
        val points = listOf(
            point(0, LPPSensorType.VOLTAGE, LPPValue.FloatValue(3.9)),
            point(1, LPPSensorType.VOLTAGE, LPPValue.FloatValue(4.0)),
            point(2, LPPSensorType.TEMPERATURE, LPPValue.FloatValue(21.0)),
        )
        val displayable = points.displayablePoints()
        assertEquals(listOf(1, 2), displayable.map { it.channel })
    }

    @Test
    fun aReadingWithNeitherNumbersNorAFixIsSkipped() {
        val digital = listOf(point(1, LPPSensorType.PRESENCE, LPPValue.Digital(true)))
        val channelZero = listOf(point(0, LPPSensorType.VOLTAGE, LPPValue.FloatValue(3.9)))
        val nullIsland = listOf(point(1, LPPSensorType.GPS, LPPValue.Gps(0.0, 0.0, 10.0)))
        assertNull(emptyList<LPPDataPoint>().telemetryReadingOrNull())
        assertNull(digital.telemetryReadingOrNull())
        assertNull(channelZero.telemetryReadingOrNull())
        assertNull(nullIsland.telemetryReadingOrNull())
    }

    @Test
    fun aGpsFixWithNoSensorsStillProducesAReading() {
        val reading = listOf(point(1, LPPSensorType.GPS, LPPValue.Gps(10.0, 20.0, 100.0))).telemetryReadingOrNull()
        assertEquals(0, reading?.entries?.size)
        assertEquals(10.0, reading?.location?.latitude)
        assertEquals(20.0, reading?.location?.longitude)
    }

    @Test
    fun snapshotEntriesKeepNumericPointsWithWireName() {
        val points = listOf(
            point(1, LPPSensorType.VOLTAGE, LPPValue.FloatValue(4.05)),
            point(1, LPPSensorType.ILLUMINANCE, LPPValue.Integer(320)),
            point(1, LPPSensorType.PRESENCE, LPPValue.Digital(true)),
            point(1, LPPSensorType.GPS, LPPValue.Gps(1.0, 2.0, 3.0)),
            point(0, LPPSensorType.VOLTAGE, LPPValue.FloatValue(9.9)),
        )
        val entries = points.telemetrySnapshotEntries()
        assertEquals(2, entries.size)
        assertEquals("Voltage", entries[0].type)
        assertEquals(4.05, entries[0].value)
        assertEquals("Illuminance", entries[1].type)
        assertEquals(320.0, entries[1].value)
    }

    @Test
    fun hasMultipleChannelsIgnoresChannelZero() {
        val single = listOf(
            point(0, LPPSensorType.VOLTAGE, LPPValue.FloatValue(3.9)),
            point(1, LPPSensorType.VOLTAGE, LPPValue.FloatValue(4.0)),
        )
        assertFalse(single.hasMultipleChannels())

        val multi = single + point(2, LPPSensorType.TEMPERATURE, LPPValue.FloatValue(20.0))
        assertTrue(multi.hasMultipleChannels())
    }

    @Test
    fun groupedByChannelSortsAscending() {
        val points = listOf(
            point(2, LPPSensorType.TEMPERATURE, LPPValue.FloatValue(20.0)),
            point(1, LPPSensorType.VOLTAGE, LPPValue.FloatValue(4.0)),
        )
        val grouped = points.groupedByChannel()
        assertEquals(listOf(1, 2), grouped.map { it.first })
    }

    @Test
    fun secondTemperatureOnSameChannelIsMcuByPositionNotValue() {
        val first = point(1, LPPSensorType.TEMPERATURE, LPPValue.FloatValue(20.0))
        val second = point(1, LPPSensorType.TEMPERATURE, LPPValue.FloatValue(20.0))
        val otherChannel = point(2, LPPSensorType.TEMPERATURE, LPPValue.FloatValue(21.0))
        val points = listOf(first, otherChannel, second)
        assertFalse(isMcuTemperatureAt(0, points))
        assertFalse(isMcuTemperatureAt(1, points))
        assertTrue(isMcuTemperatureAt(2, points))
    }
}
