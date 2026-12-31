package one.meshcore.mecp

import uniffi.mc1_codecs.MecpMessage
import uniffi.mc1_codecs.MecpSeverity
import uniffi.mc1_ffi.decodeMecpMessage
import uniffi.mc1_ffi.matchesMecpEnvelope
import uniffi.mc1_ffi.mecpAllCategories
import uniffi.mc1_ffi.mecpAllCodes
import uniffi.mc1_ffi.mecpCanRead
import uniffi.mc1_ffi.mecpCategoryInfo
import uniffi.mc1_ffi.mecpCodeText
import uniffi.mc1_ffi.mecpContainsMatchingPhrase
import uniffi.mc1_ffi.mecpDisplayText
import uniffi.mc1_ffi.mecpFirstPreferredLocalization
import uniffi.mc1_ffi.mecpLicenseText
import uniffi.mc1_ffi.mecpLocalizationTag
import uniffi.mc1_ffi.mecpNormalizeLocale
import uniffi.mc1_ffi.mecpPresentedReading
import uniffi.mc1_ffi.mecpQuantityLine
import uniffi.mc1_ffi.mecpReading
import uniffi.mc1_ffi.mecpRenderLines
import uniffi.mc1_ffi.mecpRenderMessageLines
import uniffi.mc1_ffi.mecpSearchableText
import uniffi.mc1_ffi.mecpSearchableTextAllLocales
import uniffi.mc1_ffi.mecpSearchableTextLocalized
import uniffi.mc1_ffi.mecpSeverityInfo
import uniffi.mc1_ffi.mecpSupportedLocales
import uniffi.mc1_ffi.mecpUiString
import java.util.Locale
import uniffi.mc1_ffi.mecpEtaText as ffiMecpEtaText
import uniffi.mc1_ffi.mecpPreferredLocalization as ffiMecpPreferredLocalization

data class MECPLocaleMetadata(
    val stem: String,
    val language: String,
    val languageName: String,
    val languageNameEn: String,
    val languageNameLatin: String,
    val flagEmoji: String,
    val textDirection: String,
)

data class MECPCategoryInfo(val id: String, val name: String, val icon: String)

data class MECPCodeEntry(val code: String, val categoryId: String, val text: String)

data class MECPSeverityInfo(val key: String, val local: String, val label: String)

data class PresentedReading(val reading: String?, val display: String)

const val ENGLISH_STEM: String = "en"

object MECPCatalog {
    fun supportedLocales(): List<MECPLocaleMetadata> = mecpSupportedLocales().map {
        MECPLocaleMetadata(
            stem = it.stem,
            language = it.language,
            languageName = it.languageName,
            languageNameEn = it.languageNameEn,
            languageNameLatin = it.languageNameLatin,
            flagEmoji = it.flagEmoji,
            textDirection = it.textDirection,
        )
    }

    fun reading(text: String, preferredLocalization: String = ENGLISH_STEM): String? =
        mecpReading(input = text, locale = mecpNormalizeLocale(preferredLocalization))

    fun displayText(text: String, preferredLocalization: String = ENGLISH_STEM): String =
        mecpDisplayText(input = text, locale = mecpNormalizeLocale(preferredLocalization))

    fun presentedReading(text: String, preferredLocalization: String = ENGLISH_STEM): PresentedReading {
        val result = mecpPresentedReading(input = text, locale = mecpNormalizeLocale(preferredLocalization))
        return PresentedReading(reading = result.reading, display = result.display)
    }

    fun renderedLines(text: String, preferredLocalization: String = ENGLISH_STEM): List<String>? =
        mecpRenderLines(input = text, locale = mecpNormalizeLocale(preferredLocalization))

    fun renderMessageLines(message: MecpMessage, locale: String): List<String>? =
        mecpRenderMessageLines(message = message, locale = mecpNormalizeLocale(locale))

    fun categoryInfo(id: String, locale: String): MECPCategoryInfo? =
        mecpCategoryInfo(categoryId = id, locale = mecpNormalizeLocale(locale))?.let {
            MECPCategoryInfo(id = it.id, name = it.name, icon = it.icon)
        }

    fun allCategories(locale: String): List<MECPCategoryInfo> =
        mecpAllCategories(locale = mecpNormalizeLocale(locale)).map {
            MECPCategoryInfo(id = it.id, name = it.name, icon = it.icon)
        }

    fun codeText(code: String, locale: String): String? =
        mecpCodeText(code = code, locale = mecpNormalizeLocale(locale))

    fun allCodes(locale: String): List<MECPCodeEntry> = mecpAllCodes(locale = mecpNormalizeLocale(locale)).map {
        MECPCodeEntry(code = it.code, categoryId = it.categoryId, text = it.text)
    }

    fun uiString(key: String, locale: String): String? = mecpUiString(key = key, locale = mecpNormalizeLocale(locale))

    fun severityInfo(severity: MecpSeverity, locale: String): MECPSeverityInfo {
        val info = mecpSeverityInfo(severity = severity, locale = mecpNormalizeLocale(locale))
        return MECPSeverityInfo(key = info.key, local = info.local, label = info.label)
    }

    fun licenseText(): String = mecpLicenseText()

    fun canRead(text: String): Boolean = mecpCanRead(text)

    fun matchesEnvelope(text: String): Boolean = matchesMecpEnvelope(text)

    fun decodeMessage(text: String): MecpMessage? = decodeMecpMessage(text)

    fun normalizeLocale(preferredLocalization: String): String = mecpNormalizeLocale(preferredLocalization)

    fun localizationTag(preferredLocalization: String): String = mecpLocalizationTag(preferredLocalization)

    fun firstPreferredLocalization(preferred: List<String>): String = mecpFirstPreferredLocalization(preferred)

    fun etaText(minutes: Long, locale: String): String = ffiMecpEtaText(minutes = minutes, locale = locale)

    fun searchableText(input: String): String? = mecpSearchableText(input)

    fun searchableTextLocalized(input: String, preferredLocalization: String = deviceMecpLanguage()): String? =
        mecpSearchableTextLocalized(input = input, locale = mecpNormalizeLocale(preferredLocalization))

    fun searchableTextAllLocales(input: String): String? = mecpSearchableTextAllLocales(input)

    fun containsMatchingPhrase(tokens: List<String>, preferredLocalization: String = deviceMecpLanguage()): Boolean =
        mecpContainsMatchingPhrase(tokens = tokens, locale = mecpNormalizeLocale(preferredLocalization))
}

fun mecpPreferredLocalization(language: String, region: String): String =
    ffiMecpPreferredLocalization(language = language, region = region)

fun quantityLine(count: Long, preferredLocalization: String): String =
    mecpQuantityLine(count = count, locale = mecpNormalizeLocale(preferredLocalization))

fun deviceMecpLanguage(): String {
    val locale = Locale.getDefault()
    return mecpPreferredLocalization(locale.language, locale.country)
}
