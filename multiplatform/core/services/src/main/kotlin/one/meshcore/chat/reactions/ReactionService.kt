package one.meshcore.chat.reactions

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.meshcore.backup.MessageDto
import one.meshcore.backup.OutgoingReactionRow
import one.meshcore.backup.ReactionDto
import one.meshcore.backup.ReactionSummary
import one.meshcore.chat.MessageService
import one.meshcore.chat.deleteReaction
import one.meshcore.chat.enqueueReaction
import one.meshcore.chat.retryReaction
import one.meshcore.model.Uuid
import one.meshcore.runExceptionFallback
import one.meshcore.runReportingException

data class ReactionNotice(
    val reactorName: String,
    val emoji: String,
    val messagePreview: String,
    val messageID: Uuid,
    val contactID: Uuid?,
    val channelID: Uuid?,
    val radioID: Uuid,
)

fun interface ReactionNotifier {
    suspend fun notifyReaction(notice: ReactionNotice)
}

fun interface ReactionSender {
    suspend fun queueReaction(target: MessageDto, emoji: String, senderName: String): Boolean
}

class MessageServiceReactionSender(var messageService: (() -> MessageService)? = null) : ReactionSender {
    override suspend fun queueReaction(target: MessageDto, emoji: String, senderName: String): Boolean =
        messageService?.invoke()?.enqueueReaction(target, emoji, senderName) == true

    suspend fun retryReaction(reactionID: Uuid) {
        messageService?.invoke()?.retryReaction(reactionID)
    }

    suspend fun deleteReaction(reactionID: Uuid) {
        messageService?.invoke()?.deleteReaction(reactionID)
    }
}

interface ReactionStore {
    suspend fun fetchReactions(messageID: Uuid, limit: Int = DEFAULT_FETCH_LIMIT): List<ReactionDto>

    suspend fun fetchReactionSummary(messageID: Uuid): List<ReactionSummary> = emptyList()

    suspend fun fetchActiveOutgoingReactions(radioID: Uuid): List<OutgoingReactionRow> = emptyList()

    suspend fun reactionExists(messageID: Uuid, senderName: String, emoji: String): Boolean

    companion object {
        const val DEFAULT_FETCH_LIMIT: Int = 100
    }
}

sealed interface ReactionSendResult {
    data object AlreadyReacted : ReactionSendResult

    data object InFlight : ReactionSendResult

    data object Skipped : ReactionSendResult

    data object Queued : ReactionSendResult

    data class Failed(val error: Throwable) : ReactionSendResult
}

const val FALLBACK_REACTION_NODE_NAME = "Me"

fun reactionSenderName(localNodeName: String?): String =
    localNodeName?.takeIf { it.isNotEmpty() } ?: FALLBACK_REACTION_NODE_NAME

class ReactionService {
    private val mutex = Mutex()
    private val inFlight = mutableSetOf<String>()

    suspend fun react(
        emoji: String,
        message: MessageDto,
        localNodeName: String,
        store: ReactionStore,
        sender: ReactionSender,
    ): ReactionSendResult {
        val key = "${message.id.value}-$emoji"
        val admitted = mutex.withLock { inFlight.add(key) }
        if (!admitted) return ReactionSendResult.InFlight
        try {
            val already = runExceptionFallback({ false }) {
                store.reactionExists(message.id, localNodeName, emoji)
            }
            if (already) return ReactionSendResult.AlreadyReacted
            return runReportingException(
                onFailure = { error -> ReactionSendResult.Failed(error) },
            ) {
                val queued = sender.queueReaction(message, emoji, localNodeName)
                if (queued) ReactionSendResult.Queued else ReactionSendResult.Skipped
            }
        } finally {
            withContext(NonCancellable) {
                mutex.withLock { inFlight.remove(key) }
            }
        }
    }
}
