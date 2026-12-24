package one.meshcore.remotenode.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import one.meshcore.backup.ContactDto
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.battery.OCVPreset
import one.meshcore.chat.NodeNameMatchKind
import one.meshcore.chat.pathdetail.PathEncoding
import one.meshcore.contact.CONTACT_FLOOD_PATH_SENTINEL
import one.meshcore.contact.ContactLocalFieldsPatch
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.model.ContactType
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.remotenode.NodeSnapshotService
import one.meshcore.remotenode.NodeSnapshotStore
import one.meshcore.remotenode.testContact
import one.meshcore.remotenode.testOwnerInfoResponse
import one.meshcore.remotenode.testSession
import one.meshcore.remotenode.testUuid
import one.meshcore.rust.OwnerInfoWireReply
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustNodeSnapshotStore
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class NodeRoutePathLogicTest {
    @Test
    fun floodSummaryUsesFloodLabel() {
        val contact = contact(outPathLength = CONTACT_FLOOD_PATH_SENTINEL)
        assertEquals(
            "No route set",
            NodeRoutePathLogic.summaryText(contact, floodLabel = "No route set", directLabel = "Direct"),
        )
    }

    @Test
    fun directSummaryUsesDirectLabel() {
        val contact = contact(outPathLength = PathEncoding.encodePathLen(1, 0))
        assertEquals(
            "Direct",
            NodeRoutePathLogic.summaryText(contact, floodLabel = "No route set", directLabel = "Direct"),
        )
    }

    @Test
    fun resolveHopsMatchesRepeaterPrefix() {
        val hopByte = 0xAB.toByte()
        val target = contact(
            outPathLength = PathEncoding.encodePathLen(1, 1),
            outPath = byteArrayOf(hopByte),
            publicKey = ByteArray(32) { 0x11 },
            name = "Target",
        )
        val repeaterKey = ByteArray(32) { 0x00 }.also { it[0] = hopByte }
        val repeater = contact(
            outPathLength = CONTACT_FLOOD_PATH_SENTINEL,
            publicKey = repeaterKey,
            name = "Hilltop",
            type = ContactType.REPEATER,
        )
        val hops = NodeRoutePathLogic.resolveHops(target, listOf(repeater), unknownHopLabel = "<unknown>")
        assertEquals(1, hops.size)
        assertEquals("AB", hops.single().hex)
        assertEquals("Hilltop", hops.single().resolution.displayName)
        assertEquals(NodeNameMatchKind.EXACT, hops.single().resolution.matchKind)
    }

    @Test
    fun resolveHopsUnknownWhenNoMatch() {
        val contact = contact(
            outPathLength = PathEncoding.encodePathLen(1, 1),
            outPath = byteArrayOf(0xCD.toByte()),
        )
        val hops = NodeRoutePathLogic.resolveHops(contact, emptyList(), unknownHopLabel = "<unknown>")
        assertEquals(1, hops.size)
        assertEquals("<unknown>", hops.single().resolution.displayName)
        assertEquals(NodeNameMatchKind.UNRESOLVED, hops.single().resolution.matchKind)
    }

    @Test
    fun resolveHopsNamesARepeaterKnownOnlyFromAnAdvert() {
        val hopByte = 0xEF.toByte()
        val target = contact(
            outPathLength = PathEncoding.encodePathLen(1, 1),
            outPath = byteArrayOf(hopByte),
            publicKey = ByteArray(32) { 0x11 },
            name = "Target",
        )
        val heard = DiscoveredNodeRecord(
            id = Uuid.normalized("D0000000-0000-0000-0000-000000000010"),
            radioID = Uuid.normalized("B0000000-0000-0000-0000-000000000010"),
            publicKey = ByteArray(32) { 0x00 }.also { it[0] = hopByte },
            name = "Ridge Relay",
            typeRawValue = ContactType.REPEATER.raw,
            lastHeardEpochSeconds = 0,
        )
        val hops = NodeRoutePathLogic.resolveHops(target, emptyList(), "<unknown>", discovered = listOf(heard))
        assertEquals("Ridge Relay", hops.single().resolution.displayName)
    }

    @Test
    fun resolveHopsIgnoresADiscoveredNonRepeater() {
        val hopByte = 0xFE.toByte()
        val target = contact(
            outPathLength = PathEncoding.encodePathLen(1, 1),
            outPath = byteArrayOf(hopByte),
            publicKey = ByteArray(32) { 0x11 },
            name = "Target",
        )
        val heard = DiscoveredNodeRecord(
            id = Uuid.normalized("D0000000-0000-0000-0000-000000000011"),
            radioID = Uuid.normalized("B0000000-0000-0000-0000-000000000010"),
            publicKey = ByteArray(32) { 0x00 }.also { it[0] = hopByte },
            name = "Just A Phone",
            typeRawValue = ContactType.CHAT.raw,
            lastHeardEpochSeconds = 0,
        )
        val hops = NodeRoutePathLogic.resolveHops(target, emptyList(), "<unknown>", discovered = listOf(heard))
        assertEquals("<unknown>", hops.single().resolution.displayName)
    }

    @Test
    fun floodHasNoResolvedHops() {
        val contact = contact(outPathLength = CONTACT_FLOOD_PATH_SENTINEL)
        assertTrue(NodeRoutePathLogic.resolveHops(contact, emptyList(), "<unknown>").isEmpty())
    }

    private fun contact(
        outPathLength: Int,
        outPath: ByteArray = ByteArray(0),
        publicKey: ByteArray = ByteArray(32) { 1 },
        name: String = "Node",
        type: ContactType = ContactType.REPEATER,
    ): ContactDto = testContactDto(
        id = Uuid.normalized("A0000000-0000-0000-0000-000000000010"),
        radioID = Uuid.normalized("B0000000-0000-0000-0000-000000000010"),
        publicKey = publicKey,
        name = name,
        typeRawValue = type.raw,
        outPathLength = outPathLength,
        outPath = outPath,
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteAdminWorkspaceTest {
    @Test
    fun remintedSessionAndNameKeepSettingsAndCliDrafts() = runTest {
        val harness = RemoteAdminTestHarness.create(backgroundScope)
        try {
            val original = testSession()
            val family = harness.workspaces.family(original)
            val settings = family.repeaterSettings()
            val cli = family.cli(remoteCliMessages)
            settings.setOwnerInfo("Saved draft")
            cli.setInput("get name")
            val renamed = original.copy(id = testUuid(2), name = "Renamed node")
            val reopened = harness.workspaces.family(renamed)

            assertSame(family, reopened)
            assertSame(settings, reopened.repeaterSettings())
            assertSame(cli, reopened.cli(remoteCliMessages))
            assertEquals("Saved draft", settings.state.value.contactInfo.ownerInfo)
            assertEquals("get name", cli.state.value.currentInput)
            assertTrue(cli.state.value.promptText.startsWith("@Renamed node"))
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun fullKeyRoleAndRadioPartitionAreIndependentAndCopied() = runTest {
        val harness = RemoteAdminTestHarness.create(backgroundScope)
        try {
            val original = testSession()
            val copy = original.copy(publicKey = original.publicKey.copyOf())
            val family = harness.workspaces.family(original)
            val changedTail = copy.copy(publicKey = copy.publicKey.copyOf().also { it[it.lastIndex]++ })
            assertNotSame(family, harness.workspaces.family(changedTail))
            assertNotSame(family, harness.workspaces.family(copy.copy(role = RemoteNodeRole.ROOM_SERVER)))
            assertNotSame(family, harness.workspaces.family(copy.copy(radioID = testUuid(100))))
            original.publicKey[0]++
            assertSame(family, harness.workspaces.family(copy))
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun openingSettingsDoesNotStartStatusReads() = runTest {
        val session = testSession(isConnected = true)
        val harness = RemoteAdminTestHarness.create(backgroundScope, sessions = listOf(session))
        try {
            val family = harness.workspaces.family(session)
            runCurrent()
            assertTrue(harness.link.requestOwnerInfoCalls.isEmpty())
            val settings = family.repeaterSettings()
            runCurrent()
            assertEquals(0, harness.link.requestOwnerInfoCalls.size)
            settings.setContactInfoExpanded(true)
            awaitRust { harness.link.requestOwnerInfoCalls.size == 1 }
            assertEquals(1, harness.link.requestOwnerInfoCalls.size)
            assertTrue(harness.link.requestStatusCalls.isEmpty())
            assertTrue(harness.link.requestTelemetryCalls.isEmpty())
            assertTrue(harness.link.requestNeighboursCalls.isEmpty())
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun resetRejectsAReadingThatIgnoresCancellation() = runTest {
        val firstReply = CompletableDeferred<one.meshcore.meshcore.OwnerInfoResponse>()
        val secondReply = CompletableDeferred<one.meshcore.meshcore.OwnerInfoResponse>()
        val session = testSession(isConnected = true)
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            sessions = listOf(session),
            linkConfigurator = {
                onRequestOwnerInfo = { callIndex, _ ->
                    OwnerInfoWireReply.Deferred(if (callIndex == 1) firstReply else secondReply)
                }
            },
        )
        try {
            val old = harness.workspaces.family(session).repeaterSettings()
            old.setContactInfoExpanded(true)
            awaitRust { harness.link.requestOwnerInfoCalls.size == 1 }
            harness.workspaces.reset()
            runCurrent()
            val replacement = harness.workspaces.family(session).repeaterSettings()
            replacement.setContactInfoExpanded(true)
            awaitRust { harness.link.requestOwnerInfoCalls.size == 2 }
            old.setOwnerInfo("Old draft")
            replacement.setOwnerInfo("New draft")
            runCurrent()
            val reading = testOwnerInfoResponse(ownerInfo = "Remote reading")
            firstReply.complete(reading)
            secondReply.complete(reading)
            awaitRust { replacement.state.value.deviceInfo.load.loaded }

            assertNotSame(old, replacement)
            assertEquals("Old draft", old.state.value.contactInfo.ownerInfo)
            assertEquals("New draft", replacement.state.value.contactInfo.ownerInfo)
            assertFalse(old.state.value.contactInfo.load.loaded)
            assertTrue(replacement.state.value.deviceInfo.load.loaded)
            assertFalse(old.state.value.deviceInfo.load.loaded)
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun staleRadioFamiliesCannotReadOrSaveThroughReplacementGraph() = runTest {
        val original = testSession(isConnected = true)
        val current = original.copy(radioID = testUuid(100))
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            radioId = testUuid(100),
            sessions = listOf(current),
        )
        try {
            harness.radioId = original.radioID
            harness.workspaces.family(original)
            harness.workspaces.reset()
            runCurrent()
            harness.radioId = testUuid(100)
            val backing = harness.runtime.contactStore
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
                engine = harness.runtime.host,
            )
            val snapshots = RustNodeSnapshotStore(harness.runtime.hostProvider)
            harness.currentSnapshots = NodeSnapshotService(snapshots)
            val staleRepeater = harness.workspaces.family(original).repeaterStatus()
            staleRepeater.setStatusExpanded(true)
            runCurrent()
            staleRepeater.selectOcvPreset(OCVPreset.LI_FE_PO4)
            runCurrent()
            assertTrue(harness.link.requestStatusCalls.isEmpty())
            assertEquals(0, contactReads)
            assertEquals(0, contactWrites)
            assertTrue(snapshots.fetchSnapshots(original.publicKey, null).isEmpty())

            val freshRepeater = harness.workspaces.family(current).repeaterStatus()
            freshRepeater.setStatusExpanded(true)
            awaitRust { harness.link.requestStatusCalls.isNotEmpty() && contactReads >= 1 }
            assertTrue(harness.link.requestStatusCalls.isNotEmpty())
            assertTrue(contactReads >= 1)
            freshRepeater.selectOcvPreset(OCVPreset.LI_FE_PO4)
            awaitRust { contactWrites == 1 }
            assertEquals(1, contactWrites)
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun obsoleteResetCannotRetireTheCurrentWorkspace() = runTest {
        val harness = RemoteAdminTestHarness.create(backgroundScope)
        try {
            val session = testSession()
            val settings = harness.workspaces.family(session).repeaterSettings()
            harness.workspaces.reset { false }
            runCurrent()
            assertSame(settings, harness.workspaces.family(session).repeaterSettings())
            harness.workspaces.reset()
            runCurrent()
            assertNotSame(settings, harness.workspaces.family(session).repeaterSettings())
        } finally {
            harness.closeAsync()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class RemotePersistenceLifetimeTest {
    @Test
    fun retiredRepeaterCannotSaveCurveAfterSuspendedContactLookup() = runTest {
        verifyCurveBoundary(retire = true)
    }

    @Test
    fun replacedServiceCannotSaveCurveAfterSuspendedContactLookup() = runTest {
        verifyCurveBoundary(retire = false)
    }

    @Test
    fun retiredStatusCannotCaptureAfterNonCooperativeBaselineRead() = runTest {
        val baseline = CompletableDeferred<NodeStatusSnapshotDto?>()
        var reads = 0
        val session = testSession(isConnected = true)
        val harness = RemoteAdminTestHarness.create(backgroundScope, sessions = listOf(session))
        try {
            val backing = RustNodeSnapshotStore(harness.runtime.hostProvider)
            val store = object : NodeSnapshotStore by backing {
                override suspend fun previousStatusSnapshot(
                    nodePublicKey: ByteArray,
                    before: Double,
                ): NodeStatusSnapshotDto? {
                    reads++
                    return withContext(NonCancellable) { baseline.await() }
                }
            }
            val snapshots = NodeSnapshotService(store)
            val vm = NodeStatusViewModel(
                backgroundScope,
                session,
                NodeStatusViewModel.Dependencies(
                    repeaterAdminService = { harness.repeater },
                    nodeSnapshotService = { snapshots },
                ),
            )
            vm.setStatusExpanded(true)
            awaitRust { reads == 1 }
            assertEquals(1, reads)
            vm.close()
            val state = vm.state.value
            baseline.complete(null)
            runCurrent()
            assertEquals(state, vm.state.value)
        } finally {
            harness.closeAsync()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun TestScope.verifyCurveBoundary(retire: Boolean) {
    val runtime = TestRustRuntime(prefix = "mc1-ui-curve-")
    try {
        val contact = testContact()
        runtime.seedBackup(
            devices = listOf(testDeviceDto(radioID = contact.radioID, publicKey = ByteArray(32) { 0x01 })),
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
        var currentService: ContactService? = ContactService(
            store,
            now = { 0L },
            engine = runtime.host,
        )
        val vm = NodeStatusViewModel(
            backgroundScope,
            testSession(),
            NodeStatusViewModel.Dependencies(
                repeaterAdminService = { null },
                contactService = { currentService },
                radioId = { contact.radioID },
            ),
        )
        vm.setBatteryCurveExpanded(true)
        val select = { vm.selectOcvPreset(OCVPreset.LI_FE_PO4) }
        val close = vm::close
        val fields = { vm.state.value }
        awaitRust { fields().ocvLoaded }
        select()
        awaitRust { reads == 1 }
        if (retire) {
            close()
        } else {
            currentService = ContactService(
                backing,
                now = { 0L },
                engine = runtime.host,
            )
        }
        val retired = fields()
        gate.complete(Unit)
        awaitRust { vm.ocvJob?.isActive != true }
        assertEquals(0, writes)
        assertNull(fields().ocvError)
        if (retire) assertEquals(retired, fields()) else assertFalse(fields().isSavingOcv)
    } finally {
        runtime.close()
    }
}
