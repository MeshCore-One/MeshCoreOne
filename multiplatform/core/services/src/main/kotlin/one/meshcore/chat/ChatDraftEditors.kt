package one.meshcore.chat

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import one.meshcore.backup.MessageContent
import one.meshcore.backup.MessageDto
import one.meshcore.di.AppCoroutineScope
import one.meshcore.mecp.MECPCatalog
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.meshseq.MeshSeqSummary
import one.meshcore.model.RouteType
import one.meshcore.model.Uuid
import one.meshcore.prefs.PreferencesStore
import one.meshcore.prefs.runPreferences

@Inject
@SingleIn(AppScope::class)
class ChatDraftEditors(private val store: DraftStore, @param:AppCoroutineScope private val scope: CoroutineScope) {
    private val editors = mutableMapOf<ChatConversationID, ChatDraftEditor>()
    private val clears = mutableMapOf<ChatConversationID, Deferred<Unit>>()
    private var clearTail: Deferred<Unit>? = null
    private var isShuttingDown = false

    fun editor(id: ChatConversationID): ChatDraftEditor {
        check(!isShuttingDown)
        return editors.getOrPut(id) { ChatDraftEditor(id, store, scope) { clears[id] } }
    }

    suspend fun flushAll() {
        editors.values.toList().forEach { it.flush() }
    }

    suspend fun resetChannelDrafts(channelsByRadio: Map<Uuid, Set<Uuid>>) {
        clearChannels(channelsByRadio, retire = false)
    }

    suspend fun retireChannelDrafts(radioID: Uuid, channelIDs: Set<Uuid>) {
        clearChannels(mapOf(radioID to channelIDs), retire = true)
    }

    suspend fun retireRadioDrafts(radioID: Uuid) {
        check(!isShuttingDown)
        val ids = editors.keys.filter { it.radioID == radioID }
        val affected = ids.mapNotNull { id -> editors.remove(id)?.also { it.retire() } }
        val predecessor = clearTail
        val operation = scope.async(start = CoroutineStart.LAZY) {
            predecessor?.join()
            affected.forEach { it.awaitAdmittedWrite() }
            store.clearRadioDrafts(radioID, persistUnchanged = affected.isNotEmpty())
        }
        ids.forEach { clears[it] = operation }
        clearTail = operation
        operation.invokeOnCompletion { failure ->
            if (failure == null) ids.forEach { id -> if (clears[id] === operation) clears.remove(id) }
        }
        operation.start()
        operation.await()
    }

    suspend fun shutdown() {
        if (isShuttingDown) return
        isShuttingDown = true
        editors.values.forEach { it.stopAcceptingInput() }
        try {
            clearTail?.join()
            flushAll()
        } finally {
            editors.values.forEach { it.retire() }
            editors.clear()
        }
    }

    private suspend fun clearChannels(channelsByRadio: Map<Uuid, Set<Uuid>>, retire: Boolean) {
        check(!isShuttingDown)
        val ids = channelsByRadio.flatMap { (radio, channelIDs) ->
            channelIDs.map { ChatConversationID.channel(radio, it) }
        }
        if (ids.isEmpty()) return
        val affected = ids.mapNotNull { id ->
            val editor = if (retire) editors.remove(id) else editors[id]
            editor?.also { if (retire) it.retire() else it.reset() }
        }
        val predecessor = clearTail
        val operation = scope.async(start = CoroutineStart.LAZY) {
            predecessor?.join()
            affected.forEach { it.awaitAdmittedWrite() }
            store.clearChannelDrafts(channelsByRadio, persistUnchanged = true)
        }
        ids.forEach { clears[it] = operation }
        clearTail = operation
        operation.invokeOnCompletion { failure ->
            if (failure == null) ids.forEach { id -> if (clears[id] === operation) clears.remove(id) }
        }
        operation.start()
        operation.await()
    }
}

object ChatMessageActionDetails {
    sealed interface Line {
        data class Sent(val epochSeconds: Double, val adjusted: Boolean) : Line

        data class OriginalSendTime(val epochSeconds: Double) : Line

        data class Received(val epochSeconds: Double) : Line

        data class RoundTrip(val milliseconds: Long) : Line

        data class HeardRepeats(val count: Int) : Line

        data class Hops(val hopCount: Int, val isDirect: Boolean) : Line

        data class PathHash(val hashSizeBytes: Int) : Line

        data class FloodRegion(val match: RegionMatchResult) : Line

        data object UnscopedFlood : Line

        data class Snr(val decibels: Double) : Line

        data class Rssi(val dbm: Int) : Line

        data class Mecp(val storedText: String) : Line

        data class MeshSeq(val summary: MeshSeqSummary, val isChannelDatagram: Boolean?) : Line
    }

    fun lines(message: MessageDto): List<Line> = if (message.isOutgoing) {
        outgoingLines(message)
    } else {
        incomingLines(message)
    }

    private fun outgoingLines(message: MessageDto): List<Line> = buildList {
        add(Line.Sent(message.senderDateEpochSeconds, adjusted = false))
        message.roundTripTime?.let { add(Line.RoundTrip(it)) }
        if (message.heardRepeats > 0) add(Line.HeardRepeats(message.heardRepeats))
        mecpLine(message.text)?.let { add(it) }
        addAll(meshSeqLines(message))
    }

    private fun incomingLines(message: MessageDto): List<Line> = buildList {
        incomingHopLine(message)?.let { add(it) }
        message.pathHashSizeIfKnown?.let { add(Line.PathHash(it)) }
        regionLine(message)?.let { add(it) }
        if (message.hasWireSendTime) {
            add(Line.Sent(message.senderDateEpochSeconds, adjusted = message.timestampCorrected))
            if (message.timestampCorrected) add(Line.OriginalSendTime(message.wireSentDateEpochSeconds))
        }
        add(Line.Received(message.createdAt))
        message.snr?.let { add(Line.Snr(it)) }
        message.rssi?.let { add(Line.Rssi(it)) }
        mecpLine(message.text)?.let { add(it) }
        addAll(meshSeqLines(message))
    }

    private fun regionLine(message: MessageDto): Line? = when (message.routeType) {
        RouteType.FLOOD -> Line.UnscopedFlood
        RouteType.TC_FLOOD -> Line.FloodRegion(
            RegionScopeSemantics.coalesce(message.regionScope, message.regionScopeMatches),
        )
        null -> if (message.isFloodRouted) {
            when (val match = RegionScopeSemantics.coalesce(message.regionScope, message.regionScopeMatches)) {
                RegionMatchResult.None -> null
                is RegionMatchResult.Unique, is RegionMatchResult.Ambiguous -> Line.FloodRegion(match)
            }
        } else {
            null
        }
        RouteType.DIRECT, RouteType.TC_DIRECT -> null
    }

    private fun mecpLine(storedText: String): Line.Mecp? =
        if (MECPCatalog.canRead(storedText)) Line.Mecp(storedText) else null

    private fun meshSeqLines(message: MessageDto): List<Line.MeshSeq> = when (val content = message.resolvedContent) {
        is MessageContent.MeshSeqBytes -> {
            val summary = MeshSeqCodec.parseBytes(content.bytes) ?: return emptyList()
            val isDatagram = if (message.isChannelMessage) true else null
            listOf(Line.MeshSeq(summary = summary, isChannelDatagram = isDatagram))
        }
        is MessageContent.McoImageBytes -> emptyList()
        is MessageContent.Text -> {
            if (!content.hasInlineMedia || !content.text.contains(MeshSeqCodec.TEXT_PREFIX)) {
                emptyList()
            } else {
                val isDatagram = if (message.isChannelMessage) message.isDatagramMeshSeq else null
                MeshSeqCodec.findSequences(content.text).map { match ->
                    Line.MeshSeq(summary = match.summary, isChannelDatagram = isDatagram)
                }
            }
        }
    }
}

fun incomingHopLine(message: MessageDto): ChatMessageActionDetails.Line.Hops? {
    if (message.isDirectRouted) {
        return ChatMessageActionDetails.Line.Hops(message.hopCount ?: 0, isDirect = true)
    }
    val hops = message.hopCount ?: return null
    return ChatMessageActionDetails.Line.Hops(hops, isDirect = false)
}

class ChatDraftEditor internal constructor(
    val conversationID: ChatConversationID,
    private val store: DraftStore,
    private val scope: CoroutineScope,
    private val clearBoundary: () -> Deferred<Unit>?,
) {
    private val mutableText = MutableStateFlow("")
    val text: StateFlow<String> = mutableText.asStateFlow()
    private val saveMutex = Mutex()
    private var revision = 0L
    private var isDirty = false
    private var isInitialized = false
    private var saveJob: Job? = null
    private var initialization: Deferred<Unit>? = null

    var isRetired = false
        private set

    var acceptsInput = true
        private set

    init {
        val seedRevision = revision
        initialization = scope.async(start = CoroutineStart.LAZY) {
            clearBoundary()?.await()
            val saved = store.draft(conversationID)
            if (!isRetired && revision == seedRevision) mutableText.value = saved.orEmpty()
            isInitialized = true
        }.also { it.start() }
    }

    fun setText(value: String) {
        if (!acceptsInput || (isInitialized && value == mutableText.value)) return
        revision += 1
        mutableText.value = value
        isDirty = true
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(SAVE_DEBOUNCE_MS)
            saveCurrent()
        }
    }

    suspend fun awaitInitialized() {
        if (isRetired) return
        initialization?.await()
        clearBoundary()?.await()
    }

    suspend fun flush() {
        saveJob?.cancel()
        saveJob = null
        saveCurrent()
    }

    fun requestFlush(): Job = scope.launch { flush() }

    fun reset() {
        if (isRetired) return
        invalidatePendingWork()
        mutableText.value = ""
        isDirty = false
        isInitialized = true
    }

    internal fun stopAcceptingInput() {
        acceptsInput = false
        saveJob?.cancel()
        saveJob = null
    }

    internal fun retire() {
        if (isRetired) return
        isRetired = true
        acceptsInput = false
        invalidatePendingWork()
    }

    internal suspend fun awaitAdmittedWrite() {
        saveMutex.withLock { }
    }

    private fun invalidatePendingWork() {
        revision += 1
        saveJob?.cancel()
        saveJob = null
        initialization?.cancel()
        initialization = null
    }

    private suspend fun saveCurrent() {
        while (!isRetired && isDirty) {
            val boundary = clearBoundary()
            boundary?.await()
            val settled = saveMutex.withLock {
                // A clear drains admitted writes; never wait for that clear while holding this mutex.
                if (clearBoundary() !== boundary) return@withLock false
                if (isRetired || !isDirty) return@withLock true
                val savedRevision = revision
                store.setDraft(mutableText.value, conversationID)
                if (revision == savedRevision) isDirty = false
                true
            }
            if (settled) return
        }
    }

    companion object {
        const val SAVE_DEBOUNCE_MS = 500L
    }
}

// Device-local draft map stored as JSON under STORAGE_KEY; never include in backups.
class DraftStore private constructor(
    private val preferences: PreferencesStore,
    private val warning: (String) -> Unit,
    initial: Map<String, String>,
    private val initialLoad: Deferred<Map<String, String>>? = null,
) {
    private val mutex = Mutex()
    private val cache: MutableMap<String, String> = initial.toMutableMap()
    private var didApplyInitialLoad = initialLoad == null

    suspend fun draft(id: ChatConversationID): String? {
        ensureLoaded()
        return mutex.withLock { cache[id.draftStorageKey] }
    }

    suspend fun setDraft(text: String, id: ChatConversationID) {
        ensureLoaded()
        mutex.withLock {
            val key = id.draftStorageKey
            if (text.trim().isEmpty()) {
                if (cache.remove(key) != null) persist()
            } else {
                cache[key] = text
                persist()
            }
        }
    }

    suspend fun clearDraft(id: ChatConversationID) {
        ensureLoaded()
        mutex.withLock {
            if (cache.remove(id.draftStorageKey) != null) persist()
        }
    }

    suspend fun clearChannelDrafts(radioID: Uuid, channelIDs: Set<Uuid>) =
        clearChannelDrafts(mapOf(radioID to channelIDs))

    suspend fun clearChannelDrafts(channelsByRadio: Map<Uuid, Set<Uuid>>) =
        clearChannelDrafts(channelsByRadio, persistUnchanged = false)

    internal suspend fun clearChannelDrafts(channelsByRadio: Map<Uuid, Set<Uuid>>, persistUnchanged: Boolean) {
        ensureLoaded()
        mutex.withLock {
            var didChange = false
            for ((radioID, channelIDs) in channelsByRadio) {
                for (channelID in channelIDs) {
                    val key = ChatConversationID.channel(radioID, channelID).draftStorageKey
                    if (cache.remove(key) != null) didChange = true
                }
            }
            if (didChange || persistUnchanged) persist()
        }
    }

    suspend fun clearRadioDrafts(radioID: Uuid, persistUnchanged: Boolean = false) {
        ensureLoaded()
        mutex.withLock {
            val prefix = "${radioID.value}|"
            val removed = cache.keys.filter { it.startsWith(prefix) }
            removed.forEach { cache.remove(it) }
            if (removed.isNotEmpty() || persistUnchanged) persist()
        }
    }

    suspend fun draftToApply(currentText: String, id: ChatConversationID): String? =
        if (currentText.isEmpty()) draft(id) else null

    private suspend fun ensureLoaded() {
        val loaded = initialLoad?.await() ?: return
        mutex.withLock {
            if (!didApplyInitialLoad) {
                cache.putAll(loaded)
                didApplyInitialLoad = true
            }
        }
    }

    private suspend fun persist() {
        runPreferences(warning, DRAFT_PERSIST_FAILED, fallback = {}) {
            preferences.putString(STORAGE_KEY, json.encodeToString(mapSerializer, cache.toMap()))
        }
    }

    companion object {
        const val STORAGE_KEY = "chat.drafts.v1"

        private val json = Json { ignoreUnknownKeys = true }
        private val mapSerializer = MapSerializer(String.serializer(), String.serializer())
        private const val DRAFT_LOAD_FAILED = "Draft load failed"
        private const val DRAFT_PERSIST_FAILED = "Draft persist failed"

        suspend fun create(preferences: PreferencesStore, warning: (String) -> Unit = {}): DraftStore =
            DraftStore(preferences, warning, loadInitial(preferences, warning))

        fun loading(preferences: PreferencesStore, scope: CoroutineScope, warning: (String) -> Unit = {}): DraftStore =
            DraftStore(
                preferences = preferences,
                warning = warning,
                initial = emptyMap(),
                initialLoad = scope.async { loadInitial(preferences, warning) },
            )

        private suspend fun loadInitial(preferences: PreferencesStore, warning: (String) -> Unit): Map<String, String> =
            runPreferences(warning, DRAFT_LOAD_FAILED, fallback = { null }) {
                preferences.getString(STORAGE_KEY)
            }?.let { runCatching { json.decodeFromString(mapSerializer, it) }.getOrNull() }
                ?: emptyMap()
    }
}
