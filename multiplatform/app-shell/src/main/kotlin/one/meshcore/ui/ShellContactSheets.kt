package one.meshcore.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import one.meshcore.contact.AddContactController
import one.meshcore.contact.AddContactState
import one.meshcore.contact.contactType
import one.meshcore.contact.ui.ContactQrShareSheet
import one.meshcore.contact.ui.QrCodeEncoder
import one.meshcore.contact.ui.message
import one.meshcore.contact.ui.rememberContactServiceErrorText
import one.meshcore.core.resources.R
import one.meshcore.model.ContactType
import one.meshcore.model.toSpacedUppercaseHex
import one.meshcore.model.toUppercaseHex
import one.meshcore.navigation.MeshCoreDeepLink
import one.meshcore.ui.LocalActivityUiHost
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.icons.CloseIconButton

@Composable
internal fun ShareMyContactSheet(viewModel: AppRootViewModel, onDone: () -> Unit) {
    val uiBridge = LocalActivityUiHost.current
    val publicKey = viewModel.runtimeChannels?.selfPublicKeyBytes?.collectAsStateWithLifecycle()?.value
    val nodeName by viewModel.localNodeName.collectAsStateWithLifecycle()
    if (publicKey == null) {
        LaunchedEffect(Unit) { onDone() }
        return
    }
    ContactQrShareSheet(
        contactName = nodeName.orEmpty(),
        publicKey = publicKey,
        contactType = ContactType.CHAT,
        onDone = onDone,
        encode = QrCodeEncoder,
        onCopy = uiBridge::copyToClipboard,
        onShare = { text, subject -> uiBridge.shareText(text, subject) },
    )
}

internal class ConfirmAddContactHostViewModel : ViewModel() {
    @Volatile
    private var rootViewModel: AppRootViewModel? = null

    @Volatile
    private var errorTextProvider: (Throwable) -> String = { it.toString() }

    private var boundContact: MeshCoreDeepLink.Contact? = null
    private var activeController: AddContactController? = null

    fun controllerFor(
        contact: MeshCoreDeepLink.Contact,
        viewModel: AppRootViewModel,
        errorText: (Throwable) -> String,
    ): AddContactController {
        rootViewModel = viewModel
        errorTextProvider = errorText
        val existing = activeController
        if (existing != null && boundContact == contact) return existing
        boundContact = contact
        return AddContactController(
            AddContactController.Dependencies(
                contactService = { rootViewModel?.activeSession?.services?.contactService },
                radioId = { rootViewModel?.activePartition?.currentRadioId() },
                isRadioConnected = { rootViewModel?.connectionState?.value?.isConnected == true },
                maxContacts = { rootViewModel?.runtimeChannels?.maxContactsCap?.value },
                now = { rootViewModel?.clock?.nowEpochSeconds()?.toLong() ?: 0L },
                errorText = { error -> errorTextProvider(error) },
            ),
        ).apply {
            setName(contact.name)
            setType(contact.type)
            setPublicKeyHex(contact.publicKey.toUppercaseHex())
        }.also { activeController = it }
    }

    fun submit(onAdded: (String?) -> Unit) {
        val target = activeController ?: return
        viewModelScope.launch {
            target.add { id -> onAdded(id?.value) }
        }
    }

    override fun onCleared() {
        rootViewModel = null
        errorTextProvider = { it.toString() }
        activeController = null
        super.onCleared()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConfirmAddContactSheet(
    contact: MeshCoreDeepLink.Contact,
    viewModel: AppRootViewModel,
    onDone: () -> Unit,
    onAdded: (String?) -> Unit,
) {
    val errorText = rememberContactServiceErrorText()
    val owner = LocalViewModelStoreOwner.current
    val hostKey = "confirm-add-${contact.publicKey.toUppercaseHex()}"
    val host = if (owner != null) {
        viewModel<ConfirmAddContactHostViewModel>(key = hostKey)
    } else {
        remember(hostKey) { ConfirmAddContactHostViewModel() }
    }
    val controller = host.controllerFor(contact, viewModel, errorText)
    SideEffect { host.controllerFor(contact, viewModel, errorText) }
    val state by controller.state.collectAsStateWithLifecycle()
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val isConnected = connectionState.isConnected
    val haptics = rememberAppHaptics()
    LaunchedEffect(state.error) {
        if (state.error != null) haptics.failure()
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 4.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.contacts_add_node_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            CloseIconButton(onClick = onDone)
        }
        if (!isConnected) {
            ConfirmAddContactDisconnected(onDismiss = onDone)
        } else {
            ConfirmAddContactContent(
                contact = contact,
                state = state,
                onAdd = {
                    host.submit { id ->
                        haptics.success()
                        onAdded(id)
                    }
                },
            )
        }
    }
}

@Composable
private fun ConfirmAddContactDisconnected(modifier: Modifier = Modifier, onDismiss: () -> Unit) {
    Column(
        modifier = modifier.fillMaxWidth().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        ) {
            Icon(
                painter = painterResource(CONFIRM_ADD_CONTACT_DISCONNECTED_ICON),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(EMPTY_STATE_ICON_SIZE),
            )
            Text(
                text = stringResource(R.string.localizable_common_status_disconnected),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.contacts_add_error_not_connected),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth().padding(top = 16.dp)) {
            Text(stringResource(R.string.contacts_common_ok))
        }
    }
}

@Composable
internal fun ConfirmAddContactButtonLabel(isSubmitting: Boolean, label: String) {
    if (isSubmitting) {
        FilledButtonProgress()
    }
    Text(label)
}

@Composable
private fun ConfirmAddContactContent(
    contact: MeshCoreDeepLink.Contact,
    state: AddContactState,
    modifier: Modifier = Modifier,
    onAdd: () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, alignment = Alignment.CenterVertically),
    ) {
        Icon(
            painter = painterResource(confirmContactIcon(contact.type)),
            contentDescription = null,
            modifier = Modifier
                .size(CONFIRM_ICON_CIRCLE_DP.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer)
                .padding(CONFIRM_ICON_PADDING_DP.dp),
            tint = MaterialTheme.colorScheme.onPrimaryContainer,
        )
        Text(
            text = contact.name,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = confirmContactTypeLabel(contact.type),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = stringResource(R.string.contacts_add_public_key),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = contact.publicKey.toSpacedUppercaseHex(),
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                textAlign = TextAlign.Center,
            )
        }
        state.error?.let { error ->
            Text(
                text = error.message(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Button(onClick = onAdd, enabled = !state.isSubmitting, modifier = Modifier.fillMaxWidth()) {
            ConfirmAddContactButtonLabel(
                isSubmitting = state.isSubmitting,
                label = stringResource(R.string.contacts_add_add),
            )
        }
    }
}

@DrawableRes
private fun confirmContactIcon(type: ContactType): Int = when (type) {
    ContactType.CHAT -> AppIcons.Person
    ContactType.REPEATER -> AppIcons.CellTower
    ContactType.ROOM -> AppIcons.Forum
    ContactType.SENSOR -> AppIcons.Memory
}

@Composable
private fun confirmContactTypeLabel(type: ContactType): String = when (type) {
    ContactType.CHAT -> stringResource(R.string.contacts_node_kind_contact)
    ContactType.REPEATER -> stringResource(R.string.contacts_node_kind_repeater)
    ContactType.ROOM -> stringResource(R.string.contacts_node_kind_room)
    ContactType.SENSOR -> stringResource(R.string.contacts_node_kind_sensor)
}

internal val CONFIRM_ADD_CONTACT_DISCONNECTED_ICON get() = AppIcons.CellTowerOff

private const val CONFIRM_ICON_CIRCLE_DP = 80

private const val CONFIRM_ICON_PADDING_DP = 20
