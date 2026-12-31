package one.meshcore.settings.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.settings.NodeConfigDeviceDiff
import one.meshcore.settings.NodeConfigPreview
import one.meshcore.settings.RadioDeviceSnapshot
import one.meshcore.settings.RadioPresets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NodeConfigColdSelectionTest {
    @Test
    fun anUnownedReturnedDocumentReservesAndReadsExactlyOnce() = runTest {
        var current = false
        var reads = 0
        val workspace = NodeConfigImportWorkspace(this) { current }
        assertTrue(
            workspace.recoverPickedConfig(
                readSelected = {
                    reads += 1
                    "selected"
                },
                showReview = { current = true },
            ),
        )
        val state = assertNotNull(workspace.pendingState)
        assertTrue(state.isParsing)
        assertEquals(0, reads)
        val reader = assertNotNull(workspace.takeRecoveredReader(state))
        assertNull(workspace.takeRecoveredReader(state))
        assertEquals("selected", reader())
        assertEquals(1, reads)
    }

    @Test
    fun aReentrantIntermediateRouteCannotRetireTheAdmittedDocument() = runTest {
        var current = false
        val workspace = NodeConfigImportWorkspace(this) { current }
        assertTrue(
            workspace.recoverPickedConfig(
                readSelected = { "selected" },
                showReview = {
                    workspace.retireIfDestinationChanged()
                    current = true
                },
            ),
        )
        assertNotNull(workspace.takeRecoveredReader(assertNotNull(workspace.pendingState)))
    }

    @Test
    fun aFailedOrUnmatchedRouteDropsTheReader() = runTest {
        val workspace = NodeConfigImportWorkspace(this) { false }
        assertFalse(workspace.recoverPickedConfig({ error("Abandoned reader ran") }) {})
        assertNull(workspace.pendingState)
        val failure = IllegalStateException("routing failed")
        var thrown: Throwable? = null
        try {
            workspace.recoverPickedConfig({ error("Abandoned reader ran") }) { throw failure }
        } catch (error: IllegalStateException) {
            thrown = error
        }
        assertSame(failure, thrown)
        assertNull(workspace.pendingState)
    }

    @Test
    fun aDuplicateCannotReplaceTheStagedReaderOrReroute() = runTest {
        val workspace = NodeConfigImportWorkspace(this)
        assertTrue(workspace.recoverPickedConfig({ "first" }) {})
        val state = assertNotNull(workspace.pendingState)
        assertFalse(workspace.recoverPickedConfig({ "second" }) { error("Duplicate rerouted") })
        assertSame(state, workspace.pendingState)
        assertEquals("first", assertNotNull(workspace.takeRecoveredReader(state))())
    }

    @Test
    fun existingPendingPreviewErrorOrConfirmedStateRejectsRecovery() = runTest {
        for (kind in Ownership.entries) {
            val workspace = NodeConfigImportWorkspace(this)
            val state = NodeConfigImportState()
            when (kind) {
                Ownership.PENDING -> {
                    assertTrue(workspace.claimPick(state))
                    state.isParsing = true
                }
                Ownership.PREVIEW -> {
                    assertTrue(workspace.claimPick(state))
                    state.importedConfig = NodeConfigPreview(rawJson = """{"name":"Selected"}""", name = "Selected")
                }
                Ownership.ERROR -> {
                    assertTrue(workspace.claimPick(state))
                    state.errorMessage = "visible"
                }
                Ownership.CONFIRMED -> assertTrue(workspace.claim(state))
            }
            assertFalse(workspace.recoverPickedConfig({ error("Busy reader ran") }) { error("Busy rerouted") })
        }
    }

    @Test
    fun leavingBeforeConsumptionDiscardsTheDocumentAndAllowsAFreshPick() = runTest {
        var current = true
        val workspace = NodeConfigImportWorkspace(this) { current }
        assertTrue(workspace.recoverPickedConfig({ error("Abandoned reader ran") }) {})
        val retired = assertNotNull(workspace.pendingState)
        current = false
        workspace.retireIfDestinationChanged()
        assertNull(workspace.pendingState)
        assertNull(workspace.takeRecoveredReader(retired))
        current = true
        val fresh = NodeConfigImportState()
        assertTrue(workspace.claimPick(fresh))
        assertNull(workspace.takeRecoveredReader(fresh))
    }

    @Test
    fun leavingDuringAReadCancelsTheInstalledProcessChild() = runTest {
        var current = true
        val workspace = NodeConfigImportWorkspace(this) { current }
        val held = CompletableDeferred<String>()
        assertTrue(workspace.recoverPickedConfig({ held.await() }) {})
        val state = assertNotNull(workspace.pendingState)
        val reader = assertNotNull(workspace.takeRecoveredReader(state))
        val job = launch(start = CoroutineStart.UNDISPATCHED) { reader() }
        workspace.installPickJob(state, job)
        current = false
        workspace.retireIfDestinationChanged()
        job.join()
        assertTrue(job.isCancelled)
        assertNull(workspace.pendingState)
    }

    @Test
    fun aStagedReaderSurvivesPresentationReplacementButCompletedPreviewIsReleased() = runTest {
        val workspace = NodeConfigImportWorkspace(this)
        assertTrue(workspace.recoverPickedConfig({ "selected" }) {})
        val state = assertNotNull(workspace.pendingState)
        val outgoing = workspace.acquirePresentation(state)
        workspace.release(outgoing)
        assertSame(state, workspace.pendingState)
        assertNotNull(workspace.takeRecoveredReader(state))
        state.importedConfig = NodeConfigPreview(rawJson = """{"name":"Selected"}""", name = "Selected")
        state.isParsing = false
        workspace.release(workspace.acquirePresentation(state))
        assertNull(workspace.pendingState)
    }

    @Test
    fun theSharedLauncherUsesTheReturnedReaderOnceWithoutOpeningAnotherPicker() = runTest {
        val workspace = NodeConfigImportWorkspace(this)
        val returned = CompletableDeferred<String>()
        var reads = 0
        assertTrue(
            workspace.recoverPickedConfig(
                readSelected = {
                    reads += 1
                    returned.await()
                },
                showReview = {},
            ),
        )
        val state = assertNotNull(workspace.pendingState)
        val request = ConfigImportPickRequest(
            pickJsonFile = { error("Unexpected fresh picker") },
            loadDeviceDiff = { NodeConfigDeviceDiff(name = null, radio = null, position = null) },
            claim = { true },
            isCurrent = { workspace.isPickCurrent(state) },
            installJob = { workspace.installPickJob(state, it) },
            configErrorText = { null },
            unmappedConfigError = "Could not import the configuration.",
            state = state,
        )
        launchRecoveredConfigImportPick(workspace, state, request)
        launchRecoveredConfigImportPick(workspace, state, request)
        runCurrent()
        assertEquals(1, reads)
        assertNull(state.importedConfig)
        assertTrue(state.isParsing)
        returned.complete("""{"name":"Recovered"}""")
        runCurrent()
        assertEquals("Recovered", state.importedConfig?.name)
        assertFalse(state.isParsing)
        assertFalse(state.showConfirmation)
        assertFalse(state.isApplying)
    }

    @Test
    fun theSharedLauncherReportsAReadFailureWithoutApplying() = runTest {
        val workspace = NodeConfigImportWorkspace(this)
        assertTrue(workspace.recoverPickedConfig({ throw IllegalStateException("private detail") }) {})
        val state = assertNotNull(workspace.pendingState)
        launchRecoveredConfigImportPick(
            workspace,
            state,
            ConfigImportPickRequest(
                pickJsonFile = { error("Unexpected fresh picker") },
                loadDeviceDiff = { NodeConfigDeviceDiff(name = null, radio = null, position = null) },
                claim = { true },
                isCurrent = { workspace.isPickCurrent(state) },
                installJob = { workspace.installPickJob(state, it) },
                configErrorText = { "mapped read failure" },
                unmappedConfigError = "Could not import the configuration.",
                state = state,
            ),
        )
        runCurrent()
        assertEquals("mapped read failure", state.errorMessage)
        assertNull(state.importedConfig)
        assertFalse(state.isApplying)
        assertFalse(state.isParsing)
    }

    private enum class Ownership { PENDING, PREVIEW, ERROR, CONFIRMED }
}

@OptIn(ExperimentalCoroutinesApi::class)
class NodeConfigExportWriteTest {
    @Test
    fun anExportRunsAndClearsTheSpinner() = runTest {
        val harness = ExportHarness()
        launchNodeConfigExport(exportScope(), harness.request())
        advanceUntilIdle()

        assertEquals(1, harness.exports)
        assertEquals(listOf<String?>(null), harness.errors)
        assertEquals(listOf(true, false), harness.exporting)
    }

    @Test
    fun anExportWithNothingSelectedDoesNotStart() = runTest {
        val harness = ExportHarness(hasSelection = false)
        launchNodeConfigExport(exportScope(), harness.request())
        advanceUntilIdle()

        assertEquals(0, harness.exports)
        assertTrue(harness.exporting.isEmpty())
        assertTrue(harness.errors.isEmpty())
    }

    @Test
    fun anInFlightExportDoesNotStartAnother() = runTest {
        val harness = ExportHarness(inFlight = true)
        launchNodeConfigExport(exportScope(), harness.request())
        advanceUntilIdle()

        assertEquals(0, harness.exports)
        assertTrue(harness.exporting.isEmpty())
        assertTrue(harness.errors.isEmpty())
    }

    @Test
    fun anExportExceptionReportsTheFallback() = runTest {
        val harness = ExportHarness(body = { throw IllegalArgumentException("bad export") })
        launchNodeConfigExport(exportScope(), harness.request())
        advanceUntilIdle()

        assertEquals(listOf(null, EXPORT_FAILED), harness.errors)
        assertEquals(0, harness.exports)
        assertEquals(listOf(true, false), harness.exporting)
    }

    @Test
    fun aMappedExportExceptionUsesThatText() = runTest {
        val harness = ExportHarness(
            body = { throw IllegalStateException("No radio connected") },
            bridgeErrorText = { error -> error.message },
        )
        launchNodeConfigExport(exportScope(), harness.request())
        advanceUntilIdle()

        assertEquals(listOf(null, "No radio connected"), harness.errors)
        assertEquals(0, harness.exports)
    }

    @Test
    fun aCancelledExportPropagatesAndDoesNotRecordAFailure() = runTest {
        val cancelled = CancellationException("superseded")
        val harness = ExportHarness(body = { throw cancelled })
        val scope = exportScope()
        launchNodeConfigExport(scope, harness.request())
        val child = scope.coroutineContext[Job]!!.children.single()
        var cause: Throwable? = null
        child.invokeOnCompletion { cause = it }
        advanceUntilIdle()

        assertSame(cancelled, cause)
        assertEquals(0, harness.exports)
        assertEquals(listOf<String?>(null), harness.errors)
        assertEquals(listOf(true, false), harness.exporting)
    }
}

private const val EXPORT_FAILED = "export failed"

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.exportScope(onError: (Throwable) -> Unit = {}): CoroutineScope = CoroutineScope(
    SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, error -> onError(error) },
)

private class ExportHarness(
    private val inFlight: Boolean = false,
    private val hasSelection: Boolean = true,
    private val bridgeErrorText: (Throwable) -> String? = { null },
    private val body: suspend () -> Unit = {},
) {
    val errors = mutableListOf<String?>()
    val exporting = mutableListOf<Boolean>()
    var exports = 0

    suspend fun export() {
        body()
        exports += 1
    }

    fun request(): NodeConfigExportWrite = NodeConfigExportWrite(
        inFlight = inFlight,
        hasSelection = hasSelection,
        onExport = ::export,
        onExporting = { exporting += it },
        onError = { errors += it },
        bridgeErrorText = bridgeErrorText,
        exportFailedMessage = EXPORT_FAILED,
    )
}

class NodeConfigImportWorkspaceTest {
    @Test
    fun completedImportSurvivesRemountButRetiresOnRouteDeparture() = runTest {
        var current = true
        val workspace = NodeConfigImportWorkspace(this) { current }
        val state = NodeConfigImportState().apply {
            importedConfig = NodeConfigPreview(rawJson = """{"name":"Relay"}""", name = "Relay")
        }
        assertTrue(workspace.claim(state))
        state.isApplying = false
        state.importComplete = true

        workspace.release(workspace.acquirePresentation(state))
        val remounted = requireNotNull(workspace.confirmedState)
        assertSame(state, remounted)
        assertTrue(remounted.importComplete)
        assertEquals("Relay", remounted.importedConfig?.name)

        val presentation = workspace.acquirePresentation(remounted)
        current = false
        workspace.retireIfDestinationChanged()
        assertNull(workspace.confirmedState)
        workspace.release(presentation)
        assertNull(workspace.confirmedState)
    }

    @Test
    fun disposingAnOlderIdleMountCannotDiscardAnotherMountsConfirmedImport() = runTest {
        val workspace = NodeConfigImportWorkspace(this)
        val olderMount = NodeConfigImportState()
        val replacementMount = NodeConfigImportState()
        val olderPresentation = workspace.acquirePresentation(olderMount)
        val replacementPresentation = workspace.acquirePresentation(replacementMount)
        assertTrue(workspace.claim(olderMount))
        olderMount.isApplying = false
        olderMount.importComplete = true
        assertTrue(workspace.claim(replacementMount))
        workspace.release(olderPresentation)
        assertSame(replacementMount, workspace.confirmedState)
        assertTrue(replacementMount.isApplying)
        workspace.release(replacementPresentation)
        assertSame(replacementMount, workspace.confirmedState)
        replacementMount.isApplying = false
        workspace.release(workspace.acquirePresentation(replacementMount))
        assertNull(workspace.confirmedState)
    }

    @Test
    fun aSecondMountCannotClaimAnotherImportBeforeTheConfirmedOneFinishes() = runTest {
        val workspace = NodeConfigImportWorkspace(this)
        val originalMount = NodeConfigImportState()
        val replacementMount = NodeConfigImportState()
        assertTrue(workspace.claim(originalMount))
        assertFalse(workspace.claim(replacementMount))
        assertFalse(replacementMount.isApplying)
        assertSame(originalMount, workspace.confirmedState)
        originalMount.isApplying = false
        assertTrue(workspace.claim(replacementMount))
        assertSame(replacementMount, workspace.confirmedState)
    }

    @Test
    fun pendingSelectionSurvivesDisposalAndAdoptsItsCompletedResult() = runTest {
        val workspace = NodeConfigImportWorkspace(this)
        val state = NodeConfigImportState()
        val returned = CompletableDeferred<Unit>()
        val originalPresentation = workspace.acquirePresentation(state)
        assertTrue(workspace.claimPick(state))
        state.isParsing = true
        val job = launch(start = CoroutineStart.UNDISPATCHED) { returned.await() }
        workspace.installPickJob(state, job)
        workspace.release(originalPresentation)
        assertSame(state, workspace.pendingState)
        assertTrue(job.isActive)
        returned.complete(Unit)
        job.join()
        state.importedConfig = NodeConfigPreview(rawJson = """{"name":"Selected"}""", name = "Selected")
        state.isParsing = false
        assertSame(state, workspace.pendingState)
        workspace.release(workspace.acquirePresentation(state))
        assertNull(workspace.pendingState)
    }

    @Test
    fun actualRouteDepartureRetiresTheOriginalPendingJob() = runTest {
        var current = true
        val workspace = NodeConfigImportWorkspace(this) { current }
        val state = NodeConfigImportState()
        val originalPresentation = workspace.acquirePresentation(state)
        val replacementPresentation = workspace.acquirePresentation(state)
        assertTrue(workspace.claimPick(state))
        state.isParsing = true
        val job = launch(start = CoroutineStart.UNDISPATCHED) { CompletableDeferred<Unit>().await() }
        workspace.installPickJob(state, job)
        current = false
        assertFalse(workspace.isPickCurrent(state))
        job.join()
        assertTrue(job.isCancelled)
        assertNull(workspace.pendingState)
        assertFalse(workspace.claimPick(NodeConfigImportState()))
        workspace.release(originalPresentation)
        workspace.release(replacementPresentation)
        assertNull(workspace.pendingState)
    }

    @Test
    fun disposingAnOldStateCannotCancelItsReplacementPick() = runTest {
        var current = true
        val workspace = NodeConfigImportWorkspace(this) { current }
        val retired = NodeConfigImportState()
        val retiredPresentation = workspace.acquirePresentation(retired)
        assertTrue(workspace.claimPick(retired))
        retired.isParsing = true
        current = false
        workspace.retireIfDestinationChanged()
        current = true
        val replacement = NodeConfigImportState()
        assertTrue(workspace.claimPick(replacement))
        replacement.isParsing = true
        val job = launch(start = CoroutineStart.UNDISPATCHED) { CompletableDeferred<Unit>().await() }
        workspace.installPickJob(replacement, job)
        workspace.release(retiredPresentation)
        assertTrue(job.isActive)
        assertSame(replacement, workspace.pendingState)
        assertFalse(workspace.isPickCurrent(retired))
        current = false
        workspace.retireIfDestinationChanged()
        job.join()
    }

    @Test
    fun leavingDuringConfirmedApplyDoesNotCancelOrReplaceIt() = runTest {
        var current = true
        val workspace = NodeConfigImportWorkspace(this) { current }
        val confirmed = NodeConfigImportState()
        val presentation = workspace.acquirePresentation(confirmed)
        assertTrue(workspace.claim(confirmed))
        current = false
        workspace.retireIfDestinationChanged()
        workspace.release(presentation)
        assertSame(confirmed, workspace.confirmedState)
        assertTrue(confirmed.isApplying)
        current = true
        assertFalse(workspace.claimPick(NodeConfigImportState()))
    }

    @Test
    fun eachRemainingPresentationKeepsTheSharedPreviewInEitherDisposalOrder() = runTest {
        for (disposeOriginalFirst in listOf(true, false)) {
            val workspace = NodeConfigImportWorkspace(this)
            val state = NodeConfigImportState()
            assertTrue(workspace.claimPick(state))
            state.importedConfig = NodeConfigPreview(rawJson = """{"name":"Selected"}""", name = "Selected")
            val original = workspace.acquirePresentation(state)
            val replacement = workspace.acquirePresentation(state)
            val third = workspace.acquirePresentation(state)
            val first = if (disposeOriginalFirst) original else replacement
            val second = if (disposeOriginalFirst) replacement else original
            workspace.release(first)
            assertSame(state, workspace.pendingState)
            workspace.release(first)
            assertSame(state, workspace.pendingState)
            workspace.release(second)
            assertSame(state, workspace.pendingState)
            workspace.release(third)
            assertNull(workspace.pendingState)
        }
    }

    @Test
    fun anUnacquiredTokenCannotReleaseTheCurrentCompletedPreview() = runTest {
        val workspace = NodeConfigImportWorkspace(this)
        val state = NodeConfigImportState()
        assertTrue(workspace.claimPick(state))
        state.importedConfig = NodeConfigPreview(rawJson = """{"name":"Selected"}""", name = "Selected")
        val presentation = workspace.acquirePresentation(state)
        workspace.release(NodeConfigImportWorkspace.Presentation(state))
        assertSame(state, workspace.pendingState)
        workspace.release(presentation)
        assertNull(workspace.pendingState)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class RadioPresetRetryFixtureTest {
    @Test
    fun aFailedPresetApplyRetriesOnceWithoutADuplicateRadioCommand() = runTest {
        val preset = RadioPresets.all.first()
        val alert = RetryAlertState()
        val errorMessage = mutableListOf<String?>()
        var radioCommands = 0
        var snapshot: RadioDeviceSnapshot? = null
        val scope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, _ -> },
        )

        launchRadioPresetApply(
            scope,
            RadioPresetWrite(
                preset = preset,
                repeatEnabled = false,
                inFlight = false,
                snapshot = ORIGINAL_SNAPSHOT,
                onApplyPreset = {
                    radioCommands += 1
                    if (radioCommands == 1) throw IllegalStateException(NOT_CONNECTED)
                },
                onApplyRepeatPreset = { error("unused") },
                otherParamsProvider = { null },
                onInFlight = {},
                onError = { errorMessage += it },
                onSnapshot = { snapshot = it },
                onOtherParams = {},
                settingsErrorText = { it.message ?: "settings failed" },
                retryAlert = alert,
                onMaxRetriesExceeded = {},
            ),
        )
        advanceUntilIdle()

        assertEquals(1, radioCommands)
        assertEquals(listOf<String?>(null), errorMessage)
        assertTrue(alert.isPresented)
        assertEquals(NOT_CONNECTED, alert.message)
        assertNull(snapshot?.appliedRadioPresetID)

        alert.retry()
        advanceUntilIdle()

        assertEquals(2, radioCommands)
        assertEquals(preset.id, snapshot?.appliedRadioPresetID)
        assertEquals(preset.frequencyKHz, snapshot?.frequencyKHz)
        assertFalse(alert.isPresented)
        assertEquals(listOf<String?>(null, null), errorMessage)
    }

    private companion object {
        const val NOT_CONNECTED: String = "No radio connected"
        val ORIGINAL_SNAPSHOT = RadioDeviceSnapshot(
            frequencyKHz = 1L,
            bandwidthHz = 125_000L,
            spreadingFactor = 7,
            codingRate = 5,
        )
    }
}
