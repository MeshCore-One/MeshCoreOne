package one.meshcore.remotenode

import kotlinx.coroutines.runBlocking
import one.meshcore.model.ContactType
import one.meshcore.rust.CliWireReply
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SensorSettingsResponseParserTest {
    @Test
    fun setSensorSettingSendsSingleRttWithoutReadbackGet() = runBlocking {
        val radioPk = ByteArray(32) { 0x41 }
        val sensorPk = testPublicKey()
        val radioId = testUuid(81)
        val contact = testContactDto(
            id = testUuid(83),
            radioID = radioId,
            publicKey = sensorPk,
            name = "Sensor",
            typeRawValue = ContactType.SENSOR.raw,
        )
        val link = TestMeshLink(publicKey = radioPk, initialContacts = listOf(contact)).apply {
            onSendCommand = { _, body ->
                val reply = if (body.length > 3 && body[2] == '|') body.substring(0, 3) + "ok" else "ok"
                CliWireReply.Reply(reply)
            }
        }
        TestRustRuntime("mc1-sensor-set-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = radioPk)),
                contacts = listOf(contact),
            )
            val connectedRadioId = runtime.connectLink(link)
            val store = runtime.remoteAdminTargetStore
            val passwords = InMemoryNodePasswordStore()
            val remote = RemoteNodeService(store, passwords, this, runtime.host)
            val cli = NodeCliCoordinator(store, runtime.host)
            val service = SensorAdminService(remote, cli, store, passwords, runtime.host)
            val session = service.connectSensor(connectedRadioId, contact, "admin", SensorLogin())

            val updated = service.setSensorSetting(session.id, SensorSetting("gps", "0"), "1")

            assertEquals(SensorSetting("gps", "1"), updated)
            val commands = link.sendCommandCalls.map { it.second }
            assertEquals(1, commands.size)
            assertTrue(commands.single().endsWith("sensor set gps 1"))
            assertTrue(commands.none { it.contains("sensor get") })
        }
    }

    @Test
    fun uppercaseRebootReturnsUnknownCommandWithoutDisconnectingWhileLowercaseReboots() = runBlocking {
        val radioPk = ByteArray(32) { 0x42 }
        val sensorPk = testPublicKey()
        val radioId = testUuid(84)
        val contact = testContactDto(
            id = testUuid(85),
            radioID = radioId,
            publicKey = sensorPk,
            name = "Sensor",
            typeRawValue = ContactType.SENSOR.raw,
        )
        val link = TestMeshLink(publicKey = radioPk, initialContacts = listOf(contact)).apply {
            onSendCommand = { _, body ->
                val stripped = if (body.length > 3 && body[2] == '|') body.substring(3) else body
                val prefix = if (body.length > 3 && body[2] == '|') body.substring(0, 3) else ""
                when (stripped) {
                    "REBOOT" -> CliWireReply.Reply("${prefix}Unknown command")
                    "reboot" -> CliWireReply.AckOnly(suggestedTimeoutMs = 100u)
                    else -> CliWireReply.Reply("${prefix}ok")
                }
            }
        }
        TestRustRuntime("mc1-sensor-reboot-case-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = radioPk)),
                contacts = listOf(contact),
            )
            val connectedRadioId = runtime.connectLink(link)
            val store = runtime.remoteAdminTargetStore
            val passwords = InMemoryNodePasswordStore()
            val remote = RemoteNodeService(store, passwords, this, runtime.host)
            val cli = NodeCliCoordinator(store, runtime.host)
            val service = SensorAdminService(remote, cli, store, passwords, runtime.host)
            val session = service.connectSensor(connectedRadioId, contact, "admin", SensorLogin())

            val upperReply = service.sendRawCommand(session.id, "REBOOT")
            assertEquals("Unknown command", upperReply)
            assertNotNull(service.getConnectedSession(connectedRadioId, sensorPk.copyOfRange(0, 6)))

            val lowerReply = service.sendRawCommand(session.id, "reboot")
            assertEquals("", lowerReply)
            assertNull(service.getConnectedSession(connectedRadioId, sensorPk.copyOfRange(0, 6)))
        }
    }

    @Test
    fun listParsesTruncatedValueWithInlineNextPageAt143Bytes() {
        val header = "2 vars"
        val value = "v".repeat(143 - header.length - 1 - "key=".length)
        val response = "$header\nkey=$value... next:1"

        val page = SensorSettingsResponseParser.list(response, offset = 0)

        assertEquals(
            SensorSettingsResponseParser.Page(
                total = 2,
                settings = listOf(SensorSetting("key", value)),
                next = 1,
            ),
            page,
        )
    }

    @Test
    fun listParsesTruncatedKeyWithoutSeparatorAt143Bytes() {
        val singleHeader = "1 vars"
        val key = "k".repeat(143 - singleHeader.length - 1)
        val single = SensorSettingsResponseParser.list("$singleHeader\n$key", offset = 0)
        assertEquals(
            SensorSettingsResponseParser.Page(
                total = 1,
                settings = listOf(SensorSetting(key, "")),
                next = null,
            ),
            single,
        )

        val pagedHeader = "2 vars"
        val pagedKey = "k".repeat(143 - pagedHeader.length - 1)
        val paged = SensorSettingsResponseParser.list("$pagedHeader\n$pagedKey... next:1", offset = 0)
        assertEquals(
            SensorSettingsResponseParser.Page(
                total = 2,
                settings = listOf(SensorSetting(pagedKey, "")),
                next = 1,
            ),
            paged,
        )
    }

    @Test
    fun listRejectsNonTruncatedLineWithoutSeparator() {
        assertFailsWith<RemoteNodeError.InvalidResponse> {
            SensorSettingsResponseParser.list("1 vars\nno_equals\n", offset = 0)
        }
        val header = "1 vars"
        val shortKey = "k".repeat(143 - header.length - 2)
        assertFailsWith<RemoteNodeError.InvalidResponse> {
            SensorSettingsResponseParser.list("$header\n$shortKey", offset = 0)
        }
    }

    @Test
    fun listRespectsUtf8ByteOffsetForInlineNextPage() {
        val header = "2 vars"
        val value = "é".repeat(67)
        val page = SensorSettingsResponseParser.list("$header\nk=$value... next:1", offset = 0)
        assertEquals(
            SensorSettingsResponseParser.Page(
                total = 2,
                settings = listOf(SensorSetting("k", value)),
                next = 1,
            ),
            page,
        )
    }
}
