package one.meshcore.map.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ui.conversationTimestampLabel
import one.meshcore.contact.ContactPingResult
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactServiceError
import one.meshcore.contact.WatchlistFavoriteExplanation
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.contact.hasLocation
import one.meshcore.contact.heardOnAirSeconds
import one.meshcore.contact.isFloodRouted
import one.meshcore.contact.pathHopCount
import one.meshcore.contact.pingAnnouncement
import one.meshcore.contact.removeContact
import one.meshcore.contact.removeLocalContact
import one.meshcore.contact.setContactFavorite
import one.meshcore.contact.supportsWatchlist
import one.meshcore.contact.ui.PingResultRow
import one.meshcore.core.resources.R
import one.meshcore.map.MaidenheadLocator
import one.meshcore.map.formatFixed6
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toSpacedUppercaseHex
import one.meshcore.ui.AcknowledgedAlertDialog
import one.meshcore.ui.ButtonProgressIndicator
import one.meshcore.ui.ConfirmAlertDialog
import one.meshcore.ui.FAVORITE_STAR_ROLE
import one.meshcore.ui.McModalBottomSheet
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.icons.mapFavoriteToggleIcon
import one.meshcore.ui.rememberAccessibilityAnnouncer
import one.meshcore.ui.tint

private val SHEET_H_PADDING = PreferenceHubHorizontalPadding
private val SHEET_V_PADDING = 8.dp
private val ACTION_GAP = 8.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MapContactDetailSheet(
    contact: ContactDto,
    nowEpochSeconds: Long,
    isRadioReady: Boolean,
    isVContact: Boolean,
    contactService: () -> ContactService?,
    errorText: (Throwable) -> String,
    onDismiss: () -> Unit,
    onMessage: () -> Unit,
    onShowTelemetry: () -> Unit,
    onManagement: () -> Unit,
    onJoinRoom: () -> Unit,
    onZeroHopPing: (suspend (ContactDto) -> ContactPingResult)?,
) {
    val sheetStateData = rememberMapContactDetailSheetState(
        contact = contact,
        contactService = contactService,
        errorText = errorText,
        onZeroHopPing = onZeroHopPing,
        onDismiss = onDismiss,
    )
    val typeLabel = mapNodeKindLabel(contact.contactType)
    val radioHint = mapContactRadioHint(
        isRadioReady = isRadioReady,
        hint = stringResource(R.string.localizable_accessibility_requires_radio_connection),
    )
    val removeFavoriteLabel = stringResource(R.string.contacts_detail_remove_from_favorites)
    val addFavoriteLabel = stringResource(R.string.contacts_detail_add_to_favorites)
    val pingSuccessAnnouncement = stringResource(R.string.contacts_detail_ping_success_announcement)
    val pingFailureAnnouncement = stringResource(R.string.contacts_detail_ping_failure_announcement)
    val pingAnnouncer = rememberAccessibilityAnnouncer()
    LaunchedEffect(sheetStateData.pingResult) {
        announcePingResult(
            result = sheetStateData.pingResult,
            successTemplate = pingSuccessAnnouncement,
            failureMessage = pingFailureAnnouncement,
            announce = pingAnnouncer::announce,
        )
    }

    McModalBottomSheet(onDismiss = onDismiss) { sheetDismiss ->
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(top = SHEET_V_PADDING, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(ACTION_GAP),
        ) {
            Text(
                text = contact.displayName,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = SHEET_H_PADDING),
            )
            Column(
                verticalArrangement = Arrangement.spacedBy(ACTION_GAP),
            ) {
                PreferenceHubSegmentedGroup(
                    title = stringResource(R.string.map_detail_section_contact_info),
                ) {
                    row {
                        val nameFigure = contact.displayName
                        ListItem(
                            supportingContent = {
                                Text(
                                    text = nameFigure,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(text = stringResource(R.string.map_detail_name))
                        }
                    }
                    row {
                        ListItem(
                            supportingContent = {
                                Text(
                                    text = typeLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(text = stringResource(R.string.map_detail_type))
                        }
                    }
                    row { MapFavoriteStatusRow(isFavorite = sheetStateData.isFavorite) }
                    row {
                        MapTimestampRow(
                            label = stringResource(R.string.map_detail_last_heard),
                            timestamp = contact.heardOnAirSeconds,
                            nowEpochSeconds = nowEpochSeconds,
                            skipNonPositive = false,
                        )
                    }
                    row {
                        MapTimestampRow(
                            label = stringResource(R.string.map_detail_last_advert),
                            timestamp = contact.lastAdvertTimestamp,
                            nowEpochSeconds = nowEpochSeconds,
                            skipNonPositive = true,
                        )
                    }
                    row {
                        ListItem(
                            supportingContent = {
                                Text(
                                    text = contact.publicKey.toSpacedUppercaseHex(),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(R.string.map_detail_public_key),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                MapLocationSection(
                    hasLocation = contact.hasLocation,
                    latitude = contact.latitude,
                    longitude = contact.longitude,
                )

                val pathCopy = mapOutboundPathCopy(
                    isFloodRouted = contact.isFloodRouted,
                    hopCount = contact.pathHopCount,
                    labels = MapOutboundPathLabels(
                        routingLabel = stringResource(R.string.map_detail_routing),
                        floodValue = stringResource(R.string.map_detail_routing_flood),
                        pathLengthLabel = stringResource(R.string.map_detail_path_length),
                        hopSingular = stringResource(R.string.map_detail_hop_singular),
                        hopsTemplate = stringResource(R.string.map_detail_hops),
                        hopCountLabel = pluralStringResource(
                            R.plurals.android_map_detail_hops,
                            contact.pathHopCount,
                            contact.pathHopCount,
                        ),
                    ),
                )
                PreferenceHubCard(
                    title = stringResource(R.string.map_detail_section_outbound_path),
                ) {
                    ListItem(
                        supportingContent = {
                            Text(
                                text = pathCopy.value,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(text = pathCopy.label)
                    }
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = SHEET_H_PADDING),
                verticalArrangement = Arrangement.spacedBy(ACTION_GAP),
            ) {
                MapContactTypeActions(
                    type = contact.contactType,
                    isRadioReady = isRadioReady,
                    radioHint = radioHint,
                    isPinging = sheetStateData.isPinging,
                    pingResult = sheetStateData.pingResult,
                    onShowTelemetry = onShowTelemetry,
                    onManagement = onManagement,
                    onJoinRoom = onJoinRoom,
                    onMessage = onMessage,
                    onPing = sheetStateData::ping,
                )

                val favoriteLocked = WatchlistFavoriteExplanation.locksFavorite(
                    supportsWatchlist = contact.supportsWatchlist(),
                    isMyNode = contact.isMyNode,
                    isFavorite = sheetStateData.isFavorite,
                    isVContact = isVContact,
                )
                val favoriteLockedMessage = if (favoriteLocked) {
                    stringResource(R.string.localizable_error_contact_service_remove_from_watchlist_before_unfavorite)
                } else {
                    null
                }
                MapSheetActionButton(
                    text = mapFavoriteActionText(
                        isFavorite = sheetStateData.isFavorite,
                        removeLabel = removeFavoriteLabel,
                        addLabel = addFavoriteLabel,
                    ),
                    enabled = mapSheetActionEnabled(isRadioReady, sheetStateData.isTogglingFavorite) &&
                        !favoriteLocked,
                    radioHint = favoriteLockedMessage ?: radioHint,
                    outlined = true,
                    leadingIcon = mapIconUnlessBusy(
                        sheetStateData.isTogglingFavorite,
                        mapFavoriteToggleIcon(sheetStateData.isFavorite),
                    ),
                    trailing = MapFavoriteTrailing(sheetStateData.isTogglingFavorite),
                    onClick = sheetStateData::toggleFavorite,
                )
                if (favoriteLockedMessage != null) {
                    Text(
                        text = favoriteLockedMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                MapDeleteContactButton(
                    isVContact = isVContact,
                    enabled = mapSheetActionEnabled(isRadioReady, sheetStateData.isDeleting),
                    radioHint = radioHint,
                    isDeleting = sheetStateData.isDeleting,
                    onClick = { sheetStateData.showDeleteConfirm = true },
                )
            }
        }
    }

    MapDeleteConfirmDialog(
        show = sheetStateData.showDeleteConfirm,
        title = stringResource(R.string.contacts_detail_alert_delete_title, typeLabel),
        message = stringResource(
            R.string.contacts_detail_alert_delete_message,
            contact.displayName,
        ),
        onDismiss = { sheetStateData.showDeleteConfirm = false },
        onConfirm = sheetStateData::confirmDelete,
    )
    MapContactErrorDialog(message = sheetStateData.errorMessage, onDismiss = { sheetStateData.errorMessage = null })
}

@Composable
private fun mapNodeKindLabel(type: ContactType): String = stringResource(
    when (type) {
        ContactType.CHAT -> R.string.map_node_kind_chat_contact
        ContactType.REPEATER -> R.string.map_node_kind_repeater
        ContactType.ROOM -> R.string.map_node_kind_room
        ContactType.SENSOR -> R.string.map_node_kind_sensor
    },
)

@Composable
internal fun MapSheetActionButton(
    text: String,
    enabled: Boolean,
    radioHint: String?,
    onClick: () -> Unit,
    outlined: Boolean = false,
    @DrawableRes leadingIcon: Int? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val modifier = Modifier
        .fillMaxWidth()
        .then(
            if (radioHint != null) {
                Modifier.semantics { stateDescription = radioHint }
            } else {
                Modifier
            },
        )
    val label: @Composable () -> Unit = {
        Row(
            horizontalArrangement = Arrangement.spacedBy(ACTION_GAP),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leadingIcon != null) {
                Icon(painter = painterResource(leadingIcon), contentDescription = null)
            }
            Text(text)
            trailing?.invoke()
        }
    }
    if (outlined) {
        OutlinedButton(onClick = onClick, enabled = enabled, modifier = modifier, content = { label() })
    } else {
        Button(onClick = onClick, enabled = enabled, modifier = modifier, content = { label() })
    }
}

internal fun mapContactRadioHint(isRadioReady: Boolean, hint: String): String? = if (isRadioReady) null else hint

internal fun mapSheetActionEnabled(isRadioReady: Boolean, busy: Boolean): Boolean = isRadioReady && !busy

internal fun mapFavoriteActionText(isFavorite: Boolean, removeLabel: String, addLabel: String): String =
    if (isFavorite) removeLabel else addLabel

internal fun <T> mapIconUnlessBusy(busy: Boolean, icon: T): T? = if (busy) null else icon

internal fun mapTimestampSeconds(timestamp: Long?, skipNonPositive: Boolean): Long? {
    val seconds = timestamp ?: return null
    return if (skipNonPositive && seconds <= 0L) null else seconds
}

internal fun announcePingResult(
    result: ContactPingResult?,
    successTemplate: String,
    failureMessage: String,
    announce: (String) -> Unit,
) {
    val live = result ?: return
    announce(
        pingAnnouncement(
            result = live,
            successTemplate = successTemplate,
            failureMessage = failureMessage,
        ),
    )
}

internal data class MapActionCallbacks(
    val onStarted: () -> Unit,
    val onSuccess: () -> Unit,
    val onFailure: (Throwable) -> Unit,
    val onFinished: () -> Unit,
)

@Suppress("TooGenericExceptionCaught")
internal fun launchMapContactAction(
    apply: (suspend () -> Unit)?,
    scope: CoroutineScope,
    callbacks: MapActionCallbacks,
): Job? {
    val action = apply ?: return null
    callbacks.onStarted()
    return scope.launch {
        try {
            action()
            callbacks.onSuccess()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            callbacks.onFailure(error)
        } finally {
            callbacks.onFinished()
        }
    }
}

internal data class MapZeroHopPing(
    val ping: (suspend (ContactDto) -> ContactPingResult)?,
    val isPinging: Boolean,
    val contact: ContactDto,
    val onStart: () -> Unit,
    val onResult: (ContactPingResult) -> Unit,
)

internal fun launchMapZeroHopPing(request: MapZeroHopPing, scope: CoroutineScope): Job? {
    val ping = request.ping
    val job = if (ping != null && !request.isPinging) {
        request.onStart()
        scope.launch { request.onResult(ping(request.contact)) }
    } else {
        null
    }
    return job
}

internal suspend fun removeMapContactOrLocal(removeRemote: suspend () -> Unit, removeLocal: suspend () -> Unit) {
    try {
        removeRemote()
    } catch (_: ContactServiceError.ContactNotFound) {
        removeLocal()
    }
}

private val FAVORITE_ICON_SIZE = 18.dp
private val FAVORITE_STATUS_GAP = 4.dp
private val PING_PROGRESS_DP = 20.dp

@Composable
internal fun MapFavoriteStatusRow(isFavorite: Boolean) {
    if (!isFavorite) return
    ListItem(
        trailingContent = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(FAVORITE_STATUS_GAP),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(AppIcons.Star),
                    contentDescription = null,
                    tint = FAVORITE_STAR_ROLE.tint(),
                    modifier = Modifier.size(FAVORITE_ICON_SIZE),
                )
                Text(
                    text = stringResource(R.string.map_detail_favorite),
                    style = MaterialTheme.typography.bodyMedium,
                    color = FAVORITE_STAR_ROLE.tint(),
                )
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.map_detail_status)) }
}

@Composable
internal fun MapTimestampRow(label: String, timestamp: Long?, nowEpochSeconds: Long, skipNonPositive: Boolean) {
    val seconds = mapTimestampSeconds(timestamp, skipNonPositive) ?: return
    val timestampFigure = conversationTimestampLabel(seconds, nowEpochSeconds)
    ListItem(
        trailingContent = {
            Text(
                text = timestampFigure,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = label)
    }
}

@Composable
internal fun MapLocationSection(hasLocation: Boolean, latitude: Double, longitude: Double) {
    if (!hasLocation) return
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.map_detail_section_location),
    ) {
        row {
            val latitudeFigure = formatFixed6(latitude)
            ListItem(
                trailingContent = {
                    Text(
                        text = latitudeFigure,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.map_detail_latitude))
            }
        }
        row {
            val longitudeFigure = formatFixed6(longitude)
            ListItem(
                trailingContent = {
                    Text(
                        text = longitudeFigure,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = stringResource(R.string.map_detail_longitude))
            }
        }
        MaidenheadLocator.encode(latitude, longitude, MaidenheadLocator.Precision.SUBSQUARE)?.let { square ->
            row {
                MaidenheadGridSquareRow(square = square)
            }
        }
    }
}

@Composable
internal fun MapContactTypeActions(
    type: ContactType,
    isRadioReady: Boolean,
    radioHint: String?,
    isPinging: Boolean,
    pingResult: ContactPingResult?,
    onShowTelemetry: () -> Unit,
    onManagement: () -> Unit,
    onJoinRoom: () -> Unit,
    onMessage: () -> Unit,
    onPing: () -> Unit,
) {
    when (type) {
        ContactType.REPEATER, ContactType.SENSOR -> {
            MapSheetActionButton(
                text = stringResource(R.string.map_detail_action_telemetry),
                enabled = isRadioReady,
                radioHint = radioHint,
                onClick = onShowTelemetry,
            )
            MapSheetActionButton(
                text = stringResource(R.string.map_detail_action_management),
                enabled = isRadioReady,
                radioHint = radioHint,
                onClick = onManagement,
                outlined = true,
            )
            if (type == ContactType.REPEATER) {
                PingBlock(
                    isRadioReady = isRadioReady,
                    radioHint = radioHint,
                    isPinging = isPinging,
                    pingResult = pingResult,
                    onPing = onPing,
                )
            }
        }
        ContactType.ROOM -> {
            MapSheetActionButton(
                text = stringResource(R.string.map_detail_action_join_room),
                enabled = isRadioReady,
                radioHint = radioHint,
                onClick = onJoinRoom,
            )
            PingBlock(
                isRadioReady = isRadioReady,
                radioHint = radioHint,
                isPinging = isPinging,
                pingResult = pingResult,
                onPing = onPing,
            )
        }
        ContactType.CHAT -> MapSheetActionButton(
            text = stringResource(R.string.map_detail_action_send_message),
            enabled = isRadioReady,
            radioHint = radioHint,
            onClick = onMessage,
        )
    }
}

@Composable
internal fun MapFavoriteTrailing(busy: Boolean): (@Composable () -> Unit)? = if (busy) {
    {
        ButtonProgressIndicator(size = PING_PROGRESS_DP)
    }
} else {
    null
}

@Composable
internal fun MapDeleteContactButton(
    isVContact: Boolean,
    enabled: Boolean,
    radioHint: String?,
    isDeleting: Boolean,
    onClick: () -> Unit,
) {
    if (isVContact) return
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (radioHint != null) {
                    Modifier.semantics { stateDescription = radioHint }
                } else {
                    Modifier
                },
            ),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = MaterialTheme.colorScheme.error,
        ),
    ) {
        if (isDeleting) {
            ButtonProgressIndicator(size = PING_PROGRESS_DP)
        } else {
            Text(stringResource(R.string.contacts_common_delete))
        }
    }
}

@Composable
internal fun MapDeleteConfirmDialog(
    show: Boolean,
    title: String,
    message: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    if (!show) return
    ConfirmAlertDialog(
        title = title,
        message = message,
        confirmLabel = stringResource(R.string.contacts_common_delete),
        dismissLabel = stringResource(R.string.contacts_common_cancel),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

@Composable
internal fun MapContactErrorDialog(message: String?, onDismiss: () -> Unit) {
    val text = message ?: return
    AcknowledgedAlertDialog(
        title = stringResource(R.string.contacts_common_error),
        message = text,
        confirmLabel = stringResource(R.string.contacts_common_ok),
        onDismiss = onDismiss,
    )
}

@Composable
private fun PingBlock(
    isRadioReady: Boolean,
    radioHint: String?,
    isPinging: Boolean,
    pingResult: ContactPingResult?,
    onPing: () -> Unit,
) {
    MapSheetActionButton(
        text = stringResource(R.string.contacts_detail_ping),
        enabled = isRadioReady && !isPinging,
        radioHint = radioHint,
        outlined = true,
        trailing = if (isPinging) {
            {
                ButtonProgressIndicator(size = PING_PROGRESS_DP)
            }
        } else {
            null
        },
        onClick = onPing,
    )
    pingResult?.let { result ->
        PingResultRow(result = result)
    }
}

@Stable
internal class MapContactDetailSheetState(
    contact: ContactDto,
    private val scope: CoroutineScope,
    private val contactService: () -> ContactService?,
    private val errorText: (Throwable) -> String,
    private val onZeroHopPing: (suspend (ContactDto) -> ContactPingResult)?,
    private val onDismiss: () -> Unit,
) {
    var contact: ContactDto by mutableStateOf(contact)
    var isFavorite: Boolean by mutableStateOf(contact.isFavorite)
    var isTogglingFavorite: Boolean by mutableStateOf(false)
    var isPinging: Boolean by mutableStateOf(false)
    var pingResult: ContactPingResult? by mutableStateOf(null)
    var isDeleting: Boolean by mutableStateOf(false)
    var showDeleteConfirm: Boolean by mutableStateOf(false)
    var errorMessage: String? by mutableStateOf(null)

    fun syncFavorite(favorite: Boolean) {
        isFavorite = favorite
    }

    fun ping() {
        launchMapZeroHopPing(
            request = MapZeroHopPing(
                ping = onZeroHopPing,
                isPinging = isPinging,
                contact = contact,
                onStart = {
                    isPinging = true
                    pingResult = null
                },
                onResult = { result ->
                    pingResult = result
                    isPinging = false
                },
            ),
            scope = scope,
        )
    }

    fun toggleFavorite() {
        val next = !isFavorite
        launchMapContactAction(
            apply = contactService()?.favoriteApply(contact.id, next),
            scope = scope,
            callbacks = MapActionCallbacks(
                onStarted = { isTogglingFavorite = true },
                onSuccess = { isFavorite = next },
                onFailure = { error -> errorMessage = errorText(error) },
                onFinished = { isTogglingFavorite = false },
            ),
        )
    }

    fun confirmDelete() {
        showDeleteConfirm = false
        launchMapContactAction(
            apply = contactService()?.deleteApply(contact.radioID, contact.publicKey, contact.id),
            scope = scope,
            callbacks = MapActionCallbacks(
                onStarted = { isDeleting = true },
                onSuccess = onDismiss,
                onFailure = { error -> errorMessage = errorText(error) },
                onFinished = { isDeleting = false },
            ),
        )
    }
}

@Composable
internal fun rememberMapContactDetailSheetState(
    contact: ContactDto,
    contactService: () -> ContactService?,
    errorText: (Throwable) -> String,
    onZeroHopPing: (suspend (ContactDto) -> ContactPingResult)?,
    onDismiss: () -> Unit,
): MapContactDetailSheetState {
    val scope = rememberCoroutineScope()
    val state = remember(contact.id) {
        MapContactDetailSheetState(
            contact = contact,
            scope = scope,
            contactService = contactService,
            errorText = errorText,
            onZeroHopPing = onZeroHopPing,
            onDismiss = onDismiss,
        )
    }
    LaunchedEffect(contact) { state.contact = contact }
    LaunchedEffect(contact.isFavorite) { state.syncFavorite(contact.isFavorite) }
    return state
}

internal fun mapOutboundPathCopy(
    isFloodRouted: Boolean,
    hopCount: Int,
    labels: MapOutboundPathLabels,
): MapOutboundPathCopy = if (isFloodRouted) {
    MapOutboundPathCopy(label = labels.routingLabel, value = labels.floodValue)
} else {
    val hops = labels.hopCountLabel ?: if (hopCount == 1) {
        labels.hopSingular
    } else {
        formatTemplate(labels.hopsTemplate, listOf(hopCount))
    }
    MapOutboundPathCopy(label = labels.pathLengthLabel, value = hops)
}

internal fun ContactService.favoriteApply(contactId: Uuid, nextFavorite: Boolean): suspend () -> Unit =
    { setContactFavorite(contactId, nextFavorite) }

internal fun ContactService.deleteApply(radioId: Uuid, publicKey: ByteArray, contactId: Uuid): suspend () -> Unit = {
    removeMapContactOrLocal(
        removeRemote = { removeContact(radioId, publicKey) },
        removeLocal = { removeLocalContact(contactId, publicKey) },
    )
}
