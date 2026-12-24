package one.meshcore.mcoimg

import kotlinx.coroutines.test.runTest
import one.meshcore.chat.renderConversationPreviewText
import one.meshcore.chat.translation.DetectedLanguage
import one.meshcore.chat.translation.MessageLanguageDetector
import one.meshcore.chat.translation.dominantLanguage
import one.meshcore.notification.ActiveConversationState
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.NotificationCoordinatorEdges
import one.meshcore.notification.NotificationFixtures
import one.meshcore.notification.RecordingPoster
import one.meshcore.textrules.TextRulesPreference
import one.meshcore.textrules.firstMatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class McoImageIngestAndReactionTest {
    private val sampleIm4 = MCOImageCodec.text(fromAppPayload = MCOImageCodec.channelAppPayload("im3:g/5WjAL`NA"))

    @Test
    fun `text rules, language detector, notifications, and previews hide raw Base91 on MCOimg`() = runTest {
        val prefs = TextRulesPreference()
            .withRule(
                TextRulesPreference.Rule(
                    phrase = "g/5Wj",
                    lookIn = TextRulesPreference.Rule.LookIn.MESSAGE,
                    match = TextRulesPreference.Rule.Match.CONTAINS,
                ),
            )
            .withRule(
                TextRulesPreference.Rule(
                    phrase = "Spammer",
                    lookIn = TextRulesPreference.Rule.LookIn.SENDER,
                    match = TextRulesPreference.Rule.Match.WHOLE_FIELD,
                ),
            )
        assertNull(prefs.firstMatch(body = sampleIm4, sender = "Alice"))
        assertEquals("Spammer", prefs.firstMatch(body = sampleIm4, sender = "Spammer")?.rule?.phrase)

        assertEquals(
            DetectedLanguage.Undetermined,
            MessageLanguageDetector.dominantLanguage(sampleIm4, "en" to RECOGNIZER_CONFIDENCE),
        )

        val poster = RecordingPoster()
        val coordinator = NotificationCoordinator(
            poster = poster,
            activeConversation = ActiveConversationState(),
            scope = backgroundScope,
            now = { BASE_TIME },
            edges = NotificationCoordinatorEdges(mcoImageLabel = { CUSTOM_PIXEL_LABEL }),
        )
        coordinator.postDirectMessage(NotificationFixtures.contact(), sampleIm4, NotificationFixtures.CONTACT, false)
        assertEquals(CUSTOM_PIXEL_LABEL, poster.directPosts.single().body)

        assertEquals(
            CUSTOM_PIXEL_LABEL,
            renderConversationPreviewText(sampleIm4) { CUSTOM_PIXEL_LABEL },
        )
    }

    private companion object {
        const val BASE_TIME = 1_700_000_000.0
        const val RECOGNIZER_CONFIDENCE = 0.99
        const val CUSTOM_PIXEL_LABEL = "Localized pixel art"
    }
}
