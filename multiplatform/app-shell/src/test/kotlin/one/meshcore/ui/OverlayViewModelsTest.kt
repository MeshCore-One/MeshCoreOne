package one.meshcore.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import one.meshcore.app.AppSessionCoordinator
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.ConnectionIntentStore
import one.meshcore.connection.ConnectionUiState
import one.meshcore.connection.MutableActiveSessionProvider
import one.meshcore.connection.meshLinkFactory
import one.meshcore.contact.ContactServiceError
import one.meshcore.contact.ui.resolveContactServiceErrorText
import one.meshcore.di.AppLoggers
import one.meshcore.model.ContactType
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.Uuid
import one.meshcore.navigation.NavigationCoordinator
import one.meshcore.onboarding.OnboardingStateStore
import one.meshcore.pathedit.PathManagementViewModel
import one.meshcore.pathedit.RecentHopsStore
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.ui.NodeAuthError
import one.meshcore.remotenode.ui.resolveNodeAuthErrorText
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustRoomReadStore
import one.meshcore.settings.ActivePartitionTracker
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testRoomSessionDto
import one.meshcore.uitesting.InertBleScanController
import one.meshcore.uitesting.InertConnectionActions
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OverlayViewModelsTest {
    private val testDispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun pathManagementAndNodeAuthOverlayViewModelsFormatLocalizedErrorsViaAppContextWithoutComposeLambdas() =
        runTest(testDispatcher) {
            val appContext = ApplicationProvider.getApplicationContext<Context>()
            val scope = CoroutineScope(SupervisorJob() + testDispatcher)
            val runtime = TestRustRuntime("overlay-view-models-")
            try {
                val prefs = InMemoryPreferencesStore()
                val activeSession = MutableActiveSessionProvider()
                val activeDeviceSettings = one.meshcore.settings.ActiveDeviceSettings(
                    scope = scope,
                    deviceStore = runtime.deviceStore,
                    activeSession = activeSession,
                    preferences = prefs,
                )
                val radioId = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
                val tracker = ActivePartitionTracker(
                    rustHostProvider = runtime.hostProvider,
                    scope = scope,
                    preferences = prefs,
                    liveRadioId = { radioId },
                )
                val contactStore = runtime.contactStore
                val discoveredNodes = runtime.discoveredNodeStore
                val appLoggers = AppLoggers(scope)
                val contact = testContactDto(
                    id = Uuid.normalized("B0000000-0000-0000-0000-000000000002"),
                    radioID = radioId,
                    publicKey = ByteArray(32) { 0x11 },
                    name = "Relay",
                    typeRawValue = ContactType.REPEATER.raw,
                )

                val pathModel = PathManagementViewModel(
                    contactId = contact.id.value,
                    appContext = appContext,
                    activeSession = activeSession,
                    activePartition = tracker,
                    contactStore = contactStore,
                    activeDeviceSettings = activeDeviceSettings,
                    discoveredNodeStore = discoveredNodes,
                    recentHopsStore = RecentHopsStore(prefs),
                    appLoggers = appLoggers,
                )

                assertEquals(
                    resolveContactServiceErrorText(appContext, ContactServiceError.NotConnected()),
                    pathModel.dependencies.errorText?.invoke(ContactServiceError.NotConnected()),
                )

                val radioTransport = AndroidRadioTransport(
                    scope = scope,
                    links = meshLinkFactory(ble = { _ -> error("unused") }),
                    nowEpochSeconds = { 1_000.0 },
                    rustHostProvider = runtime.hostProvider,
                    rustBridgeProvider = runtime.bridgeProvider,
                )
                val appSessionCoordinator = AppSessionCoordinator(
                    radioTransport = radioTransport,
                    intentStore = ConnectionIntentStore(prefs),
                    prefs = prefs,
                    scope = scope,
                    connectionUi = ConnectionUiState(scope),
                    navigation = NavigationCoordinator(scope),
                    deviceStore = runtime.deviceStore,
                    contactStore = runtime.contactStore,
                )

                val rootVm = AppRootViewModel(
                    appContext = appContext,
                    coordinator = NavigationCoordinator(scope),
                    onboarding = OnboardingStateStore(prefs),
                    preferences = prefs,
                    bleScan = InertBleScanController(),
                    actions = appSessionCoordinator,
                    activeSession = activeSession,
                    activePartition = tracker,
                    contactStore = contactStore,
                    roomReadStore = RustRoomReadStore(runtime.hostProvider),
                    nodePasswordStore = InMemoryNodePasswordStore(),
                    discoveredNodeStore = discoveredNodes,
                    locationService = null,
                    activeDeviceSettings = activeDeviceSettings,
                )
                val authModel = rootVm.authViewModelFor(contact, RemoteNodeRole.REPEATER)
                assertSame(authModel, rootVm.authViewModelFor(contact, RemoteNodeRole.REPEATER))
                authModel.authenticate {}
                advanceUntilIdle()
                assertEquals(
                    NodeAuthError.Message(resolveNodeAuthErrorText(appContext, RemoteNodeError.NotConnected)),
                    authModel.state.value.errorMessage,
                )
                pathModel.close()
                authModel.close()
            } finally {
                scope.cancel()
                advanceUntilIdle()
                runtime.close()
            }
        }

    @Test
    fun overlayUuidLookupsEnforceActiveRadioIdPartition() = runTest(testDispatcher) {
        val scope = CoroutineScope(SupervisorJob() + testDispatcher)
        val runtime = TestRustRuntime("overlay-radio-partition-")
        try {
            val prefs = InMemoryPreferencesStore()
            val activeRadioId = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
            val foreignRadioId = Uuid.normalized("A0000000-0000-0000-0000-000000000002")
            val activeContact = testContactDto(
                id = Uuid.normalized("B0000000-0000-0000-0000-000000000010"),
                radioID = activeRadioId,
                publicKey = ByteArray(32) { 0x11 },
                name = "Active Relay",
                typeRawValue = ContactType.REPEATER.raw,
            )
            val foreignContact = testContactDto(
                id = Uuid.normalized("B0000000-0000-0000-0000-000000000020"),
                radioID = foreignRadioId,
                publicKey = ByteArray(32) { 0x22 },
                name = "Foreign Relay",
                typeRawValue = ContactType.REPEATER.raw,
            )
            val activeRoom = testRoomSessionDto(
                id = Uuid.normalized("C0000000-0000-0000-0000-000000000010"),
                radioID = activeRadioId,
                publicKey = ByteArray(32) { 0x33 },
                name = "Active Room",
                role = RemoteNodeRole.ROOM_SERVER,
            )
            val foreignRoom = testRoomSessionDto(
                id = Uuid.normalized("C0000000-0000-0000-0000-000000000020"),
                radioID = foreignRadioId,
                publicKey = ByteArray(32) { 0x44 },
                name = "Foreign Room",
                role = RemoteNodeRole.ROOM_SERVER,
            )
            runtime.seedBackup(
                devices = listOf(
                    testDeviceDto(radioID = activeRadioId, publicKey = ByteArray(32) { 0x01 }),
                    testDeviceDto(radioID = foreignRadioId, publicKey = ByteArray(32) { 0x02 }),
                ),
                contacts = listOf(activeContact, foreignContact),
                remoteNodeSessions = listOf(activeRoom, foreignRoom),
            )
            var currentRadio: Uuid? = activeRadioId
            val tracker = ActivePartitionTracker(
                rustHostProvider = runtime.hostProvider,
                scope = scope,
                preferences = prefs,
                liveRadioId = { currentRadio },
            )
            val rootVm = AppRootViewModel(
                coordinator = NavigationCoordinator(scope),
                onboarding = OnboardingStateStore(prefs),
                preferences = prefs,
                bleScan = InertBleScanController(),
                actions = InertConnectionActions(),
                activePartition = tracker,
                contactStore = runtime.contactStore,
                roomReadStore = RustRoomReadStore(runtime.hostProvider),
            )

            assertEquals(activeContact.id, rootVm.fetchContactForActiveRadio(activeContact.id)?.id)
            assertNull(rootVm.fetchContactForActiveRadio(foreignContact.id))
            assertEquals(activeRoom.id, rootVm.fetchRoomSessionForActiveRadio(activeRoom.id)?.id)
            assertNull(rootVm.fetchRoomSessionForActiveRadio(foreignRoom.id))

            currentRadio = null
            assertNull(rootVm.fetchContactForActiveRadio(activeContact.id))
            assertNull(rootVm.fetchRoomSessionForActiveRadio(activeRoom.id))
        } finally {
            scope.cancel()
            advanceUntilIdle()
            runtime.close()
        }
    }
}
