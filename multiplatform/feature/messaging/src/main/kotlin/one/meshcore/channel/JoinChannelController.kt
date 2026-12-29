package one.meshcore.channel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import one.meshcore.backup.ChannelDto
import one.meshcore.chat.text.HashtagUtilities
import one.meshcore.contact.MAX_USABLE_NAME_BYTES
import one.meshcore.contact.utf8BytePrefix
import one.meshcore.model.ChannelKind
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.navigation.MeshCoreDeepLink
import one.meshcore.runExceptionFallback
import one.meshcore.settings.PersistentLogger

private sealed interface JoinWriteResult {
    data class Joined(val channel: ChannelDto?) : JoinWriteResult
    data class Failed(val error: ChannelActionError) : JoinWriteResult
}

private suspend fun executeChannelJoin(
    service: ChannelService?,
    radioId: Uuid?,
    slot: Int?,
    requireReadBack: Boolean = false,
    regionScope: String? = null,
    floodPersistLogger: PersistentLogger? = null,
    onStart: () -> Unit,
    write: suspend ChannelService.(Uuid, Int) -> Unit,
): JoinWriteResult {
    if (service == null || radioId == null) return JoinWriteResult.Failed(channelUnavailableError(radioId))
    if (slot == null) return JoinWriteResult.Failed(ChannelActionError.NoSlots)
    onStart()
    return when (val outcome = service.runChannelWrite(radioId, slot) { write(radioId, slot) }) {
        is ChannelWriteOutcome.Failed -> JoinWriteResult.Failed(outcome.error)
        is ChannelWriteOutcome.Written -> {
            val raw = outcome.channel
            if (requireReadBack && raw == null) {
                JoinWriteResult.Failed(ChannelActionError.LoadFailed)
            } else {
                val joined = raw?.let {
                    ChannelJoinFloodScopeApplier.applyIfNeeded(it, regionScope, floodPersistLogger) { id, scope ->
                        service.setChannelFloodScope(id, scope)
                    }
                }
                JoinWriteResult.Joined(joined)
            }
        }
    }
}

private suspend fun MutableStateFlow<ChannelJoinSheetState>.loadSheetSlots(
    service: ChannelService?,
    radioId: Uuid?,
    maxChannels: Int?,
): List<Int> {
    update { it.copy(phase = ChannelJoinPhase.LOADING, error = null) }
    val loaded = readJoinSlots(service, radioId, maxChannels)
    update { it.copy(phase = loaded.phase) }
    return loaded.slots
}

class JoinChannelLinkController(
    private val channel: MeshCoreDeepLink.Channel,
    private val dependencies: Dependencies,
) {
    class Dependencies(
        val channelService: () -> ChannelService?,
        val radioId: () -> Uuid?,
        val maxChannels: () -> Int?,
        val floodPersistLogger: PersistentLogger? = null,
    )

    private val _state = MutableStateFlow(ChannelJoinSheetState())
    val state: StateFlow<ChannelJoinSheetState> = _state.asStateFlow()

    private var availableSlots: List<Int> = emptyList()

    val target: MeshCoreDeepLink.Channel get() = channel

    suspend fun load() {
        availableSlots = emptyList()
        availableSlots = _state.loadSheetSlots(
            dependencies.channelService(),
            dependencies.radioId(),
            dependencies.maxChannels(),
        )
    }

    suspend fun join(onJoined: (ChannelDto) -> Unit) {
        if (_state.value.isJoining) return
        when (
            val result = executeChannelJoin(
                service = dependencies.channelService(),
                radioId = dependencies.radioId(),
                slot = availableSlots.firstOrNull(),
                requireReadBack = true,
                regionScope = channel.regionScope,
                floodPersistLogger = dependencies.floodPersistLogger,
                onStart = { _state.update { it.copy(isJoining = true, error = null) } },
            ) { _, slot -> setChannelWithSecret(slot, channel.name, channel.secret) }
        ) {
            is JoinWriteResult.Joined -> {
                _state.update { it.copy(isJoining = false, successTick = it.successTick + 1) }
                onJoined(checkNotNull(result.channel))
            }
            is JoinWriteResult.Failed -> _state.update { it.copy(isJoining = false, error = result.error) }
        }
    }
}

internal suspend fun ChannelService.readUsedSlots(radioID: Uuid, channels: List<ChannelDto>): Set<Int> {
    val slotBindings = runExceptionFallback({ emptyList() }) { getRadioChannelSlots(radioID) }
    return (channels.mapNotNull { it.slotIndex } + slotBindings.map { it.slotIndex }).toSet()
}

internal suspend fun loadAvailableSlots(service: ChannelService?, radioId: Uuid?, maxChannels: Int?): List<Int> {
    if (service == null || radioId == null) return emptyList()
    val channels = service.readChannelsOrNull(radioId) ?: return emptyList()
    val used = service.readUsedSlots(radioId, channels)
    return ChannelSlots.availableSlots(used, maxChannels ?: 0)
}

internal fun resolvePhase(radioId: Uuid?, availableSlots: List<Int>): ChannelJoinPhase = when {
    radioId == null -> ChannelJoinPhase.MISSING_DEVICE
    availableSlots.isEmpty() -> ChannelJoinPhase.NO_SLOTS
    else -> ChannelJoinPhase.READY
}

internal suspend fun readJoinSlots(service: ChannelService?, radioId: Uuid?, maxChannels: Int?): JoinSlotRead {
    if (service == null || radioId == null) return JoinSlotRead(ChannelJoinPhase.MISSING_DEVICE, slots = emptyList())
    val slots = loadAvailableSlots(service, radioId, maxChannels)
    return JoinSlotRead(resolvePhase(radioId, slots), slots)
}

internal data class JoinSlotRead(val phase: ChannelJoinPhase, val slots: List<Int>)

data class JoinHashtagChannelState(
    val name: String = "",
    val isJoining: Boolean = false,
    val error: ChannelActionError? = null,
    val existingChannel: ChannelDto? = null,
) {
    val fullChannelName: String get() = ChannelSecret.hashtagChannelString(name)

    val isValidName: Boolean get() = HashtagUtilities.isValidHashtagName(name)

    val canJoin: Boolean get() = isValidName && !(isJoining && existingChannel == null)
}

class JoinHashtagChannelController(private val dependencies: Dependencies) {
    class Dependencies(
        val channelService: () -> ChannelService?,
        val radioId: () -> Uuid?,
        val availableSlots: () -> List<Int>,
    )

    private val _state = MutableStateFlow(JoinHashtagChannelState())
    val state: StateFlow<JoinHashtagChannelState> = _state.asStateFlow()
    private var loadedChannels: List<ChannelDto> = emptyList()

    fun setName(name: String) = _state.update {
        val sanitized = HashtagUtilities.sanitizeHashtagNameInput(name)
        it.copy(name = sanitized, existingChannel = matchExisting(sanitized, loadedChannels))
    }

    suspend fun loadExisting() {
        loadedChannels = emptyList()
        _state.update { it.copy(existingChannel = null) }
        val service = dependencies.channelService() ?: return
        val radioId = dependencies.radioId() ?: return
        service.readChannelsOrNull(radioId)?.let { channels ->
            loadedChannels = channels
            _state.update { it.copy(existingChannel = matchExisting(it.name, channels)) }
        }
    }

    suspend fun join(onJoined: (ChannelDto?) -> Unit) {
        val current = _state.value
        if (!current.canJoin) return
        current.existingChannel?.let {
            onJoined(it)
            return
        }
        val fullName = current.fullChannelName
        val service = dependencies.channelService()
        val radioId = dependencies.radioId()
        if (service != null && radioId != null) {
            val derivedSecret = ChannelSecret.hashtagChannelSecret(current.name)
            val existingSlotted = runExceptionFallback({ null }) {
                service.getChannelBySecret(radioId, derivedSecret)
            }?.takeIf { it.isSlotted && it.kind == ChannelKind.HASHTAG }
            if (existingSlotted != null) {
                onJoined(existingSlotted)
                return
            }
        }
        when (
            val result = executeChannelJoin(
                service = service,
                radioId = radioId,
                slot = dependencies.availableSlots().firstOrNull(),
                onStart = { _state.update { it.copy(isJoining = true, error = null) } },
            ) { _, slot -> setChannel(slot, fullName, fullName) }
        ) {
            is JoinWriteResult.Joined -> {
                _state.update { it.copy(isJoining = false) }
                onJoined(result.channel)
            }
            is JoinWriteResult.Failed -> _state.update { it.copy(isJoining = false, error = result.error) }
        }
    }

    private fun matchExisting(name: String, channels: List<ChannelDto>): ChannelDto? {
        if (name.isEmpty()) return null
        val derivedSecret = ChannelSecret.hashtagChannelSecret(name)
        return channels.firstOrNull {
            it.isSlotted && it.kind == ChannelKind.HASHTAG && it.secret.contentEquals(derivedSecret)
        }
    }
}

class JoinHashtagFromMessageController(rawChannelName: String, private val dependencies: Dependencies) {
    class Dependencies(
        val channelService: () -> ChannelService?,
        val radioId: () -> Uuid?,
        val maxChannels: () -> Int?,
    )

    private val normalizedName = HashtagUtilities.normalizeHashtagName(rawChannelName)
    val fullChannelName: String = ChannelSecret.hashtagChannelString(normalizedName)

    private val _state = MutableStateFlow(ChannelJoinSheetState())
    val state: StateFlow<ChannelJoinSheetState> = _state.asStateFlow()
    private var availableSlots: List<Int> = emptyList()

    suspend fun load() {
        availableSlots = emptyList()
        availableSlots = _state.loadSheetSlots(
            dependencies.channelService(),
            dependencies.radioId(),
            dependencies.maxChannels(),
        )
    }

    suspend fun join(onJoined: (ChannelDto) -> Unit) {
        if (_state.value.isJoining) return
        val service = dependencies.channelService()
        val radioId = dependencies.radioId()
        val slot = availableSlots.firstOrNull()
        val ready = service != null && radioId != null && slot != null
        if (ready && !HashtagUtilities.isValidHashtagName(normalizedName)) {
            _state.update { it.copy(error = ChannelActionError.InvalidName) }
            return
        }
        if (service != null && radioId != null && HashtagUtilities.isValidHashtagName(normalizedName)) {
            val derivedSecret = ChannelSecret.hashtagChannelSecret(normalizedName)
            val existingSlotted = runExceptionFallback({ null }) {
                service.getChannelBySecret(radioId, derivedSecret)
            }?.takeIf { it.isSlotted && it.kind == ChannelKind.HASHTAG }
            if (existingSlotted != null) {
                _state.update { it.copy(successTick = it.successTick + 1) }
                onJoined(existingSlotted)
                return
            }
        }
        when (
            val result = executeChannelJoin(
                service = service,
                radioId = radioId,
                slot = slot,
                requireReadBack = true,
                onStart = { _state.update { it.copy(isJoining = true, error = null) } },
            ) { _, s -> setChannel(s, fullChannelName, fullChannelName) }
        ) {
            is JoinWriteResult.Joined -> {
                _state.update { it.copy(isJoining = false, successTick = it.successTick + 1) }
                onJoined(checkNotNull(result.channel))
            }
            is JoinWriteResult.Failed -> _state.update { it.copy(isJoining = false, error = result.error) }
        }
    }
}

data class JoinPublicChannelState(val isJoining: Boolean = false, val error: ChannelActionError? = null)

class JoinPublicChannelController(private val dependencies: Dependencies) {
    class Dependencies(val channelService: () -> ChannelService?, val radioId: () -> Uuid?)

    private val _state = MutableStateFlow(JoinPublicChannelState())
    val state: StateFlow<JoinPublicChannelState> = _state.asStateFlow()

    suspend fun join(onJoined: (ChannelDto?) -> Unit) {
        if (_state.value.isJoining) return
        when (
            val result = executeChannelJoin(
                service = dependencies.channelService(),
                radioId = dependencies.radioId(),
                slot = ChannelSecret.PUBLIC_CHANNEL_SLOT,
                onStart = { _state.update { it.copy(isJoining = true, error = null) } },
            ) { _, _ -> setupPublicChannel() }
        ) {
            is JoinWriteResult.Joined -> {
                _state.update { it.copy(isJoining = false) }
                onJoined(result.channel)
            }
            is JoinWriteResult.Failed -> _state.update { it.copy(isJoining = false, error = result.error) }
        }
    }
}

internal suspend fun ChannelService.readChannelsOrNull(radioID: Uuid): List<ChannelDto>? =
    runExceptionFallback({ null }) { getChannels(radioID) }

@Suppress("TooGenericExceptionCaught")
internal suspend fun runChannelSlotCommand(
    begin: () -> Unit,
    fail: (ChannelActionError) -> Unit,
    finish: () -> Unit,
    command: suspend () -> Unit,
) {
    begin()
    try {
        command()
        finish()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: ChannelServiceError) {
        fail(ChannelActionError.Service(error))
    } catch (error: Exception) {
        fail(ChannelActionError.Service(ChannelServiceError.SessionError(error)))
    }
}

sealed interface ScanChannelError {
    data object InvalidQrFormat : ScanChannelError
    data class Join(val error: ChannelActionError) : ScanChannelError
}

data class ScanChannelState(
    val scanned: MeshCoreDeepLink.Channel? = null,
    val isJoining: Boolean = false,
    val permissionDenied: Boolean = false,
    val cameraUnavailable: Boolean = false,
    val error: ScanChannelError? = null,
    val successTick: Int = 0,
)

class ScanChannelController(private val dependencies: Dependencies) {
    class Dependencies(
        val channelService: () -> ChannelService?,
        val radioId: () -> Uuid?,
        val availableSlots: () -> List<Int>,
        val floodPersistLogger: PersistentLogger? = null,
    )

    private val _state = MutableStateFlow(ScanChannelState())
    val state: StateFlow<ScanChannelState> = _state.asStateFlow()

    fun onPermissionDenied() = _state.update { it.copy(permissionDenied = true) }

    fun onCameraUnavailable() = _state.update { it.copy(cameraUnavailable = true) }

    fun onDecoded(decoded: String) {
        if (_state.value.scanned != null) return
        val channel = ChannelUri.parse(decoded)
        if (channel == null) {
            _state.update { it.copy(error = ScanChannelError.InvalidQrFormat) }
            return
        }
        _state.update { it.copy(scanned = channel, error = null, successTick = it.successTick + 1) }
    }

    fun scanAgain() = _state.update { it.copy(scanned = null, cameraUnavailable = false, error = null) }

    suspend fun join(onJoined: (ChannelDto?) -> Unit) {
        val current = _state.value
        val channel = current.scanned
        if (channel == null || current.isJoining) return
        when (
            val result = executeChannelJoin(
                service = dependencies.channelService(),
                radioId = dependencies.radioId(),
                slot = dependencies.availableSlots().firstOrNull(),
                regionScope = channel.regionScope,
                floodPersistLogger = dependencies.floodPersistLogger,
                onStart = { _state.update { it.copy(isJoining = true, error = null) } },
            ) { _, slot -> setChannelWithSecret(slot, channel.name, channel.secret) }
        ) {
            is JoinWriteResult.Joined -> {
                _state.update { it.copy(isJoining = false) }
                onJoined(result.channel)
            }
            is JoinWriteResult.Failed ->
                _state.update { it.copy(isJoining = false, error = ScanChannelError.Join(result.error)) }
        }
    }
}

private const val HEX_RADIX = 16

data class JoinPrivateChannelState(
    val name: String = "",
    val secretHex: String = "",
    val isJoining: Boolean = false,
    val error: ChannelActionError? = null,
) {
    val isValidSecret: Boolean get() = secretHex.length == ChannelSecret.SIZE_BYTES * 2

    val canJoin: Boolean get() = name.isNotEmpty() && isValidSecret && !isJoining

    val footerIsError: Boolean get() = secretHex.isNotEmpty() && !isValidSecret

    override fun toString(): String =
        "JoinPrivateChannelState(name=$name, secretHex=[REDACTED], isJoining=$isJoining, error=$error)"
}

class JoinPrivateChannelController(private val dependencies: Dependencies) {
    class Dependencies(
        val channelService: () -> ChannelService?,
        val radioId: () -> Uuid?,
        val availableSlots: () -> List<Int>,
    )

    private val _state = MutableStateFlow(JoinPrivateChannelState())
    val state: StateFlow<JoinPrivateChannelState> = _state.asStateFlow()

    fun setName(name: String) = _state.update { it.copy(name = name.utf8BytePrefix(MAX_USABLE_NAME_BYTES)) }

    fun setSecretHex(hex: String) = _state.update {
        it.copy(secretHex = hex.filter { c -> c.digitToIntOrNull(HEX_RADIX) != null }.uppercase())
    }

    suspend fun join(onJoined: (ChannelDto?) -> Unit) {
        val current = _state.value
        if (!current.canJoin) return
        val service = dependencies.channelService()
        val radioId = dependencies.radioId()
        if (service == null || radioId == null) {
            _state.update { it.copy(error = channelUnavailableError(radioId)) }
            return
        }
        val secret = decodeHex(current.secretHex)?.takeIf(ChannelSecret::validateSecret)
        if (secret == null) {
            _state.update { it.copy(error = ChannelActionError.InvalidSecretFormat) }
            return
        }
        when (
            val result = executeChannelJoin(
                service = service,
                radioId = radioId,
                slot = dependencies.availableSlots().firstOrNull(),
                onStart = { _state.update { it.copy(isJoining = true, error = null) } },
            ) { _, slot -> setChannelWithSecret(slot, current.name, secret) }
        ) {
            is JoinWriteResult.Joined -> {
                _state.update { it.copy(isJoining = false) }
                onJoined(result.channel)
            }
            is JoinWriteResult.Failed -> _state.update { it.copy(isJoining = false, error = result.error) }
        }
    }
}
