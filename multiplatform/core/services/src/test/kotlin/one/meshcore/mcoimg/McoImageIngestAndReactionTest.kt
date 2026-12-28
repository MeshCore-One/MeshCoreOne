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
import kotlin.test.Test
import kotlin.test.assertEquals

class McoImageIngestAndReactionTest {
    private val sampleIm4 = MCOImageCodec.encodeRaster(
        image = (MCOImageCodec.content("im3:g/5WjAL`NA") as MCOImageContent.Raster).image,
        transport = MCOImageRasterTransport.CHANNEL_DATA,
        nonce = 0,
    ).text

    @Test
    fun `language detector, notifications, and previews hide raw Base91 on MCOimg`() = runTest {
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
