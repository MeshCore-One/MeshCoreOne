package one.meshcore.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import one.meshcore.chat.pathdetail.loadContacts
import one.meshcore.chat.text.MentionTapEvaluator
import one.meshcore.chat.text.MentionTapResult
import one.meshcore.chat.ui.mentionPickerEmptyIcon
import one.meshcore.contact.ContactStore
import one.meshcore.contact.displayName
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.navigation.ShellSheetRoute
import one.meshcore.ui.formatTemplate
import one.meshcore.ui.icons.CloseIconButton

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MentionPickerSheetHost(
    sheet: ShellSheetRoute.MentionPicker,
    viewModel: AppRootViewModel,
    onDismiss: () -> Unit,
    onOpenContact: (String) -> Unit,
) {
    val localNodeName by viewModel.localNodeName.collectAsStateWithLifecycle()
    MentionPickerSheet(
        sheet = sheet,
        contactStore = viewModel.contactStore,
        radioId = viewModel.activePartition?.currentRadioId(),
        localNodeName = localNodeName,
        onDismiss = onDismiss,
        onOpenContact = onOpenContact,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MentionPickerSheet(
    sheet: ShellSheetRoute.MentionPicker,
    contactStore: ContactStore?,
    radioId: Uuid?,
    localNodeName: String?,
    onDismiss: () -> Unit,
    onOpenContact: (String) -> Unit,
) {
    var matches by remember(sheet) { mutableStateOf(sheet.matches) }
    var isSelf by remember(sheet) { mutableStateOf(sheet.isSelfMention) }
    var loaded by remember(sheet) { mutableStateOf(false) }
    LaunchedEffect(sheet, contactStore, radioId, localNodeName) {
        if (loaded) {
            loaded = false
            matches = emptyList()
            isSelf = false
        }
        val contacts = loadContacts(contactStore, radioId)
        when (
            val result = MentionTapEvaluator.evaluate(
                name = sheet.name,
                contacts = contacts,
                connectedDeviceName = localNodeName,
            )
        ) {
            is MentionTapResult.NavigateToContact -> {
                onOpenContact(result.contact.id.value)
            }
            is MentionTapResult.Picker -> {
                matches = result.matches
                isSelf = result.isSelfMention
                loaded = true
            }
        }
    }
    if (!loaded && matches.isEmpty() && !isSelf) {
        LoadingCenter(modifier = Modifier.fillMaxSize())
        return
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 4.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = formatTemplate(
                    stringResource(R.string.chats_mention_picker_title),
                    listOf(sheet.name),
                ),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            CloseIconButton(onClick = onDismiss)
        }
        Column(Modifier.weight(1f).fillMaxWidth().padding(vertical = 16.dp)) {
            when {
                isSelf -> MentionPickerEmptyPane(
                    isSelfMention = true,
                    title = stringResource(R.string.chats_mention_picker_self_title),
                    subtitle = formatTemplate(
                        stringResource(R.string.chats_mention_picker_self_subtitle),
                        listOf(sheet.name),
                    ),
                )
                matches.isEmpty() -> MentionPickerEmptyPane(
                    isSelfMention = false,
                    title = stringResource(R.string.chats_mention_picker_not_saved_title),
                    subtitle = formatTemplate(
                        stringResource(R.string.chats_mention_picker_not_saved_subtitle),
                        listOf(sheet.name),
                    ),
                )
                else -> {
                    PreferenceHubSegmentedGroup(
                        title = stringResource(R.string.chats_mention_picker_matching_contacts),
                    ) {
                        matches.forEach { contact ->
                            row(key = contact.id) {
                                ListItem(
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    modifier = Modifier.clickable { onOpenContact(contact.id.value) },
                                ) { Text(contact.displayName) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MentionPickerEmptyPane(isSelfMention: Boolean, title: String, subtitle: String) {
    EmptyMessageColumn(
        title = title,
        icon = mentionPickerEmptyIcon(isSelfMention),
        description = subtitle,
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    )
}
