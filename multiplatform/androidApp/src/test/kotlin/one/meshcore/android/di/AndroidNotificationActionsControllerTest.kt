package one.meshcore.android.di

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import dev.zacsweers.metro.createGraphFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.android.ConnectionService
import one.meshcore.android.ConnectionServiceCoordinator
import one.meshcore.android.NotificationActionReceiver
import one.meshcore.android.ShadowMapLibre
import one.meshcore.android.seedRustStore
import one.meshcore.connection.ConnectionIntent
import one.meshcore.connection.persistLastConnection
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.consumeQuickReplyDraft
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    application = Application::class,
    instrumentedPackages = ["org.maplibre.android"],
    shadows = [ShadowMapLibre::class],
)
class AndroidNotificationActionsControllerTest {
    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        ConnectionService.coordinator = ConnectionServiceCoordinator()
    }

    @After
    fun tearDown() {
        ConnectionService.coordinator = ConnectionServiceCoordinator()
        Dispatchers.resetMain()
    }

    @Test
    fun disconnectedQuickReplyFailsFastToDraftWithoutStartingConnectionService() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = shadowOf(app)
        shadowApp.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val graph = createGraphFactory<AndroidAppGraph.Factory>().create(app)
        try {
            graph.appSessionCoordinator.awaitInitialOfflineData()
            val device = testDeviceDto(
                id = DEVICE_ID,
                radioID = RADIO_ID,
                publicKey = ByteArray(PUBLIC_KEY_BYTES) { 0x22 },
                nodeName = "TestRadio",
            )
            val contact = testContactDto(
                id = CONTACT_ID,
                radioID = RADIO_ID,
                publicKey = ByteArray(PUBLIC_KEY_BYTES) { 0x33 },
                name = "Alice",
                typeRawValue = ContactType.CHAT.raw,
            )
            graph.seedRustStore(devices = listOf(device), contacts = listOf(contact))
            graph.preferencesStore.persistLastConnection(DEVICE_ID, RADIO_ID, "TestRadio", DEVICE_ID.value)
            graph.activePartitionTracker.refresh()
            runCatching { graph.radioTransport.activateLastBle("AA:BB:CC:DD:EE:99") }
            assertTrue(graph.radioTransport.wantsConnection)
            assertFalse(graph.radioTransport.state.value.isLinkUp)
            while (shadowApp.nextStartedService != null) Unit

            val key = ConversationKey.direct(CONTACT_ID)
            val replyText = "On my way"
            val job = graph.notificationActionsController.handleNotificationQuickReply(key, replyText)
            withTimeout(10_000L) {
                job.join()
            }

            assertNull(
                "Disconnected quick reply must not start ConnectionService",
                shadowApp.nextStartedService,
            )
            assertEquals(Triple(0, false, false), ConnectionService.coordinator.snapshot)

            val savedDraft = graph.notificationCoordinator.consumeQuickReplyDraft(key)
            assertEquals(replyText, savedDraft)

            val notificationManager = app.getSystemService(NotificationManager::class.java)
            val byTag = notificationManager.activeNotifications.associateBy { it.tag }
            assertNotNull(
                "Expected quick-reply failed notification",
                byTag[NotificationActionReceiver.quickReplyFailedTag(key)],
            )
        } finally {
            withContext(NonCancellable) { graph.appScope.coroutineContext.job.cancelAndJoin() }
        }
    }

    @Test
    fun coldStartQuickReplyActivatesHeadlessUnlessUserDisconnected() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = shadowOf(app)
        shadowApp.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val graph = createGraphFactory<AndroidAppGraph.Factory>().create(app)
        try {
            graph.appSessionCoordinator.awaitInitialOfflineData()
            val device = testDeviceDto(
                id = DEVICE_ID,
                radioID = RADIO_ID,
                publicKey = ByteArray(PUBLIC_KEY_BYTES) { 0x22 },
                nodeName = "TestRadio",
            )
            val contact = testContactDto(
                id = CONTACT_ID,
                radioID = RADIO_ID,
                publicKey = ByteArray(PUBLIC_KEY_BYTES) { 0x33 },
                name = "Alice",
                typeRawValue = ContactType.CHAT.raw,
            )
            graph.seedRustStore(devices = listOf(device), contacts = listOf(contact))
            graph.preferencesStore.persistLastConnection(DEVICE_ID, RADIO_ID, "TestRadio", DEVICE_ID.value)
            graph.activePartitionTracker.refresh()
            val key = ConversationKey.direct(CONTACT_ID)

            graph.connectionIntentStore.persist(ConnectionIntent.UserDisconnected)
            assertFalse(graph.appLifecycleController.hasCompletedActivation)
            val shortCircuitedJob = graph.notificationActionsController.handleNotificationQuickReply(key, "Paused")
            withTimeout(10_000L) { shortCircuitedJob.join() }
            assertFalse(
                "User-disconnected quick reply must short-circuit without headless activation",
                graph.appLifecycleController.hasCompletedActivation,
            )
            assertEquals("Paused", graph.notificationCoordinator.consumeQuickReplyDraft(key))

            graph.connectionIntentStore.persist(ConnectionIntent.WantsConnection())
            val coldStartJob = graph.notificationActionsController.handleNotificationQuickReply(key, "Cold start")
            withTimeout(10_000L) { coldStartJob.join() }
            assertTrue(
                "Cold-start quick reply with saved radio must run activateHeadless()",
                graph.appLifecycleController.hasCompletedActivation,
            )
            assertEquals("Cold start", graph.notificationCoordinator.consumeQuickReplyDraft(key))
        } finally {
            withContext(NonCancellable) { graph.appScope.coroutineContext.job.cancelAndJoin() }
        }
    }

    private companion object {
        const val PUBLIC_KEY_BYTES = 32
        val DEVICE_ID = Uuid.normalized("E1000000-0000-4000-8000-000000000001")
        val RADIO_ID = Uuid.normalized("E1000000-0000-4000-8000-000000000002")
        val CONTACT_ID = Uuid.normalized("E1000000-0000-4000-8000-000000000003")
    }
}
