package one.meshcore.backup

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.rust.backup.toBackupImportResult
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.previewBackupJsonViaRust
import one.meshcore.rust.roundTripBackupJsonObjectViaRust
import one.meshcore.rust.roundTripBackupJsonViaRust
import one.meshcore.rust.stores.toDomainDto
import one.meshcore.testing.backup.BACKUP_FORMAT_CURRENT_VERSION
import one.meshcore.testing.backup.BACKUP_FORMAT_LEGACY_VERSION
import one.meshcore.testing.backup.backupJson
import one.meshcore.testing.backup.buildBackupFixtureJson
import one.meshcore.testing.backup.loadBackupFixture
import one.meshcore.testing.testContactDto
import uniffi.mc1_ffi.FfiImportResult
import uniffi.mc1_store.BackupModelKind
import uniffi.mc1_store.ImportedDeviceSummary
import uniffi.mc1_store.PerTypeCounts
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import uniffi.mc1_store.MessageDto as RustMessageDto

class BackupExportSuccessTest {
    @Test
    fun suggestedNameUsesTheLocalizedTemplateAndPaddedStamp() {
        val stamp = backupExportTimestamp(BackupExportClock(2026, 8, 14, 9, 30, 5))
        assertEquals("2026-08-14 093005", stamp)
        assertEquals(
            "MC1 Backup 2026-08-14 093005.mc1backup",
            suggestedBackupFilename(stamp),
        )
    }

    @Test
    fun fileSizeStepsAt1024() {
        assertEquals("0 B", formatBackupByteCount(0))
        assertEquals("512 B", formatBackupByteCount(512))
        assertEquals("1.0 KB", formatBackupByteCount(1_024))
        assertEquals("1.5 KB", formatBackupByteCount(1_536))
        assertEquals("1.0 MB", formatBackupByteCount(1_048_576))
        assertTrue(formatBackupByteCount(2_097_152).endsWith(" MB"))
    }
}

@OptIn(ExperimentalEncodingApi::class)
class BackupFixtureDecodeTest {
    private val radioId = "A0000000-0000-0000-0000-000000000001"
    private val devicePublicKey = ByteArray(32) { 0x11 }
    private val channelSecret = ByteArray(16) { 0x22 }
    private val contactPublicKey = Base64.decode("q6urq6urq6urq6urq6urq6urq6urq6urq6urq6urq6s=")
    private val dmDate = 1_700_000_100.0

    @Test
    fun fullEnvelopeDecodesEveryFamilyWithReconciliationKeysIntact() {
        val fixture = loadBackupFixture("full-envelope.json")
        val preview = previewBackupJsonViaRust(fixture)
        assertEquals(BACKUP_FORMAT_LEGACY_VERSION, preview.version)
        assertTrue(preview.manifestValid)
        assertEquals(1, preview.deviceCount)
        assertEquals(1, preview.contactCount)
        assertEquals(1, preview.channelCount)
        assertEquals(2, preview.messageCount)
        assertEquals(1, preview.messageRepeatCount)
        assertEquals(1, preview.reactionCount)
        assertEquals(1, preview.roomMessageCount)
        assertEquals(1, preview.roomMembershipCount)
        assertEquals(0, preview.remoteAdminTargetCount)
        assertEquals(1, preview.savedTracePathCount)
        assertEquals(1, preview.blockedChannelSenderCount)
        assertEquals(1, preview.nodeStatusSnapshotCount)
        assertEquals(1, preview.discoveredNodeCount)

        val root = roundTripBackupJsonObjectViaRust(fixture, localUserDefaults = backupUserDefaultsDto())

        val device = root.getValue("devices").jsonArray.single().jsonObject
        val canonicalRadioId = device.getValue("radioID").jsonPrimitive.content
        assertEquals("C6756A1A-AA40-5798-9E65-2FDD6E4FE0D7", canonicalRadioId)
        assertContentEquals(devicePublicKey, Base64.decode(device.getValue("publicKey").jsonPrimitive.content))
        assertFalse("id" in device)
        assertFalse("isActive" in device)
        assertFalse("pairingState" in device)
        assertFalse("endpoints" in device)
        val wifiEndpoints = root.getValue("radioWifiEndpoints").jsonArray
        assertEquals(1, wifiEndpoints.size)
        val wifi = wifiEndpoints.single().jsonObject
        assertEquals(canonicalRadioId, wifi.getValue("radioID").jsonPrimitive.content)
        assertEquals("192.168.1.50", wifi.getValue("host").jsonPrimitive.content)
        assertEquals(5000, wifi.getValue("port").jsonPrimitive.int)
        assertEquals("Base Camp", wifi.getValue("displayName").jsonPrimitive.content)
        assertEquals(
            listOf("US915", "EU868"),
            device.getValue("knownRegions").jsonArray.map { it.jsonPrimitive.content },
        )

        val channel = root.getValue("channels").jsonArray.single().jsonObject
        assertEquals(canonicalRadioId, channel.getValue("radioID").jsonPrimitive.content)
        val floodScope = channel.getValue("floodScope").jsonObject
        assertEquals("named", floodScope.getValue("mode").jsonPrimitive.content)
        assertEquals("US", floodScope.getValue("name").jsonPrimitive.content)
        assertEquals(NotificationLevel.MENTIONS_ONLY.raw, channel.getValue("notificationLevel").jsonPrimitive.int)
        assertFalse("textRulesOverride" in channel)

        val contact = root.getValue("contacts").jsonArray.single().jsonObject
        assertContentEquals(contactPublicKey, Base64.decode(contact.getValue("publicKey").jsonPrimitive.content))
        assertEquals("Field Ops", contact.getValue("nickname").jsonPrimitive.content)
        assertFalse("hasAvatar" in contact)
        assertFalse("avatarUpdatedAt" in contact)
        assertFalse("textRulesOverride" in contact)

        val membership = root.getValue("roomMemberships").jsonArray.single().jsonObject
        assertFalse("textRulesOverride" in membership)
        assertFalse("isConnected" in membership)

        val reaction = root.getValue("reactions").jsonArray.single().jsonObject
        assertEquals("👍", reaction.getValue("emoji").jsonPrimitive.content)

        val userDefaults = root.getValue("userDefaults").jsonObject
        val presetLocation = userDefaults.getValue("presetLocation").jsonObject
        assertEquals("US", presetLocation.getValue("countryCode").jsonPrimitive.content)
        assertEquals(
            listOf("👍", "❤️"),
            userDefaults.getValue("frequentEmojis").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun unicodeEdgePreservesNonAsciiTextAndEmptyVsMissingNickname() {
        val root = roundTripBackupJsonObjectViaRust(loadBackupFixture("unicode-edge.json"))
        val contactsByName = root.getValue("contacts").jsonArray.associate { element ->
            val obj = element.jsonObject
            obj.getValue("name").jsonPrimitive.content to obj
        }
        assertEquals(setOf("李明", "Renée"), contactsByName.keys)

        val emptyNickname = contactsByName.getValue("李明")
        assertTrue("nickname" in emptyNickname)
        assertEquals("", emptyNickname.getValue("nickname").jsonPrimitive.content)
        assertFalse("nickname" in contactsByName.getValue("Renée"))

        val channelName = root.getValue("channels").jsonArray.single().jsonObject.getValue("name").jsonPrimitive.content
        assertEquals("🚨緊急", channelName)
        val message = root.getValue("messages").jsonArray.single().jsonObject
        assertEquals("火事です🔥 evacuate now 👨‍👩‍👧‍👦", message.getValue("text").jsonPrimitive.content)
        assertEquals("山田", message.getValue("senderNodeName").jsonPrimitive.content)
    }

    @Test
    fun legacyMinimalDecodesThroughEveryFallback() {
        val root = roundTripBackupJsonObjectViaRust(loadBackupFixture("legacy-minimal.json"))

        val message = root.getValue("messages").jsonArray.single().jsonObject
        val dmDateMs = (dmDate * 1_000.0).toLong()
        assertEquals(dmDateMs, message.getValue("createdAtMs").jsonPrimitive.long)
        assertEquals(dmDateMs, message.getValue("sortDateMs").jsonPrimitive.long)

        val channel = root.getValue("channels").jsonArray.single().jsonObject
        val floodScope = channel.getValue("floodScope").jsonObject
        assertEquals("named", floodScope.getValue("mode").jsonPrimitive.content)
        assertEquals("Germany", floodScope.getValue("name").jsonPrimitive.content)
        assertEquals(0, channel.getValue("unreadMentionCount").jsonPrimitive.int)
        assertEquals(NotificationLevel.ALL.raw, channel.getValue("notificationLevel").jsonPrimitive.int)
        assertFalse(channel.getValue("isPinned").jsonPrimitive.boolean)
        assertEquals(4, channel.getValue("unreadCount").jsonPrimitive.int)
        assertContentEquals(channelSecret, Base64.decode(channel.getValue("secret").jsonPrimitive.content))
    }
}

class BackupFixtureEncodeTest {
    @Test
    fun fullEnvelopeRoundTripsCompactWithSortedTopLevelKeys() {
        val encoded = roundTripBackupJsonViaRust(
            loadBackupFixture("full-envelope.json"),
            localUserDefaults = backupUserDefaultsDto(),
        )
        val root = backupJson.parseToJsonElement(encoded).jsonObject
        val topLevelKeys = root.keys.toList()
        assertEquals(topLevelKeys.sorted(), topLevelKeys, "export must emit sorted top-level keys")
        assertFalse(encoded.contains(": "), "export must be compact")
        assertFalse(encoded.contains("\n"), "export must be single-line compact JSON")

        val repreview = previewBackupJsonViaRust(encoded)
        assertEquals(BACKUP_FORMAT_CURRENT_VERSION, repreview.version)
        assertTrue(repreview.manifestValid)
        assertEquals(1, repreview.deviceCount)
        assertEquals(1, repreview.contactCount)
        assertEquals(1, repreview.channelCount)
        assertEquals(2, repreview.messageCount)
    }

    @Test
    fun legacyMinimalEmitsEmptyArraysAndOmitsNullUserDefaults() {
        val root = roundTripBackupJsonObjectViaRust(
            loadBackupFixture("legacy-minimal.json"),
            localUserDefaults = backupUserDefaultsDto(),
        )
        assertTrue("contacts" in root)
        assertEquals(0, root.getValue("contacts").jsonArray.size)
        assertTrue("messages" in root)
        assertEquals(1, root.getValue("messages").jsonArray.size)
        assertFalse("userDefaults" in root, "absent userDefaults must omit the key")
    }

    @Test
    fun messageRssiRoundTripsAndMapsFromFfiRow() {
        val original = backupJson.parseToJsonElement(loadBackupFixture("full-envelope.json")).jsonObject
        val targetId = "30000000-0000-0000-0000-000000000001"
        val messages = original.getValue("messages").jsonArray.map { element ->
            val obj = element.jsonObject
            if (obj.getValue("id").jsonPrimitive.content == targetId) {
                assertFalse("rssi" in obj)
                JsonObject(obj + ("rssi" to JsonPrimitive(-87)))
            } else {
                obj
            }
        }
        val targetText = original.getValue("messages").jsonArray
            .map { it.jsonObject }
            .first { it.getValue("id").jsonPrimitive.content == targetId }
            .getValue("text").jsonPrimitive.content
        val modified = JsonObject(original + ("messages" to JsonArray(messages))).toString()
        val exported = roundTripBackupJsonObjectViaRust(modified)
        val exportedTarget = exported.getValue("messages").jsonArray
            .map { it.jsonObject }
            .first { it.getValue("text").jsonPrimitive.content == targetText }
        assertEquals(-87, exportedTarget["rssi"]?.jsonPrimitive?.intOrNull)

        val id = Uuid.normalized("10000000-0000-4000-8000-000000000001")
        val radioId = Uuid.normalized("10000000-0000-4000-8000-000000000002")
        val msg = RustMessageDto(
            ackCode = null,
            admittedSeq = 1L,
            channelId = Uuid.normalized("10000000-0000-4000-8000-000000000003").toFfiBytes(),
            contactId = null,
            containsSelfMention = false,
            createdAtMs = 1_700_000_000_000L,
            deduplicationKey = null,
            direction = 0L,
            failureSeen = false,
            heardRepeats = 0L,
            id = id.toFfiBytes(),
            linkPreviewFetched = false,
            linkPreviewIconData = null,
            linkPreviewImageData = null,
            linkPreviewTitle = null,
            linkPreviewUrl = null,
            maxRetryAttempts = 3L,
            mentionSeen = false,
            pathLength = 0u,
            pathNodes = null,
            radioId = radioId.toFfiBytes(),
            reactionSummary = null,
            regionScope = null,
            regionScopeMatches = emptyList(),
            replyToId = null,
            retryAttempt = 0L,
            roundTripTime = null,
            routeType = null,
            rssi = -92L,
            sendCount = 0L,
            senderKeyPrefix = null,
            senderNodeName = null,
            senderTimestamp = null,
            snr = -4.5,
            sortDateMs = 1_700_000_000_000L,
            status = uniffi.mc1_store.MessageStatus.Received,
            text = "hello",
            textType = 0u,
            timestamp = 1_700_000_000u,
            timestampCorrected = false,
            transportRawValue = null,
            updatedAtMs = 0L,
            hasInlineMedia = false,
            hasWireSendTime = true,
            mediaBlob = null,
            mediaSha256 = null,
            payloadKind = uniffi.mc1_store.MessagePayloadKind.TEXT,
        )
        assertEquals(-92, msg.toDomainDto().rssi)
        assertNull(msg.copy(rssi = null).toDomainDto().rssi)
    }
}

class BackupImportGateTest {
    @Test
    fun validateForImportAcceptsAWellFormedEnvelope() {
        val preview = previewBackupJsonViaRust(fixtureJson())
        assertTrue(preview.manifestValid)
        assertEquals(1, preview.contactCount)
    }

    @Test
    fun validateForImportRejectsANewerFormatVersion() {
        val future = fixtureJson(version = BACKUP_FORMAT_CURRENT_VERSION + 1)
        val error = assertFailsWith<AppBackupError.UnsupportedVersion> { previewBackupJsonViaRust(future) }
        assertEquals(BACKUP_FORMAT_CURRENT_VERSION + 1, error.found)
        assertEquals(BACKUP_FORMAT_CURRENT_VERSION, error.maxSupported)
    }

    @Test
    fun validateForImportRejectsAManifestThatDisagreesWithTheArrays() {
        val root = backupJson.parseToJsonElement(fixtureJson()).jsonObject
        val truncated = JsonObject(root + ("contacts" to JsonArray(emptyList()))).toString()
        assertFailsWith<AppBackupError.CorruptedManifest> { previewBackupJsonViaRust(truncated) }
    }

    @Test
    fun anEnvelopeMissingARequiredFamilyKeyFailsToDecode() {
        val complete = fixtureJson()
        for (key in REQUIRED_FAMILY_KEYS) {
            val truncated = jsonWithoutTopLevelKey(complete, key)
            assertFailsWith<AppBackupError.InvalidFile>("removing \"$key\" must fail decode") {
                previewBackupJsonViaRust(truncated)
            }
        }
    }

    @Test
    fun aManifestMissingARequiredCountKeyFailsToDecode() {
        val complete = fixtureJson()
        for (key in REQUIRED_MANIFEST_KEYS) {
            val truncated = jsonWithoutManifestKey(complete, key)
            assertFailsWith<AppBackupError.InvalidFile>("removing manifest \"$key\" must fail decode") {
                previewBackupJsonViaRust(truncated)
            }
        }
    }

    @Test
    fun theLateAddedDiscoveredNodeKeysRemainOptional() {
        val complete = fixtureJson(version = BACKUP_FORMAT_LEGACY_VERSION)
        val withoutArray = jsonWithoutTopLevelKey(complete, "discoveredNodes")
        val withoutBoth = jsonWithoutManifestKey(withoutArray, "discoveredNodeCount")

        val preview = previewBackupJsonViaRust(withoutBoth)
        assertTrue(preview.manifestValid)
        assertEquals(0, preview.discoveredNodeCount)
    }

    @Test
    fun theFrozenFixturesStillDecodeAndClearTheGate() {
        for (name in FROZEN_FIXTURES) {
            val preview = previewBackupJsonViaRust(loadBackupFixture(name))
            assertTrue(preview.manifestValid, "fixture $name must clear staging gate")
        }
        val legacy = previewBackupJsonViaRust(loadBackupFixture("legacy-minimal.json"))
        assertEquals(0, legacy.discoveredNodeCount)
        assertEquals(1, legacy.messageCount)
    }

    private fun fixtureJson(version: Int = BACKUP_FORMAT_CURRENT_VERSION): String = buildBackupFixtureJson(
        appVersion = "1.0.0",
        appBuild = "1",
        exportDate = 1.0,
        contacts = listOf(
            testContactDto(
                id = Uuid.normalized("C0000000-0000-0000-0000-000000000001"),
                radioID = Uuid.normalized("A0000000-0000-0000-0000-000000000001"),
                publicKey = ByteArray(32) { 0x11 },
                name = "Alice",
                typeRawValue = 1,
                outPathLength = 255,
            ),
        ),
        version = version,
    )

    private fun jsonWithoutTopLevelKey(jsonText: String, key: String): String {
        val root = backupJson.parseToJsonElement(jsonText).jsonObject
        assertTrue(key in root, "fixture must carry \"$key\" for its removal to mean anything")
        return JsonObject(root - key).toString()
    }

    private fun jsonWithoutManifestKey(jsonText: String, key: String): String {
        val root = backupJson.parseToJsonElement(jsonText).jsonObject
        val manifest = root.getValue("manifest").jsonObject
        assertTrue(key in manifest, "manifest must carry \"$key\" for its removal to mean anything")
        return JsonObject(root + ("manifest" to JsonObject(manifest - key))).toString()
    }

    private companion object {
        val REQUIRED_FAMILY_KEYS = listOf(
            "devices",
            "contacts",
            "channels",
            "messages",
            "messageRepeats",
            "reactions",
            "roomMessages",
            "roomMemberships",
            "remoteAdminTargets",
            "savedTracePaths",
            "blockedChannelSenders",
            "nodeStatusSnapshots",
        )

        val REQUIRED_MANIFEST_KEYS = listOf(
            "deviceCount",
            "contactCount",
            "channelCount",
            "messageCount",
            "messageRepeatCount",
            "reactionCount",
            "roomMessageCount",
            "roomMembershipCount",
            "remoteAdminTargetCount",
            "savedTracePathCount",
            "blockedChannelSenderCount",
            "nodeStatusSnapshotCount",
        )

        val FROZEN_FIXTURES = listOf(
            "full-envelope.json",
            "legacy-minimal.json",
            "unicode-edge.json",
            "kotlin-reexport-full.json",
        )
    }
}

class BackupImportPreviewTest {
    @Test
    fun malformedJsonSurfacesAsAnInvalidFile() {
        assertFailsWith<AppBackupError.InvalidFile> { previewBackupJsonViaRust("{not-json") }
        assertFailsWith<AppBackupError.InvalidFile> { previewBackupJsonViaRust("""{"version":1}""") }
    }

    @Test
    fun aValidPreviewCannotCommitWhileTheRadioIsConnected() {
        assertTrue(canCommitBackupImport(manifestValid = true, isRadioConnected = false))
        assertFalse(canCommitBackupImport(manifestValid = true, isRadioConnected = true))
        assertFalse(canCommitBackupImport(manifestValid = false, isRadioConnected = false))
    }
}

class BackupImportResultTest {
    @Test
    fun ffiImportResultMapsEveryModelCountToMatchingField() {
        val radioA = Uuid.normalized("A0000000-0000-4000-8000-000000000001")
        val radioB = Uuid.normalized("B0000000-0000-4000-8000-000000000002")
        val ffi = FfiImportResult(
            totalInserted = 0uL,
            totalMerged = 0uL,
            totalSkipped = 0uL,
            totalDropped = 0uL,
            userDefaultsRestored = true,
            hasRestoredChanges = true,
            userDefaults = null,
            countsByModel = mapOf(
                BackupModelKind.DEVICES to PerTypeCounts(2uL, 3uL, 5uL, 0uL),
                BackupModelKind.CONTACTS to PerTypeCounts(7uL, 11uL, 13uL, 0uL),
                BackupModelKind.CHANNELS to PerTypeCounts(17uL, 19uL, 23uL, 29uL),
                BackupModelKind.ROOM_MEMBERSHIPS to PerTypeCounts(31uL, 37uL, 41uL, 0uL),
                BackupModelKind.REMOTE_ADMIN_TARGETS to PerTypeCounts(149uL, 151uL, 157uL, 0uL),
                BackupModelKind.MESSAGES to PerTypeCounts(43uL, 47uL, 53uL, 59uL),
                BackupModelKind.REACTIONS to PerTypeCounts(61uL, 163uL, 67uL, 71uL),
                BackupModelKind.MESSAGE_REPEATS to PerTypeCounts(73uL, 0uL, 79uL, 167uL),
                BackupModelKind.ROOM_MESSAGES to PerTypeCounts(83uL, 0uL, 89uL, 0uL),
                BackupModelKind.SAVED_TRACE_PATHS to PerTypeCounts(97uL, 101uL, 103uL, 0uL),
                BackupModelKind.BLOCKED_CHANNEL_SENDERS to PerTypeCounts(107uL, 0uL, 109uL, 0uL),
                BackupModelKind.NODE_STATUS_SNAPSHOTS to PerTypeCounts(113uL, 0uL, 127uL, 0uL),
                BackupModelKind.DISCOVERED_NODES to PerTypeCounts(131uL, 0uL, 137uL, 139uL),
            ),
            restoredDevices = listOf(
                ImportedDeviceSummary(radioA.toFfiBytes(), "NodeA"),
                ImportedDeviceSummary(radioB.toFfiBytes(), "NodeB"),
            ),
        )

        val mapped = ffi.toBackupImportResult()

        assertEquals(2, mapped.devicesInserted)
        assertEquals(3, mapped.devicesMerged)
        assertEquals(5, mapped.devicesSkipped)
        assertEquals(7, mapped.contactsInserted)
        assertEquals(11, mapped.contactsMerged)
        assertEquals(13, mapped.contactsSkipped)
        assertEquals(17, mapped.channelsInserted)
        assertEquals(19, mapped.channelsMerged)
        assertEquals(23, mapped.channelsSkipped)
        assertEquals(29, mapped.channelsDropped)
        assertEquals(31, mapped.roomMembershipsInserted)
        assertEquals(37, mapped.roomMembershipsMerged)
        assertEquals(41, mapped.roomMembershipsSkipped)
        assertEquals(149, mapped.remoteAdminTargetsInserted)
        assertEquals(151, mapped.remoteAdminTargetsMerged)
        assertEquals(157, mapped.remoteAdminTargetsSkipped)
        assertEquals(43, mapped.messagesInserted)
        assertEquals(47, mapped.messagesMerged)
        assertEquals(53, mapped.messagesSkipped)
        assertEquals(59, mapped.messagesDropped)
        assertEquals(61, mapped.reactionsInserted)
        assertEquals(163, mapped.reactionsMerged)
        assertEquals(67, mapped.reactionsSkipped)
        assertEquals(71, mapped.reactionsDropped)
        assertEquals(73, mapped.messageRepeatsInserted)
        assertEquals(79, mapped.messageRepeatsSkipped)
        assertEquals(167, mapped.messageRepeatsDropped)
        assertEquals(83, mapped.roomMessagesInserted)
        assertEquals(89, mapped.roomMessagesSkipped)
        assertEquals(97, mapped.savedTracePathsInserted)
        assertEquals(101, mapped.savedTracePathsMerged)
        assertEquals(103, mapped.savedTracePathsSkipped)
        assertEquals(107, mapped.blockedChannelSendersInserted)
        assertEquals(109, mapped.blockedChannelSendersSkipped)
        assertEquals(113, mapped.nodeStatusSnapshotsInserted)
        assertEquals(127, mapped.nodeStatusSnapshotsSkipped)
        assertEquals(131, mapped.discoveredNodesInserted)
        assertEquals(137, mapped.discoveredNodesSkipped)
        assertEquals(139, mapped.discoveredNodesDropped)
        assertTrue(mapped.userDefaultsRestored)
        assertEquals(
            listOf(
                ImportedBackupDevice(radioA, "NodeA"),
                ImportedBackupDevice(radioB, "NodeB"),
            ),
            mapped.restoredDevices,
        )
        assertTrue(BackupImportResult(reactionsMerged = 1).hasRestoredChanges)
        assertEquals(1, BackupImportResult(reactionsMerged = 1).totalMerged)
        assertEquals(1, BackupImportResult(messageRepeatsDropped = 1).totalDropped)
    }

    @Test
    fun selfTelemetryV2FixtureDecodesAndRoundTripsViaRust() {
        val fixture = loadBackupFixture("swift-self-telemetry-v2.json")
        val preview = previewBackupJsonViaRust(fixture)
        assertEquals(2, preview.version)
        assertTrue(preview.manifestValid)
        assertEquals(2, preview.nodeStatusSnapshotCount)

        val exported = roundTripBackupJsonObjectViaRust(fixture)
        assertEquals(BACKUP_FORMAT_CURRENT_VERSION, exported.getValue("version").jsonPrimitive.int)
        val snapshots = exported.getValue("nodeStatusSnapshots").jsonArray.map { it.jsonObject }
        assertEquals(4, snapshots.size)

        val selfTelemetrySnapshot = assertNotNull(
            snapshots.firstOrNull {
                "selfRadioID" in it && it["sampleKind"]?.jsonPrimitive?.content == "telemetry"
            },
            "expected self-radio telemetry snapshot",
        )
        val canonicalRadioId = exported.getValue("devices").jsonArray.single().jsonObject
            .getValue("radioID").jsonPrimitive.content
        assertEquals(
            canonicalRadioId,
            selfTelemetrySnapshot.getValue("selfRadioID").jsonPrimitive.content,
        )
        val entries = selfTelemetrySnapshot.getValue("telemetryEntries").jsonArray
        assertEquals(1, entries.size)
        val entry = entries.single().jsonObject
        assertEquals(1, entry.getValue("channel").jsonPrimitive.int)
        assertEquals("voltage", entry.getValue("sensorType").jsonPrimitive.content)
        assertEquals(4.2, entry.getValue("value").jsonPrimitive.double)
    }
}
