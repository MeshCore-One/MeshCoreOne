package one.meshcore.mcoimg

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.DeviceDto
import one.meshcore.backup.MessageContent
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessagePayloadKind
import one.meshcore.chat.ChannelMessageEnvelope
import one.meshcore.chat.ChannelMessageNotice
import one.meshcore.chat.MessageService
import one.meshcore.chat.MessageServiceException
import one.meshcore.chat.MessageServiceIdentity
import one.meshcore.chat.ResolvedChannel
import one.meshcore.chat.createPendingChannelMessage
import one.meshcore.chat.enqueueChannel
import one.meshcore.chat.prepareMCOImageForResend
import one.meshcore.chat.renderConversationPreviewText
import one.meshcore.chat.sendChannelDatagram
import one.meshcore.chat.sendChannelMessage
import one.meshcore.chat.translation.DetectedLanguage
import one.meshcore.chat.translation.MessageLanguageDetector
import one.meshcore.chat.translation.dominantLanguage
import one.meshcore.meshseq.MeshSeqCodec
import one.meshcore.meshseq.MeshSeqSynth
import one.meshcore.meshseq.MeshSeqTransport
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.NotificationLevel
import one.meshcore.model.TextType
import one.meshcore.model.Uuid
import one.meshcore.notification.ActiveConversationState
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.NotificationCoordinatorEdges
import one.meshcore.notification.NotificationFixtures
import one.meshcore.notification.RecordingPoster
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustChatThreadStore
import one.meshcore.testing.chat.ChatFixtures
import one.meshcore.testing.testChannelDto
import uniffi.mc1_ffi.encodeBase91
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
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
        val channelId: Uuid,
        val text: String,
        val forceGroupText: Boolean,
    )

    private class ObservingChannelRecorder {
        val channelSends = mutableListOf<RecordedChannelSend>()

        fun sendChannelMessage(
            messageId: Uuid,
            channelId: Uuid,
            text: String,
            textType: TextType,
            @Suppress("UNUSED_PARAMETER") isResend: Boolean,
            forceGroupText: Boolean,
        ): MessageDto {
            channelSends += RecordedChannelSend(
                messageId = messageId,
                channelId = channelId,
                text = text,
                forceGroupText = forceGroupText,
            )
            return MessageDto(
                id = messageId,
                radioID = ChatFixtures.RADIO,
                text = text,
                timestamp = NOW_SECONDS.toLong(),
                createdAt = NOW_SECONDS,
                direction = MessageDirection.OUTGOING,
                status = MessageStatus.pendingFor(isChannelMessage = true),
                textType = textType,
                pathLength = 0,
                heardRepeats = 0,
                sendCount = 1,
                retryAttempt = 0,
                maxRetryAttempts = 0,
                linkPreviewFetched = false,
                containsSelfMention = false,
                mentionSeen = false,
                timestampCorrected = false,
                channelID = channelId,
            )
        }
    }

    private fun testDevice(firmwareVersion: Int, nodeName: String = NODE_NAME) = DeviceDto(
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
    )

    private suspend fun withRustChannelService(
        firmwareVersion: Int,
        nodeName: String = NODE_NAME,
        block: suspend (
            TestRustRuntime,
            DeviceDto,
            MessageService,
            RustChatThreadStore,
            ObservingChannelRecorder,
        ) -> Unit,
    ) {
        val device = testDevice(firmwareVersion, nodeName)
        TestRustRuntime(
            "mc1-mcoimg-preflight-",
            ioDispatcher = UnconfinedTestDispatcher(),
            initialDevices = listOf(device),
        ).use { runtime ->
            val store = RustChatThreadStore({ ChatFixtures.RADIO }, runtime.hostProvider)
            val recorder = ObservingChannelRecorder()
            val service = MessageService(
                store = store,
                dispatchSessionAction = { _ -> },
                prepareChannelMessageAction = { radioId, text, forceGroupText, senderNameOverride ->
                    runtime.host.runBlockingIo {
                        it.prepareChannelMessage(radioId, text, forceGroupText, senderNameOverride)
                    }
                },
                sendDirectMessageAction = { _, _, _, _, _, _, _ ->
                    error("Unexpected direct message send in channel test")
                },
                sendChannelMessageAction = recorder::sendChannelMessage,
                sendChannelDatagramAction = { _, _, _, _, _ ->
                    error("Unexpected channel datagram send in text preflight test")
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
            val (messageID, _) = service.sendChannelMessage(sampleIm3, CHANNEL_ID, ChatFixtures.RADIO)

            val enqueued = stepper.channelSends.single()
            assertEquals(messageID, enqueued.messageId)
            assertEquals(CHANNEL_ID, enqueued.channelId)
            assertEquals(sampleIm4, enqueued.text)
            assertFalse(enqueued.forceGroupText)
        }
    }

    @Test
    fun `prepareMCOImageForResend refreshes nonce without mutating store until enqueueChannel admits`() = runTest {
        val device = testDevice(MODERN_FW, NODE_NAME)
        val secret = ByteArray(16) { 0x11 }
        val link = TestMeshLink(
            publicKey = device.publicKey,
            nodeName = NODE_NAME,
            firmwareVersion = MODERN_FW,
            initialChannels = mapOf(CHANNEL_INDEX to ("Ops" to secret)),
        )
        TestRustRuntime(
            "mc1-mcoimg-resend-",
            initialDevices = listOf(device),
        ).use { runtime ->
            val store = RustChatThreadStore({ ChatFixtures.RADIO }, runtime.hostProvider)
            val service = MessageService(
                store = store,
                host = runtime.host,
                activeRadioId = { ChatFixtures.RADIO },
                identity = MessageServiceIdentity(now = { NOW_SECONDS }, newMessageId = Uuid::random),
            )
            val pending = service.createPendingChannelMessage(sampleIm4, CHANNEL_ID, ChatFixtures.RADIO).message
            runtime.seedBackup(
                channels = listOf(
                    testChannelDto(
                        id = CHANNEL_ID,
                        radioID = ChatFixtures.RADIO,
                        name = "Ops",
                        secret = secret,
                        slotIndex = CHANNEL_INDEX,
                    ),
                ),
                messages = listOf(pending),
            )
            val radioId = runtime.connectLink(link)
            assertEquals(ChatFixtures.RADIO, radioId)

            val refreshed = service.prepareMCOImageForResend(pending)
            assertNotEquals(pending.text, refreshed.text)
            assertEquals(NODE_NAME, refreshed.senderNodeName)
            assertEquals(pending.text, store.fetchMessage(pending.id)?.text)

            service.enqueueChannel(
                ChannelMessageEnvelope(
                    messageID = pending.id,
                    channelID = CHANNEL_ID,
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
        val secret = ByteArray(16) { 0x11 }
        val link = TestMeshLink(
            publicKey = device.publicKey,
            nodeName = longName,
            firmwareVersion = MODERN_FW,
            initialChannels = mapOf(CHANNEL_INDEX to ("Ops" to secret)),
        )
        TestRustRuntime(
            "mc1-mcoimg-resend-rename-",
            initialDevices = listOf(device),
        ).use { runtime ->
            val store = RustChatThreadStore({ ChatFixtures.RADIO }, runtime.hostProvider)
            val service = MessageService(
                store = store,
                host = runtime.host,
                activeRadioId = { ChatFixtures.RADIO },
                identity = MessageServiceIdentity(now = { NOW_SECONDS }, newMessageId = Uuid::random),
            )
            val pending = service.createPendingChannelMessage(sampleIm4, CHANNEL_ID, ChatFixtures.RADIO).message
            runtime.seedBackup(
                channels = listOf(
                    testChannelDto(
                        id = CHANNEL_ID,
                        radioID = ChatFixtures.RADIO,
                        name = "Ops",
                        secret = secret,
                        slotIndex = CHANNEL_INDEX,
                    ),
                ),
                messages = listOf(pending),
            )

            val radioId = runtime.connectLink(link)
            assertEquals(ChatFixtures.RADIO, radioId)
            assertEquals(longName, runtime.deviceStore.fetchDeviceByRadioId(radioId)?.nodeName)
            assertFailsWith<MessageServiceException.MessageTooLong> {
                service.sendChannelMessage(sampleIm4, CHANNEL_ID, radioId)
            }

            val refreshed = service.prepareMCOImageForResend(pending)
            assertNotEquals(pending.text, refreshed.text)
            assertEquals(NODE_NAME, refreshed.senderNodeName)
            assertEquals(pending.text, store.fetchMessage(pending.id)?.text)

            service.enqueueChannel(
                ChannelMessageEnvelope(
                    messageID = pending.id,
                    channelID = CHANNEL_ID,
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
                service.sendChannelMessage(sampleIm4, CHANNEL_ID, ChatFixtures.RADIO)
            }
            val damagedIm3 = "im3:${encodeBase91(byteArrayOf(0x13, 0x00))}"
            assertFailsWith<MessageServiceException.SendFailed> {
                service.sendChannelMessage(damagedIm3, CHANNEL_ID, ChatFixtures.RADIO)
            }

            service.sendChannelMessage(sampleIm3, CHANNEL_ID, ChatFixtures.RADIO)
            val enqueued = stepper.channelSends.single()
            assertEquals(sampleIm3, enqueued.text)
            assertTrue(enqueued.forceGroupText)
        }

        withRustChannelService(
            firmwareVersion = MODERN_FW,
            nodeName = "N".repeat(MCOImageWireBudget.MAXIMUM_CHANNEL_DATA_BYTES),
        ) { _, _, service, _, _ ->
            assertFailsWith<MessageServiceException.MessageTooLong> {
                service.sendChannelMessage(sampleIm4, CHANNEL_ID, ChatFixtures.RADIO)
            }
        }
    }

    @Test
    fun `meshseq channel send sets forceGroupText by firmware and sequence validity`() = runTest {
        val sampleSq = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val damagedSq = "sq1:${encodeBase91(byteArrayOf(0x01, 0x02, 0x03))}"

        withRustChannelService(firmwareVersion = LEGACY_FW) { _, _, legacyService, _, legacyStepper ->
            legacyService.sendChannelMessage(sampleSq, CHANNEL_ID, ChatFixtures.RADIO)
            val legacyDirect = legacyStepper.channelSends.single()
            assertEquals(sampleSq, legacyDirect.text)
            assertTrue(legacyDirect.forceGroupText)

            val legacyPending = legacyService.createPendingChannelMessage(sampleSq, CHANNEL_ID, ChatFixtures.RADIO)
            val legacyDraft = legacyPending.message
            assertNull(legacyDraft.senderNodeName)
            legacyService.enqueueChannel(
                ChannelMessageEnvelope(
                    messageID = legacyDraft.id,
                    channelID = CHANNEL_ID,
                    messageText = legacyDraft.text,
                    messageTimestamp = legacyDraft.timestamp,
                    localNodeName = NODE_NAME,
                    forceGroupText = legacyPending.forceGroupText,
                ),
            )
            assertTrue(legacyStepper.channelSends[1].forceGroupText)
        }

        withRustChannelService(firmwareVersion = MODERN_FW) { _, _, modernService, _, modernStepper ->
            modernService.sendChannelMessage(damagedSq, CHANNEL_ID, ChatFixtures.RADIO)
            val damagedSend = modernStepper.channelSends[0]
            assertEquals(damagedSq, damagedSend.text)
            assertTrue(damagedSend.forceGroupText)

            modernService.sendChannelMessage(sampleSq, CHANNEL_ID, ChatFixtures.RADIO)
            val validDirect = modernStepper.channelSends[1]
            assertEquals(sampleSq, validDirect.text)
            assertFalse(validDirect.forceGroupText)

            val validPending = modernService.createPendingChannelMessage(sampleSq, CHANNEL_ID, ChatFixtures.RADIO)
            val validDraft = validPending.message
            assertEquals(NODE_NAME, validDraft.senderNodeName)
            modernService.enqueueChannel(
                ChannelMessageEnvelope(
                    messageID = validDraft.id,
                    channelID = CHANNEL_ID,
                    messageText = validDraft.text,
                    messageTimestamp = validDraft.timestamp,
                    localNodeName = NODE_NAME,
                    forceGroupText = validPending.forceGroupText,
                ),
            )
            assertFalse(modernStepper.channelSends[2].forceGroupText)
        }
    }

    @Test
    fun `sendChannelDatagram round-trips binary MCOimg and MeshSeq through FfiMessageView and byte decoders`() =
        runTest {
            val device = testDevice(MODERN_FW, NODE_NAME)
            val secret = ByteArray(16) { 0x22 }
            val link = TestMeshLink(
                publicKey = device.publicKey,
                nodeName = NODE_NAME,
                firmwareVersion = MODERN_FW,
                initialChannels = mapOf(CHANNEL_INDEX to ("Ops" to secret)),
            )
            TestRustRuntime("mc1-datagram-channel-", initialDevices = listOf(device)).use { runtime ->
                val store = RustChatThreadStore({ ChatFixtures.RADIO }, runtime.hostProvider)
                val service = MessageService(
                    store = store,
                    host = runtime.host,
                    activeRadioId = { ChatFixtures.RADIO },
                    identity = MessageServiceIdentity(now = { NOW_SECONDS }, newMessageId = Uuid::random),
                )
                runtime.seedBackup(
                    channels = listOf(
                        testChannelDto(
                            id = CHANNEL_ID,
                            radioID = ChatFixtures.RADIO,
                            name = "Ops",
                            secret = secret,
                            slotIndex = CHANNEL_INDEX,
                        ),
                    ),
                )
                assertEquals(ChatFixtures.RADIO, runtime.connectLink(link))

                val imgBlob = MCOImageTransport.dataField(sampleIm4, NODE_NAME)
                val (imgId, _) = service.sendChannelDatagram(
                    channelID = CHANNEL_ID,
                    payloadKind = MessagePayloadKind.MCO_IMAGE,
                    mediaBlob = imgBlob,
                )
                awaitChannelDataFrame(link)
                val fetchedImg = assertNotNull(store.fetchMessage(imgId))
                assertEquals(MessagePayloadKind.MCO_IMAGE, fetchedImg.payloadKind)
                val imgBytes = assertIs<MessageContent.McoImageBytes>(fetchedImg.content)
                assertIs<MCOImageContent.Document>(MCOImageCodec.decodeBytes(imgBytes.bytes))
                assertEquals("Pixel art", renderConversationPreviewText(fetchedImg) { "Pixel art" })

                val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
                val seqBlob = MeshSeqTransport.dataField(ringtone, NODE_NAME, NOW_SECONDS.toLong())
                val (seqId, _) = service.sendChannelDatagram(
                    channelID = CHANNEL_ID,
                    payloadKind = MessagePayloadKind.MESH_SEQ,
                    mediaBlob = seqBlob,
                )
                val fetchedSeq = assertNotNull(store.fetchMessage(seqId))
                assertEquals(MessagePayloadKind.MESH_SEQ, fetchedSeq.payloadKind)
                val seqBytes = assertIs<MessageContent.MeshSeqBytes>(fetchedSeq.content)
                val parsedSeq = assertNotNull(MeshSeqCodec.parseBytes(seqBytes.bytes))
                assertTrue(parsedSeq.isPlayable)
                assertEquals(ringtone, parsedSeq.canonicalText)
                assertEquals(
                    "Music sequence",
                    renderConversationPreviewText(
                        message = fetchedSeq,
                        meshSeqPreviewLabel = { "Music sequence" },
                        mcoImagePreviewLabel = { "Pixel art" },
                    ),
                )
                val plan = assertNotNull(MeshSeqSynth.prepare(seqBytes.bytes))
                try {
                    assertTrue(plan.isPlayable)
                } finally {
                    plan.close()
                }

                val poster = RecordingPoster()
                val notifier = NotificationCoordinator(
                    poster = poster,
                    activeConversation = ActiveConversationState(),
                    scope = backgroundScope,
                    now = { NOW_SECONDS },
                    edges = NotificationCoordinatorEdges(
                        mcoImageLabel = { "Pixel art" },
                        meshSeqLabel = { "Music sequence" },
                    ),
                )
                val resolvedChannel = ResolvedChannel(CHANNEL_ID, ChatFixtures.RADIO, "Ops", NotificationLevel.ALL, 1)
                notifier.postChannelMessage(
                    ChannelMessageNotice(
                        channel = resolvedChannel,
                        channelID = CHANNEL_ID,
                        radioID = ChatFixtures.RADIO,
                        senderNodeName = "Alice",
                        text = "",
                        messageID = seqId,
                        hasSelfMention = false,
                        content = seqBytes,
                    ),
                )
                assertEquals("Music sequence", poster.channelPosts.single().messageText)

                service.enqueueChannel(
                    ChannelMessageEnvelope(
                        messageID = imgId,
                        channelID = CHANNEL_ID,
                        isResend = true,
                        payloadKind = MessagePayloadKind.MCO_IMAGE,
                    ),
                )
            }
        }

    @Test
    fun `language detector, notifications, and previews hide raw Base91 on MCOimg`() = runTest {
        val sampleIm4 = MCOImageCodec.encodeRaster(
            image = (MCOImageCodec.content("im3:g/5WjAL`NA") as MCOImageContent.Raster).image,
            transport = MCOImageRasterTransport.CHANNEL_DATA,
            nonce = 0,
        ).text
        assertEquals(
            DetectedLanguage.Undetermined,
            MessageLanguageDetector.dominantLanguage(sampleIm4, "en" to RECOGNIZER_CONFIDENCE),
        )

        val poster = RecordingPoster()
        val coordinator = NotificationCoordinator(
            poster = poster,
            activeConversation = ActiveConversationState(),
            scope = backgroundScope,
            now = { NOW_SECONDS },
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
        const val NODE_NAME = "OpsNode"
        const val CHANNEL_INDEX = 1
        val CHANNEL_ID = Uuid.normalized("C0000000-0000-0000-0000-000000000001")
        const val MODERN_FW = 11
        const val LEGACY_FW = 10
        const val NOW_SECONDS = 1_700_000_000.0
        const val RECOGNIZER_CONFIDENCE = 0.99
        const val CUSTOM_PIXEL_LABEL = "Localized pixel art"
    }
}
