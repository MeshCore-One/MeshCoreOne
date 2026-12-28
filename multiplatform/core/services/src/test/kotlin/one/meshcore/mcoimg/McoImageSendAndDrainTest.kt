package one.meshcore.mcoimg

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.DeviceDto
import one.meshcore.chat.ChannelMessageEnvelope
import one.meshcore.chat.MessageService
import one.meshcore.chat.MessageServiceException
import one.meshcore.chat.MessageServiceIdentity
import one.meshcore.chat.createPendingChannelMessage
import one.meshcore.chat.enqueueChannel
import one.meshcore.chat.prepareMCOImageForResend
import one.meshcore.chat.sendChannelMessage
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustMessageStore
import one.meshcore.rustffi.toMc1Uuid
import one.meshcore.testing.chat.ChatFixtures
import uniffi.mc1_ffi.FfiSessionAction
import uniffi.mc1_ffi.encodeBase91
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class McoImageSendAndDrainTest {
    private val sampleRaster = (MCOImageCodec.content("im3:g/5WjAL`NA") as MCOImageContent.Raster).image
    private val sampleIm3 = MCOImageCodec.encodeRaster(
        image = sampleRaster,
        transport = MCOImageRasterTransport.DIRECT,
        nonce = 0,
    ).text
    private val sampleIm4Encoded = MCOImageCodec.encodeRaster(
        image = sampleRaster,
        transport = MCOImageRasterTransport.CHANNEL_DATA,
        senderNameByteCount = 0,
        nonce = 0,
    )
    private val sampleIm4 = sampleIm4Encoded.text

    private data class RecordedChannelSend(
        val messageId: Uuid,
        val channelIndex: Int,
        val text: String,
        val forceGroupText: Boolean,
    )

    private class ObservingChannelRecorder {
        val channelSends = mutableListOf<RecordedChannelSend>()

        fun dispatch(action: FfiSessionAction) {
            if (action is FfiSessionAction.EnqueueChannelMessage) {
                channelSends += RecordedChannelSend(
                    messageId = action.messageId.toMc1Uuid(),
                    channelIndex = action.channelIndex.toInt(),
                    text = action.text,
                    forceGroupText = action.forceGroupText,
                )
            }
        }
    }

    private fun testDevice(firmwareVersion: Int, nodeName: String = NODE_NAME) = DeviceDto(
        id = ChatFixtures.RADIO,
        radioID = ChatFixtures.RADIO,
        publicKey = ByteArray(32) { (it + 1).toByte() },
        nodeName = nodeName,
        firmwareVersion = firmwareVersion,
        firmwareVersionString = "v1.11.0",
        manufacturerName = "Test",
        buildDate = "2025-12-20",
        maxContacts = 100,
        maxChannels = 8,
        frequency = 915_000,
        bandwidth = 250_000,
        spreadingFactor = 10,
        codingRate = 5,
        txPower = 20,
        maxTxPower = 20,
        latitude = 0.0,
        longitude = 0.0,
        blePin = 0,
        clientRepeat = false,
        pathHashMode = 0,
        manualAddContacts = false,
        autoAddConfig = 0,
        autoAddMaxHops = 0,
        multiAcks = 2,
        telemetryModeBase = 2,
        telemetryModeLoc = 0,
        telemetryModeEnv = 0,
        advertLocationPolicy = 0,
        lastConnected = NOW_SECONDS,
        lastContactSync = 0,
        isActive = true,
    )

    private suspend fun withRustChannelService(
        firmwareVersion: Int,
        nodeName: String = NODE_NAME,
        block: suspend (TestRustRuntime, DeviceDto, MessageService, RustMessageStore, ObservingChannelRecorder) -> Unit,
    ) {
        val device = testDevice(firmwareVersion, nodeName)
        TestRustRuntime(
            "mc1-mcoimg-preflight-",
            ioDispatcher = UnconfinedTestDispatcher(),
            initialDevices = listOf(device),
        ).use { runtime ->
            val store = RustMessageStore(runtime.hostProvider)
            val recorder = ObservingChannelRecorder()
            val service = MessageService(
                store = store,
                dispatchSessionAction = recorder::dispatch,
                prepareChannelMessageAction = { radioId, text, forceGroupText, senderNameOverride ->
                    runtime.host.runBlockingIo {
                        it.prepareChannelMessage(radioId, text, forceGroupText, senderNameOverride)
                    }
                },
                activeRadioId = { ChatFixtures.RADIO },
                identity = MessageServiceIdentity(now = { NOW_SECONDS }, newMessageId = Uuid::random),
            )
            block(runtime, device, service, store, recorder)
        }
    }

    @Test
    fun `sendChannelMessage upgrades v3 to im4 and enqueues to Rust on modern firmware`() = runTest {
        withRustChannelService(firmwareVersion = MODERN_FW) { _, _, service, _, stepper ->
            val (messageID, _) = service.sendChannelMessage(sampleIm3, CHANNEL_INDEX, ChatFixtures.RADIO)

            val enqueued = stepper.channelSends.single()
            assertEquals(messageID, enqueued.messageId)
            assertEquals(CHANNEL_INDEX, enqueued.channelIndex)
            assertEquals(sampleIm4, enqueued.text)
            assertFalse(enqueued.forceGroupText)
        }
    }

    @Test
    fun `prepareMCOImageForResend refreshes nonce without mutating store until enqueueChannel admits`() = runTest {
        val device = testDevice(MODERN_FW, NODE_NAME)
        val link = TestMeshLink(
            publicKey = device.publicKey,
            nodeName = NODE_NAME,
            firmwareVersion = MODERN_FW,
            initialChannels = mapOf(CHANNEL_INDEX to ("Ops" to ByteArray(16) { 0x11 })),
        )
        TestRustRuntime(
            "mc1-mcoimg-resend-",
            initialDevices = listOf(device),
        ).use { runtime ->
            val store = RustMessageStore(runtime.hostProvider)
            val service = MessageService(
                store = store,
                host = runtime.host,
                activeRadioId = { ChatFixtures.RADIO },
                identity = MessageServiceIdentity(now = { NOW_SECONDS }, newMessageId = Uuid::random),
            )
            val pending = service.createPendingChannelMessage(sampleIm4, CHANNEL_INDEX, ChatFixtures.RADIO).message
            runtime.seedBackup(messages = listOf(pending))
            val radioId = runtime.connectLink(link)
            assertEquals(ChatFixtures.RADIO, radioId)

            val refreshed = service.prepareMCOImageForResend(pending)
            assertNotEquals(pending.text, refreshed.text)
            assertEquals(NODE_NAME, refreshed.senderNodeName)
            assertEquals(pending.text, store.fetchMessage(pending.id)?.text)

            service.enqueueChannel(
                ChannelMessageEnvelope(
                    messageID = pending.id,
                    channelIndex = CHANNEL_INDEX,
                    messageText = refreshed.text,
                    messageTimestamp = pending.timestamp,
                    localNodeName = NODE_NAME,
                    isResend = true,
                ),
            )
            assertEquals(refreshed.text, store.fetchMessage(pending.id)?.text)
            awaitChannelDataFrame(link)
        }
    }

    @Test
    fun `channel MCO1 resend succeeds after lengthening radio nodeName when stored senderNodeName fits`() = runTest {
        val payloadSize = sampleIm4Encoded.wireByteCount - 1
        val longName = "L".repeat(MCOImageWireBudget.MAXIMUM_CHANNEL_DATA_BYTES - payloadSize)
        val device = testDevice(MODERN_FW, NODE_NAME)
        val link = TestMeshLink(
            publicKey = device.publicKey,
            nodeName = longName,
            firmwareVersion = MODERN_FW,
            initialChannels = mapOf(CHANNEL_INDEX to ("Ops" to ByteArray(16) { 0x11 })),
        )
        TestRustRuntime(
            "mc1-mcoimg-resend-rename-",
            initialDevices = listOf(device),
        ).use { runtime ->
            val store = RustMessageStore(runtime.hostProvider)
            val service = MessageService(
                store = store,
                host = runtime.host,
                activeRadioId = { ChatFixtures.RADIO },
                identity = MessageServiceIdentity(now = { NOW_SECONDS }, newMessageId = Uuid::random),
            )
            val pending = service.createPendingChannelMessage(sampleIm4, CHANNEL_INDEX, ChatFixtures.RADIO).message
            runtime.seedBackup(messages = listOf(pending))

            val radioId = runtime.connectLink(link)
            assertEquals(ChatFixtures.RADIO, radioId)
            assertEquals(longName, store.fetchDevice(radioId)?.nodeName)
            assertFailsWith<MessageServiceException.MessageTooLong> {
                service.sendChannelMessage(sampleIm4, CHANNEL_INDEX, radioId)
            }

            val refreshed = service.prepareMCOImageForResend(pending)
            assertNotEquals(pending.text, refreshed.text)
            assertEquals(NODE_NAME, refreshed.senderNodeName)
            assertEquals(pending.text, store.fetchMessage(pending.id)?.text)

            service.enqueueChannel(
                ChannelMessageEnvelope(
                    messageID = pending.id,
                    channelIndex = CHANNEL_INDEX,
                    messageText = refreshed.text,
                    messageTimestamp = pending.timestamp,
                    localNodeName = longName,
                    isResend = true,
                ),
            )
            assertEquals(refreshed.text, store.fetchMessage(pending.id)?.text)
            awaitChannelDataFrame(link)
        }
    }

    private suspend fun awaitChannelDataFrame(link: TestMeshLink) {
        withTimeout(5_000L) {
            while (link.sentFrames.none { frame ->
                    frame.firstOrNull()?.toInt()?.and(0xFF) == TestMeshLink.CMD_SEND_CHANNEL_DATA
                }
            ) {
                delay(10)
            }
        }
    }

    @Test
    fun `legacy firmware rejects im4 while permitting im3 and budget overflow fails`() = runTest {
        withRustChannelService(firmwareVersion = LEGACY_FW) { _, _, service, _, stepper ->
            assertFailsWith<MessageServiceException.ChannelDataUnsupported> {
                service.sendChannelMessage(sampleIm4, CHANNEL_INDEX, ChatFixtures.RADIO)
            }
            val damagedIm3 = "im3:${encodeBase91(byteArrayOf(0x13, 0x00))}"
            assertFailsWith<MessageServiceException.SendFailed> {
                service.sendChannelMessage(damagedIm3, CHANNEL_INDEX, ChatFixtures.RADIO)
            }

            service.sendChannelMessage(sampleIm3, CHANNEL_INDEX, ChatFixtures.RADIO)
            val enqueued = stepper.channelSends.single()
            assertEquals(sampleIm3, enqueued.text)
            assertTrue(enqueued.forceGroupText)
        }

        withRustChannelService(
            firmwareVersion = MODERN_FW,
            nodeName = "N".repeat(MCOImageWireBudget.MAXIMUM_CHANNEL_DATA_BYTES),
        ) { _, _, service, _, _ ->
            assertFailsWith<MessageServiceException.MessageTooLong> {
                service.sendChannelMessage(sampleIm4, CHANNEL_INDEX, ChatFixtures.RADIO)
            }
        }
    }

    @Test
    fun `meshseq channel send sets forceGroupText by firmware and sequence validity`() = runTest {
        val sampleSq = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val damagedSq = "sq1:${encodeBase91(byteArrayOf(0x01, 0x02, 0x03))}"

        withRustChannelService(firmwareVersion = LEGACY_FW) { _, _, legacyService, _, legacyStepper ->
            legacyService.sendChannelMessage(sampleSq, CHANNEL_INDEX, ChatFixtures.RADIO)
            val legacyDirect = legacyStepper.channelSends.single()
            assertEquals(sampleSq, legacyDirect.text)
            assertTrue(legacyDirect.forceGroupText)

            val legacyPending = legacyService.createPendingChannelMessage(sampleSq, CHANNEL_INDEX, ChatFixtures.RADIO)
            val legacyDraft = legacyPending.message
            assertNull(legacyDraft.senderNodeName)
            legacyService.enqueueChannel(
                ChannelMessageEnvelope(
                    messageID = legacyDraft.id,
                    channelIndex = CHANNEL_INDEX,
                    messageText = legacyDraft.text,
                    messageTimestamp = legacyDraft.timestamp,
                    localNodeName = NODE_NAME,
                    forceGroupText = legacyPending.forceGroupText,
                ),
            )
            assertTrue(legacyStepper.channelSends[1].forceGroupText)
        }

        withRustChannelService(firmwareVersion = MODERN_FW) { _, _, modernService, _, modernStepper ->
            modernService.sendChannelMessage(damagedSq, CHANNEL_INDEX, ChatFixtures.RADIO)
            val damagedSend = modernStepper.channelSends[0]
            assertEquals(damagedSq, damagedSend.text)
            assertTrue(damagedSend.forceGroupText)

            modernService.sendChannelMessage(sampleSq, CHANNEL_INDEX, ChatFixtures.RADIO)
            val validDirect = modernStepper.channelSends[1]
            assertEquals(sampleSq, validDirect.text)
            assertFalse(validDirect.forceGroupText)

            val validPending = modernService.createPendingChannelMessage(sampleSq, CHANNEL_INDEX, ChatFixtures.RADIO)
            val validDraft = validPending.message
            assertEquals(NODE_NAME, validDraft.senderNodeName)
            modernService.enqueueChannel(
                ChannelMessageEnvelope(
                    messageID = validDraft.id,
                    channelIndex = CHANNEL_INDEX,
                    messageText = validDraft.text,
                    messageTimestamp = validDraft.timestamp,
                    localNodeName = NODE_NAME,
                    forceGroupText = validPending.forceGroupText,
                ),
            )
            assertFalse(modernStepper.channelSends[2].forceGroupText)
        }
    }

    private companion object {
        const val NODE_NAME = "OpsNode"
        const val CHANNEL_INDEX = 1
        const val MODERN_FW = 11
        const val LEGACY_FW = 10
        const val NOW_SECONDS = 1_700_000_000.0
    }
}
