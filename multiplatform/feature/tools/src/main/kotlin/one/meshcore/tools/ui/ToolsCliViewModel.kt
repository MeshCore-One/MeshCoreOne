package one.meshcore.tools.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.remotenode.CLIOutputLine
import one.meshcore.remotenode.responseBlock
import one.meshcore.tools.CliCommandStart
import one.meshcore.tools.ToolsCliMessages
import one.meshcore.tools.ToolsCliSession

data class ToolsCliState(
    val outputLines: List<CLIOutputLine> = emptyList(),
    val promptText: String = "",
    val currentInput: String = "",
    val ghostText: String = "",
    val tabSuggestions: List<String>? = null,
    val tabSelectionIndex: Int? = null,
    val isWaitingForResponse: Boolean = false,
    val hasPendingPrompt: Boolean = false,
)

@Suppress("TooManyFunctions")
class ToolsCliViewModel(
    private val scope: CoroutineScope,
    deviceName: String,
    messages: ToolsCliMessages,
    fetchContacts: suspend () -> List<ContactDto>?,
    fetchChannels: suspend () -> List<ChannelDto>?,
    options: ToolsCliSession.Options = ToolsCliSession.Options(),
) : AutoCloseable {
    private val session = ToolsCliSession(
        deviceName = deviceName,
        messages = messages,
        fetchContacts = fetchContacts,
        fetchChannels = fetchChannels,
        options = options,
    )
    private val _state = MutableStateFlow(snapshot())
    val state: StateFlow<ToolsCliState> = _state.asStateFlow()
    private var commandJob: Job? = null

    fun setInput(value: String) {
        session.setInput(value)
        publish()
    }

    fun historyUp() {
        session.historyUp()
        publish()
    }

    fun historyDown() {
        session.historyDown()
        publish()
    }

    fun tabComplete() {
        session.tabComplete()
        publish()
    }

    fun applySuggestionAt(index: Int) {
        session.applySuggestionAt(index)
        publish()
    }

    fun clearTabState() {
        session.clearTabSuggestions()
        publish()
    }

    fun acceptGhostText() {
        session.acceptGhostText()
        publish()
    }

    fun updateGhostText(cursorAtEnd: Boolean) {
        if (cursorAtEnd) session.updateGhostText() else session.ghostText = ""
        publish()
    }

    fun refreshCompletionCatalog() {
        scope.launch {
            session.refreshCompletionCatalog()
            publish()
        }
    }

    fun refreshLocalizedCopy(deviceName: String, messages: ToolsCliMessages) {
        scope.launch {
            session.deviceName = deviceName
            session.messages = messages
            publish()
        }
    }

    fun submit() {
        if (session.applySelectedSuggestion()) {
            publish()
            return
        }
        execute(session.currentInput)
    }

    fun clear() = execute("clear")

    fun getResponseBlock(line: CLIOutputLine): String = session.outputLines.responseBlock(line)

    fun sessions() = execute("session list")

    fun cancelCurrentCommand() {
        commandJob?.cancel()
        commandJob = null
        session.cancelCurrentCommand()
        publish()
    }

    override fun close() {
        commandJob?.cancel()
        commandJob = null
    }

    private fun execute(command: String) {
        when (val start = session.beginCommand(command)) {
            CliCommandStart.Ignored, CliCommandStart.Finished -> publish()
            is CliCommandStart.Running -> {
                publish()
                val owner = start.owner
                commandJob = scope.launch {
                    val ticker = launch {
                        while (isActive) {
                            delay(CLI_LOGIN_COUNTDOWN_MS)
                            if (session.remainingSeconds != null) {
                                session.tickCountdown()
                                publish()
                            }
                        }
                    }
                    try {
                        start.body(session)
                    } finally {
                        ticker.cancel()
                        session.finishWaiting(owner)
                        publish()
                    }
                }
            }
        }
    }

    private fun snapshot(): ToolsCliState = ToolsCliState(
        outputLines = session.outputLines,
        promptText = session.promptText,
        currentInput = session.currentInput,
        ghostText = session.ghostText,
        tabSuggestions = session.tabSuggestions,
        tabSelectionIndex = session.tabSelectionIndex,
        isWaitingForResponse = session.isWaitingForResponse,
        hasPendingPrompt = session.hasPendingPrompt,
    )

    private fun publish() {
        _state.value = snapshot()
    }

    private companion object {
        const val CLI_LOGIN_COUNTDOWN_MS = 1_000L
    }
}
