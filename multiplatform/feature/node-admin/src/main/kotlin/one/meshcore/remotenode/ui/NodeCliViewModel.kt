package one.meshcore.remotenode.ui

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import one.meshcore.cli.CliRemoteTarget
import one.meshcore.model.Uuid
import one.meshcore.remotenode.CLIOutputLine
import one.meshcore.remotenode.NodeCliMessages
import one.meshcore.remotenode.NodeCliSession
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.RepeaterAdminService
import kotlin.time.Duration

@Immutable
data class NodeCliState(
    val outputLines: List<CLIOutputLine> = emptyList(),
    val promptText: String = "",
    val currentInput: String = "",
    val ghostText: String = "",
    val tabSuggestions: List<String>? = null,
    val tabSelectionIndex: Int? = null,
    val isWaitingForResponse: Boolean = false,
)

class NodeCliViewModel(
    private val scope: CoroutineScope,
    sessionName: String,
    messages: () -> NodeCliMessages,
    private val dependencies: Dependencies,
) : AutoCloseable {
    class Dependencies(
        val repeaterAdminService: () -> RepeaterAdminService?,
        val sessionId: () -> Uuid?,
        val sendRawCommand: (suspend (command: String, timeout: Duration) -> String)? = null,
        val remoteTarget: CliRemoteTarget? = null,
    )

    private val session = NodeCliSession(
        sessionName = sessionName,
        messages = messages,
        remoteTarget = dependencies.remoteTarget,
        sendRawCommand = ::sendRawCommand,
    )
    private val stateFlow = MutableStateFlow(snapshot())
    val state: StateFlow<NodeCliState> = stateFlow.asStateFlow()

    private var commandJob: Job? = null
    private var isClosed = false

    private suspend fun sendRawCommand(command: String, timeout: Duration): String {
        dependencies.sendRawCommand?.let { return it(command, timeout) }
        val service: RepeaterAdminService = dependencies.repeaterAdminService() ?: throw RemoteNodeError.NotConnected
        val sessionId = dependencies.sessionId() ?: throw RemoteNodeError.NotConnected
        return service.sendRawCommand(sessionId, command, timeout)
    }

    private fun publish() {
        stateFlow.value = snapshot()
    }

    private fun snapshot() = NodeCliState(
        outputLines = session.outputLines,
        promptText = session.promptText,
        currentInput = session.currentInput,
        ghostText = session.ghostText,
        tabSuggestions = session.tabSuggestions,
        tabSelectionIndex = session.tabSelectionIndex,
        isWaitingForResponse = session.isWaitingForResponse,
    )

    private inline fun updateInput(action: NodeCliSession.() -> Unit) {
        session.action()
        publish()
    }

    fun setInput(value: String) = updateInput { currentInput = value }

    fun historyUp() = updateInput { historyUp() }

    fun historyDown() = updateInput { historyDown() }

    fun acceptGhostText() = updateInput { acceptGhostText() }

    fun tabComplete() = updateInput { tabComplete() }

    fun applySuggestionAt(index: Int) = updateInput { applySuggestionAt(index) }

    fun updateGhostText(cursorAtEnd: Boolean) = updateInput { updateGhostText(cursorAtEnd) }

    fun clearTabState() = updateInput { clearTabState() }

    fun submit() {
        if (isClosed) return
        if (session.applySelectedSuggestion()) {
            publish()
            return
        }
        execute(session.currentInput)
    }

    fun clear() = execute("clear")

    private fun execute(command: String) {
        if (isClosed) return
        if (session.isWaitingForResponse) return
        // Undispatched, so the echo and waiting flag land before execute returns: the first publish shows them
        // and a second submit sees the pending response. The second publish reflects the completed response.
        commandJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val runner = launch(start = CoroutineStart.UNDISPATCHED) { session.executeCommand(command) }
            publish()
            runner.join()
            currentCoroutineContext().ensureActive()
            publish()
        }
    }

    fun cancelCurrentCommand() {
        commandJob?.cancel()
        commandJob = null
        session.cancelCurrentCommand()
        publish()
    }

    internal fun updateSessionName(name: String) {
        session.updateSessionName(name)
        refreshLocalizedCopy()
    }

    fun refreshLocalizedCopy() {
        if (!isClosed) publish()
    }

    override fun close() {
        if (isClosed) return
        isClosed = true
        cancelCurrentCommand()
    }

    fun getResponseBlock(line: CLIOutputLine): String = session.getResponseBlock(line)
}
