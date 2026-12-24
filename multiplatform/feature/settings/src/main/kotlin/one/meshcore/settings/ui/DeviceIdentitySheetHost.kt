package one.meshcore.settings.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.CoroutineScope
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.core.resources.R
import one.meshcore.settings.KeyGenerationService
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.LocalOverlayBackLock
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubTopPadding
import one.meshcore.ui.ScopedSecureWindowEffect
import one.meshcore.ui.ShellCoverDialog
import one.meshcore.ui.ShellCoverScaffold
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.radioConnectionHint
import one.meshcore.ui.rememberAppHaptics

@Composable
internal fun IdentityKeyActions(
    onImportPrivateKey: suspend (ByteArray) -> Unit,
    onGenerateIdentity: suspend (String?) -> KeyGenerationService.GeneratedIdentity,
    showImport: Boolean = true,
    showRegenerate: Boolean = true,
    onSuccess: () -> Unit = {},
    onBusyChange: (Boolean) -> Unit = {},
    actionScope: CoroutineScope? = null,
) {
    val compositionScope = rememberCoroutineScope()
    val scope = actionScope ?: compositionScope
    val haptics = rememberAppHaptics()
    var busy by remember { mutableStateOf(false) }
    val publishBusy = { next: Boolean ->
        busy = next
        onBusyChange(next)
    }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val rejectedMessage = stringResource(R.string.settings_regenerate_identity_error_device_rejected)
    val featureDisabledMessage = stringResource(R.string.settings_regenerate_identity_error_feature_disabled)
    val invalidHexMessage = stringResource(R.string.settings_import_key_error_invalid_hex)
    val invalidKeyMessage = stringResource(R.string.settings_import_key_error_invalid_key)
    val sessionText = rememberSettingsErrorText()

    if (showImport) {
        ImportPrivateKeySection(
            busy = busy,
            rejectedMessage = rejectedMessage,
            featureDisabledMessage = featureDisabledMessage,
            invalidHexMessage = invalidHexMessage,
            invalidKeyMessage = invalidKeyMessage,
            sessionText = sessionText,
            onBusyChange = publishBusy,
            onError = { errorMessage = it },
            onImportPrivateKey = onImportPrivateKey,
            onSuccess = onSuccess,
            haptics = haptics,
            scope = scope,
        )
    }
    if (showRegenerate) {
        RegenerateIdentitySection(
            busy = busy,
            rejectedMessage = rejectedMessage,
            featureDisabledMessage = featureDisabledMessage,
            sessionText = sessionText,
            onBusyChange = publishBusy,
            onError = { errorMessage = it },
            onImportPrivateKey = onImportPrivateKey,
            onGenerateIdentity = onGenerateIdentity,
            onSuccess = onSuccess,
            haptics = haptics,
            scope = scope,
        )
    }
    errorMessage?.let { message ->
        ThreadErrorDialog(message = message, onDismiss = { errorMessage = null })
    }
}

@Composable
internal fun DeviceIdentityEntrySection(
    isDeviceConnected: Boolean,
    isConfigImportApplying: Boolean = false,
    onImport: () -> Unit,
    onRegenerate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val rowEnabled = isDeviceConnected && !isConfigImportApplying
    PreferenceHubSegmentedGroup(
        modifier = modifier,
        title = stringResource(R.string.settings_regenerate_identity_header),
    ) {
        row {
            IdentityEntryRow(
                title = stringResource(R.string.settings_import_key_title),
                icon = AppIcons.CloudDownload,
                enabled = rowEnabled,
                onClick = onImport,
            )
        }
        row {
            IdentityEntryRow(
                title = stringResource(R.string.settings_regenerate_identity_title),
                icon = AppIcons.Sync,
                enabled = rowEnabled,
                onClick = onRegenerate,
            )
        }
    }
}

@Composable
private fun IdentityEntryRow(title: String, @DrawableRes icon: Int, enabled: Boolean, onClick: () -> Unit) {
    val headlineColor = if (enabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
    }
    ListItem(
        leadingContent = {
            if (enabled) {
                Icon(painter = painterResource(icon), contentDescription = null)
            } else {
                Icon(painter = painterResource(icon), contentDescription = null, tint = headlineColor)
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .fillMaxWidth()
            .radioConnectionHint(enabled)
            .clickable(enabled = enabled, onClick = onClick),
    ) { Text(text = title, color = headlineColor) }
}

@Composable
internal fun IdentitySheetTopBar(title: String, busy: Boolean, onBack: () -> Unit, modifier: Modifier = Modifier) {
    AppNestedTopBar(title = title, onBack = onBack, backEnabled = !busy, modifier = modifier)
}

@Composable
internal fun DeviceIdentitySheetHost(
    sheet: DeviceIdentitySheet,
    onImportPrivateKey: suspend (ByteArray) -> Unit,
    onGenerateIdentity: suspend (String?) -> KeyGenerationService.GeneratedIdentity,
    onDismiss: () -> Unit,
    actionScope: CoroutineScope? = null,
) {
    var busy by remember { mutableStateOf(false) }
    val title = identitySheetTitle(sheet)
    val dismiss = { if (!busy) onDismiss() }
    ShellCoverDialog(
        onDismiss = dismiss,
        title = null,
        dismissEnabled = !busy,
    ) { innerPadding ->
        DeviceIdentitySheetBody(
            sheet = sheet,
            title = title,
            busy = busy,
            onImportPrivateKey = onImportPrivateKey,
            onGenerateIdentity = onGenerateIdentity,
            onDismiss = dismiss,
            onSuccess = onDismiss,
            onBusyChange = { busy = it },
            actionScope = actionScope,
            modifier = Modifier.padding(innerPadding),
        )
    }
}

@Composable
fun DeviceIdentityOverlayHost(modeName: String, onDismiss: () -> Unit) {
    val advancedVm: AdvancedSettingsViewModel = metroViewModel()
    val onImportPrivateKey = advancedVm.onImportPrivateKey
    if (onImportPrivateKey == null) {
        ShellCoverScaffold(onDismiss = onDismiss, title = null) { innerPadding ->
            Column(Modifier.fillMaxSize().padding(innerPadding)) {}
        }
        return
    }
    val sheet = remember(modeName) {
        DeviceIdentitySheet.entries.firstOrNull { it.name == modeName } ?: DeviceIdentitySheet.IMPORT
    }
    var busy by remember(sheet) { mutableStateOf(false) }
    val backLock = LocalOverlayBackLock.current
    DisposableEffect(backLock) {
        onDispose { backLock?.invoke(false) }
    }
    val dismiss = { if (!busy) onDismiss() }
    ShellCoverScaffold(
        onDismiss = dismiss,
        title = null,
        dismissEnabled = !busy,
        installBackHandler = false,
    ) { innerPadding ->
        DeviceIdentitySheetBody(
            sheet = sheet,
            title = identitySheetTitle(sheet),
            busy = busy,
            onImportPrivateKey = onImportPrivateKey,
            onGenerateIdentity = advancedVm.onGenerateIdentity,
            onDismiss = dismiss,
            onSuccess = {
                busy = false
                backLock?.invoke(false)
                onDismiss()
            },
            onBusyChange = { active ->
                busy = active
                backLock?.invoke(active)
            },
            actionScope = advancedVm.destructiveScope,
            modifier = Modifier.padding(innerPadding),
        )
    }
}

@Composable
private fun identitySheetTitle(sheet: DeviceIdentitySheet): String = when (sheet) {
    DeviceIdentitySheet.IMPORT -> stringResource(R.string.settings_import_key_title)
    DeviceIdentitySheet.REGENERATE -> stringResource(R.string.settings_regenerate_identity_title)
}

@Composable
private fun DeviceIdentitySheetBody(
    sheet: DeviceIdentitySheet,
    title: String,
    busy: Boolean,
    onImportPrivateKey: suspend (ByteArray) -> Unit,
    onGenerateIdentity: suspend (String?) -> KeyGenerationService.GeneratedIdentity,
    onDismiss: () -> Unit,
    onSuccess: () -> Unit,
    onBusyChange: (Boolean) -> Unit,
    actionScope: CoroutineScope? = null,
    modifier: Modifier = Modifier,
) {
    ScopedSecureWindowEffect()
    Column(modifier.fillMaxSize()) {
        IdentitySheetTopBar(title = title, busy = busy, onBack = onDismiss)
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(top = PreferenceHubTopPadding, bottom = PreferenceHubSectionGap),
        ) {
            IdentityKeyActions(
                onImportPrivateKey = onImportPrivateKey,
                onGenerateIdentity = onGenerateIdentity,
                showImport = sheet == DeviceIdentitySheet.IMPORT,
                showRegenerate = sheet == DeviceIdentitySheet.REGENERATE,
                onSuccess = onSuccess,
                onBusyChange = onBusyChange,
                actionScope = actionScope,
            )
        }
    }
}
