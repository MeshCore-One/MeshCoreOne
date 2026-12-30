package one.meshcore.contact.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.avatar.decodeAvatarImage
import one.meshcore.avatar.downsampleAvatarForCrop
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ui.conversationTimestampLabel
import one.meshcore.contact.ContactDetailLogic
import one.meshcore.contact.ContactPingResult
import one.meshcore.contact.ContactServiceError
import one.meshcore.contact.ContactShareContent
import one.meshcore.contact.PathAccessibilityCopy
import one.meshcore.contact.VContactIdentity
import one.meshcore.contact.WatchlistFavoriteExplanation
import one.meshcore.contact.contactType
import one.meshcore.contact.hasLocation
import one.meshcore.contact.heardOnAirSeconds
import one.meshcore.contact.isFloodRouted
import one.meshcore.contact.pathAccessibilityLabel
import one.meshcore.contact.pathHopCount
import one.meshcore.contact.pathHops
import one.meshcore.contact.pathString
import one.meshcore.contact.publicKeyHex
import one.meshcore.contact.routeKind
import one.meshcore.contact.supportsWatchlist
import one.meshcore.core.resources.R
import one.meshcore.map.LatLng
import one.meshcore.map.MaidenheadLocator
import one.meshcore.map.formatRounded5
import one.meshcore.map.ui.LocalMapColorSchemePreference
import one.meshcore.map.ui.MaidenheadGridSquareRow
import one.meshcore.map.ui.MapLibreHost
import one.meshcore.pathedit.HopResolution
import one.meshcore.pathedit.PathEditState
import one.meshcore.pathedit.PathManagementViewModel
import one.meshcore.pathedit.cancelDiscovery
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.FAVORITE_STAR_ROLE
import one.meshcore.ui.PathHopChipRow
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.SignalChromeRole
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.icons.CloseIconButton
import one.meshcore.ui.plainTextClipEntry
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.tint

@Composable
internal fun ContactDetailInfoSection(
    contact: ContactDto,
    isEditingNickname: Boolean,
    nicknameDraft: String,
    onNicknameDraft: (String) -> Unit,
    onStartEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    onSaveNickname: () -> Unit,
    isSavingNickname: Boolean,
    nowSeconds: Long,
) {
    DetailSection(title = stringResource(R.string.contacts_detail_info)) {
        if (isEditingNickname) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                AppOutlinedTextField(
                    value = nicknameDraft,
                    onValueChange = onNicknameDraft,
                    label = { Text(stringResource(R.string.contacts_detail_nickname)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                )
                ContactNicknameSaveButton(isSavingNickname = isSavingNickname, onSaveNickname = onSaveNickname)
                TextButton(
                    onClick = onCancelEdit,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.contacts_common_cancel))
                }
            }
        } else {
            val nicknameValue = contact.nickname?.takeIf { it.isNotEmpty() }
                ?: stringResource(R.string.contacts_detail_nickname_none)
            val editLabel = stringResource(R.string.contacts_common_edit)
            DetailInfoItem(
                headline = stringResource(R.string.contacts_detail_nickname),
                supporting = nicknameValue,
                icon = AppIcons.Tag,
                trailing = {
                    AppIconButton(
                        icon = AppIcons.Edit,
                        contentDescription = editLabel,
                        onClick = onStartEdit,
                    )
                },
            )
        }
        DetailInfoItem(
            headline = stringResource(R.string.contacts_detail_name),
            supporting = contact.name,
            icon = AppIcons.Person,
        )
        contact.heardOnAirSeconds?.let { heard ->
            DetailInfoItem(
                headline = stringResource(R.string.contacts_detail_last_heard),
                supporting = conversationTimestampLabel(heard, nowSeconds),
                icon = AppIcons.Timeline,
            )
        }
        if (contact.lastAdvertTimestamp > 0) {
            DetailInfoItem(
                headline = stringResource(R.string.contacts_detail_last_advert),
                supporting = conversationTimestampLabel(contact.lastAdvertTimestamp, nowSeconds),
                icon = AppIcons.Sensors,
            )
        }
        if (contact.unreadCount > 0) {
            DetailInfoItem(
                headline = stringResource(R.string.contacts_detail_unread_messages),
                supporting = contact.unreadCount.toString(),
                icon = AppIcons.Chat,
                supportingColor = MaterialTheme.colorScheme.primary,
                besideLabel = true,
            )
        }
    }
}

@Composable
internal fun ContactDetailTechnicalSection(contact: ContactDto, typeLabel: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    var showCopyKeyFeedback by remember { mutableStateOf(false) }
    LaunchedEffect(showCopyKeyFeedback) {
        if (showCopyKeyFeedback) {
            delay(ContactShareContent.COPY_FEEDBACK_MS)
            showCopyKeyFeedback = false
        }
    }
    DetailSection(title = stringResource(R.string.contacts_detail_technical)) {
        DetailInfoItem(
            headline = stringResource(R.string.contacts_detail_public_key),
            supporting = contact.publicKeyHex,
            icon = AppIcons.Lock,
            monospace = true,
            headlineColor = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        DetailActionItem(
            headline = stringResource(
                if (showCopyKeyFeedback) R.string.contacts_qr_copied else R.string.contacts_qr_copy,
            ),
            icon = AppIcons.ContentCopy,
            enabled = !showCopyKeyFeedback,
            onClick = {
                scope.launch {
                    clipboard.setClipEntry(
                        plainTextClipEntry(ContactShareContent.compactPublicKeyHex(contact.publicKey)),
                    )
                    haptics.success()
                    showCopyKeyFeedback = true
                }
            },
        )
        DetailInfoItem(
            headline = stringResource(R.string.contacts_detail_type),
            supporting = typeLabel,
            icon = AppIcons.Info,
        )
    }
}

@Composable
internal fun ContactNicknameSaveButton(isSavingNickname: Boolean, onSaveNickname: () -> Unit) {
    FilledTonalButton(
        onClick = onSaveNickname,
        enabled = !isSavingNickname,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    ) {
        Text(stringResource(R.string.contacts_common_save))
    }
}

@Composable
internal fun ContactClearMessagesRow(headline: String, isClearingMessages: Boolean, onClearMessages: () -> Unit) {
    DetailActionItem(
        headline = headline,
        icon = AppIcons.Delete,
        onClick = onClearMessages,
        destructive = true,
        tonalSurface = false,
        enabled = !isClearingMessages,
    )
}

@Composable
internal fun ContactDetailDangerSection(
    actionFlags: ContactDetailLogic.ActionFlags,
    isBlocked: Boolean,
    allowDelete: Boolean,
    typeLabel: String,
    enablement: ContactDetailLogic.ActionEnablement,
    radioHint: String?,
    isClearingMessages: Boolean,
    onRequestBlock: () -> Unit,
    onClearMessages: () -> Unit,
    onDelete: () -> Unit,
) {
    val deleteLabel = stringResource(R.string.contacts_detail_delete_type, typeLabel)
    val blockLabel = if (isBlocked) {
        stringResource(R.string.contacts_detail_unblock_contact)
    } else {
        stringResource(R.string.contacts_detail_block_contact)
    }
    DetailSection(
        title = stringResource(R.string.contacts_detail_danger_zone),
        danger = true,
    ) {
        if (actionFlags.block) {
            DetailActionItem(
                headline = blockLabel,
                icon = blockToggleIcon(isBlocked),
                enabled = enablement.block,
                onClick = onRequestBlock,
                destructive = !isBlocked,
                radioHint = radioHint,
                tonalSurface = false,
            )
        }
        if (actionFlags.clearMessages) {
            ContactClearMessagesRow(
                headline = stringResource(R.string.contacts_detail_clear_messages),
                isClearingMessages = isClearingMessages,
                onClearMessages = onClearMessages,
            )
        }
        if (allowDelete) {
            DetailActionItem(
                headline = deleteLabel,
                icon = AppIcons.Delete,
                enabled = enablement.delete,
                onClick = onDelete,
                destructive = true,
                radioHint = radioHint,
                tonalSurface = false,
            )
        }
    }
}

private val MINI_MAP_HEIGHT = 180.dp

@Composable
internal fun ContactDetailLocationSection(
    contact: ContactDto,
    isOffline: Boolean,
    onExpandMap: () -> Unit,
    onOpenInMaps: (() -> Unit)?,
) {
    val mapAppearance = LocalMapColorSchemePreference.current
    val miniPoint = remember(contact.id, contact.latitude, contact.longitude, contact.contactType) {
        ContactDetailLogic.miniMapPoint(contact)
    }
    val miniCamera = remember(contact.latitude, contact.longitude) {
        ContactDetailLogic.miniMapCamera(contact.latitude, contact.longitude)
    }
    if (contact.hasLocation && miniPoint != null) {
        DetailSection(title = stringResource(R.string.contacts_detail_location)) {
            MapLibreHost(
                points = listOf(miniPoint),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(MINI_MAP_HEIGHT)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .clip(MaterialTheme.shapes.medium),
                colorSchemePreference = mapAppearance,
                initialCamera = miniCamera,
                isOffline = isOffline,
                interactive = false,
                showLabels = false,
                onMapClick = { _: LatLng -> onExpandMap() },
                onPointClick = { _: String -> onExpandMap() },
            )
            DetailInfoItem(
                headline = stringResource(R.string.contacts_detail_coordinates),
                supporting = formatCoordinates(contact.latitude, contact.longitude),
                icon = AppIcons.LocationOn,
            )
            MaidenheadLocator.encode(
                contact.latitude,
                contact.longitude,
                MaidenheadLocator.Precision.SUBSQUARE,
            )?.let { square ->
                MaidenheadGridSquareRow(square = square, leadingIcon = AppIcons.GridOn)
            }
            if (onOpenInMaps != null) {
                DetailActionItem(
                    headline = stringResource(R.string.contacts_detail_open_in_maps),
                    icon = AppIcons.Map,
                    onClick = onOpenInMaps,
                )
            }
        }
    }
}

@Composable
internal fun ContactDetailPathSection(
    contact: ContactDto,
    resolveHopName: (ByteArray) -> String?,
    isDiscoveringPath: Boolean,
    discoverySecondsRemaining: Int?,
    onCancelDiscovery: (() -> Unit)?,
    enablement: ContactDetailLogic.ActionEnablement,
    onDiscoverPath: () -> Unit,
    onResetPath: () -> Unit,
    onEditPath: () -> Unit,
    radioHint: String?,
    pathStatus: String?,
    inboundHopCount: Int? = null,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val pathFooter = if (contact.isFloodRouted) {
        stringResource(R.string.contacts_detail_flood_footer)
    } else {
        stringResource(R.string.contacts_detail_path_footer)
    }
    val routeLabel = contact.routeKind(inboundHopCount = inboundHopCount).label()
    DetailSection(
        title = stringResource(R.string.contacts_detail_outbound_path),
        footer = pathFooter,
    ) {
        val isRoutePopulated = !contact.isFloodRouted && contact.pathHopCount > 0
        val pathDisplay = if (isRoutePopulated) {
            contact.pathString(resolveHopName)
        } else {
            routeLabel
        }
        val routeA11y = pathAccessibilityLabel(
            isFloodRouted = contact.isFloodRouted,
            pathHopCount = contact.pathHopCount,
            pathDisplay = pathDisplay,
            copy = PathAccessibilityCopy(
                floodLabel = stringResource(R.string.contacts_detail_route_flood),
                directLabel = stringResource(R.string.contacts_detail_route_direct),
                prefixTemplate = stringResource(R.string.contacts_detail_route_prefix),
            ),
        )
        val copyRouteLabel = stringResource(R.string.contacts_detail_copy_route)
        val routeIDPrefixes = contact.pathHops.joinToString(separator = ",") { it.hex }
        val copyRoute: () -> Unit = {
            scope.launch {
                clipboard.setClipEntry(plainTextClipEntry(routeIDPrefixes))
            }
        }
        DetailInfoItem(
            headline = stringResource(R.string.contacts_detail_route),
            supporting = pathDisplay,
            icon = AppIcons.Timeline,
            monospace = true,
            headlineColor = MaterialTheme.colorScheme.onSurfaceVariant,
            supportingContent = if (isRoutePopulated) {
                {
                    PathHopChipRow(
                        hops = contact.pathHops.map { hop -> resolveHopName(hop.raw) ?: hop.hex },
                    )
                }
            } else {
                null
            },
            modifier = Modifier.semantics(mergeDescendants = true) {
                contentDescription = routeA11y
                if (isRoutePopulated) {
                    customActions = listOf(
                        CustomAccessibilityAction(copyRouteLabel) {
                            copyRoute()
                            true
                        },
                    )
                }
            },
        )
        if (isRoutePopulated) {
            DetailActionItem(
                headline = copyRouteLabel,
                icon = AppIcons.ContentCopy,
                onClick = copyRoute,
            )
        }
        if (!contact.isFloodRouted) {
            DetailInfoItem(
                headline = stringResource(R.string.contacts_detail_hops_away),
                supporting = contact.pathHopCount.toString(),
                icon = AppIcons.Route,
                headlineColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (isDiscoveringPath) {
            DiscoveringPathRow(
                secondsRemaining = discoverySecondsRemaining,
                onCancel = onCancelDiscovery,
            )
        } else {
            DetailActionItem(
                headline = stringResource(R.string.contacts_detail_discover_path),
                icon = AppIcons.CellTower,
                enabled = enablement.discoverPath,
                onClick = onDiscoverPath,
                radioHint = radioHint,
            )
        }
        DetailActionItem(
            headline = stringResource(R.string.contacts_detail_edit_path),
            icon = AppIcons.Edit,
            enabled = enablement.editPath,
            onClick = onEditPath,
            radioHint = radioHint,
        )
        DetailActionItem(
            headline = stringResource(R.string.contacts_detail_reset_path),
            icon = AppIcons.Sync,
            enabled = enablement.resetPath,
            onClick = onResetPath,
            radioHint = radioHint,
        )
        pathStatus?.takeIf { it != "ok" }?.let { err ->
            Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

internal fun formatCoordinates(latitude: Double, longitude: Double): String =
    "${formatRounded5(latitude)}, ${formatRounded5(longitude)}"

@Composable
internal fun DetailSection(
    title: String?,
    danger: Boolean = false,
    footer: String? = null,
    content: @Composable () -> Unit,
) {
    if (danger) {
        Column(
            modifier = Modifier.padding(horizontal = SECTION_HORIZONTAL, vertical = SECTION_GAP),
        ) {
            if (title != null) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 4.dp, bottom = 8.dp, top = 4.dp),
                )
            }
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f),
                ),
                shape = MaterialTheme.shapes.extraLarge,
            ) {
                content()
            }
            if (footer != null) {
                PreferenceHubFooter(
                    footer,
                    applyHorizontalPadding = false,
                )
            }
        }
    } else {
        Column(modifier = Modifier.padding(vertical = SECTION_GAP)) {
            PreferenceHubCard(
                title = title,
            ) {
                content()
            }
            if (footer != null) {
                PreferenceHubFooter(footer)
            }
        }
    }
}

@Composable
internal fun detailListColors() = ListItemDefaults.colors(
    containerColor = Color.Transparent,
)

@Composable
internal fun DetailInfoItem(
    headline: String,
    supporting: String,
    @DrawableRes icon: Int,
    modifier: Modifier = Modifier,
    monospace: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    supportingColor: Color? = null,
    supportingContent: (@Composable () -> Unit)? = null,
    besideLabel: Boolean = false,
    headlineColor: Color? = null,
) {
    val valueColor = supportingColor ?: MaterialTheme.colorScheme.onSurfaceVariant
    val value: @Composable () -> Unit = {
        Text(
            text = supporting,
            style = if (monospace) {
                MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
            } else {
                MaterialTheme.typography.bodyMedium
            },
            color = valueColor,
            maxLines = when {
                monospace -> 3
                besideLabel -> 1
                else -> 2
            },
            overflow = TextOverflow.Ellipsis,
        )
    }
    val endSlot: (@Composable () -> Unit)? = when {
        besideLabel && trailing != null -> {
            val endAction = trailing
            {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    value()
                    endAction()
                }
            }
        }
        besideLabel -> value
        else -> trailing
    }
    ListItem(
        supportingContent = when {
            besideLabel -> supportingContent
            supportingContent != null -> supportingContent
            else -> value
        },
        leadingContent = {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = endSlot,
        colors = detailListColors(),
        modifier = modifier,
    ) {
        Text(text = headline, color = headlineColor ?: Color.Unspecified)
    }
}

@Composable
internal fun DetailActionItem(
    headline: String,
    @DrawableRes icon: Int,
    onClick: () -> Unit,
    enabled: Boolean = true,
    destructive: Boolean = false,
    tonalSurface: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    radioHint: String? = null,
    supporting: String? = null,
) {
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_ALPHA)
        destructive -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurface
    }
    val iconTint = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DISABLED_ALPHA)
        destructive -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val container = if (tonalSurface) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        androidx.compose.ui.graphics.Color.Transparent
    }
    ListItem(
        leadingContent = {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                tint = iconTint,
            )
        },
        supportingContent = supporting?.let { text ->
            {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor,
                )
            }
        },
        trailingContent = trailing?.let { slot ->
            {
                if (enabled) {
                    slot()
                } else {
                    Box(Modifier.alpha(DISABLED_ALPHA)) { slot() }
                }
            }
        },
        colors = ListItemDefaults.colors(containerColor = container),
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (radioHint != null) {
                    Modifier.semantics { stateDescription = radioHint }
                } else {
                    Modifier
                },
            )
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Text(text = headline, color = contentColor)
    }
}

@Composable
internal fun ContactDetailUtilitySection(
    contact: ContactDto,
    actionFlags: ContactDetailLogic.ActionFlags,
    enablement: ContactDetailLogic.ActionEnablement,
    radioHint: String?,
    onJoinRoom: (() -> Unit)?,
    onShowTelemetry: (() -> Unit)?,
    onShowSavedHistory: (() -> Unit)?,
    onManagement: (() -> Unit)?,
    onToggleFavorite: () -> Unit,
    onShare: () -> Unit,
    shareAdvertBusy: Boolean,
    shareAdvertSuccess: Boolean,
    shareAdvertError: String?,
    onShareViaAdvert: () -> Unit,
    onPing: (() -> Unit)?,
    isPinging: Boolean,
    pingResult: ContactPingResult?,
    onRemoteCli: (() -> Unit)? = null,
    isVContact: Boolean = false,
    onToggleWatchlist: (() -> Unit)? = null,
) {
    val favoriteLabel = stringResource(R.string.contacts_detail_favorite)
    DetailSection(title = null) {
        if (actionFlags.joinRoom && onJoinRoom != null) {
            DetailActionItem(
                headline = stringResource(R.string.contacts_detail_join_room),
                icon = AppIcons.MeetingRoom,
                enabled = enablement.joinRoom,
                onClick = onJoinRoom,
                radioHint = radioHint,
            )
        }
        if (onShowTelemetry != null) {
            DetailActionItem(
                headline = stringResource(R.string.contacts_detail_telemetry),
                icon = AppIcons.ShowChart,
                enabled = enablement.telemetry,
                onClick = onShowTelemetry,
                radioHint = radioHint,
            )
        }
        if (onShowSavedHistory != null) {
            DetailActionItem(
                headline = stringResource(R.string.contacts_detail_saved_history),
                icon = AppIcons.History,
                onClick = onShowSavedHistory,
            )
        }
        if (onRemoteCli != null) {
            DetailActionItem(
                headline = stringResource(R.string.contacts_detail_remote_cli),
                icon = AppIcons.Terminal,
                enabled = enablement.telemetry,
                onClick = onRemoteCli,
                radioHint = radioHint,
            )
        }
        if (actionFlags.management && onManagement != null) {
            DetailActionItem(
                headline = stringResource(R.string.contacts_detail_management),
                icon = AppIcons.SettingsSelected,
                enabled = enablement.management,
                onClick = onManagement,
                radioHint = radioHint,
            )
        }
        ContactDetailPingRow(
            onPing = onPing,
            enablement = enablement,
            radioHint = radioHint,
            isPinging = isPinging,
            pingResult = pingResult,
        )
        DetailActionItem(
            headline = stringResource(R.string.contacts_detail_share_contact),
            icon = AppIcons.Share,
            onClick = onShare,
        )
        ContactDetailShareAdvertRow(
            enablement = enablement,
            radioHint = radioHint,
            shareAdvertBusy = shareAdvertBusy,
            shareAdvertSuccess = shareAdvertSuccess,
            shareAdvertError = shareAdvertError,
            onShareViaAdvert = onShareViaAdvert,
        )
        ContactDetailWatchlistRow(
            contact = contact,
            isVContact = isVContact,
            enablement = enablement,
            radioHint = radioHint,
            onToggleWatchlist = onToggleWatchlist,
        )
        ContactDetailFavoriteRow(
            contact = contact,
            isVContact = isVContact,
            enablement = enablement,
            radioHint = radioHint,
            favoriteLabel = favoriteLabel,
            onToggleFavorite = onToggleFavorite,
        )
    }
}

@Composable
private fun ContactDetailWatchlistRow(
    contact: ContactDto,
    isVContact: Boolean,
    enablement: ContactDetailLogic.ActionEnablement,
    radioHint: String?,
    onToggleWatchlist: (() -> Unit)?,
) {
    val supportsWatchlist = contact.supportsWatchlist()
    val showWatchlistAction = onToggleWatchlist != null && ((supportsWatchlist && !isVContact) || contact.isMyNode)
    if (!showWatchlistAction) return
    val showAddWatchlistExplanation = WatchlistFavoriteExplanation.shouldShowAddExplanation(
        supportsWatchlist = supportsWatchlist,
        isMyNode = contact.isMyNode,
        isVContact = isVContact,
    )
    val adding = !contact.isMyNode
    DetailActionItem(
        headline = stringResource(
            if (adding) {
                R.string.contacts_action_add_to_watchlist
            } else {
                R.string.contacts_action_remove_from_watchlist
            },
        ),
        supporting = if (adding && showAddWatchlistExplanation) {
            stringResource(R.string.contacts_watchlist_add_marks_favorite)
        } else {
            null
        },
        icon = AppIcons.CellTower,
        enabled = !adding || enablement.favorite,
        onClick = { onToggleWatchlist() },
        radioHint = if (adding) radioHint else null,
    )
}

@Composable
private fun ContactDetailFavoriteRow(
    contact: ContactDto,
    isVContact: Boolean,
    enablement: ContactDetailLogic.ActionEnablement,
    radioHint: String?,
    favoriteLabel: String,
    onToggleFavorite: () -> Unit,
) {
    val favoriteLocked = WatchlistFavoriteExplanation.locksFavorite(
        supportsWatchlist = contact.supportsWatchlist(),
        isMyNode = contact.isMyNode,
        isFavorite = contact.isFavorite,
        isVContact = isVContact,
    )
    val favoriteEnabled = enablement.favorite && !favoriteLocked
    val favoriteLockedHint = if (favoriteLocked) {
        stringResource(R.string.localizable_error_contact_service_remove_from_watchlist_before_unfavorite)
    } else {
        null
    }
    val favoriteHint = favoriteLockedHint ?: radioHint
    val favoriteContentColor = if (favoriteEnabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_ALPHA)
    }
    val favoriteIconTint = if (favoriteEnabled) {
        contactDetailFavoriteRole(contact.isFavorite).tint()
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DISABLED_ALPHA)
    }
    ListItem(
        supportingContent = favoriteLockedHint?.let { hint ->
            {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        leadingContent = {
            Icon(
                painter = painterResource(contactDetailFavoriteIcon(contact.isFavorite)),
                contentDescription = null,
                tint = favoriteIconTint,
            )
        },
        trailingContent = {
            Switch(
                checked = contact.isFavorite,
                enabled = favoriteEnabled,
                onCheckedChange = null,
                modifier = Modifier.clearAndSetSemantics {},
            )
        },
        colors = detailListColors(),
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (!favoriteEnabled && favoriteHint != null) {
                    Modifier.semantics { stateDescription = favoriteHint }
                } else {
                    Modifier
                },
            )
            .toggleable(
                value = contact.isFavorite,
                enabled = favoriteEnabled,
                role = Role.Switch,
                onValueChange = { onToggleFavorite() },
            ),
    ) { Text(favoriteLabel, color = favoriteContentColor) }
}

@Composable
private fun ContactDetailShareAdvertRow(
    enablement: ContactDetailLogic.ActionEnablement,
    radioHint: String?,
    shareAdvertBusy: Boolean,
    shareAdvertSuccess: Boolean,
    shareAdvertError: String?,
    onShareViaAdvert: () -> Unit,
) {
    DetailActionItem(
        headline = stringResource(R.string.contacts_detail_share_via_advert),
        icon = AppIcons.CellTower,
        enabled = enablement.shareViaAdvert,
        onClick = onShareViaAdvert,
        radioHint = radioHint,
        trailing = when {
            shareAdvertBusy -> {
                {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }
            shareAdvertSuccess -> {
                {
                    Icon(
                        painter = painterResource(AppIcons.CheckCircle),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            else -> null
        },
    )
    if (shareAdvertError != null) {
        Text(
            text = shareAdvertError,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun ContactDetailPingRow(
    onPing: (() -> Unit)?,
    enablement: ContactDetailLogic.ActionEnablement,
    radioHint: String?,
    isPinging: Boolean,
    pingResult: ContactPingResult?,
) {
    if (onPing != null) {
        DetailActionItem(
            headline = stringResource(R.string.contacts_detail_ping),
            icon = AppIcons.WifiTethering,
            enabled = enablement.ping,
            onClick = onPing,
            radioHint = radioHint,
            trailing = if (isPinging) {
                {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                }
            } else {
                null
            },
        )
        pingResult?.let { result ->
            PingResultRow(
                result = result,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

internal fun editableContactAvatarContentDescription(displayName: String, actionLabel: String): String =
    "$displayName, $actionLabel"

// Returns false for the radio's virtual local CLI or loopback V-contact; deleting it disables the firmware CLI.
internal fun allowDeleteContact(
    selfPublicKey: ByteArray?,
    contactPublicKey: ByteArray,
    isVirtualLocalCli: Boolean = false,
): Boolean = !isVirtualLocalCli && (selfPublicKey?.let { !VContactIdentity.isVContact(contactPublicKey, it) } ?: true)

internal fun shareAdvertFailureMessage(
    error: Throwable,
    shareUnavailable: String,
    contactErrorText: (Throwable) -> String?,
    errorOccurred: String,
): String = if (error is ContactServiceError.ShareContactUnavailable) {
    shareUnavailable
} else {
    contactErrorText(error) ?: errorOccurred
}

internal fun resolvedHopName(state: PathEditState?, hash: ByteArray): String? =
    state?.let { HopResolution.resolveName(hash, it.allContacts, it.discoveredNodes) }

internal fun <T> callbackWith(value: T, callback: ((T) -> Unit)?): (() -> Unit)? = callback?.let { { it(value) } }

internal fun blockedContactToggle(isBlocked: Boolean, unblock: () -> Unit, confirm: () -> Unit) {
    if (isBlocked) unblock() else confirm()
}

internal fun pathCommandBusy(pathBusy: Boolean, isSettingPath: Boolean): Boolean = pathBusy || isSettingPath

internal fun cancelDiscoveryAction(pathViewModel: PathManagementViewModel?): (() -> Unit)? =
    pathViewModel?.let { viewModel -> { viewModel.cancelDiscovery() } }

@DrawableRes
internal fun contactDetailFavoriteIcon(isFavorite: Boolean): Int =
    if (isFavorite) AppIcons.Star else AppIcons.StarBorder

internal fun contactDetailFavoriteRole(isFavorite: Boolean): SignalChromeRole =
    if (isFavorite) FAVORITE_STAR_ROLE else SignalChromeRole.MUTED

internal fun CoroutineScope.launchAvatarPick(
    isSaving: Boolean,
    picked: ByteArray,
    onPending: (Pair<ByteArray, ImageBitmap>) -> Unit,
    onInvalid: () -> Unit,
    computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    if (isSaving) return
    launch {
        val pending = withContext(computeDispatcher) {
            val downsampled = downsampleAvatarForCrop(picked) ?: return@withContext null
            val image = decodeAvatarImage(downsampled) ?: return@withContext null
            downsampled to image
        }
        if (pending != null) onPending(pending) else onInvalid()
    }
}

@Composable
internal fun DiscoveringPathRow(secondsRemaining: Int?, onCancel: (() -> Unit)?) {
    ListItem(
        supportingContent = secondsRemaining?.takeIf { it > 0 }?.let { remaining ->
            {
                Text(
                    text = stringResource(R.string.contacts_detail_seconds_remaining, remaining),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        leadingContent = {
            Icon(
                painter = painterResource(AppIcons.Sensors),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp))
                onCancel?.let {
                    CloseIconButton(
                        onClick = it,
                        contentDescription = stringResource(R.string.android_localizable_common_close),
                    )
                }
            }
        },
        colors = detailListColors(),
    ) { Text(stringResource(R.string.contacts_detail_discovering_path)) }
}
