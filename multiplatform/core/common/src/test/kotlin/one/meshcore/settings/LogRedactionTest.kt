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
}
