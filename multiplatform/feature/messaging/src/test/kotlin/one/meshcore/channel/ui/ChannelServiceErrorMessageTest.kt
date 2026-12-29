package one.meshcore.channel.ui

import one.meshcore.channel.ChannelSecret
import one.meshcore.channel.ChannelServiceError
import one.meshcore.core.resources.R
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.model.ChannelKind
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.testChannelDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChannelServiceErrorMessageTest {
    @Test
    fun secretHashingFailedResolvesToItsTranslatedKey() {
        assertEquals(
            R.string.localizable_error_channel_service_secret_hashing_failed,
            ChannelServiceError.SecretHashingFailed().messageResource(),
        )
    }

    @Test
    fun channelNotSlottedResolvesToItsTranslatedKey() {
        assertEquals(
            R.string.android_localizable_error_channel_not_slotted,
            ChannelServiceError.ChannelNotSlotted().messageResource(),
        )
    }

    @Test
    fun aWrappedBridgeTimeoutReadsAsATimeout() {
        val wrapped = ChannelServiceError.SessionError(MeshBridgeException(BridgeErrorCode.TIMEOUT, ""))
        assertEquals(R.string.localizable_error_mesh_core_timeout, wrapped.messageResource())
    }

    @Test
    fun aWrappedBridgeDataTooLargeFillsActualAndMaximum() {
        val wrapped = ChannelServiceError.SessionError(
            MeshBridgeException(
                BridgeErrorCode.DATA_TOO_LARGE,
                "data too large: 4000 > 255",
                dataTooLargeActual = 4000,
                dataTooLargeMax = 255,
            ),
        )
        assertEquals(R.string.localizable_error_mesh_core_data_too_large, wrapped.messageResource())
        assertEquals(listOf(4000, 255), wrapped.messageFormatArgs())
    }

    @Test
    fun anUnmodeledCauseHasNoResourceSoTheSurfaceUsesErrorOccurred() {
        assertNull(ChannelServiceError.SessionError(IllegalStateException("socket closed")).messageResource())
    }

    @Test
    fun hashtagChannelInNonZeroSlotNeverEnablesSecureWindowWhilePrivateChannelDoes() {
        val hashtagSecret = ChannelSecret.hashtagChannelSecret("ops")
        val hashtagSlotted = testChannelDto(
            radioID = ChatFixtures.RADIO,
            name = "#ops",
            slotIndex = 3,
            secret = hashtagSecret,
            kind = ChannelKind.HASHTAG,
        )
        val hashtagUnslotted = testChannelDto(
            radioID = ChatFixtures.RADIO,
            name = "#ops",
            slotIndex = null,
            secret = hashtagSecret,
            kind = ChannelKind.HASHTAG,
        )
        val publicChannel = testChannelDto(
            radioID = ChatFixtures.RADIO,
            name = "Public",
            slotIndex = 0,
            kind = ChannelKind.PUBLIC,
        )
        val privateChannel = testChannelDto(
            radioID = ChatFixtures.RADIO,
            name = "Team",
            slotIndex = 2,
            secret = ByteArray(ChannelSecret.SIZE_BYTES) { 0x5A },
            kind = ChannelKind.PRIVATE,
        )
        val privateUnslotted = testChannelDto(
            radioID = ChatFixtures.RADIO,
            name = "Archived",
            slotIndex = null,
            secret = ByteArray(ChannelSecret.SIZE_BYTES) { 0x5B },
            kind = ChannelKind.PRIVATE,
        )

        assertFalse(channelRequiresSecureWindow(hashtagSlotted))
        assertFalse(channelRequiresSecureWindow(hashtagUnslotted))
        assertFalse(channelRequiresSecureWindow(publicChannel))
        assertTrue(channelRequiresSecureWindow(privateChannel))
        assertTrue(channelRequiresSecureWindow(privateUnslotted))

        assertEquals(R.string.chats_channel_info_channel_type_hashtag, hashtagSlotted.typeLabelRes())
        assertEquals(R.string.chats_channel_info_channel_type_hashtag, hashtagUnslotted.typeLabelRes())
        assertEquals(R.string.chats_channel_info_channel_type_public, publicChannel.typeLabelRes())
        assertEquals(R.string.chats_channel_info_channel_type_private, privateChannel.typeLabelRes())
        assertEquals(R.string.chats_channel_info_channel_type_private, privateUnslotted.typeLabelRes())

        assertEquals(ChannelAvatarGlyph.HASHTAG, channelAvatarGlyph(hashtagSlotted))
        assertEquals(ChannelAvatarGlyph.PUBLIC, channelAvatarGlyph(publicChannel))
        assertEquals(ChannelAvatarGlyph.PRIVATE, channelAvatarGlyph(privateChannel))
    }
}
