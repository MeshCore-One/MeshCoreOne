package one.meshcore.settings.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.chat.ui.LocalTimestampFormatter
import one.meshcore.chat.ui.ThreadErrorDialog
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactServiceError
import one.meshcore.contact.contactType
import one.meshcore.contact.displayName
import one.meshcore.contact.getContacts
import one.meshcore.contact.relativeAgeLabel
import one.meshcore.contact.setRemoteCLIAllowed
import one.meshcore.contact.ui.BlockedEmptyPane
import one.meshcore.contact.ui.ContactRowContent
import one.meshcore.contact.ui.rememberContactServiceErrorText
import one.meshcore.core.resources.R
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.textrules.RecentlyBlockedMessageDto
import one.meshcore.textrules.TextRulesPreference
import one.meshcore.textrules.TextRulesStore
import one.meshcore.ui.FormErrorRow
import one.meshcore.ui.OptionalNestedScaffold
import one.meshcore.ui.PreferenceHubCardPadding
import one.meshcore.ui.PreferenceHubFooter
import one.meshcore.ui.expressiveListItem
import one.meshcore.ui.icons.AppIconButton
import one.meshcore.ui.icons.AppIcons
import one.meshcore.ui.rememberMinuteTickSeconds
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
@Composable
fun BlockedChannelSendersScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    showAppBar: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(),
) {
    val viewModel: BlockedChannelSendersViewModel = metroViewModel()
    val errorText = rememberSettingsErrorText()
    val scope = rememberCoroutineScope()
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val currentService = viewModel.currentService()
    val currentRadioId = viewModel.currentRadioId()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val nowSeconds = remember { Clock.System.now().epochSeconds }

    LaunchedEffect(viewModel, connectionState, currentService, currentRadioId) { viewModel.load() }

    BlockedItemsScaffold(
        title = stringResource(R.string.settings_blocking_channel_senders_title),
        onBack = onBack,
        showAppBar = showAppBar,
        contentPadding = contentPadding,
        isLoading = !state.hasLoadedOnce,
        loadingMessage = null,
        items = state.senders,
        itemKey = { it.id.value },
        empty = state.hasLoadedOnce && state.senders.isEmpty(),
        emptyTitle = stringResource(R.string.settings_blocking_channel_senders_empty_title),
        emptyDescription = stringResource(R.string.settings_blocking_channel_senders_empty_description),
        modifier = modifier,
    ) { sender ->
        val unblockLabel = stringResource(R.string.android_settings_blocking_channel_senders_unblock)
        ListItem(
            supportingContent = {
                Text(relativeAgeLabel(sender.dateBlocked.toLong(), nowSeconds))
            },
            trailingContent = {
                AppIconButton(
                    icon = AppIcons.DoNotTouch,
                    contentDescription = unblockLabel,
                    onClick = {
                        scope.launch { viewModel.unblock(sender.name) }
                    },
                )
            },
            modifier = expressiveListItem(Modifier.fillMaxWidth()),
        ) { Text(sender.name) }
    }
    state.error?.let { error ->
        ThreadErrorDialog(message = errorText(error), onDismiss = viewModel::clearError)
    }
}

@Composable
fun BlockedContactsScreen(
    onBack: () -> Unit,
    onContactTap: (ContactDto) -> Unit,
    modifier: Modifier = Modifier,
    showAppBar: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(),
) {
    val viewModel: BlockedContactsViewModel = metroViewModel()
    val errorText = rememberContactServiceErrorText()

    val nowSeconds by rememberMinuteTickSeconds()
    val hashSize = viewModel.hashSize()
    val currentService = viewModel.currentContactService()
    val currentStore = viewModel.currentContactStore()
    val currentRadioId = viewModel.currentRadioId()
    val listInvalidations = viewModel.listInvalidations
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel, listInvalidations, currentService, currentStore, currentRadioId) {
        viewModel.load()
        listInvalidations.collect { viewModel.load() }
    }
    LaunchedEffect(viewModel, currentService) {
        viewModel.bindServiceEvents()
    }

    BlockedItemsScaffold(
        title = stringResource(R.string.contacts_blocked_title),
        onBack = onBack,
        showAppBar = showAppBar,
        contentPadding = contentPadding,
        isLoading = state.isLoading && !state.hasLoadedOnce,
        loadingMessage = stringResource(R.string.contacts_blocked_loading),
        items = state.contacts,
        itemKey = { it.id.value },
        empty = state.hasLoadedOnce && state.contacts.isEmpty(),
        emptyTitle = stringResource(R.string.contacts_blocked_empty_title),
        emptyDescription = stringResource(R.string.contacts_blocked_empty_description),
        modifier = modifier,
    ) { contact ->
        ContactRowContent(
            contact = contact,
            showTypeLabel = false,
            hashSize = hashSize,
            isTogglingFavorite = false,
            inboundHopCount = null,
            userLocation = null,
            nowSeconds = nowSeconds,
            modifier = expressiveListItem(
                Modifier
                    .fillMaxWidth()
                    .clickable { onContactTap(contact) },
            ),
        )
    }
    state.error?.let { error ->
        ThreadErrorDialog(message = errorText(error), onDismiss = viewModel::clearError)
    }
}

@Suppress("LongParameterList")
@Composable
internal fun <T> BlockedItemsScaffold(
    title: String,
    onBack: () -> Unit,
    showAppBar: Boolean,
    contentPadding: PaddingValues,
    isLoading: Boolean,
    loadingMessage: String?,
    items: List<T>,
    itemKey: (T) -> Any,
    empty: Boolean,
    emptyTitle: String,
    emptyDescription: String,
    modifier: Modifier = Modifier,
    itemContent: @Composable LazyItemScope.(T) -> Unit,
) {
    OptionalNestedScaffold(
        showAppBar = showAppBar,
        title = title,
        onBack = onBack,
        modifier = modifier,
    ) { scaffoldPadding ->
        val listPadding = if (showAppBar) scaffoldPadding else contentPadding
        when {
            isLoading -> Box(
                Modifier.fillMaxSize().padding(listPadding),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    loadingMessage?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                    }
                }
            }
            empty -> BlockedEmptyPane(
                title = emptyTitle,
                description = emptyDescription,
                modifier = Modifier.fillMaxSize().padding(listPadding).padding(24.dp),
            )
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = listPadding,
            ) {
                items(items, key = itemKey, contentType = { "blocked_item" }) { item ->
                    itemContent(item)
                }
            }
        }
    }
}

@Composable
internal fun RecentlyBlockedScreen(
    store: TextRulesStore,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(),
) {
    var entries by remember { mutableStateOf<List<RecentlyBlockedMessageDto>>(emptyList()) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val failed = stringResource(R.string.localizable_common_error_failed_to_load)
    LaunchedEffect(store) {
        try {
            store.recentlyBlocked.collect { entries = it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            errorMessage = failed
        }
    }
    LazyColumn(modifier.fillMaxSize(), contentPadding = contentPadding) {
        item { errorMessage?.let { FormErrorRow(it) } }
        if (entries.isEmpty()) {
            item {
                Text(
                    stringResource(R.string.settings_text_rules_archive_empty),
                    Modifier.padding(PreferenceHubCardPadding),
                )
            }
        }
        val groups = entries.groupBy { it.identity.radioId }
        groups.values.forEach { rows ->
            if (groups.size > 1) {
                item {
                    Text(
                        rows.firstNotNullOfOrNull { it.radioName }
                            ?: stringResource(R.string.settings_text_rules_archive_unknown_radio),
                        modifier = Modifier.padding(PreferenceHubCardPadding),
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
            }
            items(rows, key = { it.id.toString() }, contentType = { "recently_blocked" }) { entry ->
                RecentlyBlockedRow(entry)
            }
        }
        item {
            PreferenceHubFooter(
                stringResource(R.string.settings_text_rules_archive_footer, RECENTLY_BLOCKED_LIMIT),
            )
        }
    }
}

@Composable
private fun RecentlyBlockedRow(entry: RecentlyBlockedMessageDto) {
    val formatter = LocalTimestampFormatter.current
    val time = formatter.monthDayClock(entry.arrivedAt.toLong()) ?: formatter.unavailable
    val prefix: @Composable (Int) -> String = { label ->
        stringResource(R.string.settings_text_rules_archive_label_prefix, stringResource(label))
    }
    val spoken = listOfNotNull(
        entry.sender?.let { prefix(R.string.settings_text_rules_field_sender) + it },
        prefix(R.string.settings_text_rules_field_message) + entry.body,
        prefix(R.string.settings_text_rules_archive_rule) + stringResource(
            R.string.settings_text_rules_rule_summary,
            entry.match.rule.phrase,
            textRuleSummary(entry.match.rule),
        ),
        entry.conversationName?.let { prefix(R.string.settings_text_rules_archive_chat) + it },
        prefix(R.string.settings_text_rules_archive_time) + time,
    ).joinToString(", ")
    ListItem(
        modifier = Modifier.clearAndSetSemantics { contentDescription = spoken },
        supportingContent = {
            Column {
                HighlightedRuleText(entry.body, entry.match.bodyHighlights)
                val conversationName = entry.conversationName
                Text(
                    if (conversationName != null) {
                        stringResource(
                            R.string.settings_text_rules_archive_caption,
                            conversationName,
                            entry.match.rule.phrase,
                            textRuleSummary(entry.match.rule),
                        )
                    } else {
                        stringResource(
                            R.string.settings_text_rules_archive_caption_without_chat,
                            entry.match.rule.phrase,
                            textRuleSummary(entry.match.rule),
                        )
                    },
                )
            }
        },
    ) {
        Row(Modifier.fillMaxWidth()) {
            entry.sender?.let { HighlightedRuleText(it, entry.match.senderHighlights) }
            Spacer(Modifier.weight(1f))
            Text(
                time,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun HighlightedRuleText(text: String, matches: List<TextRulesPreference.RuleMatch.Highlight>) {
    val colors = MaterialTheme.colorScheme
    Text(
        buildAnnotatedString {
            append(text)
            matches.forEach { match ->
                val end = match.location + match.length
                if (match.location >= 0 && end <= text.length && end > match.location) {
                    addStyle(
                        SpanStyle(background = colors.tertiaryContainer, color = colors.onTertiaryContainer),
                        match.location,
                        end,
                    )
                }
            }
        },
    )
}

private const val RECENTLY_BLOCKED_LIMIT = 100

@Composable
internal fun RemoteCLIContactsPickerScreen(
    contactService: () -> ContactService?,
    radioId: () -> Uuid?,
    connectionReady: Boolean,
    isRadioConnected: () -> Boolean,
    modifier: Modifier = Modifier,
) {
    val service = contactService()
    val radio = radioId()
    val strings = ContactFlagPickerStrings(
        searchPrompt = stringResource(R.string.settings_remote_cli_contacts_search_prompt),
        favoritesOnlyLabel = stringResource(R.string.settings_remote_cli_contacts_favorites_only),
        applyLabel = stringResource(R.string.settings_remote_cli_contacts_apply),
        noResultsTitle = stringResource(R.string.settings_remote_cli_contacts_no_results),
        noResultsDescriptionTemplate = stringResource(R.string.settings_remote_cli_contacts_no_results_description),
        noFavoritesTitle = stringResource(R.string.settings_remote_cli_contacts_no_favorites),
        noFavoritesDescriptionTemplate = stringResource(R.string.settings_remote_cli_contacts_no_favorites_description),
        noContactsTitle = stringResource(R.string.settings_remote_cli_contacts_no_contacts),
        noContactsDescription = stringResource(R.string.settings_remote_cli_contacts_no_contacts_description),
    )
    ContactFlagPickerContent(
        loadKey = service to radio,
        disconnected = service == null || radio == null,
        connectionReady = connectionReady,
        strings = strings,
        disableSearchWhileApplying = true,
        distinctFavoritesIcon = true,
        modifier = modifier,
        loadSelection = {
            val eligible = loadRemoteCLIContacts(service, radio)
            val granted = eligible.filter { (it.flags and REMOTE_CLI_FLAG) != 0 }.map { it.id }.toSet()
            eligible to granted
        },
        filterContacts = { contacts, searchText, favoritesOnly ->
            contacts.matchingRemoteCLIContacts(searchText, favoritesOnly)
        },
        applyChanges = { contacts, initial, pending, onAccepted ->
            val eligible = contacts.map { it.id }.toSet()
            val target = pending intersect eligible
            applyRemoteCLIChanges(
                pending = target,
                initial = initial,
                service = {
                    requireRemoteCLIService(
                        service,
                        contactService(),
                        radio == radioId(),
                        isRadioConnected(),
                    )
                },
                onAccepted = onAccepted,
            )
            target
        },
    )
}

private const val REMOTE_CLI_FLAG = 0x10

internal suspend fun loadRemoteCLIContacts(service: ContactService?, radio: Uuid?): List<ContactDto> {
    if (service == null || radio == null) return emptyList()
    return service.getContacts(radio).filter {
        it.contactType == ContactType.CHAT && !it.isBlocked && !it.isVirtualLocalCli
    }
}

private fun List<ContactDto>.matchingRemoteCLIContacts(searchText: String, favoritesOnly: Boolean): List<ContactDto> =
    filter {
        (!favoritesOnly || it.isFavorite) && it.displayName.containsIgnoringCaseAndDiacritics(searchText)
    }

private fun requireRemoteCLIService(
    expected: ContactService?,
    current: ContactService?,
    sameRadio: Boolean,
    connected: Boolean,
): ContactService {
    val live = current ?: throw ContactServiceError.NotConnected()
    if (live !== expected || !sameRadio || !connected) throw ContactServiceError.NotConnected()
    return live
}

private suspend fun applyRemoteCLIChanges(
    pending: Set<Uuid>,
    initial: Set<Uuid>,
    service: () -> ContactService,
    onAccepted: (Uuid, Boolean) -> Unit,
) {
    for ((ids, granted) in listOf((pending - initial) to true, (initial - pending) to false)) {
        for (id in ids) {
            service().setRemoteCLIAllowed(id, granted)
            onAccepted(id, granted)
        }
    }
}
