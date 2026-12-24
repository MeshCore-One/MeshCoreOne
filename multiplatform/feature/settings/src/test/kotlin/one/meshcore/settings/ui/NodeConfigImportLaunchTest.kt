package one.meshcore.settings.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import one.meshcore.core.resources.R
import one.meshcore.settings.ConfigSections
import one.meshcore.settings.ImportPreview
import one.meshcore.settings.ImportProgress
import one.meshcore.settings.ImportStep
import one.meshcore.settings.MeshCoreNodeConfig
import one.meshcore.settings.NodeConfigDeviceDiff
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NodeConfigImportLaunchTest {
    @Test
    fun aFinishedImportPersistsCompletionStateUntilExplicitlyReset() = runTest {
        val scope = importScope()
        val workspace = NodeConfigImportWorkspace(scope)
        val state = NodeConfigImportState().apply {
            importedConfig = MeshCoreNodeConfig(name = "Relay")
            sections = ConfigSections(nodeIdentity = true)
        }
        var refreshed = 0
        var cause: Throwable? = null
        launchConfigImportApply(
            scope,
            applyRequest(
                state = state,
                workspace = workspace,
                importConfig = { onProgress ->
                    onProgress(ImportProgress(ImportStep.NodeName, current = 1, total = 2))
                },
                onImportApplied = { refreshed += 1 },
            ),
        )
        state.importJob!!.invokeOnCompletion { cause = it }
        advanceUntilIdle()

        assertNull(cause)
        assertEquals(1, refreshed)
        assertFalse(state.isApplying)
        assertEquals(0.5f, state.applyProgress)
        assertEquals("name", state.applyStepDescription)
        assertTrue(state.importComplete)
        assertEquals("Relay", state.importedConfig?.name)
        assertTrue(state.sections.nodeIdentity)
        assertSame(state, workspace.confirmedState)
        assertNull(state.errorMessage)

        state.resetToFileSelection(workspace)
        assertNull(state.importedConfig)
        assertFalse(state.importComplete)
        assertFalse(state.sections.anySectionSelected)
        assertNull(workspace.confirmedState)
        assertTrue(workspace.claimPick(state))
    }

    @Test
    fun aCompletedImportRejectsDuplicateApplyUntilReset() = runTest {
        val scope = importScope()
        val workspace = NodeConfigImportWorkspace(scope)
        val state = NodeConfigImportState().apply { importedConfig = MeshCoreNodeConfig(name = "Relay") }
        var imported = 0
        val request = applyRequest(state = state, workspace = workspace, importConfig = { imported += 1 })
        launchConfigImportApply(scope, request)
        advanceUntilIdle()
        val completedJob = state.importJob
        assertEquals(1, imported)
        assertTrue(state.importComplete)
        assertFalse(state.claimApply(workspace))
        assertFalse(state.claimApply(null))

        launchConfigImportApply(scope, request)
        advanceUntilIdle()
        assertEquals(1, imported)
        assertSame(completedJob, state.importJob)
        assertTrue(state.importComplete)
        assertEquals("Relay", state.importedConfig?.name)

        state.resetToFileSelection(workspace)
        state.importedConfig = MeshCoreNodeConfig(name = "Second")
        launchConfigImportApply(scope, request)
        advanceUntilIdle()
        assertEquals(2, imported)
        assertTrue(state.importComplete)
        assertEquals("Second", state.importedConfig?.name)
    }

    @Test
    fun anotherApplyCannotStartWhileTheFirstImporterIsPending() = runTest {
        val state = NodeConfigImportState().apply { importedConfig = MeshCoreNodeConfig(name = "Relay") }
        val scope = importScope()
        val finished = CompletableDeferred<Unit>()
        var imports = 0
        var refreshes = 0
        val request = applyRequest(
            state = state,
            importConfig = {
                imports += 1
                finished.await()
            },
            onImportApplied = { refreshes += 1 },
        )
        launchConfigImportApply(scope, request)
        runCurrent()
        val originalJob = state.importJob
        launchConfigImportApply(scope, request)
        runCurrent()
        assertEquals(1, imports)
        assertEquals(0, refreshes)
        assertSame(originalJob, state.importJob)
        assertTrue(state.isApplying)
        finished.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, refreshes)
        assertFalse(state.isApplying)
        assertTrue(state.importComplete)
        assertEquals("Relay", state.importedConfig?.name)
    }

    @Test
    fun immediateCompletionInstallsItsJobAndPersistsCompletionState() = runTest {
        val state = NodeConfigImportState().apply { importedConfig = MeshCoreNodeConfig(name = "Relay") }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        var imports = 0
        launchConfigImportApply(scope, applyRequest(state = state, importConfig = { imports += 1 }))
        assertEquals(1, imports)
        assertFalse(state.isApplying)
        assertTrue(state.importComplete)
        assertEquals("Relay", state.importedConfig?.name)
        assertTrue(state.importJob!!.isCompleted)
    }

    @Test
    fun anApplyExceptionBeforeAWriteReportsTheMappedText() = runTest {
        val state = NodeConfigImportState()
        var cause: Throwable? = null
        launchConfigImportApply(
            importScope(),
            applyRequest(
                state = state,
                importConfig = { throw IllegalArgumentException("bad plan") },
                configErrorText = { error -> error.message },
            ),
        )
        state.importJob!!.invokeOnCompletion { cause = it }
        advanceUntilIdle()

        assertEquals("bad plan", state.errorMessage)
        assertFalse(state.isApplying)
        assertFalse(state.importComplete)
        assertNull(cause)
    }

    @Test
    fun anApplyExceptionAfterAWriteUsesThePartialTemplate() = runTest {
        val state = NodeConfigImportState()
        launchConfigImportApply(
            importScope(),
            applyRequest(
                state = state,
                importConfig = { onProgress ->
                    onProgress(ImportProgress(ImportStep.RadioParameters, current = 1, total = 1))
                    throw IllegalArgumentException("bad plan")
                },
            ),
        )
        advanceUntilIdle()

        assertEquals("Stopped after a write: $UNMAPPED", state.errorMessage)
        assertEquals("radio", state.applyStepDescription)
        assertEquals(1f, state.applyProgress)
        assertFalse(state.isApplying)
    }

    @Test
    fun aCancelledApplyBeforeAWriteReportsTheCancelTextAndPropagates() = runTest {
        val state = NodeConfigImportState()
        val scope = importScope()
        val cancelled = CancellationException("superseded")
        var cause: Throwable? = null
        launchConfigImportApply(
            scope,
            applyRequest(state = state, importConfig = { throw cancelled }),
        )
        state.importJob!!.invokeOnCompletion { cause = it }
        advanceUntilIdle()

        assertSame(cancelled, cause)
        assertEquals(CANCELLED, state.errorMessage)
        assertFalse(state.isApplying)
    }

    @Test
    fun cancellingACompletedImportJobKeepsTheFinishedImport() = runTest {
        val state = NodeConfigImportState().apply { importedConfig = MeshCoreNodeConfig(name = "Relay") }
        launchConfigImportApply(
            importScope(),
            applyRequest(
                state = state,
                importConfig = { onProgress ->
                    onProgress(ImportProgress(ImportStep.TxPower, current = 1, total = 1))
                },
            ),
        )
        advanceUntilIdle()
        assertTrue(state.importJob!!.isCompleted)
        state.importJob!!.cancel()
        advanceUntilIdle()

        assertNull(state.errorMessage)
        assertTrue(state.importComplete)
        assertEquals("Relay", state.importedConfig?.name)
    }

    @Test
    fun appliedSectionSummariesIncludeOnlySelectedPresentSections() {
        val config = MeshCoreNodeConfig(
            name = "Relay",
            radioSettings = MeshCoreNodeConfig.RadioSettings(
                frequency = 915_000u,
                bandwidth = 250_000u,
                spreadingFactor = 11u,
                codingRate = 5u,
                txPower = 22,
            ),
            positionSettings = MeshCoreNodeConfig.PositionSettings(latitude = "37.7749", longitude = "-122.4194"),
            otherSettings = MeshCoreNodeConfig.OtherSettings(manualAddContacts = 1u),
            channels = listOf(
                MeshCoreNodeConfig.ChannelConfig(name = "Primary", secret = "00".repeat(16)),
                MeshCoreNodeConfig.ChannelConfig(name = "Ops", secret = "11".repeat(16)),
            ),
            contacts = listOf(
                MeshCoreNodeConfig.ContactConfig(
                    type = 1u,
                    name = "Alice",
                    publicKey = "aa".repeat(32),
                    flags = 0u,
                    latitude = "0",
                    longitude = "0",
                    lastAdvert = 0u,
                    lastModified = 0u,
                ),
            ),
        )
        val sections = ConfigSections(
            nodeIdentity = true,
            radioSettings = true,
            positionSettings = false,
            otherSettings = true,
            channels = true,
            contacts = true,
        )

        val rows = appliedConfigSectionSummaries(config, sections)
        assertEquals(
            listOf(
                AppliedConfigSectionSummary(R.string.settings_config_export_node_identity, "Relay"),
                AppliedConfigSectionSummary(
                    R.string.settings_config_export_radio_settings,
                    "915 MHz, BW 250 kHz, SF 11, CR 5",
                ),
                AppliedConfigSectionSummary(R.string.settings_config_export_other_settings),
                AppliedConfigSectionSummary(R.string.settings_config_export_channels, "2", trailingValue = true),
                AppliedConfigSectionSummary(R.string.settings_config_export_contacts, "1", trailingValue = true),
            ),
            rows,
        )
    }

    @Test
    fun aCancelledApplyAfterAWriteReportsThePartialCancelText() = runTest {
        val cancelled = CancellationException("superseded")
        val state = NodeConfigImportState()
        val scope = importScope()
        var cause: Throwable? = null
        launchConfigImportApply(
            scope,
            applyRequest(
                state = state,
                importConfig = { onProgress ->
                    onProgress(ImportProgress(ImportStep.TxPower, current = 1, total = 4))
                    throw cancelled
                },
            ),
        )
        state.importJob!!.invokeOnCompletion { cause = it }
        advanceUntilIdle()

        assertSame(cancelled, cause)
        assertEquals(CANCELLED_PARTIAL, state.errorMessage)
        assertEquals(0.25f, state.applyProgress)
    }

    @Test
    fun aPickedConfigDecodesAndLoadsTheDiff() = runTest {
        val state = NodeConfigImportState()
        val diff = NodeConfigDeviceDiff(name = "Live", radio = null, position = null)
        launchConfigImportPick(
            importScope(),
            pickRequest(state = state, pick = { CONFIG_JSON }, load = { diff }),
        )
        advanceUntilIdle()

        assertEquals("Relay", state.importedConfig?.name)
        assertTrue(state.sections.nodeIdentity)
        assertFalse(state.sections.channels)
        assertSame(diff, state.deviceDiff)
        assertNull(state.errorMessage)
        assertFalse(state.isParsing)
    }

    @Test
    fun aDismissedPickerClearsTheSpinnerWithoutAConfig() = runTest {
        val state = NodeConfigImportState()
        launchConfigImportPick(importScope(), pickRequest(state = state, pick = { null }))
        advanceUntilIdle()

        assertNull(state.importedConfig)
        assertNull(state.errorMessage)
        assertFalse(state.isParsing)
    }

    @Test
    fun aBadConfigFileReportsTheMappedText() = runTest {
        val state = NodeConfigImportState()
        launchConfigImportPick(
            importScope(),
            pickRequest(
                state = state,
                pick = { "not-json" },
                configErrorText = { error ->
                    if (error is SerializationException) "not a node config" else null
                },
            ),
        )
        advanceUntilIdle()

        assertEquals("not a node config", state.errorMessage)
        assertNull(state.importedConfig)
        assertFalse(state.isParsing)
    }

    @Test
    fun aDiffLoadFailureStillKeepsTheDecodedConfig() = runTest {
        val state = NodeConfigImportState()
        launchConfigImportPick(
            importScope(),
            pickRequest(
                state = state,
                pick = { CONFIG_JSON },
                load = { throw IllegalStateException("diff failed") },
            ),
        )
        advanceUntilIdle()

        assertEquals("Relay", state.importedConfig?.name)
        assertNull(state.deviceDiff)
        assertNull(state.errorMessage)
        assertFalse(state.isParsing)
    }

    @Test
    fun aCancelledDiffLoadPropagatesAndClearsTheSpinner() = runTest {
        val cancelled = CancellationException("diff cancelled")
        val state = NodeConfigImportState()
        val scope = importScope()
        var cause: Throwable? = null
        launchConfigImportPick(scope, pickRequest(state = state, load = { throw cancelled }))
        val child = scope.coroutineContext[Job]!!.children.single()
        child.invokeOnCompletion { cause = it }
        advanceUntilIdle()

        assertSame(cancelled, cause)
        assertEquals("Relay", state.importedConfig?.name)
        assertNull(state.errorMessage)
        assertFalse(state.isParsing)
    }

    @Test
    fun aPickAlreadyRunningDoesNotStart() = runTest {
        val state = NodeConfigImportState().apply { isParsing = true }
        var installedJob: Job? = null
        launchConfigImportPick(importScope(), pickRequest(state = state, installJob = { installedJob = it }))
        advanceUntilIdle()

        assertNull(state.errorMessage)
        assertNull(installedJob)
    }

    @Test
    fun aCancelledPickPropagatesWithoutAFailure() = runTest {
        val cancelled = CancellationException("superseded")
        val state = NodeConfigImportState()
        val scope = importScope()
        var cause: Throwable? = null
        launchConfigImportPick(
            scope,
            pickRequest(state = state, pick = { throw cancelled }),
        )
        val child = scope.coroutineContext[Job]!!.children.single()
        child.invokeOnCompletion { cause = it }
        advanceUntilIdle()

        assertSame(cancelled, cause)
        assertNull(state.errorMessage)
        assertNull(state.importedConfig)
        assertFalse(state.isParsing)
    }

    @Test
    fun aPreviewShowsConfirmationAndTheOverwriteFlag() = runTest {
        val state = NodeConfigImportState()
        launchConfigImportPreview(
            importScope(),
            previewRequest(state = state, preview = { ImportPreview(channelsOverwriteExisting = true) }),
        )
        advanceUntilIdle()

        assertTrue(state.channelsWouldOverwrite)
        assertTrue(state.showConfirmation)
        assertFalse(state.isPreparingConfirmation)
        assertNull(state.errorMessage)
    }

    @Test
    fun aPreviewAlreadyRunningDoesNotStart() = runTest {
        val state = NodeConfigImportState().apply { isPreparingConfirmation = true }
        var invoked = false
        launchConfigImportPreview(
            importScope(),
            previewRequest(
                state = state,
                preview = {
                    invoked = true
                    ImportPreview(channelsOverwriteExisting = false)
                },
            ),
        )
        advanceUntilIdle()

        assertFalse(invoked)
        assertFalse(state.showConfirmation)
    }

    @Test
    fun aPreviewExceptionReportsTheMappedText() = runTest {
        val state = NodeConfigImportState()
        launchConfigImportPreview(
            importScope(),
            previewRequest(state = state, preview = { throw IllegalArgumentException("bad preview") }),
        )
        advanceUntilIdle()

        assertEquals(UNMAPPED, state.errorMessage)
        assertFalse(state.showConfirmation)
        assertFalse(state.isPreparingConfirmation)
    }

    @Test
    fun aCancelledPreviewPropagatesWithoutAFailure() = runTest {
        val cancelled = CancellationException("superseded")
        val state = NodeConfigImportState()
        val scope = importScope()
        var cause: Throwable? = null
        launchConfigImportPreview(
            scope,
            previewRequest(state = state, preview = { throw cancelled }),
        )
        val child = scope.coroutineContext[Job]!!.children.single()
        child.invokeOnCompletion { cause = it }
        advanceUntilIdle()

        assertSame(cancelled, cause)
        assertNull(state.errorMessage)
        assertFalse(state.showConfirmation)
        assertFalse(state.isPreparingConfirmation)
    }
}

private const val CONFIG_JSON = """{"name":"Relay"}"""
private const val UNMAPPED = "Could not import the configuration."
private const val CANCELLED = "Import cancelled."
private const val CANCELLED_PARTIAL = "Import cancelled after a write."
private const val PARTIAL_TEMPLATE = "Stopped after a write: %s"

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.importScope(onError: (Throwable) -> Unit = {}): CoroutineScope = CoroutineScope(
    SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, error -> onError(error) },
)

private fun applyRequest(
    state: NodeConfigImportState,
    workspace: NodeConfigImportWorkspace? = null,
    importConfig: suspend (onProgress: (ImportProgress) -> Unit) -> Unit = {},
    onImportApplied: suspend () -> Unit = {},
    configErrorText: (Throwable) -> String? = { null },
) = ConfigImportApplyRequest(
    importConfig = importConfig,
    onImportApplied = onImportApplied,
    describeStep = { step ->
        when (step) {
            ImportStep.NodeName -> "name"
            ImportStep.RadioParameters -> "radio"
            else -> "other"
        }
    },
    configErrorText = configErrorText,
    unmappedConfigError = UNMAPPED,
    cancelledMsg = CANCELLED,
    cancelledPartialMsg = CANCELLED_PARTIAL,
    failedPartialTemplate = PARTIAL_TEMPLATE,
    state = state,
    workspace = workspace,
)
private fun pickRequest(
    state: NodeConfigImportState,
    pick: suspend () -> String? = { CONFIG_JSON },
    load: suspend () -> NodeConfigDeviceDiff = {
        NodeConfigDeviceDiff(name = null, radio = null, position = null)
    },
    configErrorText: (Throwable) -> String? = { null },
    installJob: (Job) -> Unit = {},
) = ConfigImportPickRequest(
    pickJsonFile = pick,
    loadDeviceDiff = load,
    claim = { true },
    isCurrent = { true },
    installJob = installJob,
    configErrorText = configErrorText,
    unmappedConfigError = UNMAPPED,
    state = state,
)
private fun previewRequest(
    state: NodeConfigImportState,
    preview: suspend () -> ImportPreview = { ImportPreview(channelsOverwriteExisting = false) },
    configErrorText: (Throwable) -> String? = { null },
) = ConfigImportPreviewRequest(
    preview = preview,
    configErrorText = configErrorText,
    unmappedConfigError = UNMAPPED,
    state = state,
)
