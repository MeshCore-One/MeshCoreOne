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
        assertEquals(BACKUP_FORMAT_CURRENT_VERSION, preview.version)
        assertTrue(preview.manifestValid)
        assertEquals(2, preview.nodeStatusSnapshotCount)

        val exported = roundTripBackupJsonObjectViaRust(fixture)
        assertEquals(BACKUP_FORMAT_CURRENT_VERSION, exported.getValue("version").jsonPrimitive.int)
        val snapshots = exported.getValue("nodeStatusSnapshots").jsonArray.map { it.jsonObject }
        assertEquals(2, snapshots.size)

        val selfSnapshot = assertNotNull(
            snapshots.firstOrNull { "selfRadioID" in it },
            "expected self-radio telemetry snapshot",
        )
        assertEquals(
            "A0000000-0000-0000-0000-000000000001",
            selfSnapshot.getValue("selfRadioID").jsonPrimitive.content,
        )
        val entries = selfSnapshot.getValue("telemetryEntries").jsonArray
        assertEquals(1, entries.size)
        val entry = entries.single().jsonObject
        assertEquals(1, entry.getValue("channel").jsonPrimitive.int)
        assertEquals("voltage", entry.getValue("type").jsonPrimitive.content)
        assertEquals(4.2, entry.getValue("value").jsonPrimitive.double)
    }
}
