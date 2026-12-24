package one.meshcore.android

import androidx.annotation.MainThread
import kotlinx.coroutines.channels.Channel
import one.meshcore.chat.linkpreview.LinkPreviewSettings
import one.meshcore.settings.ChatDisplayPreferencesStore

@MainThread
internal class CompanionAssociationAttemptGate {
    private var nextAttempt = 0L
    private var activeAttempt: Long? = null
    private val cancelledAttempts = mutableListOf<Long>()

    enum class Completion {
        ACCEPTED,
        CANCELLED,
        INACTIVE,
    }

    fun begin(): Long {
        val attempt = ++nextAttempt
        activeAttempt = attempt
        return attempt
    }

    fun isActive(attempt: Long): Boolean = activeAttempt == attempt

    fun complete(attempt: Long): Completion {
        if (attempt in cancelledAttempts) return Completion.CANCELLED
        if (!isActive(attempt)) return Completion.INACTIVE
        activeAttempt = null
        return Completion.ACCEPTED
    }

    fun cancel(): Long? {
        val attempt = activeAttempt ?: return null
        activeAttempt = null
        cancelledAttempts += attempt
        if (cancelledAttempts.size > MAX_RETAINED_CANCELLED_ATTEMPTS) {
            cancelledAttempts.removeAt(0)
        }
        return attempt
    }

    private companion object {
        const val MAX_RETAINED_CANCELLED_ATTEMPTS = 8
    }
}

// Process-scoped so a picker result survives Activity recreation while the picker is open.
class DocumentPickWaiter<T> {
    private val results = Channel<T?>(Channel.CONFLATED)

    fun offer(value: T?) {
        results.trySend(value)
    }

    fun takeLeftover(): T? = results.tryReceive().getOrNull()

    suspend fun awaitPick(): T? = results.receive()
}

internal fun linkPreviewSettings(preferences: ChatDisplayPreferencesStore): LinkPreviewSettings =
    object : LinkPreviewSettings {
        override var previewsEnabled: Boolean
            get() = preferences.state.value.linkPreviewsEnabled
            set(value) {
                preferences.setLinkPreviewsEnabled(value)
            }
        override var autoResolveDM: Boolean
            get() = preferences.state.value.linkPreviewsAutoResolveDM
            set(value) {
                preferences.setLinkPreviewsAutoResolveDM(value)
            }
        override var autoResolveChannels: Boolean
            get() = preferences.state.value.linkPreviewsAutoResolveChannels
            set(value) {
                preferences.setLinkPreviewsAutoResolveChannels(value)
            }
    }
