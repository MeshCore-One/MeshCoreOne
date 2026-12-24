package one.meshcore.channel

import kotlinx.coroutines.runBlocking
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustChatThreadStore
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.testing.testChannelDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testMessageDto
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
                messages = listOf(testMessageDto(radioID = radioID, channelIndex = 2, text = "msg")),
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

            val wire = ChannelSecret.hashtagChannelString("avion")
            service.setChannel(index = 1, name = wire, passphrase = wire)
            val tag = setChannelFrames(link).last()
            assertEquals(1, tag.index)
            assertEquals("#avion", tag.name)
            assertContentEquals(ChannelSecret.hashtagChannelSecret("avion"), tag.secret)

            val secret = ByteArray(ChannelSecret.SIZE_BYTES) { (it + 1).toByte() }
            service.setChannelWithSecret(index = 2, name = "Ops", secret = secret)
            val priv = setChannelFrames(link).last()
            assertEquals(2, priv.index)
            assertEquals("Ops", priv.name)
            assertContentEquals(secret, priv.secret)
            assertEquals("Ops", service.getChannel(activeRadio, 2)?.name)

            service.setChannel(index = 3, name = "x".repeat(40), passphrase = "pw")
            assertEquals(31, setChannelFrames(link).last().name.length)

            val beforeErr = setChannelFrames(link).size
            assertFailsWith<ChannelServiceError.SecretHashingFailed> {
                service.setChannelWithSecret(index = 1, name = "Bad", secret = ByteArray(15))
            }
            assertEquals(beforeErr, setChannelFrames(link).size)

            service.clearChannel(index = 2)
            val cleared = setChannelFrames(link).last()
            assertEquals(2, cleared.index)
            assertEquals("", cleared.name)
            assertContentEquals(ByteArray(ChannelSecret.SIZE_BYTES), cleared.secret)
            assertNull(service.getChannel(activeRadio, 2))
            assertTrue(
                RustChatThreadStore({ activeRadio }, runtime.hostProvider)
                    .fetchChannelMessages(activeRadio, 2, 10, 0).isEmpty(),
            )
        }
    }

    @Test
    fun clearChannelMessagesAndGetActiveChannelsFilterByMessageHistory() = runBlocking {
        TestRustRuntime("mc1-ch-clear-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioID, publicKey = selfKey)),
                channels = listOf(
                    testChannelDto(
                        radioID = radioID,
                        index = 1,
                        name = "Active",
                        unreadCount = 7,
                        unreadMentionCount = 3,
                        lastMessageDate = 200.0,
                    ),
                    testChannelDto(radioID = radioID, index = 2, name = "Quiet", lastMessageDate = null),
                ),
                messages = listOf(testMessageDto(radioID = radioID, channelIndex = 1, text = "hi")),
            )
            val store = RustConversationListStore(runtime.hostProvider)
            val service = ChannelService(runtime.host, store)

            assertEquals(listOf(1), service.getActiveChannels(radioID).map { it.index })

            service.clearChannelMessages(radioID, channelIndex = 1)
            val channel = service.getChannel(radioID, 1)
            assertEquals(1, channel?.index)
            assertEquals(0, channel?.unreadCount)
            assertEquals(0, channel?.unreadMentionCount)
            assertTrue(
                RustChatThreadStore({ radioID }, runtime.hostProvider)
                    .fetchChannelMessages(radioID, 1, 10, 0).isEmpty(),
            )
        }
    }

    private companion object {
        const val CMD_SET_CHANNEL = 0x20
    }
}
