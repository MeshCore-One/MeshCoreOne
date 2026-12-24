package one.meshcore.chat.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import one.meshcore.chat.ChatFilter
import one.meshcore.chat.ChatSearchQuery
import one.meshcore.chat.Conversation
import one.meshcore.chat.GlobalMessageSearchHit
import one.meshcore.chat.toHexPrefix
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.ui.rememberMinuteTickSeconds

@Immutable
data class GlobalChatSearchUiState(
    val hits: List<GlobalMessageSearchHit> = emptyList(),
    val queryTokens: List<String> = emptyList(),
    val isSearching: Boolean = false,
    val errorMessage: String? = null,
)

@Stable
class GlobalChatSearchController(
    private val scope: CoroutineScope,
    private val searchAction: suspend (Uuid, ChatSearchQuery, ChatFilter, Int) -> List<GlobalMessageSearchHit>,
    private val currentRadioID: () -> Uuid?,
    private val errorMessage: () -> String = { "" },
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val singleCharDebounceMs: Long = SINGLE_CHAR_DEBOUNCE_MS,
) {
    private val mutableState = MutableStateFlow(GlobalChatSearchUiState())
    val state: StateFlow<GlobalChatSearchUiState> = mutableState.asStateFlow()

    private var searchGeneration = 0L
    private var searchJob: Job? = null
    private var lastQueryText: String = ""
    private var lastFilter: ChatFilter = ChatFilter.ALL

    fun updateSearch(queryText: String, filter: ChatFilter) {
        if (queryText == lastQueryText && filter == lastFilter) return
        lastQueryText = queryText
        lastFilter = filter
        runSearch(queryText = queryText, filter = filter, immediate = false)
    }

    fun retry() {
        runSearch(queryText = lastQueryText, filter = lastFilter, immediate = true)
    }

    fun handleRadioChanged() {
        searchJob?.cancel()
        searchJob = null
        searchGeneration += 1L
        val parsed = ChatSearchQuery(lastQueryText)
        if (parsed.isEmpty) {
            mutableState.value = GlobalChatSearchUiState()
            return
        }
        if (currentRadioID() == null) {
            mutableState.value = GlobalChatSearchUiState(queryTokens = parsed.tokens)
            return
        }
        runSearch(queryText = lastQueryText, filter = lastFilter, immediate = true)
    }

    fun cancel() {
        searchJob?.cancel()
        searchJob = null
        searchGeneration += 1L
        mutableState.update { it.copy(isSearching = false) }
    }

    private fun runSearch(queryText: String, filter: ChatFilter, immediate: Boolean) {
        searchJob?.cancel()
        searchJob = null
        searchGeneration += 1L
        val generation = searchGeneration
        val parsed = ChatSearchQuery(queryText)
        if (parsed.isEmpty) {
            mutableState.value = GlobalChatSearchUiState()
            return
        }
        val waitMs = when {
            immediate -> 0L
            parsed.tokens.size == 1 && parsed.tokens[0].length == 1 -> singleCharDebounceMs
            else -> debounceMs
        }
        mutableState.update {
            it.copy(
                queryTokens = parsed.tokens,
                isSearching = true,
                errorMessage = null,
            )
        }
        searchJob = scope.launch {
            try {
                if (waitMs > 0L) delay(waitMs)
                if (generation != searchGeneration) return@launch
                val radioID = currentRadioID()
                if (radioID == null) {
                    mutableState.update { it.copy(hits = emptyList(), isSearching = false) }
                    return@launch
                }
                val fetched = searchAction(radioID, parsed, filter, DEFAULT_RESULT_LIMIT)
                if (generation != searchGeneration) return@launch
                mutableState.update {
                    it.copy(
                        hits = fetched,
                        queryTokens = parsed.tokens,
                        isSearching = false,
                        errorMessage = null,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (generation != searchGeneration) return@launch
                mutableState.update {
                    it.copy(
                        isSearching = false,
                        errorMessage = errorMessage().ifEmpty { null },
                    )
                }
            }
        }
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS: Long = 150L
        const val SINGLE_CHAR_DEBOUNCE_MS: Long = 200L
        const val DEFAULT_RESULT_LIMIT: Int = 50
        const val COLLAPSED_CONVERSATION_LIMIT: Int = 5
    }
}

internal fun LazyListScope.globalSearchResultsItems(
    query: String,
    matchingConversations: List<Conversation>,
    expandedConversations: Boolean,
    onToggleExpandedConversations: () -> Unit,
    searchState: GlobalChatSearchUiState,
    onRetrySearch: () -> Unit,
    renderConversationRow: @Composable LazyItemScope.(Conversation) -> Unit,
    onSelectMessageHit: (GlobalMessageSearchHit) -> Unit,
) {
    val visibleConversations = if (expandedConversations) {
        matchingConversations
    } else {
        matchingConversations.take(GlobalChatSearchController.COLLAPSED_CONVERSATION_LIMIT)
    }
    if (visibleConversations.isNotEmpty()) {
        item(key = "global_search_conversations_header", contentType = "section_header") {
            GlobalSearchSectionHeader(stringResource(R.string.chats_search_section_conversations))
        }
        items(
            items = visibleConversations,
            key = { "search_conv_${it.id.value}" },
            contentType = { "conversation_search_row" },
        ) { conversation ->
            renderConversationRow(conversation)
        }
        if (matchingConversations.size > GlobalChatSearchController.COLLAPSED_CONVERSATION_LIMIT) {
            item(key = "global_search_conversations_toggle", contentType = "toggle_button") {
                TextButton(
                    onClick = onToggleExpandedConversations,
                    modifier = Modifier.padding(horizontal = 12.dp),
                ) {
                    val text = if (expandedConversations) {
                        stringResource(R.string.chats_search_show_fewer_conversations)
                    } else {
                        stringResource(
                            R.string.chats_search_see_all_conversations,
                            matchingConversations.size,
                        )
                    }
                    Text(text)
                }
            }
        }
    }

    when {
        searchState.errorMessage != null && searchState.hits.isEmpty() -> {
            item(key = "global_search_error", contentType = "search_error") {
                GlobalSearchErrorCard(
                    message = searchState.errorMessage,
                    onRetry = onRetrySearch,
                )
            }
        }
        searchState.isSearching && searchState.hits.isEmpty() -> {
            item(key = "global_search_loading", contentType = "search_loading") {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
        }
        searchState.hits.isNotEmpty() -> {
            item(key = "global_search_messages_header", contentType = "section_header") {
                GlobalSearchSectionHeader(stringResource(R.string.chats_search_section_messages))
            }
            items(
                items = searchState.hits,
                key = { "search_hit_${it.id.value}" },
                contentType = { "global_search_hit" },
            ) { hit ->
                GlobalSearchMessageRow(
                    hit = hit,
                    queryTokens = searchState.queryTokens,
                    onClick = { onSelectMessageHit(hit) },
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            }
        }
        visibleConversations.isEmpty() -> {
            item(key = "global_search_empty", contentType = "empty") {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    SearchEmptyState(query = query)
                }
            }
        }
    }
}

@Composable
private fun GlobalSearchSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 6.dp)
            .semantics { heading() },
    )
}

@Composable
private fun GlobalSearchErrorCard(message: String, onRetry: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(text = message, style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onRetry) {
                Text(stringResource(R.string.localizable_common_try_again))
            }
        }
    }
}

@Composable
private fun GlobalSearchMessageRow(hit: GlobalMessageSearchHit, queryTokens: List<String>, onClick: () -> Unit) {
    val formatter = LocalTimestampFormatter.current
    val nowSeconds by rememberMinuteTickSeconds()
    val yesterdayLabel = stringResource(R.string.android_chats_timestamp_yesterday)
    val youLabel = stringResource(R.string.chats_path_receiver_you)
    val snippet = remember(hit.text, queryTokens) {
        buildCenteredSnippet(
            rawText = hit.text,
            tokens = queryTokens,
        )
    }
    val hitSender = hit.senderName
    val hitPrefix = hit.authorKeyPrefix
    val senderPrefix = when {
        hit.isOutgoing -> youLabel
        !hitSender.isNullOrBlank() -> hitSender
        hitPrefix != null && hitPrefix.isNotEmpty() -> hitPrefix.toHexPrefix()
        else -> null
    }
    val isNonDirect = hit.conversationKind != one.meshcore.chat.SearchConversationKind.DIRECT
    val bodyLine = if (senderPrefix != null && isNonDirect) {
        "$senderPrefix: $snippet"
    } else {
        snippet
    }
    val timeLabel = when (val formatted = conversationListTime(hit.sortDate, nowSeconds, formatter)) {
        is ConversationListTime.Clock -> formatted.text
        ConversationListTime.Yesterday -> yesterdayLabel
        is ConversationListTime.MonthDay -> formatted.text
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = hit.conversationTitle,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = timeLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SearchHighlightText(
            text = bodyLine,
            tokens = queryTokens,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun buildCenteredSnippet(rawText: String, tokens: List<String>, maxChars: Int = 120): String {
    val normalized = ChatSearchQuery.normalizeSearchableText(rawText)
        .replace('\n', ' ')
        .trim()
    if (normalized.length <= maxChars) return normalized
    val firstMatch = ChatSearchQuery.highlightRanges(tokens, normalized).firstOrNull()
    val anchor = firstMatch?.first ?: 0
    val leadingContext = maxChars / 4
    val start = (anchor - leadingContext).coerceAtLeast(0)
    val end = (start + maxChars).coerceAtMost(normalized.length)
    val slice = normalized.substring(start, end).trim()
    return buildString {
        if (start > 0) append('…')
        append(slice)
        if (end < normalized.length) append('…')
    }
}
