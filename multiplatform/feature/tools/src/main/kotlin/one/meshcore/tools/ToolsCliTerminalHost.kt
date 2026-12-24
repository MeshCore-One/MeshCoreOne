package one.meshcore.tools

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.MainDispatcher
import one.meshcore.tools.ui.ToolsCliViewModel

// Bridges compare by reference so reconnect or radio switch yields a new key and fresh terminal.
// Raw name stays blank when unnamed so changing the localized fallback cannot reset the session.
data class ToolsCliTerminalKey(
    val deviceName: String,
    val remote: ToolsCliRemoteBridge?,
    val local: ToolsCliLocalBridge?,
)

// Retains scrollback, history, and logins across navigation on a scope outliving the screen;
// replaced only when ToolsCliTerminalKey changes.
@SingleIn(AppScope::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ToolsCliTerminalHost(
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    private val parentJob: Job? = null,
) {
    @Inject
    constructor(
        @MainDispatcher dispatcher: CoroutineDispatcher,
        @AppCoroutineScope appScope: CoroutineScope,
    ) : this(dispatcher = dispatcher, parentJob = appScope.coroutineContext[Job])

    private val retained = MutableStateFlow<RetainedTerminal?>(null)

    fun terminal(key: ToolsCliTerminalKey, create: (CoroutineScope) -> ToolsCliViewModel): ToolsCliViewModel {
        retained.value?.takeIf { it.key == key }?.let { return it.viewModel }
        val scope = CoroutineScope(SupervisorJob(parentJob) + dispatcher)
        val fresh = RetainedTerminal(key, create(scope), scope)
        val previous = retained.getAndUpdate { current ->
            if (current != null && current.key == key) current else fresh
        }
        if (previous != null && previous.key == key) {
            fresh.viewModel.close()
            scope.cancel()
            return previous.viewModel
        }
        previous?.viewModel?.close()
        previous?.scope?.cancel()
        return fresh.viewModel
    }

    fun reset() {
        retained.getAndUpdate { null }?.let { entry ->
            entry.viewModel.close()
            entry.scope.cancel()
        }
    }

    private class RetainedTerminal(
        val key: ToolsCliTerminalKey,
        val viewModel: ToolsCliViewModel,
        val scope: CoroutineScope,
    )
}
