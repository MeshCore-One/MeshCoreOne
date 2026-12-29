package one.meshcore.contact.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactListError
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactServiceError
import one.meshcore.contact.ContactServiceEvent
import one.meshcore.contact.NodeSegment
import one.meshcore.contact.removeContact
import one.meshcore.contact.removeLocalContact
import one.meshcore.contact.setContactFavorite
import one.meshcore.contact.setWatchlistMembership
import one.meshcore.contact.syncContactsForRefresh
import one.meshcore.contact.updateContactPreferences
import one.meshcore.model.Uuid
import one.meshcore.runExceptionFallback
import one.meshcore.runReportingException

suspend fun ContactListScreenViewModel.bindServiceEvents(service: ContactService? = contactServiceProvider()) {
    if (isClosed) return
    serviceEvents.bind(service) { event ->
        when (event) {
            is ContactServiceEvent.ContactAdvertisementApplied,
            is ContactServiceEvent.NodeDeleted,
            -> {
                val radioId = radioIdProvider() ?: return@bind
                reload(radioId)
            }
            else -> Unit
        }
    }
}

fun ContactListScreenViewModel.bindListInvalidations(invalidations: Flow<Unit>? = null) {
    val current = invalidations ?: listInvalidations
    if (isClosed || invalidationsFlow === current) return
    invalidationsJob?.cancel()
    invalidationsFlow = current
    invalidationsJob = scope.launch {
        current.collect {
            try {
                val radioId = radioIdProvider()
                if (radioId == null) {
                    clearLoadedList()
                } else {
                    reload(radioId)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
        }
    }
}

internal suspend fun ContactListScreenViewModel.loadCurrent() {
    val radioId = radioIdProvider() ?: run {
        observedRadioId = null
        clearLoadedList()
        return
    }
    observedRadioId = radioId
    reload(radioId)
}

internal fun ContactListScreenViewModel.clearLoadedList() {
    loadGeneration += 1
    mutableState.update {
        it.copy(
            contacts = emptyList(),
            inboundHopByKey = emptyMap(),
            pendingRemovalIds = emptySet(),
            deletingIds = emptySet(),
            isLoading = false,
            isSyncing = false,
            hasLoadedOnce = true,
        )
    }
}

suspend fun ContactListScreenViewModel.refresh() {
    if (!isReadyProvider()) {
        mutableState.update { it.copy(error = ContactListError.CannotRefresh) }
        return
    }
    syncContacts()
}

suspend fun ContactListScreenViewModel.syncContacts() {
    val service = contactServiceProvider() ?: return
    val radioId = radioIdProvider() ?: return
    if (mutableState.value.isSyncing) return
    mutableState.update { it.copy(isSyncing = true, error = null) }

    try {
        runReportingException(
            onFailure = { error ->
                mutableState.update { it.copy(error = toContactListError(error)) }
            },
        ) {
            service.syncContactsForRefresh()
            reload(radioId)
        }
    } finally {
        mutableState.update { it.copy(isSyncing = false) }
    }
}

internal suspend fun ContactListScreenViewModel.reload(radioID: Uuid) {
    val store = contactStoreProvider() ?: return
    val generation = ++loadGeneration
    mutableState.update { current ->
        if (generation != loadGeneration) {
            current
        } else {
            current.copy(isLoading = true, error = null)
        }
    }

    try {
        val loaded: List<ContactDto>? = runReportingException(
            onFailure = { error ->
                if (generation == loadGeneration) {
                    mutableState.update { it.copy(error = toContactListError(error)) }
                }
                null
            },
        ) {
            store.fetchContacts(radioID)
        }
        val isStale = { generation != loadGeneration || (observedRadioId != null && observedRadioId != radioID) }
        if (isStale()) return

        val hops = runExceptionFallback({ emptyMap() }) { inboundHops(radioID) }
        if (isStale()) return

        mutableState.update { current ->
            if (isStale()) return@update current
            val base = current.copy(inboundHopByKey = hops, hasLoadedOnce = true, isLoading = false)
            if (loaded == null) {
                base
            } else {
                val merged = admissions.merge(loaded, radioID)
                val autoFavorite = !current.hasLoadedOnce &&
                    !current.userSwitchedSegment &&
                    merged.any { it.isFavorite }
                base.copy(
                    contacts = merged,
                    pendingRemovalIds = current.pendingRemovalIds intersect merged.mapTo(mutableSetOf()) { it.id },
                    segment = if (autoFavorite) NodeSegment.FAVORITES else current.segment,
                )
            }
        }
    } finally {
        if (generation == loadGeneration) {
            mutableState.update { it.copy(isLoading = false) }
        }
    }
}

internal suspend fun ContactListScreenViewModel.applyObservedContacts(radioID: Uuid, loaded: List<ContactDto>) {
    if (radioIdProvider() != radioID) return
    val hops = runExceptionFallback({ emptyMap() }) { inboundHops(radioID) }
    if (radioIdProvider() != radioID) return
    mutableState.update { current ->
        val merged = admissions.merge(loaded, radioID)
        val autoFavorite = !current.hasLoadedOnce &&
            !current.userSwitchedSegment &&
            merged.any { it.isFavorite }
        current.copy(
            contacts = merged,
            inboundHopByKey = hops,
            pendingRemovalIds = current.pendingRemovalIds intersect merged.mapTo(mutableSetOf()) { it.id },
            segment = if (autoFavorite) NodeSegment.FAVORITES else current.segment,
            hasLoadedOnce = true,
            isLoading = false,
        )
    }
}

suspend fun ContactListScreenViewModel.toggleWatchlist(contact: ContactDto) {
    val adding = !contact.isMyNode
    if (adding && !isConnectedProvider()) return
    val service = contactServiceProvider()
    val store = contactStoreProvider()
    if (adding && service == null) return
    if (!adding && service == null && store == null) return
    runReportingException<Unit>(
        onFailure = { error ->
            mutableState.update { it.copy(error = toContactListError(error)) }
        },
    ) {
        if (service != null) {
            service.setWatchlistMembership(contact.id, contact.radioID, adding)
        } else {
            requireNotNull(store).removeFromWatchlist(contact.id, contact.radioID)
        }
        reload(contact.radioID)
    }
}

suspend fun ContactListScreenViewModel.toggleFavorite(contact: ContactDto) {
    if (!isConnectedProvider()) return
    val service = contactServiceProvider() ?: return
    mutableState.update { it.copy(togglingFavoriteId = contact.id) }
    try {
        runReportingException<Unit>(
            onFailure = { error ->
                mutableState.update { it.copy(error = toContactListError(error)) }
            },
        ) {
            service.setContactFavorite(contact.id, !contact.isFavorite)
            reload(contact.radioID)
        }
    } finally {
        mutableState.update { it.copy(togglingFavoriteId = null) }
    }
}

suspend fun ContactListScreenViewModel.toggleBlocked(contact: ContactDto) {
    if (contact.isVirtualLocalCli) return
    if (!isConnectedProvider()) return
    val service = contactServiceProvider() ?: return
    runReportingException<Unit>(
        onFailure = { error ->
            mutableState.update { it.copy(error = toContactListError(error)) }
        },
    ) {
        service.updateContactPreferences(contactID = contact.id, isBlocked = !contact.isBlocked)
        reload(contact.radioID)
    }
}

@Suppress("TooGenericExceptionCaught")
suspend fun ContactListScreenViewModel.deleteContact(contact: ContactDto) {
    if (contact.isVirtualLocalCli) return
    val service = liveServiceOrConnectToDelete() ?: return
    if (mutableState.value.isDeletePending(contact.id)) return
    mutableState.update { it.copy(deletingIds = it.deletingIds + contact.id) }

    try {
        try {
            val removed = withTimeoutOrNull(DELETE_TIMEOUT_MS) {
                service.removeContact(radioID = contact.radioID, publicKey = contact.publicKey)
                true
            } ?: false
            if (!removed) {
                mutableState.update { it.copy(error = ContactListError.RemoveTimedOut) }
                return
            }
            hideDeleted(service, contact)
        } catch (_: ContactServiceError.ContactNotFound) {
            removeOrphanedLocalContact(service, contact)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        mutableState.update { it.copy(error = toContactListError(error)) }
    } finally {
        mutableState.update { it.copy(deletingIds = it.deletingIds - contact.id) }
    }
}

private suspend fun ContactListScreenViewModel.removeOrphanedLocalContact(
    service: ContactService,
    contact: ContactDto,
) {
    runReportingException<Unit>(
        onFailure = { error ->
            mutableState.update { it.copy(error = toContactListError(error)) }
        },
    ) {
        service.removeLocalContact(contactID = contact.id, publicKey = contact.publicKey)
        hideDeleted(service, contact)
    }
}

// The mask insert and the array removal land in one state write so the row is never briefly visible
// as un-deletable before it is removed.
private suspend fun ContactListScreenViewModel.hideDeleted(service: ContactService, contact: ContactDto) {
    currentCoroutineContext().ensureActive()
    if (isClosed ||
        contactServiceProvider() !== service ||
        radioIdProvider() != contact.radioID
    ) {
        return
    }
    admissions.drop(contact.id)
    mutableState.update {
        it.copy(
            pendingRemovalIds = it.pendingRemovalIds + contact.id,
            contacts = it.contacts.filterNot { existing -> existing.id == contact.id },
        )
    }
    onContactRemoved(contact)
}

private fun ContactListScreenViewModel.liveServiceOrConnectToDelete(): ContactService? {
    val service = contactServiceProvider()
    if (service == null || !isConnectedProvider()) {
        mutableState.update { it.copy(error = ContactListError.ConnectToDelete) }
        return null
    }
    return service
}

fun ContactListScreenViewModel.admitIfAbsent(contact: ContactDto) {
    mutableState.update { current ->
        if (current.contacts.any { sameContact(it, contact) }) return@update current
        admissions.remember(contact)
        current.copy(
            contacts = current.contacts + contact,
            pendingRemovalIds = current.pendingRemovalIds - contact.id,
        )
    }
}

suspend fun admitSelectedContact(
    selectedId: String?,
    contacts: List<ContactDto>,
    lookup: suspend (Uuid) -> ContactDto?,
    admit: (ContactDto) -> Unit,
) {
    if (selectedId.isNullOrEmpty()) return
    val id = Uuid.normalized(selectedId)
    if (contacts.any { it.id == id }) return
    lookup(id)?.let(admit)
}

internal fun sameContact(existing: ContactDto, contact: ContactDto): Boolean = existing.id == contact.id ||
    (existing.radioID == contact.radioID && existing.publicKey.contentEquals(contact.publicKey))

private const val DELETE_TIMEOUT_MS = 7_000L
