package one.meshcore.rust.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.AppBackupError
import one.meshcore.backup.BackupImportPreview
import one.meshcore.backup.BackupImportResult
import one.meshcore.backup.ImportedBackupDevice
import one.meshcore.backup.StagedBackup
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.rust.ffi.withFfiCancelToken
import one.meshcore.rust.toMeshBridgeException
import uniffi.mc1_ffi.FfiBackupManifest
import uniffi.mc1_ffi.FfiCancelToken
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiImportResult
import uniffi.mc1_ffi.FfiStagedBackup
import uniffi.mc1_ffi.Mc1Runtime
import uniffi.mc1_store.BackupModelKind
import uniffi.mc1_store.BackupUserDefaultsDto
import uniffi.mc1_store.PerTypeCounts
import java.util.concurrent.atomic.AtomicBoolean

fun interface RustBackupCoordinatorProvider {
    suspend fun awaitBackupCoordinator(): RustBackupCoordinator
}

class RustStagedBackup internal constructor(
    internal val ffi: FfiStagedBackup,
    override val preview: BackupImportPreview,
) : StagedBackup {
    private val closed = AtomicBoolean(false)
    override fun cancel() {
        if (closed.compareAndSet(false, true)) {
            ffi.use { it.cancel() }
        }
    }

    internal fun closeAfterCommit() {
        if (closed.compareAndSet(false, true)) {
            ffi.close()
        }
    }
}

class RustBackupCoordinator(
    private val host: RustRuntimeHost,
    private val backupDispatcher: CoroutineDispatcher = host.ioDispatcher,
    private val stagingDispatcher: CoroutineDispatcher = host.writeDispatcher,
    private val stagingTimeoutMs: Long = DEFAULT_STAGING_TIMEOUT_MS,
    private val nowUnixSeconds: () -> UInt = { (System.currentTimeMillis() / MILLIS_PER_SECOND).toUInt() },
) {
    suspend fun exportToPath(
        outputPath: String,
        exportDateEpochSeconds: Double,
        appVersion: String,
        appBuild: String,
        userDefaults: BackupUserDefaultsDto?,
    ): FfiBackupManifest = mapBackupErrors {
        host.runCancellableOn(backupDispatcher) { rt, cancel ->
            rt.exportBackupToPath(outputPath, exportDateEpochSeconds, appVersion, appBuild, userDefaults, cancel)
        }
    }

    suspend fun stageHandleFromPath(path: String): RustStagedBackup = mapBackupErrors {
        host.runCancellableOn(stagingDispatcher) { rt, cancel ->
            val ffi = rt.stageBackupFromPath(path, cancel)
            buildStagedBackup(ffi)
        }
    }

    suspend fun stageHandleFromBorrowedFd(rawFd: Int): RustStagedBackup = mapBackupErrors {
        stageWithTimeout { rt, cancel -> rt.stageBackupFromBorrowedFd(rawFd, cancel) }
    }

    suspend fun commitHandle(
        staged: RustStagedBackup,
        localUserDefaults: BackupUserDefaultsDto? = null,
    ): FfiImportResult = try {
        mapBackupErrors {
            host.runCancellableOn(backupDispatcher) { rt, cancel ->
                rt.commitStagedBackup(staged.ffi, nowUnixSeconds(), localUserDefaults, cancel)
            }
        }
    } finally {
        staged.closeAfterCommit()
    }

    private suspend fun stageWithTimeout(block: (Mc1Runtime, FfiCancelToken) -> FfiStagedBackup): RustStagedBackup {
        var staged: FfiStagedBackup? = null
        var timedOut = false
        val failure = try {
            return withTimeout(stagingTimeoutMs) {
                try {
                    withFfiCancelToken(stagingDispatcher) { cancel ->
                        host.withOpenRuntime { rt ->
                            val ffi = block(rt, cancel).also { staged = it }
                            RustStagedBackup(ffi, ffi.manifest().toImportPreview())
                        }
                    }
                } catch (error: FfiException.Cancelled) {
                    if (!currentCoroutineContext().isActive) timedOut = true
                    throw error
                }
            }
        } catch (error: TimeoutCancellationException) {
            AppBackupError.InvalidFile(
                "Timed out reading backup stream: ${error.message ?: "timeout"}",
            ).apply { initCause(error) }
        } catch (error: FfiException.Cancelled) {
            if (timedOut && currentCoroutineContext().isActive) {
                AppBackupError.InvalidFile("Timed out reading backup stream: timeout").apply { initCause(error) }
            } else {
                CancellationException("Rust FFI backup staging cancelled", error)
            }
        } catch (cancelled: CancellationException) {
            cancelled
        }
        staged?.use { it.cancel() }
        throw failure
    }

    @Suppress("TooGenericExceptionCaught")
    private fun buildStagedBackup(ffi: FfiStagedBackup): RustStagedBackup = try {
        RustStagedBackup(ffi, ffi.manifest().toImportPreview())
    } catch (error: Throwable) {
        ffi.use { it.cancel() }
        throw error
    }

    private inline fun <T> mapBackupErrors(block: () -> T): T = try {
        block()
    } catch (e: FfiException) {
        throw e.toBackupError()
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
        const val DEFAULT_STAGING_TIMEOUT_MS = 60_000L
    }
}

internal fun FfiException.toBackupError(): Throwable = when (this) {
    is FfiException.DiskFull -> AppBackupError.DiskFull()
    is FfiException.RadioConnected -> AppBackupError.RadioConnected()
    is FfiException.DeviceLocked -> AppBackupError.DeviceLocked()
    is FfiException.RadioErasePending -> AppBackupError.RadioErasePending()
    is FfiException.BackupFileTooLarge -> AppBackupError.FileTooLarge(
        actualBytes.coerceAtMost(Int.MAX_VALUE.toULong()).toInt(),
        maxBytes.coerceAtMost(Int.MAX_VALUE.toULong()).toInt(),
    )
    is FfiException.BackupDecompressedTooLarge ->
        AppBackupError.DecompressedTooLarge(maxBytes.coerceAtMost(Int.MAX_VALUE.toULong()).toInt())
    is FfiException.BackupUnsupportedVersion -> AppBackupError.UnsupportedVersion(
        found.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
        maxSupported.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
    )
    is FfiException.BackupCorruptedManifest -> AppBackupError.CorruptedManifest()
    is FfiException.BackupInvalidFile -> AppBackupError.InvalidFile(detail)
    is FfiException.Backup -> IllegalStateException(detail, this)
    else -> IllegalStateException(toMeshBridgeException().detail, this)
}

fun FfiBackupManifest.toImportPreview(manifestValid: Boolean = true): BackupImportPreview = BackupImportPreview(
    version = version.toInt(),
    exportDateEpochSeconds = exportDate,
    appVersion = appVersion,
    appBuild = appBuild,
    deviceCount = manifest.deviceCount.toInt(),
    contactCount = manifest.contactCount.toInt(),
    channelCount = manifest.channelCount.toInt(),
    messageCount = manifest.messageCount.toInt(),
    messageRepeatCount = manifest.messageRepeatCount.toInt(),
    reactionCount = manifest.reactionCount.toInt(),
    roomMessageCount = manifest.roomMessageCount.toInt(),
    roomMembershipCount = manifest.roomMembershipCount.toInt(),
    remoteAdminTargetCount = manifest.remoteAdminTargetCount.toInt(),
    savedTracePathCount = manifest.savedTracePathCount.toInt(),
    blockedChannelSenderCount = manifest.blockedChannelSenderCount.toInt(),
    nodeStatusSnapshotCount = manifest.nodeStatusSnapshotCount.toInt(),
    discoveredNodeCount = manifest.discoveredNodeCount.toInt(),
    manifestValid = manifestValid,
)

private val EMPTY_COUNTS = PerTypeCounts(0uL, 0uL, 0uL, 0uL)

fun FfiImportResult.toBackupImportResult(): BackupImportResult {
    fun c(k: BackupModelKind) = countsByModel[k] ?: EMPTY_COUNTS
    val d = c(BackupModelKind.DEVICES)
    val co = c(BackupModelKind.CONTACTS)
    val ch = c(BackupModelKind.CHANNELS)
    val rmem = c(BackupModelKind.ROOM_MEMBERSHIPS)
    val rat = c(BackupModelKind.REMOTE_ADMIN_TARGETS)
    val m = c(BackupModelKind.MESSAGES)
    val r = c(BackupModelKind.REACTIONS)
    val mr = c(BackupModelKind.MESSAGE_REPEATS)
    val rm = c(BackupModelKind.ROOM_MESSAGES)
    val tp = c(BackupModelKind.SAVED_TRACE_PATHS)
    val bs = c(BackupModelKind.BLOCKED_CHANNEL_SENDERS)
    val ns = c(BackupModelKind.NODE_STATUS_SNAPSHOTS)
    val dn = c(BackupModelKind.DISCOVERED_NODES)
    return BackupImportResult(
        devicesInserted = d.inserted.toInt(),
        devicesMerged = d.merged.toInt(),
        devicesSkipped = d.skipped.toInt(),
        contactsInserted = co.inserted.toInt(),
        contactsMerged = co.merged.toInt(),
        contactsSkipped = co.skipped.toInt(),
        channelsInserted = ch.inserted.toInt(),
        channelsMerged = ch.merged.toInt(),
        channelsSkipped = ch.skipped.toInt(),
        channelsDropped = ch.dropped.toInt(),
        roomMembershipsInserted = rmem.inserted.toInt(),
        roomMembershipsMerged = rmem.merged.toInt(),
        roomMembershipsSkipped = rmem.skipped.toInt(),
        remoteAdminTargetsInserted = rat.inserted.toInt(),
        remoteAdminTargetsMerged = rat.merged.toInt(),
        remoteAdminTargetsSkipped = rat.skipped.toInt(),
        messagesInserted = m.inserted.toInt(),
        messagesMerged = m.merged.toInt(),
        messagesSkipped = m.skipped.toInt(),
        messagesDropped = m.dropped.toInt(),
        reactionsInserted = r.inserted.toInt(),
        reactionsMerged = r.merged.toInt(),
        reactionsSkipped = r.skipped.toInt(),
        reactionsDropped = r.dropped.toInt(),
        messageRepeatsInserted = mr.inserted.toInt(),
        messageRepeatsSkipped = mr.skipped.toInt(),
        messageRepeatsDropped = mr.dropped.toInt(),
        roomMessagesInserted = rm.inserted.toInt(),
        roomMessagesSkipped = rm.skipped.toInt(),
        savedTracePathsInserted = tp.inserted.toInt(),
        savedTracePathsSkipped = tp.skipped.toInt(),
        savedTracePathsMerged = tp.merged.toInt(),
        blockedChannelSendersInserted = bs.inserted.toInt(),
        blockedChannelSendersSkipped = bs.skipped.toInt(),
        nodeStatusSnapshotsInserted = ns.inserted.toInt(),
        nodeStatusSnapshotsSkipped = ns.skipped.toInt(),
        discoveredNodesInserted = dn.inserted.toInt(),
        discoveredNodesSkipped = dn.skipped.toInt(),
        discoveredNodesDropped = dn.dropped.toInt(),
        userDefaultsRestored = userDefaultsRestored,
        restoredDevices = restoredDevices.map { ImportedBackupDevice(it.radioId.toMc1Uuid(), it.nodeName) },
    )
}
