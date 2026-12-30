package one.meshcore.chat.translation

import androidx.compose.runtime.Immutable
import one.meshcore.chat.text.MentionUtilities
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import one.meshcore.map.startsWithIgnoringCaseAndDiacritics
import java.util.Locale

@Immutable
sealed interface TranslationTargetPreference {
    data object MatchAppLanguage : TranslationTargetPreference

    data object SystemOverlay : TranslationTargetPreference

    data class Language(val languageCode: String) : TranslationTargetPreference

    val rawValue: String
        get() = when (this) {
            MatchAppLanguage -> MATCH_APP_LANGUAGE
            SystemOverlay -> SYSTEM_OVERLAY
            is Language -> languageCode
        }

    fun resolvedLanguageCode(appLocaleIdentifier: String): String = when (this) {
        MatchAppLanguage, SystemOverlay -> collapsedAppLanguage(appLocaleIdentifier)
        is Language -> MessageLanguageDetector.collapsedLanguageCode(languageCode)
            .ifEmpty { collapsedAppLanguage(appLocaleIdentifier) }
    }

    val isMatchAppLanguage: Boolean
        get() = this is MatchAppLanguage

    val isSystemOverlay: Boolean
        get() = this is SystemOverlay

    fun detailLabel(appLocaleIdentifier: String, displayLocale: String): String {
        val code = resolvedLanguageCode(appLocaleIdentifier)
        return localizedName(code, displayLocale)
    }

    data class DisplayName(val autonym: String, val localizedName: String) {
        val subtitle: String?
            get() = if (autonym.equals(localizedName, ignoreCase = true)) null else localizedName
    }

    companion object {
        const val MATCH_APP_LANGUAGE = "app"
        const val SYSTEM_OVERLAY = "overlay"
        const val DEFAULT_APP_LANGUAGE = "en"
        private const val UNAVAILABLE_SEARCH_QUERY_MINIMUM_LENGTH = 2

        val matchAppLanguage: TranslationTargetPreference = MatchAppLanguage
        val systemOverlay: TranslationTargetPreference = SystemOverlay

        operator fun invoke(rawValue: String): TranslationTargetPreference = fromRawValue(rawValue)

        fun fromRawValue(rawValue: String): TranslationTargetPreference {
            val trimmed = rawValue.trim()
            return when (trimmed) {
                "", MATCH_APP_LANGUAGE -> MatchAppLanguage
                SYSTEM_OVERLAY -> SystemOverlay
                else -> Language(trimmed)
            }
        }

        fun fromLegacy(languageRawValue: String?, useDefaultTranslationApp: Boolean?): TranslationTargetPreference? {
            if (useDefaultTranslationApp == true) return SystemOverlay
            val trimmed = languageRawValue?.trim()
            return when {
                trimmed == SYSTEM_OVERLAY -> SystemOverlay
                trimmed == "" || trimmed == MATCH_APP_LANGUAGE -> MatchAppLanguage
                trimmed != null -> Language(trimmed)
                useDefaultTranslationApp == false -> MatchAppLanguage
                else -> null
            }
        }

        fun usesSystemOverlay(languageRawValue: String, useDefaultTranslationApp: Boolean): Boolean =
            useDefaultTranslationApp || fromRawValue(languageRawValue).isSystemOverlay

        fun suggestedLanguageCodes(
            preferredLanguages: List<String>,
            appLocaleIdentifier: String,
            catalog: List<String>,
        ): List<String> {
            val catalogSet = catalog.toSet()
            val app = collapsedAppLanguage(appLocaleIdentifier)
            val seen = mutableSetOf<String>()
            val result = mutableListOf<String>()
            for (identifier in preferredLanguages) {
                val code = MessageLanguageDetector.collapsedLanguageCode(identifier)
                if (code in catalogSet && code != app && seen.add(code)) result += code
            }
            return result
        }

        fun uniqueCompactCodes(from: List<String>): List<String> {
            val seen = mutableSetOf<String>()
            val result = mutableListOf<String>()
            for (identifier in from) {
                val code = MessageLanguageDetector.collapsedLanguageCode(identifier)
                if (code.isNotEmpty() && seen.add(code)) result += code
            }
            return result
        }

        fun localizedName(forLanguageCode: String, locale: String): String =
            platformLanguageDisplayName(forLanguageCode, inLocale = locale).ifEmpty { forLanguageCode }

        fun displayName(forLanguageCode: String, inLocale: String): DisplayName {
            val rawAutonym = platformLanguageDisplayName(forLanguageCode, inLocale = forLanguageCode)
            val autonym = rawAutonym.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            val localized = localizedName(forLanguageCode, locale = inLocale)
            return DisplayName(autonym = autonym, localizedName = localized)
        }

        fun matchesSearchQuery(query: String, languageCode: String, locale: String): Boolean {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return true
            val name = displayName(forLanguageCode = languageCode, inLocale = locale)
            return name.autonym.containsIgnoringCaseAndDiacritics(trimmed) ||
                name.localizedName.containsIgnoringCaseAndDiacritics(trimmed) ||
                languageCode.containsIgnoringCaseAndDiacritics(trimmed)
        }

        fun unavailableLanguageCode(matchingSearchQuery: String, locale: String, catalog: List<String>): String? {
            val trimmed = matchingSearchQuery.trim()
            if (trimmed.length < UNAVAILABLE_SEARCH_QUERY_MINIMUM_LENGTH) return null
            val excluded = catalog.map { MessageLanguageDetector.collapsedLanguageCode(it) }.toSet()
            var exact: String? = null
            val prefixMatches = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            for (languageCode in platformIsoLanguageCodes()) {
                val compact = MessageLanguageDetector.collapsedLanguageCode(languageCode)
                if (compact.isNotEmpty() && compact !in excluded && seen.add(compact)) {
                    val name = displayName(forLanguageCode = compact, inLocale = locale)
                    if (isExactLanguageMatch(trimmed, compact, name)) {
                        exact = compact
                        break
                    }
                    if (isPrefixLanguageMatch(trimmed, name)) prefixMatches += compact
                }
            }
            return exact ?: prefixMatches.singleOrNull()
        }

        private fun collapsedAppLanguage(appLocaleIdentifier: String): String =
            MessageLanguageDetector.collapsedLanguageCode(appLocaleIdentifier).ifEmpty { DEFAULT_APP_LANGUAGE }

        private fun isExactLanguageMatch(query: String, code: String, name: DisplayName): Boolean =
            name.autonym.equals(query, ignoreCase = true) ||
                name.localizedName.equals(query, ignoreCase = true) ||
                code.equals(query, ignoreCase = true)

        private fun isPrefixLanguageMatch(query: String, name: DisplayName): Boolean =
            name.autonym.startsWithIgnoringCaseAndDiacritics(query) ||
                name.localizedName.startsWithIgnoringCaseAndDiacritics(query)
    }
}

object MessageLanguageDetector {
    const val MINIMUM_LETTER_COUNT = 12
    const val MINIMUM_CONFIDENCE = 0.80
    const val MINIMUM_SHORT_LETTER_COUNT = 8
    const val MINIMUM_SHORT_CONFIDENCE = 0.50
    const val UNDETERMINED_TAG = "und"

    private val mentionRegex = Regex(MentionUtilities.MENTION_PATTERN)

    fun detectionSample(text: String): String = text.replace(mentionRegex, " ").trim()

    fun letterCount(text: String): Int = text.count { it.isLetter() }

    fun isSameLanguage(lhs: String, rhs: String): Boolean = collapsedLanguageCode(lhs) == collapsedLanguageCode(rhs)

    fun collapsedLanguageCode(identifier: String): String {
        val trimmed = identifier.trim()
        if (trimmed.isEmpty()) return trimmed
        val sep = trimmed.indexOfFirst { it == '-' || it == '_' }
        val head = if (sep > 0) trimmed.substring(0, sep) else trimmed
        return head.lowercase()
    }
}

interface LanguageHypothesisRecognizer {
    val supportsSystemTranslation: Boolean
        get() = true

    suspend fun detectLanguage(sample: String): Pair<String, Double>?
}

sealed class DetectedLanguage {
    data object Undetermined : DetectedLanguage()
    data class Identified(val languageCode: String) : DetectedLanguage()

    val code: String?
        get() = (this as? Identified)?.languageCode
}

data class MessageTranslationChrome(val phase: MessageTranslationPhase, val sourceLanguageCode: String) {
    companion object {
        fun resolved(detected: DetectedLanguage?, preferredLanguageCode: String): MessageTranslationChrome? {
            val sourceLanguageCode = detected?.code ?: return null
            if (MessageLanguageDetector.isSameLanguage(sourceLanguageCode, preferredLanguageCode)) {
                return null
            }
            return MessageTranslationChrome(MessageTranslationPhase.Offer, sourceLanguageCode)
        }
    }
}

sealed class MessageTranslationPhase {
    data object Offer : MessageTranslationPhase()
}

fun platformLanguageDisplayName(code: String, inLocale: String): String {
    val language = Locale.forLanguageTag(code)
    val display = Locale.forLanguageTag(inLocale)
    val name = language.getDisplayLanguage(display)
    return name.ifEmpty { code }
}

fun platformRegionDisplayName(code: String, inLocale: String): String {
    val region = Locale.Builder().setRegion(code).build()
    val display = Locale.forLanguageTag(inLocale)
    val name = region.getDisplayCountry(display)
    return name.ifEmpty { code }
}

fun platformIsoLanguageCodes(): List<String> = Locale.getISOLanguages().toList()

fun platformPreferredLanguage(): String = Locale.getDefault().language
