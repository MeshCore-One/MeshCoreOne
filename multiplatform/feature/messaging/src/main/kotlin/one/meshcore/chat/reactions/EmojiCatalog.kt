package one.meshcore.chat.reactions

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import java.io.InputStream

data class EmojiItem(val unicode: String, val label: String, val shortcodes: List<String>, val tags: List<String>)

data class EmojiCategoryData(val id: String, val emojis: List<EmojiItem>)

class EmojiCatalog(private val byCategory: Map<String, List<EmojiItem>>) {
    fun categories(searchQuery: String?, frequent: List<String>): List<EmojiCategoryData> {
        val query = searchQuery?.trim().orEmpty()
        val result = mutableListOf<EmojiCategoryData>()
        if (query.isEmpty() && frequent.isNotEmpty()) {
            result += EmojiCategoryData(
                id = "frequent",
                emojis = frequent.map {
                    EmojiItem(unicode = it, label = "", shortcodes = emptyList(), tags = emptyList())
                },
            )
        }
        for (id in CATEGORY_ORDER) {
            val emojis = byCategory[id].orEmpty()
            val filtered = if (query.isEmpty()) {
                emojis
            } else {
                emojis.filter { it.matches(query) }
            }
            if (filtered.isNotEmpty()) {
                result += EmojiCategoryData(id = id, emojis = filtered)
            }
        }
        return result
    }

    fun allUnicodes(): List<String> = CATEGORY_ORDER.flatMap { id -> byCategory[id].orEmpty().map { it.unicode } }

    companion object {
        val CATEGORY_ORDER: List<String> = listOf(
            "people",
            "nature",
            "foods",
            "activity",
            "places",
            "objects",
            "symbols",
            "flags",
        )

        private val json = Json { ignoreUnknownKeys = true }

        @OptIn(ExperimentalSerializationApi::class)
        fun parse(stream: InputStream): EmojiCatalog {
            val decoded = json.decodeFromStream<Map<String, List<EmojiJson>>>(stream)
            return fromDecoded(decoded)
        }

        fun parse(raw: String): EmojiCatalog {
            val decoded = json.decodeFromString<Map<String, List<EmojiJson>>>(raw)
            return fromDecoded(decoded)
        }

        private fun fromDecoded(decoded: Map<String, List<EmojiJson>>): EmojiCatalog = EmojiCatalog(
            decoded.mapValues { (_, rows) ->
                rows.map { row ->
                    EmojiItem(
                        unicode = row.unicode,
                        label = row.label,
                        shortcodes = row.shortcodes,
                        tags = row.tags,
                    )
                }
            },
        )
    }
}

@Serializable
private data class EmojiJson(
    val unicode: String,
    val label: String,
    val shortcodes: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
)

private fun EmojiItem.matches(query: String): Boolean = label.containsIgnoringCaseAndDiacritics(query) ||
    shortcodes.any { it.containsIgnoringCaseAndDiacritics(query) } ||
    tags.any { it.containsIgnoringCaseAndDiacritics(query) }

internal fun codePointCharCount(codePoint: Int): Int = Character.charCount(codePoint)

internal fun unicodeCharacterName(codePoint: Int): String? = Character.getName(codePoint)
