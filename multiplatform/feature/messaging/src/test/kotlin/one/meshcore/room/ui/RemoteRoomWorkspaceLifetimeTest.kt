package one.meshcore.room.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import one.meshcore.backup.ContactDto
import one.meshcore.battery.OCVPreset
import one.meshcore.contact.ContactLocalFieldsPatch
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.remotenode.NodeSnapshotService
import one.meshcore.remotenode.testContact
import one.meshcore.remotenode.testUuid
import one.meshcore.remotenode.ui.APPLY_SUCCESS_FLASH_MS
import one.meshcore.remotenode.ui.OcvCurveState
import one.meshcore.remotenode.ui.RemoteAdminWorkspaces
import one.meshcore.remotenode.ui.RemoteMutation
import one.meshcore.room.RoomAdminService
import one.meshcore.room.roomSession
import one.meshcore.rust.CliWireReply
import one.meshcore.rust.StatusWireReply
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.stores.RustNodeSnapshotStore
import one.meshcore.testing.persistence.seedDevice
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private class RoomWorkspaceHarness(
    scope: CoroutineScope,
    initialRoom: RoomAdminService?,
    initialRadioId: Uuid? = testUuid(99),
) {
    var currentRoom: RoomAdminService? = initialRoom
    var radioId: Uuid? = initialRadioId
    var currentContacts: ContactService? = null
    var currentSnapshots: NodeSnapshotService? = null
    val workspaces = RemoteAdminWorkspaces(
        scope,
        RemoteAdminWorkspaces.Dependencies(
            repeaterAdminService = { null },
            roomAdminService = { currentRoom },
            contactService = { currentContacts },
            nodeSnapshotService = { currentSnapshots },
            radioId = { radioId },
            isRadioConnected = { true },
        ),
    )
}

private fun scriptCli(rig: ConnectedRoomRustRig, respond: suspend (String) -> String): CopyOnWriteArrayList<String> {
    val commands = CopyOnWriteArrayList<String>()
    rig.link.onSendCommand = { destKey, wireCommand ->
        val pipe = wireCommand.indexOf('|')
        val prefix = if (pipe >= 0) wireCommand.substring(0, pipe + 1) else ""
        val body = if (pipe >= 0) wireCommand.substring(pipe + 1) else wireCommand
        commands.add(body)
        val senderPrefix = destKey.copyOf(TestMeshLink.PREFIX_LENGTH)
        rig.managerScope.launch {
            rig.link.emitCliResponse(prefix + respond(body), senderPrefix)
        }
        CliWireReply.AckOnly(1_000u)
    }
    return commands
}

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteRoomWorkspaceLifetimeTest {
    @Test
    fun hiddenApplyKeepsLaterDraftAndSuccessUntilShown() = runTest {
        val ack = CompletableDeferred<String>()
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_FLOOD_PATH_LENGTH)),
            loginPermissionRaw = ROOM_ACL_ADMIN,
        ).use { rig ->
            val commands = scriptCli(rig) { command ->
                if (command.startsWith("set ")) ack.await() else "Original owner"
            }
            val session = rig.joinRoom()
            val harness = RoomWorkspaceHarness(
                backgroundScope,
                rig.services.roomAdminService,
                checkNotNull(rig.services.activeRadioId),
            )
            val settings = harness.workspaces.family(session).roomSettings()
            settings.loadContactInfo()
            awaitCondition { settings.state.value.contactInfo.load.loaded }
            val mount = settings.settingsShown()
            settings.setOwnerInfo("Submitted owner")
            settings.applyContactInfo()
            awaitCondition { commands.size == 2 }
            settings.settingsHidden(mount)
            settings.setOwnerInfo("Later draft")
            ack.complete("OK")
            awaitCondition { !settings.state.value.isMutating(RemoteMutation.CONTACT_INFO) }
            advanceTimeBy(APPLY_SUCCESS_FLASH_MS * 2)
            runCurrent()

            assertSame(settings, harness.workspaces.family(session).roomSettings())
            assertEquals("Later draft", settings.state.value.contactInfo.ownerInfo)
            assertTrue(settings.state.value.contactInfo.modified)
            assertFalse(settings.state.value.isMutating(RemoteMutation.CONTACT_INFO))
            assertTrue(settings.state.value.isFlashing(RemoteMutation.CONTACT_INFO))
            settings.settingsShown()
            runCurrent()
            advanceTimeBy(APPLY_SUCCESS_FLASH_MS)
            runCurrent()
            assertFalse(settings.state.value.isFlashing(RemoteMutation.CONTACT_INFO))
            assertEquals(listOf("get owner.info", "set owner.info Submitted owner"), commands.toList())
        }
    }

    @Test
    fun anOutgoingMountCannotHideTheIncomingMountsFeedback() = runTest {
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_FLOOD_PATH_LENGTH)),
            loginPermissionRaw = ROOM_ACL_ADMIN,
        ).use { rig ->
            val commands = scriptCli(rig) { "OK" }
            val session = rig.joinRoom()
            val harness = RoomWorkspaceHarness(
                backgroundScope,
                rig.services.roomAdminService,
                checkNotNull(rig.services.activeRadioId),
            )
            val settings = harness.workspaces.family(session).roomSettings()
            settings.loadContactInfo()
            awaitCondition { commands.size == 1 && !settings.state.value.contactInfo.load.isLoading }
            val outgoing = settings.settingsShown()
            settings.settingsShown()
            settings.settingsHidden(outgoing)
            settings.setOwnerInfo("Changed")
            settings.applyContactInfo()
            awaitCondition { settings.state.value.isFlashing(RemoteMutation.CONTACT_INFO) }
            assertTrue(settings.state.value.isFlashing(RemoteMutation.CONTACT_INFO))
            advanceTimeBy(APPLY_SUCCESS_FLASH_MS)
            runCurrent()
            assertFalse(settings.state.value.isFlashing(RemoteMutation.CONTACT_INFO))
        }
    }

    @Test
    fun sameRadioReplacementUsesLiveServiceAndKeepsDraft() = runTest {
        val seeded = roomSession(isConnected = false, permissionLevel = RoomPermissionLevel.ADMIN)
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_FLOOD_PATH_LENGTH)),
            initialSessions = listOf(seeded),
            loginPermissionRaw = ROOM_ACL_ADMIN,
        ).use { oldRig ->
            openConnectedRoomRig(
                contacts = listOf(roomWireContact(outPathLength = ROOM_FLOOD_PATH_LENGTH)),
                initialSessions = listOf(seeded),
                loginPermissionRaw = ROOM_ACL_ADMIN,
            ).use { replacementRig ->
                val oldCommands = scriptCli(oldRig) { "Original" }
                val replacementCommands = scriptCli(replacementRig) { "OK" }
                val session = oldRig.joinRoom()
                replacementRig.joinRoom()
                val harness = RoomWorkspaceHarness(
                    backgroundScope,
                    oldRig.services.roomAdminService,
                    checkNotNull(oldRig.services.activeRadioId),
                )
                val settings = harness.workspaces.family(session).roomSettings()
                settings.loadContactInfo()
                awaitCondition { settings.state.value.contactInfo.load.loaded }
                settings.setOwnerInfo("Retained draft")
                harness.currentRoom = replacementRig.services.roomAdminService
                harness.workspaces.reattach()
                runCurrent()
                assertSame(settings, harness.workspaces.family(session).roomSettings())
                settings.applyContactInfo()
                awaitCondition { !settings.state.value.contactInfo.modified }
                assertEquals(listOf("get owner.info"), oldCommands.toList())
                assertEquals(listOf("set owner.info Retained draft"), replacementCommands.toList())
                assertFalse(settings.state.value.contactInfo.modified)
            }
        }
    }

    @Test
    fun resetRejectsNonCooperativeApplyAck() = runTest {
        val ack = CompletableDeferred<String>()
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_FLOOD_PATH_LENGTH)),
            loginPermissionRaw = ROOM_ACL_ADMIN,
        ).use { rig ->
            val commands = scriptCli(rig) { command ->
                if (command.startsWith("set ")) withContext(NonCancellable) { ack.await() } else "Original"
            }
            val session = rig.joinRoom()
            val harness = RoomWorkspaceHarness(
                backgroundScope,
                rig.services.roomAdminService,
                checkNotNull(rig.services.activeRadioId),
            )
            val old = harness.workspaces.family(session).roomSettings()
            old.loadContactInfo()
            awaitCondition { old.state.value.contactInfo.load.loaded }
            old.setOwnerInfo("Submitted")
            old.applyContactInfo()
            awaitCondition { commands.size == 2 }
            harness.workspaces.reset()
            runCurrent()
            val replacement = harness.workspaces.family(session).roomSettings()
            replacement.setOwnerInfo("New draft")
            val retiredState = old.state.value
            ack.complete("OK")
            runCurrent()
            assertEquals(retiredState, old.state.value)
            assertEquals("New draft", replacement.state.value.contactInfo.ownerInfo)
            assertFalse(replacement.state.value.isFlashing(RemoteMutation.CONTACT_INFO))
        }
    }

    @Test
    fun roomRetryDoesNotReissueOnReplacedService() = runTest {
        openConnectedRoomRig(
            contacts = listOf(roomWireContact(outPathLength = ROOM_FLOOD_PATH_LENGTH)),
        ).use { rig ->
            withIdleRustRuntime { replacementRuntime ->
                rig.link.onRequestStatus = { _, _ -> StatusWireReply.NoReply(5_000u) }
                val session = rig.joinRoom()
                val harness = RoomWorkspaceHarness(
                    backgroundScope,
                    rig.services.roomAdminService,
                    checkNotNull(rig.services.activeRadioId),
                )
                val vm = harness.workspaces.family(session).roomStatus()
                vm.requestStatus()
                awaitCondition { rig.link.requestStatusCalls.size == 1 }
                assertEquals(1, rig.link.requestStatusCalls.size)
                harness.currentRoom = RoomAdminService(
                    replacementRuntime.roomMembershipStore,
                    replacementRuntime.remoteAdminTargetStore,
                    engine = replacementRuntime.host,
                )
                rig.manager.disconnect()
                rig.time.advanceBy(kotlin.time.Duration.parse("500ms"))
                awaitCondition { !vm.state.value.isLoadingStatus }
                assertEquals(1, rig.link.requestStatusCalls.size)
                assertFalse(vm.state.value.isLoadingStatus)
                assertNull(vm.state.value.statusSectionError)
            }
        }
    }

    @Test
    fun staleRoomFamilyCannotReadOrSaveThroughReplacementGraph() = runTest {
        openConnectedRoomRig(
            radioId = testUuid(100),
            contacts = listOf(roomWireContact(radioID = testUuid(100), outPathLength = ROOM_FLOOD_PATH_LENGTH)),
        ).use { freshRig ->
            withIdleRustRuntime { originalRuntime ->
                val originalRoomService = RoomAdminService(
                    originalRuntime.roomMembershipStore,
                    originalRuntime.remoteAdminTargetStore,
                    engine = originalRuntime.host,
                )
                val harness = RoomWorkspaceHarness(backgroundScope, originalRoomService, testUuid(99))
                val original = roomSession()
                harness.workspaces.family(original)
                harness.workspaces.reset()
                runCurrent()
                harness.radioId = testUuid(100)
                val backing = freshRig.services.contactStore
                var contactReads = 0
                var contactWrites = 0
                val store = object : ContactStore by backing {
                    override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? {
                        contactReads++
                        return backing.fetchContact(radioID, publicKey)
                    }

                    override suspend fun updateContactLocalFields(id: Uuid, patch: ContactLocalFieldsPatch): Boolean {
                        contactWrites++
                        return backing.updateContactLocalFields(id, patch)
                    }
                }
                harness.currentContacts = ContactService(
                    store,
                    now = { 0L },
                    engine = freshRig.runtime.host,
                )
                val snapshots = RustNodeSnapshotStore(freshRig.runtime.hostProvider)
                harness.currentSnapshots = NodeSnapshotService(snapshots)
                val staleRoom = harness.workspaces.family(original).roomStatus()
                staleRoom.setStatusExpanded(true)
                runCurrent()
                staleRoom.selectOcvPreset(OCVPreset.LI_FE_PO4)
                runCurrent()
                assertTrue(freshRig.link.requestStatusCalls.isEmpty())
                assertEquals(0, contactReads)
                assertEquals(0, contactWrites)
                assertTrue(snapshots.fetchSnapshots(original.publicKey, null).isEmpty())

                val freshRoomSession = freshRig.joinRoom()
                harness.currentRoom = freshRig.services.roomAdminService
                val freshRoom = harness.workspaces.family(freshRoomSession).roomStatus()
                freshRoom.setStatusExpanded(true)
                awaitCondition { freshRig.link.requestStatusCalls.isNotEmpty() && freshRoom.state.value.ocvLoaded }
                assertTrue(freshRig.link.requestStatusCalls.isNotEmpty())
                assertTrue(contactReads >= 1)
                freshRoom.selectOcvPreset(OCVPreset.LI_FE_PO4)
                awaitCondition { contactWrites == 1 }
                assertEquals(1, contactWrites)
            }
        }
    }

    @Test
    fun retiredRoomCannotSaveCurveAfterSuspendedContactLookup() = runTest {
        withIdleRustRuntime { runtime ->
            val contact = testContact()
            runtime.seedBackup(
                devices = listOf(seedDevice(contact.radioID, ByteArray(32) { 0x01 }, emptyList())),
                contacts = listOf(contact),
            )
            val backing = runtime.contactStore
            val gate = CompletableDeferred<Unit>()
            var writes = 0
            var reads = 0
            val store = object : ContactStore by backing {
                override suspend fun fetchContact(id: Uuid): ContactDto? {
                    reads++
                    withContext(NonCancellable) { gate.await() }
                    return backing.fetchContact(id)
                }

                override suspend fun updateContactLocalFields(id: Uuid, patch: ContactLocalFieldsPatch): Boolean {
                    writes++
                    return backing.updateContactLocalFields(id, patch)
                }
            }
            val service = ContactService(
                store,
                now = { 0L },
                engine = runtime.host,
            )
            val room = roomSession()
            val vm = RoomStatusViewModel(
                backgroundScope,
                one.meshcore.backup.RemoteAdminTargetDto(
                    id = room.id,
                    radioID = room.radioID,
                    publicKey = room.publicKey,
                    name = room.name,
                    role = one.meshcore.model.RemoteNodeRole.ROOM_SERVER,
                    latitude = room.latitude,
                    longitude = room.longitude,
                    isConnected = room.isConnected,
                    permissionLevel = room.permissionLevel,
                    lastConnectedDate = room.lastConnectedDate,
                ),
                RoomStatusViewModel.Dependencies(
                    roomAdminService = { null },
                    contactService = { service },
                    radioId = { contact.radioID },
                ),
            )
            vm.setBatteryCurveExpanded(true)
            awaitCondition { (vm.state.value as OcvCurveState).ocvLoaded }
            assertTrue((vm.state.value as OcvCurveState).ocvLoaded)
            vm.selectOcvPreset(OCVPreset.LI_FE_PO4)
            awaitCondition { reads == 1 }
            assertEquals(1, reads)
            vm.close()
            val retired = vm.state.value
            gate.complete(Unit)
            runCurrent()
            assertEquals(0, writes)
            assertNull(vm.state.value.ocvError)
            assertEquals(retired, vm.state.value)
        }
    }
}
