package one.meshcore.chat.reactions

import one.meshcore.prefs.PersistenceKeys
import one.meshcore.prefs.PreferencesStore

class RecentEmojisStore(
    private val preferences: PreferencesStore? = null,
    private val maxRecent: Int = MAX_RECENT,
    private val prefsKey: String = PREFS_KEY,
    private val emptyFallback: List<String> = DEFAULT_EMOJIS,
) {
    var recentEmojis: List<String> = emptyFallback
        private set

    suspend fun load() {
        val raw = preferences?.getString(prefsKey)
        recentEmojis = decode(raw, maxRecent, emptyFallback)
    }

    suspend fun recordUsage(emoji: String) {
        val next = (listOf(emoji) + recentEmojis.filterNot { it == emoji }).take(maxRecent)
        recentEmojis = next
        preferences?.putString(prefsKey, encode(next))
    }

    companion object {
        val DEFAULT_EMOJIS = listOf("👍", "👎", "❤️", "😂", "😮", "😢")

        val EXTENDED_EMOJIS = DEFAULT_EMOJIS + listOf(
            "🔥", "🎉", "🙏", "👏", "💯", "✅",
            "❌", "⚠️", "🆘", "📍", "🛰️", "📡",
            "😊", "😅", "🤔", "👀", "💪", "🫡",
        )

        const val MAX_RECENT = 6
        const val MAX_FREQUENT = 20
        const val PREFS_KEY = PersistenceKeys.RECENT_REACTION_EMOJIS
        const val FREQUENT_PREFS_KEY = PersistenceKeys.FREQUENT_EMOJIS

        private const val SEPARATOR = "\u001F"

        fun encode(emojis: List<String>): String = emojis.joinToString(SEPARATOR)

        fun decode(raw: String?, max: Int = MAX_RECENT, emptyFallback: List<String> = DEFAULT_EMOJIS): List<String> {
            if (raw.isNullOrEmpty()) return emptyFallback
            val parts = raw.split(SEPARATOR).filter { it.isNotEmpty() }
            return if (parts.isEmpty()) emptyFallback else parts.take(max)
        }
    }
}
