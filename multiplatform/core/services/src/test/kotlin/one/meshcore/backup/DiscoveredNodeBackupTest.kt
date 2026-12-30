package one.meshcore.backup

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import one.meshcore.chat.reactions.ReactionParser
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.roundTripBackupJsonObjectViaRust
import one.meshcore.testing.backup.buildBackupFixtureJson
import one.meshcore.testing.backup.loadBackupFixture
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MessageReactionBackupTest {
    @Test
    fun reactionFieldsRoundTripAndALegacyRowOmitsThem() {
        val targetId = Uuid.normalized("D0000000-0000-0000-0000-000000000001")
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
        val contactId = Uuid.normalized("B0000000-0000-0000-0000-000000000001")
        val device = testDeviceDto(radioID = radioId)
        val contact = testContactDto(id = contactId, radioID = radioId, name = "Bob")
        val targetMessage = ChatFixtures.message(
            id = targetId,
            text = "Hello",
            direction = MessageDirection.INCOMING,
            status = MessageStatus.Received,
            contactID = contactId,
        ).copy(radioID = radioId)
        val legacyCarrier = ChatFixtures.message(
            text = ReactionParser.buildDmReactionText("👍", targetMessage.text, targetMessage.timestamp),
            direction = MessageDirection.OUTGOING,
            status = MessageStatus.DM_SENT,
            contactID = contactId,
        ).copy(
            radioID = radioId,
            reactionTargetMessageID = targetId,
            reactionSenderName = "Ada",
        )
        val exported = roundTripBackupJsonObjectViaRust(
            buildBackupFixtureJson(
                devices = listOf(device),
                contacts = listOf(contact),
                messages = listOf(targetMessage, legacyCarrier),
            ),
        )
        val survivingMessage = exported.getValue("messages").jsonArray.single().jsonObject
        assertEquals(targetId.value, survivingMessage["id"]?.jsonPrimitive?.content)
        val liftedReaction = exported.getValue("reactions").jsonArray.single().jsonObject
        assertEquals(targetId.value, liftedReaction["messageID"]?.jsonPrimitive?.content)
        assertEquals("👍", liftedReaction["emoji"]?.jsonPrimitive?.content)
        assertEquals("Ada", liftedReaction["senderName"]?.jsonPrimitive?.content)

        val legacyMessage = targetMessage.copy(reactionTargetMessageID = null, reactionSenderName = null)
        val legacyExported = roundTripBackupJsonObjectViaRust(
            buildBackupFixtureJson(
                devices = listOf(device),
                contacts = listOf(contact),
                messages = listOf(legacyMessage),
            ),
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
