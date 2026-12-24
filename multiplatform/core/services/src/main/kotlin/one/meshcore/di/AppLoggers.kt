package one.meshcore.di

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.Qualifier
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import one.meshcore.app.AppLifecycleController
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.chat.ChannelSlotGenerationTracker
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.map.CoordinateBounds
import one.meshcore.map.MapSnapshotStore
import one.meshcore.map.OfflineMapPack
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.navigation.NotificationConversationOpen
import one.meshcore.navigation.PendingConversationOpen
import one.meshcore.navigation.PendingExternalUrl
import one.meshcore.onboarding.OnboardingStateStore
import one.meshcore.settings.PersistentLogger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.Volatile
import kotlin.concurrent.withLock

@SingleIn(AppScope::class)
@Inject
class AppLoggers(@AppCoroutineScope appScope: CoroutineScope) {
    val connectionLogger: PersistentLogger = PersistentLogger(appScope, category = "ConnectionManager")
    val settingsLogger: PersistentLogger = PersistentLogger(appScope, category = "SettingsService")
}

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class RecentEmojis

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class FrequentEmojis

fun interface CliTerminalReset {
    fun reset()
}

@Inject
@SingleIn(AppScope::class)
class AppRuntimeChannels {
    val unreadCount = MutableStateFlow(0)
    val localNodeName = MutableStateFlow<String?>(null)
    val clientRepeat = MutableStateFlow(false)
    val packetsPerMinute = MutableStateFlow(0)
    val selfPublicKeyBytes = MutableStateFlow<ByteArray?>(null)
    val maxContactsCap = MutableStateFlow<Int?>(null)
    val maxChannelsCap = MutableStateFlow<Int?>(null)
    val connectedKnownRegions = MutableStateFlow<List<String>>(emptyList())
    val connectedDefaultFloodScopeName = MutableStateFlow<String?>(null)

    @Volatile
    var connectedSupportsUnscopedFloodSend: Boolean = false

    val pendingConversationOpen = PendingConversationOpen<NotificationConversationOpen>()
    val pendingContactOpen = PendingConversationOpen<String>()

    val appForegroundEvents = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val appBackgroundEvents = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val channelSlotGenerations = ChannelSlotGenerationTracker()
}

class AppStoragePaths(
    preferencesPathProvider: () -> String,
    inlineImageDimensionsPathProvider: () -> String,
    malwareCacheDirPathProvider: () -> String,
    linkPreviewCacheDirPathProvider: (() -> String)? = null,
) {
    val preferencesPath: String by lazy(LazyThreadSafetyMode.SYNCHRONIZED, preferencesPathProvider)
    val inlineImageDimensionsPath: String by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED,
        inlineImageDimensionsPathProvider,
    )
    val malwareCacheDirPath: String by lazy(LazyThreadSafetyMode.SYNCHRONIZED, malwareCacheDirPathProvider)
    val linkPreviewCacheDirPath: String? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        linkPreviewCacheDirPathProvider?.invoke()
    }
}

interface CoreAppGraph {
    @AppCoroutineScope
    val appScope: CoroutineScope

    val navigationCoordinator: NavigationCoordinator
    val pendingExternalUrl: PendingExternalUrl
    val onboardingStateStore: OnboardingStateStore
    val runtimeChannels: AppRuntimeChannels
    val radioTransport: AndroidRadioTransport
    val appSessionCoordinator: AppSessionCoordinator
    val appLifecycleController: AppLifecycleController
    val mapSnapshotStore: Lazy<MapSnapshotStore>
}

interface OfflineMapsPort {
    val offlineMapDownloadError: StateFlow<String?>

    fun clearOfflineMapDownloadError()

    fun reportOfflineMapDownloadError(raw: String)

    suspend fun loadOfflineMapPacks()

    fun persistOfflineMapPacks()

    fun startOfflineMapDownload(pack: OfflineMapPack, bounds: CoordinateBounds)

    fun pauseOfflineMapPack(packId: String)

    fun resumeOfflineMapPack(packId: String)

    fun resumeAllOfflineMapPacks()

    fun deleteOfflineMapPack(packId: String)

    fun offlineMapAvailableBytes(): Long?

    fun offlineMapDatabaseSizeBytes(): Long
}

@Inject
@SingleIn(AppScope::class)
class ListInvalidationBus {
    private val stateLock = ReentrantLock()
    private var isForeground = true
    private var pendingContacts = false
    private var pendingConversations = false
    private var pendingAll = false

    private val mutableInvalidations = MutableSharedFlow<Unit>(
        extraBufferCapacity = BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val mutableContactInvalidations = MutableSharedFlow<Unit>(
        extraBufferCapacity = BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val mutableConversationInvalidations = MutableSharedFlow<Unit>(
        extraBufferCapacity = BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    val invalidations: SharedFlow<Unit> = mutableInvalidations.asSharedFlow()
    val contactInvalidations: SharedFlow<Unit> = mutableContactInvalidations.asSharedFlow()
    val conversationInvalidations: SharedFlow<Unit> = mutableConversationInvalidations.asSharedFlow()

    fun isInForeground(): Boolean = stateLock.withLock { isForeground }

    fun setForeground(foreground: Boolean) {
        val flush = stateLock.withLock {
            isForeground = foreground
            if (!foreground) {
                PendingInvalidations()
            } else {
                PendingInvalidations(
                    contacts = pendingContacts,
                    conversations = pendingConversations,
                    all = pendingAll,
                ).also {
                    pendingContacts = false
                    pendingConversations = false
                    pendingAll = false
                }
            }
        }
        if (flush.contacts) mutableContactInvalidations.tryEmit(Unit)
        if (flush.conversations) mutableConversationInvalidations.tryEmit(Unit)
        if (flush.all) mutableInvalidations.tryEmit(Unit)
    }

    fun notifyContactsChanged() {
        val emitNow = stateLock.withLock {
            if (!isForeground) {
                pendingContacts = true
                pendingAll = true
                false
            } else {
                true
            }
        }
        if (emitNow) {
            mutableContactInvalidations.tryEmit(Unit)
            mutableInvalidations.tryEmit(Unit)
        }
    }

    fun notifyConversationsChanged() {
        val emitNow = stateLock.withLock {
            if (!isForeground) {
                pendingConversations = true
                pendingAll = true
                false
            } else {
                true
            }
        }
        if (emitNow) {
            mutableConversationInvalidations.tryEmit(Unit)
            mutableInvalidations.tryEmit(Unit)
        }
    }

    fun notifyChanged() {
        val emitNow = stateLock.withLock {
            if (!isForeground) {
                pendingContacts = true
                pendingConversations = true
                pendingAll = true
                false
            } else {
                true
            }
        }
        if (emitNow) {
            mutableContactInvalidations.tryEmit(Unit)
            mutableConversationInvalidations.tryEmit(Unit)
            mutableInvalidations.tryEmit(Unit)
        }
    }

    private data class PendingInvalidations(
        val contacts: Boolean = false,
        val conversations: Boolean = false,
        val all: Boolean = false,
    )

    private companion object {
        const val BUFFER_CAPACITY = 1
    }
}
