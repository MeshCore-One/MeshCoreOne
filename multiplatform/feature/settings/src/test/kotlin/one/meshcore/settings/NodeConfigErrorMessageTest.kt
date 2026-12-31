package one.meshcore.settings

import one.meshcore.backup.AppBackupError
import one.meshcore.core.resources.R
import one.meshcore.settings.ui.formatArgs
import one.meshcore.settings.ui.nodeConfigFailureResource
import one.meshcore.settings.ui.nodeConfigUserFacingMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull

class NodeConfigErrorMessageTest {
    @Test
    fun thePrivateKeyMessageStatesTheLengthThePlannerRequires() {
        val thirtyTwoByteKeyHex = "ab".repeat(32)
        val error = NodeConfigError.InvalidPrivateKey(hexLength = thirtyTwoByteKeyHex.length)

        assertEquals(
            listOf(thirtyTwoByteKeyHex.length, KeyGenerationService.EXPANDED_PRIVATE_KEY_SIZE * 2),
            error.formatArgs(emptyMap()),
        )
    }

    @Test
    fun aFileTheDecoderRefusesGetsItsOwnMessage() {
        val decodeFailure = assertFails { parseNodeConfigPreview("{\"name\": ") }

        assertEquals(
            R.string.android_settings_config_import_error_invalid_file,
            nodeConfigFailureResource(decodeFailure),
        )
        assertNull(nodeConfigFailureResource(IllegalStateException("no mapping")))
    }

    @Test
    fun malformedTextEncodingUsesTheLocalizedInvalidFileMessage() {
        val error = assertFails { byteArrayOf(0x80.toByte()).decodeToString(throwOnInvalidSequence = true) }
        assertEquals(R.string.android_settings_config_import_error_invalid_file, nodeConfigFailureResource(error))
    }

    @Test
    fun oversizedConfigFileUsesTheLocalizedInvalidFileMessage() {
        val error = AppBackupError.FileTooLarge(actualBytes = 3 * 1024 * 1024, maxBytes = 2 * 1024 * 1024)
        assertEquals(R.string.android_settings_config_import_error_invalid_file, nodeConfigFailureResource(error))
    }

    @Test
    fun anUnmappedFaultShowsFallbackNotEnglish() {
        val error = IllegalStateException("radio down")
        assertEquals(
            "export fail",
            nodeConfigUserFacingMessage(error, mapped = { null }, fallback = "export fail"),
        )
        assertEquals(
            "mapped",
            nodeConfigUserFacingMessage(error, mapped = { "mapped" }, fallback = "export fail"),
        )
    }
}
