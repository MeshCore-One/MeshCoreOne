package one.meshcore.channel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.backup.ChannelDto
import one.meshcore.chat.ConversationListStore
import one.meshcore.chat.ConversationListWrites
import one.meshcore.model.ChannelFloodScope
import one.meshcore.model.ChannelFloodScopeStorage
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.settings.PersistentLogger
import one.meshcore.suspendRunCatchingException

class ChannelInfoController constructor(
    val channel: ChannelDto,
    private val dependenciesProvider: () -> Dependencies,
) {
    constructor(channel: ChannelDto, dependencies: Dependencies) : this(channel, { dependencies })

    data class Dependencies(
        val channelService: () -> ChannelService?,
        val radioId: () -> Uuid?,
        val persistNotificationLevel: suspend (ChannelDto, NotificationLevel) -> Unit,
        val persistPinned: suspend (ChannelDto, Boolean) -> Unit,
        val persistFloodScope: suspend (ChannelDto, ChannelFloodScope) -> Unit,
        val deviceDefaultFloodScopeName: () -> String? = { null },
        val knownRegions: () -> List<String> = { emptyList() },
        val discoverNearbyRegions: (suspend () -> RegionDiscoverUiResult)? = null,
        val regionDiscoverMessage: suspend (RegionDiscoverUiResult) -> String? = { null },
        val addKnownRegion: suspend (String) -> Unit = {},
        val removeKnownRegion: suspend (String) -> Unit = {},
        val clearChannelNotifications: suspend (channelID: Uuid, radioID: Uuid) -> Unit = { _, _ -> },
        val removeChannelShortcut: suspend (channelID: Uuid, radioID: Uuid) -> Unit = { _, _ -> },
        val isRadioReady: () -> Boolean = { true },
        val savedChannel: (suspend (ChannelDto) -> ChannelDto?)? = null,
        val offlineChannelService: (suspend () -> ChannelService?)? = null,
    )

    private val notificationMutex = Mutex()
    private val pinMutex = Mutex()
    private val floodScopeMutex = Mutex()

    private val dependencies: Dependencies
        get() = dependenciesProvider()

    private val _state = MutableStateFlow(
        ChannelInfoState(
            notificationLevel = channel.notificationLevel,
            isPinned = channel.isPinned,
            floodScope = channel.floodScope,
            knownRegions = dependencies.knownRegions().distinct().sorted(),
        ),
    )
    val state: StateFlow<ChannelInfoState> = _state.asStateFlow()
    val regions = ChannelInfoRegions(dependenciesProvider, _state)

    fun knownRegions(): List<String> = _state.value.knownRegions

    fun floodScopeItems(): List<FloodScopePickerItem> = ChannelFloodScopePicker.items(
        selected = _state.value.floodScope,
        deviceDefaultFloodScopeName = dependencies.deviceDefaultFloodScopeName(),
        knownRegions = _state.value.knownRegions,
    )

    suspend fun setNotificationLevel(level: NotificationLevel) = notificationMutex.withLock {
        val currentDependencies = dependencies
        if (!currentDependencies.isRadioReady()) return@withLock
        applyOptimistic(
            read = { it.notificationLevel },
            write = { state, value -> state.copy(notificationLevel = value) },
            value = level,
        ) { currentDependencies.persistNotificationLevel(channel, level) }
    }

    suspend fun setPinned(isPinned: Boolean) = pinMutex.withLock {
        val currentDependencies = dependencies
        val previous = _state.value.isPinned
        _state.update { it.copy(isPinned = isPinned) }
        var saved = false
        try {
            saved = one.meshcore.runExceptionFallback({ false }) {
                currentDependencies.persistPinned(channel, isPinned)
                true
            }
            _state.update { it.copy(error = if (saved) null else ChannelActionError.PinSaveFailed) }
        } finally {
            if (!saved) _state.update { it.copy(isPinned = previous) }
        }
    }

    suspend fun selectFloodScope(scope: ChannelFloodScope) = floodScopeMutex.withLock {
        val currentDependencies = dependencies
        applyOptimistic(
            read = { it.floodScope },
            write = { state, value -> state.copy(floodScope = value) },
            value = scope,
        ) { currentDependencies.persistFloodScope(channel, scope) }
    }

    suspend fun clearMessages(onCleared: () -> Unit) = runSlotAction(
        busy = { state, clearing -> state.copy(isClearingMessages = clearing) },
        allowOfflineService = true,
        onSuccess = onCleared,
    ) { service, radioId ->
        service.clearChannelMessages(radioId, channel.id)
    }

    suspend fun delete(onDeleted: () -> Unit) = runSlotAction(
        busy = { state, deleting -> state.copy(isDeleting = deleting) },
        removesShortcut = true,
        allowOfflineService = !channel.isSlotted,
        onSuccess = onDeleted,
    ) { service, radioId ->
        service.deleteChannel(radioId, channel.id)
    }

    private suspend fun <T> applyOptimistic(
        read: (ChannelInfoState) -> T,
        write: (ChannelInfoState, T) -> ChannelInfoState,
        value: T,
        persist: suspend () -> Unit,
    ) {
        val previous = read(_state.value)
        _state.update { write(it, value) }
        runOrRollback({ _state.update { write(it, previous) } }) {
            persist()
        }
    }

    private suspend fun runSlotAction(
        busy: (ChannelInfoState, Boolean) -> ChannelInfoState,
        removesShortcut: Boolean = false,
        allowOfflineService: Boolean = false,
        onSuccess: () -> Unit,
        command: suspend (ChannelService, Uuid) -> Unit,
    ) {
        val currentDependencies = dependencies
        val radioId = currentDependencies.radioId()
        val service = currentDependencies.channelService()
            ?: if (allowOfflineService) currentDependencies.offlineChannelService?.invoke() else null
        if (service == null || radioId == null) {
            _state.update { it.copy(error = channelUnavailableError(radioId)) }
            return
        }
        runChannelSlotCommand(
            begin = { _state.update { busy(it, true).copy(error = null) } },
            fail = { actionError -> _state.update { busy(it, false).copy(error = actionError) } },
            finish = {
                _state.update { busy(it, false) }
                onSuccess()
            },
        ) {
            command(service, radioId)
            currentDependencies.clearChannelNotifications(channel.id, radioId)
            if (removesShortcut) currentDependencies.removeChannelShortcut(channel.id, radioId)
        }
    }

    private suspend fun runOrRollback(rollback: () -> Unit, block: suspend () -> Unit) {
        runChannelPreferenceWrite(write = block, rollback = rollback)
    }
}

@Suppress("TooGenericExceptionCaught")
internal suspend fun runChannelPreferenceWrite(write: suspend () -> Unit, rollback: () -> Unit) {
    try {
        write()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Error) {
        rollback()
        throw error
    } catch (_: Exception) {
        rollback()
    }
}

class ChannelInfoRegions(
    private val dependenciesProvider: () -> ChannelInfoController.Dependencies,
    private val state: MutableStateFlow<ChannelInfoState>,
) {
    private val dependencies: ChannelInfoController.Dependencies
        get() = dependenciesProvider()

    suspend fun addRegion(region: String) = persistAddedRegion(region)

    suspend fun removeRegion(region: String) {
        dependencies.removeKnownRegion(region)
        state.update { current ->
            current.copy(knownRegions = current.knownRegions.filterNot { it == region })
        }
    }

    private suspend fun persistAddedRegion(region: String) {
        dependencies.addKnownRegion(region)
        state.update { current ->
            current.copy(knownRegions = (current.knownRegions + region).distinct().sorted())
        }
    }

    suspend fun runRegionDiscovery(): RegionDiscoverUiResult =
        dependencies.discoverNearbyRegions?.invoke() ?: RegionDiscoverUiResult.SendFailed

    suspend fun regionDiscoverMessage(result: RegionDiscoverUiResult): String? =
        dependencies.regionDiscoverMessage(result)
}

val CHANNEL_NOTIFICATION_LEVELS: List<NotificationLevel> =
    listOf(NotificationLevel.MUTED, NotificationLevel.MENTIONS_ONLY, NotificationLevel.ALL)

data class ChannelInfoState(
    val notificationLevel: NotificationLevel,
    val isPinned: Boolean,
    val floodScope: ChannelFloodScope,
    val knownRegions: List<String> = emptyList(),
    val isDeleting: Boolean = false,
    val isClearingMessages: Boolean = false,
    val error: ChannelActionError? = null,
) {
    val isActionInProgress: Boolean get() = isDeleting || isClearingMessages
}

const val FAILED_PERSIST_CHANNEL_FLOOD_AFTER_JOIN =
    "Failed to persist channel flood scope after join"

object ChannelJoinFloodScopeApplier {
    fun preferredFloodScope(regionScope: String?): ChannelFloodScope? {
        val name = regionScope?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return ChannelFloodScope.Region(name)
    }

    suspend fun applyIfNeeded(
        channel: ChannelDto,
        regionScope: String?,
        logger: PersistentLogger? = null,
        setFloodScope: suspend (Uuid, ChannelFloodScope) -> Unit,
    ): ChannelDto {
        val preferred = preferredFloodScope(regionScope) ?: return channel
        return suspendRunCatchingException {
            setFloodScope(channel.id, preferred)
            val (mode, region) = ChannelFloodScopeStorage.decompose(preferred)
            channel.copy(floodScopeModeRawValue = mode, regionScope = region)
        }.getOrElse { error ->
            logger?.error("$FAILED_PERSIST_CHANNEL_FLOOD_AFTER_JOIN: ${error.message ?: error}")
            channel
        }
    }
}

enum class ChannelJoinPhase {
    LOADING,

    MISSING_DEVICE,

    NO_SLOTS,

    READY,
}

data class ChannelJoinSheetState(
    val phase: ChannelJoinPhase = ChannelJoinPhase.LOADING,
    val isJoining: Boolean = false,
    val error: ChannelActionError? = null,
    val successTick: Int = 0,
)

data class ChannelOptionsState(
    val isLoading: Boolean = true,
    val availableSlots: List<Int> = emptyList(),
    val hasPublicChannel: Boolean = false,
    val loadUnavailable: Boolean = false,
) {
    val noAvailableSlots: Boolean get() = !loadUnavailable && availableSlots.isEmpty()
}

class ChannelOptionsController(private val dependencies: Dependencies) {
    class Dependencies(
        val channelService: () -> ChannelService?,
        val radioId: () -> Uuid?,
        val maxChannels: () -> Int?,
    )

    private val _state = MutableStateFlow(ChannelOptionsState())
    val state: StateFlow<ChannelOptionsState> = _state.asStateFlow()

    val availableSlots: List<Int> get() = _state.value.availableSlots

    suspend fun load() {
        _state.value = ChannelOptionsState()
        val service = dependencies.channelService()
        val radioId = dependencies.radioId()
        if (service == null || radioId == null) {
            _state.update {
                it.copy(
                    isLoading = false,
                    loadUnavailable = true,
                    availableSlots = emptyList(),
                    hasPublicChannel = false,
                )
            }
            return
        }
        val channels = service.readChannelsOrNull(radioId)
        if (channels == null) {
            _state.update {
                it.copy(
                    isLoading = false,
                    loadUnavailable = true,
                    availableSlots = emptyList(),
                    hasPublicChannel = false,
                )
            }
            return
        }
        val used = service.readUsedSlots(radioId, channels)
        val maxChannels = dependencies.maxChannels()
        if (maxChannels == null) {
            _state.update {
                it.copy(
                    isLoading = false,
                    loadUnavailable = true,
                    availableSlots = emptyList(),
                    hasPublicChannel = ChannelSlots.hasPublicChannel(used),
                )
            }
            return
        }
        _state.update {
            it.copy(
                isLoading = false,
                loadUnavailable = false,
                availableSlots = ChannelSlots.availableSlots(used, maxChannels),
                hasPublicChannel = ChannelSlots.hasPublicChannel(used),
            )
        }
    }
}

suspend fun presentSavedChannelInfo(
    held: ChannelDto,
    readSaved: (suspend (ChannelDto) -> ChannelDto?)?,
    generation: Int,
    currentGeneration: () -> Int,
    present: (ChannelDto) -> Unit,
) {
    val shown = channelPreparedForInfo(held, readSaved) ?: return
    if (generation != currentGeneration()) return
    present(shown)
}

suspend fun savedChannelForInfo(store: ConversationListStore, held: ChannelDto): ChannelDto? =
    store.fetchChannels(held.radioID).firstOrNull { it.id == held.id }

suspend fun saveChannelPin(
    store: ConversationListWrites,
    channelID: Uuid,
    isPinned: Boolean,
    invalidateLists: suspend () -> Unit,
) {
    store.setChannelPinned(channelID, isPinned)
    invalidateLists()
}

internal suspend fun channelPreparedForInfo(
    held: ChannelDto,
    readSaved: (suspend (ChannelDto) -> ChannelDto?)?,
): ChannelDto? {
    if (readSaved == null) return held
    return readSavedChannel(readSaved, held)
}

@Suppress("TooGenericExceptionCaught")
private suspend fun readSavedChannel(readSaved: suspend (ChannelDto) -> ChannelDto?, held: ChannelDto): ChannelDto? =
    try {
        readSaved(held)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
