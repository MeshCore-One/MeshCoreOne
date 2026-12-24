package one.meshcore.tools.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.cli.ui.CliTerminalActions
import one.meshcore.cli.ui.CliTerminalPane
import one.meshcore.cli.ui.cliCursorAtEnd
import one.meshcore.cli.ui.rewrittenCliField
import one.meshcore.contact.ui.hopCountPhrase
import one.meshcore.core.resources.R
import one.meshcore.tools.ToolsCliLocalBridge
import one.meshcore.tools.ToolsCliMessages
import one.meshcore.tools.ToolsCliRemoteBridge
import one.meshcore.tools.ToolsCliSession
import one.meshcore.tools.ToolsCliTerminalHost
import one.meshcore.tools.ToolsCliTerminalKey
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.rememberMeshBridgeErrorText

@Composable
fun rememberToolsCliMessages(): ToolsCliMessages {
    val welcomeLine1 = stringResource(R.string.tools_cli_welcome_line1)
    val welcomeConnectedTemplate = stringResource(R.string.tools_cli_welcome_connected)
    val welcomeHint = stringResource(R.string.tools_cli_welcome_hint)
    val promptSuffix = stringResource(R.string.tools_cli_prompt_suffix)
    val unknownCommand = stringResource(R.string.tools_cli_unknown_command)
    val notConnected = stringResource(R.string.tools_cli_not_connected)
    val disconnected = stringResource(R.string.tools_cli_disconnected)
    val nodesHeaderTemplate = stringResource(R.string.tools_cli_nodes_header)
    val channelsHeaderTemplate = stringResource(R.string.tools_cli_channels_header)
    val noNodes = stringResource(R.string.tools_cli_no_nodes)
    val noChannels = stringResource(R.string.tools_cli_no_channels)
    val channelEmpty = stringResource(R.string.tools_cli_channel_empty)
    val kindRepeater = stringResource(R.string.contacts_node_kind_repeater)
    val kindRoom = stringResource(R.string.contacts_node_kind_room)
    val routeFlood = stringResource(R.string.contacts_route_flood)
    val routeDirect = stringResource(R.string.contacts_route_direct)
    val hopsSingular = stringResource(R.string.contacts_path_discovery_hops_singular)
    val hopsTemplate = stringResource(R.string.contacts_route_hops)
    val helpCommon = listOf(
        stringResource(R.string.tools_cli_help_header),
        stringResource(R.string.tools_cli_help_login),
        stringResource(R.string.tools_cli_help_logout),
        stringResource(R.string.tools_cli_help_session_list),
        stringResource(R.string.tools_cli_help_session_local),
        stringResource(R.string.tools_cli_help_session_name),
        stringResource(R.string.tools_cli_help_session_shortcut),
        stringResource(R.string.tools_cli_help_clear),
        stringResource(R.string.tools_cli_help_help),
    )
    val helpLocal = listOf(
        stringResource(R.string.tools_cli_help_nodes),
        stringResource(R.string.tools_cli_help_channels),
        "",
        stringResource(R.string.tools_cli_help_local_header),
        stringResource(R.string.tools_cli_help_local_list1),
        stringResource(R.string.tools_cli_help_local_list2),
        stringResource(R.string.tools_cli_help_local_list3),
        stringResource(R.string.tools_cli_help_local_list4),
        stringResource(R.string.tools_cli_help_local_list5),
    )
    val helpRepeater = listOf(
        "",
        stringResource(R.string.tools_cli_help_repeater_header),
        stringResource(R.string.tools_cli_help_repeater_list1),
        stringResource(R.string.tools_cli_help_repeater_list2),
        stringResource(R.string.tools_cli_help_repeater_list3),
        stringResource(R.string.tools_cli_help_repeater_list4),
    )
    val sessionListHeader = stringResource(R.string.tools_cli_session_list_header)
    val sessionLocal = stringResource(R.string.tools_cli_session_local)
    val sessionSwitched = stringResource(R.string.tools_cli_session_switched)
    val remoteLoginHint = stringResource(R.string.tools_cli_login_from_local_only)
    val loginUsage = stringResource(R.string.tools_cli_login_usage)
    val nodeNotFound = stringResource(R.string.tools_cli_node_not_found)
    val passwordRequired = stringResource(R.string.tools_cli_password_required)
    val passwordPrompt = stringResource(R.string.tools_cli_password_prompt)
    val loggingInTemplate = stringResource(R.string.tools_cli_logging_in)
    val loginSuccess = stringResource(R.string.tools_cli_login_success)
    val loginFailed = stringResource(R.string.tools_cli_login_failed)
    val loginFailedAuth = stringResource(R.string.tools_cli_login_failed_auth)
    val logoutSuccess = stringResource(R.string.tools_cli_logout_success)
    val notLoggedIn = stringResource(R.string.tools_cli_not_logged_in)
    val sessionNotFound = stringResource(R.string.tools_cli_session_not_found)
    val timeout = stringResource(R.string.tools_cli_timeout)
    val deviceErrorText = rememberMeshBridgeErrorText()
    val commandTimeout = stringResource(R.string.tools_cli_command_timeout)
    val rebootSent = stringResource(R.string.tools_cli_reboot_sent)
    val powerOffSent = stringResource(R.string.tools_cli_power_off_sent)
    val cancelled = stringResource(R.string.tools_cli_cancelled)
    val usageGet = stringResource(R.string.tools_cli_usage_get)
    val usageSet = stringResource(R.string.tools_cli_usage_set)
    val usageSetRadio = stringResource(R.string.tools_cli_usage_set_radio)
    val invalidValue = stringResource(R.string.tools_cli_invalid_value)
    val invalidCustomVarToken = stringResource(R.string.tools_cli_invalid_custom_var_token)
    val confirmPromptTemplate = stringResource(R.string.tools_cli_confirm_prompt)
    val resolvedStrings = listOf(
        welcomeLine1,
        welcomeConnectedTemplate,
        welcomeHint,
        promptSuffix,
        unknownCommand,
        notConnected,
        disconnected,
        nodesHeaderTemplate,
        channelsHeaderTemplate,
        noNodes,
        noChannels,
        channelEmpty,
        kindRepeater,
        kindRoom,
        routeFlood,
        routeDirect,
        hopsSingular,
        hopsTemplate,
        sessionListHeader,
        sessionLocal,
        sessionSwitched,
        remoteLoginHint,
        loginUsage,
        nodeNotFound,
        passwordRequired,
        passwordPrompt,
        loggingInTemplate,
        loginSuccess,
        loginFailed,
        loginFailedAuth,
        logoutSuccess,
        notLoggedIn,
        sessionNotFound,
        timeout,
        commandTimeout,
        rebootSent,
        powerOffSent,
        cancelled,
        usageGet,
        usageSet,
        usageSetRadio,
        invalidValue,
        invalidCustomVarToken,
        confirmPromptTemplate,
    )
    return remember(resolvedStrings, helpCommon, helpLocal, helpRepeater, deviceErrorText) {
        ToolsCliMessages(
            welcomeLine1 = welcomeLine1,
            welcomeConnected = { name -> formatTemplate(welcomeConnectedTemplate, listOf(name)) },
            welcomeHint = welcomeHint,
            promptSuffix = promptSuffix,
            unknownCommand = unknownCommand,
            notConnected = notConnected,
            disconnected = disconnected,
            nodesHeader = { count -> formatTemplate(nodesHeaderTemplate, listOf(count)) },
            channelsHeader = { count -> formatTemplate(channelsHeaderTemplate, listOf(count)) },
            noNodes = noNodes,
            noChannels = noChannels,
            channelEmpty = channelEmpty,
            kindRepeater = kindRepeater,
            kindRoom = kindRoom,
            routeFlood = routeFlood,
            routeDirect = routeDirect,
            routeHops = { hops -> hopCountPhrase(hops, hopsSingular, hopsTemplate) },
            helpCommonLines = helpCommon,
            helpLocalLines = helpLocal,
            helpRepeaterLines = helpRepeater,
            sessionListHeader = sessionListHeader,
            sessionLocal = sessionLocal,
            sessionSwitched = sessionSwitched,
            remoteLoginHint = remoteLoginHint,
            loginUsage = loginUsage,
            nodeNotFound = nodeNotFound,
            passwordRequired = passwordRequired,
            passwordPrompt = passwordPrompt,
            loggingIn = { seconds -> formatTemplate(loggingInTemplate, listOf(seconds)) },
            loginSuccess = loginSuccess,
            loginFailed = loginFailed,
            loginFailedAuth = loginFailedAuth,
            logoutSuccess = logoutSuccess,
            notLoggedIn = notLoggedIn,
            sessionNotFound = sessionNotFound,
            timeout = timeout,
            deviceErrorText = deviceErrorText,
            commandTimeout = commandTimeout,
            rebootSent = rebootSent,
            powerOffSent = powerOffSent,
            cancelled = cancelled,
            usageGet = usageGet,
            usageSet = usageSet,
            usageSetRadio = usageSetRadio,
            invalidValue = invalidValue,
            invalidCustomVarToken = invalidCustomVarToken,
            confirmPrompt = { displayName -> formatTemplate(confirmPromptTemplate, listOf(displayName)) },
        )
    }
}

@Composable
fun ToolsCliScreen(
    deviceName: String,
    fetchContacts: suspend () -> List<ContactDto>?,
    fetchChannels: suspend () -> List<ChannelDto>?,
    modifier: Modifier = Modifier,
    remote: ToolsCliRemoteBridge? = null,
    local: ToolsCliLocalBridge? = null,
    claimInitialKeyboardFocus: () -> Boolean = { true },
    terminalHost: ToolsCliTerminalHost = remember { ToolsCliTerminalHost() },
) {
    val messages = rememberToolsCliMessages()
    val defaultDevice = stringResource(R.string.tools_cli_default_device)
    val name = deviceName.ifBlank { defaultDevice }
    val viewModel = remember(terminalHost, deviceName, remote, local) {
        terminalHost.terminal(ToolsCliTerminalKey(deviceName, remote, local)) { retainedScope ->
            ToolsCliViewModel(
                scope = retainedScope,
                deviceName = name,
                messages = messages,
                fetchContacts = fetchContacts,
                fetchChannels = fetchChannels,
                options = ToolsCliSession.Options(remote = remote, local = local),
            )
        }
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val autoFocusOnMount = remember(viewModel) { claimInitialKeyboardFocus() }
    var input by remember { mutableStateOf(TextFieldValue()) }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(viewModel) { viewModel.refreshCompletionCatalog() }
    LaunchedEffect(viewModel, name, messages) { viewModel.refreshLocalizedCopy(name, messages) }

    LaunchedEffect(state.currentInput) {
        rewrittenCliField(state.currentInput, input.text)?.let { input = it }
    }

    CliTerminalPane(
        autoFocusOnMount = autoFocusOnMount,
        outputLines = state.outputLines,
        promptText = state.promptText,
        ghostText = state.ghostText,
        tabSuggestions = state.tabSuggestions,
        tabSelectionIndex = state.tabSelectionIndex,
        isWaitingForResponse = state.isWaitingForResponse,
        input = input,
        onInputChange = {
            input = it
            viewModel.setInput(it.text)
            viewModel.updateGhostText(
                cursorAtEnd = cliCursorAtEnd(it.selection.collapsed, it.selection.start, it.text.length),
            )
        },
        actions = CliTerminalActions(
            onSubmit = { viewModel.submit() },
            onTab = { viewModel.tabComplete() },
            onHistoryUp = { viewModel.historyUp() },
            onHistoryDown = { viewModel.historyDown() },
            onAcceptGhost = { viewModel.acceptGhostText() },
            onUpdateGhostText = { viewModel.updateGhostText(cursorAtEnd = it) },
            onSetInput = { viewModel.setInput(it) },
            onCancel = { viewModel.cancelCurrentCommand() },
            onClear = { viewModel.clear() },
            onCopyBlock = { viewModel.getResponseBlock(it) },
            onApplySuggestion = { viewModel.applySuggestionAt(it) },
            onSessions = { viewModel.sessions() },
            onPreviewKey = { event ->
                handleToolsCliExtraKey(event, state, viewModel, onDismissKeyboard = { keyboard?.hide() })
            },
        ),
        modifier = modifier,
    )
}

private fun handleToolsCliExtraKey(
    event: KeyEvent,
    state: ToolsCliState,
    viewModel: ToolsCliViewModel,
    onDismissKeyboard: () -> Unit,
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    if (event.key == Key.K && (event.isMetaPressed || event.isCtrlPressed)) {
        viewModel.clear()
        return true
    }
    if (event.key != Key.Escape) return false
    when (cliEscapeAction(state)) {
        CliEscapeAction.CLEAR_TAB -> viewModel.clearTabState()
        CliEscapeAction.CANCEL -> viewModel.cancelCurrentCommand()
        CliEscapeAction.DISMISS -> onDismissKeyboard()
    }
    return true
}
