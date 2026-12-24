package one.meshcore.settings.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import one.meshcore.backup.BackupExportSuccessSummary
import one.meshcore.backup.StagedBackup
import one.meshcore.billing.SideloadDistribution
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.contact.MAX_USABLE_NAME_BYTES
import one.meshcore.contact.utf8BytePrefix
import one.meshcore.core.resources.R
import one.meshcore.di.AppCoroutineScope
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.SettingsDestination
import one.meshcore.runExceptionFallback
import one.meshcore.settings.DemoModeStore
import one.meshcore.settings.NodeConfigDeviceDiff
import one.meshcore.settings.NodeConfigService
import one.meshcore.settings.SettingsServiceError
import one.meshcore.textrules.TextRulesPreference
import one.meshcore.textrules.TextRulesStore
import one.meshcore.theme.AppColorSchemePreference
import one.meshcore.theme.AppTheme
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.IconLeadEmptyColumn
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubLinkRow
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.preferenceHubScroll
import one.meshcore.ui.radioConnectionHint
import kotlin.math.round

@Composable
internal fun NodeNameRow(
    nodeName: String,
    onSetNodeName: (suspend (String) -> Unit)?,
    onMaxRetriesExceeded: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val retryAlert = rememberRetryAlertState()
    val settingsErrorText = rememberSettingsErrorText()
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf(nodeName.utf8BytePrefix(MAX_USABLE_NAME_BYTES)) }
    var isSaving by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val writer = onSetNodeName
    val nameEnabled = writer != null && !isSaving
    ListItem(
        trailingContent = {
            val valueColor = MaterialTheme.colorScheme.onSurfaceVariant
            Text(
                text = nodeName,
                style = MaterialTheme.typography.bodyMedium,
                color = if (nameEnabled) valueColor else valueColor.copy(alpha = DISABLED_CONTENT_ALPHA),
            )
        },
        leadingContent = {
            Icon(
                painter = painterResource(AppIcons.AccountCircle),
                contentDescription = null,
                tint = gatedContentColor(nameEnabled, LocalContentColor.current),
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth().clickable(enabled = nameEnabled) {
            draft = nodeName.utf8BytePrefix(MAX_USABLE_NAME_BYTES)
            errorMessage = null
            editing = true
        },
    ) {
        enabledContentHeadline(
            text = stringResource(R.string.settings_node_name),
            enabled = nameEnabled,
        )
    }
    if (writer == null) return
    SettingsWriteFeedback(retryAlert, errorMessage) { errorMessage = null }

    if (!editing) return
    AlertDialog(
        onDismissRequest = { if (!isSaving) editing = false },
        title = { Text(stringResource(R.string.settings_node_alert_edit_name_title)) },
        text = {
            AppOutlinedTextField(
                value = draft,
                onValueChange = { draft = it.utf8BytePrefix(MAX_USABLE_NAME_BYTES) },
                label = { Text(stringResource(R.string.settings_node_name)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                enabled = !isSaving,
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val name = draft.trim().utf8BytePrefix(MAX_USABLE_NAME_BYTES)
                    if (name.isEmpty()) return@TextButton
                    editing = false
                    launchNodeNameSave(
                        scope,
                        NodeNameSave(
                            name = name,
                            inFlight = isSaving,
                            onSave = writer,
                            onSaving = { isSaving = it },
                            onError = { errorMessage = it },
                            settingsErrorText = settingsErrorText,
                            retryAlert = retryAlert,
                            onMaxRetriesExceeded = onMaxRetriesExceeded,
                        ),
                    )
                },
                enabled = draft.isNotBlank() && !isSaving,
            ) {
                Text(stringResource(R.string.localizable_common_save))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { editing = false },
                enabled = !isSaving,
            ) {
                Text(stringResource(R.string.localizable_common_cancel))
            }
        },
    )
}

private const val MAX_RETRIES = 3

@Stable
class RetryAlertState {
    var isPresented by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
        private set
    var retryCount by mutableIntStateOf(0)
        private set

    private var onRetry: (() -> Unit)? = null
    private var onMaxRetriesExceeded: (() -> Unit)? = null

    val isMaxRetriesExceeded: Boolean
        get() = retryCount >= MAX_RETRIES

    fun show(message: String, onRetry: () -> Unit, onMaxRetriesExceeded: () -> Unit) {
        retryCount += 1
        this.message = message
        this.onRetry = onRetry
        this.onMaxRetriesExceeded = onMaxRetriesExceeded
        isPresented = true
    }

    fun reset() {
        retryCount = 0
        onRetry = null
        onMaxRetriesExceeded = null
        isPresented = false
    }

    internal fun retry() {
        isPresented = false
        onRetry?.invoke()
    }

    internal fun acknowledgeMax() {
        val handler = onMaxRetriesExceeded
        reset()
        handler?.invoke()
    }

    internal fun cancel() = reset()
}

@Composable
fun rememberRetryAlertState(): RetryAlertState = remember { RetryAlertState() }

fun Throwable.isRetryableSettingsError(): Boolean = when (this) {
    is SettingsServiceError.SessionError -> sessionError.isRetryableSettingsError()
    is MeshBridgeException ->
        code == BridgeErrorCode.TIMEOUT ||
            code == BridgeErrorCode.NOT_CONNECTED ||
            code == BridgeErrorCode.CONNECTION_LOST ||
            code == BridgeErrorCode.TRANSPORT_SEND_FAILED ||
            code == BridgeErrorCode.TRANSPORT_CONNECTION_FAILED
    is IllegalStateException -> true
    else -> false
}

@Composable
fun RetryAlert(state: RetryAlertState) {
    if (!state.isPresented) return
    RetryDialog(
        message = state.message,
        maxed = state.isMaxRetriesExceeded,
        onRetry = { state.retry() },
        onCancel = { state.cancel() },
        onAcknowledgeMax = { state.acknowledgeMax() },
    )
}

@Composable
internal fun RetryDialog(
    message: String,
    maxed: Boolean,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onAcknowledgeMax: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (maxed) onAcknowledgeMax() else onCancel() },
        title = {
            Text(
                if (maxed) {
                    stringResource(R.string.settings_alert_retry_unable_to_save)
                } else {
                    stringResource(R.string.settings_alert_retry_connection_error)
                },
            )
        },
        text = {
            Text(
                if (maxed) stringResource(R.string.settings_alert_retry_ensure_connected) else message,
            )
        },
        confirmButton = {
            if (maxed) {
                TextButton(onClick = onAcknowledgeMax) {
                    Text(stringResource(R.string.localizable_common_ok))
                }
            } else {
                TextButton(onClick = onRetry) {
                    Text(stringResource(R.string.settings_alert_retry_retry))
                }
            }
        },
        dismissButton = if (maxed) {
            null
        } else {
            { TextButton(onClick = onCancel) { Text(stringResource(R.string.localizable_common_cancel)) } }
        },
    )
}

@Composable
internal fun SettingsWriteFeedback(retryAlert: RetryAlertState, errorMessage: String?, onDismissError: () -> Unit) {
    RetryAlert(retryAlert)
    errorMessage?.let { message ->
        ThreadErrorDialog(message = message, onDismiss = onDismissError)
    }
}

internal data class SettingsWriteReport(
    val retryAlert: RetryAlertState,
    val onError: (String?) -> Unit,
    val settingsErrorText: (Throwable) -> String,
    val onRetry: () -> Unit,
    val onMaxRetriesExceeded: () -> Unit,
)

internal interface SettingsWriteCallbacks {
    val retryAlert: RetryAlertState
    val onError: (String?) -> Unit
    val settingsErrorText: (Throwable) -> String
    val onMaxRetriesExceeded: () -> Unit
}

internal class SettingsWriteHost(
    override val retryAlert: RetryAlertState,
    override val onError: (String?) -> Unit,
    override val settingsErrorText: (Throwable) -> String,
    override val onMaxRetriesExceeded: () -> Unit,
) : SettingsWriteCallbacks

internal fun SettingsWriteCallbacks.settingsWriteReport(onRetry: () -> Unit): SettingsWriteReport = SettingsWriteReport(
    retryAlert = retryAlert,
    onError = onError,
    settingsErrorText = settingsErrorText,
    onRetry = onRetry,
    onMaxRetriesExceeded = onMaxRetriesExceeded,
)

@Suppress("TooGenericExceptionCaught")
internal suspend fun runRetryableSettingsWrite(report: SettingsWriteReport, block: suspend () -> Unit) {
    try {
        block()
        report.retryAlert.reset()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (error.isRetryableSettingsError()) {
            report.retryAlert.show(
                message = report.settingsErrorText(error),
                onRetry = report.onRetry,
                onMaxRetriesExceeded = report.onMaxRetriesExceeded,
            )
        } else {
            report.onError(report.settingsErrorText(error))
        }
    }
}

internal fun CoroutineScope.launchSettingsWrite(
    callbacks: SettingsWriteCallbacks,
    inFlight: Boolean = false,
    onBusy: (Boolean) -> Unit = {},
    beforeStart: () -> Unit = {},
    onRetry: () -> Unit,
    write: suspend () -> Unit,
) {
    if (inFlight) return
    onBusy(true)
    callbacks.onError(null)
    beforeStart()
    launchRetryableSettingsWrite(
        report = callbacks.settingsWriteReport(onRetry),
        onFinished = { onBusy(false) },
        block = write,
    )
}

internal fun CoroutineScope.launchAppliedSettingsWrite(
    callbacks: SettingsWriteCallbacks,
    onBusy: (Boolean) -> Unit,
    onApplied: (Boolean) -> Unit,
    retry: () -> Unit,
    write: suspend () -> Unit,
) {
    launchSettingsWrite(
        callbacks = callbacks,
        onBusy = onBusy,
        beforeStart = { onApplied(false) },
        onRetry = retry,
    ) {
        write()
        onApplied(true)
    }
}

internal fun CoroutineScope.launchRetryableSettingsWrite(
    report: SettingsWriteReport,
    onFinished: () -> Unit,
    block: suspend () -> Unit,
) {
    launch {
        try {
            runRetryableSettingsWrite(report, block)
        } finally {
            onFinished()
        }
    }
}

@Composable
internal fun rememberPublishedKnownRegions(
    knownRegions: () -> List<String>,
    updates: StateFlow<List<String>>?,
): List<String> {
    // Collect a stable fallback when no flow is published so this call stays unconditional.
    val fallback = remember { MutableStateFlow(emptyList<String>()) }
    val published by (updates ?: fallback).collectAsStateWithLifecycle()
    return if (updates == null) knownRegions() else published
}

internal suspend fun readConfigImportDeviceDiff(read: suspend () -> NodeConfigDeviceDiff?): NodeConfigDeviceDiff? =
    runExceptionFallback({ null }, read)

internal suspend fun readCurrentConfigImportDeviceDiff(
    serviceProvider: () -> NodeConfigService?,
    radioIdProvider: () -> Uuid?,
): NodeConfigDeviceDiff? {
    val service = serviceProvider() ?: return null
    val radioId = radioIdProvider() ?: return null
    val diff = service.loadDeviceStateForDiff()
    val isCurrent = { serviceProvider() === service && radioIdProvider() == radioId }
    return diff.takeIf { isCurrent() }?.copy(isCurrent = isCurrent)
}

@Composable
internal fun RemoteCLISettingsSection(enabled: Boolean, onOpenContacts: () -> Unit) {
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.settings_remote_cli_header),
    ) {
        row {
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth().radioConnectionHint(enabled)
                    .clickable(enabled = enabled, onClick = onOpenContacts),
            ) {
                Text(
                    stringResource(R.string.settings_remote_cli_manage),
                    color = gatedContentColor(enabled, MaterialTheme.colorScheme.onSurface),
                )
            }
        }
    }
    PreferenceHubFooter(stringResource(R.string.settings_remote_cli_footer))
}

@Composable
internal fun SettingsHubDetailTextRules(
    selected: SettingsDestination.Filtering,
    textRulesStore: TextRulesStore?,
    innerPadding: PaddingValues,
    onSelect: (SettingsDestination?) -> Unit,
) {
    SettingsHubStorePage(textRulesStore, selected, innerPadding) { store ->
        when (selected) {
            SettingsDestination.Filtering.BlocksAndFilters -> BlocksAndFiltersScreen(
                store = store,
                onOpenBlockedContacts = { onSelect(SettingsDestination.Filtering.BlockedContacts) },
                onOpenBlockedSenders = { onSelect(SettingsDestination.Filtering.BlockedChannelSenders) },
                onOpenRecentlyBlocked = { onSelect(SettingsDestination.Filtering.RecentlyBlocked) },
                onSelectKind = { onSelect(SettingsDestination.Filtering.TextRules(it)) },
                contentPadding = innerPadding,
            )
            SettingsDestination.Filtering.RecentlyBlocked -> RecentlyBlockedScreen(
                store = store,
                contentPadding = innerPadding,
            )
            is SettingsDestination.Filtering.TextRules -> TextRuleChatsScreen(
                store = store,
                kind = selected.kind,
                contentPadding = innerPadding,
            )
            SettingsDestination.Filtering.BlockedContacts,
            SettingsDestination.Filtering.BlockedChannelSenders,
            -> error("Handled outside text rules: $selected")
        }
    }
}

@Composable
internal fun SettingsNoDeviceEmpty(modifier: Modifier = Modifier) {
    IconLeadEmptyColumn(
        title = stringResource(R.string.settings_device_info_no_device_title),
        description = stringResource(R.string.settings_device_info_no_device_description),
        icon = AppIcons.CellTowerOff,
        modifier = modifier.fillMaxWidth(),
        textAlign = TextAlign.Center,
    )
}

@Composable
internal fun SideloadDonationScreen(onOpenUrl: (String) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.preferenceHubScroll()) {
        PreferenceHubSegmentedGroup {
            SideloadDistribution.donationUrls.forEach { url ->
                row {
                    PreferenceHubLinkRow(
                        stringResource(R.string.settings_support_title),
                        AppIcons.Favorite,
                    ) {
                        onOpenUrl(url)
                    }
                }
            }
        }
    }
}

@Composable
internal fun TextRulesAddAction(store: TextRulesStore, onAdd: () -> Unit) {
    val preference by store.state.collectAsStateWithLifecycle()
    AppIconButton(onClick = onAdd, enabled = preference != null) {
        Icon(
            painter = painterResource(AppIcons.Add),
            contentDescription = stringResource(R.string.settings_text_rules_new_title),
        )
    }
}

@Composable
internal fun textRuleKindTitle(kind: TextRulesPreference.Kind): String = stringResource(textRuleKindTitleResource(kind))

@StringRes internal fun textRuleKindTitleResource(kind: TextRulesPreference.Kind): Int = when (kind) {
    TextRulesPreference.Kind.PUBLIC_CHANNEL -> R.string.settings_text_rules_types_public_channel
    TextRulesPreference.Kind.HASHTAG_CHANNEL -> R.string.settings_text_rules_types_hashtag_channel
    TextRulesPreference.Kind.PRIVATE_CHANNEL -> R.string.settings_text_rules_types_private_channel
    TextRulesPreference.Kind.DIRECT_MESSAGE -> R.string.settings_direct_messages_header
    TextRulesPreference.Kind.ROOM -> R.string.chats_filter_rooms
}

@Composable
internal fun textRuleFieldTitle(field: TextRulesPreference.Rule.LookIn): String = stringResource(
    when (field) {
        TextRulesPreference.Rule.LookIn.MESSAGE -> R.string.settings_text_rules_field_message
        TextRulesPreference.Rule.LookIn.SENDER -> R.string.settings_text_rules_field_sender
        TextRulesPreference.Rule.LookIn.MESSAGE_OR_SENDER -> R.string.settings_text_rules_field_message_or_sender
    },
)

@Composable
internal fun textRuleMatchTitle(match: TextRulesPreference.Rule.Match, field: TextRulesPreference.Rule.LookIn): String =
    stringResource(
        when {
            match == TextRulesPreference.Rule.Match.CONTAINS -> R.string.settings_text_rules_match_contains
            field == TextRulesPreference.Rule.LookIn.MESSAGE -> R.string.settings_text_rules_match_whole_message
            field == TextRulesPreference.Rule.LookIn.SENDER -> R.string.settings_text_rules_match_whole_name
            else -> R.string.settings_text_rules_match_whole_field
        },
    )

@Composable
internal fun textRuleSummary(rule: TextRulesPreference.Rule): String = stringResource(
    R.string.settings_text_rules_rule_summary,
    textRuleMatchTitle(rule.match, rule.lookIn),
    textRuleFieldTitle(rule.lookIn),
)

internal data class ThemeSwatchArgb(val primary: Long, val secondary: Long?, val canvas: Long?)

internal fun AppTheme.themeSwatchArgb(): ThemeSwatchArgb = ThemeSwatchArgb(
    primary = accentArgb,
    secondary = light?.secondary ?: dark?.secondary,
    canvas = light?.background ?: dark?.background,
)

@Composable
internal fun ThemeColorSwatch(
    theme: AppTheme,
    diameter: Dp,
    dotSize: Dp,
    borderWidth: Dp,
    borderColor: Color,
    modifier: Modifier = Modifier,
) {
    val roles = theme.themeSwatchArgb()
    val primary = Color(roles.primary)
    val secondary = roles.secondary?.let(::Color)
        ?: primary.copy(alpha = THEME_SWATCH_SECONDARY_FALLBACK_ALPHA)
    val canvas = roles.canvas?.let(::Color) ?: MaterialTheme.colorScheme.surface
    Box(
        modifier
            .size(diameter)
            .clip(CircleShape)
            .background(canvas)
            .border(borderWidth, borderColor, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(THEME_SWATCH_DOT_SPACING)) {
            Box(Modifier.size(dotSize).clip(CircleShape).background(primary))
            Box(Modifier.size(dotSize).clip(CircleShape).background(secondary))
        }
    }
}

private const val THEME_SWATCH_SECONDARY_FALLBACK_ALPHA = 0.65f

private val THEME_SWATCH_DOT_SPACING = 2.dp

internal data class AppearanceThemeNames(
    val default: String,
    val ember: String,
    val fern: String,
    val marine: String,
    val olive: String,
    val lavender: String,
    val spruce: String,
)

@Immutable
internal data class BackupErrorCopy(val resource: Int, val args: List<Any> = emptyList())

internal data class BackupFailure(val cause: Throwable, val isExport: Boolean = false)

internal enum class BackupImportSheetPhase {
    NONE,
    IMPORTING,
    SUCCESS,
    CANCELLED,
    FAILED,
    PREVIEW,
}

@Inject
@SingleIn(AppScope::class)
class BackupSettingsWorkspace(@param:AppCoroutineScope internal val scope: CoroutineScope) {
    internal val state = BackupSettingsState()

    fun recoverPickedBackup(readSelected: suspend () -> StagedBackup?): Boolean {
        if (!canRecoverDocument()) return false
        state.beginParse(readSelected, scope)
        return true
    }

    fun recoverCreatedBackup(exportSelected: suspend () -> BackupExportSuccessSummary?): Boolean {
        if (!canRecoverDocument()) return false
        state.beginExport(scope, exportSelected) {}
        return true
    }

    private fun canRecoverDocument(): Boolean {
        if (state.isBusy) return false
        if (state.showExportNotice || state.exportSummary != null || state.failure != null) return false
        if (state.preview != null || state.importResult != null || state.importCancelled) return false
        return true
    }
}

@Composable
internal fun colorSchemeChoices(): List<Pair<AppColorSchemePreference, String>> =
    AppColorSchemePreference.entries.map { preference ->
        preference to stringResource(preference.schemeLabelResource())
    }

@StringRes internal fun AppColorSchemePreference.schemeLabelResource(): Int = when (this) {
    AppColorSchemePreference.SYSTEM -> R.string.settings_appearance_scheme_system
    AppColorSchemePreference.LIGHT -> R.string.settings_appearance_scheme_light
    AppColorSchemePreference.DARK -> R.string.settings_appearance_scheme_dark
}

@Composable
internal fun DemoModeSection(demoMode: DemoModeStore) {
    val unlocked by demoMode.isUnlocked.collectAsStateWithLifecycle()
    val enabled by demoMode.isEnabled.collectAsStateWithLifecycle()
    val screenshot by demoMode.isScreenshotModeEnabled.collectAsStateWithLifecycle()
    if (!unlocked) return
    PreferenceHubSegmentedGroup(
        title = stringResource(R.string.settings_demo_mode_header),
    ) {
        row {
            SettingsToggleRow(
                label = stringResource(R.string.settings_demo_mode_enabled),
                checked = enabled,
                onCheckedChange = { demoMode.setEnabled(it) },
            )
        }
        row {
            SettingsToggleRow(
                label = stringResource(R.string.android_settings_demo_mode_screenshot),
                checked = screenshot,
                onCheckedChange = { demoMode.setScreenshotModeEnabled(it) },
            )
        }
    }
    PreferenceHubFooter(
        stringResource(R.string.settings_demo_mode_footer),
    )
}

internal enum class DeviceIdentitySheet {
    IMPORT,
    REGENERATE,
}

internal fun generatedPublicKeyAccessibilityLabel(publicKey: ByteArray): String =
    publicKey.toUppercaseHex().chunked(HEX_CHARS_PER_BYTE).joinToString(", ")

private const val HEX_CHARS_PER_BYTE = 2

@Composable
internal fun DeviceIdentityHeader(nodeName: String, manufacturer: String) {
    ListItem(
        supportingContent = {
            Text(
                text = manufacturer,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        leadingContent = {
            Icon(
                painter = painterResource(AppIcons.Memory),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth(),
    ) { Text(nodeName) }
}

@Composable
internal fun PublicKeyRow(enabled: Boolean, onOpen: () -> Unit) {
    ListItem(
        leadingContent = {
            Icon(painter = painterResource(AppIcons.Key), contentDescription = null)
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onOpen),
    ) { Text(stringResource(R.string.settings_device_info_public_key)) }
}

internal fun formatStorage(usedKB: Long, totalKB: Long): String =
    "${formatMemoryBytes(usedKB * BYTES_PER_KILOBYTE)} / ${formatMemoryBytes(totalKB * BYTES_PER_KILOBYTE)}"

internal fun formatMemoryBytes(bytes: Long): String {
    if (bytes < BYTES_PER_KILOBYTE) return "$bytes bytes"
    var value = bytes.toDouble() / BYTES_PER_KILOBYTE
    var unit = 0
    while (value >= BYTES_PER_KILOBYTE && unit < MEMORY_UNITS.lastIndex) {
        value /= BYTES_PER_KILOBYTE
        unit += 1
    }
    return "${formatMemoryNumber(value)} ${MEMORY_UNITS[unit]}"
}

private fun formatMemoryNumber(value: Double): String {
    val rounded = round(value * MEMORY_DECIMAL_PRECISION) / MEMORY_DECIMAL_PRECISION
    return if (rounded >= WHOLE_MEMORY_UNIT_THRESHOLD || rounded == rounded.toLong().toDouble()) {
        rounded.toLong().toString()
    } else {
        rounded.toString()
    }
}

private const val BYTES_PER_KILOBYTE = 1024L
private const val MEMORY_DECIMAL_PRECISION = 10.0
private const val WHOLE_MEMORY_UNIT_THRESHOLD = 10.0
private val MEMORY_UNITS = arrayOf("KB", "MB", "GB", "TB")

@Composable
fun FeedbackSettingsScreen(
    onOpenUrl: (String) -> Unit,
    onExportLogs: suspend () -> String = { "" },
    onClearLogs: suspend () -> Unit = {},
    onShareExport: (String) -> Unit = {},
    collectionEnabled: Boolean = false,
    hasPendingCrashLogs: suspend () -> Boolean = { false },
    onEnableCollection: suspend () -> Boolean = { false },
    onDisableCollection: suspend () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(modifier.preferenceHubScroll()) {
        PreferenceHubFooter(stringResource(R.string.settings_feedback_header_body))
        PreferenceHubSegmentedGroup {
            row {
                PreferenceHubLinkRow(
                    label = stringResource(R.string.settings_feedback_git_hub_link),
                    icon = AppIcons.Terminal,
                    onClick = { onOpenUrl(FEEDBACK_GITHUB_ISSUES_URL) },
                )
            }
            row {
                PreferenceHubLinkRow(
                    label = stringResource(R.string.settings_feedback_email_link),
                    icon = AppIcons.AlternateEmail,
                    onClick = { onOpenUrl(SUPPORT_CONTACT_MAILTO) },
                )
            }
        }
        DiagnosticsLogSection(
            onExportLogs = onExportLogs,
            onClearLogs = onClearLogs,
            onShareExport = onShareExport,
            collectionEnabled = collectionEnabled,
            hasPendingCrashLogs = hasPendingCrashLogs,
            onEnableCollection = onEnableCollection,
            onDisableCollection = onDisableCollection,
            modifier = Modifier.padding(top = PreferenceHubSectionGap),
        )
    }
}

const val FEEDBACK_GITHUB_ISSUES_URL = "https://github.com/MeshCore-One/MeshCoreOne/issues"

internal data class NodeNameSave(
    val name: String,
    val inFlight: Boolean,
    val onSave: suspend (String) -> Unit,
    val onSaving: (Boolean) -> Unit,
    override val onError: (String?) -> Unit,
    override val settingsErrorText: (Throwable) -> String,
    override val retryAlert: RetryAlertState,
    override val onMaxRetriesExceeded: () -> Unit,
) : SettingsWriteCallbacks

internal fun launchNodeNameSave(scope: CoroutineScope, request: NodeNameSave) {
    val clampedName = request.name.trim().utf8BytePrefix(MAX_USABLE_NAME_BYTES)
    if (clampedName.isEmpty() || request.inFlight) return
    request.onSaving(true)
    request.onError(null)
    scope.launchRetryableSettingsWrite(
        report = request.settingsWriteReport { launchNodeNameSave(scope, request) },
        onFinished = { request.onSaving(false) },
    ) {
        request.onSave(clampedName)
    }
}
