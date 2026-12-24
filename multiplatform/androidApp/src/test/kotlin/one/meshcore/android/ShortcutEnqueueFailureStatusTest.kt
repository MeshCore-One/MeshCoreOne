package one.meshcore.android

import android.app.Application
import android.content.Context
import dev.zacsweers.metro.createGraphFactory
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.android.di.AndroidAppGraph
import one.meshcore.backup.ConnectionMethod
import one.meshcore.backup.ContactDto
import one.meshcore.chat.MessageServiceException
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.persistLastConnection
import one.meshcore.model.ContactType
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.navigation.MeshCoreDeepLink
import one.meshcore.navigation.SendMessageShortcutOutcome
import one.meshcore.rust.ConnectedRadioIdentity
import one.meshcore.rust.HostServicesRuntime
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.TestMeshLink
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.MapLibre
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.PushEvent
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    application = Application::class,
    instrumentedPackages = ["org.maplibre.android"],
    shadows = [ShadowMapLibre::class],
)
class ShortcutEnqueueFailureStatusTest {
    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setMainDispatcher() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun failedShortcutEnqueueMarksThePendingRowFailed() = runTest(mainDispatcher) {
        val graph = createGraphFactory<AndroidAppGraph.Factory>().create(RuntimeEnvironment.getApplication())
        try {
            graph.appSessionCoordinator.awaitInitialOfflineData()
            val device = testDeviceDto(
                id = DEVICE,
                radioID = RADIO,
                publicKey = ByteArray(PUBLIC_KEY_BYTES) { 0x11 },
                nodeName = RADIO_NAME,
            )
            val contact = directContact()
            graph.seedRustStore(devices = listOf(device), contacts = listOf(contact))
            graph.preferencesStore.persistLastConnection(DEVICE, RADIO, RADIO_NAME, DEVICE.value)
            graph.activePartitionTracker.refresh()
            installReadyGraph(graph)
            graph.radioTransport.services?.deactivateSession()
            val outcome = runCatching { graph.radioActionsPort.enqueueSendMessage(sendRequest(contact.id.value)) }
            assertTrue(outcome.exceptionOrNull() is MessageServiceException.NotConnected)
            val messages = graph.radioTransport.services!!.chatStore
                .fetchDirectMessages(contact.id, limit = 10, offset = 0)
            assertTrue(
                "failed shortcut send must leave no pending row",
                messages.none { it.status == MessageStatus.PENDING },
            )
        } finally {
            withContext(NonCancellable) { graph.appScope.coroutineContext.job.cancelAndJoin() }
        }
    }

    private fun directContact(): ContactDto = testContactDto(
        id = CONTACT,
        radioID = RADIO,
        publicKey = ByteArray(PUBLIC_KEY_BYTES),
        name = CONTACT_NAME,
        typeRawValue = ContactType.CHAT.raw,
    )

    private fun sendRequest(targetId: String): MeshCoreDeepLink.SendMessage = MeshCoreDeepLink.SendMessage(
        kind = MeshCoreDeepLink.SendMessage.Kind.CONTACT,
        targetId = targetId,
        text = MESSAGE_TEXT,
    )

    private suspend fun installReadyGraph(appGraph: AndroidAppGraph) {
        val host = appGraph.rustRuntimeController.awaitHost()
        val services = RustHostServices(
            host = host,
            runtime = HostServicesRuntime(
                scope = appGraph.appScope,
                nowEpochSeconds = { 0.0 },
            ),
        )
        services.activateSession(ConnectedRadioIdentity(RADIO, ByteArray(PUBLIC_KEY_BYTES), RADIO_NAME))
        appGraph.activeSessionProvider.mutableServices.value = services
        appGraph.activeSessionProvider.mutableActiveRadioId.value = RADIO
        appGraph.activeSessionProvider.mutableConnectionState.value = RadioConnectionState.Ready(DEVICE.value)
    }

    private companion object {
        const val PUBLIC_KEY_BYTES = 32
        const val RADIO_NAME = "Radio"
        const val CONTACT_NAME = "Alice"
        const val MESSAGE_TEXT = "on my way"
        val RADIO: Uuid = Uuid.normalized("A2000000-0000-0000-0000-000000000001")
        val CONTACT: Uuid = Uuid.normalized("A2000000-0000-0000-0000-000000000002")
        val DEVICE: Uuid = Uuid.normalized("A2000000-0000-0000-0000-000000000003")
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    application = Application::class,
    instrumentedPackages = ["org.maplibre.android"],
    shadows = [ShadowMapLibre::class],
)
class ShortcutSendListRefreshTest {
    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setMainDispatcher() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun queuedShortcutSendRefreshesTheConversationList() = runTest(mainDispatcher) {
        val graph = createGraphFactory<AndroidAppGraph.Factory>().create(RuntimeEnvironment.getApplication())
        try {
            graph.appSessionCoordinator.awaitInitialOfflineData()
            val device = testDeviceDto(
                id = DEVICE,
                radioID = RADIO,
                publicKey = SELF_PUBLIC_KEY,
                nodeName = RADIO_NAME,
            )
            val contact = directContact()
            graph.seedRustStore(devices = listOf(device), contacts = listOf(contact))
            graph.preferencesStore.persistLastConnection(DEVICE, RADIO, RADIO_NAME, DEVICE.value)
            graph.activePartitionTracker.refresh()
            val hits = AtomicInteger()
            val watch = graph.appScope.launch {
                graph.listInvalidationBus.invalidations.collect { hits.incrementAndGet() }
            }
            runCurrent()
            val foreground = graph.radioActionsPort.enqueueSendMessage(sendRequest(contact.id.value))
            assertEquals(SendMessageShortcutOutcome.MustForeground, foreground)
            assertEquals("foreground shortcut list invalidations", 0, hits.get())
            installReadyGraph(graph)
            val queued = graph.radioActionsPort.enqueueSendMessage(sendRequest(contact.id.value))
            assertEquals(SendMessageShortcutOutcome.Queued, queued)
            runCurrent()
            assertEquals("queued shortcut list invalidations", 1, hits.get())
            watch.cancel()
        } finally {
            withContext(NonCancellable) {
                runCatching { graph.rustRuntimeController.bridgeOrNull?.disconnectRequested() }
                graph.appScope.coroutineContext.job.cancelAndJoin()
                graph.rustRuntimeController.close()
            }
        }
    }

    private fun directContact(): ContactDto = testContactDto(
        id = CONTACT,
        radioID = RADIO,
        publicKey = CONTACT_PUBLIC_KEY,
        name = CONTACT_NAME,
        typeRawValue = ContactType.CHAT.raw,
    )

    private fun sendRequest(targetId: String): MeshCoreDeepLink.SendMessage = MeshCoreDeepLink.SendMessage(
        kind = MeshCoreDeepLink.SendMessage.Kind.CONTACT,
        targetId = targetId,
        text = MESSAGE_TEXT,
    )

    private suspend fun installReadyGraph(appGraph: AndroidAppGraph) {
        val host = appGraph.rustRuntimeController.awaitHost()
        val bridge = appGraph.rustRuntimeController.awaitBridge()
        val link = TestMeshLink(
            publicKey = SELF_PUBLIC_KEY,
            nodeName = RADIO_NAME,
            initialContacts = listOf(directContact()),
        )
        withContext(Dispatchers.Default) {
            val ready = async(start = CoroutineStart.UNDISPATCHED) {
                host.events.first {
                    it is PushEvent.ConnectionStateChanged && it.v1 is EngineConnectionState.Ready
                }
            }
            bridge.attachLink(link, DEVICE, ConnectionMethod.WiFi("127.0.0.1", WIFI_PORT, displayName = null))
            withTimeout(CONNECT_TIMEOUT_MS) { ready.await() }
        }
        val services = RustHostServices(
            host = host,
            runtime = HostServicesRuntime(
                scope = appGraph.appScope,
                nowEpochSeconds = { 0.0 },
            ),
        )
        services.activateSession(ConnectedRadioIdentity(RADIO, SELF_PUBLIC_KEY, RADIO_NAME))
        appGraph.activeSessionProvider.mutableServices.value = services
        appGraph.activeSessionProvider.mutableActiveRadioId.value = RADIO
        appGraph.activeSessionProvider.mutableConnectionState.value = RadioConnectionState.Ready(DEVICE.value)
    }

    private companion object {
        const val PUBLIC_KEY_BYTES = 32
        const val WIFI_PORT = 4403
        const val CONNECT_TIMEOUT_MS = 5_000L
        const val RADIO_NAME = "Radio"
        const val CONTACT_NAME = "Alice"
        const val MESSAGE_TEXT = "on my way"
        val SELF_PUBLIC_KEY = ByteArray(PUBLIC_KEY_BYTES) { 0x11 }
        val CONTACT_PUBLIC_KEY = ByteArray(PUBLIC_KEY_BYTES) { 0x22 }
        val RADIO: Uuid = Uuid.normalized("A1000000-0000-0000-0000-000000000001")
        val CONTACT: Uuid = Uuid.normalized("A1000000-0000-0000-0000-000000000002")
        val DEVICE: Uuid = Uuid.normalized("A1000000-0000-0000-0000-000000000003")
    }
}

@Implements(MapLibre::class)
@Suppress("UtilityClassWithPublicConstructor")
class ShadowMapLibre {
    companion object {
        @Implementation
        @JvmStatic
        @Suppress("UnusedParameter", "FunctionOnlyReturningConstant")
        fun getInstance(context: Context): MapLibre? = null

        @Implementation
        @JvmStatic
        fun getApplicationContext(): Context = RuntimeEnvironment.getApplication()
    }
}
