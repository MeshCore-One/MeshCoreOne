package one.meshcore.channel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ChannelDto
import one.meshcore.contact.MAX_USABLE_NAME_BYTES
import one.meshcore.model.ChannelFloodScope
import one.meshcore.model.ChannelFloodScopeStorage
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val CMD_SET_CHANNEL = 0x20
private val TEST_CHANNEL_RADIO_ID: Uuid = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")

private data class WrittenChannel(val index: Int, val name: String, val secret: ByteArray)

private class RustChannelTestEnv(
    val runtime: TestRustRuntime,
    val link: TestMeshLink,
    val activeRadioId: Uuid,
    val availableSlots: List<Int>,
) : AutoCloseable {
    val store = RustConversationListStore(runtime.hostProvider)
    val service = ChannelService(runtime.host, store)
    var serviceOrNull: ChannelService? = service

    fun writtenChannels(): List<WrittenChannel> = link.sentFrames
        .filter { it.size == 50 && (it[0].toInt() and 0xFF) == CMD_SET_CHANNEL }
        .map { frame ->
            val idx = frame[1].toInt() and 0xFF
            val name = frame.copyOfRange(2, 34).takeWhile { it != 0.toByte() }.toByteArray().decodeToString()
            WrittenChannel(idx, name, frame.copyOfRange(34, 50))
        }

    override fun close() = runtime.close()
}

private suspend fun openChannelEnv(
    keyByte: Int,
    availableSlots: List<Int> = listOf(1, 2, 3),
    maxChannels: Int = TestMeshLink.DEFAULT_MAX_CHANNELS,
    initialChannels: Map<Int, Pair<String, ByteArray>> = mapOf(0 to ("Public" to TestMeshLink.PUBLIC_CHANNEL_SECRET)),
): RustChannelTestEnv {
    val pk = ByteArray(32) { keyByte.toByte() }
    val link = TestMeshLink(publicKey = pk, maxChannels = maxChannels, initialChannels = initialChannels)
    val runtime = TestRustRuntime("mc1-ch-ctrl-")
    runtime.seedBackup(devices = listOf(testDeviceDto(radioID = TEST_CHANNEL_RADIO_ID, publicKey = pk)))
    val active = runtime.connectLink(link)
    return RustChannelTestEnv(runtime, link, active, availableSlots)
}

class CreateChannelControllerTest {
    private val fixedSecret = ByteArray(ChannelSecret.SIZE_BYTES) { 0x5A }

    private fun idleController(radioId: Uuid? = TEST_CHANNEL_RADIO_ID, slots: List<Int> = listOf(1, 2, 3)) =
        CreateChannelController(
            CreateChannelController.Dependencies(
                channelService = { null },
                radioId = { radioId },
                availableSlots = { slots },
            ),
            generateSecret = { fixedSecret.copyOf() },
        )

    private fun controller(env: RustChannelTestEnv) = CreateChannelController(
        CreateChannelController.Dependencies(
            channelService = { env.serviceOrNull },
            radioId = { env.activeRadioId },
            availableSlots = { env.availableSlots },
        ),
        generateSecret = { fixedSecret.copyOf() },
    )

    @Test
    fun localDraftTruncationShareUriAndGuardsKeepRadioQuiet() = runTest {
        var reads = 0
        val quiet = CreateChannelController(
            CreateChannelController.Dependencies(
                channelService = { error("channel service".also { reads += 1 }) },
                radioId = { error("radio".also { reads += 1 }) },
                availableSlots = { error("slots".also { reads += 1 }) },
            ),
            generateSecret = { fixedSecret.copyOf() },
        )
        quiet.create()
        quiet.setName("A".repeat(MAX_USABLE_NAME_BYTES + 5))
        assertEquals(MAX_USABLE_NAME_BYTES, quiet.state.value.name.length)
        quiet.setName("Ops")
        assertEquals(ChannelUri.export("Ops", fixedSecret), quiet.shareUri())
        assertEquals(0, reads)
        assertFalse(quiet.state.value.isCreated)

        val noDevice = idleController(radioId = null)
        noDevice.setName("Ops")
        noDevice.create()
        assertEquals(ChannelActionError.NoDeviceConnected, noDevice.state.value.error)

        val noServices = idleController(radioId = TEST_CHANNEL_RADIO_ID)
        noServices.setName("Ops")
        noServices.create()
        assertEquals(ChannelActionError.ServicesUnavailable, noServices.state.value.error)
    }

    @Test
    fun createWritesGeneratedSecretHandlesNoSlotsAndTransportFault() = runBlocking {
        openChannelEnv(keyByte = 0x51, availableSlots = listOf(2, 3)).use { env ->
            val ctrl = controller(env)
            ctrl.setName("Ops")
            ctrl.create()

            val call = env.writtenChannels().single()
            assertEquals(2, call.index)
            assertEquals("Ops", call.name)
            assertContentEquals(fixedSecret, call.secret)
            assertTrue(ctrl.state.value.isCreated)
            assertNotNull(ctrl.state.value.createdChannel)
            assertFalse(ctrl.state.value.isCreating)
        }

        openChannelEnv(keyByte = 0x52, availableSlots = emptyList()).use { env ->
            val ctrl = controller(env)
            ctrl.setName("Ops")
            ctrl.create()
            assertEquals(ChannelActionError.NoSlots, ctrl.state.value.error)
            assertFalse(ctrl.state.value.isCreated)
            assertTrue(env.writtenChannels().isEmpty())
        }

        openChannelEnv(keyByte = 0x53, availableSlots = listOf(1)).use { env ->
            env.link.commandInterceptor = { cmd, _ ->
                if (cmd == CMD_SET_CHANNEL) listOf(byteArrayOf(TestMeshLink.RESP_ERR, 0x01)) else null
            }
            val ctrl = controller(env)
            ctrl.setName("Ops")
            ctrl.create()
            assertFalse(ctrl.state.value.isCreating)
            assertFalse(ctrl.state.value.isCreated)
            val err = ctrl.state.value.error as ChannelActionError.Service
            assertTrue(err.error is ChannelServiceError.SessionError)
        }
    }
}

class JoinHashtagChannelControllerTest {
    private fun controller(env: RustChannelTestEnv) = JoinHashtagChannelController(
        JoinHashtagChannelController.Dependencies(
            channelService = { env.serviceOrNull },
            radioId = { env.activeRadioId },
            availableSlots = { env.availableSlots },
        ),
    )

    @Test
    fun nameIsSanitizedLiveAndDisconnectedLoadStaysQuiet() = runTest {
        var reads = 0
        val ctrl = JoinHashtagChannelController(
            JoinHashtagChannelController.Dependencies(
                channelService = { null.also { reads += 1 } },
                radioId = { error("radio".also { reads += 1 }) },
                availableSlots = { error("slots".also { reads += 1 }) },
            ),
        )
        var joined = false
        ctrl.join { joined = true }
        ctrl.setName("Bad Name!")
        assertEquals("badname", ctrl.state.value.name)
        ctrl.setName("--foo")
        assertEquals("foo", ctrl.state.value.name)
        ctrl.loadExisting()
        assertEquals(false, joined)
        assertEquals(1, reads)
    }

    @Test
    fun joinWritesDerivedSecretMatchesExistingCaseInsensitivelyAndClearsOnDisconnect() = runBlocking {
        openChannelEnv(keyByte = 0x54, availableSlots = listOf(2)).use { env ->
            val ctrl = controller(env)
            ctrl.setName("general")
            ctrl.join { }

            val call = env.writtenChannels().single()
            assertEquals(2, call.index)
            assertEquals("#general", call.name)
            assertContentEquals(ChannelSecret.hashSecret("#general"), call.secret)

            ctrl.setName("GENERAL")
            ctrl.loadExisting()
            assertNotNull(ctrl.state.value.existingChannel)
            var opened = false
            ctrl.join { opened = it != null }
            assertTrue(opened)
            assertEquals(1, env.writtenChannels().size)

            env.serviceOrNull = null
            ctrl.loadExisting()
            assertEquals("general", ctrl.state.value.name)
            assertNull(ctrl.state.value.existingChannel)
        }
    }

    @Test
    fun loadExistingFailsOpenOnErrorAndPropagatesCancellation() = runTest {
        TestRustRuntime("mc1-hash-err-").use { runtime ->
            val base = RustConversationListStore(runtime.hostProvider)
            fun controllerOver(fetch: suspend (Uuid) -> List<ChannelDto>) = JoinHashtagChannelController(
                JoinHashtagChannelController.Dependencies(
                    channelService = {
                        ChannelService(
                            runtime.host,
                            object : ChannelStore by base {
                                override suspend fun fetchChannels(radioID: Uuid) = fetch(radioID)
                            },
                        )
                    },
                    radioId = { TEST_CHANNEL_RADIO_ID },
                    availableSlots = { listOf(1) },
                ),
            )

            val failCtrl = controllerOver { error("db locked") }
            failCtrl.setName("general")
            failCtrl.loadExisting()
            assertEquals("general", failCtrl.state.value.name)
            assertNull(failCtrl.state.value.existingChannel)
            assertNull(failCtrl.state.value.error)

            val cancelled = CancellationException("superseded")
            val cancelCtrl = controllerOver { throw cancelled }
            cancelCtrl.setName("general")
            assertSame(cancelled, assertFailsWith<CancellationException> { cancelCtrl.loadExisting() })
            assertNull(cancelCtrl.state.value.existingChannel)
        }
    }
}

class ScanChannelControllerTest {
    private val secret = ByteArray(ChannelSecret.SIZE_BYTES) { 0x7C }

    private fun controller(env: RustChannelTestEnv) = ScanChannelController(
        ScanChannelController.Dependencies(
            channelService = { env.serviceOrNull },
            radioId = { env.activeRadioId },
            availableSlots = { env.availableSlots },
        ),
    )

    @Test
    fun localScanStatesPermissionAndInvalidQrKeepRadioQuiet() = runTest {
        var reads = 0
        val ctrl = ScanChannelController(
            ScanChannelController.Dependencies(
                channelService = { error("channel service".also { reads += 1 }) },
                radioId = { error("radio".also { reads += 1 }) },
                availableSlots = { error("slots".also { reads += 1 }) },
            ),
        )
        ctrl.join { error("nothing scanned") }
        ctrl.onPermissionDenied()
        assertTrue(ctrl.state.value.permissionDenied)
        ctrl.onDecoded("not a channel uri")
        assertEquals(ScanChannelError.InvalidQrFormat, ctrl.state.value.error)
        assertNull(ctrl.state.value.scanned)

        ctrl.onDecoded(ChannelUri.export("Ops", secret))
        assertEquals("Ops", ctrl.state.value.scanned?.name)
        assertEquals(1, ctrl.state.value.successTick)
        ctrl.onDecoded(ChannelUri.export("Other", ByteArray(ChannelSecret.SIZE_BYTES) { 0x11 }))
        assertEquals("Ops", ctrl.state.value.scanned?.name)

        ctrl.scanAgain()
        assertNull(ctrl.state.value.scanned)
        assertEquals(0, reads)
    }

    @Test
    fun unavailableCameraRetryJoinAndRegionScopeWriteToFirstFreeSlot() = runBlocking {
        openChannelEnv(keyByte = 0x55, availableSlots = listOf(4), maxChannels = 8).use { env ->
            val ctrl = controller(env)
            ctrl.onCameraUnavailable()
            ctrl.join { error("No channel was scanned") }
            assertTrue(ctrl.state.value.cameraUnavailable)
            assertFalse(ctrl.state.value.permissionDenied)
            assertTrue(env.writtenChannels().isEmpty())

            ctrl.scanAgain()
            assertFalse(ctrl.state.value.cameraUnavailable)
            ctrl.onDecoded(ChannelUri.export("Ops", secret, ChannelFloodScope.Region("West")))

            var joined: ChannelDto? = null
            ctrl.join { joined = it }

            val call = env.writtenChannels().single()
            assertEquals(4, call.index)
            assertEquals("Ops", call.name)
            assertContentEquals(secret, call.secret)
            val result = assertNotNull(joined)
            assertEquals(ChannelFloodScopeStorage.MODE_SPECIFIC, result.floodScopeModeRawValue)
            assertEquals("West", result.regionScope)
        }

        openChannelEnv(keyByte = 0x56, availableSlots = listOf(4), maxChannels = 8).use { env ->
            val ctrl = controller(env)
            ctrl.onDecoded(ChannelUri.export("Ops", secret))
            var joined: ChannelDto? = null
            ctrl.join { joined = it }
            assertEquals(ChannelFloodScope.Inherit, assertNotNull(joined).floodScope)
        }
    }

    @Test
    fun fullChannelTableFailsClosedAcrossHashtagScanAndPrivateControllers() = runBlocking {
        openChannelEnv(keyByte = 0x57, availableSlots = emptyList()).use { env ->
            val hashtag = JoinHashtagChannelController(
                JoinHashtagChannelController.Dependencies(
                    channelService = { env.service },
                    radioId = { env.activeRadioId },
                    availableSlots = { emptyList() },
                ),
            )
            hashtag.setName("ops")
            hashtag.join {}
            assertEquals(ChannelActionError.NoSlots, hashtag.state.value.error)

            val scan = controller(env)
            scan.onDecoded(ChannelUri.export("Ops", secret))
            scan.join {}
            assertEquals(ScanChannelError.Join(ChannelActionError.NoSlots), scan.state.value.error)

            val priv = JoinPrivateChannelController(
                JoinPrivateChannelController.Dependencies(
                    channelService = { env.service },
                    radioId = { env.activeRadioId },
                    availableSlots = { emptyList() },
                ),
            )
            priv.setName("Ops")
            priv.setSecretHex("5A".repeat(ChannelSecret.SIZE_BYTES))
            priv.join {}
            assertEquals(ChannelActionError.NoSlots, priv.state.value.error)

            assertTrue(env.writtenChannels().isEmpty(), "Full channel table must never overwrite slot 1")

            val options = ChannelOptionsController(
                ChannelOptionsController.Dependencies(
                    channelService = { env.service },
                    radioId = { env.activeRadioId },
                    maxChannels = { null },
                ),
            )
            options.load()
            assertTrue(options.state.value.loadUnavailable)
            assertFalse(options.state.value.noAvailableSlots)
        }
    }
}
