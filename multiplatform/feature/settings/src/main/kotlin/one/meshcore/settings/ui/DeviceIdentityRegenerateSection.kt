package one.meshcore.settings.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import one.meshcore.core.resources.R
import one.meshcore.model.toUppercaseHex
import one.meshcore.settings.KeyGenerationService
import one.meshcore.settings.VanityPrefix
import one.meshcore.ui.AppHaptics
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.plainTextClipEntry
import one.meshcore.ui.rememberAppHaptics

private val PREFIX_SECTION_GAP = 8.dp
private val PREFIX_FIELD_GAP = 4.dp

@Composable
internal fun RegenerateIdentitySection(
    busy: Boolean,
    rejectedMessage: String,
    featureDisabledMessage: String,
    sessionText: (Throwable) -> String,
    onBusyChange: (Boolean) -> Unit,
    onError: (String?) -> Unit,
    onImportPrivateKey: suspend (ByteArray) -> Unit,
    onGenerateIdentity: suspend (String?) -> KeyGenerationService.GeneratedIdentity,
    onSuccess: () -> Unit = {},
    haptics: AppHaptics,
    scope: CoroutineScope,
) {
    var vanityPrefix by remember { mutableStateOf("") }
    var isGenerating by remember { mutableStateOf(false) }
    var isImporting by remember { mutableStateOf(false) }
    var generatedIdentity by remember { mutableStateOf<KeyGenerationService.GeneratedIdentity?>(null) }
    var showReplaceConfirm by remember { mutableStateOf(false) }
    var prefixError by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            generatedIdentity?.expandedPrivateKey?.fill(0)
            generatedIdentity = null
        }
    }
    val lengthError = stringResource(R.string.android_settings_regenerate_identity_prefix_error_invalid_length)
    val reservedError = stringResource(R.string.settings_regenerate_identity_prefix_error_reserved)
    val maxAttemptsError =
        stringResource(R.string.localizable_error_key_generation_max_attempts_exceeded)
    val randomFailedError =
        stringResource(R.string.localizable_error_key_generation_random_generation_failed)
    val generatingLabel = stringResource(R.string.settings_regenerate_identity_generating)
    val importingLabel = stringResource(R.string.settings_regenerate_identity_importing)
    var prefixExpanded by remember { mutableStateOf(false) }
    val prefixDescription = stringResource(
        if (prefixExpanded) {
            R.string.android_chats_message_action_expanded
        } else {
            R.string.android_chats_message_action_collapsed
        },
    )

    PreferenceHubCard(title = stringResource(R.string.settings_regenerate_identity_sheet_title)) {
        Column(Modifier.padding(PreferenceHubCardPadding)) {
            Text(
                text = stringResource(R.string.settings_regenerate_identity_sheet_explanation),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = PREFIX_SECTION_GAP),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) { stateDescription = prefixDescription }
                    .clickable(role = Role.Button) { prefixExpanded = !prefixExpanded }
                    .padding(vertical = PREFIX_SECTION_GAP),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.settings_regenerate_identity_prefix_label),
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    painter = painterResource(if (prefixExpanded) AppIcons.KeyboardArrowUp else AppIcons.ExpandMore),
                    contentDescription = null,
                )
            }
            if (prefixExpanded) {
                AppOutlinedTextField(
                    value = vanityPrefix,
                    onValueChange = {
                        vanityPrefix = VanityPrefix.sanitize(it)
                        prefixError = null
                        onError(null)
                    },
                    placeholder = {
                        Text(stringResource(R.string.settings_regenerate_identity_prefix_placeholder))
                    },
                    modifier = Modifier.fillMaxWidth().padding(bottom = PREFIX_FIELD_GAP),
                    singleLine = true,
                    enabled = !busy && !isGenerating,
                    isError = prefixError != null,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Characters,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Done,
                    ),
                )
                prefixError?.let { message ->
                    NodeConfigErrorLabel(message, icon = AppIcons.Warning)
                }
            }
            Text(
                text = stringResource(R.string.settings_regenerate_identity_prefix_footer),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = PREFIX_SECTION_GAP),
            )
            OutlinedButton(
                onClick = {
                    launchIdentityGeneration(
                        scope,
                        IdentityGeneration(
                            prefix = vanityPrefix.trim(),
                            lengthError = lengthError,
                            reservedError = reservedError,
                            maxAttemptsError = maxAttemptsError,
                            randomFailedError = randomFailedError,
                            onPrefixError = { prefixError = it },
                            onError = onError,
                            onBusyChange = onBusyChange,
                            onGeneratingChange = { isGenerating = it },
                            onGenerated = { next ->
                                generatedIdentity?.expandedPrivateKey?.fill(0)
                                generatedIdentity = next
                            },
                            generate = onGenerateIdentity,
                        ),
                    )
                },
                enabled = !busy && !isGenerating,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (isGenerating) {
                        generatingLabel
                    } else if (generatedIdentity != null) {
                        stringResource(R.string.android_settings_regenerate_identity_generate_another)
                    } else {
                        stringResource(R.string.settings_regenerate_identity_generate)
                    },
                )
            }

            generatedIdentity?.let { identity ->
                GeneratedIdentityPreview(identity)
                OutlinedButton(
                    onClick = { showReplaceConfirm = true },
                    enabled = !busy && !isGenerating,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) {
                    Text(
                        if (isImporting) {
                            importingLabel
                        } else {
                            stringResource(R.string.settings_regenerate_identity_replace)
                        },
                    )
                }
            }
        }
    }

    if (showReplaceConfirm) {
        val identity = generatedIdentity
        ReplaceIdentityConfirmDialog(
            onDismiss = { showReplaceConfirm = false },
            onConfirm = {
                showReplaceConfirm = false
                launchIdentityReplace(
                    scope,
                    IdentityReplace(
                        identity = identity,
                        featureDisabledMessage = featureDisabledMessage,
                        rejectedMessage = rejectedMessage,
                        sessionText = sessionText,
                        onError = onError,
                        onBusyChange = onBusyChange,
                        onImportingChange = { isImporting = it },
                        onImportPrivateKey = onImportPrivateKey,
                        onCleared = {
                            generatedIdentity?.expandedPrivateKey?.fill(0)
                            generatedIdentity = null
                            vanityPrefix = ""
                        },
                        onHapticSuccess = { haptics.success() },
                        onSuccess = onSuccess,
                    ),
                )
            },
        )
    }
}

@Composable
internal fun GeneratedIdentityPreview(identity: KeyGenerationService.GeneratedIdentity) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    val publicHex = identity.publicKey.toUppercaseHex()
    val privateHex = identity.expandedPrivateKey.toUppercaseHex()
    val copyHex: (String, Boolean) -> Unit = { hex, sensitive ->
        scope.launch {
            clipboard.setClipEntry(plainTextClipEntry(hex, isSensitive = sensitive))
            haptics.success()
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ListItem(
            supportingContent = {
                Text(
                    text = publicHex,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.semantics {
                        contentDescription = generatedPublicKeyAccessibilityLabel(identity.publicKey)
                    },
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.settings_public_key_header),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedButton(
            onClick = { copyHex(publicHex, false) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.settings_public_key_copy))
        }
        ListItem(
            supportingContent = {
                Text(
                    text = privateHex,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.settings_private_key_header),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedButton(
            onClick = { copyHex(privateHex, true) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.settings_public_key_copy))
        }
    }
}

internal data class IdentityGeneration(
    val prefix: String,
    val lengthError: String,
    val reservedError: String,
    val maxAttemptsError: String,
    val randomFailedError: String,
    val onPrefixError: (String?) -> Unit,
    val onError: (String?) -> Unit,
    val onBusyChange: (Boolean) -> Unit,
    val onGeneratingChange: (Boolean) -> Unit,
    val onGenerated: (KeyGenerationService.GeneratedIdentity) -> Unit,
    val generate: suspend (hexPrefix: String?) -> KeyGenerationService.GeneratedIdentity,
)

internal data class IdentityReplace(
    val identity: KeyGenerationService.GeneratedIdentity?,
    override val featureDisabledMessage: String,
    override val rejectedMessage: String,
    override val sessionText: (Throwable) -> String,
    override val onError: (String?) -> Unit,
    override val onBusyChange: (Boolean) -> Unit,
    override val onImportingChange: (Boolean) -> Unit,
    val onImportPrivateKey: suspend (ByteArray) -> Unit,
    override val onCleared: () -> Unit,
    override val onHapticSuccess: () -> Unit,
    override val onSuccess: () -> Unit,
) : IdentityWriteRequest

@Suppress("TooGenericExceptionCaught")
internal fun launchIdentityGeneration(scope: CoroutineScope, request: IdentityGeneration) {
    if (!scope.isActive) return
    val prefix = request.prefix
    if (prefix.isNotEmpty()) {
        when (VanityPrefix.validate(prefix)) {
            VanityPrefix.Validation.InvalidLength, VanityPrefix.Validation.InvalidHex -> {
                request.onPrefixError(request.lengthError)
                return
            }
            VanityPrefix.Validation.Reserved -> {
                request.onPrefixError(request.reservedError)
                return
            }
            VanityPrefix.Validation.Ok -> Unit
        }
    }
    request.onGeneratingChange(true)
    request.onBusyChange(true)
    request.onPrefixError(null)
    request.onError(null)
    scope.launch {
        try {
            val next = request.generate(prefix.takeIf { it.isNotEmpty() })
            if (!isActive) {
                next.expandedPrivateKey.fill(0)
                return@launch
            }
            request.onGenerated(next)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val dialog = keyGenerationFailureDialogMessage(
                error,
                maxAttempts = request.maxAttemptsError,
                randomFailed = request.randomFailedError,
            )
            if (dialog == null) {
                request.onPrefixError(request.reservedError)
            } else {
                request.onError(dialog)
            }
        } finally {
            request.onGeneratingChange(false)
            request.onBusyChange(false)
        }
    }
}

internal fun launchIdentityReplace(scope: CoroutineScope, request: IdentityReplace) {
    if (!scope.isActive) return
    val identity = request.identity ?: return
    val keyCopy = identity.expandedPrivateKey.copyOf()
    val job = launchIdentityWrite(scope, request) {
        try {
            request.onImportPrivateKey(keyCopy)
            identity.expandedPrivateKey.fill(0)
        } finally {
            keyCopy.fill(0)
        }
    }
    job.invokeOnCompletion { keyCopy.fill(0) }
}

fun keyGenerationFailureDialogMessage(error: Throwable, maxAttempts: String, randomFailed: String): String? =
    when (error) {
        is KeyGenerationService.Error.MaxAttemptsExceeded -> maxAttempts
        is KeyGenerationService.Error.ReservedPrefix -> null
        else -> randomFailed
    }
