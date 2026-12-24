package one.meshcore.chat.translation

import one.meshcore.mcoimg.MCOImageCodec
import one.meshcore.meshseq.MeshSeqCodec

fun MessageLanguageDetector.eligibleDetectionSample(text: String): String? {
    if (MCOImageCodec.isMCOImageText(text)) return null
    val prose = MeshSeqCodec.proseExcludingSequences(text)
    if (prose.isEmpty()) return null
    val sample = detectionSample(prose)
    val letters = letterCount(sample)
    val eligible = letters >= MINIMUM_LETTER_COUNT ||
        (letters >= MINIMUM_SHORT_LETTER_COUNT && sample.any { it.isWhitespace() })
    return if (eligible) sample else null
}

fun MessageLanguageDetector.dominantLanguage(text: String, hypothesis: Pair<String, Double>?): DetectedLanguage {
    val sample = eligibleDetectionSample(text) ?: return DetectedLanguage.Undetermined
    val letters = letterCount(sample)
    val language = hypothesis?.first?.let(::collapsedLanguageCode)
        ?.takeIf { it.isNotEmpty() && it != UNDETERMINED_TAG }
    val confidence = hypothesis?.second ?: 0.0
    val confident = confidence >= MINIMUM_CONFIDENCE ||
        (letters < MINIMUM_LETTER_COUNT && confidence >= MINIMUM_SHORT_CONFIDENCE)
    return if (language != null && confident) {
        DetectedLanguage.Identified(language)
    } else {
        DetectedLanguage.Undetermined
    }
}
