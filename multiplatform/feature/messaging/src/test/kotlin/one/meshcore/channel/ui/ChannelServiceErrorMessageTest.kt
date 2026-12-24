package one.meshcore.channel.ui

import one.meshcore.channel.ChannelServiceError
import one.meshcore.core.resources.R
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChannelServiceErrorMessageTest {
    @Test
    fun secretHashingFailedResolvesToItsTranslatedKey() {
        assertEquals(
            R.string.localizable_error_channel_service_secret_hashing_failed,
            ChannelServiceError.SecretHashingFailed().messageResource(),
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
}
