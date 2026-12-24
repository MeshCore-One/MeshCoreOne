package one.meshcore.ui

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import one.meshcore.battery.BatteryDisplay
import one.meshcore.connection.BleAvailability
import one.meshcore.connection.BleScanController
import one.meshcore.connection.ConnectionActions
import one.meshcore.connection.ConnectionAlert
import one.meshcore.connection.PairingFailureKind
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.StatusPillState
import one.meshcore.connection.TransportType
import one.meshcore.core.resources.R
import one.meshcore.meshcore.BatteryInfo
import one.meshcore.navigation.SendAdvertShortcutOutcome
import one.meshcore.suspendRunCatchingException
import one.meshcore.theme.LocalUseDarkTheme
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.menu.McMenuDivider
import one.meshcore.ui.menu.McMenuItem
import one.meshcore.ui.menu.McMenuRole
import one.meshcore.ui.menu.McMenuSectionHeader

@Composable
fun ConnectionChrome(
    connectionState: RadioConnectionState,
    battery: BatteryInfo?,
    batteryOcvArray: List<Int>,
    nodeName: String?,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onChangeDevice: () -> Unit,
    onSendAdvert: suspend (flood: Boolean) -> SendAdvertShortcutOutcome,
    onAdvancedSettings: () -> Unit,
    modifier: Modifier = Modifier,
    clientRepeat: Boolean = false,
    transportType: TransportType? = null,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var isSendingAdvert by remember { mutableStateOf(false) }
    val sendScope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    val snackbarHostState = LocalShellSnackbarHostState.current
    val zeroHopSentMessage = stringResource(R.string.tools_intent_advert_dialog_sent_zero_hop)
    val floodSentMessage = stringResource(R.string.tools_intent_advert_dialog_sent_flood)
    val advertFailedMessage = stringResource(R.string.localizable_error_advertisement_send_failed)
    val advertNotConnectedMessage = stringResource(R.string.localizable_error_advertisement_not_connected)
    val sendAdvert: (Boolean) -> Unit = { flood ->
        if (!isSendingAdvert) {
            isSendingAdvert = true
            menuOpen = false
            sendScope.launch {
                val outcome = try {
                    onSendAdvert(flood)
                } finally {
                    isSendingAdvert = false
                }
                if (advertSendSucceeded(outcome)) haptics.success() else haptics.failure()
                if (snackbarHostState != null) {
                    val message = when (outcome) {
                        SendAdvertShortcutOutcome.Sent -> if (flood) floodSentMessage else zeroHopSentMessage
                        SendAdvertShortcutOutcome.Failed -> advertFailedMessage
                        SendAdvertShortcutOutcome.NotConnected -> advertNotConnectedMessage
                    }
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(message = message, duration = SnackbarDuration.Short)
                }
            }
        }
    }
    val menuLabel = stringResource(connectionStatusAccessibilityLabelResource(connectionState, transportType))
    val statusTitle = stringResource(bleStatusTitleResource(connectionState))
    val hint = stringResource(bleStatusHintResource(connectionState.isConnected))
    val spokenState = "$statusTitle. $hint"

    Box(modifier) {
        AppIconButton(
            onClick = { menuOpen = true },
            modifier = Modifier.semantics {
                contentDescription = menuLabel
                stateDescription = spokenState
            },
        ) {
            AntennaGlyph(connectionState, clientRepeat)
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            if (connectionState.isConnected) {
                ConnectedMenu(
                    nodeName = nodeName,
                    battery = battery,
                    batteryOcvArray = batteryOcvArray,
                    isReady = connectionState.isReady,
                    clientRepeat = clientRepeat,
                    onChangeDevice = {
                        menuOpen = false
                        onChangeDevice()
                    },
                    onDisconnect = {
                        menuOpen = false
                        onDisconnect()
                    },
                    onSendAdvert = sendAdvert,
                    isSendingAdvert = isSendingAdvert,
                    onAdvancedSettings = {
                        menuOpen = false
                        onAdvancedSettings()
                    },
                )
            } else if (connectionState.isPendingConnection) {
                PendingConnectionMenu(
                    state = connectionState,
                    onStop = {
                        menuOpen = false
                        onDisconnect()
                    },
                    onChangeDevice = {
                        menuOpen = false
                        onChangeDevice()
                    },
                )
            } else {
                McMenuItem(
                    text = stringResource(R.string.settings_device_connect),
                    leadingIcon = AppIcons.CellTower,
                    onClick = {
                        menuOpen = false
                        onConnect()
                    },
                )
            }
        }
    }
}

internal val RadioConnectionState.isPendingConnection: Boolean
    get() = this is RadioConnectionState.Connecting ||
        (this is RadioConnectionState.Disconnected && waitingToReconnect)

@Composable
private fun PendingConnectionMenu(state: RadioConnectionState, onStop: () -> Unit, onChangeDevice: () -> Unit) {
    McMenuSectionHeader(text = stringResource(state.statusTitleResource()))
    McMenuItem(
        text = stringResource(state.stopTitleResource()),
        leadingIcon = AppIcons.LinkOff,
        onClick = onStop,
    )
    McMenuItem(
        text = stringResource(R.string.settings_ble_status_change_device),
        leadingIcon = AppIcons.Sync,
        onClick = onChangeDevice,
    )
}

@StringRes internal fun RadioConnectionState.statusTitleResource(): Int = when (this) {
    is RadioConnectionState.Connecting -> if (isReconnecting) {
        R.string.settings_ble_status_status_reconnecting
    } else {
        R.string.settings_ble_status_status_connecting
    }
    is RadioConnectionState.Disconnected -> if (waitingToReconnect) {
        R.string.settings_ble_status_status_waiting_to_reconnect
    } else {
        R.string.settings_ble_status_status_disconnected
    }
    is RadioConnectionState.Syncing -> R.string.settings_ble_status_status_syncing
    is RadioConnectionState.Ready -> R.string.settings_ble_status_status_ready
    is RadioConnectionState.BondLost -> R.string.settings_ble_status_status_disconnected
}

@StringRes internal fun RadioConnectionState.stopTitleResource(): Int = when (this) {
    is RadioConnectionState.Connecting -> if (isReconnecting) {
        R.string.settings_ble_status_stop_reconnecting
    } else {
        R.string.settings_ble_status_cancel_connection
    }
    is RadioConnectionState.Disconnected -> R.string.settings_ble_status_stop_reconnecting
    is RadioConnectionState.Syncing,
    is RadioConnectionState.Ready,
    is RadioConnectionState.BondLost,
    -> R.string.settings_ble_status_disconnect
}

@Composable
private fun ConnectedMenu(
    nodeName: String?,
    battery: BatteryInfo?,
    batteryOcvArray: List<Int>,
    isReady: Boolean,
    clientRepeat: Boolean,
    onChangeDevice: () -> Unit,
    onDisconnect: () -> Unit,
    onSendAdvert: (flood: Boolean) -> Unit,
    isSendingAdvert: Boolean,
    onAdvancedSettings: () -> Unit,
) {
    if (clientRepeat) {
        McMenuSectionHeader(text = stringResource(R.string.settings_ble_status_repeat_mode_active))
    }
    if (nodeName != null || battery != null) {
        MenuHeader(nodeName, battery, batteryOcvArray)
        McMenuDivider()
    }
    McMenuItem(
        text = stringResource(R.string.settings_ble_status_change_device),
        leadingIcon = AppIcons.Sync,
        onClick = onChangeDevice,
    )
    McMenuItem(
        text = stringResource(R.string.settings_ble_status_disconnect),
        leadingIcon = AppIcons.LinkOff,
        role = McMenuRole.Destructive,
        onClick = onDisconnect,
    )
    McMenuDivider()
    val zeroHopHint = stringResource(R.string.settings_ble_status_send_zero_hop_advert_hint)
    val floodHint = stringResource(R.string.settings_ble_status_send_flood_advert_hint)
    val requiresRadio = stringResource(R.string.localizable_accessibility_requires_radio_connection)
    McMenuItem(
        text = stringResource(R.string.settings_ble_status_send_zero_hop_advert),
        onClick = { onSendAdvert(false) },
        modifier = Modifier.semantics {
            stateDescription = if (isReady) zeroHopHint else requiresRadio
        },
        leadingIcon = AppIcons.Sensors,
        enabled = advertRowsEnabled(isReady, isSendingAdvert),
    )
    McMenuItem(
        text = stringResource(R.string.settings_ble_status_send_flood_advert),
        onClick = { onSendAdvert(true) },
        modifier = Modifier.semantics {
            stateDescription = if (isReady) floodHint else requiresRadio
        },
        leadingIcon = AppIcons.CellTower,
        enabled = advertRowsEnabled(isReady, isSendingAdvert),
    )
    McMenuDivider()
    McMenuItem(
        text = stringResource(R.string.settings_advanced_settings_title),
        leadingIcon = AppIcons.Settings,
        onClick = onAdvancedSettings,
    )
}

@Composable
private fun MenuHeader(nodeName: String?, battery: BatteryInfo?, batteryOcvArray: List<Int>) {
    Row(
        modifier = Modifier.padding(horizontal = MENU_HEADER_H_PADDING, vertical = MENU_HEADER_V_PADDING),
        horizontalArrangement = Arrangement.spacedBy(CHROME_GAP),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (nodeName != null) {
            Text(
                text = nodeName,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (battery != null) {
            Text(
                text =
                "${BatteryDisplay.percentText(battery, batteryOcvArray)} (${BatteryDisplay.voltageText(battery)})",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun AntennaGlyph(state: RadioConnectionState, clientRepeat: Boolean) {
    val color = if (clientRepeat) MaterialTheme.colorScheme.tertiary else state.antennaColor()
    val reduceMotion = rememberReduceMotion()
    // Read the animated alpha inside graphicsLayer so the infinite pulse invalidates only the draw phase;
    // a composition-time read would recompose the glyph every frame for the whole connecting state.
    val pulse = if (state is RadioConnectionState.Connecting && !reduceMotion) {
        rememberInfiniteTransition(label = "antennaPulse").animateFloat(
            initialValue = PULSE_MIN_ALPHA,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(PULSE_PERIOD_MS, easing = LinearEasing), RepeatMode.Reverse),
            label = "antennaPulseAlpha",
        )
    } else {
        remember { mutableStateOf(1f) }
    }
    Icon(
        painter = painterResource(
            if (!state.isRadioLinked) {
                AppIcons.CellTowerOff
            } else {
                AppIcons.CellTower
            },
        ),
        contentDescription = null,
        tint = color,
        modifier = Modifier.graphicsLayer { alpha = pulse.value },
    )
}

@Composable
private fun RadioConnectionState.antennaColor(): Color = when (this) {
    is RadioConnectionState.Disconnected,
    is RadioConnectionState.BondLost,
    -> MaterialTheme.colorScheme.onSurfaceVariant
    is RadioConnectionState.Connecting,
    is RadioConnectionState.Syncing,
    -> MaterialTheme.colorScheme.primary
    is RadioConnectionState.Ready -> safetyReadyGreen()
}

internal val SAFETY_READY_GREEN = Color(0xFF2E7D32)
internal val SAFETY_READY_GREEN_DARK = Color(0xFF66BB6A)

@Composable
internal fun safetyReadyGreen(): Color =
    if (one.meshcore.theme.LocalUseDarkTheme.current) SAFETY_READY_GREEN_DARK else SAFETY_READY_GREEN

private const val PULSE_MIN_ALPHA = 0.3f
private const val PULSE_PERIOD_MS = 700

@StringRes
internal fun connectionStatusAccessibilityLabelResource(
    state: RadioConnectionState,
    transportType: TransportType?,
): Int = if (!state.isRadioLinked) {
    R.string.android_connection_status_accessibility_label
} else {
    when (transportType) {
        TransportType.WIFI -> R.string.android_connection_status_wifi_accessibility_label
        TransportType.BLUETOOTH -> R.string.settings_ble_status_accessibility_label
        null -> R.string.android_connection_status_accessibility_label
    }
}

private fun bleStatusTitleResource(state: RadioConnectionState) = when (state) {
    is RadioConnectionState.Disconnected,
    is RadioConnectionState.BondLost,
    -> R.string.settings_ble_status_status_disconnected
    is RadioConnectionState.Connecting -> R.string.settings_ble_status_status_connecting
    is RadioConnectionState.Syncing -> R.string.settings_ble_status_status_syncing
    is RadioConnectionState.Ready -> R.string.settings_ble_status_status_ready
}

internal fun advertRowsEnabled(isReady: Boolean, isSendingAdvert: Boolean): Boolean = isReady && !isSendingAdvert

internal fun advertSendSucceeded(outcome: SendAdvertShortcutOutcome): Boolean =
    outcome == SendAdvertShortcutOutcome.Sent

internal fun bleStatusHintResource(isConnected: Boolean) = if (isConnected) {
    R.string.settings_ble_status_accessibility_hint_connected
} else {
    R.string.settings_ble_status_accessibility_hint_disconnected
}

private val CHROME_GAP = 8.dp
private val MENU_HEADER_H_PADDING = 12.dp
private val MENU_HEADER_V_PADDING = 8.dp

@Composable
fun ConnectionAlertContent(
    alert: ConnectionAlert,
    actions: ConnectionActions,
    onDismiss: () -> Unit,
    commitScope: CoroutineScope = rememberCoroutineScope(),
) {
    when (alert) {
        is ConnectionAlert.BluetoothUnauthorized -> AcknowledgedAlertDialog(
            title = stringResource(R.string.localizable_alert_connection_failed_title),
            message = stringResource(R.string.localizable_error_ble_bluetooth_unauthorized),
            confirmLabel = stringResource(R.string.localizable_common_ok),
            onDismiss = onDismiss,
        )
        is ConnectionAlert.Generic -> AcknowledgedAlertDialog(
            title = stringResource(R.string.localizable_alert_connection_failed_title),
            message = alert.message
                ?: stringResource(R.string.localizable_alert_connection_failed_default_message),
            confirmLabel = stringResource(R.string.localizable_common_ok),
            onDismiss = onDismiss,
        )
        is ConnectionAlert.Pairing -> PairingAlert(alert, actions, onDismiss, commitScope)
    }
}

internal suspend fun runPairingAlertAction(onDismiss: () -> Unit, action: suspend () -> Unit) {
    try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
    }
    onDismiss()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PairingAlert(
    alert: ConnectionAlert.Pairing,
    actions: ConnectionActions,
    onDismiss: () -> Unit,
    commitScope: CoroutineScope = rememberCoroutineScope(),
) {
    val destructive = alert.kind.requiresBondRemoval
    var removing by remember(alert) { mutableStateOf(false) }
    val titleRes = when (alert.kind) {
        PairingFailureKind.PIN_REJECTED, PairingFailureKind.AUTHENTICATION ->
            R.string.localizable_alert_pairing_failed_title
        PairingFailureKind.TRANSIENT -> R.string.localizable_alert_connection_failed_title
    }
    val messageRes = pairingFailureMessageResource(alert.kind, actions.canDropOsBond())
    fun removeAndRetry() {
        if (removing) return
        removing = true
        commitScope.launch {
            try {
                runPairingAlertAction(onDismiss) {
                    actions.removePairingForRetry(alert.deviceId)
                    actions.requestConnectPicker()
                }
            } finally {
                removing = false
            }
        }
    }
    fun tryAgain() {
        if (removing) return
        onDismiss()
        actions.launchConnection {
            suspendRunCatchingException { actions.connect(alert.deviceId) }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!removing) onDismiss() },
        title = { Text(stringResource(titleRes)) },
        text = { Text(stringResource(messageRes)) },
        confirmButton = {
            if (destructive) {
                RemoveAndRetryButton(enabled = !removing, onClick = { removeAndRetry() })
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton(enabled = !removing, onClick = onDismiss) {
                        Text(stringResource(R.string.localizable_common_cancel))
                    }
                    RemoveAndRetryButton(enabled = !removing, onClick = { removeAndRetry() })
                    TextButton(enabled = !removing, onClick = { tryAgain() }) {
                        Text(stringResource(R.string.localizable_common_try_again))
                    }
                }
            }
        },
        dismissButton = if (destructive) {
            {
                TextButton(enabled = !removing, onClick = onDismiss) {
                    Text(stringResource(R.string.localizable_common_cancel))
                }
            }
        } else {
            null
        },
    )
}

internal fun removeAndRetrySpokenResource() =
    R.string.localizable_accessibility_alert_connection_failed_remove_and_retry

internal fun pairingFailureMessageResource(kind: PairingFailureKind, canDropOsBond: Boolean) = when (kind) {
    PairingFailureKind.PIN_REJECTED -> if (canDropOsBond) {
        R.string.android_onboarding_device_scan_error_pin_rejected
    } else {
        R.string.android_onboarding_device_scan_error_pin_rejected_settings
    }
    PairingFailureKind.AUTHENTICATION -> if (canDropOsBond) {
        R.string.onboarding_device_scan_error_authentication_failed
    } else {
        R.string.android_onboarding_device_scan_error_authentication_failed_settings
    }
    PairingFailureKind.TRANSIENT -> R.string.onboarding_device_scan_error_connection_failed
}

@Composable
private fun RemoveAndRetryButton(enabled: Boolean = true, onClick: () -> Unit) {
    val spoken = stringResource(removeAndRetrySpokenResource())
    TextButton(
        enabled = enabled,
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = spoken },
    ) {
        Text(
            text = stringResource(R.string.localizable_alert_connection_failed_remove_and_retry),
            color = if (enabled) MaterialTheme.colorScheme.error else Color.Unspecified,
        )
    }
}

@Composable
fun StatusPill(
    state: StatusPillState,
    onDisconnectedTap: () -> Unit,
    modifier: Modifier = Modifier,
    announce: Boolean = true,
) {
    val reduceMotion = rememberReduceMotion()
    val slideDuration = if (reduceMotion) 0 else SLIDE_DURATION_MS
    val swapDuration = if (reduceMotion) 0 else CONTENT_SWAP_DURATION_MS

    Box(modifier = modifier) {
        if (announce) PillAnnouncement(state)
        AnimatedVisibility(
            visible = state !is StatusPillState.Hidden,
            enter = slideInVertically(animationSpec = tween(slideDuration)) { -it - OFFSCREEN_EXTRA_PX } +
                fadeIn(tween(slideDuration)),
            exit = slideOutVertically(animationSpec = tween(slideDuration)) { -it - OFFSCREEN_EXTRA_PX } +
                fadeOut(tween(slideDuration)),
        ) {
            val shown = rememberLastNonHidden(state)
            AnimatedContent(
                targetState = shown,
                transitionSpec = { fadeIn(tween(swapDuration)) togetherWith fadeOut(tween(swapDuration)) },
                label = "statusPillContent",
            ) { pill ->
                PillCapsule(pill, onDisconnectedTap)
            }
        }
    }
}

@Composable
fun StatusPillAnnouncement(state: StatusPillState) = PillAnnouncement(state)

// Keep the live region mounted for the pill's lifetime; AnimatedVisibility/AnimatedContent
// recreate capsule nodes per state, so a live region on the capsule cannot announce transitions.
@Composable
private fun PillAnnouncement(state: StatusPillState) {
    val resource = state.announcementResource()
    val spoken = resource?.let { stringResource(it) }.orEmpty()
    PoliteLiveRegion(spoken)
}

@StringRes internal fun StatusPillState.announcementResource(): Int? = when (this) {
    is StatusPillState.Failed -> R.string.localizable_accessibility_connection_sync_failed_disconnecting
    is StatusPillState.Connecting,
    is StatusPillState.Reconnecting,
    is StatusPillState.WaitingToReconnect,
    is StatusPillState.Syncing,
    is StatusPillState.Ready,
    is StatusPillState.Disconnected,
    is StatusPillState.Hidden,
    -> null
}

@Composable
private fun PillCapsule(state: StatusPillState, onDisconnectedTap: () -> Unit) {
    val spec = state.visualSpec()
    val text = state.label()
    val isTappable = state is StatusPillState.Disconnected
    val connectHint = stringResource(R.string.localizable_common_accessibility_connect_hint)
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier.padding(horizontal = PILL_H_PADDING, vertical = PILL_V_PADDING),
            horizontalArrangement = Arrangement.spacedBy(PILL_ICON_GAP),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PillGlyph(spec)
            Text(
                text = text,
                color = spec.contentColor(),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (state is StatusPillState.Failed) {
                    FontWeight.Bold
                } else {
                    FontWeight.Medium
                },
                modifier = Modifier.clearAndSetSemantics { },
            )
        }
    }

    if (isTappable) {
        Surface(
            onClick = onDisconnectedTap,
            shape = CircleShape,
            color = spec.background(),
            tonalElevation = PILL_ELEVATION,
            shadowElevation = PILL_ELEVATION,
            modifier = Modifier
                .defaultMinSize(minHeight = MIN_TOUCH_TARGET_DP.dp)
                .semantics {
                    contentDescription = "$text. $connectHint"
                    onClick(label = connectHint, action = null)
                },
            content = content,
        )
    } else {
        Surface(
            shape = CircleShape,
            color = spec.background(),
            tonalElevation = PILL_ELEVATION,
            shadowElevation = PILL_ELEVATION,
            modifier = Modifier
                .defaultMinSize(minHeight = MIN_TOUCH_TARGET_DP.dp)
                .semantics { contentDescription = text },
            content = content,
        )
    }
}

@Composable
private fun PillGlyph(spec: PillVisual) {
    val reduceMotion = rememberReduceMotion()
    // Read the animated angle inside graphicsLayer so the infinite spin invalidates only the draw phase;
    // a composition-time read would recompose the glyph every frame for the whole connecting/syncing state.
    val rotation = if (spec.spins && !reduceMotion) {
        rememberInfiniteTransition(label = "pillSpin").animateFloat(
            initialValue = 0f,
            targetValue = FULL_ROTATION,
            animationSpec = infiniteRepeatable(tween(SPIN_PERIOD_MS, easing = LinearEasing)),
            label = "pillSpinAngle",
        )
    } else {
        remember { mutableStateOf(0f) }
    }
    val icon = spec.icon ?: return
    Icon(
        painter = painterResource(icon),
        contentDescription = null,
        tint = spec.iconColor(),
        modifier = Modifier.graphicsLayer { rotationZ = rotation.value }.clearAndSetSemantics { },
    )
}

@Composable
private fun rememberLastNonHidden(state: StatusPillState): StatusPillState {
    val holder = remember { mutableStateOf<StatusPillState>(StatusPillState.Connecting) }
    SideEffect {
        if (state !is StatusPillState.Hidden) holder.value = state
    }
    return if (state !is StatusPillState.Hidden) state else holder.value
}

@Composable
private fun StatusPillState.label(): String = when (this) {
    is StatusPillState.Connecting -> stringResource(R.string.localizable_common_status_connecting)
    is StatusPillState.Reconnecting -> stringResource(R.string.settings_ble_status_status_reconnecting)
    is StatusPillState.WaitingToReconnect -> stringResource(R.string.settings_ble_status_status_waiting_to_reconnect)
    is StatusPillState.Syncing -> stringResource(R.string.localizable_common_status_syncing)
    is StatusPillState.Ready -> stringResource(R.string.localizable_common_status_ready)
    is StatusPillState.Disconnected -> stringResource(R.string.localizable_common_status_disconnected)
    is StatusPillState.Failed -> stringResource(R.string.localizable_status_pill_sync_failed)
    is StatusPillState.Hidden -> ""
}

@StringRes fun StatusPillState.busyProgressTitleResource(): Int = when (this) {
    StatusPillState.Hidden,
    StatusPillState.Disconnected,
    StatusPillState.Connecting,
    -> R.string.localizable_common_status_connecting
    StatusPillState.Reconnecting -> R.string.settings_ble_status_status_reconnecting
    StatusPillState.WaitingToReconnect -> R.string.settings_ble_status_status_waiting_to_reconnect
    StatusPillState.Syncing -> R.string.localizable_common_status_syncing
    StatusPillState.Ready -> R.string.localizable_common_status_ready
    StatusPillState.Failed -> R.string.localizable_status_pill_sync_failed
}

private data class PillVisual(
    val icon: Int?,
    val spins: Boolean,
    val iconColor: @Composable () -> Color,
    val contentColor: @Composable () -> Color,
    val background: @Composable () -> Color,
)

@Composable
private fun neutralBackground(): Color = MaterialTheme.colorScheme.surfaceContainerHigh

private fun StatusPillState.visualSpec(): PillVisual = when (this) {
    is StatusPillState.Connecting,
    is StatusPillState.Reconnecting,
    is StatusPillState.Syncing,
    -> PillVisual(
        icon = AppIcons.Sync,
        spins = true,
        iconColor = { MaterialTheme.colorScheme.primary },
        contentColor = { MaterialTheme.colorScheme.onSurface },
        background = { neutralBackground() },
    )
    is StatusPillState.Ready -> PillVisual(
        icon = AppIcons.CheckCircle,
        spins = false,
        iconColor = { safetyReadyGreen() },
        contentColor = { MaterialTheme.colorScheme.onSurface },
        background = { neutralBackground() },
    )
    is StatusPillState.Disconnected, is StatusPillState.WaitingToReconnect -> PillVisual(
        icon = AppIcons.Warning,
        spins = false,
        iconColor = { statusPillWarningColor(LocalUseDarkTheme.current) },
        contentColor = { statusPillWarningColor(LocalUseDarkTheme.current) },
        background = { neutralBackground() },
    )
    is StatusPillState.Failed -> PillVisual(
        icon = AppIcons.Warning,
        spins = false,
        iconColor = { MaterialTheme.colorScheme.onErrorContainer },
        contentColor = { MaterialTheme.colorScheme.onErrorContainer },
        background = { MaterialTheme.colorScheme.errorContainer },
    )
    is StatusPillState.Hidden -> PillVisual(
        icon = null,
        spins = false,
        iconColor = { Color.Unspecified },
        contentColor = { Color.Unspecified },
        background = { neutralBackground() },
    )
}

internal fun statusPillWarningColor(useDark: Boolean): Color =
    if (useDark) WARNING_ORANGE_DARK else WARNING_ORANGE_LIGHT

private val WARNING_ORANGE_LIGHT = Color(0xFF8F2D00)
private val WARNING_ORANGE_DARK = Color(0xFFFFB37A)

private const val SLIDE_DURATION_MS = 300
private const val CONTENT_SWAP_DURATION_MS = 300
private const val SPIN_PERIOD_MS = 1000
private const val FULL_ROTATION = 360f
private const val OFFSCREEN_EXTRA_PX = 100
private const val MIN_TOUCH_TARGET_DP = 48

private val PILL_ELEVATION = 3.dp
private val PILL_H_PADDING = 14.dp
private val PILL_V_PADDING = 8.dp
private val PILL_ICON_GAP = 6.dp

enum class BleScanRemedy {
    POWER_ON_BLUETOOTH,

    GRANT_BLUETOOTH_PERMISSION,

    ENABLE_LOCATION_SERVICES,
}

fun bleScanRemedy(availability: BleAvailability): BleScanRemedy? = when (availability) {
    BleAvailability.READY -> null
    BleAvailability.POWERED_OFF -> BleScanRemedy.POWER_ON_BLUETOOTH
    BleAvailability.UNAUTHORIZED -> BleScanRemedy.GRANT_BLUETOOTH_PERMISSION
    BleAvailability.LOCATION_SERVICES_OFF -> BleScanRemedy.ENABLE_LOCATION_SERVICES
}

@Composable
fun BleScanRemedyContent(
    remedy: BleScanRemedy,
    onRequestBluetooth: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenBluetoothSettings: () -> Unit = onOpenSettings,
    onOpenLocationSettings: () -> Unit = onOpenSettings,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(PreferenceHubCardPadding),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val title = when (remedy) {
            BleScanRemedy.POWER_ON_BLUETOOTH -> R.string.onboarding_device_scanner_bluetooth_off_title
            BleScanRemedy.GRANT_BLUETOOTH_PERMISSION ->
                R.string.onboarding_device_scanner_bluetooth_unauthorized_title
            BleScanRemedy.ENABLE_LOCATION_SERVICES -> R.string.android_ble_location_services_off_title
        }
        val message = when (remedy) {
            BleScanRemedy.POWER_ON_BLUETOOTH -> R.string.onboarding_device_scanner_bluetooth_off_message
            BleScanRemedy.GRANT_BLUETOOTH_PERMISSION ->
                R.string.onboarding_device_scanner_bluetooth_unauthorized_message
            BleScanRemedy.ENABLE_LOCATION_SERVICES -> R.string.android_ble_location_services_off_message
        }
        Icon(
            painter = painterResource(AppIcons.CellTowerOff),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
        )
        Text(
            text = stringResource(title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = stringResource(message),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (remedy == BleScanRemedy.POWER_ON_BLUETOOTH) {
            Button(
                onClick = onOpenBluetoothSettings,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.onboarding_permissions_location_alert_open_settings))
            }
        }
        if (remedy == BleScanRemedy.ENABLE_LOCATION_SERVICES) {
            Button(
                onClick = onOpenLocationSettings,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.onboarding_permissions_location_alert_open_settings))
            }
        }
        if (remedy == BleScanRemedy.GRANT_BLUETOOTH_PERMISSION) {
            Button(
                onClick = onRequestBluetooth,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.android_ble_scan_allow))
            }
            OutlinedButton(
                onClick = onOpenSettings,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.onboarding_permissions_location_alert_open_settings))
            }
        }
    }
}

@Composable
fun BleScanScanningContent() {
    Column(
        modifier = Modifier.fillMaxWidth().padding(PreferenceHubCardPadding),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            painter = painterResource(AppIcons.CellTower),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
        )
        Text(
            text = stringResource(R.string.onboarding_device_scanner_scanning),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        CircularProgressIndicator(modifier = Modifier.size(BLE_SCAN_SCANNING_SPINNER_SIZE))
    }
}

private val BLE_SCAN_SCANNING_SPINNER_SIZE = 20.dp

fun startBleScanRequestingPermission(permissions: PermissionController, bleScan: BleScanController) {
    if (!permissions.state.value.isGranted(OnboardingPermission.BLUETOOTH)) {
        permissions.request(OnboardingPermission.BLUETOOTH)
    }
    bleScan.startScan()
}

fun prepareScannedDeviceConnect(connecting: Boolean, stopScan: () -> Unit): Boolean {
    if (connecting) return false
    stopScan()
    return true
}
