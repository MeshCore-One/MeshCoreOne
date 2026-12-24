package one.meshcore.chat.translation

import one.meshcore.settings.TranslationTargetPreferences

fun presentMessageTranslation(
    preferences: TranslationTargetPreferences,
    text: String,
    presentSystemTranslation: (String) -> Unit,
) {
    if (preferences.translationOffersEnabled) {
        presentSystemTranslation(text)
    }
}
