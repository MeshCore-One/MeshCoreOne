package one.meshcore.contact

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.meshcore.backup.ContactDto
import one.meshcore.model.Uuid
import one.meshcore.suspendRunCatchingException

class ContactCleanupCoordinator(
    private val contactStore: ContactStore,
    private val channelMessageDeleter: ChannelMessageDeleting,
    private val syncCoordinator: ContactSyncCoordinator?,
    private val notifications: ContactNotificationCleanup? = null,
    private val remoteNodes: RemoteNodeSessionCleanup? = null,
) : ContactCleanupHandling {
    override suspend fun handleCleanup(contactID: Uuid, reason: ContactCleanupReason, publicKey: ByteArray) {
        if (reason == ContactCleanupReason.BLOCKED || reason == ContactCleanupReason.UNBLOCKED) {
            contactStore.fetchContact(contactID)?.let { contact ->
                if (reason == ContactCleanupReason.BLOCKED) {
                    channelMessageDeleter.deleteChannelMessages(senderName = contact.name, radioID = contact.radioID)
                }
                syncCoordinator?.notifyConversationsChanged()
            }
        }

        if (reason == ContactCleanupReason.BLOCKED ||
            reason == ContactCleanupReason.DELETED ||
            reason == ContactCleanupReason.CLEARED
        ) {
            notifications?.removeDeliveredNotifications(contactID)
        }
        if (reason == ContactCleanupReason.DELETED || reason == ContactCleanupReason.CLEARED) {
            val roomSessionId = remoteNodes?.findSessionId(publicKey)
            if (roomSessionId != null) {
                notifications?.removeDeliveredRoomNotifications(roomSessionId)
                if (reason == ContactCleanupReason.DELETED) {
                    notifications?.removeRoomShortcut(roomSessionId)
                }
            }
        }
        if (reason == ContactCleanupReason.BLOCKED || reason == ContactCleanupReason.DELETED) {
            notifications?.removeContactShortcut(contactID)
        }

        notifications?.updateBadgeCount()

        if (reason == ContactCleanupReason.DELETED) {
            remoteNodes?.removeSession(publicKey)
            syncCoordinator?.notifyConversationsChanged()
        }
    }
}

enum class ContactCleanupReason {
    DELETED,
    BLOCKED,
    UNBLOCKED,

    CLEARED,
}

fun interface ContactCleanupHandling {
    suspend fun handleCleanup(contactID: Uuid, reason: ContactCleanupReason, publicKey: ByteArray)
}

const val STALE_CLEANUP_COOLDOWN_SECONDS: Long = 3L * 3600L
const val STALE_CLEANUP_RETRY_COOLDOWN_SECONDS: Long = 15L * 60L

private const val SECONDS_PER_DAY: Long = 86_400L

fun shouldShowStaleCleanupLastRun(thresholdDays: Int, lastRunSeconds: Long): Boolean =
    thresholdDays > 0 && lastRunSeconds > 0

data class StaleNodeRemovalResult(
    val removed: Int,
    val total: Int,
    val finished: Boolean = true,
    val deferredCount: Int = 0,
)

suspend fun staleNodeRemovalForConnection(
    radioID: Uuid?,
    service: ContactService?,
    stillCurrent: suspend () -> Boolean,
    remove: suspend (Uuid, ContactService) -> StaleNodeRemovalResult,
): StaleNodeRemovalResult {
    if (radioID == null || service == null || !stillCurrent()) {
        return StaleNodeRemovalResult(removed = 0, total = 0, finished = false)
    }
    val result = remove(radioID, service)
    return if (stillCurrent()) result else result.copy(finished = false)
}

fun interface StaleNodeRemoving {
    suspend fun removeStaleNodes(olderThanDays: Int): StaleNodeRemovalResult
}

interface StaleNodeCleanupPreferences {
    suspend fun thresholdDays(): Int

    suspend fun lastRunSeconds(): Long

    suspend fun setLastRunSeconds(seconds: Long)
}

sealed interface StaleNodeCleanupOutcome {
    data object Disabled : StaleNodeCleanupOutcome

    data object CooldownActive : StaleNodeCleanupOutcome

    data class Ran(val result: StaleNodeRemovalResult) : StaleNodeCleanupOutcome

    data class Failed(val error: Throwable) : StaleNodeCleanupOutcome

    data object Interrupted : StaleNodeCleanupOutcome

    data object NotInForeground : StaleNodeCleanupOutcome
}

class StaleNodeCleanupScheduler(
    private val preferences: StaleNodeCleanupPreferences,
    private val remover: StaleNodeRemoving,
    private val nowSeconds: () -> Long,
    private val isAppForeground: () -> Boolean = { true },
    private val radioId: () -> Uuid? = { null },
    private val shouldSuppressBackoff: () -> Boolean = { false },
) {
    private val mutex = Mutex()
    private val retryBackoffUntil = mutableMapOf<Uuid, Long>()

    suspend fun performCleanup(force: Boolean = false): StaleNodeCleanupOutcome = mutex.withLock {
        val threshold = preferences.thresholdDays()
        val currentRadio = radioId()
        cleanupBlock(threshold, force, currentRadio) ?: runRemoval(threshold, requireNotNull(currentRadio))
    }

    private suspend fun cleanupBlock(threshold: Int, force: Boolean, currentRadio: Uuid?): StaleNodeCleanupOutcome? =
        when {
            threshold <= 0 -> StaleNodeCleanupOutcome.Disabled
            !isAppForeground() -> StaleNodeCleanupOutcome.NotInForeground
            currentRadio == null -> StaleNodeCleanupOutcome.Interrupted
            cooldownBlocks(force, currentRadio) -> StaleNodeCleanupOutcome.CooldownActive
            else -> null
        }

    private suspend fun cooldownBlocks(force: Boolean, currentRadio: Uuid): Boolean {
        if (force) {
            retryBackoffUntil.remove(currentRadio)
            return false
        }
        val retryUntil = retryBackoffUntil[currentRadio]
        if (retryUntil != null && nowSeconds() < retryUntil) {
            return true
        }
        val lastRun = preferences.lastRunSeconds()
        return lastRun > 0 && nowSeconds() - lastRun < STALE_CLEANUP_COOLDOWN_SECONDS
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runRemoval(threshold: Int, currentRadio: Uuid): StaleNodeCleanupOutcome = try {
        val result = remover.removeStaleNodes(threshold)
        val now = nowSeconds()
        if (!result.finished) {
            if (!shouldSuppressBackoff()) {
                retryBackoffUntil[currentRadio] = now + STALE_CLEANUP_RETRY_COOLDOWN_SECONDS
            }
            StaleNodeCleanupOutcome.Interrupted
        } else if (result.deferredCount > 0) {
            if (isAppForeground()) {
                retryBackoffUntil[currentRadio] = now + STALE_CLEANUP_RETRY_COOLDOWN_SECONDS
            }
            StaleNodeCleanupOutcome.Ran(result)
        } else {
            preferences.setLastRunSeconds(now)
            retryBackoffUntil.remove(currentRadio)
            StaleNodeCleanupOutcome.Ran(result)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (!shouldSuppressBackoff()) {
            retryBackoffUntil[currentRadio] = nowSeconds() + STALE_CLEANUP_RETRY_COOLDOWN_SECONDS
        }
        StaleNodeCleanupOutcome.Failed(error)
    }
}

class ContactStaleNodeRemover(
    private val radioID: Uuid,
    private val contactStore: ContactStore,
    private val contactService: ContactService,
    private val nowSeconds: () -> Long,
    private val stillCurrent: suspend () -> Boolean = { true },
    private val maxBatchSize: () -> Int? = { null },
    private val shouldContinue: suspend () -> Boolean = { true },
) : StaleNodeRemoving {
    override suspend fun removeStaleNodes(olderThanDays: Int): StaleNodeRemovalResult {
        if (!stillCurrent()) return StaleNodeRemovalResult(removed = 0, total = 0, finished = false)
        val cutoff = nowSeconds() - olderThanDays.toLong() * SECONDS_PER_DAY
        val targets = contactStore.fetchContacts(radioID).filter { it.matchesStaleNodePrune(cutoff) }
        return removeTargets(
            targets = targets,
            sortOldestFirst = true,
            maxBatchSize = maxBatchSize(),
        ) { it.matchesStaleNodePrune(cutoff) }
    }

    suspend fun removeAllNonFavorites(): StaleNodeRemovalResult {
        if (!stillCurrent()) return StaleNodeRemovalResult(removed = 0, total = 0, finished = false)
        val targets = contactStore.fetchContacts(radioID).filter { !it.isFavorite && !it.isVirtualLocalCli }
        return removeTargets(
            targets = targets,
            sortOldestFirst = false,
            maxBatchSize = null,
        ) { !it.isFavorite && !it.isVirtualLocalCli }
    }

    suspend fun unfavoritedCount(): Int =
        contactStore.fetchContacts(radioID).count { !it.isFavorite && !it.isVirtualLocalCli }

    private suspend fun removeTargets(
        targets: List<ContactDto>,
        sortOldestFirst: Boolean,
        maxBatchSize: Int?,
        stillMatches: (ContactDto) -> Boolean,
    ): StaleNodeRemovalResult {
        val eligible = contactService.excludingProtectedVContact(radioID, targets)
        val ordered = if (sortOldestFirst) {
            eligible.sortedWith(compareBy<ContactDto>({ it.recencyTimestamp }, { it.id.value }))
        } else {
            eligible
        }
        val batchTargets = maxBatchSize?.let { limit -> ordered.take(limit.coerceAtLeast(0)) } ?: ordered
        val initialDeferredCount = ordered.size - batchTargets.size
        if (batchTargets.isEmpty()) {
            return StaleNodeRemovalResult(removed = 0, total = 0, deferredCount = initialDeferredCount)
        }
        contactService.beginBulkContactMutation()
        var didMutateRadio = false
        return try {
            val outcome = removeEligible(batchTargets, initialDeferredCount, stillMatches)
            didMutateRadio = outcome.didMutateRadio
            outcome.result
        } catch (cancelled: CancellationException) {
            didMutateRadio = true
            throw cancelled
        } finally {
            withContext(NonCancellable) {
                contactService.endBulkContactMutation(didMutateRadio)
            }
        }
    }

    private suspend fun removeEligible(
        eligible: List<ContactDto>,
        initialDeferredCount: Int,
        stillMatches: (ContactDto) -> Boolean,
    ): RemovalLoopOutcome {
        var removed = 0
        var total = eligible.size
        var deferredCount = initialDeferredCount
        var finished = true
        var stoppedOnError = false
        var didMutateRadio = false
        var index = 0
        while (index < eligible.size && finished && !stoppedOnError) {
            if (!shouldContinue()) {
                val remaining = eligible.size - index
                total -= remaining
                deferredCount += remaining
                break
            }
            when (nextEligibleStep(eligible[index], stillMatches)) {
                EligibleStep.Removed -> {
                    removed++
                    didMutateRadio = true
                }
                EligibleStep.DroppedFromTotal -> total -= 1
                EligibleStep.DeleteSkipped -> Unit
                EligibleStep.ConnectionStopped -> finished = false
                EligibleStep.ErrorStopped -> {
                    stoppedOnError = true
                    didMutateRadio = true
                }
            }
            index += 1
        }
        val result = if (stoppedOnError) {
            StaleNodeRemovalResult(removed, total, finished = false, deferredCount = deferredCount)
        } else {
            StaleNodeRemovalResult(removed, total, finished = finished, deferredCount = deferredCount)
        }
        return RemovalLoopOutcome(result = result, didMutateRadio = didMutateRadio)
    }

    private data class RemovalLoopOutcome(val result: StaleNodeRemovalResult, val didMutateRadio: Boolean)

    private suspend fun nextEligibleStep(target: ContactDto, stillMatches: (ContactDto) -> Boolean): EligibleStep {
        val before = stillCurrent()
        val current = if (before) contactStore.fetchContact(target.id) else null
        val matches = before && current != null && stillMatches(current)
        val beforeDelete = matches && stillCurrent()
        return when {
            !before -> EligibleStep.ConnectionStopped
            !matches -> EligibleStep.DroppedFromTotal
            !beforeDelete -> EligibleStep.ConnectionStopped
            else -> when (deleteStaleContact(requireNotNull(current))) {
                StaleDelete.Removed -> EligibleStep.Removed
                StaleDelete.Skipped -> EligibleStep.DeleteSkipped
                StaleDelete.Stopped -> EligibleStep.ErrorStopped
            }
        }
    }

    private suspend fun deleteStaleContact(target: ContactDto): StaleDelete = try {
        contactService.removeContact(radioID = radioID, publicKey = target.publicKey)
        StaleDelete.Removed
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: ContactServiceError.ContactNotFound) {
        if (removeLocally(target)) StaleDelete.Removed else StaleDelete.Skipped
    } catch (_: Exception) {
        StaleDelete.Stopped
    }

    private suspend fun removeLocally(target: ContactDto): Boolean = suspendRunCatchingException {
        contactService.removeLocalContact(contactID = target.id, publicKey = target.publicKey)
        true
    }.getOrDefault(false)

    private sealed interface StaleDelete {
        data object Removed : StaleDelete
        data object Skipped : StaleDelete
        data object Stopped : StaleDelete
    }

    private sealed interface EligibleStep {
        data object Removed : EligibleStep
        data object DroppedFromTotal : EligibleStep
        data object DeleteSkipped : EligibleStep
        data object ConnectionStopped : EligibleStep
        data object ErrorStopped : EligibleStep
    }
}

@Inject
@SingleIn(AppScope::class)
class PrefsStaleNodeCleanupPreferences(private val preferences: one.meshcore.prefs.PreferencesStore) :
    StaleNodeCleanupPreferences {
    val thresholdDaysFlow: Flow<Int> =
        preferences
            .observeInt(one.meshcore.prefs.PersistenceKeys.AUTO_DELETE_STALE_NODES_DAYS)
            .map { it ?: 0 }

    val lastRunSecondsFlow: Flow<Long> =
        preferences
            .observeDouble(one.meshcore.prefs.PersistenceKeys.LAST_STALE_CLEANUP_DATE)
            .map { it?.toLong() ?: 0L }

    override suspend fun thresholdDays(): Int =
        preferences.getInt(one.meshcore.prefs.PersistenceKeys.AUTO_DELETE_STALE_NODES_DAYS) ?: 0

    override suspend fun lastRunSeconds(): Long {
        val stored = preferences.getDouble(one.meshcore.prefs.PersistenceKeys.LAST_STALE_CLEANUP_DATE) ?: 0.0
        return stored.toLong()
    }

    override suspend fun setLastRunSeconds(seconds: Long) {
        preferences.putDouble(
            one.meshcore.prefs.PersistenceKeys.LAST_STALE_CLEANUP_DATE,
            seconds.toDouble(),
        )
    }

    suspend fun setThresholdDays(days: Int) {
        preferences.putInt(one.meshcore.prefs.PersistenceKeys.AUTO_DELETE_STALE_NODES_DAYS, days)
    }
}

suspend fun unfavoritedNodeCount(radioID: Uuid, contactService: ContactService): Int =
    contactService.getContacts(radioID).count { !it.isFavorite && !it.isVirtualLocalCli }

suspend fun unfavoritedNodeCount(radioID: Uuid, contactStore: ContactStore): Int =
    contactStore.fetchContacts(radioID).count { !it.isFavorite && !it.isVirtualLocalCli }
