package one.meshcore.channel

import kotlinx.coroutines.runBlocking
import one.meshcore.chat.MessageService
import one.meshcore.chat.MessageServiceException
import one.meshcore.chat.MessageServiceIdentity
import one.meshcore.chat.sendChannelMessage
import one.meshcore.model.ChannelKind
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustChatThreadStore
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.rust.stores.RustMessageStore
import one.meshcore.testing.testChannelDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testMessageDto
import uniffi.mc1_app.OpError
import uniffi.mc1_ffi.FfiException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChannelServiceTest {
    private val radioID = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
    private val selfKey = ByteArray(32) { 0x31 }

    private data class SetChannelFrame(val index: Int, val name: String, val secret: ByteArray)

    private fun setChannelFrames(link: TestMeshLink): List<SetChannelFrame> = link.sentFrames
        .filter { it.size == 50 && (it[0].toInt() and 0xFF) == CMD_SET_CHANNEL }
        .map { frame ->
            val idx = frame[1].toInt() and 0xFF
            val name = frame.copyOfRange(2, 34).takeWhile { it != 0.toByte() }.toByteArray().decodeToString()
            val secret = frame.copyOfRange(34, 50)
            SetChannelFrame(idx, name, secret)
        }

    @Test
    fun joinPublicHashtagPrivateAndClearWriteWireFramesAndPersist() = runBlocking {
        val link = TestMeshLink(publicKey = selfKey, initialChannels = emptyMap())
        TestRustRuntime("mc1-ch-ops-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioID, publicKey = selfKey)),
            )
            val activeRadio = runtime.connectLink(link)
            val store = RustConversationListStore(runtime.hostProvider)
            val service = ChannelService(runtime.host, store)

            assertFalse(service.hasPublicChannel(activeRadio))

            service.setupPublicChannel()
            val pub = setChannelFrames(link).last()
            assertEquals(ChannelSecret.PUBLIC_CHANNEL_SLOT, pub.index)
            assertEquals(ChannelSecret.PUBLIC_CHANNEL_NAME, pub.name)
            assertContentEquals(ChannelSecret.publicChannelSecret(), pub.secret)
            assertTrue(service.hasPublicChannel(activeRadio))
            assertEquals(ChannelKind.PUBLIC, service.getChannelBySlot(activeRadio, 0)?.kind)

            val wire = ChannelSecret.hashtagChannelString("avion")
            service.setChannel(index = 1, name = wire, passphrase = wire)
            val tag = setChannelFrames(link).last()
            assertEquals(1, tag.index)
            assertEquals("#avion", tag.name)
            assertContentEquals(ChannelSecret.hashtagChannelSecret("avion"), tag.secret)
            assertEquals(ChannelKind.HASHTAG, service.getChannelBySlot(activeRadio, 1)?.kind)

            val secret = ByteArray(ChannelSecret.SIZE_BYTES) { (it + 1).toByte() }
            service.setChannelWithSecret(index = 2, name = "Ops", secret = secret)
            val priv = setChannelFrames(link).last()
            assertEquals(2, priv.index)
            assertEquals("Ops", priv.name)
            assertContentEquals(secret, priv.secret)
            val opsBySlot = assertNotNull(service.getChannelBySlot(activeRadio, 2))
            assertEquals("Ops", opsBySlot.name)
            assertEquals(ChannelKind.PRIVATE, opsBySlot.kind)
            assertEquals(2, opsBySlot.slotIndex)
            assertEquals(opsBySlot.id, service.getChannelBySecret(activeRadio, secret)?.id)
            assertEquals(opsBySlot.id, service.getChannel(opsBySlot.id)?.id)
            assertNull(service.getChannelBySecret(activeRadio, ByteArray(15)))

            val slots = service.getRadioChannelSlots(activeRadio)
            assertEquals(setOf(0, 1, 2), slots.map { it.slotIndex }.toSet())
            assertEquals(opsBySlot.id, slots.first { it.slotIndex == 2 }.channelID)

            service.setChannel(index = 3, name = "x".repeat(40), passphrase = "pw")
            assertEquals(31, setChannelFrames(link).last().name.length)

            val beforeErr = setChannelFrames(link).size
            assertFailsWith<ChannelServiceError.SecretHashingFailed> {
                service.setChannelWithSecret(index = 1, name = "Bad", secret = ByteArray(15))
            }
            assertEquals(beforeErr, setChannelFrames(link).size)

            service.deleteChannel(activeRadio, opsBySlot.id)
            val cleared = setChannelFrames(link).last()
            assertEquals(2, cleared.index)
            assertEquals("", cleared.name)
            assertContentEquals(ByteArray(ChannelSecret.SIZE_BYTES), cleared.secret)
            assertNull(service.getChannelBySlot(activeRadio, 2))
            assertNull(service.getChannel(opsBySlot.id))
            assertTrue(
                RustChatThreadStore({ activeRadio }, runtime.hostProvider)
                    .fetchChannelMessages(activeRadio, opsBySlot.id, 10, 0).isEmpty(),
            )
        }
    }

    @Test
    fun clearChannelMessagesAndGetActiveChannelsFilterByMessageHistory() = runBlocking {
        val activeChannelId = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
        val quietChannelId = Uuid.normalized("C0000000-0000-0000-0000-000000000002")
        TestRustRuntime("mc1-ch-clear-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioID, publicKey = selfKey)),
                channels = listOf(
                    testChannelDto(
                        id = activeChannelId,
                        radioID = radioID,
                        name = "Active",
                        secret = ByteArray(ChannelSecret.SIZE_BYTES) { 0x11 },
                        unreadCount = 7,
                        unreadMentionCount = 3,
                        lastMessageDate = 200.0,
                        slotIndex = null,
                    ),
                    testChannelDto(
                        id = quietChannelId,
                        radioID = radioID,
                        name = "Quiet",
                        secret = ByteArray(ChannelSecret.SIZE_BYTES) { 0x22 },
                        lastMessageDate = null,
                        slotIndex = null,
                    ),
                ),
                messages = listOf(
                    testMessageDto(
                        radioID = radioID,
                        channelID = activeChannelId,
                        status = one.meshcore.model.MessageStatus.CHANNEL_SENT,
                        text = "hi",
                    ),
                ),
            )
            val store = RustConversationListStore(runtime.hostProvider)
            val service = ChannelService(runtime.host, store)

            assertEquals(listOf(activeChannelId), service.getActiveChannels(radioID).map { it.id })

            service.clearChannelMessages(radioID, channelID = activeChannelId)
            val channel = service.getChannel(activeChannelId)
            assertEquals(activeChannelId, channel?.id)
            assertEquals(0, channel?.unreadCount)
            assertEquals(0, channel?.unreadMentionCount)
            assertTrue(
                RustChatThreadStore({ radioID }, runtime.hostProvider)
                    .fetchChannelMessages(radioID, activeChannelId, 10, 0).isEmpty(),
            )

            service.deleteChannel(radioID, quietChannelId)
            assertNull(service.getChannel(quietChannelId))
        }
    }

    @Test
    fun sendingToUnslottedChannelThrowsChannelNotSlotted() = runBlocking {
        TestRustRuntime("mc1-channel-unslotted-send-").use { runtime ->
            val unslottedId = Uuid.random()
            val secret = ByteArray(16) { (it + 0x50).toByte() }
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioID, publicKey = selfKey)),
                channels = listOf(
                    testChannelDto(
                        id = unslottedId,
                        radioID = radioID,
                        slotIndex = null,
                        kind = ChannelKind.PRIVATE,
                        name = "Archived",
                        secret = secret,
                    ),
                ),
            )
            val link = TestMeshLink(publicKey = selfKey)
            val connectedRadio = runtime.connectLink(link)
            assertEquals(radioID, connectedRadio)
            val messageService = MessageService(
                store = RustMessageStore(runtime.hostProvider),
                host = runtime.host,
                activeRadioId = { radioID },
                identity = MessageServiceIdentity(now = { 1_700_000_000.0 }, newMessageId = Uuid::random),
            )

            assertFailsWith<MessageServiceException.ChannelNotSlotted> {
                messageService.sendChannelMessage(
                    radioID = radioID,
                    channelID = unslottedId,
                    text = "cannot transmit without slot",
                )
            }
            assertTrue(
                mapChannelOpError(FfiException.Op(OpError.ChannelNotSlotted)) is ChannelServiceError.ChannelNotSlotted,
            )
        }
    }

    private companion object {
        const val CMD_SET_CHANNEL = 0x20
    }
}
