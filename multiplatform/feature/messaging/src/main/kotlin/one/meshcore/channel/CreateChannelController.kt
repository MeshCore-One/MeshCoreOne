package one.meshcore.channel

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import one.meshcore.backup.ChannelDto
import one.meshcore.contact.MAX_USABLE_NAME_BYTES
import one.meshcore.contact.utf8BytePrefix
import one.meshcore.crypto.secureRandomBytes
import one.meshcore.model.ChannelFloodScope
import one.meshcore.model.FloodScope
import one.meshcore.model.Uuid
import one.meshcore.model.toChannelFloodScope
import one.meshcore.model.toFloodScope
import one.meshcore.remotenode.isPrivateRegion
import one.meshcore.suspendRunCatching

internal sealed interface ChannelWriteOutcome {
    data class Written(val channel: ChannelDto?) : ChannelWriteOutcome

    data class Failed(val error: ChannelActionError) : ChannelWriteOutcome
}

internal suspend inline fun ChannelService.runChannelWrite(
    radioID: Uuid,
    slot: Int,
    block: ChannelService.() -> Unit,
): ChannelWriteOutcome = suspendRunCatching {
    block()
    ChannelWriteOutcome.Written(getChannelBySlot(radioID, slot))
}.getOrElse { error ->
    val serviceError = error as? ChannelServiceError ?: ChannelServiceError.SessionError(error)
    ChannelWriteOutcome.Failed(ChannelActionError.Service(serviceError))
}

data class CreateChannelState(
    val name: String = "",
    val secret: ByteArray = ByteArray(ChannelSecret.SIZE_BYTES),
    val isCreating: Boolean = false,
    val createdChannel: ChannelDto? = null,
    val error: ChannelActionError? = null,
) {
    val isCreated: Boolean get() = createdChannel != null

    val canCreate: Boolean get() = name.isNotEmpty() && !isCreating

    override fun toString(): String = "CreateChannelState(" +
        "name=$name, secret=[REDACTED], isCreating=$isCreating, " +
        "createdChannel=$createdChannel, error=$error)"
}

class CreateChannelController(
    private val dependencies: Dependencies,
    generateSecret: () -> ByteArray = { secureRandomBytes(ChannelSecret.SIZE_BYTES) },
) {
    class Dependencies(
        val channelService: () -> ChannelService?,
        val radioId: () -> Uuid?,
        val availableSlots: () -> List<Int>,
    )

    private val _state = MutableStateFlow(CreateChannelState(secret = generateSecret()))
    val state: StateFlow<CreateChannelState> = _state.asStateFlow()

    fun setName(name: String) = _state.update { it.copy(name = name.utf8BytePrefix(MAX_USABLE_NAME_BYTES)) }

    suspend fun create() {
        val current = _state.value
        if (!current.canCreate) return
        val service = dependencies.channelService()
        val radioId = dependencies.radioId()
        if (service == null || radioId == null) {
            _state.update { it.copy(error = channelUnavailableError(radioId)) }
            return
        }

        val slot = dependencies.availableSlots().firstOrNull()
        if (slot == null) {
            _state.update { it.copy(error = ChannelActionError.NoSlots) }
            return
        }
        _state.update { it.copy(isCreating = true, error = null) }

        val outcome = service.runChannelWrite(radioId, slot) {
            setChannelWithSecret(slot, current.name, current.secret)
        }
        when (outcome) {
            is ChannelWriteOutcome.Written ->
                _state.update { it.copy(isCreating = false, createdChannel = outcome.channel) }
            is ChannelWriteOutcome.Failed ->
                _state.update { it.copy(isCreating = false, error = outcome.error) }
        }
    }

    fun shareUri(): String = ChannelUri.export(_state.value.name, _state.value.secret)
}

sealed interface ChannelActionError {
    data object NoDeviceConnected : ChannelActionError

    data object ServicesUnavailable : ChannelActionError

    data object NoSlots : ChannelActionError

    data object InvalidName : ChannelActionError

    data object InvalidSecretFormat : ChannelActionError

    data object LoadFailed : ChannelActionError

    data object PinSaveFailed : ChannelActionError

    data class Service(val error: ChannelServiceError) : ChannelActionError
}

internal fun channelUnavailableError(radioId: Uuid?): ChannelActionError =
    if (radioId == null) ChannelActionError.NoDeviceConnected else ChannelActionError.ServicesUnavailable

data class FloodScopePickerItem(val labelKind: RegionLabelKind, val scope: ChannelFloodScope?, val isSelected: Boolean)

sealed interface RegionLabelKind {
    data class UseDefault(val defaultName: String) : RegionLabelKind

    data object AllRegions : RegionLabelKind

    data class Named(val name: String) : RegionLabelKind
}

object ChannelFloodScopePicker {
    fun currentLabel(
        selected: FloodScope,
        deviceDefaultFloodScopeName: String?,
        knownRegions: List<String>,
    ): RegionLabelKind? {
        if (knownRegions.isEmpty()) return null
        val defaultName = deviceDefaultFloodScopeName?.takeIf { it.isNotEmpty() }
        return when (selected) {
            FloodScope.Inherit ->
                if (defaultName != null) RegionLabelKind.UseDefault(defaultName) else RegionLabelKind.AllRegions
            FloodScope.Unscoped -> RegionLabelKind.AllRegions
            is FloodScope.Named -> RegionLabelKind.Named(selected.name)
        }
    }

    fun currentLabel(
        selected: ChannelFloodScope,
        deviceDefaultFloodScopeName: String?,
        knownRegions: List<String>,
    ): RegionLabelKind? = currentLabel(selected.toFloodScope(), deviceDefaultFloodScopeName, knownRegions)

    fun items(
        selected: FloodScope,
        deviceDefaultFloodScopeName: String?,
        knownRegions: List<String>,
    ): List<FloodScopePickerItem> {
        val defaultName = deviceDefaultFloodScopeName?.takeIf { it.isNotEmpty() }
        val allRegionsScope: FloodScope =
            if (defaultName != null) FloodScope.Unscoped else FloodScope.Inherit

        val items = mutableListOf<FloodScopePickerItem>()
        if (defaultName != null) {
            items += FloodScopePickerItem(
                labelKind = RegionLabelKind.UseDefault(defaultName),
                scope = ChannelFloodScope.Inherit,
                isSelected = selected == FloodScope.Inherit,
            )
        }
        items += FloodScopePickerItem(
            labelKind = RegionLabelKind.AllRegions,
            scope = allRegionsScope.toChannelFloodScope(),
            isSelected = selected == allRegionsScope,
        )
        val (privateRegions, publicRegions) = knownRegions.sorted().partition { it.isPrivateRegion() }
        for (region in publicRegions) {
            val named = FloodScope.Named(region)
            items += FloodScopePickerItem(
                labelKind = RegionLabelKind.Named(region),
                scope = named.toChannelFloodScope(),
                isSelected = selected == named,
            )
        }
        for (region in privateRegions) {
            items += FloodScopePickerItem(
                labelKind = RegionLabelKind.Named(region),
                scope = null,
                isSelected = false,
            )
        }
        return items
    }

    fun items(
        selected: ChannelFloodScope,
        deviceDefaultFloodScopeName: String?,
        knownRegions: List<String>,
    ): List<FloodScopePickerItem> = items(selected.toFloodScope(), deviceDefaultFloodScopeName, knownRegions)
}
