package one.meshcore.channel

import one.meshcore.backup.ChannelDto
import one.meshcore.contact.MAX_USABLE_NAME_BYTES
import one.meshcore.contact.utf8BytePrefix
import one.meshcore.model.ChannelFloodScope
import one.meshcore.model.Uuid
import one.meshcore.navigation.MeshCoreDeepLink
import one.meshcore.navigation.MeshCoreUrlParser
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.ffi.toFfiChannelId
import one.meshcore.rust.ffi.toFfiChannelSecret16
import one.meshcore.rust.ffi.toFfiRadioId
import one.meshcore.rust.toException
import uniffi.mc1_app.OpError
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiRadioWrite

interface ChannelLocalUpdates {
    suspend fun updateChannelFloodScope(channelID: Uuid, scope: ChannelFloodScope)

    suspend fun clearChannelUnreadCount(channelID: Uuid)
}

class ChannelService(private val host: RustRuntimeHost, val store: ChannelStore) {
    suspend fun setChannel(index: Int, name: String, passphrase: String) {
        writeChannel(index, name.utf8BytePrefix(MAX_USABLE_NAME_BYTES), ChannelSecret.hashSecret(passphrase))
    }

    suspend fun setChannelWithSecret(index: Int, name: String, secret: ByteArray) {
        if (!ChannelSecret.validateSecret(secret)) throw ChannelServiceError.SecretHashingFailed()
        writeChannel(index, name.utf8BytePrefix(MAX_USABLE_NAME_BYTES), secret)
    }

    suspend fun setChannelFloodScope(channelID: Uuid, scope: ChannelFloodScope) {
        store.updateChannelFloodScope(channelID, scope)
    }

    suspend fun clearChannel(index: Int) {
        host.execOp(errorMapper = ::mapChannelOpError) { rt, c ->
            rt.applyRadioWrite(FfiRadioWrite.ClearChannel(index.toUByte()), c)
        }
    }

    suspend fun deleteChannel(radioID: Uuid, channelID: Uuid) {
        host.execOp(errorMapper = ::mapChannelOpError) { rt, c ->
            rt.applyRadioWrite(FfiRadioWrite.DeleteChannel(radioID.toFfiRadioId(), channelID.toFfiChannelId()), c)
        }
    }

    private suspend fun writeChannel(index: Int, name: String, secret: ByteArray) {
        host.execOp(errorMapper = ::mapChannelOpError) { rt, c ->
            rt.applyRadioWrite(FfiRadioWrite.SetChannel(index.toUByte(), name, secret.toFfiChannelSecret16()), c)
        }
    }

    suspend fun clearChannelMessages(radioID: Uuid, channelID: Uuid) {
        store.clearChannelConversation(radioID, channelID)
    }

    suspend fun setupPublicChannel() {
        setChannelWithSecret(
            index = ChannelSecret.PUBLIC_CHANNEL_SLOT,
            name = ChannelSecret.PUBLIC_CHANNEL_NAME,
            secret = ChannelSecret.publicChannelSecret(),
        )
    }

    suspend fun getChannels(radioID: Uuid): List<ChannelDto> = store.fetchChannels(radioID)

    suspend fun getChannel(channelID: Uuid): ChannelDto? = store.fetchChannelById(channelID)

    suspend fun getChannelBySlot(radioID: Uuid, slotIndex: Int): ChannelDto? = store.fetchChannel(radioID, slotIndex)

    suspend fun getChannelBySecret(radioID: Uuid, secret: ByteArray): ChannelDto? {
        if (!ChannelSecret.validateSecret(secret)) return null
        return store.fetchChannelBySecret(radioID, secret)
    }

    suspend fun getRadioChannelSlots(radioID: Uuid): List<RadioChannelSlot> = store.fetchRadioChannelSlots(radioID)

    suspend fun getActiveChannels(radioID: Uuid): List<ChannelDto> =
        store.fetchChannels(radioID).filter { it.lastMessageDate != null }

    suspend fun hasPublicChannel(radioID: Uuid): Boolean =
        store.fetchChannel(radioID, ChannelSecret.PUBLIC_CHANNEL_SLOT) != null
}

internal fun mapChannelOpError(error: FfiException): Throwable =
    if (error is FfiException.Op && error.error is OpError.ChannelNotSlotted) {
        ChannelServiceError.ChannelNotSlotted()
    } else {
        ChannelServiceError.SessionError(error.toException())
    }

sealed class ChannelServiceError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class SecretHashingFailed : ChannelServiceError("Failed to hash channel secret.")

    class ChannelNotSlotted : ChannelServiceError("Channel is not assigned to a radio slot.")

    class SessionError(cause: Throwable) : ChannelServiceError(cause.message ?: "Session error", cause)
}

object ChannelSlots {
    const val USER_CHANNEL_MIN_SLOT: Int = ChannelSecret.PUBLIC_CHANNEL_SLOT + 1

    fun availableSlots(usedSlots: Set<Int>, maxChannels: Int): List<Int> = if (maxChannels > USER_CHANNEL_MIN_SLOT) {
        (USER_CHANNEL_MIN_SLOT until maxChannels).filter { it !in usedSlots }
    } else {
        emptyList()
    }

    fun hasPublicChannel(usedSlots: Set<Int>): Boolean = ChannelSecret.PUBLIC_CHANNEL_SLOT in usedSlots
}

interface ChannelStore : ChannelLocalUpdates {
    suspend fun fetchChannels(radioID: Uuid): List<ChannelDto>

    suspend fun fetchChannelById(id: Uuid): ChannelDto?

    suspend fun fetchChannel(radioID: Uuid, index: Int): ChannelDto?

    suspend fun fetchChannelBySecret(radioID: Uuid, secret: ByteArray): ChannelDto? = null

    suspend fun fetchRadioChannelSlots(radioID: Uuid): List<RadioChannelSlot> = emptyList()

    suspend fun deleteMessagesForChannel(radioID: Uuid, channelID: Uuid)

    suspend fun clearChannelConversation(radioID: Uuid, channelID: Uuid) {
        deleteMessagesForChannel(radioID, channelID)
        clearChannelUnreadCount(channelID)
    }
}

fun channelDisplayName(name: String, slotIndex: Int?, defaultName: (Int) -> String): String =
    name.ifEmpty { slotIndex?.let(defaultName).orEmpty() }

fun ChannelDto.displayName(defaultName: (Int) -> String): String = channelDisplayName(name, slotIndex, defaultName)

object ChannelUri {
    fun export(name: String, secret: ByteArray, floodScope: ChannelFloodScope = ChannelFloodScope.Inherit): String {
        val region = (floodScope as? ChannelFloodScope.Region)?.name?.takeIf { it.isNotEmpty() }
        return MeshCoreUrlParser.exportChannelUri(name = name, secret = secret, regionScope = region)
    }

    fun parse(string: String): MeshCoreDeepLink.Channel? = MeshCoreUrlParser.parseChannelUrl(string)
}
