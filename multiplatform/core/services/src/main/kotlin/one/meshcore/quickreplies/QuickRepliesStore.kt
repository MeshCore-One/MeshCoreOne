package one.meshcore.quickreplies

import androidx.compose.runtime.Immutable
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import one.meshcore.di.AppCoroutineScope
import one.meshcore.model.Uuid
import one.meshcore.prefs.ObservedPref
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore

@Immutable
data class QuickRepliesState(
    val templates: List<QuickReplyTemplate> = QuickRepliesPreferences.DEFAULT_TEMPLATES,
    val pathFormat: QuickReplyPathFormat = QuickReplyPathFormat.DEFAULT,
) {
    val messageReplyTemplates: List<QuickReplyTemplate> =
        templates.filter { it.kind == QuickReplyTemplateKind.MESSAGE_REPLY }

    val standaloneTemplates: List<QuickReplyTemplate> =
        templates.filter { it.kind == QuickReplyTemplateKind.QUICK_MESSAGE }

    val messageReplyTokens: Set<QuickReplyToken> =
        messageReplyTemplates.flatMapTo(mutableSetOf()) { it.tokens }

    val standaloneTokens: Set<QuickReplyToken> =
        standaloneTemplates.flatMapTo(mutableSetOf()) { it.tokens }

    fun toPreferences(): QuickRepliesPreferences = QuickRepliesPreferences(
        templates = templates,
        pathFormat = pathFormat,
    )
}

@Inject
@SingleIn(AppScope::class)
class QuickRepliesStore(
    private val preferences: PreferencesStore,
    @param:AppCoroutineScope private val scope: CoroutineScope,
) {
    private val stateLock = Any()
    private val _state = MutableStateFlow(QuickRepliesState())
    val state: StateFlow<QuickRepliesState> = _state.asStateFlow()

    private var pref: ObservedPref<String?>? = null

    init {
        pref = ObservedPref(
            initial = null,
            scope = scope,
            flow = preferences.observeString(PersistenceKeys.QUICK_REPLIES_PREFERENCES).distinctUntilChanged(),
            onChanged = { raw -> applyFromStorage(raw) },
            write = { value ->
                if (value != null) {
                    preferences.putString(PersistenceKeys.QUICK_REPLIES_PREFERENCES, value)
                }
            },
        )
    }

    fun add(template: QuickReplyTemplate) {
        if (template.isEmpty) return
        mutatePreferences { current ->
            current.copy(templates = current.templates + template)
        }
    }

    fun update(template: QuickReplyTemplate) {
        if (template.isEmpty) return
        mutatePreferences { current ->
            val index = current.templates.indexOfFirst { it.id == template.id }
            if (index < 0) {
                current.copy(templates = current.templates + template)
            } else {
                val updated = current.templates.toMutableList()
                updated[index] = template
                current.copy(templates = updated)
            }
        }
    }

    fun delete(id: Uuid) {
        mutatePreferences { current ->
            val filtered = current.templates.filterNot { it.id == id }
            if (filtered.size == current.templates.size) current else current.copy(templates = filtered)
        }
    }

    fun move(fromIndex: Int, toIndex: Int, kind: QuickReplyTemplateKind) {
        mutatePreferences { current ->
            val group = current.templates.filter { it.kind == kind }.toMutableList()
            if (fromIndex !in group.indices || toIndex !in group.indices || fromIndex == toIndex) {
                return@mutatePreferences current
            }
            val moved = group.removeAt(fromIndex)
            group.add(toIndex, moved)
            val iterator = group.iterator()
            val reordered = current.templates.map { template ->
                if (template.kind == kind && iterator.hasNext()) iterator.next() else template
            }
            current.copy(templates = reordered)
        }
    }

    fun updatePathFormat(transform: (QuickReplyPathFormat) -> QuickReplyPathFormat) {
        mutatePreferences { current ->
            val updated = transform(current.pathFormat)
            if (updated == current.pathFormat) current else current.copy(pathFormat = updated)
        }
    }

    // Persist explicit defaults rather than deleting the key so a subsequent backup
    // import does not overwrite an intentional user reset.
    fun restoreDefaults() {
        val defaults = QuickRepliesPreferences.DEFAULT
        val encoded = synchronized(stateLock) {
            _state.value = QuickRepliesState(
                templates = defaults.templates,
                pathFormat = defaults.pathFormat,
            )
            defaults.encodeJson()
        }
        pref?.set(encoded)
    }

    private fun applyFromStorage(raw: String?) {
        if (raw == null) {
            synchronized(stateLock) {
                _state.value = QuickRepliesState(
                    templates = QuickRepliesPreferences.DEFAULT.templates,
                    pathFormat = QuickRepliesPreferences.DEFAULT.pathFormat,
                )
            }
            return
        }
        val decoded = QuickRepliesPreferences.decodeJsonOrNull(raw) ?: return
        val migrated = decoded.replacingUnmodifiedAckSignalTemplate()
        synchronized(stateLock) {
            _state.value = QuickRepliesState(
                templates = migrated.templates,
                pathFormat = migrated.pathFormat,
            )
        }
        if (migrated != decoded) {
            pref?.set(migrated.encodeJson())
        }
    }

    private fun mutatePreferences(transform: (QuickRepliesPreferences) -> QuickRepliesPreferences) {
        val encoded = synchronized(stateLock) {
            val current = _state.value.toPreferences()
            val updated = transform(current)
            if (updated == current) return
            _state.value = QuickRepliesState(
                templates = updated.templates,
                pathFormat = updated.pathFormat,
            )
            updated.encodeJson()
        }
        pref?.set(encoded)
    }
}
