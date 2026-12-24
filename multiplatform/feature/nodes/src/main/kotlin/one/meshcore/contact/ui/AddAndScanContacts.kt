package one.meshcore.contact.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import one.meshcore.avatar.AvatarCropGeometry
import one.meshcore.backup.ContactDto
import one.meshcore.contact.AddContactController
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactShareContent
import one.meshcore.contact.ContactStore
import one.meshcore.contact.PUBLIC_KEY_HEX_LENGTH
import one.meshcore.contact.ScanContactController
import one.meshcore.contact.ScanContactState
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.core.resources.R
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.toSpacedUppercaseHex
import one.meshcore.settings.ui.enabledContentHeadline
import one.meshcore.settings.ui.gatedContentColor
import one.meshcore.theme.DialogSystemBarAppearance
import one.meshcore.ui.AppNestedTopBar
import one.meshcore.ui.AppOutlinedTextField
import one.meshcore.ui.ConnectedToggleGroup
import one.meshcore.ui.EMPTY_STATE_ICON_SIZE
import one.meshcore.ui.FilledButtonProgress
import one.meshcore.ui.IMAGE_OVERLAY_CONTENT_COLOR
import one.meshcore.ui.PreferenceHubCard
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubHorizontalPadding
import one.meshcore.ui.PreferenceHubSectionGap
import one.meshcore.ui.PreferenceHubSelectableValueRow
import one.meshcore.ui.PreferenceHubTopPadding
import one.meshcore.ui.ScanPermissionDenied
import one.meshcore.ui.ScanQrOverlayCaption
import one.meshcore.ui.ScanQrViewfinderFrame
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.icons.CloseIconButton
import one.meshcore.ui.icons.ConfirmIconButton
import one.meshcore.ui.preferenceHubFormScroll
import one.meshcore.ui.rememberAccessibilityAnnouncer
import one.meshcore.ui.rememberAppHaptics
import one.meshcore.ui.rememberShellCopyAction

private const val HEX_RADIX = 16

private fun String.hexOnlyLower(): String = filter { it.digitToIntOrNull(HEX_RADIX) != null }.lowercase()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddContactScreen(
    controller: AddContactController,
    onScanRequested: () -> Unit,
    onCancel: () -> Unit,
    onAdded: () -> Unit,
    modifier: Modifier = Modifier,
    readClipboard: () -> String? = { null },
    commitScope: CoroutineScope = rememberCoroutineScope(),
    radioId: () -> Uuid? = { null },
    onViewExisting: ((ContactDto) -> Unit)? = null,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val haptics = rememberAppHaptics()
    val activeRadioId = radioId()

    LaunchedEffect(controller, state.normalizedPublicKeyHex, activeRadioId) {
        controller.resolveExistingContact()
    }

    LaunchedEffect(state.error) {
        if (state.error != null) haptics.failure()
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            AppNestedTopBar(
                title = stringResource(R.string.contacts_add_title),
                onBack = onCancel,
                backEnabled = !state.isSubmitting,
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .fillMaxSize()
                .padding(top = PreferenceHubTopPadding, bottom = PreferenceHubSectionGap),
            verticalArrangement = Arrangement.spacedBy(PreferenceHubSectionGap),
        ) {
            Column(
                modifier = preferenceHubFormScroll(),
                verticalArrangement = Arrangement.spacedBy(PreferenceHubSectionGap),
            ) {
                PreferenceHubCard {
                    val scanEnabled = !state.isSubmitting
                    ListItem(
                        leadingContent = {
                            Icon(
                                painter = painterResource(AppIcons.QrCodeScanner),
                                contentDescription = null,
                                tint = gatedContentColor(
                                    scanEnabled,
                                    MaterialTheme.colorScheme.onSurfaceVariant,
                                ),
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = scanEnabled, onClick = onScanRequested),
                    ) {
                        enabledContentHeadline(
                            stringResource(R.string.contacts_add_scan_qr),
                            scanEnabled,
                        )
                    }
                }
                PreferenceHubCard(
                    title = stringResource(R.string.contacts_add_type),
                    titleEnabled = !state.isSubmitting,
                ) {
                    TypePicker(
                        selected = state.type,
                        enabled = !state.isSubmitting,
                        onSelect = controller::setType,
                    )
                }
                PreferenceHubCard {
                    Column(
                        modifier = Modifier.padding(PreferenceHubCardPadding),
                        verticalArrangement = Arrangement.spacedBy(PreferenceHubCardPadding),
                    ) {
                        NameField(
                            name = state.name,
                            enabled = !state.isSubmitting,
                            onChange = controller::setName,
                        )
                        PublicKeyField(
                            hex = state.publicKeyHex,
                            normalizedCount = state.normalizedPublicKeyHex.length,
                            isValid = state.isValidPublicKey,
                            isAlreadyAdded = state.existingContact != null,
                            enabled = !state.isSubmitting,
                            onChange = { controller.setPublicKeyHex(it.hexOnlyLower()) },
                        )
                    }
                }
                PreferenceHubFooter(
                    stringResource(R.string.contacts_add_public_key_footer, PUBLIC_KEY_HEX_LENGTH),
                    enabled = !state.isSubmitting,
                )
                OutlinedButton(
                    onClick = { controller.pasteUrl(readClipboard()) },
                    enabled = !state.isSubmitting,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PreferenceHubHorizontalPadding),
                ) { Text(stringResource(R.string.contacts_add_paste_url)) }
                if (state.pasteFailed) {
                    Text(
                        stringResource(R.string.contacts_add_error_invalid_url),
                        style = MaterialTheme.typography.bodySmall,
                        color = addContactPasteErrorColor(
                            state.isSubmitting,
                            MaterialTheme.colorScheme.error,
                        ),
                        modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding),
                    )
                } else {
                    PreferenceHubFooter(
                        stringResource(R.string.contacts_add_paste_url_footer),
                        enabled = !state.isSubmitting,
                    )
                }

                state.error?.let { error ->
                    Text(
                        error.message(),
                        style = MaterialTheme.typography.bodySmall,
                        color = addContactSubmitErrorColor(
                            state.isSubmitting,
                            MaterialTheme.colorScheme.error,
                        ),
                        modifier = Modifier.padding(horizontal = PreferenceHubHorizontalPadding),
                    )
                }
            }
            val existing = state.existingContact
            if (existing != null) {
                val viewLabel = stringResource(R.string.contacts_add_view)
                val viewAccessibility = stringResource(R.string.contacts_add_view_accessibility)
                Button(
                    onClick = {
                        if (existing.radioID != radioId()) {
                            controller.clearExistingContact()
                        } else {
                            onViewExisting?.invoke(existing) ?: onAdded()
                        }
                    },
                    enabled = !state.isSubmitting,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PreferenceHubHorizontalPadding)
                        .semantics { contentDescription = viewAccessibility },
                ) {
                    Text(viewLabel)
                }
            } else {
                Button(
                    onClick = {
                        commitScope.launch {
                            controller.add {
                                val duplicate = controller.state.value.existingContact
                                if (duplicate != null && onViewExisting != null) {
                                    onViewExisting(duplicate)
                                } else {
                                    haptics.success()
                                    onAdded()
                                }
                            }
                        }
                    },
                    enabled = state.canAdd && !state.isSubmitting,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PreferenceHubHorizontalPadding),
                ) {
                    if (state.isSubmitting) {
                        FilledButtonProgress()
                    }
                    Text(stringResource(R.string.contacts_add_add))
                }
            }
        }
    }
}

@Composable
private fun TypePicker(selected: ContactType, enabled: Boolean, onSelect: (ContactType) -> Unit) {
    ConnectedToggleGroup(
        items = ContactType.entries,
        selected = selected,
        onSelect = onSelect,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .padding(PreferenceHubCardPadding),
        label = { it.kindLabel() },
    )
}

@Composable
private fun NameField(name: String, enabled: Boolean, onChange: (String) -> Unit) {
    AppOutlinedTextField(
        value = name,
        onValueChange = onChange,
        enabled = enabled,
        singleLine = true,
        label = { Text(stringResource(R.string.contacts_add_name)) },
        placeholder = { Text(stringResource(R.string.contacts_add_contact_name)) },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun PublicKeyField(
    hex: String,
    normalizedCount: Int,
    isValid: Boolean,
    isAlreadyAdded: Boolean,
    enabled: Boolean,
    onChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        AppOutlinedTextField(
            value = hex,
            onValueChange = onChange,
            enabled = enabled,
            singleLine = true,
            label = { Text(stringResource(R.string.contacts_add_public_key)) },
            placeholder = {
                Text(stringResource(R.string.contacts_add_hex_placeholder, PUBLIC_KEY_HEX_LENGTH))
            },
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.fillMaxWidth(),
        )
        if (hex.isNotEmpty()) {
            val tint = when {
                isAlreadyAdded -> MaterialTheme.colorScheme.onSurfaceVariant
                isValid -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.error
            }
            val statusColor = addContactKeyStatusColor(enabled, tint)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(ADD_CONTACT_KEY_STATUS_ICON_GAP),
            ) {
                Icon(
                    painter = painterResource(
                        if (isAlreadyAdded || isValid) ADD_CONTACT_VALID_ICON else ADD_CONTACT_INVALID_COUNT_ICON,
                    ),
                    contentDescription = null,
                    tint = statusColor,
                    modifier = Modifier.size(ADD_CONTACT_KEY_STATUS_ICON_SIZE),
                )
                Text(
                    when {
                        isAlreadyAdded -> stringResource(R.string.contacts_add_already_added)
                        isValid -> stringResource(R.string.contacts_add_valid)
                        else -> stringResource(
                            R.string.contacts_add_character_count,
                            normalizedCount,
                            PUBLIC_KEY_HEX_LENGTH,
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = statusColor,
                )
            }
        }
    }
}

@Composable
fun AddContactRoot(
    contactService: () -> ContactService?,
    radioId: () -> Uuid?,
    isRadioConnected: () -> Boolean = { false },
    maxContacts: () -> Int?,
    now: () -> Long,
    onScanRequested: () -> Unit,
    onCancel: () -> Unit,
    onAdded: () -> Unit,
    modifier: Modifier = Modifier,
    readClipboard: () -> String? = { null },
    contactStore: () -> ContactStore? = { contactService()?.store },
    onViewExisting: ((ContactDto) -> Unit)? = null,
) {
    val errorText = rememberContactServiceErrorText()
    val host = rememberAddContactHostViewModel(
        contactService = contactService,
        contactStore = contactStore,
        radioId = radioId,
        isRadioConnected = isRadioConnected,
        maxContacts = maxContacts,
        now = now,
        errorText = errorText,
    )
    AddContactScreen(
        controller = host.controller,
        onScanRequested = onScanRequested,
        onCancel = onCancel,
        onAdded = onAdded,
        modifier = modifier,
        readClipboard = readClipboard,
        commitScope = host.submitScope,
        radioId = radioId,
        onViewExisting = onViewExisting,
    )
}

private val ADD_CONTACT_KEY_STATUS_ICON_SIZE = 14.dp
private val ADD_CONTACT_KEY_STATUS_ICON_GAP = 4.dp

internal val ADD_CONTACT_VALID_ICON get() = AppIcons.CheckCircle

internal val ADD_CONTACT_INVALID_COUNT_ICON get() = AppIcons.Warning

@Composable
internal fun addContactKeyStatusColor(enabled: Boolean, color: Color): Color = gatedContentColor(enabled, color)

@Composable
internal fun addContactPasteErrorColor(isSubmitting: Boolean, color: Color): Color =
    gatedContentColor(!isSubmitting, color)

@Composable
internal fun addContactSubmitErrorColor(isSubmitting: Boolean, color: Color): Color =
    gatedContentColor(!isSubmitting, color)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactQrShareSheet(
    contactName: String,
    publicKey: ByteArray,
    contactType: ContactType,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
    encode: QrEncoder = { _, _ -> null },
    onCopy: (String) -> Unit = {},
    onShare: (text: String, subject: String) -> Unit = { _, _ -> },
) {
    val uri = remember(contactName, publicKey, contactType) {
        ContactShareContent.uri(name = contactName, publicKey = publicKey, type = contactType)
    }
    val spacedKey = remember(publicKey) { publicKey.toSpacedUppercaseHex() }
    val shareSubject = stringResource(R.string.contacts_qr_share_subject)
    val snackbarHostState = remember { SnackbarHostState() }
    val handleCopy = rememberShellCopyAction(onCopy = onCopy, snackbarHostState = snackbarHostState)

    Box(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 4.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.contacts_qr_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                CloseIconButton(onClick = onDone)
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    QrImage(payload = uri, encode = encode)

                    Text(contactName, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)

                    PreferenceHubSelectableValueRow(
                        stringResource(R.string.contacts_add_public_key),
                        spacedKey,
                        headlineColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                CopyButton(onCopy = { handleCopy(ContactShareContent.compactPublicKeyHex(publicKey)) })
                OutlinedButton(
                    onClick = { onShare(uri, shareSubject) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.contacts_qr_share))
                }
            }
        }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun CopyButton(onCopy: () -> Unit) {
    val haptics = rememberAppHaptics()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(ContactShareContent.COPY_FEEDBACK_MS)
            copied = false
        }
    }
    Button(
        onClick = {
            onCopy()
            copied = true
            haptics.success()
        },
        enabled = !copied,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            stringResource(if (copied) R.string.contacts_qr_copied else R.string.contacts_qr_copy),
        )
    }
}

@Composable
fun ContactScanScreen(
    controller: ScanContactController,
    modifier: Modifier = Modifier,
    scanner: ContactQrScanner = { _, _, _ -> ScannerUnavailable() },
    onOpenSettings: () -> Unit = {},
    onScanSuccess: () -> Unit = {},
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val haptics = rememberAppHaptics()

    LaunchedEffect(state.selectionTick) {
        if (state.selectionTick > 0) haptics.selection()
    }
    LaunchedEffect(state.errorTick) {
        if (state.errorTick > 0) haptics.failure()
    }

    LaunchedEffect(state.successTick) {
        if (state.successTick > 0) onScanSuccess()
    }

    if (state.scannedContact != null) {
        ScannedContactReview(
            state = state,
            onPrimaryAction = controller::onPrimaryAction,
            onScanAgain = controller::resetToScanner,
            modifier = modifier.fillMaxSize(),
        )
        return
    }

    if (state.permissionDenied || state.cameraUnavailable) {
        if (state.permissionDenied) {
            PermissionDenied(onOpenSettings = onOpenSettings, modifier = modifier.fillMaxSize())
        } else {
            ScannerUnavailable(modifier = modifier.fillMaxSize(), onRetry = controller::resetToScanner)
        }
        return
    }

    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        scanner(controller::onDecoded, controller::onPermissionDenied, controller::onCameraUnavailable)

        ScanQrViewfinderFrame()

        Column(
            modifier = Modifier.fillMaxSize().padding(bottom = 50.dp),
            verticalArrangement = Arrangement.Bottom,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val scanError = state.error
            when {
                state.isResolvingScan -> {
                    ScanQrOverlayCaption(
                        text = stringResource(R.string.contacts_scan_importing),
                        leading = {
                            CircularProgressIndicator(
                                modifier = Modifier.size(SCAN_IMPORTING_SPINNER_SIZE),
                                color = MaterialTheme.colorScheme.inverseOnSurface,
                                strokeWidth = SCAN_IMPORTING_SPINNER_STROKE,
                            )
                        },
                    )
                }
                scanError != null -> ScanQrOverlayCaption(
                    text = scanError.message(),
                    error = true,
                    onClick = controller::clearError,
                )
                else -> ScanQrOverlayCaption(
                    text = stringResource(R.string.contacts_scan_instruction),
                )
            }
        }
    }
}

internal data class ScannedContactKind(val icon: Int, val label: Int)

internal fun scannedContactKind(type: ContactType): ScannedContactKind = when (type) {
    ContactType.CHAT -> ScannedContactKind(AppIcons.Person, R.string.contacts_node_kind_contact)
    ContactType.REPEATER -> ScannedContactKind(AppIcons.CellTower, R.string.contacts_node_kind_repeater)
    ContactType.ROOM -> ScannedContactKind(AppIcons.Forum, R.string.contacts_node_kind_room)
    ContactType.SENSOR -> ScannedContactKind(AppIcons.Memory, R.string.contacts_node_kind_sensor)
}

@Composable
internal fun ScannedContactReview(
    state: ScanContactState,
    onPrimaryAction: () -> Unit,
    onScanAgain: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scanned = state.scannedContact ?: return
    val existing = state.existingContact
    val name = existing?.displayName ?: scanned.name
    val type = existing?.contactType ?: scanned.contactType
    val kind = scannedContactKind(type)
    val icon = kind.icon
    val typeLabel = stringResource(kind.label)
    val announcer = rememberAccessibilityAnnouncer()
    val announcement = if (existing != null) {
        stringResource(R.string.contacts_add_already_added) + ", " + existing.displayName
    } else {
        scanned.name + ", " + typeLabel
    }
    LaunchedEffect(scanned) { announcer.announce(announcement) }
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(painter = painterResource(icon), contentDescription = null, modifier = Modifier.size(56.dp))
        Text(name, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Text(typeLabel, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (existing != null && scanned.name != name) {
            Text(
                stringResource(R.string.contacts_add_scanned_as, scanned.name),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            stringResource(R.string.contacts_add_public_key),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SelectionContainer {
            Text(
                scanned.publicKey.toSpacedUppercaseHex(),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
        }
        state.error?.let { error ->
            Text(error.message(), color = MaterialTheme.colorScheme.error)
        }
        val viewDescription = existing?.let {
            stringResource(R.string.contacts_add_view_accessibility, name)
        }
        val primaryModifier = if (viewDescription != null) {
            Modifier.fillMaxWidth().semantics {
                contentDescription = viewDescription
            }
        } else {
            Modifier.fillMaxWidth()
        }
        Button(onClick = onPrimaryAction, enabled = !state.isImporting, modifier = primaryModifier) {
            if (state.isImporting) {
                FilledButtonProgress()
            }
            Text(stringResource(if (existing == null) R.string.contacts_add_add else R.string.contacts_add_view))
        }
        Button(onClick = onScanAgain, enabled = !state.isImporting, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.contacts_scan_scan_again))
        }
    }
}

@Composable
private fun PermissionDenied(onOpenSettings: () -> Unit, modifier: Modifier = Modifier) {
    ScanPermissionDenied(
        icon = CONTACT_SCAN_PERMISSION_DENIED_ICON,
        glyphSize = EMPTY_STATE_ICON_SIZE,
        title = stringResource(R.string.contacts_scan_permission_title),
        message = stringResource(R.string.android_scan_camera_permission_message),
        settingsLabel = stringResource(R.string.contacts_list_open_settings),
        onOpenSettings = onOpenSettings,
        modifier = modifier,
    )
}

@Composable
fun ContactScanRoot(
    contactService: () -> ContactService?,
    radioId: () -> Uuid?,
    isRadioConnected: () -> Boolean = { false },
    maxContacts: () -> Int?,
    now: () -> Long,
    onScanned: (ContactDto) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    scanner: ContactQrScanner = { _, _, _ -> ScannerUnavailable() },
    onOpenSettings: () -> Unit = {},
    onScanSuccess: () -> Unit = {},
    contactStore: () -> ContactStore? = { contactService()?.store },
) {
    val errorText = rememberContactServiceErrorText()
    val unmappedError = stringResource(R.string.contacts_common_error_occurred)
    val announcer = rememberAccessibilityAnnouncer()
    val addedTemplate = stringResource(R.string.contacts_scan_accessibility_added)
    val currentOnScanned by rememberUpdatedState(onScanned)
    val currentAddedTemplate by rememberUpdatedState(addedTemplate)
    val host = rememberScanContactHostViewModel(
        contactService = contactService,
        contactStore = contactStore,
        radioId = radioId,
        isRadioConnected = isRadioConnected,
        maxContacts = maxContacts,
        now = now,
        errorText = errorText,
        unmappedError = { unmappedError },
    )
    val controller = host.controller
    LaunchedEffect(host) {
        host.scannedEvents.collect { event ->
            if (!event.wasExisting) {
                announcer.announce(formatTemplate(currentAddedTemplate, listOf(event.contact.name)))
            }
            currentOnScanned(event.contact)
        }
    }
    val state by controller.state.collectAsStateWithLifecycle()
    val existing = state.existingContact
    val title = when {
        state.scannedContact == null -> stringResource(R.string.contacts_scan_title)
        existing != null -> existing.displayName
        else -> stringResource(R.string.contacts_add_node_title)
    }
    Scaffold(
        topBar = { AppNestedTopBar(title = title, onBack = onBack) },
        modifier = modifier,
    ) { padding ->
        ContactScanScreen(
            controller = controller,
            modifier = Modifier.padding(padding),
            scanner = scanner,
            onOpenSettings = onOpenSettings,
            onScanSuccess = onScanSuccess,
        )
    }
}

internal val CONTACT_SCAN_UNAVAILABLE_ICON get() = AppIcons.QrCodeScanner

internal val CONTACT_SCAN_PERMISSION_DENIED_ICON get() = AppIcons.QrCodeScanner

private val SCAN_IMPORTING_SPINNER_SIZE = 18.dp
private val SCAN_IMPORTING_SPINNER_STROKE = 2.dp

private val CROP_GUIDE_STROKE = 2.dp
private const val DIM_OPACITY = 0.5f
private val ZOOM_RANGE = AvatarCropGeometry.MIN_SCALE..AvatarCropGeometry.MAX_SCALE
private const val ZOOM_STEPS = 12

internal fun avatarCropMaskColor(scrim: Color) = scrim.copy(alpha = DIM_OPACITY)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AvatarCropDialog(image: ImageBitmap, onCancel: () -> Unit, onComplete: (AvatarCropGeometry) -> Unit) {
    var geometry by remember(image) {
        mutableStateOf(
            AvatarCropGeometry(
                cropSize = AvatarCropGeometry.COMPACT_MAX_CROP_SIZE,
                imageWidth = image.width.toFloat(),
                imageHeight = image.height.toFloat(),
            ),
        )
    }
    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        DialogSystemBarAppearance(useDark = true)
        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            containerColor = MaterialTheme.colorScheme.scrim,
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.contacts_detail_avatar_crop_title)) },
                    navigationIcon = {
                        CloseIconButton(onClick = onCancel, tint = IMAGE_OVERLAY_CONTENT_COLOR)
                    },
                    actions = {
                        ConfirmIconButton(
                            onClick = { onComplete(geometry) },
                            contentDescription = stringResource(R.string.contacts_detail_avatar_crop_choose),
                            tint = IMAGE_OVERLAY_CONTENT_COLOR,
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color.Transparent,
                        titleContentColor = IMAGE_OVERLAY_CONTENT_COLOR,
                        navigationIconContentColor = IMAGE_OVERLAY_CONTENT_COLOR,
                        actionIconContentColor = IMAGE_OVERLAY_CONTENT_COLOR,
                    ),
                )
            },
        ) { innerPadding ->
            AvatarCropCanvas(
                image = image,
                geometry = geometry,
                onGeometryChange = { geometry = it },
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            )
        }
    }
}

@Composable
private fun AvatarCropCanvas(
    image: ImageBitmap,
    geometry: AvatarCropGeometry,
    onGeometryChange: (AvatarCropGeometry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val preview = stringResource(R.string.contacts_detail_avatar_crop_preview)
    val previewHint = stringResource(R.string.contacts_detail_avatar_crop_preview_hint)
    val moveUp = stringResource(R.string.contacts_detail_avatar_crop_move_up)
    val moveDown = stringResource(R.string.contacts_detail_avatar_crop_move_down)
    val moveLeft = stringResource(R.string.contacts_detail_avatar_crop_move_left)
    val moveRight = stringResource(R.string.contacts_detail_avatar_crop_move_right)
    val scheme = MaterialTheme.colorScheme
    BoxWithConstraints(modifier = modifier.background(scheme.scrim), contentAlignment = Alignment.Center) {
        val cropSize = with(density) {
            AvatarCropGeometry.cropSize(
                availableWidth = maxWidth.toPx(),
                availableHeight = maxHeight.toPx(),
                isRegularWidth = maxWidth >= AvatarCropGeometry.REGULAR_WIDTH_DP.dp,
            )
        }
        val resolved = if (geometry.cropSize == cropSize) geometry else geometry.withCropSize(cropSize)
        val latestResolved by rememberUpdatedState(resolved)
        val latestOnGeometryChange by rememberUpdatedState(onGeometryChange)
        val mask = remember { Path() }
        LaunchedEffect(cropSize) {
            if (geometry.cropSize != cropSize) {
                latestOnGeometryChange(geometry.withCropSize(cropSize))
            }
        }
        val panStep = cropSize * AvatarCropGeometry.PAN_STEP_FRACTION
        val guideStroke = with(density) { CROP_GUIDE_STROKE.toPx() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(cropSize) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        latestOnGeometryChange(latestResolved.applyingLive(zoom, pan.x, pan.y))
                    }
                }
                .semantics(mergeDescendants = true) {
                    contentDescription = "$preview. $previewHint"
                    progressBarRangeInfo = ProgressBarRangeInfo(
                        current = resolved.scale,
                        range = ZOOM_RANGE,
                        steps = ZOOM_STEPS,
                    )
                    setProgress { target ->
                        onGeometryChange(resolved.applyingZoomStep(target - resolved.scale))
                        true
                    }
                    customActions = listOf(
                        CustomAccessibilityAction(moveUp) {
                            onGeometryChange(resolved.applyingPan(0f, -panStep))
                            true
                        },
                        CustomAccessibilityAction(moveDown) {
                            onGeometryChange(resolved.applyingPan(0f, panStep))
                            true
                        },
                        CustomAccessibilityAction(moveLeft) {
                            onGeometryChange(resolved.applyingPan(-panStep, 0f))
                            true
                        },
                        CustomAccessibilityAction(moveRight) {
                            onGeometryChange(resolved.applyingPan(panStep, 0f))
                            true
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                bitmap = image,
                contentDescription = null,
                modifier = Modifier
                    .size(
                        width = with(density) { resolved.baseDisplayWidth.toDp() },
                        height = with(density) { resolved.baseDisplayHeight.toDp() },
                    )
                    .graphicsLayer {
                        scaleX = resolved.scale
                        scaleY = resolved.scale
                        translationX = resolved.offsetX
                        translationY = resolved.offsetY
                    },
            )
            Canvas(Modifier.fillMaxSize()) {
                val hole = Rect(
                    offset = Offset((size.width - cropSize) / 2f, (size.height - cropSize) / 2f),
                    size = Size(cropSize, cropSize),
                )
                mask.reset()
                mask.fillType = PathFillType.EvenOdd
                mask.addRect(Rect(Offset.Zero, size))
                mask.addOval(hole)
                drawPath(path = mask, color = avatarCropMaskColor(scheme.scrim))
                drawCircle(
                    color = IMAGE_OVERLAY_CONTENT_COLOR,
                    radius = cropSize / 2f,
                    style = Stroke(width = guideStroke),
                )
            }
        }
    }
}
