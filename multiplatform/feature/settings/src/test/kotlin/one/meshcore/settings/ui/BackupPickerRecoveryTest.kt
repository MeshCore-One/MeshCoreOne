package one.meshcore.settings.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.AppBackupError
import one.meshcore.backup.BackupExportSuccessSummary
import one.meshcore.backup.BackupImportResult
import one.meshcore.backup.StagedBackup
import one.meshcore.rust.previewBackupJsonViaRust
import one.meshcore.testing.backup.loadBackupFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BackupPickerRecoveryTest {
    @Test
    fun selectedFileIsReadOnceAndOnlyPreparedForReview() = runTest {
        val workspace = BackupSettingsWorkspace(this)
        val json = loadBackupFixture("full-envelope.json")
        var reads = 0
        assertTrue(
            workspace.recoverPickedBackup {
                reads += 1
                sampleStagedBackup(json)
            },
        )
        assertTrue(workspace.state.isParsing)
        assertFalse(
            workspace.recoverPickedBackup {
                reads += 1
                null
            },
        )
        advanceUntilIdle()

        assertEquals(1, reads)
        val expectedPreview = previewBackupJsonViaRust(json)
        assertEquals(expectedPreview, workspace.state.stagedBackup?.preview)
        assertEquals(expectedPreview, workspace.state.preview)
        assertFalse(workspace.state.isParsing)
        assertFalse(workspace.state.isImporting)
        assertNull(workspace.state.importResult)
        assertNull(workspace.state.failure)
    }

    @Test
    fun inlineCompletionStillClaimsTheSelection() = runTest(UnconfinedTestDispatcher()) {
        val workspace = BackupSettingsWorkspace(this)
        val json = loadBackupFixture("full-envelope.json")
        var reads = 0
        assertTrue(
            workspace.recoverPickedBackup {
                reads += 1
                sampleStagedBackup(json)
            },
        )
        assertFalse(workspace.state.isParsing)
        assertNotNull(workspace.state.preview)
        assertFalse(
            workspace.recoverPickedBackup {
                reads += 1
                null
            },
        )
        assertEquals(1, reads)
    }

    @Test
    fun existingWaitingParseKeepsItsSelection() = runTest(UnconfinedTestDispatcher()) {
        val workspace = BackupSettingsWorkspace(this)
        val picked = CompletableDeferred<StagedBackup?>()
        val json = loadBackupFixture("full-envelope.json")
        workspace.state.beginParse({ picked.await() }, this)
        assertFalse(workspace.recoverPickedBackup { error("Cannot read another owner's selection") })
        assertTrue(workspace.state.isParsing)
        picked.complete(sampleStagedBackup(json))
        val expectedPreview = previewBackupJsonViaRust(json)
        assertEquals(expectedPreview, workspace.state.stagedBackup?.preview)
        assertEquals(expectedPreview, workspace.state.preview)
    }

    @Test
    fun callbackBeforeTheOriginalAwaitCannotStartAnotherParse() = runTest(UnconfinedTestDispatcher()) {
        val workspace = BackupSettingsWorkspace(this)
        val picked = CompletableDeferred<StagedBackup?>()
        val json = loadBackupFixture("full-envelope.json")
        var callbacks = 0
        workspace.state.beginParse({
            callbacks += 1
            assertFalse(workspace.recoverPickedBackup { error("Original picker already owns the result") })
            picked.complete(sampleStagedBackup(json))
            picked.await()
        }, this)
        assertEquals(1, callbacks)
        assertFalse(workspace.state.isParsing)
        val expectedPreview = previewBackupJsonViaRust(json)
        assertEquals(expectedPreview, workspace.state.stagedBackup?.preview)
        assertEquals(expectedPreview, workspace.state.preview)
    }

    @Test
    fun cancelledOriginalPickerStaysIdleAndAllowsALaterSelection() = runTest(UnconfinedTestDispatcher()) {
        val workspace = BackupSettingsWorkspace(this)
        val picked = CompletableDeferred<StagedBackup?>()
        workspace.state.beginParse({ picked.await() }, this)
        assertFalse(workspace.recoverPickedBackup { error("Pending picker owns cancellation") })
        picked.complete(null)
        assertFalse(workspace.state.isParsing)
        assertNull(workspace.state.preview)
        assertNull(workspace.state.failure)
        assertTrue(workspace.recoverPickedBackup { sampleStagedBackup() })
        assertNotNull(workspace.state.preview)
    }

    @Test
    fun activeExportKeepsItsDocumentAndSummary() = runTest(UnconfinedTestDispatcher()) {
        val workspace = BackupSettingsWorkspace(this)
        val exported = CompletableDeferred<BackupExportSuccessSummary?>()
        val summary = BackupExportSuccessSummary(
            "owned.mc1backup",
            42,
            previewBackupJsonViaRust(loadBackupFixture("full-envelope.json")),
        )
        workspace.state.beginExport(this, { exported.await() }, {})
        assertFalse(workspace.recoverPickedBackup { error("Export still owns the workspace") })
        assertTrue(workspace.state.isExporting)
        exported.complete(summary)
        assertSame(summary, workspace.state.exportSummary)
        assertFalse(workspace.state.isExporting)
        assertNull(workspace.state.preview)
    }

    @Test
    fun existingPresentationsAndImportWorkCannotBeReplaced() = runTest {
        val preview = previewBackupJsonViaRust(loadBackupFixture("full-envelope.json"))
        val owners: List<BackupSettingsState.() -> Unit> = listOf(
            { showExportNotice = true },
            { exportSummary = BackupExportSuccessSummary("owned.mc1backup", 42, preview) },
            { failure = BackupFailure(IllegalStateException("retained")) },
            { this.preview = preview },
            { importResult = BackupImportResult(messagesInserted = 2) },
            { importCancelled = true },
            { isImporting = true },
            {
                isImporting = true
                isCancellingImport = true
            },
        )
        owners.forEachIndexed { index, own ->
            val workspace = BackupSettingsWorkspace(this)
            workspace.state.apply(own)
            val before = presentation(workspace.state)
            assertFalse(workspace.recoverPickedBackup { error("Owned presentation $index was read") })
            assertEquals(before, presentation(workspace.state), "Owner $index must remain unchanged")
        }
    }

    @Test
    fun malformedSelectionUsesTheExistingFailurePath() = runTest {
        val workspace = BackupSettingsWorkspace(this)
        assertTrue(workspace.recoverPickedBackup { sampleStagedBackup("not JSON") })
        advanceUntilIdle()
        assertFalse(workspace.state.isParsing)
        assertNull(workspace.state.preview)
        assertIs<AppBackupError.InvalidFile>(workspace.state.failure?.cause)
        assertFalse(workspace.state.failure!!.isExport)
        assertNull(workspace.state.importResult)
    }

    @Test
    fun readFailureRetainsItsCauseAndDoesNotMerge() = runTest {
        val workspace = BackupSettingsWorkspace(this)
        val cause = IllegalStateException("document unavailable")
        assertTrue(workspace.recoverPickedBackup { throw cause })
        advanceUntilIdle()
        assertSame(cause, workspace.state.failure?.cause)
        assertFalse(workspace.state.isParsing)
        assertNull(workspace.state.preview)
        assertNull(workspace.state.importResult)
    }

    @Test
    fun cancelledReadPropagatesWithoutShowingAnImportError() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val workspace = BackupSettingsWorkspace(scope)
            val cancelled = CancellationException("read cancelled")
            assertTrue(workspace.recoverPickedBackup { throw cancelled })
            val child = scope.coroutineContext[Job]!!.children.single()
            var cause: Throwable? = null
            child.invokeOnCompletion { cause = it }
            advanceUntilIdle()
            assertSame(cancelled, cause)
            assertFalse(workspace.state.isParsing)
            assertNull(workspace.state.failure)
            assertNull(workspace.state.preview)
            assertNull(workspace.state.importResult)
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
    }

    private fun presentation(state: BackupSettingsState): List<Any?> = listOf(
        state.showExportNotice, state.exportSummary, state.failure, state.preview, state.importResult,
        state.importCancelled, state.isExporting, state.isImporting, state.isCancellingImport,
        state.isParsing, state.stagedBackup,
    )
}

class BackupSettingsIconTest {
    @Test
    fun importSheetStaysHiddenOnTheHub() {
        assertEquals(
            BackupImportSheetPhase.NONE,
            backupImportSheetPhase(
                isImporting = false,
                preview = null,
                importResult = null,
                importCancelled = false,
                failure = null,
            ),
        )
    }

    @Test
    fun importingTakesPriorityOverPreview() {
        assertEquals(
            BackupImportSheetPhase.IMPORTING,
            backupImportSheetPhase(
                isImporting = true,
                preview = samplePreview(),
                importResult = null,
                importCancelled = false,
                failure = null,
            ),
        )
    }

    @Test
    fun importFailureTakesPriorityOverPreview() {
        assertEquals(
            BackupImportSheetPhase.FAILED,
            backupImportSheetPhase(
                isImporting = false,
                preview = samplePreview(),
                importResult = null,
                importCancelled = false,
                failure = BackupFailure(RuntimeException("decode")),
            ),
        )
    }

    @Test
    fun aPickedFileThatCannotBeParsedDoesNotOpenTheImportSheet() {
        assertEquals(
            BackupImportSheetPhase.NONE,
            backupImportSheetPhase(
                isImporting = false,
                preview = null,
                importResult = null,
                importCancelled = false,
                failure = BackupFailure(RuntimeException("decode")),
            ),
        )
    }

    @Test
    fun exportFailureDoesNotOpenTheImportSheet() {
        assertEquals(
            BackupImportSheetPhase.NONE,
            backupImportSheetPhase(
                isImporting = false,
                preview = null,
                importResult = null,
                importCancelled = false,
                failure = BackupFailure(RuntimeException("write"), isExport = true),
            ),
        )
    }

    @Test
    fun cancelledImportStaysOnTheSheet() {
        assertEquals(
            BackupImportSheetPhase.CANCELLED,
            backupImportSheetPhase(
                isImporting = false,
                preview = null,
                importResult = null,
                importCancelled = true,
                failure = null,
            ),
        )
    }

    @Test
    fun previewOpensTheImportSheet() {
        assertEquals(
            BackupImportSheetPhase.PREVIEW,
            backupImportSheetPhase(
                isImporting = false,
                preview = samplePreview(),
                importResult = null,
                importCancelled = false,
                failure = null,
            ),
        )
    }

    @Test
    fun hubDialogSkipsImportFailuresThatAlreadyHaveAPreview() {
        val exportFailure = BackupFailure(IllegalStateException("disk"), isExport = true)
        val importFailure = BackupFailure(IllegalStateException("bad"))
        assertNull(backupFailureForDialog(null, null))
        assertEquals(exportFailure, backupFailureForDialog(exportFailure, samplePreview()))
        assertEquals(importFailure, backupFailureForDialog(importFailure, null))
        assertNull(backupFailureForDialog(importFailure, samplePreview()))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BackupSettingsParseOwnershipTest {
    @Test
    fun anotherParseCannotConsumeThePendingPickerOrReplaceItsPreview() = runTest(UnconfinedTestDispatcher()) {
        val state = BackupSettingsState()
        val picked = CompletableDeferred<StagedBackup?>()
        var picks = 0
        state.beginParse({
            picks += 1
            picked.await()
        }, this)
        state.beginParse({
            picks += 1
            null
        }, this)
        assertEquals(1, picks)
        assertTrue(state.isParsing)
        picked.complete(sampleStagedBackup())
        assertFalse(state.isParsing)
        assertNotNull(state.preview)
        assertEquals(2, state.preview?.messageCount)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BackupSettingsTransferFaultTest {
    @Test
    fun aCancelledExportPropagatesAndStaysIdle() = runTest {
        val cancelled = CancellationException("superseded")
        val state = BackupSettingsState()
        val scope = transferScope()
        var signaled = false
        state.beginExport(scope, { throw cancelled }) { signaled = true }
        val child = scope.coroutineContext[Job]!!.children.single()
        var cause: Throwable? = null
        child.invokeOnCompletion { cause = it }
        advanceUntilIdle()

        assertSame(cancelled, cause)
        assertFalse(signaled)
        assertNull(state.exportSummary)
        assertNull(state.failure)
        assertFalse(state.isExporting)
    }

    @Test
    fun aCancelledParsePropagatesAndLeavesTheFailureClear() = runTest {
        val cancelled = CancellationException("superseded")
        val state = BackupSettingsState()
        val scope = transferScope()
        val kept = sampleStagedBackup()
        state.stagedBackup = kept
        state.beginParse({ throw cancelled }, scope)
        val child = scope.coroutineContext[Job]!!.children.single()
        var cause: Throwable? = null
        child.invokeOnCompletion { cause = it }
        advanceUntilIdle()

        assertSame(cancelled, cause)
        assertNull(state.stagedBackup)
        assertTrue(kept.cancelled)
        assertNull(state.preview)
        assertNull(state.failure)
        assertFalse(state.isParsing)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.transferScope(onError: (Throwable) -> Unit = {}): CoroutineScope = CoroutineScope(
    SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, error -> onError(error) },
)

@OptIn(ExperimentalCoroutinesApi::class)
class BlePinSaveTest {
    @Test
    fun aPinSaveWritesThePinAndClearsTheSpinner() = runTest {
        val harness = PinHarness()
        launchBlePinSave(pinScope(), harness::write, harness.request())
        advanceUntilIdle()

        assertEquals(listOf(TEST_PIN), harness.written)
        assertEquals(1, harness.saved)
        assertEquals(listOf<String?>(null), harness.errors)
        assertFalse(harness.alert.isPresented)
        assertEquals(listOf(true, false), harness.saving)
    }

    @Test
    fun aMissingWriterDoesNotStartTheSave() = runTest {
        val harness = PinHarness()
        launchBlePinSave(pinScope(), null, harness.request())
        advanceUntilIdle()

        assertTrue(harness.written.isEmpty())
        assertEquals(0, harness.saved)
        assertTrue(harness.saving.isEmpty())
        assertTrue(harness.errors.isEmpty())
    }

    @Test
    fun aPinSaveExceptionReportsTheSettingsText() = runTest {
        val harness = PinHarness(body = { throw IllegalArgumentException("bad pin") })
        launchBlePinSave(pinScope(), harness::write, harness.request())
        advanceUntilIdle()

        assertEquals(listOf(null, "bad pin"), harness.errors)
        assertEquals(0, harness.saved)
        assertFalse(harness.alert.isPresented)
        assertEquals(listOf(true, false), harness.saving)
    }

    @Test
    fun aRetryablePinSaveShowsTheAlert() = runTest {
        val harness = PinHarness(body = { throw IllegalStateException("No radio connected") })
        launchBlePinSave(pinScope(), harness::write, harness.request())
        advanceUntilIdle()

        assertTrue(harness.alert.isPresented)
        assertEquals("No radio connected", harness.alert.message)
        assertEquals(0, harness.saved)
        assertEquals(listOf<String?>(null), harness.errors)
        assertEquals(listOf(true, false), harness.saving)
    }

    @Test
    fun aCancelledPinSavePropagatesAndDoesNotRecordTheSave() = runTest {
        val cancelled = CancellationException("superseded")
        val harness = PinHarness(body = { throw cancelled })
        val scope = pinScope()
        launchBlePinSave(scope, harness::write, harness.request())
        val child = scope.coroutineContext[Job]!!.children.single()
        var cause: Throwable? = null
        child.invokeOnCompletion { cause = it }
        advanceUntilIdle()

        assertSame(cancelled, cause)
        assertEquals(0, harness.saved)
        assertEquals(listOf<String?>(null), harness.errors)
        assertFalse(harness.alert.isPresented)
        assertEquals(listOf(true, false), harness.saving)
    }

    @Test
    fun toStringRedactsBlePin() {
        val rendered = PinHarness().request().toString()
        assertTrue("[REDACTED]" in rendered)
        assertFalse(TEST_PIN.toString() in rendered)
    }
}

private const val TEST_PIN = 123_456L

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.pinScope(
    handler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, _ -> },
): CoroutineScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + handler)

private class PinHarness(private val body: suspend (Long) -> Unit = {}) {
    val alert = RetryAlertState()
    val errors = mutableListOf<String?>()
    val saving = mutableListOf<Boolean>()
    val written = mutableListOf<Long>()
    var saved = 0

    suspend fun write(pin: Long) {
        written += pin
        body(pin)
    }

    fun request(): BlePinSave = BlePinSave(
        pin = TEST_PIN,
        onSavingChange = { saving += it },
        onError = { errors += it },
        onSaved = { saved += 1 },
        retryAlert = alert,
        settingsErrorText = { it.message ?: "settings failed" },
    )
}
