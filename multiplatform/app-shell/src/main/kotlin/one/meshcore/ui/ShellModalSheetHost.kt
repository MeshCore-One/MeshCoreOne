package one.meshcore.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.meshcore.channel.ChannelService
import one.meshcore.channel.ui.ChannelFlowProviders
import one.meshcore.channel.ui.JoinChannelLinkSheet
import one.meshcore.channel.ui.JoinHashtagFromMessageSheet
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.contact.ui.ContactQrShareSheet
import one.meshcore.contact.ui.QrCodeEncoder
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.navigation.SendAdvertShortcutOutcome
import one.meshcore.navigation.SendMessageShortcutDialog
import one.meshcore.navigation.SendMessageShortcutOutcome
import one.meshcore.navigation.ShellDialogRoute
import one.meshcore.navigation.ShellSheetRoute
import one.meshcore.navigation.navigateToChannel
import one.meshcore.navigation.navigateToContactDetail
import one.meshcore.navigation.pushModal
import one.meshcore.navigation.sendMessageShortcutDialog
import one.meshcore.settings.PersistentLogger

private const val MODAL_SHEET_MAX_HEIGHT = 0.92f
private val MODAL_TITLE_HORIZONTAL = 20.dp
private val MODAL_TITLE_BOTTOM = 8.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShellSheetContent(route: ShellSheetRoute, viewModel: AppRootViewModel, popOne: () -> Unit) {
    val uiBridge = LocalActivityUiHost.current
    val coordinator = viewModel.coordinator
    val sheetDismiss = LocalAnimatedSheetDismiss.current
    val dismiss: () -> Unit = { sheetDismiss?.dismiss() ?: popOne() }
    val sheetScope = rememberCoroutineScope()
    val channelProviders = remember(viewModel, uiBridge, sheetScope) {
        rememberShellChannelFlowProviders(
            channelService = { viewModel.activeSession?.services?.channelService },
            radioId = { viewModel.activePartition?.currentRadioId() },
            maxChannels = { viewModel.runtimeChannels?.maxChannelsCap?.value },
            uiBridge = uiBridge,
            scope = sheetScope,
        )
    }
    when (route) {
        ShellSheetRoute.ShareMyContact -> Box(Modifier.fillMaxWidth()) {
            ShareMyContactSheet(viewModel, onDone = dismiss)
        }

        is ShellSheetRoute.ShareContact -> Box(Modifier.fillMaxWidth()) {
            ContactQrShareSheet(
                contactName = route.contact.displayName,
                publicKey = route.contact.publicKey,
                contactType = route.contact.contactType,
                onDone = dismiss,
                encode = QrCodeEncoder,
                onCopy = uiBridge::copyToClipboard,
                onShare = { text, subject -> uiBridge.shareText(text, subject) },
            )
        }

        is ShellSheetRoute.ConfirmAddContact -> Box(Modifier.fillMaxWidth()) {
            ConfirmAddContactSheet(
                contact = route.contact,
                viewModel = viewModel,
                onDone = dismiss,
                onAdded = { contactId ->
                    dismiss()
                    if (contactId != null) coordinator.navigateToContactDetail(Uuid.normalized(contactId))
                },
            )
        }

        is ShellSheetRoute.JoinChannelLink -> Column(Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(R.string.chats_join_from_message_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(
                    horizontal = MODAL_TITLE_HORIZONTAL,
                    vertical = MODAL_TITLE_BOTTOM,
                ),
            )
            JoinChannelLinkSheet(
                channel = route.channel,
                providers = channelProviders,
                onDismiss = dismiss,
                onJoined = { channel ->
                    dismiss()
                    coordinator.navigateToChannel(channel.id)
                },
            )
        }

        is ShellSheetRoute.MentionPicker -> Box(Modifier.fillMaxWidth().fillMaxHeight(MODAL_SHEET_MAX_HEIGHT)) {
            MentionPickerSheetHost(
                sheet = route,
                viewModel = viewModel,
                onDismiss = dismiss,
                onOpenContact = { contactId ->
                    viewModel.coordinator.navigateToContactDetail(Uuid.normalized(contactId))
                    dismiss()
                },
            )
        }

        is ShellSheetRoute.JoinHashtagFromMessage -> Column(Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(R.string.chats_join_from_message_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(
                    horizontal = MODAL_TITLE_HORIZONTAL,
                    vertical = MODAL_TITLE_BOTTOM,
                ),
            )
            JoinHashtagFromMessageSheet(
                rawChannelName = route.rawChannelName,
                providers = channelProviders,
                onDismiss = dismiss,
                onJoined = { channel ->
                    dismiss()
                    coordinator.navigateToChannel(channel.id)
                },
            )
        }

        ShellSheetRoute.ConnectRadio -> Box(Modifier.fillMaxWidth().fillMaxHeight(MODAL_SHEET_MAX_HEIGHT)) {
            ConnectRadioSheet(viewModel = viewModel, onDismiss = dismiss)
        }

        is ShellSheetRoute.ShareTextPicker -> Box(Modifier.fillMaxWidth().fillMaxHeight(MODAL_SHEET_MAX_HEIGHT)) {
            ShareTextPickerSheet(
                sharedText = route.text,
                viewModel = viewModel,
                onDismiss = dismiss,
            )
        }
    }
}

@Composable
internal fun ShellDialogContent(route: ShellDialogRoute, viewModel: AppRootViewModel, popOne: () -> Unit) {
    val scope = rememberCoroutineScope()
    when (route) {
        is ShellDialogRoute.SendMessageConfirm -> {
            val request = route.request
            var resolvedRecipient by remember(request) { mutableStateOf(request.targetId) }
            var submitting by remember(request) { mutableStateOf(false) }
            LaunchedEffect(request) {
                resolvedRecipient = resolveSendMessageRecipientName(request, viewModel)
            }
            val confirmHeader = stringResource(R.string.tools_intent_send_confirm, resolvedRecipient)
            AlertDialogCard(
                title = stringResource(R.string.tools_intent_send_title),
                message = formatSendMessageConfirmBody(confirmHeader, request.text),
                confirmLabel = stringResource(R.string.tools_intent_send_short_title),
                dismissLabel = stringResource(R.string.localizable_common_cancel),
                confirmEnabled = !submitting,
                onConfirm = {
                    if (submitting) return@AlertDialogCard
                    submitting = true
                    scope.launch {
                        val outcome = viewModel.radioActionsPort?.enqueueSendMessage(request)
                            ?: SendMessageShortcutOutcome.MustForeground
                        popOne()
                        val dialog = sendMessageShortcutDialog(outcome)
                        if (dialog != SendMessageShortcutDialog.None) {
                            viewModel.coordinator.pushModal(ShellDialogRoute.SendMessageResult(dialog))
                        }
                    }
                },
                onDismiss = popOne,
            )
        }

        is ShellDialogRoute.SendMessageResult -> {
            val errorText = when (route.dialog) {
                SendMessageShortcutDialog.TooLong ->
                    stringResource(R.string.localizable_error_intent_message_too_long)
                SendMessageShortcutDialog.InvalidRecipient ->
                    stringResource(R.string.localizable_error_intent_invalid_recipient)
                SendMessageShortcutDialog.NotConnected ->
                    stringResource(R.string.localizable_error_intent_not_connected)
                SendMessageShortcutDialog.None -> ""
            }
            AlertDialogCard(
                title = stringResource(R.string.tools_intent_send_title),
                message = errorText,
                confirmLabel = stringResource(R.string.chats_common_ok),
                onConfirm = popOne,
            )
        }

        is ShellDialogRoute.SendAdvertConfirm -> {
            val request = route.request
            var submitting by remember(request) { mutableStateOf(false) }
            val reach = stringResource(
                if (request.flood) {
                    R.string.tools_intent_advert_reach_flood
                } else {
                    R.string.tools_intent_advert_reach_zero_hop
                },
            )
            AlertDialogCard(
                title = stringResource(R.string.tools_intent_advert_title),
                message = stringResource(R.string.android_tools_intent_advert_confirm, reach),
                confirmLabel = stringResource(R.string.tools_intent_advert_short_title),
                dismissLabel = stringResource(R.string.localizable_common_cancel),
                confirmEnabled = !submitting,
                onConfirm = {
                    if (submitting) return@AlertDialogCard
                    submitting = true
                    scope.launch {
                        val outcome = viewModel.radioActionsPort?.sendAdvertShortcut(request.flood)
                            ?: SendAdvertShortcutOutcome.NotConnected
                        popOne()
                        if (outcome != SendAdvertShortcutOutcome.Sent) {
                            viewModel.coordinator.pushModal(ShellDialogRoute.SendAdvertResult(outcome))
                        }
                    }
                },
                onDismiss = popOne,
            )
        }

        is ShellDialogRoute.SendAdvertResult -> {
            val errorText = when (route.outcome) {
                SendAdvertShortcutOutcome.NotConnected ->
                    stringResource(R.string.localizable_error_intent_not_connected)
                SendAdvertShortcutOutcome.Failed ->
                    stringResource(R.string.localizable_error_advertisement_send_failed)
                SendAdvertShortcutOutcome.Sent -> ""
            }
            AlertDialogCard(
                title = stringResource(R.string.tools_intent_advert_title),
                message = errorText,
                confirmLabel = stringResource(R.string.chats_common_ok),
                onConfirm = popOne,
            )
        }
    }
}

internal fun rememberShellChannelFlowProviders(
    channelService: () -> ChannelService?,
    radioId: () -> Uuid?,
    maxChannels: () -> Int?,
    uiBridge: ActivityUiHost,
    scope: CoroutineScope,
): ChannelFlowProviders = ChannelFlowProviders(
    channelService = channelService,
    radioId = radioId,
    maxChannels = maxChannels,
    encode = QrCodeEncoder,
    scanner = uiBridge.channelScanner ?: { _, _, _ -> },
    onCopy = { uiBridge.copyToClipboard(it, isSensitive = true) },
    onOpenSettings = uiBridge::openAppSettings,
    onScanHaptic = uiBridge::scanHaptic,
    floodPersistLogger = PersistentLogger(scope, category = "ChannelJoinFloodScopeApplier"),
)
