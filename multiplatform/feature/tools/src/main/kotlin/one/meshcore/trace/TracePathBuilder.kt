package one.meshcore.trace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import one.meshcore.backup.ContactDto
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.PrefixCandidate
import one.meshcore.contact.UserLocation
import one.meshcore.contact.asPrefixCandidate
import one.meshcore.contact.contactType
import one.meshcore.meshcore.TraceInfo
import one.meshcore.meshcore.TraceObservation
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.prefixBytes
import one.meshcore.pathedit.CodeInputResult
import one.meshcore.pathedit.DiscoveredNode
import one.meshcore.pathedit.HopCodeClassification
import one.meshcore.pathedit.HopCodeParser
import one.meshcore.pathedit.HopPickerSource
import one.meshcore.pathedit.PathEditState
import one.meshcore.pathedit.PathHop
import one.meshcore.pathedit.PickerNode
import one.meshcore.pathedit.RecentHopsStore
import one.meshcore.pathedit.ResolvedNode
import one.meshcore.pathedit.bucketHopCodes
import one.meshcore.pathedit.moved
import one.meshcore.pathedit.removingAt
import one.meshcore.remotenode.ui.NeighborPrefixResolver
import one.meshcore.settings.PersistentLogger
import one.meshcore.suspendRunCatchingException

enum class TraceHashModeError {
    UNRESOLVED_HOP,
}

class TracePathBuilder internal constructor(private val parts: TracePathParts) : HopPickerSource by parts.picker {
    private var loadGeneration = 0L
    constructor(
        scope: CoroutineScope,
        dependencies: Dependencies,
        recents: RecentHopsStore? = null,
        logWarning: ((String) -> Unit)? = null,
        onHopEdited: () -> Unit = {},
        onTraceHashModeSet: () -> Unit = {},
    ) : this(TracePathParts(scope, dependencies, recents, logWarning, onHopEdited, onTraceHashModeSet))

    class Dependencies(
        val contactService: () -> ContactService?,
        val radioId: () -> Uuid?,
        val devicePathHashMode: () -> Int? = { null },
        val supportsHashSizeOverride: () -> Boolean = { false },
        val discoveredNodes: suspend (Uuid) -> List<DiscoveredNode> = { emptyList() },
        val userLocation: () -> UserLocation? = { null },
        val contactStore: () -> ContactStore? = { contactService()?.store },
    )

    val traceHashMode: StateFlow<Int?> = parts.traceHashMode.asStateFlow()

    val hashModeError: StateFlow<TraceHashModeError?> = parts.hashModeError.asStateFlow()

    val outboundPath: List<PathHop> get() = parts.editState.value.editablePath

    val effectiveTraceMode: Int get() = parts.picker.effectiveTraceMode

    val effectiveTraceHashWidth: TraceHashWidth get() = parts.picker.effectiveTraceHashWidth

    val hashSize: Int get() = parts.picker.hashSize

    fun fullPathBytes(autoReturnPath: Boolean): ByteArray = buildFullPathBytes(outboundPath, autoReturnPath)

    val outboundPathString: String get() = outboundPath.joinToString(separator = ",") { it.hashHex }

    fun fullPathString(autoReturnPath: Boolean): String {
        val data = fullPathBytes(autoReturnPath)
        val size = (outboundPath.firstOrNull()?.hashBytes?.size ?: hashSize).coerceAtLeast(1)
        return chunkedHexPath(data, size)
    }

    val availableNodes: List<ContactDto> get() = parts.editState.value.availableNodes

    suspend fun load() {
        val radioID = parts.dependencies.radioId() ?: return
        val store = parts.dependencies.contactStore()
        val generation = ++loadGeneration
        val isCurrent = {
            generation == loadGeneration &&
                parts.dependencies.radioId() == radioID &&
                parts.dependencies.contactStore() === store
        }
        loadTracePathContacts(
            load = {
                val recents = parts.recents?.load(radioID)
                currentCoroutineContext().ensureActive()
                if (!isCurrent()) return@loadTracePathContacts
                if (store == null) {
                    parts.editState.update { it.copy(recentPublicKeys = recents ?: emptyList()) }
                    return@loadTracePathContacts
                }
                val contacts = store.fetchContacts(radioID)
                currentCoroutineContext().ensureActive()
                if (!isCurrent()) return@loadTracePathContacts
                val discovered = parts.dependencies.discoveredNodes(radioID)
                currentCoroutineContext().ensureActive()
                if (!isCurrent()) return@loadTracePathContacts
                parts.editState.update {
                    it.copy(
                        recentPublicKeys = recents ?: emptyList(),
                        allContacts = contacts,
                        availableRepeaters = contacts.filter { c -> c.contactType == ContactType.REPEATER },
                        availableRooms = contacts.filter { c -> c.contactType == ContactType.ROOM },
                        discoveredNodes = discovered,
                    )
                }
            },
            onFault = {
                if (isCurrent()) {
                    parts.editState.update {
                        it.copy(
                            allContacts = emptyList(),
                            availableRepeaters = emptyList(),
                            availableRooms = emptyList(),
                            discoveredNodes = emptyList(),
                        )
                    }
                }
            },
            logWarning = parts.logWarning ?: { line ->
                PersistentLogger(parts.scope, category = TRACE_PATH_LOG).warning(line)
            },
        )
    }

    fun removeHop(index: Int) {
        parts.hashModeError.value = null
        parts.onHopEdited()
        parts.editState.update { state ->
            state.editablePath.removingAt(index)?.let { state.copy(editablePath = it) } ?: state
        }
    }

    fun moveHop(from: Int, to: Int) {
        parts.hashModeError.value = null
        parts.onHopEdited()
        parts.editState.update { state ->
            state.editablePath.moved(from, to)?.let { state.copy(editablePath = it) } ?: state
        }
    }

    fun clearPath() {
        parts.traceHashMode.value = null
        parts.hashModeError.value = null
        parts.editState.update { it.copy(editablePath = emptyList()) }
    }

    // A retired radio must not publish a suspended picker load into its replacement.
    fun reset() {
        loadGeneration += 1L
        parts.generation += 1L
        parts.recentsJobs.forEach { it.cancel() }
        parts.recentsJobs.clear()
        parts.traceHashMode.value = null
        parts.hashModeError.value = null
        parts.editState.value = one.meshcore.pathedit.PathEditState()
    }

    fun loadSavedPath(fullPath: ByteArray, savedHashSize: Int, isAutoReturn: Boolean = false): Boolean? {
        // Leave per-trace override unset on firmware that ignores it, otherwise the flags byte width
        // disagrees with the radio's configured pathHashMode and the trace resolves nothing.
        val width = TraceHashWidth.fromByteCount(savedHashSize)
        val honorsOverride = parts.dependencies.supportsHashSizeOverride() && width != null
        parts.traceHashMode.value = if (honorsOverride) width.wireFlags else null
        parts.hashModeError.value = null
        val loaded = savedPathLoad(fullPath, savedHashSize, isAutoReturn)
        val snapshot = parts.editState.value
        val contacts = snapshot.allContacts.map { it.asPrefixCandidate() }
        val discovered = snapshot.discoveredNodes.map { it.asPrefixCandidate() }
        val hops = loaded.outbound.map { slice ->
            val match = parts.picker.resolveHop(slice, contacts, discovered)
            PathHop(slice, match?.publicKey, match?.displayName)
        }
        parts.editState.update { it.copy(editablePath = hops) }
        return loaded.autoReturn
    }

    fun setTraceHashMode(mode: Int): Boolean = parts.picker.setTraceHashMode(mode)

    fun setTraceHashWidth(width: TraceHashWidth): Boolean = parts.picker.setTraceHashMode(width.wireFlags)
}

internal const val TRACE_PATH_LOG = "TracePath"

internal const val TRACE_PATH_CONTACTS_FAILED = "Trace path contacts failed"

@Suppress("TooGenericExceptionCaught")
internal suspend fun loadTracePathContacts(
    load: suspend () -> Unit,
    onFault: () -> Unit,
    logWarning: (String) -> Unit,
) {
    try {
        load()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        logWarning("$TRACE_PATH_CONTACTS_FAILED: ${error.message ?: error}")
        onFault()
    }
}

internal class TracePathParts(
    val scope: CoroutineScope,
    val dependencies: TracePathBuilder.Dependencies,
    val recents: RecentHopsStore?,
    val logWarning: ((String) -> Unit)? = null,
    val onHopEdited: () -> Unit = {},
    val onTraceHashModeSet: () -> Unit = {},
) {
    var generation = 0L
    val recentsJobs = mutableSetOf<Job>()
    val editState = MutableStateFlow(PathEditState())
    val traceHashMode = MutableStateFlow<Int?>(null)
    val hashModeError = MutableStateFlow<TraceHashModeError?>(null)
    val picker = TracePathPicker(this)
}

internal class TracePathPicker(private val parts: TracePathParts) : HopPickerSource {
    override val state: StateFlow<PathEditState> = parts.editState.asStateFlow()

    override val hopLimit: Int? = null

    val effectiveTraceHashWidth: TraceHashWidth
        get() = effectiveTraceHashWidth(
            override = parts.traceHashMode.value?.let(TraceHashWidth::fromWireFlags),
            deviceRoutingWidth = parts.dependencies.devicePathHashMode()?.let(RoutingHashWidth::fromWireMode),
        )

    val effectiveTraceMode: Int
        get() = effectiveTraceHashWidth.wireFlags

    val hashSize: Int
        get() = effectiveTraceHashWidth.byteCount

    override fun appendHop(node: PickerNode) {
        parts.onHopEdited()
        val hop = PathHop(
            hashBytes = node.publicKey.prefixBytes(hashSize),
            publicKey = node.publicKey,
            resolvedName = node.resolvableName,
        )
        parts.editState.update { it.copy(editablePath = it.editablePath + hop) }
        recordRecents(listOf(node.publicKey))
    }

    override fun classifyCodes(input: String): List<HopCodeClassification> {
        val snapshot = parts.editState.value
        val existing = snapshot.editablePath.map { it.hashBytes.toList() }.toSet()
        val contacts = snapshot.allContacts.map { it.asPrefixCandidate() }
        val discovered = snapshot.discoveredNodes.map { it.asPrefixCandidate() }
        return HopCodeParser.classify(input, hashSize, existing, remainingCapacity = null) { hash ->
            resolveHop(hash, contacts, discovered)
                ?.let { ResolvedNode(it.publicKey, it.displayName) }
        }
    }

    override fun addCodes(input: String): CodeInputResult {
        val bucket = bucketHopCodes(classifyCodes(input))
        if (bucket.hops.isNotEmpty()) {
            parts.editState.update { it.copy(editablePath = it.editablePath + bucket.hops) }
            recordRecents(bucket.recordKeys)
        }
        return bucket.result
    }

    override fun adoptHashSize(pastedCodes: String): Boolean {
        if (!parts.dependencies.supportsHashSizeOverride()) return true
        val width = inferredTraceHashWidth(pastedCodes) ?: return true
        if (width == effectiveTraceHashWidth) return true
        return setTraceHashMode(width.wireFlags)
    }

    fun setTraceHashMode(mode: Int): Boolean {
        val width = TraceHashWidth.fromWireFlags(mode) ?: return false
        val byteWidth = width.byteCount
        while (true) {
            val snapshot = parts.editState.value
            val contacts = snapshot.allContacts.map { it.asPrefixCandidate() }
            val discovered = snapshot.discoveredNodes.map { it.asPrefixCandidate() }
            val updatedHops = resolveHopsForWidth(snapshot.editablePath, byteWidth, contacts, discovered)
                ?: run {
                    parts.hashModeError.value = TraceHashModeError.UNRESOLVED_HOP
                    return false
                }
            if (parts.editState.compareAndSet(snapshot, snapshot.copy(editablePath = updatedHops))) {
                parts.traceHashMode.value = width.wireFlags
                parts.hashModeError.value = null
                parts.onTraceHashModeSet()
                return true
            }
        }
    }

    private fun resolveHopsForWidth(
        hops: List<PathHop>,
        byteWidth: Int,
        contacts: List<PrefixCandidate>,
        discovered: List<PrefixCandidate>,
    ): List<PathHop>? = buildList(hops.size) {
        for (hop in hops) {
            val publicKey = hop.publicKey
            if (publicKey != null) {
                val sliced = widenedHashBytes(publicKey, byteWidth) ?: return null
                add(PathHop(sliced, publicKey, hop.resolvedName))
            } else if (hop.hashBytes.size >= byteWidth) {
                val sliced = widenedHashBytes(hop.hashBytes, byteWidth) ?: return null
                add(PathHop(sliced, null, hop.resolvedName))
            } else {
                val match = resolveHop(hop.hashBytes, contacts, discovered)
                    ?.takeIf { it.matchKind == NodeNameMatchKind.EXACT }
                    ?: return null
                val sliced = widenedHashBytes(match.publicKey, byteWidth) ?: return null
                add(PathHop(sliced, match.publicKey, hop.resolvedName ?: match.displayName))
            }
        }
    }

    fun resolveHop(hash: ByteArray, contacts: List<PrefixCandidate>, discovered: List<PrefixCandidate>) =
        NeighborPrefixResolver.resolveCandidates(hash, contacts, discovered, parts.dependencies.userLocation())

    private fun recordRecents(keys: List<ByteArray>) {
        val store = parts.recents ?: return
        val radioID = parts.dependencies.radioId() ?: return
        if (keys.isEmpty()) return
        val generation = parts.generation
        val isCurrent = { generation == parts.generation && parts.dependencies.radioId() == radioID }
        val job = parts.scope.launch(start = CoroutineStart.LAZY) {
            var current = parts.editState.value.recentPublicKeys
            for (key in keys) {
                currentCoroutineContext().ensureActive()
                if (!isCurrent()) return@launch
                current = store.record(key, current, radioID)
            }
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return@launch
            parts.editState.update { it.copy(recentPublicKeys = current) }
        }
        parts.recentsJobs += job
        job.invokeOnCompletion { parts.recentsJobs -= job }
        job.start()
    }
}

class TracePathWaiter(private val dependencies: Dependencies) {
    data class Dependencies(val events: () -> Flow<TraceObservation>?, val radioId: () -> Uuid?)
    data class State(val pendingTag: Long? = null, val deadlineEpochMs: Long? = null)

    private class Wait(val request: TracePathRequest, val tag: Long, val radioId: Uuid?, val startMs: Long) {
        val response = CompletableDeferred<TraceInfo?>()
        var deadline: Long? = null
        var timeout: Job? = null
        var sendCancellation: CancellationException? = null
    }

    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState.asStateFlow()
    private val binding = MutableStateFlow(0L)
    private var active: Wait? = null

    fun reattach() {
        binding.value += 1L
    }

    fun expireDeadline() {
        val wait = active ?: return
        val deadline = wait.deadline ?: return
        if (wait.request.nowMs() >= deadline) claim(wait, null)
    }

    fun reset() {
        val wait = active
        active = null
        mutableState.value = State()
        wait?.timeout?.cancel()
        wait?.response?.cancel()
        reattach()
    }

    suspend fun run(request: TracePathRequest): TraceResult {
        currentCoroutineContext().ensureActive()
        reset()
        val wait = Wait(request, request.randomTag(), dependencies.radioId(), request.nowMs())
        active = wait
        mutableState.value = State(pendingTag = wait.tag)
        return try {
            coroutineScope {
                var receiver: Job? = null
                var sender: Job? = null
                try {
                    receiver = launch(start = CoroutineStart.UNDISPATCHED) { receive(wait) }
                    yield()
                    sender = launch(start = CoroutineStart.UNDISPATCHED) { send(wait) }
                    resultFor(wait, wait.response.await())
                } finally {
                    sender?.cancel()
                    receiver?.cancel()
                    wait.timeout?.cancel()
                    if (active === wait) {
                        active = null
                        mutableState.value = State()
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw wait.sendCancellation ?: cancelled
        }
    }

    private suspend fun receive(wait: Wait) {
        binding.collectLatest { version ->
            val events = dependencies.events() ?: return@collectLatest
            // A retired stream leaves the tag waiting for replacement or its existing deadline.
            suspendRunCatchingException {
                events.collect { event ->
                    if (binding.value != version || dependencies.events() !== events || !ownsRadio(wait)) {
                        return@collect
                    }
                    if (event is TraceObservation.Data && event.trace.tag == wait.tag) claim(wait, event.trace)
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun send(wait: Wait) {
        try {
            currentCoroutineContext().ensureActive()
            if (active !== wait || wait.response.isCompleted) return
            if (!ownsRadio(wait)) {
                wait.response.cancel()
                return
            }
            val request = wait.request
            val sent = request.sendTrace(wait.tag, request.flags, request.pathBytes)
            arm(wait, sanitizedFloodTimeoutMs(sent.suggestedTimeoutMs))
        } catch (cancelled: CancellationException) {
            if (currentCoroutineContext().isActive) wait.sendCancellation = cancelled
            wait.response.completeExceptionally(cancelled)
        } catch (error: Exception) {
            wait.response.completeExceptionally(error)
        }
    }

    private fun resultFor(wait: Wait, trace: TraceInfo?): TraceResult {
        val request = wait.request
        return if (trace == null) {
            TraceResult.failure(request.failureMessages.noResponse, request.pathBytes, request.hashSize)
        } else {
            TraceResult(
                hops = buildTraceResultHops(trace.hopEntries, request.deviceName, request.nameForHash),
                durationMs = (request.nowMs() - wait.startMs).toInt().coerceAtLeast(0),
                success = true,
                errorMessage = null,
                tracedPathBytes = request.pathBytes,
                hashSize = request.hashSize,
            )
        }
    }

    private suspend fun arm(wait: Wait, timeoutMs: Long) = coroutineScope {
        if (active !== wait || wait.response.isCompleted) return@coroutineScope
        val deadline = wait.request.nowMs() + timeoutMs
        wait.deadline = deadline
        mutableState.value = State(wait.tag, deadline)
        wait.timeout = launch(start = CoroutineStart.UNDISPATCHED) {
            delay(timeoutMs)
            claim(wait, null)
        }
    }

    private fun ownsRadio(wait: Wait): Boolean {
        val radio = dependencies.radioId()
        return wait.radioId == null || radio == null || radio == wait.radioId
    }

    private fun claim(wait: Wait, trace: TraceInfo?) {
        if (active !== wait || wait.response.isCompleted) return
        wait.response.complete(trace)
        wait.timeout?.cancel()
        mutableState.value = State()
    }
}
