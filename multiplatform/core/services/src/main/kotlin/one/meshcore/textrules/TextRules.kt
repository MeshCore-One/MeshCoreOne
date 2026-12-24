package one.meshcore.textrules

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import one.meshcore.model.Uuid
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.stores.RustTextRulesRepository

private const val TEXT_RULES_PREFERENCE_KEY = "textRulesPreference"

@Inject
@SingleIn(AppScope::class)
class TextRulesStore(private val preferences: PreferencesStore, private val rustRepository: RustTextRulesRepository) {
    private val mutex = Mutex()
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    private var hasLoaded = false
    private val mutableState = MutableStateFlow<TextRulesPreference?>(null)
    private val mutableLoading = MutableStateFlow(true)
    private val mutableLoadError = MutableStateFlow<Throwable?>(null)
    val state = mutableState.asStateFlow()
    val isLoading = mutableLoading.asStateFlow()
    val loadError = mutableLoadError.asStateFlow()
    val recentlyBlocked = rustRepository.observeRecentlyBlocked()

    suspend fun load() = mutex.withLock {
        if (!hasLoaded) readPreferences()
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun readPreferences() {
        mutableLoading.value = true
        try {
            val encoded = preferences.getString(TEXT_RULES_PREFERENCE_KEY)
            val loaded = if (encoded == null) {
                TextRulesPreference()
            } else {
                val fields = json.parseToJsonElement(encoded).jsonObject
                require("rules" in fields && "selections" in fields)
                json.decodeFromString<TextRulesPreference>(encoded).also { require(it.isValid) }
            }
            rustRepository.setPreference(loaded)
            mutableState.value = loaded
            mutableLoadError.value = null
            hasLoaded = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            try {
                rustRepository.setPreference(null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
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
            preferences.putString(TEXT_RULES_PREFERENCE_KEY, json.encodeToString(next))
            rustRepository.setPreference(next)
            mutableState.value = next
        }
    }

    suspend fun conversations(kind: TextRulesPreference.Kind? = null): List<TextRulesPreference.Conversation> =
        rustRepository.conversations(kind)

    suspend fun setOverride(
        kind: TextRulesPreference.Kind,
        key: TextRulesPreference.Key,
        choice: TextRulesPreference.Override,
    ) {
        rustRepository.setOverride(kind, key, choice)
    }

    suspend fun hasRecentlyBlocked(identity: RecentlyBlockedMessageDto.Identity): Boolean =
        rustRepository.hasRecentlyBlocked(identity)

    suspend fun hasRecentlyBlockedMessages(radioId: Uuid, conversationId: Uuid): Boolean =
        rustRepository.hasRecentlyBlockedMessages(radioId, conversationId)

    suspend fun recordRecentlyBlocked(entry: RecentlyBlockedMessageDto) {
        rustRepository.recordRecentlyBlocked(entry)
    }
}
