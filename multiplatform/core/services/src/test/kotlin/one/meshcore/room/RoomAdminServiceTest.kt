package one.meshcore.room

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.backup.RoomMembershipDto
import one.meshcore.model.ContactType
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.remotenode.NodeCliCoordinator
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.testPublicKey
import one.meshcore.remotenode.testUuid
import one.meshcore.rust.CliWireReply
import one.meshcore.rust.StatusWireReply
import one.meshcore.rust.TelemetryWireReply
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testRemoteAdminTargetDto
import one.meshcore.testing.testRoomMembershipDto
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RoomAdminServiceTest {

    @Test
    fun requestStatusReturnsTheRoomFrameUntouched() = runBlocking {
        val radioPk = ByteArray(32) { 0x31 }
        val roomPk = testPublicKey()
        val contact = cliContact()
        val link = TestMeshLink(publicKey = radioPk, initialContacts = listOf(contact)).apply {
            onRequestStatus = { _, _ ->
                StatusWireReply.RawPayload(TestMeshLink.roomStatusPayload(postedCount = 42, postPushCount = 7))
            }
        }
        TestRustRuntime("mc1-room-status-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = radioPk)),
                contacts = listOf(contact),
                roomMemberships = listOf(sampleMembership(publicKey = roomPk)),
            )
            val radioId = runtime.connectLink(link)
            val service =
                RoomAdminService(runtime.roomMembershipStore, runtime.remoteAdminTargetStore, engine = runtime.host)

            val status = service.requestStatus(SESSION_ID)

            assertEquals("roomServer", status.layout)
            assertEquals(42, status.roomServerPostedCount)
            assertEquals(7, status.roomServerPostPushCount)
            assertContentEquals(roomPk, link.requestStatusCalls.single())
        }
    }

    @Test
    fun requestTelemetryDelegates() = runBlocking {
        val radioPk = ByteArray(32) { 0x32 }
        val roomPk = testPublicKey()
        val contact = cliContact()
        val link = TestMeshLink(publicKey = radioPk, initialContacts = listOf(contact)).apply {
            onRequestTelemetry = { _, _ ->
                TelemetryWireReply.RawLpp(byteArrayOf(0x01, 0x74, 0x01, 0x90.toByte()))
            }
        }
        TestRustRuntime("mc1-room-telem-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = radioPk)),
                contacts = listOf(contact),
                roomMemberships = listOf(sampleMembership(publicKey = roomPk)),
            )
            val radioId = runtime.connectLink(link)
            val service =
                RoomAdminService(runtime.roomMembershipStore, runtime.remoteAdminTargetStore, engine = runtime.host)

            val response = service.requestTelemetry(SESSION_ID)

            assertContentEquals(roomPk, link.requestTelemetryCalls.single())
            assertContentEquals(roomPk.copyOf(6), response.publicKeyPrefix.toByteArray())
            assertTrue(response.rawData.isNotEmpty())
        }
    }

    @Test
    fun requestStatusUnknownSessionThrows() = runTest {
        TestRustRuntime("mc1-room-unknown-").use { runtime ->
            val service =
                RoomAdminService(runtime.roomMembershipStore, runtime.remoteAdminTargetStore, engine = runtime.host)
            assertFailsWith<RoomServerError.SessionNotFound> { service.requestStatus(SESSION_ID) }
        }
    }

    @Test
    fun sendCommandRequiresAdmin() = runBlocking {
        val radioPk = ByteArray(32) { 0x33 }
        val roomPk = testPublicKey()
        val contact = cliContact()
        val link = TestMeshLink(publicKey = radioPk, initialContacts = listOf(contact))
        TestRustRuntime("mc1-room-noadmin-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = radioPk)),
                contacts = listOf(contact),
                roomMemberships = listOf(
                    sampleMembership(
                        publicKey = roomPk,
                        permissionLevel = RoomPermissionLevel.READ_WRITE,
                    ),
                ),
            )
            runtime.connectLink(link)
            val cli = NodeCliCoordinator(runtime.remoteAdminTargetStore, runtime.host)
            val service =
                RoomAdminService(runtime.roomMembershipStore, runtime.remoteAdminTargetStore, cli, runtime.host)

            assertFailsWith<RemoteNodeError.PermissionDenied> {
                service.sendCommand(SESSION_ID, RoomSettingCommand.GET_GUEST_PASSWORD)
            }
            assertTrue(link.sendCommandCalls.isEmpty())
        }
    }

    @Test
    fun sendCommandAllowedForAdmin() = runBlocking {
        val radioPk = ByteArray(32) { 0x34 }
        val roomPk = testPublicKey()
        val contact = cliContact()
        val link = TestMeshLink(publicKey = radioPk, initialContacts = listOf(contact)).apply {
            onSendCommand = { _, body ->
                val reply = if (body.length > 3 && body[2] == '|') body.substring(0, 3) + "ok" else "ok"
                CliWireReply.Reply(reply)
            }
        }
        TestRustRuntime("mc1-room-admin-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = radioPk)),
                contacts = listOf(contact),
                remoteAdminTargets = listOf(
                    testRemoteAdminTargetDto(
                        id = SESSION_ID,
                        radioID = RADIO_ID,
                        publicKey = roomPk,
                        name = "Test Room",
                        role = RemoteNodeRole.ROOM_SERVER,
                        permissionLevel = RoomPermissionLevel.ADMIN,
                    ),
                ),
            )
            runtime.connectLink(link)
            val cli = NodeCliCoordinator(runtime.remoteAdminTargetStore, runtime.host)
            val service =
                RoomAdminService(runtime.roomMembershipStore, runtime.remoteAdminTargetStore, cli, runtime.host)

            val response = service.sendRawCommand(SESSION_ID, RoomSettingCommand.setAllowReadOnly(true))
            assertEquals("ok", response)
            assertTrue(link.sendCommandCalls.single().second.endsWith("set allow.read.only on"))
        }
    }

    private fun sampleMembership(
        publicKey: ByteArray = testPublicKey(),
        permissionLevel: RoomPermissionLevel = RoomPermissionLevel.READ_WRITE,
    ): RoomMembershipDto = testRoomMembershipDto(
        id = SESSION_ID,
        radioID = RADIO_ID,
        publicKey = publicKey,
        name = "Test Room",
        isConnected = true,
        permissionLevel = permissionLevel,
    )

    private fun cliContact(): ContactDto = testContactDto(
        id = testUuid(50),
        radioID = RADIO_ID,
        publicKey = testPublicKey(),
        name = "Room",
        typeRawValue = ContactType.ROOM.raw,
    )

    private companion object {
        val SESSION_ID: Uuid = testUuid(1)
        val RADIO_ID: Uuid = testUuid(99)
    }
}

class RoomMessageDedupTest {
    private companion object {
        val AUTHOR = author("AABBCCDD")
        const val TS: UInt = 1_702_500_000u

        fun author(hex: String): ByteArray = assertNotNull(decodeHex(hex))

        fun key(ts: UInt, author: ByteArray, text: String): String =
            RoomMessageDedup.generateDeduplicationKey(ts, author, text)
    }

    @Test
    fun producesConsistentKeys() {
        assertEquals(key(TS, AUTHOR, "Hello world"), key(TS, AUTHOR, "Hello world"))
    }

    @Test
    fun differsForDifferentContent() {
        assertNotEquals(key(TS, AUTHOR, "Hello"), key(TS, AUTHOR, "World"))
    }

    @Test
    fun differsForDifferentTimestamps() {
        assertNotEquals(key(1_702_500_000u, AUTHOR, "Same text"), key(1_702_500_001u, AUTHOR, "Same text"))
    }

    @Test
    fun differsForDifferentAuthors() {
        assertNotEquals(key(TS, author("AABBCCDD"), "Same text"), key(TS, author("11223344"), "Same text"))
    }

    @Test
    fun matchesFrozenVectors() {
        assertEquals("1702500000-AABBCCDD-64EC88CA", key(1_702_500_000u, author("AABBCCDD"), "Hello world"))
        assertEquals("1720000000-A1B2C3D4-8C27BB5A", key(1_720_000_000u, author("A1B2C3D4"), "gm all"))
    }

    @Test
    fun emptyTextAndZeroInputsProduceTheWellKnownHashPrefix() {
        assertEquals("0-00000000-E3B0C442", key(0u, author("00000000"), ""))
    }

    @Test
    fun maxTimestampRendersUnsignedWithoutOverflow() {
        assertEquals("4294967295-FFFFFFFF-BA44E9D4", key(4_294_967_295u, author("FFFFFFFF"), "🔐 secure 密码"))
    }
}
