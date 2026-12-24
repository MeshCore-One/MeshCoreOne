package one.meshcore.meshseq

import androidx.compose.runtime.Immutable
import one.meshcore.chat.ChatConversationID
import one.meshcore.model.Uuid

@Immutable
sealed interface MeshSeqPlaybackScope {
    @Immutable
    data class Chat(val conversationID: ChatConversationID) : MeshSeqPlaybackScope

    @Immutable
    data class Room(val sessionID: Uuid) : MeshSeqPlaybackScope
}

@Immutable
sealed interface MeshSeqPlaybackTarget {
    val scope: MeshSeqPlaybackScope
    val messageID: Uuid?

    @Immutable
    data class Message(val id: Uuid, val index: Int = 0, override val scope: MeshSeqPlaybackScope) :
        MeshSeqPlaybackTarget {
        override val messageID: Uuid get() = id
    }

    @Immutable
    data class Draft(override val scope: MeshSeqPlaybackScope) : MeshSeqPlaybackTarget {
        override val messageID: Uuid? get() = null
    }
}
