package one.meshcore.mecp

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import one.meshcore.map.containsIgnoringCaseAndDiacritics
import uniffi.mc1_codecs.MecpMessage
import uniffi.mc1_codecs.MecpSeverity
import uniffi.mc1_ffi.decodeMecpMessage
import uniffi.mc1_ffi.matchesMecpEnvelope
import java.util.Locale
import java.util.ServiceLoader

object MECPCatalog {
    class LanguagePack(
        val severityLocal: Map<String, String>,
        val codes: Map<String, String>,
        val unknownCode: String?,
    ) {
        companion object {
            fun fromJson(text: String): LanguagePack? {
                val file = runCatching { packJson.decodeFromString<MecpPackFile>(text) }.getOrNull() ?: return null
                return LanguagePack(
                    severityLocal = file.severities.mapValues { it.value.local },
                    codes = file.codes,
                    unknownCode = file.ui[UNKNOWN_CODE_KEY],
                )
            }
        }
    }

    fun reading(text: String, preferredLocalization: String = ENGLISH_STEM): String? =
        renderedLines(text, preferredLocalization, packsByStem)?.joinToString("\n")

    fun displayText(text: String, preferredLocalization: String = ENGLISH_STEM): String =
        displayText(text, preferredLocalization, packsByStem)

    fun presentedReading(text: String, preferredLocalization: String = ENGLISH_STEM): PresentedReading {
        val lines = renderedLines(text, preferredLocalization, packsByStem)
            ?: return PresentedReading(reading = null, display = text)
        return PresentedReading(reading = lines.joinToString("\n"), display = lines.joinToString(" "))
    }

    fun licenseText(): String? = readMecpLicense()

    fun canRead(text: String): Boolean = MECPDecode.matchesEnvelope(text) && packsByStem[ENGLISH_STEM] != null

    fun displayText(text: String, preferredLocalization: String, packs: Map<String, LanguagePack>): String =
        renderedLines(text, preferredLocalization, packs)?.joinToString(" ") ?: text

    fun languagePack(stem: String): LanguagePack? = packsByStem[stem]

    fun containsMatchingPhrase(tokens: List<String>, preferredLocalization: String = deviceMecpLanguage()): Boolean {
        if (tokens.isEmpty()) return false
        val english = packsByStem[ENGLISH_STEM] ?: return false
        val pack = packsByStem[packStem(preferredLocalization)] ?: english
        return tokens.any { token ->
            pack.severityLocal.values.any { it.containsIgnoringCaseAndDiacritics(token) } ||
                pack.codes.values.any { it.containsIgnoringCaseAndDiacritics(token) } ||
                english.severityLocal.values.any { it.containsIgnoringCaseAndDiacritics(token) } ||
                english.codes.values.any { it.containsIgnoringCaseAndDiacritics(token) }
        }
    }

    fun phrase(
        code: String,
        message: MECPMessage,
        pack: LanguagePack,
        english: LanguagePack,
        localization: String,
    ): String {
        val template = pack.codes[code] ?: english.codes[code]
        if (template != null) return fillingSlots(template, code, message, localization)
        return "$code: ${pack.unknownCode ?: ABSENT_UNKNOWN_CODE}"
    }

    fun firstPreferredLocalization(preferred: List<String>): String = preferred.firstOrNull() ?: ENGLISH_STEM

    private val packsByStem: Map<String, LanguagePack> by lazy { loadPacks() }

    private fun renderedLines(
        text: String,
        preferredLocalization: String,
        packs: Map<String, LanguagePack>,
    ): List<String>? {
        val message = MECPDecode.decode(text) ?: return null
        val english = packs[ENGLISH_STEM] ?: return null
        val pack = packs[packStem(preferredLocalization)] ?: english
        return lines(message, pack, english, preferredLocalization)
    }

    private fun lines(
        message: MECPMessage,
        pack: LanguagePack,
        english: LanguagePack,
        preferredLocalization: String,
    ): List<String>? {
        val parts = mutableListOf<String>()
        val label = pack.severityLocal[message.severity.raw.toString()]
            ?: english.severityLocal[message.severity.raw.toString()]
        if (!label.isNullOrEmpty()) parts.add(label)
        val localization = localizationTag(preferredLocalization)
        for (code in message.codes) parts.add(phrase(code, message, pack, english, localization))
        message.personCount?.let { parts.add(quantityLine(it, preferredLocalization)) }
        message.timestampHHMM?.let { parts.add(clockLine(it)) }
        message.displayTail?.let { parts.add(it) }
        return parts.ifEmpty { null }
    }

    private fun fillingSlots(template: String, code: String, message: MECPMessage, localization: String): String {
        if (code == MECPDecode.ETA_CODE) {
            val eta = message.eta
            if (eta != null) {
                replacingBracket(template) { mecpEtaText(eta, localization) }?.let { return it }
            }
        }
        if (code == SHELTER_CODE) {
            val count = message.personCount
            if (count != null) replacingBracket(template) { count.toString() }?.let { return it }
        }
        return template
    }

    private fun replacingBracket(template: String, replacement: (String) -> String): String? {
        val open = template.indexOf('[')
        if (open < 0) return null
        val close = template.indexOf(']', startIndex = open + 1)
        if (close < 0) return null
        val inner = template.substring(open + 1, close)
        return template.substring(0, open) + replacement(inner) + template.substring(close + 1)
    }

    private fun clockLine(hhmm: String): String = "${hhmm.take(HOUR_DIGITS)}:${hhmm.takeLast(HOUR_DIGITS)}"

    private fun loadPacks(): Map<String, LanguagePack> = PACK_STEMS.mapNotNull { stem ->
        val text = readMecpPack(stem) ?: return@mapNotNull null
        val pack = LanguagePack.fromJson(text) ?: return@mapNotNull null
        stem to pack
    }.toMap()

    private const val SHELTER_CODE: String = "H07"
    private const val UNKNOWN_CODE_KEY: String = "unknown_code"
    private const val HOUR_DIGITS: Int = 2
}

data class PresentedReading(val reading: String?, val display: String)

const val ENGLISH_STEM: String = "en"
internal const val SIMPLIFIED_CHINESE_STEM: String = "zh-cn"
internal const val SIMPLIFIED_CHINESE: String = "zh-Hans"
internal const val TRADITIONAL_CHINESE: String = "zh-Hant"
private const val ABSENT_UNKNOWN_CODE: String = "Unknown code"
private const val CHINESE_LANGUAGE: String = "zh"

val PACK_STEMS: List<String> = listOf(
    "en", "de", "es", "fr", "it", "nl", "pl", "pt", "ru", "uk", SIMPLIFIED_CHINESE_STEM,
)

private val knownLocalizationStems: Set<String> = setOf("de", "en", "es", "fr", "it", "nl", "pl", "pt", "ru", "uk")
private val traditionalChineseRegions: Set<String> = setOf("TW", "HK", "MO")

internal fun packStem(preferredLocalization: String): String {
    val normalized = preferredLocalization.replace('_', '-')
    if (normalized == SIMPLIFIED_CHINESE || normalized.startsWith("$SIMPLIFIED_CHINESE-")) {
        return SIMPLIFIED_CHINESE_STEM
    }
    val stem = normalized.substringBefore('-').ifEmpty { normalized }
    return if (stem in knownLocalizationStems) stem else ENGLISH_STEM
}

internal fun localizationTag(preferredLocalization: String): String {
    val stem = packStem(preferredLocalization)
    return if (stem == SIMPLIFIED_CHINESE_STEM) SIMPLIFIED_CHINESE else stem
}

fun mecpPreferredLocalization(language: String, region: String): String {
    val lang = language.trim().lowercase()
    if (lang == CHINESE_LANGUAGE) {
        val upper = region.trim().uppercase()
        if (upper in traditionalChineseRegions) return TRADITIONAL_CHINESE
        return SIMPLIFIED_CHINESE
    }
    return lang.ifEmpty { ENGLISH_STEM }
}

private val packJson = Json { ignoreUnknownKeys = true }

@Serializable
private data class MecpPackFile(
    val severities: Map<String, MecpSeverityLabel> = emptyMap(),
    val codes: Map<String, String> = emptyMap(),
    val ui: Map<String, String> = emptyMap(),
)

@Serializable
private data class MecpSeverityLabel(val local: String = "")

object MECPDecode {
    fun decode(input: String): MECPMessage? {
        if (!input.startsWith(WIRE_PREFIX)) return null
        return decodeMecpMessage(input)?.let(MECPMessage::fromFfi)
    }

    internal fun matchesEnvelope(input: String): Boolean = input.startsWith(WIRE_PREFIX) && matchesMecpEnvelope(input)

    internal const val ETA_CODE: String = "R03"
    private const val WIRE_PREFIX: String = "MECP/"
}

class MECPMessage(
    val severity: Severity,
    val codes: List<String>,
    val freetext: String?,
    val personCount: Long? = null,
    val timestampHHMM: String? = null,
    val eta: Long? = null,
    val displayTail: String? = null,
) {
    enum class Severity(val raw: Int) {
        MAYDAY(0),
        URGENT(1),
        SAFETY(2),
        ROUTINE(3),
        ;

        companion object {
            fun fromRaw(raw: Int): Severity? = entries.firstOrNull { it.raw == raw }

            internal fun fromFfi(ffi: MecpSeverity): Severity = when (ffi) {
                MecpSeverity.MAYDAY -> MAYDAY
                MecpSeverity.URGENT -> URGENT
                MecpSeverity.SAFETY -> SAFETY
                MecpSeverity.ROUTINE -> ROUTINE
            }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MECPMessage) return false
        return severity == other.severity && codes == other.codes && freetext == other.freetext
    }

    override fun hashCode(): Int {
        var result = severity.hashCode()
        result = HASH_MULTIPLIER * result + codes.hashCode()
        result = HASH_MULTIPLIER * result + (freetext?.hashCode() ?: 0)
        return result
    }

    companion object {
        const val MAX_UTF8_BYTES: Int = 200
        private const val HASH_MULTIPLIER: Int = 31

        internal fun fromFfi(ffi: MecpMessage): MECPMessage = MECPMessage(
            severity = Severity.fromFfi(ffi.severity),
            codes = ffi.codes,
            freetext = ffi.freetext,
            personCount = ffi.personCount,
            timestampHHMM = ffi.timestampHhmm,
            eta = ffi.etaMinutes,
            displayTail = ffi.displayTail,
        )
    }
}

fun quantityLine(count: Long, preferredLocalization: String): String {
    val localization = localizationTag(preferredLocalization)
    val line = formattedQuantity(count, localization)
    if (line != null) return line
    if (localization != ENGLISH_STEM) {
        formattedQuantity(count, ENGLISH_STEM)?.let { return it }
    }
    return count.toString()
}

private data class QuantityForms(
    val one: String? = null,
    val few: String? = null,
    val many: String? = null,
    val other: String,
)

private val quantityForms: Map<String, QuantityForms> = mapOf(
    "en" to QuantityForms(one = "%d person", other = "%d people"),
    "de" to QuantityForms(one = "%d Person", other = "%d Personen"),
    "es" to QuantityForms(one = "%d persona", other = "%d personas"),
    "fr" to QuantityForms(one = "%d personne", other = "%d personnes"),
    "it" to QuantityForms(one = "%d persona", other = "%d persone"),
    "nl" to QuantityForms(one = "%d persoon", other = "%d personen"),
    "pt" to QuantityForms(one = "%d pessoa", other = "%d pessoas"),
    "zh-Hans" to QuantityForms(other = "%d 人"),
    "pl" to QuantityForms(one = "%d osoba", few = "%d osoby", many = "%d osób", other = "%d osoby"),
    "ru" to QuantityForms(one = "%d человек", few = "%d человека", many = "%d человек", other = "%d человека"),
    "uk" to QuantityForms(one = "%d людина", few = "%d людини", many = "%d людей", other = "%d людини"),
)

private fun formattedQuantity(count: Long, localization: String): String? {
    val forms = quantityForms[localization] ?: return null
    val template = when (pluralCategory(count, localization)) {
        ONE -> forms.one ?: forms.other
        FEW -> forms.few ?: forms.other
        MANY -> forms.many ?: forms.other
        else -> forms.other
    }
    return template.replace("%d", count.toString())
}

private const val ONE: String = "one"
private const val FEW: String = "few"
private const val MANY: String = "many"
private const val POLISH: String = "pl"
private const val RUSSIAN: String = "ru"
private const val UKRAINIAN: String = "uk"
private const val FRENCH: String = "fr"
private const val CHINESE: String = "zh"
private const val KOREAN: String = "ko"
private const val TEN: Int = 10
private const val HUNDRED: Int = 100
private const val SLAVIC_FEW_START: Int = 2
private const val SLAVIC_FEW_END: Int = 4
private const val TEEN_START: Int = 12
private const val TEEN_END: Int = 14

private fun pluralCategory(count: Long, localization: String): String {
    val language = localization.substringBefore('-')
    return when (language) {
        POLISH -> polishCategory(count)
        RUSSIAN, UKRAINIAN -> eastSlavicCategory(count)
        FRENCH -> if (count == 0L || count == 1L) ONE else OTHER
        CHINESE, KOREAN -> OTHER
        else -> if (count == 1L) ONE else OTHER
    }
}

private const val OTHER: String = "other"

private fun polishCategory(count: Long): String {
    if (count == 1L) return ONE
    val mod10 = (count % TEN).toInt()
    val mod100 = (count % HUNDRED).toInt()
    if (mod10 in SLAVIC_FEW_START..SLAVIC_FEW_END && mod100 !in TEEN_START..TEEN_END) return FEW
    return MANY
}

private fun eastSlavicCategory(count: Long): String {
    val absolute = kotlin.math.abs(count)
    val mod10 = (absolute % TEN).toInt()
    val mod100 = (absolute % HUNDRED).toInt()
    if (mod10 == 1 && mod100 != TEEN_START - 1) return ONE
    if (mod10 in SLAVIC_FEW_START..SLAVIC_FEW_END && mod100 !in TEEN_START..TEEN_END) return FEW
    return MANY
}

interface MecpEtaFormatter {
    fun format(minutes: Long, localization: String): String
}

private val etaFormatter: MecpEtaFormatter by lazy {
    ServiceLoader.load(MecpEtaFormatter::class.java).firstOrNull()
        ?: MecpEtaFormatter { minutes, _ -> minutes.toString() }
}

private fun MecpEtaFormatter(block: (Long, String) -> String): MecpEtaFormatter = object : MecpEtaFormatter {
    override fun format(minutes: Long, localization: String): String = block(minutes, localization)
}

internal fun readMecpPack(stem: String): String? = readResource("/mecp/$stem.json")

internal fun readMecpLicense(): String? = readResource("/mecp/LICENSE-LANGUAGES")

internal fun mecpEtaText(minutes: Long, localization: String): String = etaFormatter.format(minutes, localization)

fun deviceMecpLanguage(): String {
    val locale = Locale.getDefault()
    return mecpPreferredLocalization(locale.language, locale.country)
}

private fun readResource(path: String): String? =
    MecpResourceAnchor::class.java.getResourceAsStream(path)?.bufferedReader()?.use { it.readText() }

private object MecpResourceAnchor
