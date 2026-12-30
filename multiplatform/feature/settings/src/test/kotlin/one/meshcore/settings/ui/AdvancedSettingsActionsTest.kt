package one.meshcore.settings.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.AppBackupError
import one.meshcore.backup.BackupImportPreview
import one.meshcore.backup.BackupImportResult
import one.meshcore.backup.MAX_BACKUP_COMPRESSED_BYTES
import one.meshcore.backup.MAX_BACKUP_UNCOMPRESSED_BYTES
import one.meshcore.backup.StagedBackup
import one.meshcore.battery.OCVPreset
import one.meshcore.battery.OcvCurveError
import one.meshcore.connection.TransportType
import one.meshcore.contact.AutoAddMode
import one.meshcore.core.resources.R
import one.meshcore.settings.NodesAutoAddDraft
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AdvancedSettingsActionsTest {
    @Test
    fun aRebootClearsTheSpinner() = runTest {
        val harness = RebootHarness()
        launchDeviceReboot(actionScope(), harness.request())
        advanceUntilIdle()

        assertEquals(1, harness.reboots)
        assertEquals(listOf<String?>(null), harness.errors)
        assertEquals(listOf(true, false), harness.rebooting)
    }

    @Test
    fun aRebootExceptionReportsTheSettingsText() = runTest {
        val harness = RebootHarness(body = { throw IllegalArgumentException("bad reboot") })
        launchDeviceReboot(actionScope(), harness.request())
        advanceUntilIdle()

        assertEquals(listOf(null, "bad reboot"), harness.errors)
        assertEquals(0, harness.reboots)
        assertEquals(listOf(true, false), harness.rebooting)
    }

    @Test
    fun aCancelledRebootPropagatesWithoutAFailure() = runTest {
        val cancelled = CancellationException("superseded")
        val harness = RebootHarness(body = { throw cancelled })
        val scope = actionScope()
        launchDeviceReboot(scope, harness.request())
        val child = scope.coroutineContext[Job]!!.children.single()
        child.invokeOnCompletion { harness.cause = it }
        advanceUntilIdle()

        assertSame(cancelled, harness.cause)
        assertEquals(listOf<String?>(null), harness.errors)
        assertEquals(0, harness.reboots)
        assertEquals(listOf(true, false), harness.rebooting)
    }

    @Test
    fun aBatteryCurveSaveWritesThePreset() = runTest {
        val harness = BatteryHarness()
        launchBatteryCurveSave(actionScope(), harness.request())
        advanceUntilIdle()

        assertEquals(OCVPreset.LI_ION, harness.preset)
        assertEquals(CURVE, harness.values)
        assertEquals(listOf<OcvCurveError?>(null), harness.errors)
        assertEquals(listOf(true, false), harness.saving)
    }

    @Test
    fun aBatteryCurveExceptionUsesTheSaveFailedError() = runTest {
        val harness = BatteryHarness(body = { throw IllegalStateException("disk") })
        launchBatteryCurveSave(actionScope(), harness.request())
        advanceUntilIdle()

        assertEquals(listOf<OcvCurveError?>(null, OcvCurveError.SaveFailed), harness.errors)
        assertEquals(null, harness.preset)
        assertEquals(listOf(true, false), harness.saving)
    }

    @Test
    fun aCancelledBatteryCurveSavePropagatesWithoutAFailure() = runTest {
        val cancelled = CancellationException("superseded")
        val harness = BatteryHarness(body = { throw cancelled })
        val scope = actionScope()
        launchBatteryCurveSave(scope, harness.request())
        val child = scope.coroutineContext[Job]!!.children.single()
        child.invokeOnCompletion { harness.cause = it }
        advanceUntilIdle()

        assertSame(cancelled, harness.cause)
        assertEquals(listOf<OcvCurveError?>(null), harness.errors)
        assertEquals(null, harness.preset)
        assertEquals(listOf(true, false), harness.saving)
    }

    @Test
    fun anAutoAddApplyWritesTheDraft() = runTest {
        val harness = AutoAddHarness()
        launchNodesAutoAdd(actionScope(), harness.request())
        advanceUntilIdle()

        assertEquals(DRAFT, harness.applied)
        assertEquals(listOf(false, true), harness.appliedFlags)
        assertEquals(listOf<String?>(null), harness.errors)
        assertFalse(harness.alert.isPresented)
        assertEquals(listOf(true, false), harness.applying)
    }

    @Test
    fun anAutoAddExceptionReportsTheSettingsText() = runTest {
        val harness = AutoAddHarness(body = { throw IllegalArgumentException("bad policy") })
        launchNodesAutoAdd(actionScope(), harness.request())
        advanceUntilIdle()

        assertEquals(listOf(null, "bad policy"), harness.errors)
        assertEquals(listOf(false), harness.appliedFlags)
        assertFalse(harness.alert.isPresented)
        assertEquals(null, harness.applied)
        assertEquals(listOf(true, false), harness.applying)
    }

    @Test
    fun aRetryableAutoAddFailureShowsTheAlert() = runTest {
        val harness = AutoAddHarness(body = { throw IllegalStateException("No radio connected") })
        launchNodesAutoAdd(actionScope(), harness.request())
        advanceUntilIdle()

        assertTrue(harness.alert.isPresented)
        assertEquals("No radio connected", harness.alert.message)
        assertEquals(listOf<String?>(null), harness.errors)
        assertEquals(listOf(false), harness.appliedFlags)
        assertEquals(listOf(true, false), harness.applying)
    }

    @Test
    fun aCancelledAutoAddPropagatesWithoutAFailure() = runTest {
        val cancelled = CancellationException("superseded")
        val harness = AutoAddHarness(body = { throw cancelled })
        val scope = actionScope()
        launchNodesAutoAdd(scope, harness.request())
        val child = scope.coroutineContext[Job]!!.children.single()
        child.invokeOnCompletion { harness.cause = it }
        advanceUntilIdle()

        assertSame(cancelled, harness.cause)
        assertEquals(listOf<String?>(null), harness.errors)
        assertEquals(listOf(false), harness.appliedFlags)
        assertFalse(harness.alert.isPresented)
        assertEquals(listOf(true, false), harness.applying)
    }

    @Test
    fun factoryResetMessageMentionsBluetoothSettingsOnlyForBleWithoutOsBondRemoval() {
        assertEquals(
            R.string.android_settings_danger_zone_alert_reset_message_ble_settings,
            dangerZoneResetMessageResource(TransportType.BLUETOOTH, canDropOsBond = false),
            "BLE on API < 36 cannot drop the OS bond, so reset copy must point to Android Bluetooth settings",
        )
        assertEquals(
            R.string.android_settings_danger_zone_alert_reset_message,
            dangerZoneResetMessageResource(TransportType.BLUETOOTH, canDropOsBond = true),
            "BLE on API 36+ can drop the OS bond without sending the user to Android Bluetooth settings",
        )
        assertEquals(
            R.string.android_settings_danger_zone_alert_reset_message,
            dangerZoneResetMessageResource(TransportType.WIFI, canDropOsBond = false),
            "Wi-Fi reset copy must not mention Android Bluetooth settings",
        )
        assertEquals(
            R.string.android_settings_danger_zone_alert_reset_message,
            dangerZoneResetMessageResource(TransportType.WIFI, canDropOsBond = true),
            "Wi-Fi reset copy must not mention Android Bluetooth settings",
        )
        assertEquals(
            R.string.android_settings_danger_zone_alert_reset_message,
            dangerZoneResetMessageResource(null, canDropOsBond = false),
            "Unknown transport reset copy must use the transport-neutral message",
        )
        assertEquals(
            R.string.android_settings_danger_zone_alert_reset_message,
            dangerZoneResetMessageResource(null, canDropOsBond = true),
            "Unknown transport reset copy must use the transport-neutral message",
        )
    }
}

private val CURVE = listOf(3400, 3300)
private val DRAFT = NodesAutoAddDraft(mode = AutoAddMode.MANUAL)

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.actionScope(onError: (Throwable) -> Unit = {}): CoroutineScope = CoroutineScope(
    SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, error -> onError(error) },
)

private class RebootHarness(private val body: suspend () -> Unit = {}) {
    val errors = mutableListOf<String?>()
    val rebooting = mutableListOf<Boolean>()
    var reboots = 0
    var cause: Throwable? = null

    fun request() = DeviceRebootRequest(
        onReboot = {
            body()
            reboots += 1
        },
        onRebooting = { rebooting += it },
        onError = { errors += it },
        settingsErrorText = { it.message ?: "settings failed" },
    )
}

private class BatteryHarness(private val body: suspend () -> Unit = {}) {
    val errors = mutableListOf<OcvCurveError?>()
    val saving = mutableListOf<Boolean>()
    var preset: OCVPreset? = null
    var values: List<Int>? = null
    var cause: Throwable? = null

    fun request() = BatteryCurveSave(
        preset = OCVPreset.LI_ION,
        values = CURVE,
        onSave = { savedPreset, savedValues ->
            body()
            preset = savedPreset
            values = savedValues
        },
        onSaving = { saving += it },
        onError = { errors += it },
    )
}

private class AutoAddHarness(private val body: suspend () -> Unit = {}) {
    val alert = RetryAlertState()
    val errors = mutableListOf<String?>()
    val applying = mutableListOf<Boolean>()
    val appliedFlags = mutableListOf<Boolean>()
    var applied: NodesAutoAddDraft? = null
    var cause: Throwable? = null

    fun request() = NodesAutoAddApply(
        draft = DRAFT,
        onApply = { draft ->
            body()
            applied = draft
        },
        onApplying = { applying += it },
        onError = { errors += it },
        onApplied = { appliedFlags += it },
        settingsErrorText = { it.message ?: "settings failed" },
        retryAlert = alert,
        onMaxRetriesExceeded = {},
    )
}

class BackupErrorCopyTest {
    private val tenMegabytes = 10 * 1_048_576

    @Test
    fun sizeAndVersionGateArgsFormatMegabytesAndVersionBounds() {
        val oversized = MAX_BACKUP_COMPRESSED_BYTES + tenMegabytes
        val fileCopy = backupErrorCopy(
            BackupFailure(AppBackupError.FileTooLarge(oversized, MAX_BACKUP_COMPRESSED_BYTES)),
        )
        assertEquals(listOf(60, 50), fileCopy.args)

        val uncompressedCopy = backupErrorCopy(
            BackupFailure(AppBackupError.DecompressedTooLarge(MAX_BACKUP_UNCOMPRESSED_BYTES)),
        )
        assertEquals(listOf(512), uncompressedCopy.args)

        val versionCopy = backupErrorCopy(
            BackupFailure(AppBackupError.UnsupportedVersion(found = 4, maxSupported = 2)),
        )
        assertEquals(listOf(4, 2), versionCopy.args)
    }

    @Test
    fun importFailedHeadlineIsNotRepeatedWhenTheGateHadNoDetail() {
        assertFalse(backupImportFailureShowsSeparateDetail(BackupFailure(IllegalStateException())))
        assertFalse(backupImportFailureShowsSeparateDetail(BackupFailure(IllegalStateException(""))))
        assertFalse(backupImportFailureShowsSeparateDetail(BackupFailure(IllegalStateException("   "))))
        assertTrue(backupImportFailureShowsSeparateDetail(BackupFailure(AppBackupError.InvalidFile("bad json"))))
    }

    @Test
    fun diskFullMapsToDedicatedResource() {
        assertEquals(
            R.string.settings_backup_error_disk_full,
            backupErrorCopy(BackupFailure(AppBackupError.DiskFull())).resource,
        )
    }

    @Test
    fun deviceLockedAndRadioErasePendingMapToDedicatedResources() {
        assertEquals(
            R.string.settings_backup_error_device_locked,
            backupErrorCopy(BackupFailure(AppBackupError.DeviceLocked())).resource,
        )
        assertEquals(
            R.string.settings_backup_error_radio_erase_pending,
            backupErrorCopy(BackupFailure(AppBackupError.RadioErasePending())).resource,
        )
    }

    @Test
    fun blankFallbackTitleBranchesOnIsExport() {
        assertEquals(
            R.string.settings_backup_export_error_title,
            backupErrorCopy(BackupFailure(IllegalStateException(""), isExport = true)).resource,
        )
        assertEquals(
            R.string.settings_backup_export_error_title,
            backupErrorCopy(BackupFailure(IllegalStateException("   "), isExport = true)).resource,
        )
        assertEquals(
            R.string.settings_backup_import_error_title,
            backupErrorCopy(BackupFailure(IllegalStateException(""), isExport = false)).resource,
        )
        assertEquals(
            R.string.settings_backup_error_export_failed,
            backupErrorCopy(BackupFailure(IllegalStateException("disk error"), isExport = true)).resource,
        )
        assertEquals(
            R.string.settings_backup_error_import_failed,
            backupErrorCopy(BackupFailure(IllegalStateException("disk error"), isExport = false)).resource,
        )
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BackupImportLaunchTest {
    @Test
    fun aCommitWritesTheImportResult() = runTest {
        val harness = ImportHarness(importScope())
        launchBackupImport(preview(), harness.state(), harness.actions())
        advanceUntilIdle()

        assertEquals(listOf("start", "imported", "finished"), harness.events)
        assertEquals(IMPORTED, harness.imported)
        assertSame(harness.envelope, harness.seenEnvelope)
        assertNull(harness.failed)
        assertNull(harness.cause)
    }

    @Test
    fun aSecondCommitWhileImportingDoesNotImportTwice() = runTest {
        var imports = 0
        val harness = ImportHarness(importScope()) {
            imports += 1
            IMPORTED
        }
        val actions = harness.actions()
        launchBackupImport(preview(), harness.state(), actions)
        launchBackupImport(preview(), harness.state(), actions)
        advanceUntilIdle()

        assertEquals(1, imports)
    }

    @Test
    fun aConnectedRadioSkipsTheImport() = runTest {
        val harness = ImportHarness(importScope())
        launchBackupImport(preview(), harness.state(connected = true), harness.actions())
        advanceUntilIdle()

        assertEquals(listOf("skip"), harness.events)
        assertNull(harness.job)
    }

    @Test
    fun anInvalidManifestSkipsTheImport() = runTest {
        val harness = ImportHarness(importScope())
        launchBackupImport(preview(valid = false), harness.state(), harness.actions())
        advanceUntilIdle()

        assertEquals(listOf("skip"), harness.events)
        assertNull(harness.job)
    }

    @Test
    fun anImportExceptionReportsTheFailure() = runTest {
        val harness = ImportHarness(importScope()) { throw IllegalArgumentException("bad backup") }
        launchBackupImport(preview(), harness.state(), harness.actions())
        harness.job!!.invokeOnCompletion { harness.cause = it }
        advanceUntilIdle()

        assertEquals(listOf("start", "failed", "finished"), harness.events)
        assertEquals("bad backup", harness.failed?.message)
        assertNull(harness.imported)
        assertNull(harness.cause)
    }

    @Test
    fun aCancelledImportMarksCancelledAndPropagates() = runTest {
        val cancelled = CancellationException("superseded")
        val harness = ImportHarness(importScope()) { throw cancelled }
        launchBackupImport(preview(), harness.state(), harness.actions())
        harness.job!!.invokeOnCompletion { harness.cause = it }
        advanceUntilIdle()

        assertSame(cancelled, harness.cause)
        assertEquals(listOf("start", "cancelled", "finished"), harness.events)
        assertNull(harness.failed)
        assertNull(harness.imported)
    }
}

private val IMPORTED = BackupImportResult(devicesInserted = 1)

private fun preview(valid: Boolean = true) = BackupImportPreview(
    version = 1,
    exportDateEpochSeconds = 0.0,
    appVersion = "1",
    appBuild = "1",
    deviceCount = 0,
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
    manifestValid = valid,
)

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.importScope(): CoroutineScope =
    CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, _ -> })

private class ImportHarness(
    private val scope: CoroutineScope,
    private val body: suspend (StagedBackup) -> BackupImportResult? = { IMPORTED },
) {
    val events = mutableListOf<String>()
    var imported: BackupImportResult? = null
    var failed: Exception? = null
    var job: Job? = null
    var cause: Throwable? = null
    val envelope = sampleStagedBackup()
    var seenEnvelope: StagedBackup? = null
    var importing = false

    fun state(connected: Boolean = false) = BackupImportOverlayState(
        phase = BackupImportSheetPhase.PREVIEW,
        preview = preview(),
        importResult = null,
        failure = null,
        isCancellingImport = false,
        isExporting = false,
        isParsing = false,
        isRadioConnected = connected,
        stagedBackup = envelope,
    )

    fun actions(): BackupImportOverlayActions = BackupImportOverlayActions(
        onDismiss = {},
        onSkip = { events += "skip" },
        onStart = {
            events += "start"
            val claimed = !importing
            importing = true
            claimed
        },
        onImported = { result ->
            events += "imported"
            imported = result
        },
        onCancelled = { events += "cancelled" },
        onFailed = { error ->
            events += "failed"
            failed = error
        },
        onFinished = { events += "finished" },
        onJob = { started -> job = started },
        onCancel = {},
        commitScope = scope,
        onImportConfirmed = { picked ->
            seenEnvelope = picked
            body(picked)
        },
    )
}
