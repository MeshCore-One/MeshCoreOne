package one.meshcore.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import one.meshcore.channel.displayName
import one.meshcore.channel.ui.ChannelAvatar
import one.meshcore.chat.Conversation
import one.meshcore.contact.ui.ContactAvatar
import one.meshcore.core.resources.R
import one.meshcore.model.ContactType
import one.meshcore.ui.icons.AppIcons

private val PICKER_AVATAR_SIZE = 40.dp
private val PICKER_HORIZONTAL_PADDING = 24.dp
private val PICKER_TITLE_VERTICAL_PADDING = 8.dp
private val PICKER_EMPTY_PADDING = 24.dp

@Composable
internal fun ShareTextPickerSheet(
    sharedText: String,
    viewModel: AppRootViewModel,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val unnamedTemplate = stringResource(R.string.chats_channel_default_name)
    var searchText by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(true) }
    var targets by remember { mutableStateOf<List<Conversation>>(emptyList()) }

    val listStore = viewModel.activeConversationListStore()
    val radioId = viewModel.activePartition?.currentRadioId()

    LaunchedEffect(listStore, radioId) {
        isLoading = true
        targets = if (listStore != null && radioId != null) {
            val contacts = listStore.fetchConversationContacts(radioId)
                .filter { it.typeRawValue == ContactType.CHAT.raw }
                .sortedBy { it.name.lowercase() }
                .map { Conversation.Direct(it) }
            val channels = listStore.fetchChannels(radioId)
                .filter { it.isSlotted && (it.name.isNotBlank() || it.secret.isNotEmpty()) }
                .sortedWith(
                    compareBy<one.meshcore.backup.ChannelDto> { it.slotIndex ?: Int.MAX_VALUE }
                        .thenBy { it.name.lowercase() },
                )
                .map { Conversation.Channel(it) }
            contacts + channels
        } else {
            emptyList()
        }
        isLoading = false
    }

    val filtered = remember(targets, searchText, unnamedTemplate) {
        val query = searchText.trim()
        if (query.isEmpty()) {
            targets
        } else {
            targets.filter { target ->
                conversationPickerTitle(target, unnamedTemplate).contains(query, ignoreCase = true)
            }
        }
    }

    ExpressiveSheetContent(modifier = modifier.fillMaxSize()) {
        Text(
            text = stringResource(R.string.android_share_text_picker_title),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(
                horizontal = PICKER_HORIZONTAL_PADDING,
                vertical = PICKER_TITLE_VERTICAL_PADDING,
            ),
        )
        val previewText = remember(sharedText) { sharedText.trim() }
        if (previewText.isNotEmpty()) {
            Text(
                text = previewText,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(
                    start = PICKER_HORIZONTAL_PADDING,
                    end = PICKER_HORIZONTAL_PADDING,
                    bottom = PICKER_TITLE_VERTICAL_PADDING,
                ),
            )
        }
        AppSearchField(
            value = searchText,
            onValueChange = { searchText = it },
            placeholder = stringResource(R.string.android_share_text_picker_search_placeholder),
        )
        when {
            isLoading -> Box(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }

            filtered.isEmpty() -> Box(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                EmptyMessageColumn(
                    title = stringResource(R.string.android_share_text_picker_empty),
                    icon = AppIcons.Chat,
                    modifier = Modifier.padding(PICKER_EMPTY_PADDING),
                    titleColor = MaterialTheme.colorScheme.onSurface,
                )
            }

            else -> LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                items(
                    items = filtered,
                    key = { "${it::class.simpleName}:${it.id.value}" },
                    contentType = { conversation -> conversation::class.simpleName ?: "conversation" },
                ) { conversation ->
                    ShareTextTargetRow(
                        conversation = conversation,
                        title = conversationPickerTitle(conversation, unnamedTemplate),
                        onClick = {
                            scope.launch {
                                viewModel.stageSharedTextDraftAndOpen(conversation, sharedText)
                                onDismiss()
                            }
                        },
                        modifier = expressiveListItem(),
                    )
                }
            }
        }
    }
}

@Composable
private fun ShareTextTargetRow(
    conversation: Conversation,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ListItem(
        leadingContent = {
            when (conversation) {
                is Conversation.Direct -> ContactAvatar(contact = conversation.contact, size = PICKER_AVATAR_SIZE)
                is Conversation.Channel -> ChannelAvatar(channel = conversation.channel, size = PICKER_AVATAR_SIZE)
                is Conversation.Room -> Icon(
                    painter = painterResource(AppIcons.MeetingRoom),
                    contentDescription = null,
                    modifier = Modifier.padding(8.dp),
                )
            }
        },
        modifier = modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Text(
            text = title,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun conversationPickerTitle(conversation: Conversation, unnamedTemplate: String): String = when (conversation) {
    is Conversation.Direct -> conversation.contact.nickname ?: conversation.contact.name
    is Conversation.Channel -> conversation.channel.displayName {
        formatTemplate(unnamedTemplate, listOf(it))
    }
    is Conversation.Room -> conversation.session.name
}
