package one.meshcore.channel.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import one.meshcore.channel.ChannelOptionsController
import one.meshcore.channel.CreateChannelController
import one.meshcore.channel.JoinChannelLinkController
import one.meshcore.channel.JoinHashtagChannelController
import one.meshcore.channel.JoinHashtagFromMessageController
import one.meshcore.channel.JoinPrivateChannelController
import one.meshcore.channel.JoinPublicChannelController
import one.meshcore.channel.ScanChannelController
import one.meshcore.navigation.MeshCoreDeepLink

internal class ChannelFlowHostViewModel(private val providers: ChannelFlowProviders) : ViewModel() {
    private val currentSlots = MutableStateFlow<List<Int>>(emptyList())

    private var optionsController: ChannelOptionsController? = null
    private var activeOption: ChannelOption? = null
    private var activeChildController: Any? = null
    private var activeChildJob: Job? = null

    private var linkChannelKey: MeshCoreDeepLink.Channel? = null
    private var linkController: JoinChannelLinkController? = null

    private var hashtagRawKey: String? = null
    private var hashtagFromMessageController: JoinHashtagFromMessageController? = null

    fun commitScope(): CoroutineScope = viewModelScope

    fun optionsController(): ChannelOptionsController = optionsController ?: ChannelOptionsController(
        ChannelOptionsController.Dependencies(
            channelService = { providers.channelService() },
            radioId = { providers.radioId() },
            maxChannels = { providers.maxChannels() },
        ),
    ).also { optionsController = it }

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

    fun joinPrivateController(availableSlots: List<Int>): JoinPrivateChannelController {
        currentSlots.value = availableSlots
        resetActiveChildIfDifferent(ChannelOption.JOIN_PRIVATE)
        val existing = activeChildController as? JoinPrivateChannelController
        if (existing != null) return existing
        return JoinPrivateChannelController(
            JoinPrivateChannelController.Dependencies(
                { providers.channelService() },
                { providers.radioId() },
                { currentSlots.value },
            ),
        ).also { activeChildController = it }
    }

    fun joinPublicController(): JoinPublicChannelController {
        resetActiveChildIfDifferent(ChannelOption.JOIN_PUBLIC)
        val existing = activeChildController as? JoinPublicChannelController
        if (existing != null) return existing
        return JoinPublicChannelController(
            JoinPublicChannelController.Dependencies(
                channelService = { providers.channelService() },
                radioId = { providers.radioId() },
            ),
        ).also { activeChildController = it }
    }

    fun joinHashtagController(availableSlots: List<Int>): JoinHashtagChannelController {
        currentSlots.value = availableSlots
        resetActiveChildIfDifferent(ChannelOption.JOIN_HASHTAG)
        val existing = activeChildController as? JoinHashtagChannelController
        if (existing != null) return existing
        return JoinHashtagChannelController(
            JoinHashtagChannelController.Dependencies(
                { providers.channelService() },
                { providers.radioId() },
                { currentSlots.value },
            ),
        ).also { activeChildController = it }
    }

    fun scanChannelController(availableSlots: List<Int>): ScanChannelController {
        currentSlots.value = availableSlots
        resetActiveChildIfDifferent(ChannelOption.SCAN_QR)
        val existing = activeChildController as? ScanChannelController
        if (existing != null) return existing
        return ScanChannelController(
            ScanChannelController.Dependencies(
                { providers.channelService() },
                { providers.radioId() },
                { currentSlots.value },
                providers.floodPersistLogger,
            ),
        ).also { activeChildController = it }
    }

    fun createChannelController(availableSlots: List<Int>): CreateChannelController {
        currentSlots.value = availableSlots
        resetActiveChildIfDifferent(ChannelOption.CREATE_PRIVATE)
        val existing = activeChildController as? CreateChannelController
        if (existing != null) return existing
        return CreateChannelController(
            CreateChannelController.Dependencies(
                channelService = { providers.channelService() },
                radioId = { providers.radioId() },
                availableSlots = { currentSlots.value },
            ),
        ).also { activeChildController = it }
    }

    fun joinChannelLinkController(channel: MeshCoreDeepLink.Channel): JoinChannelLinkController {
        val existing = linkController
        if (existing != null && linkChannelKey == channel) return existing
        linkChannelKey = channel
        return JoinChannelLinkController(
            channel,
            JoinChannelLinkController.Dependencies(
                { providers.channelService() },
                { providers.radioId() },
                { providers.maxChannels() },
                providers.floodPersistLogger,
            ),
        ).also { linkController = it }
    }

    fun joinHashtagFromMessageController(rawChannelName: String): JoinHashtagFromMessageController {
        val existing = hashtagFromMessageController
        if (existing != null && hashtagRawKey == rawChannelName) return existing
        hashtagRawKey = rawChannelName
        return JoinHashtagFromMessageController(
            rawChannelName,
            JoinHashtagFromMessageController.Dependencies(
                { providers.channelService() },
                { providers.radioId() },
                { providers.maxChannels() },
            ),
        ).also { hashtagFromMessageController = it }
    }

    override fun onCleared() {
        activeChildJob?.cancel()
        activeChildController = null
        linkController = null
        hashtagFromMessageController = null
        super.onCleared()
    }
}

@Composable
internal fun rememberChannelFlowHostViewModel(
    providers: ChannelFlowProviders,
    key: String? = null,
): ChannelFlowHostViewModel {
    val owner = LocalViewModelStoreOwner.current
    return if (owner != null) {
        val factory = remember(providers) {
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = ChannelFlowHostViewModel(providers) as T
            }
        }
        viewModel<ChannelFlowHostViewModel>(key = key, factory = factory)
    } else {
        remember(key, providers) { ChannelFlowHostViewModel(providers) }
    }
}
