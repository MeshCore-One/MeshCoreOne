package one.meshcore.mecp

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import one.meshcore.map.containsIgnoringCaseAndDiacritics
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
    data class Extraction(
        val personCount: Long? = null,
        val timestampHHMM: String? = null,
        val eta: Long? = null,
        val displayTail: String? = null,
    )

    fun decode(input: String): MECPMessage? {
        val match = messagePattern.matchEntire(removingLineEnding(input)) ?: return null
        val severity = match.groupValues[SEVERITY_GROUP].toIntOrNull()
            ?.let(MECPMessage.Severity::fromRaw)
            ?: return null
        val codes = match.groupValues[CODES_GROUP].split(' ')
        val freetext = match.groups[FREETEXT_GROUP]?.value
        return MECPMessage(severity, codes, freetext)
    }

    internal fun matchesEnvelope(input: String): Boolean = messagePattern.matches(removingLineEnding(input))

    internal fun extracted(freetext: String?, codes: List<String>): Extraction {
        if (freetext == null) return Extraction()
        val claimed = mutableListOf<IntRange>()
        val removed = mutableListOf<IntRange>()
        appDesignator(freetext, codes)?.let { claimed += it }
        val timestamp = firstTimestamp(freetext, claimed)?.also {
            claimed += it.range
            removed += it.range
        }
        val pax = firstPax(freetext, claimed)?.also {
            claimed += it.range
            removed += it.range
        }
        val eta = if (codes.contains(ETA_CODE)) {
            duration(freetext, claimed)?.also { removed += it.range }
        } else {
            null
        }
        return Extraction(
            personCount = pax?.value,
            timestampHHMM = timestamp?.value,
            eta = eta?.value,
            displayTail = removing(removed, freetext),
        )
    }

    internal const val ETA_CODE: String = "R03"

    private const val SEVERITY_GROUP: Int = 1
    private const val CODES_GROUP: Int = 2
    private const val FREETEXT_GROUP: Int = 3
    private const val COUNT_GROUP: Int = 1
    private const val MINUTES_GROUP: Int = 2
    private const val HOUR_GROUP: Int = 1
    private const val MINUTE_GROUP: Int = 2
    private const val MAX_HOUR: Int = 23
    private const val CLOCK_PART_DIGITS: Int = 2
    private const val MINUTES_PER_HOUR: Long = 60
    private const val MINUTES_PER_DAY: Long = 1440

    private val messagePattern = Regex(
        "^MECP/([0-3])/([A-Z][0-9]{2}(?: [A-Z][0-9]{2})*)" +
            "(?: ([^ \\t\\n\\f\\r\\u0085\\u2028\\u2029]" +
            "(?:[^\\n\\f\\r\\u0085\\u2028\\u2029]*[^ \\t\\n\\f\\r\\u0085\\u2028\\u2029])?))?$",
    )

    private val paxPattern = Regex("0*([1-9][0-9]*) ?[Pp][Aa][Xx]")

    private val timestampPattern = Regex("@(2[0-3]|[01][0-9]|[0-9]):?([0-5][0-9])")

    private val privateUseCodePattern = Regex("U[0-9]{2}")
    private val appDesignatorPattern = Regex("^[a-z][a-z0-9-]{0,31}")
    private val bareDurationPattern = Regex("^(?:[Ee][Tt][Aa] ?)?([0-9]+)")

    private enum class DurationUnit(val pattern: Regex, val minutesPerUnit: Long) {
        HOURS_MINUTES(Regex("(?:[Ee][Tt][Aa] ?)?([0-9]+) ?[Hh] ?([0-9]+) ?[Mm][Ii][Nn]"), MINUTES_PER_HOUR),
        HOURS(Regex("(?:[Ee][Tt][Aa] ?)?([0-9]+) ?[Hh]"), MINUTES_PER_HOUR),
        MINUTES(Regex("(?:[Ee][Tt][Aa] ?)?([0-9]+) ?[Mm][Ii][Nn]"), 1),
        DAYS(Regex("(?:[Ee][Tt][Aa] ?)?([0-9]+) ?[Dd]"), MINUTES_PER_DAY),
    }

    private val boundary: Set<Char> = buildBoundary()

    internal fun removingLineEnding(input: String): String {
        var end = input.length
        if (end > 0 && input[end - 1] == '\n') end -= 1
        if (end > 0 && input[end - 1] == '\r') end -= 1
        return if (end == input.length) input else input.substring(0, end)
    }

    private fun overlaps(claimed: List<IntRange>, range: IntRange): Boolean =
        claimed.any { it.first <= range.last && range.first <= it.last }

    private fun isBounded(range: IntRange, text: String): Boolean {
        val before = range.first == 0 || boundary.contains(text[range.first - 1])
        val after = range.last + 1 == text.length || boundary.contains(text[range.last + 1])
        return before && after
    }

    // MECP §6.1 rule 9: claim the app designator when any U code is present so it is not
    // re-read as a duration.
    private fun appDesignator(text: String, codes: List<String>): IntRange? {
        if (codes.none { privateUseCodePattern.matches(it) }) return null
        val match = appDesignatorPattern.find(text) ?: return null
        return match.range.takeIf { isBounded(it, text) }
    }

    private fun firstTimestamp(text: String, claimed: List<IntRange>): Claim<String>? {
        var cursor = 0
        while (cursor < text.length) {
            val match = timestampPattern.find(text, cursor) ?: return null
            if (isBounded(match.range, text) && !overlaps(claimed, match.range)) {
                val hour = match.groupValues[HOUR_GROUP].padStart(CLOCK_PART_DIGITS, '0')
                return Claim(hour + match.groupValues[MINUTE_GROUP], match.range)
            }
            cursor = match.range.last + 1
        }
        return null
    }

    private fun firstPax(text: String, claimed: List<IntRange>): Claim<Long>? {
        var cursor = 0
        while (cursor < text.length) {
            val match = paxPattern.find(text, cursor) ?: return null
            val countGroup = match.groups[COUNT_GROUP] ?: return null
            val digits = match.range.first..countGroup.range.last
            if (isBounded(match.range, text) &&
                !overlaps(claimed, match.range) &&
                isValidNumber(text, digits)
            ) {
                val count = countGroup.value.toLongOrNull() ?: return null
                return Claim(count, match.range)
            }
            cursor = match.range.last + 1
        }
        return null
    }

    private fun duration(text: String, claimed: List<IntRange>): Claim<Long>? =
        DurationUnit.entries.mapNotNull { firstDuration(it, text, claimed) }.minByOrNull { it.range.first }
            ?: bareDuration(text, claimed)

    private fun firstDuration(unit: DurationUnit, text: String, claimed: List<IntRange>): Claim<Long>? {
        var cursor = 0
        while (cursor < text.length) {
            val match = unit.pattern.find(text, cursor) ?: return null
            if (!isBounded(match.range, text)) {
                cursor = match.range.first + 1
                continue
            }
            val count = match.groups[COUNT_GROUP]
            val extra = if (unit == DurationUnit.HOURS_MINUTES) match.groups[MINUTES_GROUP]?.value else null
            if (count != null && !overlaps(claimed, match.range) && isValidNumber(text, count.range)) {
                val minutes = minutes(count.value, extra, unit)
                if (minutes != null && minutes > 0) return Claim(minutes, match.range)
            }
            cursor = match.range.last + 1
        }
        return null
    }

    private fun bareDuration(text: String, claimed: List<IntRange>): Claim<Long>? {
        val match = bareDurationPattern.find(text) ?: return null
        val digits = match.groups[COUNT_GROUP] ?: return null
        if (overlaps(claimed, match.range) || !isBounded(match.range, text)) return null
        if (isFollowedByFractionOrClockMinutes(text, match.range.last + 1)) return null
        if (isColonClockMinutes(text, digits.range)) return null
        val minutes = digits.value.toLongOrNull() ?: return null
        return if (minutes > 0) Claim(minutes, match.range) else null
    }

    private fun minutes(count: String, extra: String?, unit: DurationUnit): Long? {
        val value = count.toLongOrNull() ?: return null
        if (value > Long.MAX_VALUE / unit.minutesPerUnit) return null
        val scaled = value * unit.minutesPerUnit
        if (extra == null) return scaled
        val extraMinutes = extra.toLongOrNull() ?: return null
        if (scaled > Long.MAX_VALUE - extraMinutes) return null
        return scaled + extraMinutes
    }

    private fun isValidNumber(text: String, digits: IntRange): Boolean =
        !isDecimalFraction(text, digits.first) && !isColonClockMinutes(text, digits)

    private fun isDecimalFraction(text: String, start: Int): Boolean {
        if (start < 2) return false
        val separator = text[start - 1]
        return (separator == '.' || separator == ',') && text[start - 2].isAsciiDigit()
    }

    private fun isColonClockMinutes(text: String, digits: IntRange): Boolean {
        if (digits.last - digits.first + 1 != CLOCK_PART_DIGITS) return false
        if (text[digits.first] !in '0'..'5' || !text[digits.last].isAsciiDigit()) return false
        val colon = digits.first - 1
        if (colon < 1 || text[colon] != ':') return false
        var hourStart = colon - 1
        if (!text[hourStart].isAsciiDigit()) return false
        if (hourStart > 0 && text[hourStart - 1].isAsciiDigit()) hourStart -= 1
        if (hourStart > 0 && text[hourStart - 1].isAsciiDigit()) return false
        val hour = text.substring(hourStart, colon).toIntOrNull() ?: return false
        return hour <= MAX_HOUR
    }

    private fun isFollowedByFractionOrClockMinutes(text: String, end: Int): Boolean {
        if (end >= text.length) return false
        return when (text[end]) {
            '.', ',' -> end + 1 < text.length && text[end + 1].isAsciiDigit()
            ':' ->
                end + CLOCK_PART_DIGITS < text.length &&
                    text[end + 1] in '0'..'5' &&
                    text[end + 2].isAsciiDigit()
            else -> false
        }
    }

    private fun removing(ranges: List<IntRange>, text: String): String? {
        if (ranges.isEmpty()) return if (text.isBlank()) null else text
        val result = StringBuilder(text)
        for (range in ranges.sortedByDescending { it.first }) {
            result.delete(range.first, range.last + 1)
        }
        val collapsed = result.split(' ').filter { it.isNotEmpty() }.joinToString(" ").trim()
        return collapsed.ifEmpty { null }
    }

    private data class Claim<T>(val value: T, val range: IntRange)
}

private val boundaryCodeRanges: List<IntRange> = listOf(0x2000..0x200A, 0x2018..0x201D, 0x300C..0x300F)

private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

private fun buildBoundary(): Set<Char> {
    val listed = "\t\n\u000C\r ,.;:!?'\"()[]{}" +
        "    　" +
        "،؛؟۔" +
        "«»–—…" +
        "、。【】" +
        "！（），．：；？"
    return buildSet {
        addAll(listed.asIterable())
        for (range in boundaryCodeRanges) {
            for (code in range) add(code.toChar())
        }
    }
}

data class MECPMessage(val severity: Severity, val codes: List<String>, val freetext: String?) {
    enum class Severity(val raw: Int) {
        MAYDAY(0),
        URGENT(1),
        SAFETY(2),
        ROUTINE(3),
        ;

        companion object {
            fun fromRaw(raw: Int): Severity? = entries.firstOrNull { it.raw == raw }
        }
    }

    private val extraction: MECPDecode.Extraction by lazy { MECPDecode.extracted(freetext, codes) }

    val personCount: Long?
        get() = extraction.personCount

    val timestampHHMM: String?
        get() = extraction.timestampHHMM

    val eta: Long?
        get() = extraction.eta

    val displayTail: String?
        get() = extraction.displayTail

    companion object {
        const val MAX_UTF8_BYTES: Int = 200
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
