package one.meshcore.remotenode.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

class SettingsApplyFeedback(private val retained: Boolean) : AbstractCoroutineContextElement(Key) {
    private val mounts = mutableSetOf<Long>()
    private val visible = MutableStateFlow(!retained)
    private val generations = mutableMapOf<RemoteMutation, Long>()
    private var nextMount = 0L

    fun shown(): Long = (++nextMount).also {
        mounts.add(it)
        visible.value = true
    }

    fun hidden(token: Long) {
        mounts.remove(token)
        if (retained) visible.value = mounts.isNotEmpty()
    }

    fun begin(mutation: RemoteMutation): Long = ((generations[mutation] ?: 0L) + 1L).also {
        generations[mutation] = it
    }

    fun isCurrent(mutation: RemoteMutation, generation: Long): Boolean = generations[mutation] == generation

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun waitUntilDisplayed() {
        visible.transformLatest { showing ->
            if (showing) {
                delay(APPLY_SUCCESS_FLASH_MS)
                emit(Unit)
            }
        }.first()
    }

    companion object Key : CoroutineContext.Key<SettingsApplyFeedback>
}

class SettingsApplyState<S, R>(val begin: (S) -> S, val finish: (S, R) -> S, val cancelled: (S) -> S)
