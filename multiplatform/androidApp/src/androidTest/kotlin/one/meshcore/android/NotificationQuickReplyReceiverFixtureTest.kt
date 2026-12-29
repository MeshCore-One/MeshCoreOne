package one.meshcore.android

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import dev.zacsweers.metro.createGraphFactory
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.android.di.AndroidAppGraph
import one.meshcore.backup.ContactDto
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.RadioEndpoint
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.consumeQuickReplyDraft
import one.meshcore.rust.ConnectedRadioIdentity
import one.meshcore.rust.HostServicesRuntime
import one.meshcore.rust.RustHostServices
import one.meshcore.rust.TestMeshLink
import one.meshcore.testing.testDeviceDto
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.PushEvent
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class NotificationQuickReplyReceiverFixtureTest {
    @get:Rule
    val postNotifications: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application: MeshCoreApplication
        get() = instrumentation.targetContext.applicationContext as MeshCoreApplication

    @Before
    fun setUp() {
        assertEquals(DEBUG_PACKAGE, application.packageName)
        live = application.appGraph
        refuseLiveRadio()
        if (fixture == null) {
            openFixture()
        }
        install(graph = null, radioId = null, state = RadioConnectionState.Disconnected.Idle)
    }

    @After
    fun tearDown() {
        if (fixture != null) install(graph = null, radioId = null, state = RadioConnectionState.Disconnected.Idle)
        clearFailureNotifications()
        val installed = live
        if (installed != null) assertTrue(application.appGraph === installed)
    }

    @Test
    fun aBlankReplyDoesNotParkADraft() {
        val key = ConversationKey.direct(Uuid.random())
        whileFixtureInstalled { deliver(key, text = null) }
        settle()
        assertNull(draft(key))
        assertFalse(failurePosted(key))
    }

    @Test
    fun aWhitespaceReplyDoesNotParkADraft() {
        val key = ConversationKey.direct(Uuid.random())
        whileFixtureInstalled { deliver(key, text = WHITESPACE_REPLY) }
        settle()
        assertNull(draft(key))
        assertFalse(failurePosted(key))
    }

    @Test
    fun aRoomReplyIsDropped() {
        val key = ConversationKey.room(Uuid.random())
        whileFixtureInstalled { deliver(key, REPLY_TEXT) }
        settle()
        assertNull(draft(key))
        assertFalse(failurePosted(key))
    }

    @Test
    fun aMissingContactReplyIsDropped() {
        val key = ConversationKey.direct(Uuid.random())
        whileFixtureInstalled { deliver(key, REPLY_TEXT) }
        settle()
        assertNull(draft(key))
        assertFalse(failurePosted(key))
    }

    @Test
    fun aDisconnectedDirectReplyParksADraftAndLeavesUnread() {
        val contactId = Uuid.random()
        insertContact(contactId, RADIO)
        val key = ConversationKey.direct(contactId)
        try {
            whileFixtureInstalled { deliver(key, REPLY_TEXT) }
            assertTrue(await { draft(key) == REPLY_TEXT })
            assertEquals(UNREAD_COUNT, unread(contactId))
            val posted = awaitNotification(key)
            assertEquals(DIRECT_FAILURE_ACTIONS, posted.actions?.size ?: 0)
        } finally {
            deleteContact(contactId)
        }
    }

    @Test
    fun aChannelReplyThatCannotSendParksADraft() {
        val key = ConversationKey.channel(RADIO, Uuid.normalized("C0000000-0000-0000-0000-000000000002"))
        whileFixtureInstalled { deliver(key, REPLY_TEXT) }
        assertTrue("channel failure parks a draft", await { draft(key) == REPLY_TEXT })
        val posted = awaitNotification(key)
        assertEquals(DIRECT_FAILURE_ACTIONS, posted.actions?.size ?: 0)
    }

    @Test
    fun aDirectReplyClearsUnreadOnlyAfterTheRadioAccepts() {
        val contactId = Uuid.random()
        val contact = contactRow(contactId, RADIO)
        val device = testDeviceDto(
            radioID = RADIO,
            publicKey = SELF_PUBLIC_KEY,
            nodeName = FIXTURE_NODE_NAME,
        )
        runBlocking {
            requireFixture().seedRustStore(devices = listOf(device), contacts = listOf(contact))
        }
        val link = TestMeshLink(
            publicKey = SELF_PUBLIC_KEY,
            nodeName = FIXTURE_NODE_NAME,
            initialContacts = listOf(contact),
        )
        connectRustLink(link)
        install(graph(RADIO), RADIO, RadioConnectionState.Ready(FIXTURE_HANDLE))
        val key = ConversationKey.direct(contactId)
        try {
            whileFixtureInstalled {
                val delivered = sendReply(key, REPLY_TEXT)
                assertTrue(
                    "notification receiver did not finish",
                    delivered.await(WAIT_MS, TimeUnit.MILLISECONDS),
                )
                assertTrue(
                    "radio did not receive direct message frame",
                    await {
                        link.sentFrames.any { frame ->
                            frame.isNotEmpty() &&
                                frame[0] == CMD_SEND_TXT_MSG &&
                                frame.decodeToString().contains(REPLY_TEXT)
                        }
                    },
                )
                assertTrue(await { unread(contactId) == 0 })
            }
            assertNull(draft(key))
            assertFalse(failurePosted(key))
        } finally {
            disconnectRustLink()
            deleteContact(contactId)
        }
    }

    @Test
    fun aRadioChangeBeforeDeliveryDoesNotSend() {
        val contactId = Uuid.random()
        insertContact(contactId, RADIO)
        install(graph(OTHER_RADIO), OTHER_RADIO, RadioConnectionState.Ready(FIXTURE_HANDLE))
        val key = ConversationKey.direct(contactId)
        try {
            whileFixtureInstalled { deliver(key, REPLY_TEXT) }
            assertTrue(await { draft(key) == REPLY_TEXT })
            assertEquals(UNREAD_COUNT, unread(contactId))
        } finally {
            deleteContact(contactId)
        }
    }

    private fun openFixture() {
        val directory = File(application.cacheDir, FIXTURE_DIRECTORY).apply { mkdirs() }
        fixtureRoot = directory
        instrumentation.runOnMainSync {
            fixture =
                createGraphFactory<AndroidAppGraph.Factory>().create(IsolatedProcessContext(application, directory))
        }
        runBlocking { requireFixture().appSessionCoordinator.awaitInitialOfflineData() }
    }

    private fun connectRustLink(link: TestMeshLink) = runBlocking {
        val host = requireFixture().rustRuntimeController.awaitHost()
        val bridge = requireFixture().rustRuntimeController.awaitBridge()
        val ready = async(start = CoroutineStart.UNDISPATCHED) {
            host.events.first {
                it is PushEvent.ConnectionStateChanged && it.v1 is EngineConnectionState.Ready
            }
        }
        bridge.attachLink(link, RadioEndpoint.Wifi("127.0.0.1", WIFI_PORT, displayName = null))
        withTimeout(WAIT_MS) { ready.await() }
    }

    private fun disconnectRustLink() = runBlocking {
        runCatching { requireFixture().rustRuntimeController.bridgeOrNull?.disconnectRequested() }
    }

    private fun graph(radioID: Uuid): RustHostServices = RustHostServices(
        host = runBlocking { requireFixture().rustRuntimeController.awaitHost() },
        runtime = HostServicesRuntime(
            scope = requireFixture().appScope,
            nowEpochSeconds = { FIXED_NOW_SECONDS },
        ),
    ).also { services ->
        runBlocking {
            services.activateSession(
                ConnectedRadioIdentity(
                    radioId = radioID,
                    selfPublicKey = SELF_PUBLIC_KEY,
                    selfNodeName = FIXTURE_NODE_NAME,
                ),
            )
        }
    }

    private fun install(graph: RustHostServices?, radioId: Uuid?, state: RadioConnectionState) {
        val activeSession = requireFixture().activeSessionProvider
        activeSession.mutableServices.value = graph
        activeSession.mutableActiveRadioId.value = radioId
        activeSession.mutableConnectionState.value = state
    }

    private fun liveGraph(): AndroidAppGraph = checkNotNull(live)

    private fun refuseLiveRadio() {
        check(liveGraph().radioTransport.services == null) {
            "debug app has a live service graph; refusing to deliver a reply"
        }
    }

    private fun whileFixtureInstalled(block: () -> Unit) {
        refuseLiveRadio()
        val field = MeshCoreApplication::class.java.getDeclaredField("appGraph")
        field.isAccessible = true
        val previous = field.get(application)
        check(previous === liveGraph())
        field.set(application, requireFixture())
        try {
            block()
        } finally {
            field.set(application, previous)
        }
    }

    private fun deliver(key: ConversationKey, text: String?) {
        val delivered = sendReply(key, text)
        assertTrue(
            "notification receiver did not run",
            delivered.await(WAIT_MS, TimeUnit.MILLISECONDS),
        )
    }

    private fun sendReply(key: ConversationKey, text: String?): CountDownLatch {
        failureKeys += key
        val delivered = CountDownLatch(1)
        val finish = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                delivered.countDown()
            }
        }
        application.sendOrderedBroadcast(
            replyIntent(key, text),
            null,
            finish,
            null,
            Activity.RESULT_OK,
            null,
            null,
        )
        return delivered
    }

    private fun replyIntent(key: ConversationKey, text: String?): Intent {
        val intent = Intent(application, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_REPLY
            setPackage(application.packageName)
            putExtra(NotificationActionReceiver.EXTRA_CONVERSATION_KEY, key.value)
        }
        if (text != null) {
            val results = Bundle()
            results.putCharSequence(NotificationActionReceiver.KEY_REPLY_TEXT, text)
            RemoteInput.addResultsToIntent(
                arrayOf(RemoteInput.Builder(NotificationActionReceiver.KEY_REPLY_TEXT).build()),
                intent,
                results,
            )
        }
        return intent
    }

    private fun insertContact(id: Uuid, radioID: Uuid) = runBlocking {
        requireFixture().seedRustStore(contacts = listOf(contactRow(id, radioID)))
    }

    private fun deleteContact(id: Uuid) = runBlocking {
        requireFixture().contactStore.deleteContact(id)
    }

    private fun unread(id: Uuid): Int = runBlocking {
        requireFixture().contactStore.fetchContact(id)?.unreadCount ?: error("missing contact $id")
    }

    private fun draft(key: ConversationKey): String? = runBlocking {
        requireFixture().notificationCoordinator.consumeQuickReplyDraft(key)
    }

    private fun settle() {
        instrumentation.waitForIdleSync()
    }

    private fun await(condition: () -> Boolean): Boolean = runBlocking {
        withTimeoutOrNull(WAIT_MS) {
            while (!condition()) delay(POLL_MS)
            true
        } ?: condition()
    }

    private fun awaitNotification(key: ConversationKey): Notification {
        assertTrue(await { failurePosted(key) })
        return failureNotification(key) ?: error("failure notification missing")
    }

    private fun failurePosted(key: ConversationKey): Boolean = failureNotification(key) != null

    private fun failureNotification(key: ConversationKey): Notification? {
        val manager = application.getSystemService(NotificationManager::class.java)
        return manager.activeNotifications.firstOrNull { status ->
            status.id == NotificationActionReceiver.QUICK_REPLY_FAILED_NOTIFICATION_ID &&
                status.tag == NotificationActionReceiver.quickReplyFailedTag(key)
        }?.notification
    }

    private fun clearFailureNotifications() {
        val manager = NotificationManagerCompat.from(application)
        failureKeys.forEach { key ->
            manager.cancel(
                NotificationActionReceiver.quickReplyFailedTag(key),
                NotificationActionReceiver.QUICK_REPLY_FAILED_NOTIFICATION_ID,
            )
        }
        failureKeys.clear()
    }

    private fun contactRow(id: Uuid, radioID: Uuid) = ContactDto(
        id = id,
        radioID = radioID,
        publicKey = CONTACT_PUBLIC_KEY,
        name = CONTACT_NAME,
        typeRawValue = ContactType.CHAT.raw,
        flags = 0,
        outPathLength = FLOOD_OUT_PATH_LENGTH,
        outPath = byteArrayOf(),
        lastAdvertTimestamp = 0L,
        latitude = 0.0,
        longitude = 0.0,
        lastModified = 0L,
        isBlocked = false,
        isMuted = false,
        isFavorite = false,
        unreadCount = UNREAD_COUNT,
    )

    private class IsolatedProcessContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = directory("files")

        override fun getCacheDir(): File = directory("cache")

        override fun getNoBackupFilesDir(): File = directory("nobackup")

        override fun getDataDir(): File = root

        override fun getDatabasePath(name: String): File = File(directory("databases"), name)

        private fun directory(name: String): File = File(root, name).apply { mkdirs() }
    }

    private companion object {
        const val DEBUG_PACKAGE = "one.meshcore.app.debug"
        const val FIXTURE_DIRECTORY = "quick-reply-fixture"
        const val FIXTURE_HANDLE = "fixture-handle"
        const val FIXTURE_NODE_NAME = "Fixture"
        const val CONTACT_NAME = "Ada"
        const val REPLY_TEXT = "On my way"
        const val WHITESPACE_REPLY = "   "
        const val UNREAD_COUNT = 2
        const val CHANNEL_INDEX = 4
        const val DIRECT_FAILURE_ACTIONS = 2
        const val FLOOD_OUT_PATH_LENGTH = 255
        const val WAIT_MS = 8_000L
        const val POLL_MS = 50L
        const val PUBLIC_KEY_LENGTH = 32
        const val SELF_KEY_FILL = 0x3C
        const val CONTACT_KEY_FILL = 0x21
        const val FIXED_NOW_SECONDS = 1_700_000_000.0
        const val WIFI_PORT = 4403
        const val CMD_SEND_TXT_MSG: Byte = 0x02

        val DEVICE: Uuid = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAA01")
        val RADIO: Uuid = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAA11")
        val OTHER_RADIO: Uuid = Uuid.normalized("BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBB22")
        val SELF_PUBLIC_KEY = ByteArray(PUBLIC_KEY_LENGTH) { SELF_KEY_FILL.toByte() }
        val CONTACT_PUBLIC_KEY = ByteArray(PUBLIC_KEY_LENGTH) { CONTACT_KEY_FILL.toByte() }

        var fixture: AndroidAppGraph? = null
        var fixtureRoot: File? = null
        var live: AndroidAppGraph? = null
        val failureKeys = mutableSetOf<ConversationKey>()

        fun requireFixture(): AndroidAppGraph = checkNotNull(fixture)

        @AfterClass
        @JvmStatic
        fun closeFixture() {
            fixture?.appScope?.cancel()
            fixture?.rustRuntimeController?.close()
            fixtureRoot?.deleteRecursively()
            fixture = null
            fixtureRoot = null
        }
    }
}
