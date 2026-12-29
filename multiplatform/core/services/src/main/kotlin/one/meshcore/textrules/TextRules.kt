@file:Suppress("MatchingDeclarationName")

package one.meshcore.textrules

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import one.meshcore.model.Uuid
import one.meshcore.rust.stores.RustTextRulesRepository

@Inject
@SingleIn(AppScope::class)
class TextRulesStore(private val rustRepository: RustTextRulesRepository) {
    private val mutex = Mutex()
    private var hasLoaded = false
    private val mutableState = MutableStateFlow<TextRulesPreference?>(null)
    private val mutableLoading = MutableStateFlow(true)
    private val mutableLoadError = MutableStateFlow<Throwable?>(null)
    val state = mutableState.asStateFlow()
    val isLoading = mutableLoading.asStateFlow()
    val loadError = mutableLoadError.asStateFlow()
    val recentlyBlocked = rustRepository.observeRecentlyBlocked()
    val recentlyBlockedCount = rustRepository.observeRecentlyBlockedCount()

    suspend fun load() = mutex.withLock {
        if (!hasLoaded) readPreferences()
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun readPreferences() {
        mutableLoading.value = true
        try {
            val loaded = rustRepository.fetchPreference().also { require(it.isValid) }
            mutableState.value = loaded
            mutableLoadError.value = null
            hasLoaded = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            mutableState.value = null
            mutableLoadError.value = error
            hasLoaded = false
        } finally {
            mutableLoading.value = false
        }
    }

    suspend fun retryLoad() = mutex.withLock {
        if (state.value == null) readPreferences()
    }

    suspend fun update(update: (TextRulesPreference) -> TextRulesPreference) = mutex.withLock {
        val current = checkNotNull(state.value)
        val next = update(current)
        require(next.isValid)
        if (current != next) {
            rustRepository.savePreference(next)
            mutableState.value = next
        }
    }

    suspend fun rules(): List<TextRulesPreference.Rule> = rustRepository.fetchRules()

    suspend fun upsertRule(rule: TextRulesPreference.Rule): Boolean = mutex.withLock {
        require(rule.isValid)
        val changed = rustRepository.upsertRule(rule)
        if (changed) refreshLoadedStateLocked()
        changed
    }

    suspend fun deleteRule(id: Uuid): Boolean = mutex.withLock {
        val changed = rustRepository.deleteRule(id)
        if (changed) refreshLoadedStateLocked()
        changed
    }

    suspend fun replaceRules(rules: List<TextRulesPreference.Rule>) = mutex.withLock {
        require(rules.all { it.isValid } && rules.map { it.id }.distinct().size == rules.size)
        rustRepository.replaceRules(rules)
        refreshLoadedStateLocked()
    }

    suspend fun setSelection(kind: TextRulesPreference.Kind, selection: TextRulesPreference.Selection) =
        mutex.withLock {
            rustRepository.setSelection(kind, selection)
            refreshLoadedStateLocked()
        }

    suspend fun setConversationOverride(
        kind: TextRulesPreference.Kind,
        key: TextRulesPreference.Key,
        enabled: Boolean?,
    ): Boolean = mutex.withLock {
        val changed = rustRepository.setConversationOverride(kind, key, enabled)
        if (changed) refreshLoadedStateLocked()
        changed
    }

    suspend fun conversations(kind: TextRulesPreference.Kind? = null): List<TextRulesPreference.Conversation> =
        rustRepository.conversations(kind)

    private suspend fun refreshLoadedStateLocked() {
        mutableState.value = rustRepository.fetchPreference()
        mutableLoadError.value = null
        hasLoaded = true
    }
}
