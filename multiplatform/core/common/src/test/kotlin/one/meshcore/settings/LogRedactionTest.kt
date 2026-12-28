package one.meshcore.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LogRedactionTest {
    @Test
    fun publicKeyHexTakesLowercasePrefix() {
        val key = byteArrayOf(
            0x8B.toByte(),
            0x33,
            0x87.toByte(),
            0xE9.toByte(),
            0xC5.toByte(),
            0xCD.toByte(),
            0xEA.toByte(),
        )
        assertEquals("8b3387e9c5cd", LogRedaction.publicKeyHex(key))
        assertEquals("8b3387", LogRedaction.publicKeyHex(key, prefixLength = 3))
    }

    @Test
    fun nodeNameMasksAllShortNames() {
        assertEquals("***", LogRedaction.nodeName(""))
        assertEquals("***", LogRedaction.nodeName("ab"))
        assertEquals("***", LogRedaction.nodeName("abc"))
    }

    @Test
    fun nodeNameKeepsFirstThreeCharsForLongerNames() {
        assertEquals("abc***", LogRedaction.nodeName("abcd"))
        assertEquals("mes***", LogRedaction.nodeName("mesh-testing"))
    }

    @Test
    fun cliCommandDropsPasswordAndSensitiveSetValuesAcrossWhitespace() {
        assertEquals("password [REDACTED]", LogRedaction.cliCommand("password secret123"))
        assertEquals("set password [REDACTED]", LogRedaction.cliCommand("set password hunter2"))
        assertEquals("PASSWORD [REDACTED]", LogRedaction.cliCommand("PASSWORD abc"))
        assertEquals("set password [REDACTED]", LogRedaction.cliCommand("  set   password   s3cr3t  "))
        assertEquals("set pin [REDACTED]", LogRedaction.cliCommand("set pin 123456"))
        assertEquals("set wifi.pwd [REDACTED]", LogRedaction.cliCommand("set\twifi.pwd hunter2"))
        assertEquals("set wifi.password [REDACTED]", LogRedaction.cliCommand("set wifi.password hunter2"))
        assertEquals("set guest.password [REDACTED]", LogRedaction.cliCommand("set guest.password guestpw"))
        assertEquals("set admin.password [REDACTED]", LogRedaction.cliCommand("set admin.password adminpw"))
        assertEquals("set prv.key [REDACTED]", LogRedaction.cliCommand("set prv.key deadbeef"))
        assertEquals("set bridge.secret [REDACTED]", LogRedaction.cliCommand("set bridge.secret tok"))
        assertEquals("set ro.password [REDACTED]", LogRedaction.cliCommand("set ro.password openSesame"))
        assertEquals("set ro.password [REDACTED]", LogRedaction.cliCommand("set ro.password correct horse battery"))
        assertEquals("SET RO.PASSWORD [REDACTED]", LogRedaction.cliCommand("SET RO.PASSWORD secret"))
        assertEquals("set ro.password", LogRedaction.cliCommand("set ro.password"))
        assertEquals("get ro.password", LogRedaction.cliCommand("get ro.password"))
    }

    @Test
    fun cliResponseRedactsSensitiveGetOutputsAndKeyDumps() {
        assertEquals(
            "> [REDACTED]",
            LogRedaction.cliResponse("> deadbeef1234", command = "get prv.key"),
        )
        assertEquals(
            "[REDACTED]",
            LogRedaction.cliResponse("hunter2", command = "get wifi.pwd"),
        )
        assertEquals(
            "> [REDACTED]",
            LogRedaction.cliResponse("> " + "ab".repeat(32)),
        )
        assertEquals(
            "wifi.password = [REDACTED]",
            LogRedaction.cliResponse("wifi.password = hunter2"),
        )
        assertEquals("ok", LogRedaction.cliResponse("ok", command = "get name"))
    }

    @Test
    fun persistentLoggerSkipsEntryCreationWhenDisabled() {
        var idCalls = 0
        var nowCalls = 0
        var recorded = 0
        val logger = PersistentLogger(
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job()),
            category = "Test",
            now = {
                nowCalls++
                1L
            },
            newId = {
                idCalls++
                one.meshcore.model.Uuid.random()
            },
            isEnabled = { false },
            record = { recorded++ },
        )

        logger.warning("dropped while disabled")

        assertEquals(0, idCalls)
        assertEquals(0, nowCalls)
        assertEquals(0, recorded)
    }

    @Test
    fun cliCommandTruncatesLongNonPasswordCommands() {
        assertEquals("get name", LogRedaction.cliCommand("get name"))
        val long = "a".repeat(45)
        assertEquals("a".repeat(40) + "...", LogRedaction.cliCommand(long))
    }

    @Test
    fun passwordPlaceholderConstant() {
        assertEquals("[REDACTED]", LogRedaction.PASSWORD_PLACEHOLDER)
    }

    @Test
    fun nodeNameAndCliCommandCountSwiftCharacters() {
        val fire = scalar(0x1F525)
        val flag = scalar(0x1F1FA) + scalar(0x1F1F8)
        val acute = "e\u0301"
        assertEquals("***", LogRedaction.nodeName(fire.repeat(2)))
        assertEquals("***", LogRedaction.nodeName(flag))
        assertEquals("***", LogRedaction.nodeName(acute.repeat(3)))
        assertEquals(fire.repeat(3) + "***", LogRedaction.nodeName(fire.repeat(4)))
        assertEquals(acute.repeat(3) + "***", LogRedaction.nodeName(acute.repeat(4)))
        assertEquals(fire.repeat(40), LogRedaction.cliCommand(fire.repeat(40)))
        assertEquals(fire.repeat(40) + "...", LogRedaction.cliCommand(fire.repeat(41)))
    }

    @Test
    fun redactTextScrubsChannelSecretsAndMeshcoreUrisWhilePreservingUuids() {
        val secret32 = "0123456789abcdef0123456789abcdef"
        val uuid = "550e8400-e29b-41d4-a716-446655440000"
        val redacted = LogRedaction.redactText(
            "radio=$uuid secret_raw=$secret32 uri=meshcore://channel?name=ops&psk=topsecret123",
        )
        assertEquals(
            "radio=$uuid secret_raw=[REDACTED] uri=meshcore://channel?name=ops&psk=[REDACTED]",
            redacted,
        )
    }

    @Test
    fun matchesSharedRedactionVectorsFixture() {
        val root = Json.parseToJsonElement(loadFixture("logging/redaction-vectors.json")).jsonObject

        val cliCommands = root.getValue("cli_command").jsonArray
        val cliResponses = root.getValue("cli_response").jsonArray
        val redactTexts = root.getValue("redact_text").jsonArray
        val nodeNames = root.getValue("node_name").jsonArray

        assertTrue(cliCommands.isNotEmpty())
        assertTrue(cliResponses.isNotEmpty())
        assertTrue(redactTexts.isNotEmpty())
        assertTrue(nodeNames.isNotEmpty())

        for (entry in cliCommands) {
            val obj = entry.jsonObject
            val label = obj.getValue("label").jsonPrimitive.content
            val input = obj.getValue("input").jsonPrimitive.content
            val expected = obj.getValue("expected").jsonPrimitive.content
            assertEquals(expected, LogRedaction.cliCommand(input), label)
        }

        for (entry in cliResponses) {
            val obj = entry.jsonObject
            val label = obj.getValue("label").jsonPrimitive.content
            val response = obj.getValue("response").jsonPrimitive.content
            val command = obj["command"]?.jsonPrimitive?.contentOrNull
            val maxGraphemes = obj.getValue("max_graphemes").jsonPrimitive.int
            val expected = obj.getValue("expected").jsonPrimitive.content
            assertEquals(
                expected,
                LogRedaction.cliResponse(response, command = command, maxGraphemes = maxGraphemes),
                label,
            )
        }

        for (entry in redactTexts) {
            val obj = entry.jsonObject
            val label = obj.getValue("label").jsonPrimitive.content
            val input = obj.getValue("input").jsonPrimitive.content
            val expected = obj.getValue("expected").jsonPrimitive.content
            assertEquals(expected, LogRedaction.redactText(input), label)
            assertEquals(expected, LogRedaction.redactText(expected), "$label (idempotent)")
        }

        for (entry in nodeNames) {
            val obj = entry.jsonObject
            val label = obj.getValue("label").jsonPrimitive.content
            val input = obj.getValue("input").jsonPrimitive.content
            val expected = obj.getValue("expected").jsonPrimitive.content
            assertEquals(expected, LogRedaction.nodeName(input), label)
        }
    }

    private fun loadFixture(relativePath: String): String {
        val fromProp = System.getProperty("mc1.repoFixturesDir")
            ?.let { File(it, relativePath) }
            ?.takeIf { it.isFile }
        val candidates = listOf(
            File("fixtures/$relativePath"),
            File("../fixtures/$relativePath"),
            File("../../fixtures/$relativePath"),
            File("../../../fixtures/$relativePath"),
        )
        val file = fromProp
            ?: candidates.firstOrNull { it.isFile }
            ?: error("Could not locate fixtures/$relativePath from ${File(".").absolutePath}")
        return file.readText()
    }

    private fun scalar(codePoint: Int): String {
        val value = codePoint - 0x10000
        val high = ((value shr 10) + 0xD800).toChar()
        val low = ((value and 0x3FF) + 0xDC00).toChar()
        return "$high$low"
    }
}
