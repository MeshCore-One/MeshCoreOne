package one.meshcore.backup

import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import one.meshcore.rust.previewBackupJsonViaRust
import one.meshcore.rust.roundTripBackupJsonObjectViaRust
import one.meshcore.testing.backup.BACKUP_FORMAT_CURRENT_VERSION
import one.meshcore.testing.backup.loadBackupFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BackupKotlinExportFixtureTest {
    @Test
    fun swiftSelfTelemetryV2FixtureDecodesAndRoundTripsViaRust() {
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
