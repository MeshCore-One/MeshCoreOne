package one.meshcore.chat.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import one.meshcore.chat.ChatSearchQuery
import one.meshcore.chat.ConversationSearchHit
import one.meshcore.chat.TimelineJumpOutcome
import one.meshcore.model.Uuid

@Immutable
data class ChatSearchHighlightUiState(
    val tokens: List<String> = emptyList(),
    val matchingIDs: Set<Uuid> = emptySet(),
    val focusedMessageID: Uuid? = null,
    val focusPulseCount: Int = 0,
) {
    val isActive: Boolean get() = tokens.isNotEmpty()

    fun isFocused(messageID: Uuid): Boolean = focusedMessageID == messageID

    fun tokensFor(messageID: Uuid): List<String> =
        if (tokens.isNotEmpty() && messageID in matchingIDs) tokens else emptyList()
}

@Immutable
data class ChatSearchUiState(
    val isActive: Boolean = false,
    val scopeTitle: String = "",
    val isDisconnectedRoom: Boolean = false,
    val queryText: String = "",
    val hits: List<ConversationSearchHit> = emptyList(),
    val currentHitIndex: Int? = null,
    val isSearching: Boolean = false,
    val isJumping: Boolean = false,
    val isShowingResultsSheet: Boolean = false,
    val inlineErrorMessage: String? = null,
    val highlight: ChatSearchHighlightUiState = ChatSearchHighlightUiState(),
) {
    val canStepOlder: Boolean
        get() = hits.isNotEmpty() && (currentHitIndex == null || currentHitIndex < hits.lastIndex)

    val canStepNewer: Boolean
        get() = currentHitIndex != null && currentHitIndex > 0

    val currentHit: ConversationSearchHit?
        get() = currentHitIndex?.let { hits.getOrNull(it) }
}

@Stable
class ChatSearchController(
    private val scope: CoroutineScope,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val transientHighlightMs: Long = DEFAULT_TRANSIENT_HIGHLIGHT_MS,
    private val searchErrorMessage: () -> String = { "" },
    private val messageUnavailableMessage: () -> String = { "" },
) {
    sealed interface SearchScope {
        val title: String
        val isDisconnectedRoom: Boolean get() = false

        data class Dm(val radioID: Uuid, val contactID: Uuid, override val title: String) : SearchScope

        data class Channel(val radioID: Uuid, val channelIndex: Int, override val title: String) : SearchScope

        data class Room(
            val radioID: Uuid,
            val sessionID: Uuid,
            override val title: String,
            override val isDisconnectedRoom: Boolean,
        ) : SearchScope
    }

    private val mutableState = MutableStateFlow(ChatSearchUiState())
    val state: StateFlow<ChatSearchUiState> = mutableState.asStateFlow()

    private var currentScope: SearchScope? = null
    private var searchAction: (suspend (SearchScope, ChatSearchQuery, Int) -> List<ConversationSearchHit>)? = null
    private var onLoadHit: (suspend (ConversationSearchHit) -> TimelineJumpOutcome)? = null
    private var onScrollToHit: ((Uuid) -> Unit)? = null

    private var searchGeneration = 0L
    private var jumpGeneration = 0L
    private var lastCommittedHitIndex: Int? = null
    private var searchJob: Job? = null
    private var jumpJob: Job? = null
    private var transientHighlightJob: Job? = null

    fun configure(
        searchScope: SearchScope,
        searchAction: suspend (SearchScope, ChatSearchQuery, Int) -> List<ConversationSearchHit>,
        onLoadHit: suspend (ConversationSearchHit) -> TimelineJumpOutcome,
        onScrollToHit: (Uuid) -> Unit,
    ) {
        currentScope = searchScope
        this.searchAction = searchAction
        this.onLoadHit = onLoadHit
        this.onScrollToHit = onScrollToHit
        mutableState.update {
            it.copy(
                scopeTitle = searchScope.title,
                isDisconnectedRoom = searchScope.isDisconnectedRoom,
            )
        }
    }

    fun updateScope(newScope: SearchScope) {
        currentScope = newScope
        mutableState.update {
            it.copy(
                scopeTitle = newScope.title,
                isDisconnectedRoom = newScope.isDisconnectedRoom,
            )
        }
    }

    fun activate() {
        transientHighlightJob?.cancel()
        transientHighlightJob = null
        mutableState.update { current ->
            val clearHighlight = current.queryText.isEmpty() && current.hits.isEmpty()
            current.copy(
                isActive = true,
                highlight = if (clearHighlight) ChatSearchHighlightUiState() else current.highlight,
            )
        }
    }

    fun applyTransientHighlight(messageID: Uuid, tokens: List<String>) {
        if (tokens.isEmpty()) return
        transientHighlightJob?.cancel()
        transientHighlightJob = null
        mutableState.update { current ->
            current.copy(
                highlight = current.highlight.copy(
                    tokens = tokens,
                    matchingIDs = setOf(messageID),
                    focusedMessageID = messageID,
                    focusPulseCount = current.highlight.focusPulseCount + 1,
                ),
            )
        }
        if (transientHighlightMs <= 0L) return
        transientHighlightJob = scope.launch {
            delay(transientHighlightMs)
            mutableState.update { current ->
                if (!current.isActive && current.highlight.focusedMessageID == messageID) {
                    current.copy(highlight = ChatSearchHighlightUiState())
                } else {
                    current
                }
            }
        }
    }

    fun clearTransientHighlight() {
        transientHighlightJob?.cancel()
        transientHighlightJob = null
        mutableState.update { current ->
            if (!current.isActive) {
                current.copy(highlight = ChatSearchHighlightUiState())
            } else {
                current
            }
        }
    }

    fun updateQuery(newValue: String) {
        if (newValue == mutableState.value.queryText) return
        transientHighlightJob?.cancel()
        transientHighlightJob = null
        searchJob?.cancel()
        searchJob = null
        jumpJob?.cancel()
        jumpJob = null
        searchGeneration += 1L
        jumpGeneration += 1L
        val generation = searchGeneration
        val parsed = ChatSearchQuery(newValue)
        if (parsed.isEmpty) {
            lastCommittedHitIndex = null
            mutableState.update {
                it.copy(
                    queryText = newValue,
                    hits = emptyList(),
                    currentHitIndex = null,
                    isSearching = false,
                    isJumping = false,
                    inlineErrorMessage = null,
                    highlight = ChatSearchHighlightUiState(),
                )
            }
            return
        }

        mutableState.update {
            it.copy(
                queryText = newValue,
                isSearching = true,
                isJumping = false,
                inlineErrorMessage = null,
            )
        }
        val activeScope = currentScope
        val runSearch = searchAction
        searchJob = scope.launch {
            try {
                if (debounceMs > 0L) delay(debounceMs)
                if (generation != searchGeneration) return@launch
                if (activeScope == null || runSearch == null) {
                    lastCommittedHitIndex = null
                    mutableState.update {
                        it.copy(
                            hits = emptyList(),
                            currentHitIndex = null,
                            isSearching = false,
                            highlight = ChatSearchHighlightUiState(),
                        )
                    }
                    return@launch
                }
                val fetched = runSearch(activeScope, parsed, DEFAULT_RESULT_LIMIT)
                if (generation != searchGeneration) return@launch
                lastCommittedHitIndex = null
                if (fetched.isEmpty()) {
                    mutableState.update {
                        it.copy(
                            hits = emptyList(),
                            currentHitIndex = null,
                            isSearching = false,
                            highlight = ChatSearchHighlightUiState(),
                        )
                    }
                } else {
                    mutableState.update {
                        it.copy(
                            hits = fetched,
                            currentHitIndex = null,
                            isSearching = false,
                        )
                    }
                    startJump(
                        index = 0,
                        tokens = parsed.tokens,
                        matchingIDs = fetched.mapTo(HashSet()) { hit -> hit.id },
                        pulse = false,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (generation != searchGeneration) return@launch
                lastCommittedHitIndex = null
                mutableState.update {
                    it.copy(
                        hits = emptyList(),
                        currentHitIndex = null,
                        isSearching = false,
                        inlineErrorMessage = searchErrorMessage().ifEmpty { null },
                        highlight = ChatSearchHighlightUiState(),
                    )
                }
            }
        }
    }

    fun stepOlder() {
        val current = mutableState.value
        if (current.hits.isEmpty()) return
        val nextIndex = current.currentHitIndex?.let { it + 1 } ?: 0
        if (nextIndex !in current.hits.indices) return
        selectHit(nextIndex)
    }

    fun stepNewer() {
        val current = mutableState.value
        val idx = current.currentHitIndex ?: return
        if (idx <= 0) return
        selectHit(idx - 1)
    }

    fun selectHit(index: Int) {
        val current = mutableState.value
        if (index !in current.hits.indices) return
        val tokens = ChatSearchQuery(current.queryText).tokens
        val matchingIDs = current.hits.mapTo(HashSet()) { it.id }
        mutableState.update { it.copy(isShowingResultsSheet = false) }
        startJump(index = index, tokens = tokens, matchingIDs = matchingIDs, pulse = true)
    }

    fun setShowingResultsSheet(showing: Boolean) {
        mutableState.update { it.copy(isShowingResultsSheet = showing) }
    }

    fun dismiss() {
        cancelTasks()
        lastCommittedHitIndex = null
        mutableState.update {
            it.copy(
                isActive = false,
                queryText = "",
                hits = emptyList(),
                currentHitIndex = null,
                isSearching = false,
                isJumping = false,
                isShowingResultsSheet = false,
                inlineErrorMessage = null,
                highlight = ChatSearchHighlightUiState(),
            )
        }
    }

    fun cancelTasks() {
        searchGeneration += 1L
        jumpGeneration += 1L
        searchJob?.cancel()
        searchJob = null
        jumpJob?.cancel()
        jumpJob = null
        transientHighlightJob?.cancel()
        transientHighlightJob = null
        mutableState.update { it.copy(isSearching = false, isJumping = false) }
    }

    private fun startJump(
        index: Int,
        tokens: List<String>,
        matchingIDs: Set<Uuid>,
        pulse: Boolean,
        preservingInlineError: String? = null,
    ) {
        val hits = mutableState.value.hits
        val hit = hits.getOrNull(index) ?: return
        jumpJob?.cancel()
        jumpGeneration += 1L
        val generation = jumpGeneration
        mutableState.update { current ->
            val pulseCount = if (pulse) current.highlight.focusPulseCount + 1 else current.highlight.focusPulseCount
            current.copy(
                currentHitIndex = index,
                inlineErrorMessage = preservingInlineError,
                isJumping = true,
                highlight = ChatSearchHighlightUiState(
                    tokens = tokens,
                    matchingIDs = matchingIDs,
                    focusedMessageID = hit.id,
                    focusPulseCount = pulseCount,
                ),
            )
        }
        jumpJob = scope.launch {
            executeJump(hit = hit, index = index, generation = generation, tokens = tokens, pulse = pulse)
        }
    }

    private suspend fun executeJump(
        hit: ConversationSearchHit,
        index: Int,
        generation: Long,
        tokens: List<String>,
        pulse: Boolean,
    ) {
        val outcome = try {
            loadHitWithRetry(hit, generation)
        } finally {
            if (generation == jumpGeneration) {
                mutableState.update { it.copy(isJumping = false) }
            }
        }
        if (generation != jumpGeneration) return
        when (outcome) {
            TimelineJumpOutcome.LOADED -> {
                lastCommittedHitIndex = index
                onScrollToHit?.invoke(hit.id)
            }
            TimelineJumpOutcome.MESSAGE_NOT_FOUND -> handleMissingHit(hit, index, tokens, pulse)
            TimelineJumpOutcome.CANCELLED -> restoreCommittedHit(tokens)
            TimelineJumpOutcome.FAILED -> {
                restoreCommittedHit(tokens)
                mutableState.update {
                    it.copy(inlineErrorMessage = searchErrorMessage().ifEmpty { null })
                }
            }
        }
    }

    private suspend fun loadHitWithRetry(hit: ConversationSearchHit, generation: Long): TimelineJumpOutcome {
        val loader = onLoadHit ?: return TimelineJumpOutcome.FAILED
        var outcome = loader(hit)
        var retries = 0
        while (outcome == TimelineJumpOutcome.CANCELLED &&
            retries < MAX_CANCELLED_JUMP_RETRIES &&
            generation == jumpGeneration
        ) {
            retries += 1
            yield()
            if (generation != jumpGeneration) return TimelineJumpOutcome.CANCELLED
            outcome = loader(hit)
        }
        return outcome
    }

    private fun handleMissingHit(hit: ConversationSearchHit, index: Int, tokens: List<String>, pulse: Boolean) {
        val unavailable = messageUnavailableMessage().ifEmpty { null }
        val updatedHits = mutableState.value.hits.toMutableList()
        val removedIndex = updatedHits.indexOfFirst { it.id == hit.id }
        if (removedIndex >= 0) {
            updatedHits.removeAt(removedIndex)
            val committed = lastCommittedHitIndex
            if (committed != null) {
                lastCommittedHitIndex = when {
                    committed == removedIndex -> null
                    committed > removedIndex -> committed - 1
                    else -> committed
                }
            }
        }
        if (updatedHits.isEmpty()) {
            lastCommittedHitIndex = null
            mutableState.update {
                it.copy(
                    hits = emptyList(),
                    currentHitIndex = null,
                    inlineErrorMessage = unavailable,
                    highlight = ChatSearchHighlightUiState(),
                )
            }
            return
        }
        mutableState.update { it.copy(hits = updatedHits, inlineErrorMessage = unavailable) }
        val committed = lastCommittedHitIndex
        if (committed != null && committed in updatedHits.indices) {
            restoreCommittedHit(tokens, inlineError = unavailable)
        } else {
            val fallbackIndex = minOf(index, updatedHits.lastIndex)
            startJump(
                index = fallbackIndex,
                tokens = tokens,
                matchingIDs = updatedHits.mapTo(HashSet()) { it.id },
                pulse = pulse,
                preservingInlineError = unavailable,
            )
        }
    }

    private fun restoreCommittedHit(tokens: List<String>, inlineError: String? = null) {
        val current = mutableState.value
        val committed = lastCommittedHitIndex
        if (committed != null && committed in current.hits.indices) {
            val hit = current.hits[committed]
            mutableState.update {
                it.copy(
                    currentHitIndex = committed,
                    inlineErrorMessage = inlineError ?: it.inlineErrorMessage,
                    highlight = it.highlight.copy(
                        tokens = tokens,
                        matchingIDs = current.hits.mapTo(HashSet()) { row -> row.id },
                        focusedMessageID = hit.id,
                    ),
                )
            }
        } else {
            mutableState.update {
                it.copy(
                    currentHitIndex = null,
                    inlineErrorMessage = inlineError ?: it.inlineErrorMessage,
                    highlight = ChatSearchHighlightUiState(),
                )
            }
        }
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS: Long = 150L
        const val DEFAULT_TRANSIENT_HIGHLIGHT_MS: Long = 6_000L
        const val DEFAULT_RESULT_LIMIT: Int = 200
        private const val MAX_CANCELLED_JUMP_RETRIES: Int = 1
    }
}
