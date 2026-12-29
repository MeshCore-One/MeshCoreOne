package one.meshcore.tools

import kotlinx.coroutines.CancellationException
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.cli.CLICompletionConsumer
import one.meshcore.cli.CLICompletionEngine
import one.meshcore.contact.contactType
import one.meshcore.contact.isFloodRouted
import one.meshcore.contact.pathHopCount
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.remotenode.CLIOutputLine
import one.meshcore.remotenode.CLIOutputType
import one.meshcore.remotenode.RemoteCliNoReplyKind
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.RemoteOperationTimeoutPolicy
import one.meshcore.remotenode.classifyRemoteCliNoReply
import one.meshcore.suspendRunCatching
import one.meshcore.suspendRunCatchingException

data class ToolsCliMessages(
    val welcomeLine1: String,
    val welcomeConnected: (deviceName: String) -> String,
    val welcomeHint: String,
    val promptSuffix: String,
    val unknownCommand: String,
    val notConnected: String,
    val disconnected: String,
    val nodesHeader: (count: Int) -> String,
    val channelsHeader: (count: Int) -> String,
    val noNodes: String,
    val noChannels: String,
    val channelEmpty: String,
    val kindRepeater: String,
    val kindRoom: String,
    val routeFlood: String,
    val routeDirect: String,
    val routeHops: (hops: Int) -> String,
    val helpCommonLines: List<String>,
    val helpLocalLines: List<String>,
    val helpRepeaterLines: List<String>,
    val sessionListHeader: String,
    val sessionLocal: String,
    val sessionSwitched: String,
    val remoteLoginHint: String,
    val loginUsage: String,
    val nodeNotFound: String,
    val passwordRequired: String,
    val passwordPrompt: String,
    val loggingIn: (seconds: Int) -> String,
    val loginSuccess: String,
    val loginFailed: String,
    val loginFailedAuth: String,
    val logoutSuccess: String,
    val notLoggedIn: String,
    val sessionNotFound: String,
    val timeout: String,
    val deviceErrorText: (Throwable) -> String?,
    val commandTimeout: String,
    val rebootSent: String,
    val powerOffSent: String,
    val cancelled: String,
    val usageGet: String,
    val usageSet: String,
    val usageSetRadio: String,
    val invalidValue: String,
    val invalidCustomVarToken: String,
    val confirmPrompt: (displayName: String) -> String,
)

sealed interface CliCommandStart {
    data object Ignored : CliCommandStart
    data object Finished : CliCommandStart
    class Running(val owner: Int, val body: suspend ToolsCliSession.() -> Unit) : CliCommandStart
}

@Suppress("TooManyFunctions")
class ToolsCliSession(
    var deviceName: String,
    var messages: ToolsCliMessages,
    internal val fetchContacts: suspend () -> List<ContactDto>?,
    internal val fetchChannels: suspend () -> List<ChannelDto>?,
    options: Options = Options(),
) {
    internal val remote = options.remote
    internal val local = options.local
    val completionEngine = options.completionEngine

    data class Options(
        val remote: ToolsCliRemoteBridge? = null,
        val local: ToolsCliLocalBridge? = null,
        val completionEngine: CLICompletionEngine = CLICompletionEngine(),
    )

    data class RemoteCliSession(val id: Uuid, val name: String, val outPathLength: Int)

    var outputLines: List<CLIOutputLine> = emptyList()
        internal set
    var commandHistory: List<String> = emptyList()
        internal set
    var historyIndex: Int? = null
        internal set
    var currentInput: String = ""
    var ghostText: String = ""
    var tabSuggestions: List<String>? = null
    var tabSelectionIndex: Int? = null
    var isWaitingForResponse: Boolean = false
        internal set
    var remainingSeconds: Int? = null
        internal set

    // Cancel bumps this generation so a finishing command cannot clear a newer claim.
    private var commandGeneration = 0
    private var nextLineId = 0L
    internal val remoteSessions = mutableListOf<RemoteCliSession>()
    var activeRemote: RemoteCliSession? = null
    internal var pendingLoginContact: ContactDto? = null
    var pendingConfirmation: CliLocalCommand? = null

    init {
        appendOutput(messages.welcomeLine1, CLIOutputType.RESPONSE)
        appendOutput(messages.welcomeConnected(deviceName), CLIOutputType.RESPONSE)
        appendOutput(messages.welcomeHint, CLIOutputType.RESPONSE)
    }

    val hasPendingPrompt: Boolean get() = pendingLoginContact != null || pendingConfirmation != null
    val isLocalSession: Boolean get() = activeRemote == null

    val promptText: String
        get() {
            remainingSeconds?.let { return messages.loggingIn(it) }
            if (isWaitingForResponse) return ""
            pendingConfirmation?.let { return "${messages.confirmPrompt(it.displayName)} " }
            if (pendingLoginContact != null) return "${messages.passwordPrompt} "
            return when {
                activeRemote != null -> "@${activeRemote!!.name}${messages.promptSuffix} "
                local != null -> "$deviceName${messages.promptSuffix} "
                else -> "${messages.disconnected}${messages.promptSuffix} "
            }
        }

    internal fun claimWaiting(): Int {
        commandGeneration += 1
        isWaitingForResponse = true
        return commandGeneration
    }

    internal fun claimIfIdle(): Int? = if (isWaitingForResponse) null else claimWaiting()

    internal fun clearWaitingIfCurrent(owner: Int) {
        if (commandGeneration == owner) isWaitingForResponse = false
    }

    fun finishWaiting(owner: Int) {
        if (commandGeneration != owner) return
        remainingSeconds = null
        isWaitingForResponse = false
    }

    fun beginCommand(command: String): CliCommandStart {
        if (isWaitingForResponse) return CliCommandStart.Ignored
        val trimmed = command.trim()
        val login = pendingLoginContact
        val confirmation = pendingConfirmation
        return when {
            login != null -> beginLoginAnswer(login, trimmed)
            confirmation != null -> beginConfirmationAnswer(confirmation, trimmed)
            trimmed.isEmpty() -> {
                appendOutput(promptText.trim(), CLIOutputType.COMMAND)
                CliCommandStart.Finished
            }
            else -> beginFreshCommand(trimmed)
        }
    }

    private fun beginLoginAnswer(contact: ContactDto, password: String): CliCommandStart {
        val promptPrefix = promptText.trim()
        pendingLoginContact = null
        appendOutput("$promptPrefix ****", CLIOutputType.COMMAND)
        clearInputAndTabs()
        if (password.isEmpty()) {
            appendOutput(messages.cancelled, CLIOutputType.ERROR)
            return CliCommandStart.Finished
        }
        return running { completeLogin(contact, password) }
    }

    private fun beginConfirmationAnswer(pending: CliLocalCommand, answer: String): CliCommandStart {
        val promptPrefix = promptText.trim()
        pendingConfirmation = null
        appendOutput("$promptPrefix $answer", CLIOutputType.COMMAND)
        clearInputAndTabs()
        val normalized = answer.lowercase()
        if (normalized != "yes" && normalized != "y") {
            appendOutput(messages.cancelled, CLIOutputType.ERROR)
            return CliCommandStart.Finished
        }
        return running { executeLocal(pending) }
    }

    private fun beginFreshCommand(trimmed: String): CliCommandStart {
        val promptPrefix = promptText.trim()
        commandHistory = (commandHistory + trimmed).takeLast(MAX_HISTORY)
        historyIndex = null
        appendOutput("$promptPrefix $trimmed", CLIOutputType.COMMAND)
        clearInputAndTabs()
        val parts = trimmed.split(" ", limit = 2)
        val cmd = parts[0].lowercase()
        val args = parts.getOrElse(1) { "" }.trim()
        return running { handleCommand(cmd, args, raw = trimmed) }
    }

    suspend fun executeCommand(command: String) {
        val start = beginCommand(command) as? CliCommandStart.Running ?: return
        try {
            start.body(this)
        } finally {
            finishWaiting(start.owner)
        }
    }

    fun cancelCurrentCommand() {
        val hadPrompt = hasPendingPrompt
        pendingLoginContact = null
        pendingConfirmation = null
        if (isWaitingForResponse) {
            commandGeneration += 1
            isWaitingForResponse = false
            remainingSeconds = null
        } else if (!hadPrompt) {
            return
        }
        appendOutput(messages.cancelled, CLIOutputType.ERROR)
    }

    suspend fun refreshNodeNames() {
        val contacts = fetchContacts() ?: return
        val names = contacts
            .filter { it.contactType == ContactType.REPEATER || it.contactType == ContactType.ROOM }
            .map { it.name }
        completionEngine.updateNodeNames(names)
    }

    suspend fun refreshCustomVarKeys() {
        val bridge = local ?: return
        val vars = suspendRunCatchingException { bridge.getCustomVars() }.getOrNull() ?: return
        completionEngine.updateCustomVarKeys(vars.keys.toList())
    }

    suspend fun refreshCompletionCatalog() {
        refreshNodeNames()
        refreshCustomVarKeys()
    }

    internal fun adoptDeviceName(name: String) {
        if (name.isNotBlank()) deviceName = name
    }

    fun startCountdown(seconds: Int) {
        remainingSeconds = seconds
    }

    fun tickCountdown() {
        remainingSeconds = remainingSeconds?.let { left -> if (left <= 1) null else left - 1 }
    }

    fun stopCountdown() {
        remainingSeconds = null
    }

    fun setInput(value: String) {
        currentInput = value
        clearTabSuggestions()
        updateGhostText()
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
        clearTabSuggestions()
        updateGhostText()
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
        clearTabSuggestions()
        updateGhostText()
    }

    fun tabComplete() {
        if (hasPendingPrompt) return
        val suggestions = completionEngine.completions(currentInput, isLocal = isLocalSession)
        if (suggestions.isEmpty()) {
            clearTabSuggestions()
            return
        }
        val listed = tabSuggestions
        if (listed != null) {
            tabSelectionIndex = CLICompletionConsumer.nextTabIndex(tabSelectionIndex, listed.size)
            return
        }
        if (suggestions.size == 1) {
            currentInput = completionEngine.applying(suggestions[0], currentInput, isLocal = isLocalSession)
            ghostText = ""
            updateGhostText()
        } else {
            tabSuggestions = suggestions
            tabSelectionIndex = null
        }
    }

    fun acceptGhostText() {
        if (ghostText.isEmpty()) return
        currentInput += ghostText
        ghostText = ""
        clearTabSuggestions()
    }

    fun applySelectedSuggestion(): Boolean = tabSelectionIndex?.let(::applySuggestionAt) ?: false

    fun applySuggestionAt(index: Int): Boolean {
        val list = tabSuggestions ?: return false
        if (index !in list.indices) return false
        currentInput = completionEngine.applying(list[index], currentInput, isLocal = isLocalSession)
        clearTabSuggestions()
        ghostText = ""
        return true
    }

    fun updateGhostText() {
        if (hasPendingPrompt || currentInput.isEmpty()) {
            ghostText = ""
            return
        }
        val completions = completionEngine.completions(currentInput, isLocal = isLocalSession)
        ghostText = CLICompletionConsumer.ghostSuffix(currentInput, completions)
    }

    fun clearTabSuggestions() {
        tabSuggestions = null
        tabSelectionIndex = null
    }

    internal fun output(text: String) = appendOutput(text, CLIOutputType.RESPONSE)

    internal fun appendOutput(text: String, type: CLIOutputType) {
        outputLines = (outputLines + CLIOutputLine(nextLineId++, text, type)).takeLast(MAX_OUTPUT)
    }

    internal suspend fun completeLogin(contact: ContactDto, password: String) {
        val bridge = remote ?: run {
            appendOutput(messages.remoteLoginHint, CLIOutputType.RESPONSE)
            return
        }
        val owner = claimIfIdle()
        val generation = owner ?: commandGeneration
        try {
            suspendRunCatching {
                val radioID = bridge.radioId()
                if (radioID == null) {
                    appendOutput(messages.notConnected, CLIOutputType.ERROR)
                    return@suspendRunCatching
                }
                val sessionId = bridge.loginContact(radioID, contact, password)
                if (sessionId == null) {
                    appendOutput("${messages.loginFailed} ${messages.loginFailedAuth}", CLIOutputType.ERROR)
                    return@suspendRunCatching
                }
                if (!bridge.storesPasswordOnLogin) {
                    suspendRunCatching { bridge.storePassword(password, contact.publicKey) }
                }
                val remoteSession = RemoteCliSession(sessionId, contact.name, contact.outPathLength)
                val idx = remoteSessions.indexOfFirst { it.id == sessionId }
                if (idx >= 0) remoteSessions[idx] = remoteSession else remoteSessions += remoteSession
                activeRemote = remoteSession
                appendOutput("${messages.loginSuccess} @${contact.name}", CLIOutputType.SUCCESS)
            }.onFailure { error ->
                val msg = error.message?.takeIf { it.isNotBlank() } ?: messages.timeout
                appendOutput("${messages.loginFailed} $msg", CLIOutputType.ERROR)
            }
        } finally {
            if (commandGeneration == generation) remainingSeconds = null
            if (owner != null) clearWaitingIfCurrent(owner)
        }
    }

    private fun running(body: suspend ToolsCliSession.() -> Unit): CliCommandStart.Running =
        CliCommandStart.Running(claimWaiting(), body)

    private fun clearInputAndTabs() {
        currentInput = ""
        clearTabSuggestions()
    }

    private suspend fun handleCommand(cmd: String, args: String, raw: String) {
        if (cmd.startsWith("s") && cmd.length > 1) {
            parseSessionNumber(cmd.drop(1))?.let {
                handleSession(it.toString())
                return
            }
        }
        if (isLocalSession && handleLocalInput(raw)) return
        when {
            cmd == "help" -> showHelp()
            cmd == "clear" && (isLocalSession || args.isEmpty()) -> outputLines = emptyList()
            cmd == "session" -> handleSession(args)
            cmd == "login" || cmd == "remote" -> handleLogin(args)
            cmd == "logout" -> handleLogout()
            cmd == "nodes" && isLocalSession -> listNodes()
            cmd == "channels" && isLocalSession -> listChannels()
            activeRemote != null && remote != null -> passthroughRemote(activeRemote!!, raw)
            else -> appendOutput("${messages.unknownCommand} $cmd", CLIOutputType.ERROR)
        }
    }

    private suspend fun handleLocalInput(raw: String): Boolean {
        if (dispatchRadioCli(raw)) return true
        return when (val parsed = CliLocalCommandParser.parse(raw)) {
            is CliLocalParseResult.Command -> handleLocalCommand(parsed.command)
            is CliLocalParseResult.Invalid -> {
                renderParseError(parsed.error)
                true
            }
            CliLocalParseResult.NotLocal -> false
        }
    }

    private fun showHelp() {
        messages.helpCommonLines.forEach(::output)
        (if (isLocalSession) messages.helpLocalLines else messages.helpRepeaterLines).forEach(::output)
    }

    private suspend fun handleLogin(args: String) {
        val bridge = remote
        if (bridge == null || activeRemote != null) {
            output(messages.remoteLoginHint)
            return
        }
        val tokens = args.split(WHITESPACE).filter { it.isNotEmpty() }
        val forget = tokens.any { it == "-f" || it == "--forget" }
        val nodeName = tokens.filterNot { it == "-f" || it == "--forget" }.joinToString(" ")
        if (nodeName.isEmpty()) {
            appendOutput(messages.loginUsage, CLIOutputType.ERROR)
            return
        }
        val owner = claimIfIdle()
        try {
            val contacts = fetchContacts()
            if (contacts == null) {
                appendOutput(messages.notConnected, CLIOutputType.ERROR)
                return
            }
            val contact = contacts.firstOrNull {
                it.name.equals(nodeName, ignoreCase = true) &&
                    (it.contactType == ContactType.REPEATER || it.contactType == ContactType.ROOM)
            }
            if (contact == null) {
                appendOutput("${messages.nodeNotFound} $nodeName", CLIOutputType.ERROR)
                return
            }
            if (forget) bridge.deletePassword(contact.publicKey)
            val stored = bridge.retrievePassword(contact.publicKey)
            if (stored != null) {
                completeLogin(contact, stored)
            } else {
                pendingLoginContact = contact
                output(messages.passwordRequired)
            }
        } finally {
            if (owner != null) clearWaitingIfCurrent(owner)
        }
    }

    private suspend fun handleLogout() {
        val session = activeRemote ?: run {
            appendOutput(messages.notLoggedIn, CLIOutputType.ERROR)
            return
        }
        val owner = claimIfIdle()
        try {
            suspendRunCatchingException { remote?.logout(session.id) }
            remoteSessions.removeAll { it.id == session.id }
            activeRemote = null
            appendOutput(messages.logoutSuccess, CLIOutputType.SUCCESS)
        } finally {
            if (owner != null) clearWaitingIfCurrent(owner)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun passthroughRemote(session: RemoteCliSession, command: String) {
        val bridge = remote ?: return
        val owner = claimIfIdle()
        try {
            val noReply = classifyRemoteCliNoReply(command)
            if (noReply != null) {
                val response = try {
                    bridge.sendRawCommand(session.id, command, RemoteOperationTimeoutPolicy.FIRE_AND_FORGET_CLI)
                } catch (_: RemoteNodeError.Timeout) {
                    ""
                }
                when {
                    response.isNotEmpty() -> output(response)
                    noReply == RemoteCliNoReplyKind.REBOOT -> appendOutput(messages.rebootSent, CLIOutputType.SUCCESS)
                    else -> appendOutput(messages.powerOffSent, CLIOutputType.SUCCESS)
                }
                return
            }
            output(bridge.sendRawCommand(session.id, command))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RemoteNodeError.Timeout) {
            appendOutput(messages.commandTimeout, CLIOutputType.ERROR)
        } catch (error: Exception) {
            appendOutput(error.message ?: messages.timeout, CLIOutputType.ERROR)
        } finally {
            if (owner != null) clearWaitingIfCurrent(owner)
        }
    }

    private suspend fun listNodes() {
        val owner = claimIfIdle()
        try {
            val contacts = fetchContacts() ?: run {
                appendOutput(messages.notConnected, CLIOutputType.ERROR)
                return
            }
            val nodes = contacts
                .filter { it.contactType == ContactType.REPEATER || it.contactType == ContactType.ROOM }
                .sortedWith(
                    compareBy<ContactDto> { it.contactType != ContactType.REPEATER }.thenBy { it.name.lowercase() },
                )
            if (nodes.isEmpty()) {
                output(messages.noNodes)
                return
            }
            output(messages.nodesHeader(nodes.size))
            for (node in nodes) {
                val kind = if (node.contactType == ContactType.REPEATER) messages.kindRepeater else messages.kindRoom
                val route = when {
                    node.isFloodRouted -> messages.routeFlood
                    node.pathHopCount == 0 -> messages.routeDirect
                    else -> messages.routeHops(node.pathHopCount)
                }
                output("  ${node.name.padEnd(NAME_PAD)} ${kind.padEnd(KIND_PAD)}$route")
            }
        } finally {
            if (owner != null) clearWaitingIfCurrent(owner)
        }
    }

    private suspend fun listChannels() {
        val owner = claimIfIdle()
        try {
            val channels = fetchChannels() ?: run {
                appendOutput(messages.notConnected, CLIOutputType.ERROR)
                return
            }
            if (channels.isEmpty()) {
                output(messages.noChannels)
                return
            }
            val sorted = channels.sortedWith(
                compareBy<ChannelDto> { it.slotIndex ?: Int.MAX_VALUE }.thenBy { it.name.lowercase() },
            )
            output(messages.channelsHeader(sorted.size))
            for (channel in sorted) {
                val name = channel.name.ifEmpty { "(${messages.channelEmpty})" }
                val slotLabel = channel.slotIndex?.toString() ?: "-"
                output("  [$slotLabel] $name")
            }
        } finally {
            if (owner != null) clearWaitingIfCurrent(owner)
        }
    }

    private fun handleSession(args: String) {
        val token = args.trim()
        val number = parseSessionNumber(token)
        when {
            token.isEmpty() || token.equals("list", ignoreCase = true) -> {
                output(messages.sessionListHeader)
                val localMark = if (activeRemote == null) "*" else " "
                output("  $localMark $LOCAL_SESSION_NUMBER. $deviceName (${messages.sessionLocal})")
                remoteSessions.forEachIndexed { index, session ->
                    val mark = if (activeRemote?.id == session.id) "*" else " "
                    output("  $mark ${index + FIRST_REMOTE_SESSION_NUMBER}. @${session.name}")
                }
            }
            token.equals("local", ignoreCase = true) || number == LOCAL_SESSION_NUMBER -> {
                activeRemote = null
                appendOutput("${messages.sessionSwitched} $deviceName", CLIOutputType.SUCCESS)
            }
            else -> {
                val match = when {
                    number == null -> remoteSessions.firstOrNull { it.name.equals(token, ignoreCase = true) }
                    number in FIRST_REMOTE_SESSION_NUMBER until (FIRST_REMOTE_SESSION_NUMBER + remoteSessions.size) ->
                        remoteSessions[(number - FIRST_REMOTE_SESSION_NUMBER).toInt()]
                    else -> null
                }
                if (match != null) {
                    activeRemote = match
                    appendOutput("${messages.sessionSwitched} @${match.name}", CLIOutputType.SUCCESS)
                } else {
                    appendOutput("${messages.sessionNotFound} $token", CLIOutputType.ERROR)
                }
            }
        }
    }

    private fun parseSessionNumber(token: String): Long? {
        val digits = if (token.startsWith('+') || token.startsWith('-')) token.drop(1) else token
        return if (digits.isNotEmpty() && digits.all { it in '0'..'9' }) token.toLongOrNull() else null
    }

    companion object {
        private const val MAX_OUTPUT = 1000
        private const val MAX_HISTORY = 100
        private const val NAME_PAD = 20
        private const val KIND_PAD = 10
        private const val LOCAL_SESSION_NUMBER = 1L
        private const val FIRST_REMOTE_SESSION_NUMBER = 2L
        private val WHITESPACE = Regex("\\s+")
    }
}
