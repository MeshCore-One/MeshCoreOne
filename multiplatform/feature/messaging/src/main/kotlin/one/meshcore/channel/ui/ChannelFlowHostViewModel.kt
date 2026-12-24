package one.meshcore.channel.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import one.meshcore.channel.ChannelOptionsController
import one.meshcore.channel.CreateChannelController
import one.meshcore.channel.JoinChannelLinkController
import one.meshcore.channel.JoinHashtagChannelController
import one.meshcore.channel.JoinHashtagFromMessageController
import one.meshcore.channel.JoinPrivateChannelController
import one.meshcore.channel.JoinPublicChannelController
import one.meshcore.channel.ScanChannelController
import one.meshcore.navigation.MeshCoreDeepLink

internal class ChannelFlowHostViewModel : ViewModel() {
    @Volatile
    private var currentProviders: ChannelFlowProviders? = null

    @Volatile
    private var currentSlots: List<Int> = emptyList()

    private var optionsController: ChannelOptionsController? = null
    private var activeOption: ChannelOption? = null
    private var activeChildController: Any? = null
    private var activeChildJob: Job? = null

    private var linkChannelKey: MeshCoreDeepLink.Channel? = null
    private var linkController: JoinChannelLinkController? = null

    private var hashtagRawKey: String? = null
    private var hashtagFromMessageController: JoinHashtagFromMessageController? = null

    fun updateInputs(providers: ChannelFlowProviders, availableSlots: List<Int> = currentSlots) {
        currentProviders = providers
        currentSlots = availableSlots
    }

    fun commitScope(): CoroutineScope = viewModelScope

    fun optionsController(providers: ChannelFlowProviders): ChannelOptionsController {
        updateInputs(providers)
        return optionsController ?: ChannelOptionsController(
            ChannelOptionsController.Dependencies(
                channelService = { currentProviders?.channelService() },
                radioId = { currentProviders?.radioId() },
                maxChannels = { currentProviders?.maxChannels() },
            ),
        ).also { optionsController = it }
    }

    fun resetActiveChildIfDifferent(next: ChannelOption?) {
        if (activeOption != next) {
            activeChildJob?.cancel()
            activeChildJob = null
            activeChildController = null
            activeOption = next
        }
    }

    fun childCommitScope(): CoroutineScope {
        val job = activeChildJob?.takeIf { it.isActive }
            ?: SupervisorJob(viewModelScope.coroutineContext[Job]).also { activeChildJob = it }
        return CoroutineScope(viewModelScope.coroutineContext + job)
    }

    fun joinPrivateController(
        providers: ChannelFlowProviders,
        availableSlots: List<Int>,
    ): JoinPrivateChannelController {
        updateInputs(providers, availableSlots)
        resetActiveChildIfDifferent(ChannelOption.JOIN_PRIVATE)
        val existing = activeChildController as? JoinPrivateChannelController
        if (existing != null) return existing
        return JoinPrivateChannelController(
            JoinPrivateChannelController.Dependencies(
                { currentProviders?.channelService() },
                { currentProviders?.radioId() },
                { currentSlots },
            ),
        ).also { activeChildController = it }
    }

    fun joinPublicController(providers: ChannelFlowProviders): JoinPublicChannelController {
        updateInputs(providers)
        resetActiveChildIfDifferent(ChannelOption.JOIN_PUBLIC)
        val existing = activeChildController as? JoinPublicChannelController
        if (existing != null) return existing
        return JoinPublicChannelController(
            JoinPublicChannelController.Dependencies(
                channelService = { currentProviders?.channelService() },
                radioId = { currentProviders?.radioId() },
            ),
        ).also { activeChildController = it }
    }

    fun joinHashtagController(
        providers: ChannelFlowProviders,
        availableSlots: List<Int>,
    ): JoinHashtagChannelController {
        updateInputs(providers, availableSlots)
        resetActiveChildIfDifferent(ChannelOption.JOIN_HASHTAG)
        val existing = activeChildController as? JoinHashtagChannelController
        if (existing != null) return existing
        return JoinHashtagChannelController(
            JoinHashtagChannelController.Dependencies(
                { currentProviders?.channelService() },
                { currentProviders?.radioId() },
                { currentSlots },
            ),
        ).also { activeChildController = it }
    }

    fun scanChannelController(providers: ChannelFlowProviders, availableSlots: List<Int>): ScanChannelController {
        updateInputs(providers, availableSlots)
        resetActiveChildIfDifferent(ChannelOption.SCAN_QR)
        val existing = activeChildController as? ScanChannelController
        if (existing != null) return existing
        return ScanChannelController(
            ScanChannelController.Dependencies(
                { currentProviders?.channelService() },
                { currentProviders?.radioId() },
                { currentSlots },
                providers.floodPersistLogger,
            ),
        ).also { activeChildController = it }
    }

    fun createChannelController(providers: ChannelFlowProviders, availableSlots: List<Int>): CreateChannelController {
        updateInputs(providers, availableSlots)
        resetActiveChildIfDifferent(ChannelOption.CREATE_PRIVATE)
        val existing = activeChildController as? CreateChannelController
        if (existing != null) return existing
        return CreateChannelController(
            CreateChannelController.Dependencies(
                channelService = { currentProviders?.channelService() },
                radioId = { currentProviders?.radioId() },
                availableSlots = { currentSlots },
            ),
        ).also { activeChildController = it }
    }

    fun joinChannelLinkController(
        channel: MeshCoreDeepLink.Channel,
        providers: ChannelFlowProviders,
    ): JoinChannelLinkController {
        updateInputs(providers)
        val existing = linkController
        if (existing != null && linkChannelKey == channel) return existing
        linkChannelKey = channel
        return JoinChannelLinkController(
            channel,
            JoinChannelLinkController.Dependencies(
                { currentProviders?.channelService() },
                { currentProviders?.radioId() },
                { currentProviders?.maxChannels() },
                providers.floodPersistLogger,
            ),
        ).also { linkController = it }
    }

    fun joinHashtagFromMessageController(
        rawChannelName: String,
        providers: ChannelFlowProviders,
    ): JoinHashtagFromMessageController {
        updateInputs(providers)
        val existing = hashtagFromMessageController
        if (existing != null && hashtagRawKey == rawChannelName) return existing
        hashtagRawKey = rawChannelName
        return JoinHashtagFromMessageController(
            rawChannelName,
            JoinHashtagFromMessageController.Dependencies(
                { currentProviders?.channelService() },
                { currentProviders?.radioId() },
                { currentProviders?.maxChannels() },
            ),
        ).also { hashtagFromMessageController = it }
    }

    override fun onCleared() {
        activeChildJob?.cancel()
        activeChildController = null
        linkController = null
        hashtagFromMessageController = null
        currentProviders = null
        super.onCleared()
    }
}

@Composable
internal fun rememberChannelFlowHostViewModel(
    providers: ChannelFlowProviders,
    availableSlots: List<Int> = emptyList(),
    key: String? = null,
): ChannelFlowHostViewModel {
    val owner = LocalViewModelStoreOwner.current
    val host = if (owner != null) {
        viewModel<ChannelFlowHostViewModel>(key = key)
    } else {
        remember(key) { ChannelFlowHostViewModel() }
    }
    SideEffect { host.updateInputs(providers, availableSlots) }
    return host
}
