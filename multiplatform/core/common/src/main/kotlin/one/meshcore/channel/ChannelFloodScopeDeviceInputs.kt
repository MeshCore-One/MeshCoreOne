package one.meshcore.channel

import androidx.compose.runtime.Immutable
import one.meshcore.crypto.sha256
import one.meshcore.model.ChannelFloodScope
import one.meshcore.model.Uuid
import one.meshcore.navigation.MeshCoreUrlParser
import uniffi.mc1_ffi.hashtagChannelSecret as ffiHashtagChannelSecret

const val UNSCOPED_FLOOD_SEND_MIN_FIRMWARE_VERSION: Int = 12

data class ChannelFloodScopeDeviceInputs(
    val knownRegions: List<String>,
    val defaultFloodScopeName: String?,
    val supportsUnscopedFloodSend: Boolean,
) {
    companion object {
        fun fromDevice(
            knownRegions: List<String>?,
            defaultFloodScopeName: String?,
            firmwareVersion: Int?,
        ): ChannelFloodScopeDeviceInputs = ChannelFloodScopeDeviceInputs(
            knownRegions = knownRegions.orEmpty(),
            defaultFloodScopeName = defaultFloodScopeName,
            supportsUnscopedFloodSend = (firmwareVersion ?: 0) >= UNSCOPED_FLOOD_SEND_MIN_FIRMWARE_VERSION,
        )
    }
}

sealed interface FloodScope {
    data object Disabled : FloodScope

    data class Region(val name: String) : FloodScope
}

sealed interface ResolvedFloodScope {
    data object Unscoped : ResolvedFloodScope

    data class Scope(val scope: FloodScope) : ResolvedFloodScope
}

object ChannelFloodScopeResolver {
    fun resolve(
        channelFloodScope: ChannelFloodScope,
        deviceDefaultFloodScopeName: String?,
        supportsUnscopedFloodSend: Boolean,
    ): ResolvedFloodScope = when (channelFloodScope) {
        ChannelFloodScope.Inherit ->
            if (!deviceDefaultFloodScopeName.isNullOrEmpty()) {
                ResolvedFloodScope.Scope(FloodScope.Region(deviceDefaultFloodScopeName))
            } else {
                ResolvedFloodScope.Scope(FloodScope.Disabled)
            }

        ChannelFloodScope.AllRegions ->
            if (supportsUnscopedFloodSend) {
                ResolvedFloodScope.Unscoped
            } else {
                ResolvedFloodScope.Scope(FloodScope.Disabled)
            }

        is ChannelFloodScope.Region -> ResolvedFloodScope.Scope(FloodScope.Region(channelFloodScope.name))
    }
}

object ChannelSecret {
    const val SIZE_BYTES: Int = MeshCoreUrlParser.CHANNEL_SECRET_SIZE_BYTES

    const val PUBLIC_CHANNEL_SLOT: Int = 0

    const val PUBLIC_CHANNEL_NAME: String = "Public"

    // Fixed MeshCore public-channel wire key; expose copies via publicChannelSecret().
    private val PUBLIC_CHANNEL_SECRET_BYTES: ByteArray = byteArrayOf(
        0x8B.toByte(), 0x33, 0x87.toByte(), 0xE9.toByte(),
        0xC5.toByte(), 0xCD.toByte(), 0xEA.toByte(), 0x6A,
        0xC9.toByte(), 0xE5.toByte(), 0xED.toByte(), 0xBA.toByte(),
        0xA1.toByte(), 0x15, 0xCD.toByte(), 0x72,
    )

    // Empty passphrase yields 16 zero bytes to round-trip with isChannelConfigured;
    // non-empty uses SHA-256[0:16].
    fun hashSecret(passphrase: String): ByteArray {
        if (passphrase.isEmpty()) return ByteArray(SIZE_BYTES)
        return sha256(passphrase.encodeToByteArray()).copyOf(SIZE_BYTES)
    }

    fun validateSecret(secret: ByteArray): Boolean = secret.size == SIZE_BYTES

    fun isChannelConfigured(name: String, secret: ByteArray): Boolean = name.isNotEmpty() || !isZeroSecret(secret)

    fun publicChannelSecret(): ByteArray = PUBLIC_CHANNEL_SECRET_BYTES.copyOf()

    fun hasStableSecret(secret: ByteArray): Boolean = secret.isNotEmpty() && !isZeroSecret(secret)

    // Keep the leading # before hashing to match MeshCore clients.
    fun hashtagChannelString(cleanName: String): String = "#$cleanName"

    fun hashtagChannelSecret(cleanName: String): ByteArray = ffiHashtagChannelSecret(hashtagChannelString(cleanName))

    private fun isZeroSecret(secret: ByteArray): Boolean = secret.all { it == ZERO_BYTE }

    private const val ZERO_BYTE: Byte = 0
}

@Immutable
data class RadioChannelSlot(val slotIndex: Int, val channelID: Uuid)

fun interface ChannelSlotOccupantChanged {
    suspend fun onOccupantChanged(radioID: Uuid, slots: Set<Int>)
}

class DefaultFloodScopeVerificationFailed(val expected: String?, val actual: String?) :
    Exception("Default flood scope verification failed: expected $expected, got $actual")

sealed class RegionDiscoverUiResult {
    data object SendFailed : RegionDiscoverUiResult()
    data object NoRepeaters : RegionDiscoverUiResult()
    data object ErrorLoading : RegionDiscoverUiResult()

    data class Completed(val newRegions: List<String>, val allTableFull: Boolean) : RegionDiscoverUiResult()
}
