package one.meshcore.chat

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.meshseq.ChannelRichDraft
import one.meshcore.meshseq.MeshSeqCodec

private data class ComposerBudgetContext(
    val isChannel: Boolean,
    val fallbackMaxBytes: Int,
    val senderNameByteCount: Int,
    val supportsChannelData: Boolean,
)

private interface ComposerDraftBacking {
    val text: StateFlow<String>
    val acceptsInput: Boolean
    fun setText(value: String)
    fun requestFlush()
    suspend fun awaitInitialized()
    suspend fun flush()
}

private class DiskComposerDraftBacking(private val draftEditor: ChatDraftEditor) : ComposerDraftBacking {
    override val text: StateFlow<String> get() = draftEditor.text
    override val acceptsInput: Boolean get() = draftEditor.acceptsInput
    override fun setText(value: String) = draftEditor.setText(value)
    override fun requestFlush() {
        draftEditor.requestFlush()
    }
    override suspend fun awaitInitialized() = draftEditor.awaitInitialized()
    override suspend fun flush() = draftEditor.flush()
}

private class InMemoryComposerDraftBacking : ComposerDraftBacking {
    private val mutableText = MutableStateFlow("")
    override val text: StateFlow<String> = mutableText.asStateFlow()
    override val acceptsInput: Boolean = true
    override fun setText(value: String) {
        mutableText.value = value
    }
    override fun requestFlush() = Unit
    override suspend fun awaitInitialized() = Unit
    override suspend fun flush() = Unit
}

class ComposerViewModel private constructor(
    scope: CoroutineScope,
    private val draft: ComposerDraftBacking,
    maxBytes: Int,
    private val onSend: (String) -> Unit,
    isChannel: Boolean = false,
    senderNameByteCount: Int = 0,
    supportsChannelData: Boolean = false,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : AutoCloseable {
    constructor(
        scope: CoroutineScope,
        draftEditor: ChatDraftEditor,
        maxBytes: Int,
        onSend: (String) -> Unit,
        isChannel: Boolean = false,
        senderNameByteCount: Int = 0,
        supportsChannelData: Boolean = false,
        computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    ) : this(
        scope = scope,
        draft = DiskComposerDraftBacking(draftEditor),
        maxBytes = maxBytes,
        onSend = onSend,
        isChannel = isChannel,
        senderNameByteCount = senderNameByteCount,
        supportsChannelData = supportsChannelData,
        computeDispatcher = computeDispatcher,
    )

    private val budgetContext = MutableStateFlow(
        ComposerBudgetContext(
            isChannel = isChannel,
            fallbackMaxBytes = maxBytes,
            senderNameByteCount = senderNameByteCount,
            supportsChannelData = supportsChannelData,
        ),
    )
    private val _state = MutableStateFlow(ComposerState(text = draft.text.value, maxBytes = maxBytes))
    private val _channelRichDraft = MutableStateFlow<ChannelRichDraft?>(null)
    private val scopeSupervisor = SupervisorJob()
    private val childScope = CoroutineScope(scope.coroutineContext + scopeSupervisor)
    private val parentCompletion = scope.coroutineContext[Job]?.invokeOnCompletion { scopeSupervisor.cancel() }
    private var cooldownJob: Job? = null
    val state: StateFlow<ComposerState> = _state.asStateFlow()
    val channelRichDraft: StateFlow<ChannelRichDraft?> = _channelRichDraft.asStateFlow()

    val acceptsDraft: Boolean
        get() = childScope.isActive && draft.acceptsInput

    internal val currentText: String
        get() = draft.text.value

    init {
        childScope.launch {
            combine(draft.text, budgetContext, ::Pair).collectLatest { (text, ctx) ->
                if (!mightBeRichOrSequenceDraft(text)) {
                    _channelRichDraft.value = null
                    _state.update {
                        it.copy(
                            text = text,
                            maxBytes = ctx.fallbackMaxBytes,
                            externalBudgetCanSend = null,
                            suppressCharacterCount = false,
                        )
                    }
                    return@collectLatest
                }
                if (ctx.isChannel) {
                    val evaluated = withContext(computeDispatcher) {
                        ChannelRichDraft.evaluate(
                            text = text,
                            senderNameByteCount = ctx.senderNameByteCount,
                            supportsChannelData = ctx.supportsChannelData,
                        )
                    }
                    _channelRichDraft.value = evaluated
                    _state.update {
                        it.copy(
                            text = text,
                            maxBytes = ctx.fallbackMaxBytes,
                            externalBudgetCanSend = evaluated?.isSendable,
                            suppressCharacterCount = evaluated != null,
                        )
                    }
                } else {
                    val unicastCanSend = withContext(computeDispatcher) {
                        MeshSeqCodec.unicastDraftCanSend(text = text, maxBytes = ctx.fallbackMaxBytes)
                    }
                    _channelRichDraft.value = null
                    _state.update {
                        it.copy(
                            text = text,
                            maxBytes = ctx.fallbackMaxBytes,
                            externalBudgetCanSend = unicastCanSend,
                            suppressCharacterCount = unicastCanSend != null,
                        )
                    }
                }
            }
        }
    }

    fun updateMaxBytes(maxBytes: Int) {
        if (!childScope.isActive) return
        if (_state.value.maxBytes != maxBytes) {
            _state.update { it.copy(maxBytes = maxBytes) }
        }
        if (budgetContext.value.fallbackMaxBytes != maxBytes) {
            budgetContext.update { it.copy(fallbackMaxBytes = maxBytes) }
        }
    }

    fun updateChannelBudget(maxBytes: Int, senderNameByteCount: Int, supportsChannelData: Boolean) {
        if (!childScope.isActive) return
        if (_state.value.maxBytes != maxBytes) {
            _state.update { it.copy(maxBytes = maxBytes) }
        }
        val next = budgetContext.value.copy(
            fallbackMaxBytes = maxBytes,
            senderNameByteCount = senderNameByteCount,
            supportsChannelData = supportsChannelData,
        )
        if (next != budgetContext.value) {
            budgetContext.value = next
        }
    }

    private fun mightBeRichOrSequenceDraft(text: String): Boolean =
        text.contains(MeshSeqCodec.TEXT_PREFIX) || MCOImageCodec.isMCOImageText(text)

    fun setText(text: String) {
        if (!acceptsDraft) return
        draft.setText(text)
        synchronizeText()
    }

    fun requestFocus() {
        childScope.launch {
            delay(ChatConstants.MESSAGE_ACTIONS_DISMISSAL_MS)
            bumpFocus()
        }
    }

    fun requestFocusNow() {
        if (!childScope.isActive) return
        bumpFocus()
    }

    private fun bumpFocus() {
        _state.update { it.copy(focusRequest = it.focusRequest + 1) }
    }

    fun send(isReady: Boolean): Boolean {
        if (!acceptsDraft) return false
        val current = _state.value.copy(text = currentText)
        if (!current.canSend(isReady)) return false
        val trimmed = current.text.trim()
        draft.setText("")
        _channelRichDraft.value = null
        _state.update {
            it.copy(
                text = currentText,
                isCoolingDown = true,
                externalBudgetCanSend = null,
                suppressCharacterCount = false,
            )
        }
        draft.requestFlush()
        onSend(trimmed)
        startCooldown()
        return true
    }

    fun startCooldownIfReady(isReady: Boolean): Boolean {
        if (!acceptsDraft || !isReady || _state.value.isCoolingDown) return false
        _state.update { it.copy(isCoolingDown = true) }
        startCooldown()
        return true
    }

    private fun startCooldown() {
        cooldownJob?.cancel()
        cooldownJob = childScope.launch {
            delay(SEND_COOLDOWN_MS)
            _state.update { it.copy(isCoolingDown = false) }
        }
    }

    suspend fun restoreDraft(quickReply: String? = null) {
        if (!acceptsDraft) return
        if (!quickReply.isNullOrEmpty()) {
            setText(quickReply)
            return
        }
        if (currentText.isEmpty()) draft.awaitInitialized()
        if (acceptsDraft) synchronizeText()
    }

    suspend fun flushDraft() = draft.flush()

    override fun close() {
        cooldownJob?.cancel()
        cooldownJob = null
        childScope.cancel()
        parentCompletion?.dispose()
    }

    private fun synchronizeText() {
        val text = currentText
        if (!mightBeRichOrSequenceDraft(text)) {
            _channelRichDraft.value = null
            _state.update {
                it.copy(
                    text = text,
                    externalBudgetCanSend = null,
                    suppressCharacterCount = false,
                )
            }
        } else {
            _state.update { it.copy(text = text) }
        }
    }

    companion object {
        const val SEND_COOLDOWN_MS = ChatConstants.SEND_COOLDOWN_MS
        const val DRAFT_SAVE_DEBOUNCE_MS = ChatDraftEditor.SAVE_DEBOUNCE_MS

        fun inMemory(
            scope: CoroutineScope,
            maxBytes: Int,
            onSend: (String) -> Unit,
            computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
        ): ComposerViewModel = ComposerViewModel(
            scope = scope,
            draft = InMemoryComposerDraftBacking(),
            maxBytes = maxBytes,
            onSend = onSend,
            computeDispatcher = computeDispatcher,
        )
    }
}

fun ComposerViewModel.insertShared(shared: String) {
    if (!acceptsDraft) return
    setText(ChatShareLogic.appendSharedText(currentText, shared))
    requestFocusNow()
}

fun ComposerViewModel.insertQuickReply(text: String) {
    if (!acceptsDraft) return
    setText(ChatShareLogic.appendSharedText(currentText, text))
}
