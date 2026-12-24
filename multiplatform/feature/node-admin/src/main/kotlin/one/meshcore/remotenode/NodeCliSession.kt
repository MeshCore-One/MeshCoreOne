@file:Suppress("TooManyFunctions")

package one.meshcore.remotenode

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import one.meshcore.cli.CLICompletionEngine
import one.meshcore.cli.CliRemoteTarget
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class NodeCliSession(
    private var sessionName: String,
    private val messages: () -> NodeCliMessages,
    private val completionEngine: CLICompletionEngine = CLICompletionEngine(),
    private val remoteTarget: CliRemoteTarget? = null,
    private val sendRawCommand: suspend (command: String, timeout: Duration) -> String,
) {
    private var commandGeneration = 0L
    private var nextLineId = 0L
    private var hasBannered = false

    var outputLines: List<CLIOutputLine> = emptyList()
        private set
    var commandHistory: List<String> = emptyList()
        private set
    var historyIndex: Int? = null
        private set
    var currentInput: String = ""
    var isWaitingForResponse: Boolean = false
        private set
    var ghostText: String = ""
        private set
    var tabSuggestions: List<String>? = null
        private set
    var tabSelectionIndex: Int? = null
        private set

    val promptText: String
        get() = if (isWaitingForResponse) "" else "@$sessionName${messages().promptSuffix} "

    init {
        showBanner()
    }

    fun updateSessionName(name: String) {
        sessionName = name
    }

    fun appendOutput(text: String, type: CLIOutputType) {
        val line = CLIOutputLine(nextLineId++, text, type)
        outputLines = (outputLines + line).takeLast(MAX_OUTPUT_LINES)
    }

    fun getResponseBlock(line: CLIOutputLine): String = outputLines.responseBlock(line)

    private fun showBanner() {
        if (hasBannered) return
        hasBannered = true
        val current = messages()
        appendOutput(current.bannerConnected(sessionName), CLIOutputType.RESPONSE)
        appendOutput(current.bannerHint, CLIOutputType.RESPONSE)
        appendOutput("", CLIOutputType.RESPONSE)
    }

    suspend fun executeCommand(command: String) {
        val trimmed = command.trim()
        if (isWaitingForResponse) return
        val promptPrefix = promptText.trim()

        if (trimmed.isEmpty()) {
            appendOutput(promptPrefix, CLIOutputType.COMMAND)
            return
        }

        commandHistory = (commandHistory + trimmed).takeLast(MAX_HISTORY_ENTRIES)
        historyIndex = null
        appendOutput("$promptPrefix $trimmed", CLIOutputType.COMMAND)
        currentInput = ""

        val parts = trimmed.split(" ", limit = 2)
        val cmd = parts[0].lowercase()
        val args = if (parts.size > 1) parts[1] else ""
        when {
            cmd == "help" -> messages().help.forEach { appendOutput(it, CLIOutputType.RESPONSE) }
            cmd == "clear" && args.isEmpty() -> outputLines = emptyList()
            else -> sendCliCommand(trimmed)
        }
    }

    fun cancelCurrentCommand() {
        commandGeneration++
        if (isWaitingForResponse) {
            isWaitingForResponse = false
            appendOutput(messages().cancelled, CLIOutputType.ERROR)
        }
    }

    fun historyUp() {
        if (commandHistory.isEmpty()) return
        val index = historyIndex
        historyIndex = when {
            index == null -> commandHistory.size - 1
            index > 0 -> index - 1
            else -> index
        }
        historyIndex?.let { currentInput = commandHistory[it] }
    }

    fun historyDown() {
        val index = historyIndex ?: return
        if (index < commandHistory.size - 1) {
            historyIndex = index + 1
            currentInput = commandHistory[index + 1]
        } else {
            historyIndex = null
            currentInput = ""
        }
    }

    fun updateGhostText(cursorAtEnd: Boolean) {
        if (currentInput.isEmpty() || !cursorAtEnd) {
            ghostText = ""
            return
        }
        val first = remoteCompletions().firstOrNull()
        if (first == null) {
            ghostText = ""
            return
        }
        val lastPart = currentInput.split(" ").lastOrNull() ?: ""
        ghostText = if (first.lowercase().startsWith(lastPart.lowercase())) {
            first.substring(lastPart.length)
        } else {
            ""
        }
    }

    fun acceptGhostText() {
        if (ghostText.isEmpty()) return
        currentInput += ghostText
        ghostText = ""
    }

    fun tabComplete(): List<String>? {
        val existing = tabSuggestions?.takeIf { it.isNotEmpty() }
        if (existing != null) {
            tabSelectionIndex = tabSelectionIndex?.let { (it + 1) % existing.size } ?: 0
            return existing
        }
        val suggestions = remoteCompletions()
        if (suggestions.size > 1) {
            tabSuggestions = suggestions
            tabSelectionIndex = null
            return suggestions
        }
        if (suggestions.isEmpty()) clearTabState() else applyCompletion(suggestions[0])
        return null
    }

    fun applySelectedSuggestion(): Boolean {
        val index = tabSelectionIndex ?: return false
        return applySuggestionAt(index)
    }

    fun applySuggestionAt(index: Int): Boolean {
        val suggestions = tabSuggestions
        if (suggestions == null || index !in suggestions.indices) return false
        applyCompletion(suggestions[index])
        clearTabState()
        return true
    }

    fun clearTabState() {
        tabSuggestions = null
        tabSelectionIndex = null
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun sendCliCommand(command: String) {
        val noReply = classifyRemoteCliNoReply(command)
        val generation = ++commandGeneration
        val context = currentCoroutineContext()
        fun checkOwner() {
            context.ensureActive()
            if (generation != commandGeneration) throw CancellationException("CLI command was replaced")
        }
        isWaitingForResponse = true
        try {
            if (noReply != null) {
                val response = try {
                    sendRawCommand(command, REBOOT_TIMEOUT)
                } catch (_: RemoteNodeError.Timeout) {
                    ""
                }
                checkOwner()
                if (response.isNotEmpty()) {
                    appendOutput(response, CLIOutputType.RESPONSE)
                } else {
                    val sent = if (noReply == RemoteCliNoReplyKind.REBOOT) {
                        messages().rebootSent
                    } else {
                        messages().powerOffSent
                    }
                    appendOutput(sent, CLIOutputType.SUCCESS)
                }
            } else {
                val response = sendRawCommand(command, DEFAULT_COMMAND_TIMEOUT)
                checkOwner()
                appendOutput(response, CLIOutputType.RESPONSE)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            checkOwner()
            appendOutput(error.message ?: error.toString(), CLIOutputType.ERROR)
        } finally {
            if (generation == commandGeneration) isWaitingForResponse = false
        }
    }

    private fun remoteCompletions(): List<String> = completionEngine.completions(
        currentInput,
        isLocal = false,
        includeSessionCommands = false,
        remoteTarget = remoteTarget,
    )

    private fun applyCompletion(suggestion: String) {
        val parts = currentInput.split(" ")
        currentInput = if (parts.size <= 1) {
            "$suggestion "
        } else {
            (parts.dropLast(1) + suggestion).joinToString(" ") + " "
        }
        ghostText = ""
    }

    private companion object {
        const val MAX_OUTPUT_LINES = 1000
        const val MAX_HISTORY_ENTRIES = 100
        val REBOOT_TIMEOUT: Duration = 2.seconds
        val DEFAULT_COMMAND_TIMEOUT: Duration = 10.seconds
    }
}
