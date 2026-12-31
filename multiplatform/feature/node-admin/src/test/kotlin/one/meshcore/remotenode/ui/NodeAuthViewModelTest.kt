package one.meshcore.remotenode.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.ContactDto
import one.meshcore.contact.CONTACT_FLOOD_PATH_SENTINEL
import one.meshcore.contact.ContactService
import one.meshcore.contact.DiscoveredNodeRecord
import one.meshcore.contact.UserLocation
import one.meshcore.model.ContactType
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.remotenode.NodePasswordLoadOutcome
import one.meshcore.remotenode.NodePasswordScope
import one.meshcore.remotenode.NodePasswordStore
import one.meshcore.remotenode.RepeaterAdminService
import one.meshcore.remotenode.passwordFitsByteLimit
import one.meshcore.rust.LoginWireReply
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testDiscoveredNodeDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NodeAuthViewModelTest {
    private companion object {
        const val DRAIN_STEPS = 10
        const val LOGIN_TIMEOUT_MS = 15_000L
    }

    private val radio = Uuid.normalized("A0000000-0000-0000-0000-000000000064")

    private fun contact(floodRouted: Boolean) = testContactDto(
        id = Uuid.normalized("A0000000-0000-0000-0000-000000000001"),
        radioID = radio,
        publicKey = ByteArray(32) { 0xAA.toByte() },
        name = "Repeater",
        typeRawValue = ContactType.REPEATER.raw,
        outPathLength = if (floodRouted) 0xFF else 0x01,
        outPath = if (floodRouted) ByteArray(0) else byteArrayOf(0xA1.toByte()),
    )

    private fun TestScope.viewModel(
        contact: ContactDto,
        passwordStore: InMemoryNodePasswordStore = InMemoryNodePasswordStore(),
        radioId: Uuid? = radio,
        errorText: (Throwable) -> String = { LOCALIZED_ERROR },
    ) = NodeAuthViewModel(
        scope = backgroundScope,
        contact = contact,
        role = RemoteNodeRole.REPEATER,
        dependencies = NodeAuthViewModel.Dependencies(
            repeaterAdminService = { null },
            roomServerService = { null },
            passwordStore = { passwordStore },
            contactService = { null },
            radioId = { radioId },
            errorText = errorText,
        ),
    )

    private fun TestScope.floodTestViewModel(
        contact: ContactDto,
        admin: RepeaterAdminService,
        passwordStore: NodePasswordStore,
    ) = NodeAuthViewModel(
        scope = this,
        contact = contact,
        role = RemoteNodeRole.REPEATER,
        dependencies = NodeAuthViewModel.Dependencies(
            repeaterAdminService = { admin },
            roomServerService = { null },
            passwordStore = { passwordStore },
            contactService = { null },
            radioId = { radio },
            errorText = { LOCALIZED_ERROR },
        ),
    )

    private fun TestScope.quietRepeaterSignIn(countPasswordStore: Boolean = true): QuietRepeaterSignIn {
        val reads = QuietRepeaterSignInReads()
        val vm = NodeAuthViewModel(
            scope = backgroundScope,
            contact = contact(floodRouted = false),
            role = RemoteNodeRole.REPEATER,
            dependencies = NodeAuthViewModel.Dependencies(
                repeaterAdminService = {
                    reads.radioReads += 1
                    null
                },
                roomServerService = {
                    reads.radioReads += 1
                    null
                },
                passwordStore = {
                    if (countPasswordStore) reads.radioReads += 1
                    InMemoryNodePasswordStore()
                },
                contactService = {
                    reads.radioReads += 1
                    null
                },
                radioId = { radio },
                errorText = { LOCALIZED_ERROR },
            ),
        )
        return QuietRepeaterSignIn(vm, reads)
    }

    @Test
    fun loadPathCarriesDiscoveredRowsAndTheUserLocationIntoTheState() = runTest {
        val heardId = Uuid.normalized("A0000000-0000-0000-0000-000000000201")
        val heardKey = ByteArray(32) { 0xA1.toByte() }
        val heard = DiscoveredNodeRecord(
            id = heardId,
            radioID = radio,
            publicKey = heardKey,
            name = "Ridge Relay",
            typeRawValue = ContactType.REPEATER.raw,
            lastHeardEpochSeconds = 0,
        )
        val runtime = TestRustRuntime(prefix = "mc1-ui-auth-path-")
        try {
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = radio, publicKey = ByteArray(32) { 0x01 })),
                discoveredNodes = listOf(
                    testDiscoveredNodeDto(
                        id = heardId,
                        radioID = radio,
                        publicKey = heardKey,
                        name = "Ridge Relay",
                        typeRawValue = ContactType.REPEATER.raw,
                        lastHeard = 0.0,
                        lastAdvertTimestamp = 0L,
                        outPathLength = CONTACT_FLOOD_PATH_SENTINEL,
                    ),
                ),
            )
            val contactService = ContactService(
                store = runtime.contactStore,
                now = { 0L },
                engine = runtime.host,
            )
            val here = UserLocation(latitude = 37.0, longitude = -122.0)
            val vm = NodeAuthViewModel(
                scope = backgroundScope,
                contact = contact(floodRouted = false),
                role = RemoteNodeRole.REPEATER,
                dependencies = NodeAuthViewModel.Dependencies(
                    repeaterAdminService = { null },
                    roomServerService = { null },
                    passwordStore = { InMemoryNodePasswordStore() },
                    contactService = { contactService },
                    radioId = { radio },
                    discoveredNodeStore = { runtime.discoveredNodeStore },
                    errorText = { LOCALIZED_ERROR },
                    userLocation = { here },
                ),
            )

            vm.loadPath()

            val persisted = runtime.discoveredNodeStore.list(radio)
            assertEquals(1, persisted.size)
            assertEquals(heard.copy(id = persisted.single().id), vm.state.value.pathDiscovered.single())
            assertEquals(here, vm.state.value.pathUserLocation)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun floodRoutingInitializesFromContact() = runTest {
        assertTrue(viewModel(contact(floodRouted = true)).state.value.useFloodRouting)
        assertFalse(viewModel(contact(floodRouted = false)).state.value.useFloodRouting)
    }

    @Test
    fun cancelWhileIdleDoesNotLogIn() = runTest {
        val quiet = quietRepeaterSignIn(countPasswordStore = false)
        val vm = quiet.vm
        vm.setPassword("secret")
        vm.cancel()
        runCurrent()

        assertEquals(0, quiet.reads.radioReads)
        assertFalse(vm.state.value.isAuthenticating)
        assertEquals("secret", vm.state.value.password)
        assertNull(vm.state.value.errorMessage)
    }

    @Test
    fun closeRejectsLaterAuthentication() = runTest {
        val quiet = quietRepeaterSignIn(countPasswordStore = false)
        val vm = quiet.vm
        vm.setPassword("secret")

        vm.close()
        vm.authenticate {}
        runCurrent()

        assertEquals(0, quiet.reads.radioReads)
        assertFalse(vm.state.value.isAuthenticating)
    }

    @Test
    fun aRetriedAuthenticationKeepsItsSpinnerWhenTheOlderAttemptUnwinds() = runTest {
        val flood = contact(floodRouted = true)
        val parked = CompletableDeferred<LoginWireReply>()
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            radioId = radio,
            sessions = emptyList(),
            contacts = listOf(flood),
            linkConfigurator = {
                onSendLogin = { _, _, _ -> LoginWireReply.Deferred(parked) }
            },
        )
        try {
            val vm = floodTestViewModel(flood, harness.repeater, harness.passwords)
            vm.setPassword("pw")
            vm.authenticate {}
            awaitRust { harness.link.sendLoginCalls.size == 1 }

            vm.authenticate {}
            runCurrent()

            assertTrue(vm.state.value.isAuthenticating)
            vm.cancel()
            runCurrent()
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun cancelStopsAnInFlightAuthentication() = runTest {
        val flood = contact(floodRouted = true)
        val parked = CompletableDeferred<LoginWireReply>()
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            radioId = radio,
            sessions = emptyList(),
            contacts = listOf(flood),
            linkConfigurator = {
                onSendLogin = { _, _, _ -> LoginWireReply.Deferred(parked) }
            },
        )
        try {
            val vm = floodTestViewModel(flood, harness.repeater, harness.passwords)
            vm.setPassword("pw")
            vm.authenticate {}
            awaitRust { harness.link.sendLoginCalls.size == 1 }
            assertEquals(1, harness.link.sendLoginCalls.size)
            assertTrue(vm.state.value.isAuthenticating)

            vm.cancel()
            runCurrent()
            val sendsAtCancellation = harness.link.sendLoginCalls.size

            assertFalse(vm.state.value.isAuthenticating)
            assertFalse(vm.state.value.isRetryingViaFlood)
            assertNull(vm.state.value.errorMessage)
            testScheduler.advanceTimeBy(30_000)
            harness.advanceRustClock(30_000)
            repeat(DRAIN_STEPS) { testScheduler.runCurrent() }
            assertEquals(sendsAtCancellation, harness.link.sendLoginCalls.size)
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun aPasswordOverFifteenBytesIsRefusedWithoutASend() = runTest {
        val fire = scalar(0x1F525)
        val flood = contact(floodRouted = true)
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            radioId = radio,
            sessions = emptyList(),
            contacts = listOf(flood),
        )
        try {
            val vm = floodTestViewModel(flood, harness.repeater, harness.passwords)
            vm.setPassword(fire.repeat(4))
            vm.authenticate {}
            runCurrent()

            assertTrue(harness.link.sendLoginCalls.isEmpty())
            assertIs<NodeAuthError.Message>(vm.state.value.errorMessage)
            assertFalse(vm.state.value.isAuthenticating)
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun theRemotePasswordLimitCountsUtf8Bytes() {
        assertTrue(passwordFitsByteLimit("0123456789ABCDE"))
        assertFalse(passwordFitsByteLimit("0123456789ABCDEF"))
        assertFalse(passwordFitsByteLimit("é".repeat(15)))
    }

    @Test
    fun signInDraftEditsKeepRadioQuiet() = runTest {
        val quiet = quietRepeaterSignIn()
        val vm = quiet.vm
        vm.setUseFloodRouting(true)
        vm.setRememberPassword(false)
        vm.setPassword("harbor9")
        runCurrent()

        assertEquals(0, quiet.reads.radioReads)
        assertTrue(vm.state.value.useFloodRouting)
        assertFalse(vm.state.value.rememberPassword)
        assertEquals("harbor9", vm.state.value.password)
    }

    @Test
    fun loadSavedPasswordPopulatesField() = runTest {
        val store = InMemoryNodePasswordStore()
        val target = contact(floodRouted = true)
        store.storePassword(NodePasswordScope.REMOTE_ADMIN, target.publicKey, "hunter2")
        val vm = viewModel(target, passwordStore = store)
        vm.loadSavedPassword()
        assertEquals("hunter2", vm.state.value.password)
        assertTrue(vm.state.value.hasSavedPassword)
    }

    @Test
    fun loadSavedPasswordIsolatesRoomMemberAndRemoteAdminScopes() = runTest {
        val store = InMemoryNodePasswordStore()
        val target = contact(floodRouted = true)
        store.storePassword(NodePasswordScope.ROOM_MEMBER, target.publicKey, "room-guest")
        store.storePassword(NodePasswordScope.REMOTE_ADMIN, target.publicKey, "admin-secret")

        val repeaterVm = NodeAuthViewModel(
            scope = backgroundScope,
            contact = target,
            role = RemoteNodeRole.REPEATER,
            dependencies = NodeAuthViewModel.Dependencies(
                repeaterAdminService = { null },
                roomServerService = { null },
                passwordStore = { store },
                contactService = { null },
                radioId = { radio },
                errorText = { LOCALIZED_ERROR },
            ),
        )
        repeaterVm.loadSavedPassword()
        assertEquals("admin-secret", repeaterVm.state.value.password)

        val roomVm = NodeAuthViewModel(
            scope = backgroundScope,
            contact = target,
            role = RemoteNodeRole.ROOM_SERVER,
            dependencies = NodeAuthViewModel.Dependencies(
                repeaterAdminService = { null },
                roomServerService = { null },
                passwordStore = { store },
                contactService = { null },
                radioId = { radio },
                errorText = { LOCALIZED_ERROR },
            ),
        )
        roomVm.loadSavedPassword()
        assertEquals("room-guest", roomVm.state.value.password)
    }

    @Test
    fun setPasswordClearsExistingError() = runTest {
        val vm = viewModel(contact(floodRouted = true), radioId = null)
        vm.authenticate {}
        runCurrent()
        assertIs<NodeAuthError.Message>(vm.state.value.errorMessage)
        vm.setPassword("x")
        assertNull(vm.state.value.errorMessage)
    }

    @Test
    fun aConnectFailureShowsErrorOccurredFallback() = runTest {
        val vm = viewModel(contact(floodRouted = true), radioId = null)
        vm.authenticate {}
        runCurrent()
        val error = vm.state.value.errorMessage
        assertIs<NodeAuthError.Message>(error)
        assertEquals(LOCALIZED_ERROR, error.text)
    }

    @Test
    fun aConnectFailureUsesInjectedErrorText() = runTest {
        val vm = viewModel(
            contact(floodRouted = true),
            radioId = null,
            errorText = { "Kein Funk" },
        )
        vm.authenticate {}
        runCurrent()
        val error = vm.state.value.errorMessage
        assertIs<NodeAuthError.Message>(error)
        assertEquals("Kein Funk", error.text)
    }

    @Test
    fun passwordDeletePersistFaultStillCompletesLogin() = runTest {
        val flood = contact(floodRouted = true)
        val deleteAttempted = CompletableDeferred<Unit>()
        val passwordStore = object : NodePasswordStore {
            override suspend fun storePassword(scope: NodePasswordScope, publicKey: ByteArray, password: String) = Unit
            override suspend fun retrievePasswordOutcome(
                scope: NodePasswordScope,
                publicKey: ByteArray,
            ): NodePasswordLoadOutcome = NodePasswordLoadOutcome.Found("old-pw")
            override suspend fun deletePassword(scope: NodePasswordScope, publicKey: ByteArray) {
                deleteAttempted.complete(Unit)
                error("db locked")
            }
            override suspend fun hasPassword(scope: NodePasswordScope, publicKey: ByteArray): Boolean = true
        }
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            radioId = radio,
            sessions = emptyList(),
            contacts = listOf(flood),
            passwords = passwordStore,
        )
        try {
            val vm = NodeAuthViewModel(
                scope = this,
                contact = flood,
                role = RemoteNodeRole.REPEATER,
                dependencies = NodeAuthViewModel.Dependencies(
                    repeaterAdminService = { harness.repeater },
                    roomServerService = { null },
                    passwordStore = { passwordStore },
                    contactService = { null },
                    radioId = { radio },
                    errorText = { LOCALIZED_ERROR },
                ),
            )
            vm.loadSavedPassword()
            vm.setRememberPassword(false)
            vm.setPassword("pw")

            var succeeded: AuthenticatedRemoteNode? = null
            vm.authenticate { succeeded = it }
            awaitRust { succeeded != null && deleteAttempted.isCompleted }

            assertTrue(succeeded != null)
            assertTrue(deleteAttempted.isCompleted)
            assertNull(vm.state.value.errorMessage)
            assertFalse(vm.state.value.isAuthenticating)
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun aCancelledPasswordDeleteDoesNotSurfaceAnAuthError() = runTest {
        val flood = contact(floodRouted = true)
        val deleteAttempted = CompletableDeferred<Unit>()
        val passwordStore = object : NodePasswordStore {
            override suspend fun storePassword(scope: NodePasswordScope, publicKey: ByteArray, password: String) = Unit
            override suspend fun retrievePasswordOutcome(
                scope: NodePasswordScope,
                publicKey: ByteArray,
            ): NodePasswordLoadOutcome = NodePasswordLoadOutcome.Found("old-pw")
            override suspend fun deletePassword(scope: NodePasswordScope, publicKey: ByteArray) {
                deleteAttempted.complete(Unit)
                throw CancellationException("superseded")
            }
            override suspend fun hasPassword(scope: NodePasswordScope, publicKey: ByteArray): Boolean = true
        }
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            radioId = radio,
            sessions = emptyList(),
            contacts = listOf(flood),
            passwords = passwordStore,
        )
        try {
            val vm = NodeAuthViewModel(
                scope = this,
                contact = flood,
                role = RemoteNodeRole.REPEATER,
                dependencies = NodeAuthViewModel.Dependencies(
                    repeaterAdminService = { harness.repeater },
                    roomServerService = { null },
                    passwordStore = { passwordStore },
                    contactService = { null },
                    radioId = { radio },
                    errorText = { LOCALIZED_ERROR },
                ),
            )
            vm.loadSavedPassword()
            vm.setRememberPassword(false)
            vm.setPassword("pw")

            var succeeded: AuthenticatedRemoteNode? = null
            vm.authenticate { succeeded = it }
            awaitRust { !vm.state.value.isAuthenticating && deleteAttempted.isCompleted }

            assertTrue(succeeded != null)
            assertTrue(deleteAttempted.isCompleted)
            assertNull(vm.state.value.errorMessage)
            assertFalse(vm.state.value.isAuthenticating)
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun authenticateWhileDisconnectedSurfacesError() = runTest {
        val vm = viewModel(contact(floodRouted = true), radioId = null)
        vm.authenticate {}
        runCurrent()
        assertIs<NodeAuthError.Message>(vm.state.value.errorMessage)
        assertFalse(vm.state.value.isAuthenticating)
    }

    @Test
    fun authenticateWithOfflineRoomServiceAndLastRadioSurfacesError() = runTest {
        val vm = NodeAuthViewModel(
            scope = backgroundScope,
            contact = contact(floodRouted = true),
            role = RemoteNodeRole.ROOM_SERVER,
            dependencies = NodeAuthViewModel.Dependencies(
                repeaterAdminService = { null },
                roomServerService = { error("offline room service must not be used") },
                passwordStore = { InMemoryNodePasswordStore() },
                contactService = { null },
                radioId = { radio },
                isRadioConnected = { false },
                errorText = { LOCALIZED_ERROR },
            ),
        )
        vm.authenticate {}
        runCurrent()
        assertIs<NodeAuthError.Message>(vm.state.value.errorMessage)
        assertFalse(vm.state.value.isAuthenticating)
    }

    @Test
    fun directLoginTimeoutAutoRetriesViaFlood() = runTest {
        val nonFlood = contact(floodRouted = false)
        lateinit var linkRef: TestMeshLink
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            radioId = radio,
            sessions = emptyList(),
            contacts = listOf(nonFlood),
            remoteFloodFallbackEnabled = true,
            linkConfigurator = {
                linkRef = this
                onSendLogin = { _, _, _ ->
                    if (linkRef.resetPathPublicKeys.isEmpty()) {
                        LoginWireReply.NoReply(1_000u)
                    } else {
                        LoginWireReply.Success()
                    }
                }
            },
        )
        try {
            val vm = NodeAuthViewModel(
                scope = this,
                contact = nonFlood,
                role = RemoteNodeRole.REPEATER,
                dependencies = NodeAuthViewModel.Dependencies(
                    repeaterAdminService = { harness.repeater },
                    roomServerService = { null },
                    passwordStore = { harness.passwords },
                    contactService = { harness.container.contactService },
                    radioId = { radio },
                    errorText = { LOCALIZED_ERROR },
                ),
            )
            harness.passwords.storePassword(NodePasswordScope.REMOTE_ADMIN, nonFlood.publicKey, "pw")
            vm.loadSavedPassword()

            var succeeded: AuthenticatedRemoteNode? = null
            vm.authenticate { succeeded = it }
            awaitRust { harness.link.sendLoginCalls.size == 1 }
            expireRustTimeouts(harness, maxSteps = 10) { succeeded != null && !vm.state.value.isAuthenticating }

            assertEquals(1, harness.link.resetPathPublicKeys.size)
            assertTrue(harness.link.sendLoginCalls.size >= 2)
            assertFalse(vm.state.value.useFloodRouting)
            assertEquals(
                CONTACT_FLOOD_PATH_SENTINEL,
                harness.container.contactStore.fetchContact(radio, nonFlood.publicKey)?.outPathLength,
            )
            assertTrue(succeeded != null)
            assertFalse(vm.state.value.isAuthenticating)
            assertFalse(vm.state.value.isRetryingViaFlood)
            assertNull(vm.state.value.errorMessage)
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun floodLoginTimeoutIsTerminalWithoutRetry() = runTest {
        val flood = contact(floodRouted = true)
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            radioId = radio,
            sessions = emptyList(),
            contacts = listOf(flood),
            remoteFloodFallbackEnabled = true,
            linkConfigurator = { loginTimeout = true },
        )
        try {
            val vm = floodTestViewModel(flood, harness.repeater, harness.passwords)
            vm.setPassword("pw")
            vm.authenticate {}
            awaitRust { harness.link.sendLoginCalls.size == 1 }
            expireRustTimeouts(harness) { !vm.state.value.isAuthenticating }

            assertIs<NodeAuthError.Timeout>(vm.state.value.errorMessage)
            assertFalse(vm.state.value.isAuthenticating)
            assertFalse(vm.state.value.isRetryingViaFlood)
            assertTrue(harness.link.resetPathPublicKeys.isEmpty())
            assertTrue(harness.link.sendLoginCalls.isNotEmpty())
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun directThenFloodTimeoutSurfacesTimeoutAfterFloodFallback() = runTest {
        val nonFlood = contact(floodRouted = false)
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            radioId = radio,
            sessions = emptyList(),
            contacts = listOf(nonFlood),
            remoteFloodFallbackEnabled = true,
            linkConfigurator = { loginTimeout = true },
        )
        try {
            val vm = floodTestViewModel(nonFlood, harness.repeater, harness.passwords)
            harness.passwords.storePassword(NodePasswordScope.REMOTE_ADMIN, nonFlood.publicKey, "pw")
            vm.loadSavedPassword()
            vm.authenticate {}
            awaitRust { harness.link.sendLoginCalls.size == 1 }
            expireRustTimeouts(harness, maxSteps = 10) { !vm.state.value.isAuthenticating }

            assertIs<NodeAuthError.Timeout>(vm.state.value.errorMessage)
            assertFalse(vm.state.value.isAuthenticating)
            assertFalse(vm.state.value.isRetryingViaFlood)
            assertEquals(1, harness.link.resetPathPublicKeys.size)
            assertTrue(harness.link.sendLoginCalls.size >= 2)
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun explicitPasswordDirectLoginTimeoutFailsFastWithoutFloodRetry() = runTest {
        val nonFlood = contact(floodRouted = false)
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            radioId = radio,
            sessions = emptyList(),
            contacts = listOf(nonFlood),
            remoteFloodFallbackEnabled = true,
            linkConfigurator = { loginTimeout = true },
        )
        try {
            val vm = floodTestViewModel(nonFlood, harness.repeater, harness.passwords)
            vm.setPassword("wrong-pw")
            vm.authenticate {}
            awaitRust { harness.link.sendLoginCalls.size == 1 }
            expireRustTimeouts(harness, maxSteps = 10) { !vm.state.value.isAuthenticating }

            assertIs<NodeAuthError.Timeout>(vm.state.value.errorMessage)
            assertFalse(vm.state.value.isAuthenticating)
            assertFalse(vm.state.value.isRetryingViaFlood)
            assertTrue(harness.link.sendLoginCalls.size >= 2)
            assertTrue(harness.link.resetPathPublicKeys.isNotEmpty())
            assertEquals(
                nonFlood.outPathLength,
                harness.container.contactStore.fetchContact(radio, nonFlood.publicKey)?.outPathLength,
            )
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun directLoginTimeoutStaysOnTheRouteWhenPathFallbackIsOff() = runTest {
        val nonFlood = contact(floodRouted = false)
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            radioId = radio,
            sessions = emptyList(),
            contacts = listOf(nonFlood),
            remoteFloodFallbackEnabled = false,
            linkConfigurator = { loginTimeout = true },
        )
        try {
            val vm = NodeAuthViewModel(
                scope = this,
                contact = nonFlood,
                role = RemoteNodeRole.REPEATER,
                dependencies = NodeAuthViewModel.Dependencies(
                    repeaterAdminService = { harness.repeater },
                    roomServerService = { null },
                    passwordStore = { harness.passwords },
                    contactService = { harness.container.contactService },
                    radioId = { radio },
                    errorText = { LOCALIZED_ERROR },
                    pathFallbackEnabled = { false },
                ),
            )
            harness.passwords.storePassword(NodePasswordScope.REMOTE_ADMIN, nonFlood.publicKey, "pw")
            vm.loadSavedPassword()
            vm.authenticate {}
            awaitRust { harness.link.sendLoginCalls.size == 1 }
            expireRustTimeouts(harness) { !vm.state.value.isAuthenticating }

            assertIs<NodeAuthError.Timeout>(vm.state.value.errorMessage)
            assertTrue(harness.link.resetPathPublicKeys.isEmpty())
            assertFalse(vm.state.value.useFloodRouting)
            assertFalse(vm.state.value.isAuthenticating)
            assertTrue(harness.link.sendLoginCalls.isNotEmpty())
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun aLoginFailureUsesTheLatestLocalizedCopy() = runTest {
        val flood = contact(floodRouted = true)
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            radioId = radio,
            sessions = emptyList(),
            contacts = listOf(flood),
            linkConfigurator = {
                onSendLogin = { _, _, _ -> LoginWireReply.Fail() }
            },
        )
        try {
            var message = "first language"
            val vm = NodeAuthViewModel(
                scope = this,
                contact = flood,
                role = RemoteNodeRole.REPEATER,
                dependencies = NodeAuthViewModel.Dependencies(
                    repeaterAdminService = { harness.repeater },
                    roomServerService = { null },
                    passwordStore = { harness.passwords },
                    contactService = { null },
                    radioId = { radio },
                    errorText = { message },
                ),
            )
            message = "second language"
            var succeeded: AuthenticatedRemoteNode? = null
            vm.authenticate { succeeded = it }
            awaitRust { !vm.state.value.isAuthenticating }

            assertEquals(NodeAuthError.Message("second language"), vm.state.value.errorMessage)
            assertFalse(vm.state.value.isAuthenticating)
            assertNull(succeeded)
            assertEquals(1, harness.link.sendLoginCalls.size)
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun failedFloodToggleLoginPreservesStoredDirectRoute() = runTest {
        val direct = contact(floodRouted = false)
        val harness = RemoteAdminTestHarness.create(
            scope = backgroundScope,
            radioId = radio,
            sessions = emptyList(),
            contacts = listOf(direct),
            remoteFloodFallbackEnabled = true,
            linkConfigurator = {
                onSendLogin = { _, _, _ -> LoginWireReply.Fail() }
            },
        )
        try {
            val vm = NodeAuthViewModel(
                scope = this,
                contact = direct,
                role = RemoteNodeRole.REPEATER,
                dependencies = NodeAuthViewModel.Dependencies(
                    repeaterAdminService = { harness.repeater },
                    roomServerService = { null },
                    passwordStore = { harness.passwords },
                    contactService = { harness.container.contactService },
                    radioId = { radio },
                    errorText = { LOCALIZED_ERROR },
                ),
            )
            vm.setPassword("wrong-pw")
            vm.setUseFloodRouting(true)
            var succeeded: AuthenticatedRemoteNode? = null
            vm.authenticate { succeeded = it }
            awaitRust { !vm.state.value.isAuthenticating && harness.link.sendLoginCalls.size == 1 }

            assertNull(succeeded)
            assertIs<NodeAuthError.Message>(vm.state.value.errorMessage)
            assertEquals(1, harness.link.resetPathPublicKeys.size)
            val persisted = harness.container.contactStore.fetchContact(radio, direct.publicKey)
            assertEquals(direct.outPathLength, persisted?.outPathLength)
            assertTrue(direct.outPath.contentEquals(persisted?.outPath))
        } finally {
            harness.closeAsync()
        }
    }

    @Test
    fun nodeAuthStateToStringRedactsPassword() {
        val secretPassword = "top-secret-repeater-pw"
        val state = NodeAuthState(password = secretPassword)

        val rendered = state.toString()
        assertTrue(rendered.contains("password=<redacted>"))
        assertFalse(rendered.contains(secretPassword))
    }
}

private fun scalar(codePoint: Int): String {
    val value = codePoint - 0x10000
    val high = ((value shr 10) + 0xD800).toChar()
    val low = ((value and 0x3FF) + 0xDC00).toChar()
    return "$high$low"
}

private class QuietRepeaterSignIn(val vm: NodeAuthViewModel, val reads: QuietRepeaterSignInReads)

private class QuietRepeaterSignInReads {
    var radioReads = 0
}

private const val LOCALIZED_ERROR = "Localized error"
