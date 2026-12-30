package one.meshcore.settings.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.BackupExportSuccessSummary
import one.meshcore.backup.BackupImportPreview
import one.meshcore.backup.BackupImportResult
import one.meshcore.backup.StagedBackup
import one.meshcore.rust.previewBackupJsonViaRust
import one.meshcore.testing.backup.loadBackupFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class BackupSettingsSessionTest {
    @Test
    fun restoredImportIsTheOnlySuccessHaptic() {
        assertFalse(backupImportRestored(null))
        assertFalse(backupImportRestored(BackupImportResult()))
        assertTrue(backupImportRestored(BackupImportResult(devicesInserted = 1)))
        assertTrue(backupImportRestored(BackupImportResult(userDefaultsRestored = true)))
    }

    @Test
    fun clearImportOverlayKeepsAnExportFailure() {
        val state = BackupSettingsState()
        val staged = sampleStagedBackup()
        state.preview = samplePreview()
        state.stagedBackup = staged
        state.importCancelled = true
        state.importResult = BackupImportResult(devicesInserted = 1)
        state.failure = BackupFailure(IllegalStateException("disk"), isExport = true)
        state.clearImportOverlay()
        assertNull(state.preview)
        assertNull(state.stagedBackup)
        assertTrue(staged.cancelled)
        assertFalse(state.importCancelled)
        assertNull(state.importResult)
        assertTrue(state.failure?.isExport == true)
    }

    @Test
    fun clearImportOverlayDropsAnImportFailure() {
        val state = BackupSettingsState()
        state.failure = BackupFailure(IllegalStateException("bad"))
        state.clearImportOverlay()
        assertNull(state.failure)
    }

    @Test
    fun dismissWhileImportingCancelsOnce() {
        val state = BackupSettingsState()
        val job = Job()
        state.isImporting = true
        state.importJob = job
        state.preview = samplePreview()
        state.dismissImportSheet()
        assertTrue(state.isCancellingImport)
        assertTrue(job.isCancelled)
        assertNotNull(state.preview)
        state.dismissImportSheet()
        assertTrue(state.isImporting)
        assertNotNull(state.preview)
    }

    @Test
    fun dismissWhileIdleClearsTheOverlay() {
        val state = BackupSettingsState()
        val staged = sampleStagedBackup()
        state.preview = samplePreview()
        state.stagedBackup = staged
        state.importCancelled = true
        state.dismissImportSheet()
        assertNull(state.preview)
        assertNull(state.stagedBackup)
        assertTrue(staged.cancelled)
        assertFalse(state.importCancelled)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BackupSettingsTransferTest {
    @Test
    fun beginExportSkipsWhenBusy() = runTest(UnconfinedTestDispatcher()) {
        val state = BackupSettingsState()
        state.isParsing = true
        var called = false
        state.beginExport(this, {
            called = true
            null
        }) {}
        assertFalse(called)
        assertTrue(state.isParsing)
    }

    @Test
    fun beginExportStoresASummary() = runTest(UnconfinedTestDispatcher()) {
        val state = BackupSettingsState()
        val summary = BackupExportSuccessSummary("radio.mc1backup", 12, samplePreview())
        var signaled = false
        state.beginExport(this, { summary }) { signaled = true }
        assertEquals(summary, state.exportSummary)
        assertTrue(signaled)
        assertFalse(state.isExporting)
        assertNull(state.failure)
    }

    @Test
    fun cancelledExportStaysIdle() = runTest(UnconfinedTestDispatcher()) {
        val state = BackupSettingsState()
        var signaled = false
        state.beginExport(this, { null }) { signaled = true }
        assertFalse(signaled)
        assertNull(state.exportSummary)
        assertNull(state.failure)
        assertFalse(state.isExporting)
    }

    @Test
    fun beginExportMapsAFailure() = runTest(UnconfinedTestDispatcher()) {
        val state = BackupSettingsState()
        var signaled = false
        state.beginExport(this, { error("disk") }) { signaled = true }
        assertFalse(signaled)
        assertNull(state.exportSummary)
        assertTrue(state.failure?.isExport == true)
        assertFalse(state.isExporting)
    }

    @Test
    fun beginParseWithNoPickerLeavesTheSheetAlone() = runTest(UnconfinedTestDispatcher()) {
        val state = BackupSettingsState()
        state.failure = BackupFailure(IllegalStateException("old"))
        val kept = sampleStagedBackup()
        state.stagedBackup = kept
        state.beginParse(null, this)
        assertSame(kept, state.stagedBackup)
        assertFalse(kept.cancelled)
        assertNotNull(state.failure)
        assertFalse(state.isParsing)
    }

    @Test
    fun cancelledParseClearsAStalePreview() = runTest(UnconfinedTestDispatcher()) {
        val state = BackupSettingsState()
        state.preview = samplePreview()
        val kept = sampleStagedBackup()
        state.stagedBackup = kept
        state.failure = BackupFailure(IllegalStateException("old"))
        state.beginParse({ null }, this)
        assertNull(state.preview)
        assertNull(state.failure)
        assertNull(state.stagedBackup)
        assertTrue(kept.cancelled)
        assertFalse(state.isParsing)
    }

    @Test
    fun beginParseStoresAPreview() = runTest(UnconfinedTestDispatcher()) {
        val state = BackupSettingsState()
        val json = loadBackupFixture("full-envelope.json")
        state.importResult = BackupImportResult(devicesInserted = 1)
        state.beginParse({ sampleStagedBackup(json) }, this)
        val staged = assertNotNull(state.stagedBackup)
        assertEquals(previewBackupJsonViaRust(json), state.preview)
        assertEquals(staged.preview, state.preview)
        assertTrue(state.preview?.manifestValid == true)
        assertNull(state.importResult)
        assertNull(state.failure)
        assertFalse(state.isParsing)
    }

    @Test
    fun beginParseMapsAFailure() = runTest(UnconfinedTestDispatcher()) {
        val state = BackupSettingsState()
        state.beginParse({ sampleStagedBackup("not-json") }, this)
        assertNull(state.preview)
        assertFalse(state.failure?.isExport == true)
        assertNotNull(state.failure)
        assertFalse(state.isParsing)
    }
}

internal class FakeStagedBackup(override val preview: BackupImportPreview) : StagedBackup {
    var cancelled: Boolean = false
        private set

    override fun cancel() {
        cancelled = true
    }
}

internal fun sampleStagedBackup(json: String = loadBackupFixture("full-envelope.json")): FakeStagedBackup =
    FakeStagedBackup(previewBackupJsonViaRust(json))

internal fun samplePreview() = BackupImportPreview(
    version = 1,
    exportDateEpochSeconds = 0.0,
    appVersion = "1.0",
    appBuild = "1",
    deviceCount = 1,
    contactCount = 0,
    channelCount = 0,
    messageCount = 0,
    messageRepeatCount = 0,
    reactionCount = 0,
    roomMessageCount = 0,
    roomMembershipCount = 0,
    remoteAdminTargetCount = 0,
    savedTracePathCount = 0,
    blockedChannelSenderCount = 0,
    nodeStatusSnapshotCount = 0,
    discoveredNodeCount = 0,
    manifestValid = true,
)
