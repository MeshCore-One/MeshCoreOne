package one.meshcore.android

import android.net.Uri
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.meshcore.android.di.AndroidDocumentRelays
import one.meshcore.android.rust.AndroidRustRuntimeController
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.di.AppCoroutineScope
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.SettingsDestination
import one.meshcore.navigation.navigateToSettings
import one.meshcore.session.DefaultBackupCoordinator
import one.meshcore.settings.ui.BackupSettingsWorkspace
import one.meshcore.settings.ui.NodeConfigImportWorkspace

@SingleIn(AppScope::class)
@Inject
class AndroidDocumentResultCoordinator(
    @param:AppCoroutineScope private val appScope: CoroutineScope,
    private val backupSettingsWorkspace: BackupSettingsWorkspace,
    private val nodeConfigImportWorkspace: NodeConfigImportWorkspace,
    private val appSessionCoordinator: AppSessionCoordinator,
    private val backupCoordinator: DefaultBackupCoordinator,
    private val rustRuntimeController: AndroidRustRuntimeController,
    private val navigationCoordinator: NavigationCoordinator,
    private val documentRelays: AndroidDocumentRelays,
) {
    internal fun onBackupDocumentPicked(uri: Uri?, streams: AndroidDocumentStreams) {
        if (
            uri != null &&
            backupSettingsWorkspace.recoverPickedBackup {
                val coordinator = rustRuntimeController.awaitBackupCoordinator()
                streams.stageBackupFromSafUri(
                    uri = uri,
                    stagingDirProvider = { rustRuntimeController.stagingDir },
                    stageBorrowedFd = coordinator::stageHandleFromBorrowedFd,
                    stagePath = coordinator::stageHandleFromPath,
                )
            }
        ) {
            appScope.launch {
                appSessionCoordinator.awaitInitialOfflineData()
                navigationCoordinator.navigateToSettings(SettingsDestination.App.Backup)
            }
        } else {
            documentRelays.backupPickWaiter.offer(uri)
        }
    }

    internal fun onBackupDocumentCreated(uri: Uri?, streams: AndroidDocumentStreams) {
        if (
            uri != null &&
            backupSettingsWorkspace.recoverCreatedBackup {
                appSessionCoordinator.awaitInitialOfflineData()
                backupCoordinator.exportBackup { exportToPath ->
                    streams.exportBackupToSafUri(uri, { rustRuntimeController.stagingDir }, exportToPath)
                }
            }
        ) {
            appScope.launch {
                appSessionCoordinator.awaitInitialOfflineData()
                navigationCoordinator.navigateToSettings(SettingsDestination.App.Backup)
            }
        } else {
            documentRelays.backupCreateWaiter.offer(uri)
        }
    }

    internal fun onNodeConfigDocumentPicked(uri: Uri?, streams: AndroidDocumentStreams) {
        nodeConfigImportWorkspace.retireIfDestinationChanged()
        val consumed = documentRelays.nodeConfigPickWaiter.offer(uri)
        if (!consumed && uri != null) {
            nodeConfigImportWorkspace.recoverPickedConfig(
                readSelected = { streams.readNodeConfigJsonText(uri) },
                showReview = {
                    navigationCoordinator.navigateToSettings(SettingsDestination.Device.ConfigImport)
                },
            )
        }
    }
}
