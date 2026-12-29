package one.meshcore.channel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ChannelDto
import one.meshcore.model.ChannelFloodScope
import one.meshcore.model.Uuid
import one.meshcore.navigation.MeshCoreDeepLink
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JoinFromMessageControllerTest {
    private val secret = ByteArray(ChannelSecret.SIZE_BYTES) { 0x3E }
    private val radioId = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")

    private class RustChannelEnv(
        val runtime: TestRustRuntime,
        val link: TestMeshLink,
        val activeRadioId: Uuid,
        val maxChannels: Int = 8,
    ) : AutoCloseable {
        val store = RustConversationListStore(runtime.hostProvider)
        val service = ChannelService(runtime.host, store)
        var serviceOrNull: ChannelService? = service

        fun setChannelFrames(): List<Pair<String, ByteArray>> = link.sentFrames
            .filter { it.size == 50 && (it[0].toInt() and 0xFF) == CMD_SET_CHANNEL }
            .map { frame ->
                val name = frame.copyOfRange(2, 34).takeWhile { it != 0.toByte() }.toByteArray().decodeToString()
                name to frame.copyOfRange(34, 50)
            }

        override fun close() = runtime.close()
    }

    private suspend fun openEnv(
        keyByte: Int = 0x41,
        maxChannels: Int = 8,
        initialChannels: Map<Int, Pair<String, ByteArray>> = mapOf(
            0 to ("Public" to TestMeshLink.PUBLIC_CHANNEL_SECRET),
        ),
    ): RustChannelEnv {
        val pk = ByteArray(32) { keyByte.toByte() }
        val link = TestMeshLink(publicKey = pk, maxChannels = maxChannels, initialChannels = initialChannels)
        val runtime = TestRustRuntime("mc1-join-msg-")
        val device = testDeviceDto(radioID = radioId, publicKey = pk, maxChannels = maxChannels)
        runtime.seedBackup(devices = listOf(device))
        val active = runtime.connectLink(link)
        return RustChannelEnv(runtime, link, active, maxChannels)
    }

    private fun linkController(
        env: RustChannelEnv,
        regionScope: String? = null,
        radioProvider: () -> Uuid? = { env.activeRadioId },
    ) = JoinChannelLinkController(
        MeshCoreDeepLink.Channel(name = "Ops", secret = secret, regionScope = regionScope),
        JoinChannelLinkController.Dependencies(
            channelService = { env.serviceOrNull },
            radioId = radioProvider,
            maxChannels = { env.maxChannels },
        ),
    )

    private fun hashtagController(rawName: String, env: RustChannelEnv) = JoinHashtagFromMessageController(
        rawName,
        JoinHashtagFromMessageController.Dependencies(
            channelService = { env.serviceOrNull },
            radioId = { env.activeRadioId },
            maxChannels = { env.maxChannels },
        ),
    )

    @Test
    fun linkLoadMissingDeviceNoSlotsAndDisconnectRevocation() = runBlocking {
        val noRadio = JoinChannelLinkController(
            MeshCoreDeepLink.Channel(name = "Ops", secret = secret),
            JoinChannelLinkController.Dependencies({ null }, { null }, { 8 }),
        )
        noRadio.load()
        assertEquals(ChannelJoinPhase.MISSING_DEVICE, noRadio.state.value.phase)

        val takenChannels = mapOf(
            0 to ("Public" to TestMeshLink.PUBLIC_CHANNEL_SECRET),
            1 to ("Taken" to ByteArray(16) { 1 }),
        )
        openEnv(keyByte = 0x41, maxChannels = 2, initialChannels = takenChannels).use { fullEnv ->
            val fullCtrl = linkController(fullEnv)
            fullCtrl.load()
            assertEquals(ChannelJoinPhase.NO_SLOTS, fullCtrl.state.value.phase)

            fullEnv.serviceOrNull = null
            fullCtrl.load()
            assertEquals(ChannelJoinPhase.MISSING_DEVICE, fullCtrl.state.value.phase)
        }

        openEnv(keyByte = 0x42).use { first ->
            openEnv(keyByte = 0x43).use { replacement ->
                var liveService: ChannelService? = first.service
                val controller = JoinChannelLinkController(
                    MeshCoreDeepLink.Channel(name = "Ops", secret = secret),
                    JoinChannelLinkController.Dependencies(
                        channelService = { liveService },
                        radioId = { first.activeRadioId },
                        maxChannels = { 8 },
                    ),
                )
                controller.load()
                assertEquals(ChannelJoinPhase.READY, controller.state.value.phase)

                liveService = null
                controller.load()
                liveService = replacement.service
                controller.join { error("stale slot joined") }

                assertEquals(ChannelActionError.NoSlots, controller.state.value.error)
                assertTrue(replacement.setChannelFrames().isEmpty())
            }
        }
    }

    @Test
    fun channelReadFailureAndCancellationPropagateCorrectly() = runTest {
        TestRustRuntime("mc1-join-err-").use { runtime ->
            val base = RustConversationListStore(runtime.hostProvider)
            fun storeThrowing(block: suspend (Uuid) -> List<ChannelDto>): ChannelStore = object : ChannelStore by base {
                override suspend fun fetchChannels(radioID: Uuid): List<ChannelDto> = block(radioID)
            }
            fun serviceOver(store: ChannelStore) = ChannelService(runtime.host, store)

            val failingService = serviceOver(storeThrowing { error("db locked") })
            val failCtrl = JoinChannelLinkController(
                MeshCoreDeepLink.Channel(name = "Ops", secret = secret),
                JoinChannelLinkController.Dependencies({ failingService }, { radioId }, { 8 }),
            )
            failCtrl.load()
            assertEquals(ChannelJoinPhase.NO_SLOTS, failCtrl.state.value.phase)
            assertEquals(emptyList(), loadAvailableSlots(failingService, radioId, 8))

            val cancelled = CancellationException("superseded")
            val cancelService = serviceOver(storeThrowing { throw cancelled })
            val cancelCtrl = JoinChannelLinkController(
                MeshCoreDeepLink.Channel(name = "Ops", secret = secret),
                JoinChannelLinkController.Dependencies({ cancelService }, { radioId }, { 8 }),
            )
            assertSame(cancelled, assertFailsWith<CancellationException> { cancelCtrl.load() })
            assertEquals(ChannelJoinPhase.LOADING, cancelCtrl.state.value.phase)
            assertSame(
                cancelled,
                assertFailsWith<CancellationException> { loadAvailableSlots(cancelService, radioId, 8) },
            )
        }
    }

    @Test
    fun linkJoinWritesSecretAndAppliesOptionalRegionScope() = runBlocking {
        openEnv(keyByte = 0x44).use { env ->
            val inheritCtrl = linkController(env, regionScope = null)
            inheritCtrl.load()
            var inheritScope: ChannelFloodScope? = null
            inheritCtrl.join { inheritScope = it.floodScope }

            assertEquals(ChannelFloodScope.Inherit, inheritScope)
            assertEquals(1, inheritCtrl.state.value.successTick)
            val (name, writtenSecret) = env.setChannelFrames().single()
            assertEquals("Ops", name)
            assertContentEquals(secret, writtenSecret)
            assertEquals(
                ChannelFloodScope.Inherit,
                env.store.fetchChannels(env.activeRadioId).single { it.name == "Ops" }.floodScope,
            )
        }

        openEnv(keyByte = 0x45).use { env ->
            val scopedCtrl = linkController(env, regionScope = "testregion")
            scopedCtrl.load()
            var joinedScope: ChannelFloodScope? = null
            scopedCtrl.join { joinedScope = it.floodScope }

            assertEquals(ChannelFloodScope.Region("testregion"), joinedScope)
            assertEquals(
                ChannelFloodScope.Region("testregion"),
                env.store.fetchChannels(env.activeRadioId).single { it.name == "Ops" }.floodScope,
            )
        }
    }

    @Test
    fun hashtagFromMessageNormalizesRejectsInvalidAndRespectsDisconnect() = runBlocking {
        openEnv(keyByte = 0x46).use { env ->
            val controller = hashtagController("#General", env)
            assertEquals("#general", controller.fullChannelName)
            controller.load()
            var joined = false
            controller.join { joined = true }
            assertTrue(joined)
            val (name, writtenSecret) = env.setChannelFrames().single()
            assertEquals("#general", name)
            assertContentEquals(ChannelSecret.hashSecret("#general"), writtenSecret)

            val invalid = hashtagController("###", env)
            invalid.load()
            invalid.join { }
            assertEquals(ChannelActionError.InvalidName, invalid.state.value.error)

            var radioMissing = false
            val disconnected = JoinHashtagFromMessageController(
                "#ops",
                JoinHashtagFromMessageController.Dependencies(
                    channelService = { env.service },
                    radioId = { if (radioMissing) null else env.activeRadioId },
                    maxChannels = { env.maxChannels },
                ),
            )
            disconnected.load()
            radioMissing = true
            disconnected.join { error("should not join") }
            assertEquals(ChannelActionError.NoDeviceConnected, disconnected.state.value.error)

            env.serviceOrNull = null
            val offline = hashtagController("#ops", env)
            offline.load()
            assertEquals(ChannelJoinPhase.MISSING_DEVICE, offline.state.value.phase)
        }

        openEnv(keyByte = 0x47).use { first ->
            openEnv(keyByte = 0x48).use { replacement ->
                var liveService: ChannelService? = first.service
                val controller = JoinHashtagFromMessageController(
                    "#ops",
                    JoinHashtagFromMessageController.Dependencies(
                        channelService = { liveService },
                        radioId = { first.activeRadioId },
                        maxChannels = { 8 },
                    ),
                )
                controller.load()
                assertEquals(ChannelJoinPhase.READY, controller.state.value.phase)

                liveService = null
                controller.load()
                liveService = replacement.service
                controller.join { error("stale slot joined") }

                assertEquals(ChannelActionError.NoSlots, controller.state.value.error)
                assertTrue(replacement.setChannelFrames().isEmpty())
            }
        }
    }

    @Test
    fun hashtagJoinMatchesExistingSlottedChannelByDerivedSecretWithoutWritingRadio() = runBlocking {
        val opsSecret = ChannelSecret.hashtagChannelSecret("ops")
        val initialChannels = mapOf(
            0 to ("Public" to TestMeshLink.PUBLIC_CHANNEL_SECRET),
            2 to ("#ops" to opsSecret),
        )
        openEnv(keyByte = 0x49, initialChannels = initialChannels).use { env ->
            val existingSlotted = checkNotNull(env.service.getChannelBySecret(env.activeRadioId, opsSecret))
            val framesBefore = env.setChannelFrames().size

            val hashtagCtrl = JoinHashtagChannelController(
                JoinHashtagChannelController.Dependencies(
                    channelService = { env.service },
                    radioId = { env.activeRadioId },
                    availableSlots = { listOf(3, 4) },
                ),
            )
            hashtagCtrl.loadExisting()
            hashtagCtrl.setName("OPS")
            assertEquals(existingSlotted.id, hashtagCtrl.state.value.existingChannel?.id)

            var joinedFromSheet: ChannelDto? = null
            hashtagCtrl.join { joinedFromSheet = it }
            assertEquals(existingSlotted.id, joinedFromSheet?.id)
            assertEquals(framesBefore, env.setChannelFrames().size)

            val fromMessage = hashtagController("#OPS", env)
            fromMessage.load()
            var joinedFromMessage: ChannelDto? = null
            fromMessage.join { joinedFromMessage = it }
            assertEquals(existingSlotted.id, joinedFromMessage?.id)
            assertEquals(framesBefore, env.setChannelFrames().size)

            val freshCtrl = hashtagController("#newtag", env)
            freshCtrl.load()
            var joinedFresh: ChannelDto? = null
            freshCtrl.join { joinedFresh = it }
            assertEquals("#newtag", joinedFresh?.name)
            assertEquals(framesBefore + 1, env.setChannelFrames().size)
            val (writtenName, writtenSecret) = env.setChannelFrames().last()
            assertEquals("#newtag", writtenName)
            assertContentEquals(ChannelSecret.hashtagChannelSecret("newtag"), writtenSecret)
        }
    }

    @Test
    fun hashtagJoinWritesRadioWhenOnlyUnslottedChannelSharesSecret() = runBlocking {
        val archivedSecret = ChannelSecret.hashtagChannelSecret("archived")
        val pk = ByteArray(32) { 0x4A }
        val link = TestMeshLink(
            publicKey = pk,
            maxChannels = 8,
            initialChannels = mapOf(0 to ("Public" to TestMeshLink.PUBLIC_CHANNEL_SECRET)),
        )
        TestRustRuntime("mc1-join-unslotted-").use { runtime ->
            val unslotted = ChannelDto(
                id = Uuid.normalized("C0000000-0000-0000-0000-000000000099"),
                radioID = radioId,
                name = "#archived",
                secret = archivedSecret,
                isEnabled = true,
                unreadCount = 0,
                slotIndex = null,
            )
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = pk, maxChannels = 8)),
                channels = listOf(unslotted),
            )
            val active = runtime.connectLink(link)
            val env = RustChannelEnv(runtime, link, active, maxChannels = 8)

            val hashtagCtrl = JoinHashtagChannelController(
                JoinHashtagChannelController.Dependencies(
                    channelService = { env.service },
                    radioId = { env.activeRadioId },
                    availableSlots = { listOf(1, 2) },
                ),
            )
            hashtagCtrl.loadExisting()
            hashtagCtrl.setName("archived")
            assertEquals(null, hashtagCtrl.state.value.existingChannel)

            var joined: ChannelDto? = null
            hashtagCtrl.join { joined = it }
            assertEquals("#archived", joined?.name)
            assertTrue(joined?.isSlotted == true)
            assertEquals(1, env.setChannelFrames().size)
            assertContentEquals(archivedSecret, env.setChannelFrames().single().second)
        }
    }

    private companion object {
        const val CMD_SET_CHANNEL = 0x20
    }
}
