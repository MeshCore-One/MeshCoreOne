package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import one.meshcore.backup.ContactDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.connection.RadioConnectionState
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toFfiRadioId
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.suspendRunCatching
import uniffi.mc1_app.PushEvent
import uniffi.mc1_app.WatchlistRefreshScope
import uniffi.mc1_app.WatchlistTargetOutcome
import uniffi.mc1_ffi.FfiSessionAction
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import uniffi.mc1_app.WatchlistPartialMissing as RustWatchlistPartialMissing
import uniffi.mc1_app.WatchlistPhase as RustWatchlistPhase
import uniffi.mc1_store.WatchlistFailureKind as RustWatchlistFailureKind

class WatchlistRefreshCoordinator(
    private val rustHostProvider: RustRuntimeHostProvider,
    private val fetchBatteries: suspend (List<ByteArray>) -> List<NodeStatusSnapshotDto>,
    private val nowEpochSeconds: () -> Double,
    private val radioId: () -> Uuid?,
    private val connectionState: () -> RadioConnectionState,
    private val onContactsChanged: () -> Unit = {},
    private val defaultScope: CoroutineScope? = null,
    private val fetchTelemetryBatteries: suspend (List<ByteArray>) -> List<NodeStatusSnapshotDto> = { emptyList() },
) {
    private val stateFlow = MutableStateFlow(WatchlistBoardState())
    val state: StateFlow<WatchlistBoardState> = stateFlow.asStateFlow()

    private val stateLock = ReentrantLock()
    private var board = WatchlistBoardState()
    private var loadedRadioId: Uuid? = null
    private var loadGeneration: Long = 0L
    private var observerGeneration: Long = 0L
    private var trackedContacts: List<ContactDto> = emptyList()
    private var observerJob: Job? = null

    val isRefreshing: Boolean get() = stateLock.withLock { board.refreshing }

    fun refresh(contacts: List<ContactDto>, refreshScope: WatchlistScope = WatchlistScope.ALL) {
        val scope = defaultScope ?: return
        refresh(scope, contacts, refreshScope)
    }

    fun refreshContact(contact: ContactDto) {
        val scope = defaultScope ?: return
        scope.launch {
            startRefresh(listOf(contact), WatchlistRefreshScope.Contacts(listOf(contact.id.toFfiBytes())))
        }
    }

    fun clearFailureAndRefresh(contact: ContactDto) {
        val scope = defaultScope ?: return
        scope.launch {
            clearFailure(contact)
            startRefresh(listOf(contact), WatchlistRefreshScope.Contacts(listOf(contact.id.toFfiBytes())))
        }
    }

    fun refresh(scope: CoroutineScope, contacts: List<ContactDto>, refreshScope: WatchlistScope = WatchlistScope.ALL) {
        scope.launch {
            startRefresh(contacts, refreshScope.toFfi())
        }
    }

    fun cancelRefresh() {
        val scope = defaultScope ?: return
        scope.launch {
            suspendRunCatching {
                rustHostProvider.awaitHost().dispatch(FfiSessionAction.CancelWatchlistRefresh)
            }
        }
    }

    fun shutdown() {
        val jobToCancel = stateLock.withLock {
            loadedRadioId = null
            loadGeneration += 1L
            observerGeneration += 1L
            trackedContacts = emptyList()
            publishLocked(WatchlistBoardState())
            observerJob.also { observerJob = null }
        }
        jobToCancel?.cancel()
    }

    suspend fun onConnectionState(state: RadioConnectionState) {
        val radio = radioId()
        if (radio != null && stateLock.withLock { radio != loadedRadioId }) {
            syncFailures(radio)
        }
        if (!state.isConnected) {
            stateLock.withLock {
                if (board.refreshing) {
                    publishLocked(
                        board.copy(
                            refreshing = false,
                            activeContactId = null,
                            activePhase = null,
                            progress = null,
                        ),
                    )
                }
            }
        }
    }

    suspend fun clearFailure(contact: ContactDto) {
        stateLock.withLock {
            if (loadedRadioId == contact.radioID && board.failures.containsKey(contact.id)) {
                publishLocked(board.copy(failures = board.failures - contact.id))
            }
        }
        suspendRunCatching {
            rustHostProvider.awaitHost().dispatch(
                FfiSessionAction.ClearWatchlistFailure(
                    radioId = contact.radioID.toFfiRadioId(),
                    contactId = contact.id.toFfiBytes(),
                ),
            )
        }
    }

    fun clearPartialWarning(contactId: Uuid, missing: WatchlistPartialMissing, radioID: Uuid) = stateLock.withLock {
        if (loadedRadioId != radioID || board.partialWarnings[contactId]?.missing != missing) return@withLock
        publishLocked(board.copy(partialWarnings = board.partialWarnings - contactId))
    }

    suspend fun loadReadings(contacts: List<ContactDto>, radioID: Uuid) {
        ensureObserving()
        val generation = beginLoadReadings(contacts, radioID)
        val fetched = fetchLoadedInputs(contacts)
        if (stateLock.withLock { loadGeneration != generation || loadedRadioId != radioID }) return
        val latestFailures = fetchFailures(radioID)
        val updated = computeLoadedReadings(contacts, fetched)
        stateLock.withLock {
            if (loadGeneration == generation && loadedRadioId == radioID) {
                publishLocked(
                    board.copy(
                        failures = latestFailures,
                        partialWarnings = updated.warnings,
                        batteryReadings = updated.batteries,
                    ),
                )
            }
        }
    }

    private fun beginLoadReadings(contacts: List<ContactDto>, radioID: Uuid): Long = stateLock.withLock {
        loadGeneration += 1L
        val currentGeneration = loadGeneration
        val radioChanged = loadedRadioId != radioID
        loadedRadioId = radioID
        trackedContacts = contacts
        if (radioChanged) {
            publishLocked(board.copy(partialWarnings = emptyMap(), batteryReadings = emptyMap()))
        }
        currentGeneration
    }

    private suspend fun fetchLoadedInputs(contacts: List<ContactDto>): LoadedReadingInputs {
        val repeaterKeys = contacts.filter { it.typeRawValue == ContactType.REPEATER.raw }.map { it.publicKey }
        val companionKeys = contacts.filter { it.typeRawValue == ContactType.CHAT.raw }.map { it.publicKey }
        val snapshots = safeFetch(repeaterKeys, fetchBatteries)
        val telemetrySnapshots = safeFetch(companionKeys, fetchTelemetryBatteries)
        return LoadedReadingInputs(snapshots, telemetrySnapshots)
    }

    private suspend fun safeFetch(
        keys: List<ByteArray>,
        loader: suspend (List<ByteArray>) -> List<NodeStatusSnapshotDto>,
    ): List<NodeStatusSnapshotDto> {
        if (keys.isEmpty()) return emptyList()
        return runCatching { loader(keys) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(emptyList())
    }

    private fun computeLoadedReadings(contacts: List<ContactDto>, fetched: LoadedReadingInputs): LoadedReadings {
        val (batteries, warnings) = stateLock.withLock {
            board.batteryReadings.toMutableMap() to board.partialWarnings.toMutableMap()
        }
        for (contact in contacts) {
            val reading = readingFor(contact, fetched.snapshots, fetched.telemetrySnapshots)
            if (reading != null) batteries[contact.id] = reading else batteries.remove(contact.id)
            clearBatteryWarningIfRecovered(warnings, contact.id, reading)
        }
        return LoadedReadings(warnings.toMap(), batteries.toMap())
    }

    private fun clearBatteryWarningIfRecovered(
        warnings: MutableMap<Uuid, WatchlistPartialWarning>,
        contactId: Uuid,
        reading: WatchlistBatteryReading?,
    ) {
        val warning = warnings[contactId] ?: return
        if (warning.missing == WatchlistPartialMissing.BATTERY &&
            reading != null &&
            reading.savedAtEpochSeconds > warning.failedAtEpochSeconds
        ) {
            warnings.remove(contactId)
        }
    }

    private class LoadedReadingInputs(
        val snapshots: List<NodeStatusSnapshotDto>,
        val telemetrySnapshots: List<NodeStatusSnapshotDto>,
    )

    private class LoadedReadings(
        val warnings: Map<Uuid, WatchlistPartialWarning>,
        val batteries: Map<Uuid, WatchlistBatteryReading>,
    )

    private suspend fun startRefresh(contacts: List<ContactDto>, scope: WatchlistRefreshScope) {
        if (!connectionState().isReady) return
        val radio = radioId() ?: return
        if (stateLock.withLock { board.refreshing }) return
        ensureObserving()
        stateLock.withLock {
            if (contacts.isNotEmpty() && (trackedContacts.isEmpty() || loadedRadioId != radio)) {
                trackedContacts = contacts
            }
        }
        syncFailures(radio)
        val host = rustHostProvider.awaitHost()
        suspendRunCatching {
            host.dispatch(FfiSessionAction.StartWatchlistRefresh(scope))
        }
    }

    private suspend fun ensureObserving() {
        val scope = defaultScope ?: return
        val gen = stateLock.withLock {
            if (observerJob?.isActive == true) return
            observerGeneration
        }
        val host = rustHostProvider.awaitHost()
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            host.events.collect { event ->
                handleWatchlistEvent(event)
            }
        }
        val keep = stateLock.withLock {
            if (observerGeneration != gen || observerJob?.isActive == true) {
                false
            } else {
                observerJob = job
                true
            }
        }
        if (!keep) job.cancel()
    }

    private suspend fun handleWatchlistEvent(event: PushEvent) {
        when (event) {
            is PushEvent.WatchlistRefreshStarted -> {
                val eventRadio = event.radioId.toMc1Uuid()
                stateLock.withLock {
                    if (loadedRadioId != null && loadedRadioId != eventRadio) return@withLock
                    loadedRadioId = eventRadio
                    publishLocked(
                        board.copy(
                            refreshing = true,
                            activeContactId = null,
                            activePhase = null,
                            progress = WatchlistProgress(0, event.total.toInt()),
                        ),
                    )
                }
            }
            is PushEvent.WatchlistPhaseChanged -> {
                val eventRadio = event.radioId.toMc1Uuid()
                val contactId = event.contactId.toMc1Uuid()
                val phase = event.phase.toDomain()
                stateLock.withLock {
                    if (loadedRadioId != null && loadedRadioId != eventRadio) return@withLock
                    loadedRadioId = eventRadio
                    publishLocked(
                        board.copy(
                            refreshing = true,
                            activeContactId = contactId,
                            activePhase = phase,
                        ),
                    )
                }
            }
            is PushEvent.WatchlistTargetCompleted -> handleTargetCompleted(event)
            is PushEvent.WatchlistFailuresUpdated -> handleFailuresUpdated(event)
            is PushEvent.WatchlistRefreshFinished -> handleRefreshFinished(event)
            else -> Unit
        }
    }

    private suspend fun handleTargetCompleted(event: PushEvent.WatchlistTargetCompleted) {
        val eventRadio = event.radioId.toMc1Uuid()
        val contactId = event.contactId.toMc1Uuid()
        val now = nowEpochSeconds()
        stateLock.withLock {
            if (loadedRadioId != null && loadedRadioId != eventRadio) return@withLock
            loadedRadioId = eventRadio
            val nextWarnings = when (val outcome = event.outcome) {
                is WatchlistTargetOutcome.Partial -> when (outcome.v1) {
                    RustWatchlistPartialMissing.BATTERY ->
                        board.partialWarnings + (
                            contactId to WatchlistPartialWarning(WatchlistPartialMissing.BATTERY, now)
                            )
                    RustWatchlistPartialMissing.FIRMWARE ->
                        board.partialWarnings + (
                            contactId to WatchlistPartialWarning(WatchlistPartialMissing.FIRMWARE, now)
                            )
                }
                WatchlistTargetOutcome.Succeeded,
                is WatchlistTargetOutcome.Failed,
                -> board.partialWarnings - contactId
                WatchlistTargetOutcome.Cancelled -> board.partialWarnings
            }
            publishLocked(
                board.copy(
                    activeContactId = if (board.activeContactId == contactId) null else board.activeContactId,
                    activePhase = if (board.activeContactId == contactId) null else board.activePhase,
                    progress = WatchlistProgress(event.completed.toInt(), event.total.toInt()),
                    partialWarnings = nextWarnings,
                ),
            )
        }
        reloadTrackedBatteries(eventRadio, onlyContactId = contactId)
        onContactsChanged()
    }

    private fun handleFailuresUpdated(event: PushEvent.WatchlistFailuresUpdated) {
        val eventRadio = event.radioId.toMc1Uuid()
        val updated = event.failures.associate { entry ->
            entry.contactId.toMc1Uuid() to WatchlistFailure(
                kind = entry.kind.toDomain(),
                failedAtEpochSeconds = entry.failedAtUnix.toDouble(),
            )
        }
        stateLock.withLock {
            if (loadedRadioId == null || loadedRadioId == eventRadio) {
                loadedRadioId = eventRadio
                publishLocked(board.copy(failures = updated))
            }
        }
    }

    private fun handleRefreshFinished(event: PushEvent.WatchlistRefreshFinished) {
        val eventRadio = event.radioId.toMc1Uuid()
        stateLock.withLock {
            if (loadedRadioId != null && loadedRadioId != eventRadio) return
            publishLocked(
                board.copy(
                    refreshing = false,
                    activeContactId = null,
                    activePhase = null,
                    progress = null,
                ),
            )
        }
    }

    private suspend fun reloadTrackedBatteries(radioID: Uuid, onlyContactId: Uuid? = null) {
        val contacts = stateLock.withLock {
            if (loadedRadioId != radioID) return
            trackedContacts.filter { it.radioID == radioID && (onlyContactId == null || it.id == onlyContactId) }
        }
        if (contacts.isEmpty()) return
        val fetched = fetchLoadedInputs(contacts)
        stateLock.withLock {
            if (loadedRadioId != radioID) return@withLock
            val updated = board.batteryReadings.toMutableMap()
            val warnings = board.partialWarnings.toMutableMap()
            for (contact in contacts) {
                val reading = readingFor(contact, fetched.snapshots, fetched.telemetrySnapshots)
                if (reading != null) updated[contact.id] = reading else updated.remove(contact.id)
                clearBatteryWarningIfRecovered(warnings, contact.id, reading)
            }
            publishLocked(board.copy(batteryReadings = updated.toMap(), partialWarnings = warnings.toMap()))
        }
    }

    private fun readingFor(
        contact: ContactDto,
        snapshots: List<NodeStatusSnapshotDto>,
        telemetrySnapshots: List<NodeStatusSnapshotDto>,
    ): WatchlistBatteryReading? = when (contact.typeRawValue) {
        ContactType.REPEATER.raw ->
            snapshots.firstOrNull { it.nodePublicKey.contentEquals(contact.publicKey) }?.toWatchlistBattery()
        ContactType.CHAT.raw ->
            telemetrySnapshots
                .firstOrNull { it.nodePublicKey.contentEquals(contact.publicKey) }
                ?.toWatchlistTelemetryBattery()
        else -> null
    }

    private suspend fun syncFailures(radioID: Uuid) {
        val radioChanged = stateLock.withLock {
            val changed = loadedRadioId != radioID
            loadedRadioId = radioID
            changed
        }
        val persisted = fetchFailures(radioID)
        stateLock.withLock {
            if (loadedRadioId == radioID) {
                publishLocked(
                    board.copy(
                        partialWarnings = if (radioChanged) emptyMap() else board.partialWarnings,
                        batteryReadings = if (radioChanged) emptyMap() else board.batteryReadings,
                        failures = persisted,
                    ),
                )
            }
        }
    }

    private suspend fun fetchFailures(radioID: Uuid): Map<Uuid, WatchlistFailure> = suspendRunCatching {
        rustHostProvider.awaitHost().fetchWatchlistFailures(radioID.toFfiRadioId()).associate { entry ->
            entry.contactId.toMc1Uuid() to WatchlistFailure(
                kind = entry.kind.toDomain(),
                failedAtEpochSeconds = entry.failedAtUnix.toDouble(),
            )
        }
    }.getOrDefault(emptyMap())

    private fun publishLocked(next: WatchlistBoardState) {
        board = next
        stateFlow.value = next
    }
}

private fun WatchlistScope.toFfi(): WatchlistRefreshScope = when (this) {
    WatchlistScope.ALL -> WatchlistRefreshScope.All
    WatchlistScope.SKIPPING_FAILED -> WatchlistRefreshScope.SkippingFailed
    WatchlistScope.FAILED_ONLY -> WatchlistRefreshScope.FailedOnly
}

private fun RustWatchlistFailureKind.toDomain(): WatchlistFailureKind = when (this) {
    RustWatchlistFailureKind.NO_REPLY -> WatchlistFailureKind.NO_REPLY
    RustWatchlistFailureKind.DEVICE_LOCKED -> WatchlistFailureKind.DEVICE_LOCKED
    RustWatchlistFailureKind.OTHER -> WatchlistFailureKind.OTHER
}

private fun RustWatchlistPhase.toDomain(): WatchlistPhase = when (this) {
    RustWatchlistPhase.CHECKING_STATUS -> WatchlistPhase.CHECKING_STATUS
    RustWatchlistPhase.LOGGING_IN_DIRECT -> WatchlistPhase.LOGGING_IN_DIRECT
    RustWatchlistPhase.FETCHING_STATUS -> WatchlistPhase.FETCHING_STATUS
    RustWatchlistPhase.FETCHING_FIRMWARE -> WatchlistPhase.FETCHING_FIRMWARE
    RustWatchlistPhase.FETCHING_TELEMETRY -> WatchlistPhase.FETCHING_TELEMETRY
}
