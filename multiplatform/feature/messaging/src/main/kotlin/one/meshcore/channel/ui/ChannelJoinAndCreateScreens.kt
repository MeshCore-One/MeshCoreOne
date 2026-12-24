package one.meshcore.channel.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import one.meshcore.backup.ChannelDto
import one.meshcore.channel.ChannelJoinPhase
import one.meshcore.contact.ui.QrImage
import one.meshcore.contact.ui.ScannerUnavailable
import one.meshcore.core.resources.R
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.MeshCoreDeepLink
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.ButtonIconLabel
import one.meshcore.ui.ButtonProgressIndicator
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.FormErrorRow
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubSelectableValueRow
import one.meshcore.ui.PreferenceHubTopPadding
import one.meshcore.ui.PreferenceHubValueRow
import one.meshcore.ui.ScanPermissionDenied
import one.meshcore.ui.ScanQrOverlayCaption
import one.meshcore.ui.ScanQrViewfinderFrame
import one.meshcore.ui.ScopedSecureWindowEffect
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubFormScroll
import one.meshcore.ui.preferenceHubInset
import one.meshcore.ui.rememberAppHaptics

@Composable
fun JoinPrivateChannelScreen(
    providers: ChannelFlowProviders,
    availableSlots: List<Int>,
    onBack: () -> Unit,
    onJoined: (ChannelDto?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val host = rememberChannelFlowHostViewModel(providers, availableSlots)
    val commitScope = host.childCommitScope()
    val controller = host.joinPrivateController(providers, availableSlots)
    val state by controller.state.collectAsStateWithLifecycle()

    ScopedSecureWindowEffect()
    ChannelFlowScaffold(stringResource(R.string.chats_join_private_title), onBack, modifier) { padding ->
        Column(
            modifier = Modifier.preferenceHubInset(padding),
            verticalArrangement = Arrangement.spacedBy(PreferenceHubSectionGap),
        ) {
            Column(
                modifier = preferenceHubFormScroll(),
                verticalArrangement = Arrangement.spacedBy(PreferenceHubSectionGap),
            ) {
                PreferenceHubCard(title = stringResource(R.string.chats_create_private_section_details)) {
                    Column(
                        modifier = Modifier.padding(PreferenceHubCardPadding),
                        verticalArrangement = Arrangement.spacedBy(PreferenceHubCardPadding),
                    ) {
                        AppOutlinedTextField(
                            value = state.name,
                            onValueChange = controller::setName,
                            label = { Text(stringResource(R.string.chats_create_private_channel_name)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        AppOutlinedTextField(
                            value = state.secretHex,
                            onValueChange = controller::setSecretHex,
                            label = { Text(stringResource(R.string.chats_join_private_secret_key_placeholder)) },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                if (state.footerIsError) {
                    FormErrorRow(
                        stringResource(R.string.chats_join_private_error_invalid_secret),
                        Modifier.padding(horizontal = PreferenceHubHorizontalPadding),
                    )
                } else {
                    PreferenceHubFooter(stringResource(R.string.chats_join_private_footer))
                }
                state.error?.let {
                    FormErrorRow(it.message(), Modifier.padding(horizontal = PreferenceHubHorizontalPadding))
                }
            }
            Button(
                onClick = { commitScope.launch { controller.join(onJoined) } },
                enabled = state.canJoin,
                modifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubHorizontalPadding),
            ) {
                if (state.isJoining) Spinner() else Text(stringResource(R.string.chats_join_private_join_button))
            }
        }
    }
}

@Composable
fun JoinPublicChannelScreen(
    providers: ChannelFlowProviders,
    onBack: () -> Unit,
    onJoined: (ChannelDto?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val host = rememberChannelFlowHostViewModel(providers)
    val commitScope = host.childCommitScope()
    val controller = host.joinPublicController(providers)
    val state by controller.state.collectAsStateWithLifecycle()

    ChannelFlowScaffold(stringResource(R.string.chats_join_public_title), onBack, modifier) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    painter = painterResource(AppIcons.Public),
                    contentDescription = null,
                    modifier = Modifier.size(JOIN_PUBLIC_GLOBE_DP.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    stringResource(R.string.chats_join_public_channel_name),
                    style = MaterialTheme.typography.titleLarge,
                )
                CenteredCaption(stringResource(R.string.chats_join_public_description))
                state.error?.let { FormErrorRow(it.message()) }
            }
            Button(
                onClick = { commitScope.launch { controller.join(onJoined) } },
                enabled = !state.isJoining,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (state.isJoining) {
                    Spinner()
                    Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                }
                Text(stringResource(R.string.chats_join_public_add_button))
            }
        }
    }
}

@Composable
fun JoinHashtagChannelScreen(
    providers: ChannelFlowProviders,
    availableSlots: List<Int>,
    onBack: () -> Unit,
    onJoined: (ChannelDto?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val host = rememberChannelFlowHostViewModel(providers, availableSlots)
    val commitScope = host.childCommitScope()
    val controller = host.joinHashtagController(providers, availableSlots)
    val state by controller.state.collectAsStateWithLifecycle()
    val channelService = providers.channelService()
    val radioId = providers.radioId()
    LaunchedEffect(controller, channelService, radioId) { controller.loadExisting() }

    ChannelFlowScaffold(stringResource(R.string.chats_join_hashtag_title), onBack, modifier) { padding ->
        Column(
            modifier = Modifier.preferenceHubInset(padding),
            verticalArrangement = Arrangement.spacedBy(PreferenceHubSectionGap),
        ) {
            Column(
                modifier = preferenceHubFormScroll(),
                verticalArrangement = Arrangement.spacedBy(PreferenceHubSectionGap),
            ) {
                PreferenceHubCard(title = stringResource(R.string.chats_join_hashtag_section_header)) {
                    AppOutlinedTextField(
                        value = state.name,
                        onValueChange = controller::setName,
                        label = { Text(stringResource(R.string.chats_join_hashtag_placeholder)) },
                        leadingIcon = {
                            Text(
                                "#",
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(PreferenceHubCardPadding),
                    )
                }
                PreferenceHubFooter(stringResource(R.string.chats_join_hashtag_footer))
                PreferenceHubFooter(stringResource(R.string.chats_join_hashtag_encryption_description))
                state.error?.let {
                    FormErrorRow(it.message(), Modifier.padding(horizontal = PreferenceHubHorizontalPadding))
                }
            }
            val joinHint = if (state.existingChannel != null) {
                stringResource(R.string.chats_join_hashtag_existing_hint)
            } else {
                stringResource(R.string.chats_join_hashtag_new_hint)
            }
            Button(
                onClick = { commitScope.launch { controller.join(onJoined) } },
                enabled = state.canJoin,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PreferenceHubHorizontalPadding)
                    .semantics { onClick(label = joinHint, action = null) },
            ) {
                if (state.isJoining && state.existingChannel == null) {
                    Spinner()
                    Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                }
                when {
                    state.existingChannel != null ->
                        Text(stringResource(R.string.chats_join_hashtag_go_to_button, state.name))
                    else -> Text(stringResource(R.string.chats_join_hashtag_join_button, state.name))
                }
            }
            if (state.existingChannel != null) {
                val alreadyJoinedA11y =
                    stringResource(R.string.chats_join_hashtag_already_joined_accessibility)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PreferenceHubHorizontalPadding)
                        .semantics { contentDescription = alreadyJoinedA11y },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Icon(
                        painter = painterResource(AppIcons.CheckCircle),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(stringResource(R.string.chats_join_hashtag_already_joined))
                }
            }
        }
    }
}

@Composable
internal fun Spinner() = ButtonProgressIndicator()

internal const val JOIN_PUBLIC_GLOBE_DP = 48

private const val SECRET_TRUNCATE_HALF = 8

@Composable
fun JoinChannelLinkSheet(
    channel: MeshCoreDeepLink.Channel,
    providers: ChannelFlowProviders,
    onDismiss: () -> Unit,
    onJoined: (ChannelDto) -> Unit,
    modifier: Modifier = Modifier,
) {
    val host = rememberChannelFlowHostViewModel(providers, key = "join-link-${channel.secret.contentHashCode()}")
    val commitScope = host.commitScope()
    val controller = host.joinChannelLinkController(channel, providers)
    val state by controller.state.collectAsStateWithLifecycle()
    ScopedSecureWindowEffect()
    val haptics = rememberAppHaptics()
    val channelService = providers.channelService()
    val radioId = providers.radioId()
    val maxChannels = providers.maxChannels()
    LaunchedEffect(controller, channelService, radioId, maxChannels) { controller.load() }
    LaunchedEffect(state.error) { if (state.error != null) haptics.failure() }

    val regionScopeText =
        channel.regionScope?.let { stringResource(R.string.chats_join_from_message_region_scope, it) }
    val mismatchWarning =
        if (channel.hasHashtagSecretMismatch) {
            stringResource(R.string.chats_join_from_message_hashtag_secret_mismatch)
        } else {
            null
        }

    JoinFromMessagePhase(
        phase = state.phase,
        targetName = channel.name,
        isJoining = state.isJoining,
        errorText = state.error?.message(),
        description = truncatedSecret(channel),
        onDismiss = onDismiss,
        onJoin = {
            commitScope.launch {
                controller.join {
                    haptics.success()
                    onJoined(it)
                }
            }
        },
        modifier = modifier,
        regionScopeText = regionScopeText,
        mismatchWarning = mismatchWarning,
    )
}

@Composable
fun JoinHashtagFromMessageSheet(
    rawChannelName: String,
    providers: ChannelFlowProviders,
    onDismiss: () -> Unit,
    onJoined: (ChannelDto) -> Unit,
    modifier: Modifier = Modifier,
) {
    val host = rememberChannelFlowHostViewModel(providers, key = "join-hashtag-$rawChannelName")
    val commitScope = host.commitScope()
    val controller = host.joinHashtagFromMessageController(rawChannelName, providers)
    val state by controller.state.collectAsStateWithLifecycle()
    ScopedSecureWindowEffect()
    val haptics = rememberAppHaptics()
    val channelService = providers.channelService()
    val radioId = providers.radioId()
    val maxChannels = providers.maxChannels()
    LaunchedEffect(controller, channelService, radioId, maxChannels) { controller.load() }
    LaunchedEffect(state.error) { if (state.error != null) haptics.failure() }

    JoinFromMessagePhase(
        phase = state.phase,
        targetName = controller.fullChannelName,
        isJoining = state.isJoining,
        errorText = state.error?.message(),
        description = stringResource(R.string.chats_join_from_message_description),
        onDismiss = onDismiss,
        onJoin = {
            commitScope.launch {
                controller.join {
                    haptics.success()
                    onJoined(it)
                }
            }
        },
        modifier = modifier,
    )
}

@Composable
private fun JoinFromMessagePhase(
    phase: ChannelJoinPhase,
    targetName: String,
    isJoining: Boolean,
    errorText: String?,
    description: String,
    onDismiss: () -> Unit,
    onJoin: () -> Unit,
    modifier: Modifier = Modifier,
    regionScopeText: String? = null,
    mismatchWarning: String? = null,
) {
    Column(
        modifier
            .fillMaxSize()
            .padding(horizontal = PreferenceHubHorizontalPadding)
            .padding(top = PreferenceHubTopPadding, bottom = JOIN_FROM_MESSAGE_BOTTOM_PADDING),
    ) {
        when (phase) {
            ChannelJoinPhase.LOADING -> Box(
                Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator()
                    Text(stringResource(R.string.chats_join_from_message_loading))
                }
            }
            ChannelJoinPhase.MISSING_DEVICE -> {
                UnavailableState(
                    title = stringResource(R.string.chats_join_from_message_no_device_title),
                    message = stringResource(
                        R.string.chats_join_from_message_no_device_description,
                        targetName,
                    ),
                    icon = joinFromMessageUnavailableIcon(isMissingDevice = true),
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.chats_common_ok))
                }
            }
            ChannelJoinPhase.NO_SLOTS -> {
                UnavailableState(
                    title = stringResource(R.string.chats_join_from_message_no_slots_title),
                    message = stringResource(
                        R.string.chats_join_from_message_no_slots_description,
                        targetName,
                    ),
                    icon = joinFromMessageUnavailableIcon(isMissingDevice = false),
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.chats_common_ok))
                }
            }
            ChannelJoinPhase.READY -> {
                ConfirmState(
                    targetName = targetName,
                    description = description,
                    errorText = errorText,
                    regionScopeText = regionScopeText,
                    mismatchWarning = mismatchWarning,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = onJoin, enabled = !isJoining, modifier = Modifier.fillMaxWidth()) {
                    if (isJoining) {
                        Spinner()
                        Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                    }
                    Text(stringResource(R.string.chats_join_from_message_join_button, targetName))
                }
            }
        }
    }
}

@Composable
private fun ConfirmState(
    targetName: String,
    description: String,
    errorText: String?,
    regionScopeText: String? = null,
    mismatchWarning: String? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(targetName, style = MaterialTheme.typography.headlineSmall)
        Text(
            description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        regionScopeText?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        mismatchWarning?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        errorText?.let { FormErrorRow(it) }
    }
}

@Composable
private fun UnavailableState(title: String, message: String, @DrawableRes icon: Int, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
        )
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Text(
            message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@DrawableRes
internal fun joinFromMessageUnavailableIcon(isMissingDevice: Boolean): Int =
    if (isMissingDevice) AppIcons.CellTowerOff else AppIcons.LooksOne

private val JOIN_FROM_MESSAGE_BOTTOM_PADDING = 24.dp

private fun truncatedSecret(channel: MeshCoreDeepLink.Channel): String {
    val hex = channel.secret.toUppercaseHex()
    if (hex.length < SECRET_TRUNCATE_HALF * 2) return hex
    return "${hex.take(SECRET_TRUNCATE_HALF)}…${hex.takeLast(SECRET_TRUNCATE_HALF)}"
}

@Composable
fun ChannelScanScreen(
    providers: ChannelFlowProviders,
    availableSlots: List<Int>,
    onBack: () -> Unit,
    onJoined: (ChannelDto?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val host = rememberChannelFlowHostViewModel(providers, availableSlots)
    val commitScope = host.childCommitScope()
    val controller = host.scanChannelController(providers, availableSlots)
    val state by controller.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.successTick) { if (state.successTick > 0) providers.onScanHaptic() }

    ChannelFlowScaffold(stringResource(R.string.chats_scan_qr_title), onBack, modifier) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            val scanned = state.scanned
            when {
                state.permissionDenied -> PermissionDenied(providers.onOpenSettings)
                state.cameraUnavailable -> ScannerUnavailable(onRetry = controller::scanAgain)
                scanned != null -> ScanConfirmation(
                    channel = scanned,
                    isJoining = state.isJoining,
                    errorText = joinErrorText(state.error),
                    onJoin = { commitScope.launch { controller.join(onJoined) } },
                    onScanAgain = controller::scanAgain,
                )
                else -> Scanner(
                    providers,
                    controller::onDecoded,
                    controller::onPermissionDenied,
                    controller::onCameraUnavailable,
                )
            }
        }
    }
}

@Composable
private fun joinErrorText(error: one.meshcore.channel.ScanChannelError?): String? =
    (error as? one.meshcore.channel.ScanChannelError.Join)?.error?.message()

@Composable
private fun Scanner(
    providers: ChannelFlowProviders,
    onDecoded: (String) -> Unit,
    onPermissionDenied: () -> Unit,
    onCameraUnavailable: () -> Unit,
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        providers.scanner(onDecoded, onPermissionDenied, onCameraUnavailable)
        ScanQrViewfinderFrame()
        Column(
            Modifier.fillMaxSize().padding(bottom = 50.dp),
            verticalArrangement = Arrangement.Bottom,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            ScanQrOverlayCaption(
                text = stringResource(R.string.chats_scan_qr_instruction),
            )
        }
    }
}

@Composable
internal fun ScanConfirmation(
    channel: MeshCoreDeepLink.Channel,
    isJoining: Boolean,
    errorText: String?,
    onJoin: () -> Unit,
    onScanAgain: () -> Unit,
) {
    ScopedSecureWindowEffect()
    Column(
        Modifier.fillMaxSize().padding(bottom = 24.dp),
    ) {
        Column(
            preferenceHubFormScroll(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            PreferenceHubSegmentedGroup {
                row {
                    PreferenceHubValueRow(
                        stringResource(R.string.chats_create_private_channel_name),
                        channel.name,
                    )
                }
                row {
                    PreferenceHubValueRow(
                        stringResource(R.string.chats_channel_info_secret_key),
                        channel.secret.toUppercaseHex(),
                        monospace = true,
                    )
                }
                channel.regionScope?.let { region ->
                    row(key = "region") {
                        PreferenceHubValueRow(
                            stringResource(R.string.chats_channel_info_region),
                            region,
                        )
                    }
                }
            }
            if (channel.hasHashtagSecretMismatch) {
                PreferenceHubFooter(
                    stringResource(R.string.chats_join_from_message_hashtag_secret_mismatch),
                )
            }
            errorText?.let { FormErrorRow(it) }
        }
        Button(
            onClick = onJoin,
            enabled = !isJoining,
            modifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubHorizontalPadding),
        ) {
            if (isJoining) Spinner() else Text(stringResource(R.string.chats_join_private_join_button))
        }
        OutlinedButton(
            onClick = onScanAgain,
            modifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubHorizontalPadding),
        ) {
            Text(stringResource(R.string.chats_scan_qr_scan_again))
        }
    }
}

@Composable
private fun PermissionDenied(onOpenSettings: () -> Unit) {
    ScanPermissionDenied(
        icon = CHANNEL_SCAN_PERMISSION_DENIED_ICON,
        glyphSize = EMPTY_STATE_ICON_SIZE,
        title = stringResource(R.string.chats_scan_qr_permission_denied_title),
        message = stringResource(R.string.android_scan_camera_permission_message),
        settingsLabel = stringResource(R.string.chats_scan_qr_open_settings),
        onOpenSettings = onOpenSettings,
    )
}

internal val CHANNEL_SCAN_PERMISSION_DENIED_ICON get() = AppIcons.QrCodeScanner

@Composable
fun CreateChannelScreen(
    providers: ChannelFlowProviders,
    availableSlots: List<Int>,
    onBack: () -> Unit,
    onComplete: (ChannelDto?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val host = rememberChannelFlowHostViewModel(providers, availableSlots)
    val commitScope = host.childCommitScope()
    val controller = host.createChannelController(providers, availableSlots)
    val state by controller.state.collectAsStateWithLifecycle()
    ScopedSecureWindowEffect()
    val title = if (state.isCreated) {
        stringResource(R.string.chats_create_private_title_share)
    } else {
        stringResource(R.string.chats_create_private_title_create)
    }

    ChannelFlowScaffold(
        title = title,
        onBack = onBack,
        modifier = modifier,
    ) { padding ->
        Column(
            modifier = Modifier.preferenceHubInset(padding),
            verticalArrangement = Arrangement.spacedBy(PreferenceHubSectionGap),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = preferenceHubFormScroll(),
                verticalArrangement = Arrangement.spacedBy(PreferenceHubSectionGap),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (!state.isCreated) {
                    PreferenceHubCard(title = stringResource(R.string.chats_create_private_section_details)) {
                        AppOutlinedTextField(
                            value = state.name,
                            onValueChange = controller::setName,
                            label = { Text(stringResource(R.string.chats_create_private_channel_name)) },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(PreferenceHubCardPadding),
                        )
                    }
                    PreferenceHubCard(title = stringResource(R.string.chats_create_private_section_secret)) {
                        PreferenceHubValueRow(
                            stringResource(R.string.chats_channel_info_secret_key),
                            state.secret.toUppercaseHex(),
                            monospace = true,
                        )
                    }
                    PreferenceHubFooter(stringResource(R.string.chats_create_private_secret_footer))
                    state.error?.let {
                        FormErrorRow(it.message(), Modifier.padding(horizontal = PreferenceHubHorizontalPadding))
                    }
                } else {
                    QrImage(payload = controller.shareUri(), encode = providers.encode)
                    Text(state.name, style = MaterialTheme.typography.headlineSmall)
                    CenteredCaption(stringResource(R.string.chats_channel_info_scan_to_join))
                    PreferenceHubCard(
                        title = stringResource(R.string.chats_create_private_section_share_manually),
                    ) {
                        ShareSecretSection(
                            secretHex = state.secret.toUppercaseHex(),
                            onCopy = providers.onCopy,
                        )
                    }
                    PreferenceHubFooter(stringResource(R.string.chats_create_private_share_manually_footer))
                }
            }
            if (!state.isCreated) {
                Button(
                    onClick = { commitScope.launch { controller.create() } },
                    enabled = state.canCreate,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubHorizontalPadding),
                ) {
                    if (state.isCreating) {
                        Spinner()
                    } else {
                        Text(stringResource(R.string.chats_create_private_create_button))
                    }
                }
            } else {
                Button(
                    onClick = { onComplete(state.createdChannel) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubHorizontalPadding),
                ) {
                    Text(stringResource(R.string.localizable_common_ok))
                }
            }
        }
    }
}

@Composable
internal fun ShareSecretSection(secretHex: String, onCopy: (String) -> Unit) {
    val haptics = rememberAppHaptics()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PreferenceHubSelectableValueRow(
            stringResource(R.string.chats_channel_info_secret_key),
            secretHex,
            headlineColor = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(
            onClick = {
                onCopy(secretHex)
                haptics.success()
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = PreferenceHubCardPadding,
                    end = PreferenceHubCardPadding,
                    bottom = PreferenceHubCardPadding,
                ),
        ) {
            ButtonIconLabel(
                title = stringResource(R.string.chats_channel_info_copy),
                icon = AppIcons.ContentCopy,
            )
        }
    }
}
