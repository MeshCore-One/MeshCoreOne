package one.meshcore.backup

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import one.meshcore.model.MessageDirection
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.roundTripBackupJsonObjectViaRust
import one.meshcore.testing.backup.buildBackupFixtureJson
import one.meshcore.testing.backup.loadBackupFixture
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MessageReactionBackupTest {
    @Test
    fun reactionFieldsRoundTripAndALegacyRowOmitsThem() {
        val target = Uuid.normalized("D0000000-0000-0000-0000-000000000001")
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
        val device = testDeviceDto(radioID = radioId)
        val message = ChatFixtures.message(direction = MessageDirection.OUTGOING).copy(
            radioID = radioId,
            reactionTargetMessageID = target,
            reactionSenderName = "Ada",
        )
        val exported = roundTripBackupJsonObjectViaRust(
            buildBackupFixtureJson(devices = listOf(device), messages = listOf(message)),
        )
        val roundTripped = exported.getValue("messages").jsonArray.single().jsonObject
        assertEquals(target.value, roundTripped["reactionTargetMessageID"]?.jsonPrimitive?.content)
        assertEquals("Ada", roundTripped["reactionSenderName"]?.jsonPrimitive?.content)

        val legacyMessage = message.copy(reactionTargetMessageID = null, reactionSenderName = null)
        val legacyExported = roundTripBackupJsonObjectViaRust(
            buildBackupFixtureJson(devices = listOf(device), messages = listOf(legacyMessage)),
        )
        val legacyRow = legacyExported.getValue("messages").jsonArray.single().jsonObject
        assertNull(legacyRow["reactionTargetMessageID"])
        assertNull(legacyRow["reactionSenderName"])
        assertFalse(legacyRow.getValue("text").jsonPrimitive.content.isEmpty())
    }
}

class TextRulesBackupTest {
    @Test
    fun backupNeverCarriesInstallationLocalRulesIdentitiesOrOverrides() = runBlocking {
        TestRustRuntime("mc1-text-rules-backup-").use { runtime ->
            runtime.stageAndCommitBackupJson(loadBackupFixture("full-envelope.json"))
            val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
            val storedContact = runtime.contactStore.fetchContacts(radioId).single()
            assertNotNull(storedContact.textRulesId, "commit must mint installation-local textRulesId")

            val exported = runtime.exportBackupJson()
            assertFalse("textRules" in exported, "exported backup must not carry installation-local textRules fields")
        }
    }
}
