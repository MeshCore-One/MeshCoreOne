package one.meshcore.tools

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.chat.pathdetail.loadContacts
import one.meshcore.chat.pathdetail.loadDiscoveredNodes
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.DiscoverResponse
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.model.ContactNodeType
import one.meshcore.model.ContactType
import one.meshcore.model.MeshNodeSource
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.runReportingException
import one.meshcore.rust.stores.RustMeshNodeDirectoryStore
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
class NodeDiscoveryViewModel(
    private val dependencies: Dependencies,
    private val scanDurationMs: Long = DEFAULT_SCAN_DURATION_MS,
    private val nowEpochSeconds: () -> Long = { 0L },
    private val nowEpochMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    data class Dependencies(
        val sendDiscover: suspend (filter: Int, prefixOnly: Boolean) -> Long,
        val events: () -> Flow<DiscoverResponse>?,
        val contactService: () -> ContactService?,
        val discoveredNodeStore: () -> DiscoveredNodeStore?,
        val radioId: () -> Uuid?,
        val isRadioConnected: () -> Boolean = { false },
        val maxContacts: () -> Int? = { null },
        val notConnectedMessage: (NodeDiscoveryFilter) -> String,
        val scanFailedMessage: () -> String,
        val unknownNodeLabel: () -> String,
        val errorText: (Throwable) -> String,
        val contactStore: () -> ContactStore? = { contactService()?.store },
        val meshNodeDirectoryStore: () -> RustMeshNodeDirectoryStore? = { null },
    )

    private val _state = MutableStateFlow(NodeDiscoveryState())
    val state: StateFlow<NodeDiscoveryState> = _state.asStateFlow()

    private var scanJob: Job? = null
    private var scanGeneration = 0L
    private var scanDeadlineMillis: Long? = null
    private val sessionChanges = MutableStateFlow(0L)
    private var addGeneration = 0L
    private val addOwners = mutableMapOf<String, Long>()
    private val addJobs = mutableSetOf<Job>()
    private var isClosed = false
    private val namesByKeyHex = mutableMapOf<String, String>()

    fun setFilter(filter: NodeDiscoveryFilter) {
        _state.update { it.copy(filter = filter) }
    }

    fun setSortOrder(order: NodeDiscoverySortOrder) {
        _state.update { it.copy(sortOrder = order) }
    }

    fun clearError() {
        _state.update { it.copy(errorMessage = null, addError = null) }
    }

    fun scan(scope: CoroutineScope) {
        if (isClosed) return
        val generation = ++scanGeneration
        scanJob?.cancel()
        scanDeadlineMillis = null
        val filter = _state.value.filter
        val radio = dependencies.radioId()
        val owner = ScanOwner(generation, radio)
        if (dependencies.events() == null) {
            _state.update {
                it.copy(errorMessage = dependencies.notConnectedMessage(filter), isScanning = false)
            }
            return
        }
        _state.update {
            it.copy(
                isScanning = true,
                errorMessage = null,
                results = it.results.filterNot { row -> row.scanFilter == filter },
            )
        }
        scanJob = scope.launch {
            try {
                val owns = owner::isCurrent
                collectNodeDiscoveryScan(
                    NodeDiscoveryScanInputs(
                        dependencies = dependencies, filter = filter, durationMs = scanDurationMs,
                        sessionChanges = sessionChanges, owns = owns,
                        preloadNames = { preloadNames(owns) },
                        armDeadline = { scanDeadlineMillis = nowEpochMillis() + scanDurationMs },
                        onResponse = { response ->
                            _state.appendNodeDiscoveryResult(
                                namesByKeyHex,
                                response,
                                filter,
                                dependencies.unknownNodeLabel(),
                                nowEpochSeconds(),
                            )
                        },
                        onFailure = { _state.update { it.copy(errorMessage = dependencies.scanFailedMessage()) } },
                    ),
                )
            } finally {
                if (owner.isCurrent()) {
                    scanDeadlineMillis = null
                    scanJob = null
                    _state.update {
                        it.copy(
                            isScanning = false,
                            hasScannedOnce = true,
                        )
                    }
                }
            }
        }
    }

    private inner class ScanOwner(private val generation: Long, private val radio: Uuid?) {
        fun isCurrent(): Boolean {
            val liveRadio = dependencies.radioId()
            // A reconnect temporarily has no container; terminal loss retires the generation explicitly.
            return !isClosed && generation == scanGeneration && (liveRadio == null || liveRadio == radio)
        }
    }

    fun reattachIfWaiting() {
        if (_state.value.isScanning) sessionChanges.update { it + 1L }
    }

    fun expireScanIfDeadlinePassed() {
        val deadline = scanDeadlineMillis ?: return
        if (_state.value.isScanning && nowEpochMillis() >= deadline) stopScan()
    }

    fun stopScan(clearOwnedState: Boolean = false) {
        scanGeneration += 1
        scanDeadlineMillis = null
        scanJob?.cancel()
        scanJob = null
        if (clearOwnedState) {
            addGeneration += 1
            addOwners.clear()
            addJobs.toList().forEach { it.cancel() }
            addJobs.clear()
            namesByKeyHex.clear()
            _state.update {
                NodeDiscoveryState(
                    filter = it.filter,
                    sortOrder = it.sortOrder,
                )
            }
            return
        }
        _state.update {
            if (it.isScanning) it.copy(isScanning = false, hasScannedOnce = true) else it
        }
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        stopScan()
        addJobs.toList().forEach { it.cancel() }
        addJobs.clear()
    }

    suspend fun addNode(result: NodeDiscoveryResult) {
        if (isClosed) return
        val radio = dependencies.radioId() ?: return
        val service = dependencies.contactService() ?: return
        val ticket = ++addGeneration
        val key = result.publicKeyHex
        addOwners[key] = ticket
        val owns = {
            !isClosed &&
                addOwners[key] == ticket &&
                dependencies.radioId() == radio &&
                dependencies.contactService() === service &&
                dependencies.isRadioConnected()
        }
        val addJob = currentCoroutineContext()[Job]
        if (addJob != null) addJobs += addJob
        try {
            performNodeDiscoveryAdd(
                dependencies,
                _state,
                namesByKeyHex,
                result,
                NodeDiscoveryAddOwner(service, radio, owns),
            )
        } finally {
            if (addJob != null) addJobs -= addJob
            if (addOwners[key] == ticket) {
                addOwners.remove(key)
                if (_state.value.addingPublicKeyHex == key) {
                    _state.update { it.copy(addingPublicKeyHex = null) }
                }
            }
        }
    }

    private suspend fun preloadNames(owns: () -> Boolean) {
        val radioID = dependencies.radioId() ?: return
        val baseline = namesByKeyHex.toMap()
        val baselineAdded = _state.value.addedPublicKeyHexes
        val names = mutableMapOf<String, String>()
        val added = mutableSetOf<String>()
        val directoryStore = dependencies.meshNodeDirectoryStore()
        if (directoryStore != null) {
            val directory = directoryStore.fetchMeshNodeDirectory(radioID)
            currentCoroutineContext().ensureActive()
            if (!owns()) return
            for (entry in directory.entries) {
                val hex = entry.publicKey.toUppercaseHex()
                storedDiscoveryName(entry.name)?.let { names[hex] = it }
                if (entry.source != MeshNodeSource.DISCOVERED_ONLY) added += hex
            }
        } else {
            val nodes = loadDiscoveredNodes(radioID) { id ->
                dependencies.discoveredNodeStore()?.list(id).orEmpty()
            }
            currentCoroutineContext().ensureActive()
            if (!owns()) return
            nodes.forEach { node ->
                storedDiscoveryName(node.name)?.let { names[node.publicKey.toUppercaseHex()] = it }
            }
            val contacts = loadContacts(dependencies.contactStore(), radioID)
            currentCoroutineContext().ensureActive()
            if (!owns()) return
            for (contact in contacts) {
                val hex = contact.publicKey.toUppercaseHex()
                storedDiscoveryName(contact.name)?.let { names[hex] = it }
                added += hex
            }
        }
        val localUpdates = namesByKeyHex.filter { (key, value) -> baseline[key] != value }
        namesByKeyHex.clear()
        namesByKeyHex.putAll(names)
        namesByKeyHex.putAll(localUpdates)
        _state.update { it.copy(addedPublicKeyHexes = added + (it.addedPublicKeyHexes - baselineAdded)) }
    }

    companion object {
        const val DEFAULT_SCAN_DURATION_MS = 15_000L

        const val ADDED_CONTACT_LAST_MODIFIED = 0L
        internal const val UNKNOWN_KEY_PREFIX_BYTES = 4

        fun tagToLittleEndianBytes(tag: Long): ByteArray = one.meshcore.tools.tagToLittleEndianBytes(tag)
    }
}

internal fun discoveryContactType(nodeType: Int): ContactType? = when (ContactNodeType.fromRaw(nodeType)) {
    ContactNodeType.Chat -> ContactType.CHAT
    ContactNodeType.Repeater -> ContactType.REPEATER
    ContactNodeType.Room -> ContactType.ROOM
    ContactNodeType.Sensor -> ContactType.SENSOR
    is ContactNodeType.Unknown -> null
}

internal data class NodeDiscoveryAddOwner(val service: ContactService, val radioID: Uuid, val owns: () -> Boolean)

enum class NodeDiscoveryFilter(val filterValue: Int) {
    REPEATERS(0x04),
    SENSORS(0x10),
}

enum class NodeDiscoverySortOrder {
    SNR,
    NAME,
}

@Immutable
data class NodeDiscoveryResult(
    val name: String,
    val publicKey: ByteArray,
    val nodeType: Int,
    val snr: Double,
    val snrIn: Double,
    val rssi: Int,
    val scanFilter: NodeDiscoveryFilter,
    val receivedAtEpochSeconds: Long,
) {
    val publicKeyHex: String get() = publicKey.toUppercaseHex()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NodeDiscoveryResult) return false
        return publicKey.contentEquals(other.publicKey) &&
            scanFilter == other.scanFilter &&
            name == other.name &&
            nodeType == other.nodeType &&
            snr == other.snr &&
            snrIn == other.snrIn &&
            rssi == other.rssi &&
            receivedAtEpochSeconds == other.receivedAtEpochSeconds
    }

    override fun hashCode(): Int {
        var result = publicKey.contentHashCode()
        result = 31 * result + scanFilter.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + nodeType
        result = 31 * result + snr.hashCode()
        result = 31 * result + snrIn.hashCode()
        result = 31 * result + rssi
        result = 31 * result + receivedAtEpochSeconds.hashCode()
        return result
    }
}

@Immutable
data class NodeDiscoveryState(
    val results: List<NodeDiscoveryResult> = emptyList(),
    val filter: NodeDiscoveryFilter = NodeDiscoveryFilter.REPEATERS,
    val sortOrder: NodeDiscoverySortOrder = NodeDiscoverySortOrder.SNR,
    val isScanning: Boolean = false,
    val hasScannedOnce: Boolean = false,
    val errorMessage: String? = null,
    val addError: one.meshcore.contact.AddContactError? = null,
    val addedPublicKeyHexes: Set<String> = emptySet(),
    val addingPublicKeyHex: String? = null,
) {
    val sortedResults: List<NodeDiscoveryResult>
        get() {
            val filtered = results.filter { it.scanFilter == filter }
            return when (sortOrder) {
                NodeDiscoverySortOrder.SNR -> filtered.sortedByDescending { it.snr }
                NodeDiscoverySortOrder.NAME -> filtered.sortedBy { it.name.lowercase() }
            }
        }

    fun isAdded(result: NodeDiscoveryResult): Boolean = result.publicKeyHex in addedPublicKeyHexes
}

internal data class NodeDiscoveryScanInputs(
    val dependencies: NodeDiscoveryViewModel.Dependencies,
    val filter: NodeDiscoveryFilter,
    val durationMs: Long,
    val sessionChanges: StateFlow<Long>,
    val owns: () -> Boolean,
    val preloadNames: suspend () -> Unit,
    val armDeadline: () -> Unit,
    val onResponse: (DiscoverResponse) -> Unit,
    val onFailure: () -> Unit,
)

internal suspend fun collectNodeDiscoveryScan(inputs: NodeDiscoveryScanInputs) {
    val caller = currentCoroutineContext()
    runReportingException(onFailure = { error ->
        caller.ensureActive()
        if (inputs.owns() && !isStoppedDiscoverySession(error)) inputs.onFailure()
    }) {
        inputs.preloadNames()
        caller.ensureActive()
        if (!inputs.owns()) return@runReportingException
        val tag = inputs.dependencies.sendDiscover(inputs.filter.filterValue, false)
        caller.ensureActive()
        if (!inputs.owns()) return@runReportingException
        val tagBytes = NodeDiscoveryViewModel.tagToLittleEndianBytes(tag)
        inputs.armDeadline()
        withTimeoutOrNull(inputs.durationMs) {
            collectDiscoveryResponses(inputs.sessionChanges, inputs.dependencies.events) { response ->
                if (inputs.owns() && response.tag.contentEquals(tagBytes)) {
                    inputs.onResponse(response)
                }
            }
        }
    }
}

internal suspend fun collectDiscoveryResponses(
    ownerChanges: StateFlow<Long>,
    events: () -> Flow<DiscoverResponse>?,
    onResponse: (DiscoverResponse) -> Unit,
) {
    ownerChanges.collectLatest {
        val owner = events() ?: return@collectLatest
        try {
            owner.collect { response ->
                currentCoroutineContext().ensureActive()
                if (events() === owner) onResponse(response)
            }
        } catch (error: MeshBridgeException) {
            if (!isStoppedDiscoverySession(error)) throw error
        }
    }
}

internal fun isStoppedDiscoverySession(error: Throwable): Boolean = error is MeshBridgeException &&
    error.code in
    setOf(BridgeErrorCode.NOT_CONNECTED, BridgeErrorCode.CONNECTION_LOST, BridgeErrorCode.SESSION_NOT_STARTED)

@OptIn(ExperimentalTime::class)
class NodeDiscoveryWorkspace(
    private val scope: CoroutineScope,
    private val dependencies: Dependencies,
    private val nowEpochMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val scanDurationMs: Long = NodeDiscoveryViewModel.DEFAULT_SCAN_DURATION_MS,
) : SessionToolWorkspace {
    data class Dependencies(
        val sendDiscover: suspend (Int, Boolean) -> Long,
        val events: () -> Flow<DiscoverResponse>?,
        val contactService: () -> ContactService?,
        val discoveredNodeStore: () -> DiscoveredNodeStore?,
        val radioId: () -> Uuid?,
        val isRadioConnected: () -> Boolean,
        val maxContacts: () -> Int?,
        val contactStore: () -> ContactStore? = { contactService()?.store },
        val meshNodeDirectoryStore: () -> RustMeshNodeDirectoryStore? = { null },
    )

    data class Messages(
        val notConnected: (NodeDiscoveryFilter) -> String,
        val scanFailed: String,
        val unknownNode: String,
        val contactError: (Throwable) -> String,
    )

    private var messages: Messages? = null
    private var model: NodeDiscoveryViewModel? = null

    fun bind(messages: Messages): NodeDiscoveryViewModel {
        this.messages = messages
        return model ?: NodeDiscoveryViewModel(
            dependencies = NodeDiscoveryViewModel.Dependencies(
                sendDiscover = dependencies.sendDiscover,
                events = dependencies.events,
                contactService = dependencies.contactService,
                discoveredNodeStore = dependencies.discoveredNodeStore,
                radioId = dependencies.radioId,
                isRadioConnected = dependencies.isRadioConnected,
                maxContacts = dependencies.maxContacts,
                notConnectedMessage = { requireNotNull(this.messages).notConnected(it) },
                scanFailedMessage = { requireNotNull(this.messages).scanFailed },
                unknownNodeLabel = { requireNotNull(this.messages).unknownNode },
                errorText = { requireNotNull(this.messages).contactError(it) },
                contactStore = dependencies.contactStore,
                meshNodeDirectoryStore = dependencies.meshNodeDirectoryStore,
            ),
            scanDurationMs = scanDurationMs,
            nowEpochSeconds = { nowEpochMillis() / MILLIS_PER_SECOND },
            nowEpochMillis = nowEpochMillis,
        ).also { model = it }
    }

    fun scan() {
        scope.launch { model?.scan(scope) }
    }
    fun stopScan() {
        scope.launch { model?.stopScan() }
    }
    fun addNode(result: NodeDiscoveryResult) {
        scope.launch { model?.addNode(result) }
    }
    fun reset() = reset { true }

    override fun reset(isCurrentOwner: () -> Boolean) {
        scope.launch { if (isCurrentOwner()) model?.stopScan(clearOwnedState = true) }
    }

    fun reattach() = reattach { true }

    override fun reattach(isCurrentOwner: () -> Boolean) {
        scope.launch { if (isCurrentOwner()) model?.reattachIfWaiting() }
    }

    override fun expireDeadline() {
        scope.launch { model?.expireScanIfDeadlinePassed() }
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
    }
}
