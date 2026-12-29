package one.meshcore.channel.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.launch
import one.meshcore.avatar.AvatarCategory
import one.meshcore.backup.ChannelDto
import one.meshcore.channel.CHANNEL_NOTIFICATION_LEVELS
import one.meshcore.channel.ChannelActionError
import one.meshcore.channel.ChannelInfoController
import one.meshcore.channel.ChannelOptionsState
import one.meshcore.channel.ChannelService
import one.meshcore.channel.ChannelServiceError
import one.meshcore.channel.ChannelUri
import one.meshcore.channel.FloodScopePickerItem
import one.meshcore.channel.RegionLabelKind
import one.meshcore.channel.ScanChannelError
import one.meshcore.channel.displayName
import one.meshcore.contact.ui.QrCodeEncoder
import one.meshcore.contact.ui.QrEncoder
import one.meshcore.contact.ui.QrImage
import one.meshcore.contact.ui.categoryAvatarGlyphTint
import one.meshcore.contact.ui.toComposeColor
import one.meshcore.core.resources.R
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.model.ChannelFloodScope
import one.meshcore.model.ChannelKind
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.ChannelRef
import one.meshcore.navigation.ShellOverlayRoute
import one.meshcore.settings.PersistentLogger
import one.meshcore.settings.ui.RegionManagementScreen
import one.meshcore.settings.ui.SettingsToggleRow
import one.meshcore.theme.LocalAppTheme
import one.meshcore.theme.LocalUseDarkTheme
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.ButtonIconLabel
import one.meshcore.ui.ChannelQrScanner
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.FormErrorRow
import one.meshcore.ui.LocalHighContrast
import one.meshcore.ui.LocalShellOverlayNavigator
import one.meshcore.ui.MeshBridgeErrorMessage
import one.meshcore.ui.PlaceholderPane
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubStatusRow
import one.meshcore.ui.PreferenceHubTopPadding
import one.meshcore.ui.ScopedSecureWindowEffect
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.ShellCoverScaffold
import one.meshcore.ui.ShellMotion
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.plainTextClipEntry
import one.meshcore.ui.rememberReduceMotion

private enum class DestructiveChannelAction { DELETE, CLEAR_MESSAGES }

private val CHANNEL_INFO_AVATAR_SIZE = 96.dp

@Composable
fun ChannelInfoSheet(
    channel: ChannelDto,
    controller: ChannelInfoController,
    encode: one.meshcore.contact.ui.QrEncoder,
    onCopy: (String) -> Unit,
    onDeleted: () -> Unit,
    onCleared: () -> Unit,
    onManageRegions: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val commitScope = rememberCoroutineScope()
    val state by controller.state.collectAsStateWithLifecycle()
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var lastDestructiveAction by remember { mutableStateOf<DestructiveChannelAction?>(null) }

    val isPrivate = channelRequiresSecureWindow(channel)
    ScopedSecureWindowEffect(enabled = isPrivate)

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(top = PreferenceHubTopPadding, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.fillMaxWidth().padding(horizontal = PreferenceHubHorizontalPadding),
        ) {
            ChannelAvatar(channel = channel, size = CHANNEL_INFO_AVATAR_SIZE)
            val unnamedTemplate = stringResource(R.string.chats_channel_default_name)
            Text(
                channel.displayName { formatTemplate(unnamedTemplate, listOf(it)) },
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.padding(top = 12.dp),
            )
            Text(
                channel.typeLabel(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        NotificationLevelPicker(state.notificationLevel) { level ->
            commitScope.launch { controller.setNotificationLevel(level) }
        }

        PreferenceHubCard {
            SettingsToggleRow(
                label = stringResource(R.string.chats_row_pin),
                checked = state.isPinned,
                isRadioReady = true,
                onCheckedChange = { on -> commitScope.launch { controller.setPinned(on) } },
            )
        }

        FloodScopeSection(
            items = controller.floodScopeItems(),
            knownRegionsEmpty = controller.knownRegions().isEmpty(),
            onManage = onManageRegions,
            onSelect = { commitScope.launch { controller.selectFloodScope(it) } },
        )

        if (isPrivate) {
            PreferenceHubCard(title = stringResource(R.string.chats_channel_info_share_channel)) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.fillMaxWidth().padding(PreferenceHubCardPadding),
                ) {
                    QrImage(
                        payload = ChannelUri.export(channel.name, channel.secret, state.floodScope),
                        encode = encode,
                    )
                    CenteredCaption(stringResource(R.string.chats_channel_info_scan_to_join))
                }
            }
            PreferenceHubCard(title = stringResource(R.string.chats_channel_info_manual_sharing)) {
                ShareSecretSection(
                    secretHex = channel.secret.toUppercaseHex(),
                    onCopy = onCopy,
                )
            }
            PreferenceHubFooter(stringResource(R.string.chats_channel_info_manual_sharing_footer))
        }

        state.error?.let { error ->
            FormErrorRow(error.message(), Modifier.padding(horizontal = PreferenceHubHorizontalPadding))
            lastDestructiveAction?.takeUnless { error == ChannelActionError.PinSaveFailed }?.let { action ->
                FilledTonalButton(
                    onClick = {
                        commitScope.launch {
                            when (action) {
                                DestructiveChannelAction.DELETE -> controller.delete(onDeleted)
                                DestructiveChannelAction.CLEAR_MESSAGES -> controller.clearMessages(onCleared)
                            }
                        }
                    },
                    enabled = !state.isActionInProgress,
                    modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding).fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.localizable_common_try_again))
                }
            }
        }

        OutlinedButton(
            onClick = { showClearConfirm = true },
            enabled = !state.isActionInProgress,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding).fillMaxWidth(),
        ) {
            ButtonIconLabel(
                title = stringResource(R.string.chats_channel_info_clear_messages_button),
                icon = AppIcons.HighlightOff,
            )
        }
        OutlinedButton(
            onClick = { showDeleteConfirm = true },
            enabled = !state.isActionInProgress,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding).fillMaxWidth(),
        ) {
            ButtonIconLabel(
                title = stringResource(R.string.chats_channel_info_delete_button),
                icon = AppIcons.Delete,
            )
        }
        PreferenceHubFooter(stringResource(R.string.chats_channel_info_delete_footer))
    }

    if (showClearConfirm) {
        ConfirmDialog(
            title = stringResource(R.string.chats_channel_info_clear_messages_confirm_title),
            message = stringResource(R.string.chats_channel_info_clear_messages_confirm_message),
            confirmLabel = stringResource(R.string.chats_channel_info_clear_messages_button),
            onConfirm = {
                showClearConfirm = false
                lastDestructiveAction = DestructiveChannelAction.CLEAR_MESSAGES
                commitScope.launch { controller.clearMessages(onCleared) }
            },
            onDismiss = { showClearConfirm = false },
        )
    }
    if (showDeleteConfirm) {
        ConfirmDialog(
            title = stringResource(R.string.chats_channel_info_delete_confirm_title),
            message = stringResource(R.string.chats_channel_info_delete_confirm_message),
            confirmLabel = stringResource(R.string.chats_channel_info_delete_button),
            onConfirm = {
                showDeleteConfirm = false
                lastDestructiveAction = DestructiveChannelAction.DELETE
                commitScope.launch { controller.delete(onDeleted) }
            },
            onDismiss = { showDeleteConfirm = false },
        )
    }
}

@Composable
private fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConfirmAlertDialog(
        title = title,
        message = message,
        confirmLabel = confirmLabel,
        dismissLabel = stringResource(R.string.chats_common_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        confirmColor = MaterialTheme.colorScheme.error,
    )
}

@Composable
fun ChannelAvatar(channel: ChannelDto, size: Dp) {
    val theme = LocalAppTheme.current
    val dark = LocalUseDarkTheme.current
    val highContrast = LocalHighContrast.current
    val fill = theme.categoryColor(AvatarCategory.CHANNEL, dark, highContrast)
    val icon = when (channelAvatarGlyph(channel)) {
        ChannelAvatarGlyph.PUBLIC -> AppIcons.Public
        ChannelAvatarGlyph.HASHTAG -> AppIcons.Tag
        ChannelAvatarGlyph.PRIVATE -> AppIcons.Lock
    }
    Box(
        modifier = Modifier.size(size).clip(CircleShape).background(fill.toComposeColor()),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(icon),
            contentDescription = null,
            tint = categoryAvatarGlyphTint(theme, fill),
            modifier = Modifier.size(size * CHANNEL_AVATAR_GLYPH_RATIO),
        )
    }
}

private const val CHANNEL_AVATAR_GLYPH_RATIO = 0.4f

enum class ChannelAvatarGlyph { PUBLIC, HASHTAG, PRIVATE }

fun channelRequiresSecureWindow(channel: ChannelDto): Boolean = channel.kind == ChannelKind.PRIVATE

fun channelAvatarGlyph(channel: ChannelDto): ChannelAvatarGlyph = when (channel.kind) {
    ChannelKind.PUBLIC -> ChannelAvatarGlyph.PUBLIC
    ChannelKind.HASHTAG -> ChannelAvatarGlyph.HASHTAG
    ChannelKind.PRIVATE -> ChannelAvatarGlyph.PRIVATE
}

data class ChannelFlowProviders(
    val channelService: () -> ChannelService?,
    val radioId: () -> Uuid?,
    val maxChannels: () -> Int?,
    val encode: QrEncoder = { _, _ -> null },
    val scanner: ChannelQrScanner = { _, _, _ -> },
    val onCopy: (String) -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onScanHaptic: () -> Unit = {},
    val floodPersistLogger: PersistentLogger? = null,
)

@Composable
fun ChannelInfoOverlayHost(
    channel: ChannelRef,
    loadChannelInfo: suspend (ChannelRef) -> Pair<ChannelDto, ChannelInfoController.Dependencies>?,
    onNotifyChanged: () -> Unit,
    onDismiss: () -> Unit,
    onManageRegions: () -> Unit,
    onChannelDeleted: () -> Unit,
) {
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val currentLoad by rememberUpdatedState(loadChannelInfo)
    var loaded by remember(channel) {
        mutableStateOf<Pair<ChannelDto, ChannelInfoController.Dependencies>?>(null)
    }
    LaunchedEffect(channel) {
        val context = currentLoad(channel)
        loaded = context
        if (context == null) currentOnDismiss()
    }
    val resolved = loaded
    if (resolved == null) {
        Box(Modifier.fillMaxSize())
        return
    }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    ChannelInfoOverlayContent(
        channel = resolved.first,
        dependencies = resolved.second,
        encode = QrCodeEncoder,
        onCopy = { secret ->
            scope.launch { clipboard.setClipEntry(plainTextClipEntry(secret, isSensitive = true)) }
        },
        onDeleted = onChannelDeleted,
        onCleared = onNotifyChanged,
        onManageRegions = onManageRegions,
        onDismiss = onDismiss,
    )
}

internal enum class ChannelOptionsPop {
    HUB,
    SHEET,
}

internal fun channelOptionsPopChild(hasSelectedOption: Boolean): ChannelOptionsPop =
    if (hasSelectedOption) ChannelOptionsPop.HUB else ChannelOptionsPop.SHEET

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChannelFlowScaffold(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        modifier = modifier,
        topBar = {
            AppNestedTopBar(
                title = title,
                onBack = onBack,
            )
        },
        content = content,
    )
}

@Composable
fun ChannelServiceError.userFacingMessage(): String {
    val resource = messageResource() ?: return stringResource(R.string.contacts_common_error_occurred)
    return formatTemplate(stringResource(resource), messageFormatArgs())
}

@StringRes fun ChannelServiceError.messageResource(): Int? = when (this) {
    is ChannelServiceError.SecretHashingFailed -> R.string.localizable_error_channel_service_secret_hashing_failed
    is ChannelServiceError.ChannelNotSlotted -> R.string.android_localizable_error_channel_not_slotted
    is ChannelServiceError.SessionError -> sessionCauseResource(cause)
}

fun ChannelServiceError.messageFormatArgs(): List<Any> = when (this) {
    is ChannelServiceError.SessionError -> sessionCauseArgs(cause)
    is ChannelServiceError.SecretHashingFailed,
    is ChannelServiceError.ChannelNotSlotted,
    -> emptyList()
}

@StringRes private fun sessionCauseResource(cause: Throwable?): Int? = when (cause) {
    is MeshBridgeException -> MeshBridgeErrorMessage.resource(cause)
    else -> null
}

private fun sessionCauseArgs(cause: Throwable?): List<Any> = when (cause) {
    is MeshBridgeException -> MeshBridgeErrorMessage.formatArgs(cause)
    else -> emptyList()
}

@Composable
fun ChannelActionError.message(): String = when (this) {
    ChannelActionError.NoDeviceConnected -> stringResource(R.string.chats_error_no_device_connected)
    ChannelActionError.ServicesUnavailable -> stringResource(R.string.chats_error_services_unavailable)
    ChannelActionError.NoSlots -> stringResource(R.string.chats_join_from_message_error_no_slots)
    ChannelActionError.InvalidName -> stringResource(R.string.chats_join_from_message_error_invalid_name)
    ChannelActionError.InvalidSecretFormat -> stringResource(R.string.chats_join_private_error_invalid_format)
    ChannelActionError.LoadFailed -> stringResource(R.string.chats_join_from_message_error_load_failed)
    ChannelActionError.PinSaveFailed -> stringResource(R.string.chats_error_pin_save_failed)
    is ChannelActionError.Service -> error.userFacingMessage()
}

@Composable
fun ScanChannelError.message(): String = when (this) {
    ScanChannelError.InvalidQrFormat -> stringResource(R.string.chats_scan_qr_error_invalid_format)
    is ScanChannelError.Join -> error.message()
}

@Composable
fun RegionLabelKind.label(): String = when (this) {
    is RegionLabelKind.UseDefault ->
        stringResource(R.string.chats_channel_info_region_use_default_format, defaultName)
    RegionLabelKind.AllRegions -> stringResource(R.string.chats_channel_info_region_all_regions)
    is RegionLabelKind.Named -> name
}

@Composable
fun NotificationLevel.channelLabel(): String = stringResource(
    when (this) {
        NotificationLevel.MUTED -> R.string.chats_notification_level_muted
        NotificationLevel.MENTIONS_ONLY -> R.string.chats_notification_level_mentions
        NotificationLevel.ALL -> R.string.chats_notification_level_all
    },
)

@StringRes internal fun NotificationLevel.notificationAccessibilityDescriptionRes(): Int = when (this) {
    NotificationLevel.MUTED -> R.string.chats_notification_level_accessibility_muted
    NotificationLevel.MENTIONS_ONLY -> R.string.chats_notification_level_accessibility_mentions_only
    NotificationLevel.ALL -> R.string.chats_notification_level_accessibility_all
}

@StringRes internal fun notificationLevelPickerHintRes(): Int = R.string.chats_notification_level_hint

@Composable
fun NotificationLevel.notificationAccessibilityDescription(): String =
    stringResource(notificationAccessibilityDescriptionRes())

@StringRes internal fun ChannelDto.typeLabelRes(): Int = when (kind) {
    ChannelKind.PUBLIC -> R.string.chats_channel_info_channel_type_public
    ChannelKind.HASHTAG -> R.string.chats_channel_info_channel_type_hashtag
    ChannelKind.PRIVATE -> R.string.chats_channel_info_channel_type_private
}

@Composable
fun ChannelDto.typeLabel(): String = stringResource(typeLabelRes())

@Composable
internal fun NotificationLevelRow(
    level: NotificationLevel,
    selected: Boolean,
    levelHint: String,
    onClick: () -> Unit,
) {
    val spoken = level.notificationAccessibilityDescription()
    ListItem(
        leadingContent = {
            RadioButton(selected = selected, onClick = null)
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = spoken
                stateDescription = levelHint
            }
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            ),
    ) { Text(level.channelLabel()) }
}

@Composable
internal fun NotificationLevelPicker(selected: NotificationLevel, onSelect: (NotificationLevel) -> Unit) {
    PreferenceHubSegmentedGroup(title = stringResource(R.string.chats_notification_level_label)) {
        CHANNEL_NOTIFICATION_LEVELS.forEach { level ->
            row(key = level) {
                val levelHint = stringResource(notificationLevelPickerHintRes())
                NotificationLevelRow(
                    level = level,
                    selected = level == selected,
                    levelHint = levelHint,
                    onClick = { onSelect(level) },
                )
            }
        }
    }
}

@Composable
internal fun FloodScopeSection(
    items: List<FloodScopePickerItem>,
    knownRegionsEmpty: Boolean,
    onManage: () -> Unit,
    onSelect: (ChannelFloodScope) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val title = stringResource(R.string.chats_channel_info_region)
    val figure = if (knownRegionsEmpty) {
        stringResource(R.string.chats_channel_info_region_not_configured)
    } else {
        items.firstOrNull { it.isSelected }?.labelKind?.label()
    }
    val description = stringResource(
        if (expanded) {
            R.string.android_chats_message_action_expanded
        } else {
            R.string.android_chats_message_action_collapsed
        },
    )
    PreferenceHubCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) { stateDescription = description }
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(FLOOD_SCOPE_HEADER_GAP),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(FLOOD_SCOPE_HEADER_GAP),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.weight(1f))
            if (figure != null) {
                Text(
                    text = figure,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                painter = painterResource(if (expanded) AppIcons.KeyboardArrowUp else AppIcons.ExpandMore),
                contentDescription = null,
            )
        }
        if (expanded) {
            FloodScopePickerRows(
                items = items,
                knownRegionsEmpty = knownRegionsEmpty,
                onSelect = onSelect,
            )
            ListItem(
                leadingContent = { Icon(painter = painterResource(AppIcons.ListAlt), contentDescription = null) },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth().clickable(onClick = onManage),
            ) { Text(stringResource(R.string.chats_channel_info_region_manage_regions)) }
        }
    }
}

private val FLOOD_SCOPE_HEADER_GAP = 8.dp
private val FLOOD_SCOPE_ROW_GAP = 4.dp

@Composable
private fun FloodScopePickerRows(
    items: List<FloodScopePickerItem>,
    knownRegionsEmpty: Boolean,
    onSelect: (ChannelFloodScope) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(FLOOD_SCOPE_ROW_GAP)) {
        if (knownRegionsEmpty) {
            PreferenceHubStatusRow(
                stringResource(R.string.chats_channel_info_region_explanation),
            )
        } else {
            for (item in items) {
                val scope = item.scope
                ListItem(
                    trailingContent = if (scope == null) {
                        {
                            Text(
                                text = stringResource(R.string.chats_channel_info_region_private),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        null
                    },
                    leadingContent = {
                        RadioButton(
                            selected = item.isSelected,
                            onClick = null,
                            enabled = scope != null,
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (scope != null) {
                                Modifier.selectable(
                                    selected = item.isSelected,
                                    role = Role.RadioButton,
                                    onClick = { onSelect(scope) },
                                )
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    Text(
                        item.labelKind.label(),
                        color = if (scope != null) {
                            Color.Unspecified
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }
}

@Composable
fun ChannelInfoOverlay(
    channel: ChannelDto,
    dependencies: ChannelInfoController.Dependencies,
    encode: QrEncoder,
    onCopy: (String) -> Unit,
    onDeleted: () -> Unit,
    onCleared: () -> Unit,
    onDismiss: () -> Unit,
) {
    val overlayNavigator = LocalShellOverlayNavigator.current
    val currentDependencies by rememberUpdatedState(dependencies)
    val controller = remember(channel) { ChannelInfoController(channel) { currentDependencies } }
    var showRegionManagement by remember(channel) { mutableStateOf(false) }
    val unnamedTemplate = stringResource(R.string.chats_channel_default_name)

    ShellCoverDialog(
        onDismiss = onDismiss,
        title = channel.displayName { formatTemplate(unnamedTemplate, listOf(it)) },
    ) { padding ->
        ChannelInfoSheet(
            channel = channel,
            controller = controller,
            encode = encode,
            onCopy = onCopy,
            onDeleted = onDeleted,
            onCleared = onCleared,
            onManageRegions = {
                if (overlayNavigator != null) {
                    overlayNavigator.push(ShellOverlayRoute.RegionManagement)
                } else {
                    showRegionManagement = true
                }
            },
            modifier = Modifier.padding(padding),
        )
    }

    if (showRegionManagement) {
        ShellCoverDialog(onDismiss = { showRegionManagement = false }) { _ ->
            RegionManagementScreen(
                knownRegions = controller.knownRegions(),
                onBack = { showRegionManagement = false },
                onRemoveRegion = { controller.regions.removeRegion(it) },
                onAddRegion = { controller.regions.addRegion(it) },
                onDiscover = { controller.regions.runRegionDiscovery() },
                discoverMessage = { controller.regions.regionDiscoverMessage(it) },
            )
        }
    }
}

@Composable
fun ChannelInfoOverlayContent(
    channel: ChannelDto,
    dependencies: ChannelInfoController.Dependencies,
    encode: QrEncoder,
    onCopy: (String) -> Unit,
    onDeleted: () -> Unit,
    onCleared: () -> Unit,
    onManageRegions: () -> Unit,
    onDismiss: () -> Unit,
) {
    val currentDependencies by rememberUpdatedState(dependencies)
    val controller = remember(channel) { ChannelInfoController(channel) { currentDependencies } }
    val unnamedTemplate = stringResource(R.string.chats_channel_default_name)
    ShellCoverScaffold(
        onDismiss = onDismiss,
        title = channel.displayName { formatTemplate(unnamedTemplate, listOf(it)) },
    ) { padding ->
        ChannelInfoSheet(
            channel = channel,
            controller = controller,
            encode = encode,
            onCopy = onCopy,
            onDeleted = onDeleted,
            onCleared = onCleared,
            onManageRegions = onManageRegions,
            modifier = Modifier.padding(padding),
        )
    }
}

internal enum class ChannelOption { CREATE_PRIVATE, JOIN_PRIVATE, SCAN_QR, JOIN_PUBLIC, JOIN_HASHTAG }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChannelOptionsSheet(
    providers: ChannelFlowProviders,
    onDismiss: () -> Unit,
    onChannelChanged: (ChannelDto) -> Unit,
    modifier: Modifier = Modifier,
) {
    val host = rememberChannelFlowHostViewModel(providers)
    val controller = host.optionsController(providers)
    val state by controller.state.collectAsStateWithLifecycle()
    val channelService = providers.channelService()
    val radioId = providers.radioId()
    val maxChannels = providers.maxChannels()
    LaunchedEffect(controller, channelService, radioId, maxChannels) { controller.load() }

    var selected by rememberSaveable { mutableStateOf<ChannelOption?>(null) }
    val selectOption: (ChannelOption?) -> Unit = { next ->
        host.resetActiveChildIfDifferent(next)
        selected = next
    }
    val complete: (ChannelDto?) -> Unit = { channel ->
        host.resetActiveChildIfDifferent(null)
        if (channel != null) onChannelChanged(channel)
        onDismiss()
    }

    val back = { selectOption(null) }
    if (selected != null) {
        val nestedBackState = rememberNavigationEventState(NavigationEventInfo.None)
        NavigationBackHandler(
            state = nestedBackState,
            isBackEnabled = true,
            onBackCompleted = {
                when (channelOptionsPopChild(selected != null)) {
                    ChannelOptionsPop.HUB -> selectOption(null)
                    ChannelOptionsPop.SHEET -> Unit
                }
            },
        )
    }
    val slots = state.availableSlots
    val reduceMotion = rememberReduceMotion()
    AnimatedContent(
        targetState = selected,
        transitionSpec = {
            if (reduceMotion) {
                EnterTransition.None togetherWith ExitTransition.None
            } else {
                fadeIn(tween(ShellMotion.FADE_DURATION_MS)) togetherWith
                    fadeOut(tween(ShellMotion.FADE_DURATION_MS))
            }
        },
        label = "channelOptionsStep",
    ) { option ->
        when (option) {
            null -> ChannelOptionsHub(state, onSelect = selectOption, onCancel = onDismiss, modifier = modifier)
            ChannelOption.CREATE_PRIVATE ->
                CreateChannelScreen(providers, slots, onBack = back, onComplete = complete, modifier = modifier)
            ChannelOption.JOIN_PRIVATE ->
                JoinPrivateChannelScreen(providers, slots, onBack = back, onJoined = complete, modifier = modifier)
            ChannelOption.SCAN_QR ->
                ChannelScanScreen(providers, slots, onBack = back, onJoined = complete, modifier = modifier)
            ChannelOption.JOIN_PUBLIC ->
                JoinPublicChannelScreen(providers, onBack = back, onJoined = complete, modifier = modifier)
            ChannelOption.JOIN_HASHTAG ->
                JoinHashtagChannelScreen(providers, slots, onBack = back, onJoined = complete, modifier = modifier)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChannelOptionsHub(
    state: ChannelOptionsState,
    onSelect: (ChannelOption) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier,
        topBar = {
            AppNestedTopBar(
                title = stringResource(R.string.chats_channel_options_title),
                onBack = onCancel,
            )
        },
    ) { innerPadding ->
        if (state.isLoading) {
            Box(
                modifier = Modifier.fillMaxSize().padding(innerPadding),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    CircularProgressIndicator()
                    Text(stringResource(R.string.chats_channel_options_loading))
                }
            }
            return@Scaffold
        }
        if (state.loadUnavailable) {
            PlaceholderPane(
                title = stringResource(R.string.localizable_common_status_disconnected),
                subtitle = stringResource(R.string.contacts_add_error_not_connected),
                icon = AppIcons.CellTowerOff,
                modifier = Modifier.fillMaxSize().padding(innerPadding),
            )
            return@Scaffold
        }
        val layoutDirection = LocalLayoutDirection.current
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = innerPadding.calculateStartPadding(layoutDirection),
                top = innerPadding.calculateTopPadding() + 16.dp,
                end = innerPadding.calculateEndPadding(layoutDirection),
                bottom = innerPadding.calculateBottomPadding() + 16.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(PreferenceHubSectionGap),
        ) {
            item(key = "private-channels", contentType = "private-channels") {
                PreferenceHubSegmentedGroup(
                    title = stringResource(R.string.chats_channel_options_section_private),
                ) {
                    row {
                        ChannelOptionRow(
                            icon = AppIcons.Lock,
                            title = stringResource(R.string.chats_channel_options_create_private_title),
                            description = stringResource(R.string.chats_channel_options_create_private_description),
                            enabled = !state.noAvailableSlots,
                            onClick = { onSelect(ChannelOption.CREATE_PRIVATE) },
                        )
                    }
                    row {
                        ChannelOptionRow(
                            icon = AppIcons.Key,
                            title = stringResource(R.string.chats_channel_options_join_private_title),
                            description = stringResource(R.string.chats_channel_options_join_private_description),
                            enabled = !state.noAvailableSlots,
                            onClick = { onSelect(ChannelOption.JOIN_PRIVATE) },
                        )
                    }
                    row {
                        ChannelOptionRow(
                            icon = AppIcons.QrCodeScanner,
                            title = stringResource(R.string.chats_channel_options_scan_qr_title),
                            description = stringResource(R.string.chats_channel_options_scan_qr_description),
                            enabled = !state.noAvailableSlots,
                            onClick = { onSelect(ChannelOption.SCAN_QR) },
                        )
                    }
                }
            }
            item(key = "public-channels", contentType = "public-channels") {
                PreferenceHubSegmentedGroup(
                    title = stringResource(R.string.chats_channel_options_section_public),
                ) {
                    row {
                        ChannelOptionRow(
                            icon = AppIcons.Public,
                            title = stringResource(R.string.chats_channel_options_join_public_title),
                            description = stringResource(R.string.chats_channel_options_join_public_description),
                            enabled = !state.hasPublicChannel,
                            onClick = { onSelect(ChannelOption.JOIN_PUBLIC) },
                        )
                    }
                    row {
                        ChannelOptionRow(
                            icon = AppIcons.Tag,
                            title = stringResource(R.string.chats_channel_options_join_hashtag_title),
                            description = stringResource(R.string.chats_channel_options_join_hashtag_description),
                            enabled = !state.noAvailableSlots,
                            onClick = { onSelect(ChannelOption.JOIN_HASHTAG) },
                        )
                    }
                }
                val footer = when {
                    state.noAvailableSlots -> stringResource(R.string.chats_channel_options_footer_no_slots)
                    state.hasPublicChannel -> stringResource(R.string.chats_channel_options_footer_has_public)
                    else -> null
                }
                if (footer != null) {
                    PreferenceHubFooter(footer)
                }
            }
        }
    }
}

@Composable
private fun ChannelOptionRow(
    @DrawableRes icon: Int,
    title: String,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val contentAlpha = if (enabled) 1f else 0.38f
    val iconTint = if (enabled) scheme.primary else scheme.onSurface.copy(alpha = contentAlpha)
    val labelColor = scheme.onSurface.copy(alpha = contentAlpha)
    val descriptionColor = scheme.onSurfaceVariant.copy(alpha = contentAlpha)
    ListItem(
        supportingContent = { Text(description, color = descriptionColor) },
        leadingContent = { Icon(painter = painterResource(icon), contentDescription = null, tint = iconTint) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
    ) { Text(title, color = labelColor) }
}

@Composable
internal fun CenteredCaption(text: String, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}
