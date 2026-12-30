package one.meshcore.backup

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import one.meshcore.rust.previewBackupJsonViaRust
import one.meshcore.rust.roundTripBackupJsonObjectViaRust
import one.meshcore.testing.backup.backupJson
import one.meshcore.testing.backup.loadBackupFixture
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackupChatPinTest {
    @Test
    fun missingAndNullPinsInheritLegacyFavorites() {
        families.forEach { family ->
            listOf(null, JsonNull).forEach { pin ->
                assertTrue(roundTripRow(family, pin, JsonPrimitive(true)).pin(family))
                assertFalse(roundTripRow(family, pin, JsonPrimitive(false)).pin(family))
            }
        }
    }

    @Test
    fun explicitPinsTakePrecedenceAndRoundTrip() {
        families.forEach { family ->
            assertFalse(roundTripRow(family, JsonPrimitive(false), JsonPrimitive(true)).pin(family))
            assertTrue(roundTripRow(family, JsonPrimitive(true), JsonPrimitive(false)).pin(family))
        }
    }

    @Test
    fun channelAndRoomMissingOrNullLegacyFavoritesDefaultToFalse() {
        families.filterNot { it == "contacts" }.forEach { family ->
            listOf(null, JsonNull).forEach { favorite ->
                assertFalse(roundTripRow(family, null, favorite).pin(family))
            }
        }
    }

    @Test
    fun malformedLegacyFlagsFailInsteadOfLosingThePin() {
        families.forEach { family ->
            invalidFlags.forEach { flag ->
                assertFailsWith<AppBackupError.InvalidFile> {
                    previewBackupJsonViaRust(modifiedRowJson(family, null, flag))
                }
                assertFailsWith<AppBackupError.InvalidFile> {
                    previewBackupJsonViaRust(modifiedRowJson(family, flag, JsonPrimitive(true)))
                }
            }
        }
    }

    private fun modifiedRowJson(family: String, pin: JsonElement?, favorite: JsonElement?): String {
        val root = backupJson.parseToJsonElement(loadBackupFixture("full-envelope.json")).jsonObject
        val row = root.getValue(family).jsonArray.single().jsonObject.toMutableMap()
        row.remove("isPinned")
        row.remove("isFavorite")
        pin?.let { row["isPinned"] = it }
        favorite?.let { row["isFavorite"] = it }
        return JsonObject(root + (family to JsonArray(listOf(JsonObject(row))))).toString()
    }

    private fun roundTripRow(family: String, pin: JsonElement?, favorite: JsonElement?): JsonObject =
        roundTripBackupJsonObjectViaRust(modifiedRowJson(family, pin, favorite))

    private fun JsonObject.pin(family: String): Boolean {
        val exportedFamily = if (family == "remoteNodeSessions") "roomMemberships" else family
        return getValue(exportedFamily).jsonArray.single().jsonObject.getValue("isPinned").jsonPrimitive.boolean
    }

    private val invalidFlags = listOf(
        JsonPrimitive("true"),
        JsonPrimitive("false"),
        JsonPrimitive(1),
        JsonArray(emptyList()),
        JsonObject(emptyMap()),
    )

    private val families = listOf("contacts", "channels", "remoteNodeSessions")
}
