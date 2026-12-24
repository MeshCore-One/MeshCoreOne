package one.meshcore.pathedit

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.chat.pathdetail.PathEncoding
import one.meshcore.connection.ActiveSessionProvider
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactServiceError
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeStore
import one.meshcore.contact.contactType
import one.meshcore.contact.discoverPath
import one.meshcore.contact.ui.resolveContactServiceErrorText
import one.meshcore.di.AppLoggers
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.meshcore.MeshRequestPriority
import one.meshcore.meshcore.PathInfo
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.prefixBytes
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.settings.ActiveDeviceSettings
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.ui.localizedForAppLocale
import kotlin.math.min

class PathManagementViewModel(
    scope: CoroutineScope? = null,
    internal val recents: RecentHopsStore,
    val dependencies: Dependencies,
    val contactId: String? = null,
) : ViewModel(),
    AutoCloseable,
    HopPickerSource {
    @AssistedInject
    constructor(
        @Assisted contactId: String,
        appContext: Context,
        activeSession: ActiveSessionProvider,
        activePartition: ActivePartitionTracker,
        contactStore: ContactStore,
        activeDeviceSettings: ActiveDeviceSettings,
        discoveredNodeStore: DiscoveredNodeStore,
        recentHopsStore: RecentHopsStore,
        appLoggers: AppLoggers,
    ) : this(
        scope = null,
        recents = recentHopsStore,
        dependencies = Dependencies(
            contactService = { activeSession.services?.contactService },
            radioId = { activePartition.currentRadioId() },
            isRadioConnected = { activeSession.connectionState.value.isConnected },
            hashSize = { activeDeviceSettings.routingHopBytes() },
            discoveredNodes = { radioId ->
                discoveredNodeStore.list(radioId).map { it.toPathEditDiscoveredNode() }
            },
            errorText = { error -> resolveContactServiceErrorText(appContext.localizedForAppLocale(), error) },
            warning = appLoggers.connectionLogger::warning,
            contactStore = { contactStore },
        ),
        contactId = contactId,
    )

    val scope: CoroutineScope = scope ?: viewModelScope
    data class Dependencies(
        val contactService: () -> ContactService?,
        val radioId: () -> Uuid?,
        val isRadioConnected: () -> Boolean = { true },
        val hashSize: () -> Int? = { null },
        val discoveredNodes: suspend (Uuid) -> List<DiscoveredNode> = { emptyList() },
        val onContactNeedsRefresh: () -> Unit = {},
        val errorText: ((Throwable) -> String)? = null,
        val warning: (String) -> Unit = {},
        val contactStore: () -> ContactStore? = { contactService()?.store },
    )

    internal val editState = MutableStateFlow(PathEditState())
    private val scopeSupervisor = SupervisorJob()
    internal val workScope = CoroutineScope(this.scope.coroutineContext + scopeSupervisor)
    internal val parentCompletion = this.scope.coroutineContext[Job]?.invokeOnCompletion { scopeSupervisor.cancel() }
    override val state: StateFlow<PathEditState> = editState.asStateFlow()

    internal var discoveryJob: Job? = null
    internal var countdownJob: Job? = null
    internal var discoveryGeneration = 0L

    internal var discoveringContact: ContactDto? = null

    // Clamped to 1..3 so reserved mode 3 never trips encodePathLen.
    fun hashSize(): Int = (dependencies.hashSize() ?: DEFAULT_HASH_SIZE).coerceIn(MIN_HASH_SIZE, MAX_HASH_SIZE)

    fun maxHopCount(): Int = min(HOP_FIELD_CAP, PATH_BYTE_BUDGET / hashSize())

    override val hopLimit: Int? get() = maxHopCount()

    override fun appendHop(node: PickerNode) = insert(node.publicKey, node.resolvableName)

    override fun classifyCodes(input: String): List<HopCodeClassification> {
        val snapshot = editState.value
        val existing = snapshot.editablePath.map { it.hashBytes.toList() }.toSet()
        val remaining = (maxHopCount() - snapshot.editablePath.size).coerceAtLeast(0)
        return HopCodeParser.classify(input, hashSize(), existing, remaining) { hash ->
            HopResolution.resolvePublicKey(hash, snapshot.allContacts, snapshot.discoveredNodes)?.let { pk ->
                ResolvedNode(pk, HopResolution.resolveName(hash, snapshot.allContacts, snapshot.discoveredNodes))
            }
        }
    }

    override fun addCodes(input: String): CodeInputResult {
        if (!workScope.isActive) return CodeInputResult()
        val bucket = bucketHopCodes(classifyCodes(input))
        if (bucket.hops.isNotEmpty()) {
            editState.update { it.copy(editablePath = it.editablePath + bucket.hops) }
            workScope.launch { recordRecents(bucket.recordKeys) }
        }
        return bucket.result
    }

    override fun close() {
        if (!workScope.isActive) return
        cancelDiscovery()
        workScope.cancel()
        parentCompletion?.dispose()
    }

    override fun onCleared() {
        close()
        super.onCleared()
    }

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ManualViewModelAssistedFactory {
        fun create(@Assisted contactId: String): PathManagementViewModel
    }

    internal companion object {
        const val DIRECT_ROUTING_PATH_LENGTH = 0x00
        const val COUNTDOWN_TICK_MS = 5_000L
        const val MILLIS_PER_SECOND = 1_000.0
        const val DEFAULT_HASH_SIZE = 1
        const val MIN_HASH_SIZE = 1
        const val MAX_HASH_SIZE = 3
        const val HOP_FIELD_CAP = 63
        const val PATH_BYTE_BUDGET = 64
        const val DEFAULT_DISCOVERY_TIMEOUT_SECONDS = 15.0
    }
}

internal fun PathInfo.matches(publicKey: ByteArray): Boolean = publicKeyPrefix.isNotEmpty() &&
    publicKey.size >= publicKeyPrefix.size &&
    publicKey.copyOfRange(0, publicKeyPrefix.size).contentEquals(publicKeyPrefix)

internal fun PathInfo.outHopCount(): Int? = PathEncoding.decodePathLen(outPathLength)?.hopCount

const val PATH_MANAGEMENT_LOG_CATEGORY = "PathManagement"

@Suppress("LongMethod", "TooGenericExceptionCaught")
fun PathManagementViewModel.discoverPath(contact: ContactDto) {
    if (!workScope.isActive) return
    discoveryJob?.cancel()
    countdownJob?.cancel()
    discoveringContact = contact
    val generation = ++discoveryGeneration
    editState.update { it.copy(isDiscovering = true, discoveryResult = null, errorMessage = null) }
    discoveryJob = workScope.launch {
        val service = writeService()
        val radioID = dependencies.radioId()
        if (service == null || radioID == null) {
            if (discoveryGeneration == generation) {
                discoveringContact = null
                editState.update { it.copy(isDiscovering = false) }
            }
            return@launch
        }
        try {
            startCountdown(PathManagementViewModel.DEFAULT_DISCOVERY_TIMEOUT_SECONDS)
            val pathInfo = try {
                service.discoverPath(
                    radioID = radioID,
                    publicKey = contact.publicKey,
                    priority = MeshRequestPriority.INTERACTIVE,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ContactServiceError.SessionError) {
                val bridge = error.cause as? MeshBridgeException
                val result = if (bridge?.code == BridgeErrorCode.TIMEOUT || error.cause is RemoteNodeError.Timeout) {
                    PathDiscoveryResult.NoPathFound
                } else {
                    dependencies.errorText?.let { PathDiscoveryResult.Failed(it(error)) }
                        ?: PathDiscoveryResult.Failure(error)
                }
                editState.update { it.copy(discoveryResult = result, showDiscoveryResult = true) }
                return@launch
            } catch (error: Exception) {
                val result = dependencies.errorText?.let { PathDiscoveryResult.Failed(it(error)) }
                    ?: PathDiscoveryResult.Failure(error)
                editState.update { it.copy(discoveryResult = result, showDiscoveryResult = true) }
                return@launch
            }
            val hopCount = pathInfo.outHopCount()
            val result = if (hopCount != null) {
                PathDiscoveryResult.Success(hopCount)
            } else {
                PathDiscoveryResult.NoPathFound
            }
            editState.update { it.copy(discoveryResult = result, showDiscoveryResult = true) }
            dependencies.onContactNeedsRefresh()
        } finally {
            // A superseding discovery owns the countdown and the shared state; this pass leaves them alone.
            if (discoveryGeneration == generation) {
                countdownJob?.cancel()
                discoveringContact = null
                editState.update { it.copy(isDiscovering = false, discoverySecondsRemaining = null) }
            }
        }
    }
}

fun PathManagementViewModel.cancelDiscovery() {
    discoveryJob?.cancel()
    countdownJob?.cancel()
    discoveringContact = null
    editState.update { it.copy(isDiscovering = false, discoverySecondsRemaining = null) }
}

private fun PathManagementViewModel.startCountdown(timeoutSeconds: Double) {
    countdownJob?.cancel()
    editState.update { it.copy(discoverySecondsRemaining = timeoutSeconds.toInt()) }
    countdownJob = workScope.launch {
        var remainingMs = (timeoutSeconds * PathManagementViewModel.MILLIS_PER_SECOND).toLong()
        while (remainingMs > 0) {
            delay(PathManagementViewModel.COUNTDOWN_TICK_MS)
            remainingMs -= PathManagementViewModel.COUNTDOWN_TICK_MS
            editState.update {
                it.copy(
                    discoverySecondsRemaining = (remainingMs / PathManagementViewModel.MILLIS_PER_SECOND).toInt(),
                )
            }
        }
    }
}

fun PathManagementViewModel.clearError() = editState.update { it.copy(errorMessage = null) }

fun PathManagementViewModel.dismissDiscoveryResult() = editState.update { it.copy(showDiscoveryResult = false) }

suspend fun PathManagementViewModel.loadContacts(radioID: Uuid, forceReload: Boolean = false) {
    val store = dependencies.contactStore() ?: return
    loadRecentKeys(radioID)
    if (!forceReload && editState.value.allContacts.isNotEmpty()) return
    try {
        val contacts = store.fetchContacts(radioID)
        val discovered = dependencies.discoveredNodes(radioID)
        editState.update {
            it.copy(
                allContacts = contacts,
                availableRepeaters = contacts.filter { c -> c.contactType == ContactType.REPEATER },
                availableRooms = contacts.filter { c -> c.contactType == ContactType.ROOM },
                discoveredNodes = discovered,
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        editState.update {
            it.copy(
                allContacts = emptyList(),
                availableRepeaters = emptyList(),
                availableRooms = emptyList(),
                discoveredNodes = emptyList(),
            )
        }
    }
}

fun PathManagementViewModel.initializeEditablePath(contact: ContactDto) {
    val decoded = PathEncoding.decodePathLen(contact.outPathLength)
    val storedHashSize = (decoded?.hashSize ?: PathManagementViewModel.DEFAULT_HASH_SIZE)
        .coerceAtLeast(PathManagementViewModel.MIN_HASH_SIZE)
    val byteLength = decoded?.byteLength ?: 0
    val pathData = contact.outPath.copyOfRange(0, min(byteLength, contact.outPath.size))
    val target = hashSize()
    val snapshot = editState.value
    val hops = buildList {
        var offset = 0
        while (offset < pathData.size) {
            val end = min(offset + storedHashSize, pathData.size)
            val bytes = pathData.copyOfRange(offset, end)
            val hop = HopResolution.createPathHop(bytes, snapshot.allContacts, snapshot.discoveredNodes)
            add(PathEditLogic.normalizeHop(hop, target))
            offset += storedHashSize
        }
    }
    editState.update { it.copy(insertionIntent = null, editablePath = hops) }
}

fun PathManagementViewModel.insert(publicKey: ByteArray, resolvableName: String) {
    if (!workScope.isActive) return
    if (isPathFull()) return
    val hop = PathHop(publicKey.prefixBytes(hashSize()), publicKey, resolvableName)
    editState.update { it.copy(editablePath = it.editablePath + hop) }
    workScope.launch { recordRecents(listOf(publicKey)) }
}

fun PathManagementViewModel.removeRepeater(index: Int) = editState.update { state ->
    state.editablePath.removingAt(index)?.let { state.copy(editablePath = it) } ?: state
}

fun PathManagementViewModel.moveRepeater(from: Int, to: Int) = editState.update { state ->
    state.editablePath.moved(from, to)?.let { state.copy(editablePath = it) } ?: state
}

fun PathManagementViewModel.setInsertionIntent(intent: AddHopIntent?) =
    editState.update { it.copy(insertionIntent = intent) }

suspend fun PathManagementViewModel.loadRecentKeys(radioID: Uuid) {
    val loaded = recents.load(radioID)
    editState.update { it.copy(recentPublicKeys = loaded) }
}

internal suspend fun PathManagementViewModel.recordRecents(publicKeys: List<ByteArray>) {
    val radioID = dependencies.radioId() ?: return
    var current = editState.value.recentPublicKeys
    for (key in publicKeys) {
        current = recents.record(key, current, radioID)
    }
    editState.update { it.copy(recentPublicKeys = current) }
}
