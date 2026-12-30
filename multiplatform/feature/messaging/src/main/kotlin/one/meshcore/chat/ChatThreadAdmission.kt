package one.meshcore.chat

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import one.meshcore.backup.MessageDto
import one.meshcore.chat.linkpreview.LinkPreviewUrlExtractor
import one.meshcore.chat.linkpreview.requestPreviewFetch

internal class ChatThreadAdmission(private val host: ChatThreadViewModel) {
    suspend fun admit(message: MessageDto) {
        currentCoroutineContext().ensureActive()
        if (host.isBufferingTailArrivals) {
            if (host.pendingTailArrivals.none { it.id == message.id }) {
                host.pendingTailArrivals += message
            }
            return
        }
        if (host.coordinator.renderState.hasNewerMessages) return
        appendAdmitted(message)
        schedulePrefetch(message)
    }

    private fun schedulePrefetch(message: MessageDto) {
        val prefetcher = host.inlineImagePrefetcher ?: return
        val env = host.dependencies.envInputs()
        if (!env.previewsEnabled) return
        if (LinkPreviewUrlExtractor.extractAll(message.text).isEmpty()) return
        val isChannel = !host.isDM
        val allowImageProbes = host.dependencies.linkPreviewCache()?.shouldAutoResolve(isChannel) == true
        val messageID = message.id
        host.ownedScope.launch {
            prefetcher.prefetch(
                text = message.text,
                isChannelMessage = isChannel,
                allowImageProbes = allowImageProbes,
            )
            host.rebuildRenderItem(messageID)
        }
    }

    private fun appendAdmitted(message: MessageDto) {
        val previous = host.coordinator.messages.lastOrNull()
        if (host.writer?.append(message) != true) return
        if (!host.isDM) {
            host.channelSenderIndex = host.channelSenderIndex.adding(
                senderName = message.senderNodeName,
                timestamp = message.timestamp,
                isMeshSeqDatagram = message.payloadKind == one.meshcore.backup.MessagePayloadKind.MESH_SEQ,
            )
        }
        previous?.id?.let(host::rebuildRenderItem)
        val flags = computeDisplayFlags(message, previous, next = null)
        val env = host.dependencies.envInputs()
        val inputs = buildInputsForMessage(
            message = message,
            flags = flags,
            dividerMessageID = host.dividerMessageID,
            resolveSender = host.dependencies.resolveSender,
            context = MessageBuildContext(
                currentUserName = env.currentUserName,
                mapSnapshotStore = host.dependencies.mapSnapshotStore(),
                inlineImageDimensions = host.dependencies.inlineImageDimensions(),
                envInputs = env,
                linkPreviewController = host.linkPreviewController,
                incomingAvatarTable = host.dependencies.incomingAvatarTable,
            ),
        )
        host.writer?.appendRenderItem(MessageFragmentBuilder.makeItem(message, inputs, env))
        if (host.isAtBottom) {
            host.landAtBottom()
        } else if (!message.isOutgoing) {
            host.unreadWhileScrolledUp += 1
        }
        host.publish()
        if (env.previewsEnabled) {
            host.linkPreviewController?.requestPreviewFetch(message)
        }
    }
}
