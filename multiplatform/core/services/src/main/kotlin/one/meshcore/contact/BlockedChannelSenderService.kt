package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import one.meshcore.backup.BlockedChannelSenderDto
import one.meshcore.model.Uuid
import one.meshcore.settings.PersistentLogger

class BlockedChannelSenderService(
    private val store: BlockedChannelSenderStore,
    private val channelMessageDeleter: ChannelMessageDeleting,
    private val syncCoordinator: ContactSyncCoordinator?,
    private val now: () -> Long,
    private val newId: () -> Uuid,
    private val logger: PersistentLogger? = null,
) {
    suspend fun blockSender(radioID: Uuid, senderName: String) {
        store.save(
            BlockedChannelSenderDto(
                id = newId(),
                name = senderName,
                radioID = radioID,
                dateBlocked = now().toDouble(),
            ),
        )
        channelMessageDeleter.deleteChannelMessages(senderName = senderName, radioID = radioID)
        syncCoordinator?.notifyConversationsChanged()
    }

    suspend fun unblockSender(radioID: Uuid, senderName: String) {
        store.delete(radioID = radioID, name = senderName)
        syncCoordinator?.notifyConversationsChanged()
    }

    suspend fun blockedSenders(radioID: Uuid): List<BlockedChannelSenderDto> = store.list(radioID)

    suspend fun purgeExistingMessagesForBlockedNames(radioID: Uuid, blockedNames: Set<String>) {
        for (name in blockedNames) {
            if (name.isEmpty()) continue
            deleteBlockedSenderMessages(radioID, name)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun deleteBlockedSenderMessages(radioID: Uuid, name: String) {
        try {
            channelMessageDeleter.deleteChannelMessages(senderName = name, radioID = radioID)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logger?.warning("Blocked sender message purge failed: ${error::class.simpleName}")
        }
    }
}
