package one.meshcore.di

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.meshcore.app.AppLifecycleController
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.app.activate
import one.meshcore.app.onEnterBackground
import one.meshcore.app.onEnterForeground
import one.meshcore.chat.ChatDraftEditors
import one.meshcore.chat.ConversationListStore
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.connection.RadioConnectionState
import one.meshcore.contact.ContactStore
import one.meshcore.contact.StaleNodeCleanupScheduler
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.DeepLinkLookups
import one.meshcore.navigation.DeepLinkRouter
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.clearDeliveredForActiveConversation
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.settings.DebugLogBuffer
import one.meshcore.textrules.TextRulesStore
import one.meshcore.ui.meshseq.AndroidAudioTrackMeshSeqEnvironment
import one.meshcore.ui.meshseq.MeshSeqPlaybackController

@ContributesTo(AppScope::class)
interface ShellLifecycleBindings {
    @Provides
    @SingleIn(AppScope::class)
    fun provideDeepLinkRouter(
        navigationCoordinator: NavigationCoordinator,
        activeSession: ActiveSessionProvider,
        activePartition: ActivePartitionTracker,
        contactStore: ContactStore,
        conversationListStore: ConversationListStore,
    ): DeepLinkRouter = DeepLinkRouter(
        coordinator = navigationCoordinator,
        lookups = object : DeepLinkLookups {
            override suspend fun ownPublicKey(): ByteArray? = activeSession.services?.selfPublicKey

            override suspend fun existingContactKeyHexes(): Set<String> {
                val radio = activePartition.currentRadioId() ?: return emptySet()
                return contactStore.fetchContacts(radio)
                    .map { it.publicKey.toUppercaseHex() }
                    .toSet()
            }

            override suspend fun existingChannelSecretHexes(): Set<String> {
                val radio = activePartition.currentRadioId() ?: return emptySet()
                return conversationListStore.fetchChannels(radio)
                    .map { it.secret.toUppercaseHex() }
                    .toSet()
            }

            override suspend fun isVirtualLocalCliKeyHex(publicKeyHex: String): Boolean {
                val radio = activePartition.currentRadioId() ?: return false
                val keyBytes = decodeHex(publicKeyHex) ?: return false
                return contactStore.fetchContact(radio, keyBytes)?.isVirtualLocalCli == true
            }

            override suspend fun contactIdForPublicKeyHex(publicKeyHex: String): Uuid? {
                val radio = activePartition.currentRadioId() ?: return null
                val keyBytes = decodeHex(publicKeyHex) ?: return null
                return contactStore.fetchContact(radio, keyBytes)
                    ?.takeUnless { it.isVirtualLocalCli }
                    ?.id
            }

            override suspend fun channelIdForSecretHex(secretHex: String): Uuid? {
                val radio = activePartition.currentRadioId() ?: return null
                return conversationListStore.fetchChannels(radio)
                    .firstOrNull { it.secret.toUppercaseHex().equals(secretHex, ignoreCase = true) }
                    ?.id
            }

            override suspend fun channelIdForName(fullChannelName: String): Uuid? {
                val radio = activePartition.currentRadioId() ?: return null
                return conversationListStore.fetchChannels(radio)
                    .firstOrNull { it.name.equals(fullChannelName, ignoreCase = true) }
                    ?.id
            }
        },
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideMeshSeqPlaybackController(
        appContext: Context,
        @AppCoroutineScope scope: CoroutineScope,
        @DefaultDispatcher computeDispatcher: CoroutineDispatcher,
    ): MeshSeqPlaybackController = MeshSeqPlaybackController(
        scope = scope,
        environment = AndroidAudioTrackMeshSeqEnvironment(appContext),
        computeDispatcher = computeDispatcher,
        playbackFailedMessage = { appContext.getString(R.string.chats_meshseq_playback_failed) },
    )

    @Provides
    @SingleIn(AppScope::class)
    fun provideAppLifecycleController(
        @AppCoroutineScope scope: CoroutineScope,
        textRulesStore: TextRulesStore,
        appState: AppSessionCoordinator,
        notificationCoordinator: NotificationCoordinator,
        listInvalidationBus: ListInvalidationBus,
        draftEditors: ChatDraftEditors,
        debugLogBuffer: DebugLogBuffer,
        channels: AppRuntimeChannels,
        hooks: AppLifecycleHooks,
        activeSession: ActiveSessionProvider,
        staleNodeCleanupScheduler: Lazy<StaleNodeCleanupScheduler>,
        meshSeqPlayback: MeshSeqPlaybackController,
    ): AppLifecycleController = AppLifecycleController(
        scope = scope,
        onActivate = {
            DebugLogBuffer.setShared(debugLogBuffer)
            textRulesStore.load()
            hooks.onPlatformStartRuntime()
            scope.launch {
                var hadLink = activeSession.connectionState.value !is RadioConnectionState.Disconnected
                activeSession.connectionState.collect { state ->
                    if (state !is RadioConnectionState.Disconnected) {
                        hadLink = true
                    } else if (hadLink) {
                        hadLink = false
                        meshSeqPlayback.stop()
                    }
                }
            }
            appState.activate()
        },
        onForeground = {
            hooks.onPlatformForeground()
            appState.onEnterForeground()
            notificationCoordinator.updateBadge()
            notificationCoordinator.clearDeliveredForActiveConversation()
            channels.appForegroundEvents.emit(Unit)
            if (activeSession.connectionState.value.isReady) {
                scope.launch { staleNodeCleanupScheduler.value.performCleanup() }
            }
        },
        onBackground = {
            meshSeqPlayback.stop()
            appState.onEnterBackground()
            scope.launch { draftEditors.flushAll() }
            channels.appBackgroundEvents.tryEmit(Unit)
            scope.launch { debugLogBuffer.flush() }
        },
        onReady = { hooks.onPlatformAppReady() },
        onForegroundChanged = { foreground ->
            notificationCoordinator.isForeground = foreground
            listInvalidationBus.setForeground(foreground)
            appState.setAppActive(foreground)
            hooks.onPlatformForegroundChanged(foreground)
        },
    )
}
