package one.meshcore.settings.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.contact.collectContactUiReloads
import one.meshcore.contact.displayName
import one.meshcore.contact.getContactByID
import one.meshcore.contact.setTelemetryPermissions
import one.meshcore.contact.ui.rememberContactServiceErrorText
import one.meshcore.model.Uuid
import one.meshcore.settings.TelemetryCategory
import one.meshcore.settings.TelemetrySharingFooter
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.PreferenceHubSegmentedGroup
import one.meshcore.ui.PreferenceHubValueRow
import one.meshcore.ui.preferenceHubScroll

private val SHARING_FOOTER_LINE_GAP = 6.dp

@Composable
internal fun TelemetrySharingScreen(
    contactId: String,
    viewModel: AdvancedSettingsViewModel,
    modifier: Modifier = Modifier,
) {
    val parsedId = remember(contactId) {
        contactId.takeIf { it.isNotBlank() }?.let(Uuid::normalized)
    }
    if (parsedId == null) {
        SettingsNoDeviceEmpty(modifier)
        return
    }

    val settingsSnapshot by viewModel.settingsState.collectAsStateWithLifecycle()
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val isReady = connectionState.isReady
    val contactErrorText = rememberContactServiceErrorText()
    val scope = rememberCoroutineScope()

    val state = remember(parsedId, viewModel) {
        TelemetrySharingState(contactId = parsedId, scope = scope)
    }
    val host = TelemetrySharingHost(
        fetchContact = { id ->
            viewModel.contactStore()?.fetchContact(id)
                ?: viewModel.contactService()?.getContactByID(id)
        },
        setPermissions = { id, shareBase, shareLocation, shareEnvironment ->
            val service = viewModel.contactService() ?: error("No radio connected")
            service.setTelemetryPermissions(id, shareBase, shareLocation, shareEnvironment)
        },
        connectedModes = { settingsSnapshot.device.otherParams?.telemetryModes },
        currentRadioId = viewModel.currentRadioId,
        isRadioReady = { isReady },
        errorText = contactErrorText,
    )
    state.updateHost(host)

    DisposableEffect(state) {
        state.activate()
        onDispose { state.deactivate() }
    }

    val contactService = viewModel.contactService()
    LaunchedEffect(state, contactService) {
        state.reload()
    }
    LaunchedEffect(state, contactService, viewModel.contactInvalidations) {
        collectContactUiReloads(
            service = contactService,
            invalidations = viewModel.contactInvalidations,
        ) {
            state.reload()
        }
    }

    TelemetrySharingContent(
        state = state,
        isReady = isReady,
        modifier = modifier,
    )
}

@Composable
internal fun TelemetrySharingContent(state: TelemetrySharingState, isReady: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val modes = state.matchingDeviceModes
    val notes = TelemetrySharingFooter.notes(state.displayedFlags, modes)

    Column(
        modifier.preferenceHubScroll(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PreferenceHubSegmentedGroup(
            title = state.contact?.displayName,
        ) {
            TelemetryCategory.entries.forEach { category ->
                row {
                    if (state.showsSwitch(category)) {
                        SettingsToggleRow(
                            label = category.localizedHeader(),
                            checked = state.isGranted(category),
                            enabled = !state.isSaving,
                            isRadioReady = isReady,
                            onCheckedChange = { granted -> state.setCategory(category, granted) },
                        )
                    } else {
                        PreferenceHubValueRow(
                            label = category.localizedHeader(),
                            value = state.statusText(category, context),
                            besideLabel = true,
                        )
                    }
                }
            }
        }

        if (notes.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(SHARING_FOOTER_LINE_GAP)) {
                notes.forEach { note ->
                    PreferenceHubFooter(note.localizedText(context))
                }
            }
        }
    }

    state.errorMessage?.let { message ->
        ThreadErrorDialog(
            message = message,
            onDismiss = { state.errorMessage = null },
        )
    }
}
