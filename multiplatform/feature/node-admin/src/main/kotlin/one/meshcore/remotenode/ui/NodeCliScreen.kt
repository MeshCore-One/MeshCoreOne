package one.meshcore.remotenode.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.cli.ui.CliTerminalActions
import one.meshcore.cli.ui.CliTerminalPane
import one.meshcore.cli.ui.cliCursorAtEnd
import one.meshcore.cli.ui.rewrittenCliField
import one.meshcore.core.resources.R
import one.meshcore.remotenode.NodeCliMessages
import one.meshcore.ui.formatTemplate

@Composable
fun rememberNodeCliMessages(): NodeCliMessages {
    val bannerConnectedTemplate = stringResource(R.string.remotenodes_remote_nodes_node_cli_banner_connected)
    val bannerHint = stringResource(R.string.remotenodes_remote_nodes_node_cli_banner_hint)
    val cancelled = stringResource(R.string.remotenodes_remote_nodes_node_cli_cancelled)
    val rebootSent = stringResource(R.string.remotenodes_remote_nodes_node_cli_reboot_sent)
    val powerOffSent = stringResource(R.string.remotenodes_remote_nodes_node_cli_power_off_sent)
    val promptSuffix = stringResource(R.string.tools_cli_prompt_suffix)
    val help = listOf(
        stringResource(R.string.remotenodes_remote_nodes_node_cli_help_header),
        stringResource(R.string.remotenodes_remote_nodes_node_cli_help_help),
        stringResource(R.string.remotenodes_remote_nodes_node_cli_help_clear),
        stringResource(R.string.remotenodes_remote_nodes_node_cli_help_clear_stats),
        stringResource(R.string.remotenodes_remote_nodes_node_cli_help_reboot),
        stringResource(R.string.remotenodes_remote_nodes_node_cli_help_passthrough),
    )
    return remember(bannerConnectedTemplate, bannerHint, cancelled, rebootSent, powerOffSent, promptSuffix, help) {
        NodeCliMessages(
            bannerConnected = { name -> formatTemplate(bannerConnectedTemplate, listOf(name)) },
            bannerHint = bannerHint,
            cancelled = cancelled,
            rebootSent = rebootSent,
            powerOffSent = powerOffSent,
            promptSuffix = promptSuffix,
            help = help,
        )
    }
}

fun resolveNodeCliMessages(context: Context): NodeCliMessages {
    val bannerConnectedTemplate = context.getString(R.string.remotenodes_remote_nodes_node_cli_banner_connected)
    return NodeCliMessages(
        bannerConnected = { name -> formatTemplate(bannerConnectedTemplate, listOf(name)) },
        bannerHint = context.getString(R.string.remotenodes_remote_nodes_node_cli_banner_hint),
        cancelled = context.getString(R.string.remotenodes_remote_nodes_node_cli_cancelled),
        rebootSent = context.getString(R.string.remotenodes_remote_nodes_node_cli_reboot_sent),
        powerOffSent = context.getString(R.string.remotenodes_remote_nodes_node_cli_power_off_sent),
        promptSuffix = context.getString(R.string.tools_cli_prompt_suffix),
        help = listOf(
            context.getString(R.string.remotenodes_remote_nodes_node_cli_help_header),
            context.getString(R.string.remotenodes_remote_nodes_node_cli_help_help),
            context.getString(R.string.remotenodes_remote_nodes_node_cli_help_clear),
            context.getString(R.string.remotenodes_remote_nodes_node_cli_help_clear_stats),
            context.getString(R.string.remotenodes_remote_nodes_node_cli_help_reboot),
            context.getString(R.string.remotenodes_remote_nodes_node_cli_help_passthrough),
        ),
    )
}

@Composable
fun NodeCliScreen(viewModel: NodeCliViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var input by remember { mutableStateOf(TextFieldValue()) }

    LaunchedEffect(state.currentInput) {
        rewrittenCliField(state.currentInput, input.text)?.let { input = it }
    }

    CliTerminalPane(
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
        ),
        modifier = modifier,
        showSessionsButton = false,
    )
}
