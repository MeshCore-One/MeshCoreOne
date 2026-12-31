package one.meshcore.backup

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import one.meshcore.chat.reactions.ReactionParser
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.roundTripBackupJsonObjectViaRust
import one.meshcore.testing.backup.backupJson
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
import kotlin.test.assertTrue

class MessageReactionBackupTest {
    @Test
    fun reactionFieldsRoundTripAndALegacyRowOmitsThem() {
        val targetId = Uuid.normalized("30000000-0000-0000-0000-000000000001")
        val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
        val contactId = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
        val carrierId = Uuid.normalized("30000000-0000-0000-0000-000000000099")
        val root = backupJson.parseToJsonElement(loadBackupFixture("full-envelope.json")).jsonObject
        val existingMessages = root.getValue("messages").jsonArray
        val carrierText = ReactionParser.buildDmReactionText("👍", "Hello", 1_700_000_100L)
        val legacyCarrierRow = JsonObject(
            mapOf(
                "id" to JsonPrimitive(carrierId.value),
                "radioID" to JsonPrimitive(radioId.value),
                "contactID" to JsonPrimitive(contactId.value),
                "text" to JsonPrimitive(carrierText),
                "timestamp" to JsonPrimitive(1_700_000_101L),
                "createdAt" to JsonPrimitive(1_700_000_101.0),
                "sortDate" to JsonPrimitive(1_700_000_101.0),
                "direction" to JsonPrimitive(1),
                "status" to JsonPrimitive(1),
                "textType" to JsonPrimitive(0),
                "pathLength" to JsonPrimitive(0),
                "heardRepeats" to JsonPrimitive(0),
                "sendCount" to JsonPrimitive(1),
                "retryAttempt" to JsonPrimitive(0),
                "maxRetryAttempts" to JsonPrimitive(0),
                "linkPreviewFetched" to JsonPrimitive(false),
                "containsSelfMention" to JsonPrimitive(false),
                "mentionSeen" to JsonPrimitive(false),
                "failureSeen" to JsonPrimitive(false),
                "timestampCorrected" to JsonPrimitive(false),
                "regionScopeMatches" to JsonArray(emptyList()),
                "reactionTargetMessageID" to JsonPrimitive(targetId.value),
                "reactionSenderName" to JsonPrimitive("Ada"),
            ),
        )
        val updatedManifest = JsonObject(
            root.getValue("manifest").jsonObject + ("messageCount" to JsonPrimitive(existingMessages.size + 1)),
        )
        val exported = roundTripBackupJsonObjectViaRust(
            JsonObject(
                root + mapOf(
                    "manifest" to updatedManifest,
                    "messages" to JsonArray(existingMessages + legacyCarrierRow),
                ),
            ).toString(),
        )
        val exportedMessages = exported.getValue("messages").jsonArray.map { it.jsonObject }
        assertTrue(exportedMessages.none { it["id"]?.jsonPrimitive?.content == carrierId.value })
        val canonicalTargetId = exportedMessages
            .first { it["text"]?.jsonPrimitive?.content == "Hello" }
            .getValue("id").jsonPrimitive.content
        val liftedReaction = exported.getValue("reactions").jsonArray
            .map { it.jsonObject }
            .firstOrNull {
                it["messageID"]?.jsonPrimitive?.content == canonicalTargetId &&
                    it["senderName"]?.jsonPrimitive?.content == "Ada"
            }
        assertNotNull(liftedReaction)
        assertEquals("👍", liftedReaction["emoji"]?.jsonPrimitive?.content)
        assertEquals("Ada", liftedReaction["senderName"]?.jsonPrimitive?.content)

        val device = testDeviceDto(radioID = radioId)
        val contact = testContactDto(id = contactId, radioID = radioId, name = "Bob")
        val targetMessage = ChatFixtures.message(
            id = targetId,
            text = "Hello",
            direction = MessageDirection.INCOMING,
            status = MessageStatus.Received,
            contactID = contactId,
        ).copy(radioID = radioId)
        val cleanExported = roundTripBackupJsonObjectViaRust(
            buildBackupFixtureJson(
                devices = listOf(device),
                contacts = listOf(contact),
                messages = listOf(targetMessage),
            ),
        )
        val cleanRow = cleanExported.getValue("messages").jsonArray.single().jsonObject
        assertNull(cleanRow["reactionTargetMessageID"])
        assertNull(cleanRow["reactionSenderName"])
        assertFalse(cleanRow.getValue("text").jsonPrimitive.content.isEmpty())
    }
}

class TextRulesBackupTest {
    @Test
    fun backupNeverCarriesInstallationLocalRulesIdentitiesOrOverrides() = runBlocking {
        TestRustRuntime("mc1-text-rules-backup-").use { runtime ->
            runtime.stageAndCommitBackupJson(loadBackupFixture("full-envelope.json"))
            val radioId = runtime.deviceStore.fetchDevices().single().radioID
            val storedContact = runtime.contactStore.fetchContacts(radioId).single()
            assertNotNull(storedContact.textRulesId, "commit must mint installation-local textRulesId")

            val exported = backupJson.parseToJsonElement(runtime.exportBackupJson()).jsonObject
            assertTrue(exported.getValue("textRules").jsonArray.isEmpty())
            val exportedContact = exported.getValue("contacts").jsonArray.single().jsonObject
            assertFalse("textRulesId" in exportedContact)
            assertFalse("textRulesOverride" in exportedContact)
        }
    }
}
