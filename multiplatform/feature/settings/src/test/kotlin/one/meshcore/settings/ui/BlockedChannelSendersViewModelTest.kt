package one.meshcore.settings.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.BlockedChannelSenderDto
import one.meshcore.connection.AbsentLinkSwitch
import one.meshcore.connection.ActiveLinkSwitch
import one.meshcore.connection.ConnectionSettingsSnapshot
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.TransportType
import one.meshcore.contact.BlockedChannelSenderService
import one.meshcore.contact.BlockedChannelSenderStore
import one.meshcore.contact.ChannelMessageDeleting
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.contact.ContactSyncCoordinator
import one.meshcore.contact.VContactIdentity
import one.meshcore.contact.removeLocalContact
import one.meshcore.core.resources.R
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustBlockedChannelSenderStore
import one.meshcore.settings.DeviceSettingsSnapshots
import one.meshcore.settings.KeyGenerationService
import one.meshcore.settings.RadioWifiViewModel
import one.meshcore.settings.SettingsHubSnapshot
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.uitesting.di.TestMetroHost
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class BlockedChannelSendersViewModelTest {
    @Test
    fun loadRemoteCLIContactsExcludesVirtualLocalCliAndKeepsNormalChat() = runBlocking {
        val runtime = TestRustRuntime("mc1-remote-cli-filter-")
        try {
            val selfKey = ByteArray(32) { 0x77 }
            val vKey = requireNotNull(VContactIdentity.publicKey(selfKey))
            val virtualCli = testContactDto(
                id = Uuid.normalized("C0000000-0000-0000-0000-0000000000A1"),
                radioID = TEST_RADIO,
                publicKey = vKey,
                name = "Local CLI",
                isVirtualLocalCli = true,
            )
            val normal = testContactDto(
                id = Uuid.normalized("C0000000-0000-0000-0000-0000000000A2"),
                radioID = TEST_RADIO,
                publicKey = ByteArray(32) { 0xA2.toByte() },
                name = "Alice",
            )
            val blocked = testContactDto(
                id = Uuid.normalized("C0000000-0000-0000-0000-0000000000A3"),
                radioID = TEST_RADIO,
                publicKey = ByteArray(32) { 0xA3.toByte() },
                name = "Blocked",
                isBlocked = true,
            )
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = TEST_RADIO, publicKey = selfKey)),
                contacts = listOf(virtualCli, normal, blocked),
            )
            val service = ContactService(runtime.contactStore, now = { 0L }, engine = runtime.host)

            assertTrue(checkNotNull(runtime.contactStore.fetchContact(virtualCli.id)).isVirtualLocalCli)
            assertFalse(checkNotNull(runtime.contactStore.fetchContact(normal.id)).isVirtualLocalCli)
            val eligible = loadRemoteCLIContacts(service, TEST_RADIO)

            assertEquals(listOf(normal.id), eligible.map { it.id })
        } finally {
            runtime.close()
        }
    }

    @Test
    fun loadShowsBlockedSendersNewestFirst() = runBlocking {
        Fixture().use { f ->
            f.service.blockSender(TEST_RADIO, "Older")
            f.clock = 200L
            f.service.blockSender(TEST_RADIO, "Newer")
            val viewModel = f.viewModel()

            viewModel.load()

            val state = viewModel.state.value
            assertTrue(state.hasLoadedOnce)
            assertFalse(state.isLoading)
            assertEquals(listOf("Newer", "Older"), state.senders.map { it.name })
        }
    }

    @Test
    fun loadPersistFaultClearsSpinnerAndShowsEmpty() = runBlocking {
        Fixture(listThrows = true).use { f ->
            val viewModel = f.viewModel()

            viewModel.load()

            val state = viewModel.state.value
            assertTrue(state.hasLoadedOnce)
            assertFalse(state.isLoading)
            assertTrue(state.senders.isEmpty())
        }
    }

    @Test
    fun aCancelledLoadPropagatesWithoutClearingTheSpinner() = runBlocking {
        Fixture().use { f ->
            val cancelled = CancellationException("superseded")
            f.store.listFailure = cancelled
            val viewModel = f.viewModel()

            val thrown = assertFailsWith<CancellationException> { viewModel.load() }
            assertSame(cancelled, thrown)

            val state = viewModel.state.value
            assertFalse(state.hasLoadedOnce)
            assertTrue(state.isLoading)
            assertTrue(state.senders.isEmpty())
        }
    }

    @Test
    fun loadWhenDisconnectedShowsEmptyNotSpinner() = runBlocking {
        val viewModel = BlockedChannelSendersViewModel(
            serviceProvider = { null },
            radioIdProvider = { null },
        )

        viewModel.load()

        val state = viewModel.state.value
        assertTrue(state.hasLoadedOnce)
        assertFalse(state.isLoading)
        assertTrue(state.senders.isEmpty())
    }

    @Test
    fun unblockWithoutRadioKeepsSenderBlocked() = runBlocking {
        Fixture().use { f ->
            f.service.blockSender(TEST_RADIO, "Spammer")
            val viewModel = BlockedChannelSendersViewModel(serviceProvider = { f.service }, radioIdProvider = { null })
            viewModel.unblock("Spammer")
            assertEquals(listOf("Spammer"), f.service.blockedSenders(TEST_RADIO).map { it.name })
        }
    }

    @Test
    fun unblockRemovesTheRow() = runBlocking {
        Fixture().use { f ->
            f.service.blockSender(TEST_RADIO, "Spammer")
            val viewModel = f.viewModel()
            viewModel.load()

            viewModel.unblock("Spammer")

            assertTrue(viewModel.state.value.senders.isEmpty())
            assertTrue(f.service.blockedSenders(TEST_RADIO).isEmpty())
        }
    }

    @Test
    fun unblockPersistFaultKeepsTheScreenUsable() = runBlocking {
        Fixture().use { f ->
            f.service.blockSender(TEST_RADIO, "Spammer")
            f.store.deleteThrows = true
            val viewModel = f.viewModel()
            viewModel.load()

            viewModel.unblock("Spammer")

            val state = viewModel.state.value
            assertTrue(state.hasLoadedOnce)
            assertFalse(state.isLoading)
            assertEquals(listOf("Spammer"), state.senders.map { it.name })
        }
    }

    @Test
    fun aCancelledUnblockPropagatesWithoutReloading() = runBlocking {
        Fixture().use { f ->
            f.service.blockSender(TEST_RADIO, "Spammer")
            val viewModel = f.viewModel()
            viewModel.load()
            val cancelled = CancellationException("superseded")
            f.store.deleteFailure = cancelled
            f.store.listFailure = BlockedSenderProbeError()

            val thrown = assertFailsWith<CancellationException> { viewModel.unblock("Spammer") }
            assertSame(cancelled, thrown)

            assertEquals(listOf("Spammer"), viewModel.state.value.senders.map { it.name })
            f.store.listFailure = null
            assertEquals(listOf("Spammer"), f.service.blockedSenders(TEST_RADIO).map { it.name })
        }
    }

    private class Fixture(listThrows: Boolean = false) : AutoCloseable {
        private val runtime = TestRustRuntime(
            prefix = "mc1-blocked-senders-",
            initialDevices = listOf(testDeviceDto(radioID = TEST_RADIO)),
        )
        val store = ControllableBlockedChannelSenderStore(
            inner = RustBlockedChannelSenderStore(runtime.hostProvider),
            listThrows = listThrows,
        )
        var clock = 100L

        val service = BlockedChannelSenderService(
            store = store,
            channelMessageDeleter = ChannelMessageDeleting { _, _ -> },
            syncCoordinator = object : ContactSyncCoordinator {
                override suspend fun notifyContactsChanged() = Unit
                override suspend fun notifyConversationsChanged() = Unit
            },
            now = { clock },
            newId = { Uuid.random() },
        )

        fun viewModel() = BlockedChannelSendersViewModel(
            serviceProvider = { service },
            radioIdProvider = { TEST_RADIO },
        )

        override fun close() = runtime.close()
    }
}

private class ControllableBlockedChannelSenderStore(
    private val inner: BlockedChannelSenderStore,
    var listThrows: Boolean = false,
    var deleteThrows: Boolean = false,
    var listFailure: Throwable? = null,
    var deleteFailure: Throwable? = null,
) : BlockedChannelSenderStore {
    override suspend fun save(sender: BlockedChannelSenderDto) = inner.save(sender)

    override suspend fun delete(radioID: Uuid, name: String) {
        deleteFailure?.let { throw it }
        if (deleteThrows) error("db locked")
        inner.delete(radioID, name)
    }

    override suspend fun list(radioID: Uuid): List<BlockedChannelSenderDto> {
        listFailure?.let { throw it }
        if (listThrows) error("db locked")
        return inner.list(radioID)
    }
}

private class BlockedSenderProbeError : Error("probe")

private val TEST_RADIO: Uuid = Uuid.normalized("A0000000-0000-0000-0000-000000000001")

@OptIn(ExperimentalCoroutinesApi::class)
class BlockedContactsViewModelTest {
    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun viewModelLoadsBlockedContactsForTheLiveRadio() = runBlocking {
        TestRustRuntime("mc1-blocked-contacts-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = TEST_RADIO)),
                contacts = listOf(
                    testContactDto(
                        id = Uuid.random(),
                        radioID = TEST_RADIO,
                        publicKey = ByteArray(32) { 0x10 },
                        name = "Blocked",
                        isBlocked = true,
                    ),
                ),
            )
            val service = ContactService(store = runtime.contactStore, now = { 0L }, engine = runtime.host)
            val viewModel = BlockedContactsViewModel(
                contactServiceProvider = { service },
                radioIdProvider = { TEST_RADIO },
            )

            viewModel.load()

            val state = viewModel.state.value
            assertTrue(state.hasLoadedOnce)
            assertEquals(listOf("Blocked"), state.contacts.map { it.name })
        }
    }

    @Test
    fun viewModelLoadMarksTheListLoadedWhenDisconnected() = runBlocking {
        val viewModel = BlockedContactsViewModel(
            contactServiceProvider = { null },
            radioIdProvider = { null },
        )

        viewModel.load()

        val state = viewModel.state.value
        assertTrue(state.hasLoadedOnce)
        assertTrue(state.contacts.isEmpty())
        assertFalse(state.isLoading)
    }

    @Test
    fun bindServiceEventsReloadsWhenDeviceDeletesABlockedContact() = runBlocking {
        TestRustRuntime("mc1-blocked-reload-").use { runtime ->
            val key = ByteArray(32) { 0x11 }
            val contactId = Uuid.random()
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = TEST_RADIO)),
                contacts = listOf(
                    testContactDto(
                        id = contactId,
                        radioID = TEST_RADIO,
                        publicKey = key,
                        name = "Zed",
                        isBlocked = true,
                    ),
                ),
            )
            val service = ContactService(store = runtime.contactStore, now = { 0L }, engine = runtime.host)
            val viewModel = BlockedContactsViewModel(
                contactServiceProvider = { service },
                radioIdProvider = { TEST_RADIO },
            )
            viewModel.load()
            assertEquals(listOf("Zed"), viewModel.state.value.contacts.map { it.name })

            viewModel.bindServiceEvents()
            service.removeLocalContact(contactId, key)

            withTimeout(5_000L) {
                viewModel.state.first { it.contacts.isEmpty() }
            }
            assertTrue(viewModel.state.value.contacts.isEmpty())
        }
    }

    @Test
    fun closeStopsServiceEventReloads() = runBlocking {
        TestRustRuntime("mc1-blocked-close-").use { runtime ->
            val key = ByteArray(32) { 0x11 }
            val contactId = Uuid.random()
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = TEST_RADIO)),
                contacts = listOf(
                    testContactDto(
                        id = contactId,
                        radioID = TEST_RADIO,
                        publicKey = key,
                        name = "Zed",
                        isBlocked = true,
                    ),
                ),
            )
            val service = ContactService(store = runtime.contactStore, now = { 0L }, engine = runtime.host)
            val viewModel = BlockedContactsViewModel(
                contactServiceProvider = { service },
                radioIdProvider = { TEST_RADIO },
            )
            viewModel.load()
            viewModel.bindServiceEvents()

            viewModel.close()
            service.removeLocalContact(contactId, key)

            assertEquals(listOf("Zed"), viewModel.state.value.contacts.map { it.name })
        }
    }

    @Test
    fun aLoadFailurePublishesErrorAndStopsLoading() = runBlocking {
        TestRustRuntime("mc1-blocked-fail-").use { runtime ->
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchBlockedContacts(radioID: Uuid) = error("radio down")
            }
            val viewModel = blockedContactsViewModel(runtime, store)

            viewModel.load()

            assertNotNull(viewModel.state.value.error)
            assertFalse(viewModel.state.value.isLoading)

            viewModel.clearError()

            assertNull(viewModel.state.value.error)
        }
    }

    @Test
    fun aCancelledLoadPropagatesWithoutAnError() = runBlocking {
        TestRustRuntime("mc1-blocked-cancel-").use { runtime ->
            val cancelled = CancellationException("superseded")
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchBlockedContacts(radioID: Uuid) = throw cancelled
            }
            val viewModel = blockedContactsViewModel(runtime, store)

            val thrown = assertFailsWith<CancellationException> { viewModel.load() }
            assertSame(cancelled, thrown)

            val state = viewModel.state.value
            assertTrue(state.isLoading)
            assertFalse(state.hasLoadedOnce)
            assertNull(state.error)
        }
    }

    @Test
    fun loadsBlockedContactsOfflineThroughContactStoreWithoutContactService() = runBlocking {
        TestRustRuntime("mc1-blocked-offline-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = TEST_RADIO)),
                contacts = listOf(
                    testContactDto(
                        id = Uuid.random(),
                        radioID = TEST_RADIO,
                        publicKey = ByteArray(32) { 0x63 },
                        name = "OfflineBlocked",
                        isBlocked = true,
                    ),
                ),
            )
            val viewModel = BlockedContactsViewModel(
                contactServiceProvider = { null },
                radioIdProvider = { TEST_RADIO },
                contactStoreProvider = { runtime.contactStore },
            )

            viewModel.load()

            assertEquals(listOf("OfflineBlocked"), viewModel.state.value.contacts.map { it.name })
        }
    }

    private fun blockedContactsViewModel(runtime: TestRustRuntime, store: ContactStore) = BlockedContactsViewModel(
        contactServiceProvider = { ContactService(store = store, now = { 0L }, engine = runtime.host) },
        radioIdProvider = { TEST_RADIO },
    )
}

@Composable
internal fun ConnectionLinkTestHost(
    snapshot: ConnectionSettingsSnapshot? = null,
    onSwitchLink: (suspend (TransportType) -> Unit)? = null,
    activeSwitch: StateFlow<ActiveLinkSwitch?>? = null,
    settingsState: StateFlow<SettingsHubSnapshot>? = null,
    deviceSnapshots: StateFlow<DeviceSettingsSnapshots>? = null,
    knownRegionsUpdates: StateFlow<List<String>>? = null,
    content: @Composable (SettingsHubScreenViewModel) -> Unit,
) {
    val hubViewModel = remember(onSwitchLink, activeSwitch) {
        SettingsHubScreenViewModel(
            connectionState = MutableStateFlow(RadioConnectionState.Ready("test")),
            localNodeName = MutableStateFlow("Radio"),
        )
    }
    val connectionSnapshots = remember(snapshot, deviceSnapshots) {
        deviceSnapshots ?: MutableStateFlow(DeviceSettingsSnapshots(connection = snapshot))
    }
    val connectionViewModel = remember(connectionSnapshots, onSwitchLink, activeSwitch) {
        ConnectionSettingsViewModel(
            connectionState = MutableStateFlow(RadioConnectionState.Ready("test")),
            deviceSnapshots = connectionSnapshots,
            beginConnectionLinkSwitch = onSwitchLink,
            activeLinkSwitch = activeSwitch ?: AbsentLinkSwitch,
            setBlePin = {},
            updateWifiEndpoint = { _, _ -> },
        )
    }
    val advancedViewModel = remember(settingsState, knownRegionsUpdates) {
        AdvancedSettingsViewModel(
            connectionState = MutableStateFlow(RadioConnectionState.Ready("test")),
            initialSettingsState = settingsState?.value ?: one.meshcore.settings.SettingsHubSnapshot(),
            settingsStateUpdates = settingsState ?: MutableStateFlow(one.meshcore.settings.SettingsHubSnapshot()),
            knownRegionsUpdates = knownRegionsUpdates,
        )
    }
    val radioWifiViewModel = remember(snapshot) {
        RadioWifiViewModel(
            dependencies = RadioWifiViewModel.Dependencies(
                settingsService = { null },
                radioId = { null },
                connectionState = { RadioConnectionState.Ready("test") },
                transport = { snapshot?.transportType },
                errorText = { "" },
            ),
        )
    }
    TestMetroHost(
        viewModelProviders = mapOf(
            ConnectionSettingsViewModel::class to { connectionViewModel },
            AdvancedSettingsViewModel::class to { advancedViewModel },
            RadioWifiViewModel::class to { radioWifiViewModel },
        ),
    ) {
        content(hubViewModel)
    }
}

private val VALID_EXPANDED_KEY_HEX = "f8" + "11".repeat(30) + "40" + "22".repeat(32)

class DeviceInfoImportKeyTest {
    @Test
    fun validKeyProducesConfirmStepNotImmediateImport() {
        val step = importKeyStep(VALID_EXPANDED_KEY_HEX)
        val confirm = assertIs<ImportKeyStep.Confirm>(step)
        assertEquals(64, confirm.key.size)
        assertEquals(0xF8.toByte(), confirm.key[0])
        assertEquals(0x40.toByte(), confirm.key[31])
    }

    @Test
    fun leading0xAndWhitespaceStillConfirm() {
        assertTrue(importKeyStep("  0x$VALID_EXPANDED_KEY_HEX  ") is ImportKeyStep.Confirm)
    }

    @Test
    fun shortOrNonHexInputIsInvalidHex() {
        assertEquals(ImportKeyStep.InvalidHex, importKeyStep(""))
        assertEquals(ImportKeyStep.InvalidHex, importKeyStep("aabb"))
        assertEquals(ImportKeyStep.InvalidHex, importKeyStep("11".repeat(32)))
    }

    @Test
    fun unclampedScalarIsInvalidKey() {
        assertEquals(ImportKeyStep.InvalidKey, importKeyStep("07" + VALID_EXPANDED_KEY_HEX.drop(2)))
    }

    @Test
    fun identityWriteErrorMapsFirmwareDisabledAndDeviceReject() {
        assertEquals(
            FEATURE,
            identityWriteErrorMessage(
                MeshBridgeException(BridgeErrorCode.FEATURE_DISABLED, "no import"),
                featureDisabled = FEATURE,
                deviceRejected = REJECTED,
                sessionText = { SESSION },
            ),
        )
        assertEquals(
            REJECTED,
            identityWriteErrorMessage(
                MeshBridgeException(BridgeErrorCode.DEVICE_ERROR, "nak"),
                featureDisabled = FEATURE,
                deviceRejected = REJECTED,
                sessionText = { SESSION },
            ),
        )
    }

    @Test
    fun identityWriteUsesSettingsCopyInsteadOfJniEnglish() {
        val timeout = MeshBridgeException(BridgeErrorCode.TIMEOUT, "radio mute")
        assertEquals(R.string.localizable_error_mesh_core_timeout, timeout.settingsMessageResource())
        assertEquals("TIMEOUT: radio mute", timeout.message)
        assertEquals(
            SESSION,
            identityWriteErrorMessage(
                timeout,
                featureDisabled = FEATURE,
                deviceRejected = REJECTED,
                sessionText = { SESSION },
            ),
        )
        assertEquals(
            SESSION,
            identityWriteErrorMessage(
                RuntimeException("boom"),
                featureDisabled = FEATURE,
                deviceRejected = REJECTED,
                sessionText = { SESSION },
            ),
        )
    }

    @Test
    fun unexpectedKeyGenerationUsesRandomFailedNotDeviceRejected() {
        assertEquals(
            MAX,
            keyGenerationFailureDialogMessage(
                KeyGenerationService.Error.MaxAttemptsExceeded,
                maxAttempts = MAX,
                randomFailed = RANDOM,
            ),
        )
        assertEquals(
            null,
            keyGenerationFailureDialogMessage(
                KeyGenerationService.Error.ReservedPrefix,
                maxAttempts = MAX,
                randomFailed = RANDOM,
            ),
        )
        assertEquals(
            RANDOM,
            keyGenerationFailureDialogMessage(
                RuntimeException("boom"),
                maxAttempts = MAX,
                randomFailed = RANDOM,
            ),
        )
    }

    private companion object {
        const val FEATURE = "import not supported"
        const val REJECTED = "device rejected"
        const val SESSION = "Request timed out."
        const val MAX = "could not generate"
        const val RANDOM = "secure random failed"
    }
}
