package one.meshcore.android.di

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import one.meshcore.android.AndroidSystemBridges
import one.meshcore.android.ConnectionService
import one.meshcore.android.CrashLogRecorder
import one.meshcore.android.postReconnectPromptNotification
import one.meshcore.android.withPartialWakeLock
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.chat.InlineImageDimensionsStore
import one.meshcore.chat.linkpreview.LinkPreviewCache
import one.meshcore.di.IoDispatcher
import one.meshcore.di.RadioActionsPort
import one.meshcore.map.Geocoder
import one.meshcore.map.android.AndroidGeocoder
import one.meshcore.model.Uuid
import one.meshcore.navigation.MeshCoreDeepLink
import one.meshcore.navigation.SendAdvertShortcutOutcome
import one.meshcore.navigation.SendMessageShortcutOutcome
import one.meshcore.session.BackupBuildInfo
import one.meshcore.session.ConnectionServiceBridge
import one.meshcore.session.CrashLogBridge
import one.meshcore.session.DeviceLifecycleAndDiagnosticsController
import one.meshcore.session.PlatformShortcutsBridge
import one.meshcore.session.RadioSettingsCommandController
import one.meshcore.settings.DebugLogEntryDto
import one.meshcore.simulator.DemoInlineImageSeeder
import one.meshcore.tools.ServiceToolsCliLocalBridge
import kotlin.time.Duration

private const val UNKNOWN_APP_VERSION = "0.0.0"
private const val COMPANION_WAKE_LOCK_TIMEOUT_MS = 15_000L
private const val COMPANION_WAKE_LOCK_TAG = "meshcore:companion-presence"

@ContributesTo(AppScope::class)
interface AndroidSessionBindings {
    @Provides
    @SingleIn(AppScope::class)
    fun provideGeocoder(appContext: Context, @IoDispatcher ioDispatcher: CoroutineDispatcher): Geocoder =
        AndroidGeocoder(appContext, ioDispatcher)

    @Provides
    @SingleIn(AppScope::class)
    fun provideBackupBuildInfo(appContext: Context): BackupBuildInfo {
        val packageInfo = runCatching {
            appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        }.getOrNull()
        return BackupBuildInfo(
            versionName = packageInfo?.versionName ?: UNKNOWN_APP_VERSION,
            buildNumber = packageInfo?.longVersionCode?.toString() ?: "0",
        )
    }

    @Provides
    @SingleIn(AppScope::class)
    fun provideConnectionServiceBridge(
        appContext: Context,
        inlineImageDimensions: InlineImageDimensionsStore,
        linkPreviewCache: Lazy<LinkPreviewCache>,
    ): ConnectionServiceBridge = object : ConnectionServiceBridge {
        override fun startConnectionService() {
            ConnectionService.start(appContext)
        }

        override fun stopConnectionService() {
            ConnectionService.stop(appContext)
        }

        override fun startConnectionServiceAfterBoot(): Boolean = ConnectionService.startAfterBoot(appContext)

        override fun postReconnectPromptNotification() = postReconnectPromptNotification(appContext)

        override suspend fun withCompanionWakeLock(block: suspend () -> Unit) =
            withPartialWakeLock(appContext, COMPANION_WAKE_LOCK_TAG, COMPANION_WAKE_LOCK_TIMEOUT_MS, block)

        override suspend fun seedDemoInlineImages() =
            DemoInlineImageSeeder.seed(linkPreviewCache.value, inlineImageDimensions)

        override fun scrubSensitiveExportCaches() = AndroidSystemBridges.scrubSensitiveExportCaches(appContext)
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providePlatformShortcutsBridge(
        notificationActions: Lazy<AndroidNotificationActionsController>,
    ): PlatformShortcutsBridge = object : PlatformShortcutsBridge {
        override suspend fun refreshSendMessageShortcuts() = notificationActions.value.refreshSendMessageShortcuts()

        override suspend fun removeRadioShortcuts(radioId: Uuid, fallbackShortcutIds: List<String>) =
            notificationActions.value.shortcutCoordinator.removeLongLivedShortcutsForRadio(
                radioId,
                fallbackShortcutIds,
            )
    }

    @Provides
    @SingleIn(AppScope::class)
    fun provideCrashLogBridge(appContext: Context): CrashLogBridge = object : CrashLogBridge {
        override fun deletePendingCrashFile() = CrashLogRecorder.deletePendingCrashFile(appContext.filesDir)

        override fun readPendingCrashLogs(): List<DebugLogEntryDto> =
            CrashLogRecorder.readPendingCrashLogs(appContext.filesDir)

        override fun syncDebugLogCollectionMarker(enabled: Boolean) =
            CrashLogRecorder.syncCollectionMarker(appContext.filesDir, enabled)
    }

    @Provides
    @SingleIn(AppScope::class)
    fun provideRadioActionsPort(
        appSession: AppSessionCoordinator,
        settings: RadioSettingsCommandController,
        lifecycle: DeviceLifecycleAndDiagnosticsController,
        notificationActions: AndroidNotificationActionsController,
    ): RadioActionsPort = object : RadioActionsPort {
        override suspend fun refreshUnread() = appSession.refreshUnread()

        override suspend fun sendSelfAdvert(flood: Boolean, allowLocationPrompt: Boolean): SendAdvertShortcutOutcome =
            settings.sendSelfAdvert(flood, allowLocationPrompt)

        override suspend fun enqueueSendMessage(request: MeshCoreDeepLink.SendMessage): SendMessageShortcutOutcome =
            notificationActions.enqueueSendMessage(request).also { outcome ->
                if (outcome == SendMessageShortcutOutcome.Queued) {
                    notificationActions.shortcutCoordinator.reportSendMessageUsed(request.targetId)
                }
            }

        override suspend fun sendAdvertShortcut(flood: Boolean): SendAdvertShortcutOutcome =
            settings.sendSelfAdvert(flood, allowLocationPrompt = false).also { outcome ->
                if (outcome == SendAdvertShortcutOutcome.Sent) {
                    notificationActions.shortcutCoordinator.reportSendAdvertUsed(flood)
                }
            }

        override suspend fun sendRadioCliCommand(publicKey: ByteArray, command: String, timeout: Duration): String =
            lifecycle.sendRadioCliCommand(publicKey, command, timeout)

        override fun buildToolsCliLocal(): ServiceToolsCliLocalBridge? = lifecycle.buildToolsCliLocal()
    }
}
