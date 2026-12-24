package one.meshcore.android

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.zacsweers.metro.createGraphFactory
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.android.di.AndroidAppGraph
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.MessageDto
import one.meshcore.channel.UNSCOPED_FLOOD_SEND_MIN_FIRMWARE_VERSION
import one.meshcore.chat.ChatConversationID
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.ConnectionIntent
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.lastConnectedDeviceId
import one.meshcore.connection.meshLinkFactory
import one.meshcore.connection.persistLastConnection
import one.meshcore.core.resources.R
import one.meshcore.model.ChannelFloodScope
import one.meshcore.model.ChannelFloodScopeStorage
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.TextType
import one.meshcore.model.Uuid
import one.meshcore.notification.ChannelMessageNotification
import one.meshcore.notification.NotificationChannelKey
import one.meshcore.rust.ConnectedRadioIdentity
import one.meshcore.rust.HostServicesRuntime
import one.meshcore.rust.RustHostServices
import one.meshcore.ui.ChatDestination
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.mc1_app.PushEvent
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class ChatRadioNotificationInstrumentedTest {
    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private lateinit var fixture: ChatRadioNotificationFixture

    @Before
    fun setUp() = runBlocking {
        fixture = ChatRadioNotificationFixture()
        fixture.open()
    }

    @After
    fun tearDown() = runBlocking {
        if (::fixture.isInitialized) fixture.close()
    }

    @Test
    fun aStaleChannelBodyTapKeepsCachedHistoryAndDraftWithoutUsingTheReadyRadio() = runBlocking {
        val data = ChatRadioNotificationData
        fixture.postAndTap(data.RADIO_A)
        fixture.ui.assertThread(
            data.HISTORY_A,
            data.DRAFT_A,
            ApplicationProvider.getApplicationContext<Context>().getString(R.string.chats_input_send_message),
            enabled = false,
        )
        val (stores, radio) = withContext(Dispatchers.Main.immediate) {
            fixture.container.chatThreadStoreCollaborators.toLiveStores() to
                fixture.container.chatThreadRadioCollaborators.toRadioPorts()
        }
        assertNotNull(stores.store(data.RADIO_A))
        assertNotNull(stores.registry(data.RADIO_A))
        assertNull(radio.servicesForRadio(data.RADIO_A))
        assertNull(radio.localNodeNameForRadio(data.RADIO_A))
        assertNull(radio.defaultFloodScopeNameForRadio(data.RADIO_A))
        assertEquals(0, fixture.recording.floodCalls.get())
        val info = checkNotNull(radio.channelInfoDependencies(data.RADIO_A))
        assertFalse(info.isRadioReady())
        assertNull(info.channelService())
        assertNull(info.deviceDefaultFloodScopeName())
        assertTrue(info.knownRegions().isEmpty())
        val hostProvider = one.meshcore.rust.RustRuntimeHostProvider {
            fixture.container.rustRuntimeController.awaitHost()
        }
        val channelsStore = one.meshcore.rust.stores.RustConversationListStore(hostProvider)
        val channelA = checkNotNull(channelsStore.fetchChannels(data.RADIO_A).firstOrNull { it.index == data.INDEX })
        val beforeB = checkNotNull(channelsStore.fetchChannels(data.RADIO_B).firstOrNull { it.index == data.INDEX })
        withContext(Dispatchers.Main.immediate) {
            info.persistFloodScope(
                channelA,
                ChannelFloodScope.Region(data.LOCAL_SCOPE),
            )
        }
        assertEquals(
            ChannelFloodScope.Region(data.LOCAL_SCOPE),
            channelsStore.fetchChannels(data.RADIO_A).firstOrNull { it.id == channelA.id }?.floodScope,
        )
        val afterB = checkNotNull(channelsStore.fetchChannels(data.RADIO_B).firstOrNull { it.id == beforeB.id })
        assertEquals(beforeB.radioID, afterB.radioID)
        assertEquals(beforeB.floodScope, afterB.floodScope)
        assertEquals(0, fixture.recording.floodCalls.get())
        assertEquals(data.DRAFT_A, fixture.container.draftStore.draft(data.destination(data.RADIO_A).conversationID))
        fixture.assertNoOutbound()
        fixture.record("stale-a-systemui-body", sendEnabled = false)
    }

    @Test
    fun aMatchingChannelBodyTapUsesItsReadyServicesAndEnablesTheComposer() = runBlocking {
        val data = ChatRadioNotificationData
        fixture.postAndTap(data.RADIO_B)
        fixture.ui.assertThread(
            data.HISTORY_B,
            data.DRAFT_B,
            ApplicationProvider.getApplicationContext<Context>().getString(R.string.chats_input_send_message),
            enabled = true,
        )
        val radio = withContext(Dispatchers.Main.immediate) {
            fixture.container.chatThreadRadioCollaborators.toRadioPorts()
        }
        val services = checkNotNull(radio.servicesForRadio(data.RADIO_B))
        assertSame(fixture.graph.messageService, services.messageService)
        assertEquals(data.B_NODE_NAME, radio.localNodeNameForRadio(data.RADIO_B))
        assertEquals(data.B_DEFAULT_SCOPE, radio.defaultFloodScopeNameForRadio(data.RADIO_B))
        val info = checkNotNull(radio.channelInfoDependencies(data.RADIO_B))
        assertEquals(data.B_DEFAULT_SCOPE, info.deviceDefaultFloodScopeName())
        assertEquals(listOf(data.B_KNOWN_REGION), info.knownRegions())
        assertEquals(data.DRAFT_B, fixture.container.draftStore.draft(data.destination(data.RADIO_B).conversationID))
        fixture.assertNoOutbound()
        fixture.record("matching-b-systemui-body", sendEnabled = true)
    }
}

internal object ChatRadioNotificationData {
    val RADIO_A: Uuid = uuid("A2000000-0000-4000-8000-000000000101")
    val RADIO_B: Uuid = uuid("B2000000-0000-4000-8000-000000000102")
    val DEVICE_A: Uuid = uuid("A1000000-0000-4000-8000-000000000101")
    val DEVICE_B: Uuid = uuid("B1000000-0000-4000-8000-000000000102")
    val CHANNEL_A: Uuid = uuid("A4000000-0000-4000-8000-000000000101")
    val CHANNEL_B: Uuid = uuid("B4000000-0000-4000-8000-000000000102")
    val MESSAGE_A: Uuid = uuid("A5000000-0000-4000-8000-000000000101")
    val MESSAGE_B: Uuid = uuid("B5000000-0000-4000-8000-000000000102")
    const val INDEX = 2
    const val TITLE_A = "Synthetic cached A channel"
    const val TITLE_B = "Synthetic matching B channel"
    const val HISTORY_A = "Synthetic A history remains readable"
    const val HISTORY_B = "Synthetic B history remains readable"
    const val DRAFT_A = "Synthetic unsent A draft"
    const val DRAFT_B = "Synthetic unsent B draft"
    const val NOTIFICATION_BODY = "Synthetic notification body ownership test"
    const val LOCAL_SCOPE = "Synthetic A local scope"
    const val B_NODE_NAME = "Synthetic B radio"
    const val B_DEFAULT_SCOPE = "Synthetic B default scope"
    const val B_KNOWN_REGION = "Synthetic B known region"
    private const val ORIGINAL_SCOPE = "Synthetic original scope"
    private const val KEY_SIZE = 32
    private const val KEY_BYTE = 0x45
    private const val NOW = 1_800_000_000L

    fun channel(radio: Uuid): ChannelDto = ChannelDto(
        id = if (radio == RADIO_A) CHANNEL_A else CHANNEL_B,
        radioID = radio,
        index = INDEX,
        name = if (radio == RADIO_A) TITLE_A else TITLE_B,
        secret = ByteArray(KEY_SIZE) { KEY_BYTE.toByte() },
        isEnabled = true,
        unreadCount = 1,
        floodScopeModeRawValue = ChannelFloodScopeStorage.MODE_SPECIFIC,
        regionScope = ORIGINAL_SCOPE,
        lastMessageDate = NOW.toDouble(),
    )

    fun destination(radio: Uuid): ChatDestination {
        val dto = channel(radio)
        return ChatDestination(ChatConversationID.channel(radio, INDEX), dto.name, contact = null, channel = dto)
    }

    fun device(radio: Uuid) = ConnectionServiceIntentRadio.entity().copy(
        id = if (radio == RADIO_A) DEVICE_A else DEVICE_B,
        radioID = radio,
        nodeName = if (radio == RADIO_A) "Synthetic A radio" else B_NODE_NAME,
        publicKey = ByteArray(KEY_SIZE) { if (radio == RADIO_A) KEY_BYTE.toByte() else (KEY_BYTE + 1).toByte() },
        connectionMethods = emptyList(),
        maxChannels = INDEX + 1,
        firmwareVersion = if (radio == RADIO_B) UNSCOPED_FLOOD_SEND_MIN_FIRMWARE_VERSION else 0,
        knownRegions = if (radio == RADIO_B) listOf(B_KNOWN_REGION) else emptyList(),
        defaultFloodScopeName = if (radio == RADIO_B) B_DEFAULT_SCOPE else null,
    )

    fun message(radio: Uuid): MessageDto = MessageDto(
        id = if (radio == RADIO_A) MESSAGE_A else MESSAGE_B,
        radioID = radio,
        text = if (radio == RADIO_A) HISTORY_A else HISTORY_B,
        timestamp = NOW,
        createdAt = NOW.toDouble(),
        direction = MessageDirection.INCOMING,
        status = MessageStatus.SENT,
        textType = TextType.PLAIN,
        pathLength = 0,
        isRead = false,
        heardRepeats = 0,
        sendCount = 0,
        retryAttempt = 0,
        maxRetryAttempts = 0,
        linkPreviewFetched = false,
        containsSelfMention = false,
        mentionSeen = false,
        timestampCorrected = false,
        channelIndex = INDEX,
        senderNodeName = "Synthetic sender",
    )

    private fun uuid(value: String): Uuid = Uuid.normalized(value)
}

internal class ChatRadioNotificationFixture {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application = instrumentation.targetContext.applicationContext as MeshCoreApplication
    private val original = application.appGraph
    private val fixtureId = System.nanoTime().toString()
    private val root = File(application.cacheDir, "chat-radio-$fixtureId")
    private val allocations = AtomicInteger()
    private var installed = false
    private var actionBatteryBaseline: Int? = null
    lateinit var container: AndroidAppGraph
        private set
    val recording = ChatRadioNotificationSession()
    val ui = ChatRadioNotificationUi(::stage)
    lateinit var graph: RustHostServices
        private set

    suspend fun open() {
        stage("open-entered")
        check(application.packageName == DEBUG_PACKAGE)
        check(original.radioTransport.services == null)
        check(field(AndroidRadioTransport::class.java, "link").get(original.radioTransport) == null)
        check(original.radioTransport.state.value == RadioConnectionState.Disconnected.Idle)
        check(original.preferencesStore.lastConnectedDeviceId() == null)
        root.mkdirs()
        withContext(Dispatchers.Main.immediate) {
            container = createGraphFactory<AndroidAppGraph.Factory>().create(IsolatedContext(application, root))
        }
        container.appSessionCoordinator.awaitInitialOfflineData()
        container.onboardingStateStore.complete()
        container.connectionIntentStore.persist(ConnectionIntent.UserDisconnected)
        installTransportGuards()
        seed()
        stage("isolated-store-seeded")
        instrumentation.runOnMainSync { applicationField.set(application, container) }
        installed = true
        launchActivity()
        stage("activity-foreground-arrived")
        withContext(Dispatchers.Main.immediate) { installReadyGraph() }
        stage("scripted-b-ready")
        withTimeout(TIMEOUT_MS) {
            container.appSessionCoordinator.connectionState.first { it is RadioConnectionState.Ready }
            while (recording.batteryReads.get() == 0) delay(POLL_MS)
        }
        withTimeout(TIMEOUT_MS) {
            container.runtimeChannels.localNodeName.first { it == ChatRadioNotificationData.B_NODE_NAME }
            container.runtimeChannels.connectedDefaultFloodScopeName.first {
                it == ChatRadioNotificationData.B_DEFAULT_SCOPE
            }
        }
        assertEquals(1, recording.batteryReads.get())
        stage("ready-local-inputs-loaded-ambient-battery-one")
    }

    suspend fun postAndTap(radio: Uuid) {
        val data = ChatRadioNotificationData
        actionBatteryBaseline = recording.batteryReads.get()
        AndroidNotificationPoster(application, container.appScope).postChannel(
            ChannelMessageNotification(
                radioID = radio,
                channelIndex = data.INDEX,
                messageID = if (radio == data.RADIO_A) data.MESSAGE_A else data.MESSAGE_B,
                title = if (radio == data.RADIO_A) data.TITLE_A else data.TITLE_B,
                body = data.NOTIFICATION_BODY,
                playSound = false,
                channelKey = NotificationChannelKey.MESSAGES,
            ),
        )
        stage("synthetic-notification-posted")
        ui.tapPostedBody()
        stage("systemui-body-clicked")
    }

    suspend fun assertNoOutbound() {
        stage("outbound-boundary-checked")
        assertEquals(0, allocations.get())
        assertEquals(0, recording.otherCalls.get())
        assertEquals(1, recording.batteryReads.get())
        assertEquals(actionBatteryBaseline, recording.batteryReads.get())
        val data = ChatRadioNotificationData
        assertEquals(2, container.queryRustTableCount("messages"))
        assertEquals(0, container.queryRustTableCount("pending_sends"))
    }

    suspend fun record(label: String, sendEnabled: Boolean) {
        val data = ChatRadioNotificationData
        val receipt = JSONObject()
            .put("label", label)
            .put("fixtureId", fixtureId)
            .put("notificationTap", "SystemUI synthetic body click")
            .put("controlledLifecycle", "saved disconnect intent skips scripted graph health reconciliation")
            .put("actualAppRoot", true)
            .put("sendEnabled", sendEnabled)
            .put("floodCalls", recording.floodCalls.get())
            .put("otherSessionCalls", recording.otherCalls.get())
            .put("otherSessionMethods", recording.otherMethods.toList())
            .put("ambientBatteryReads", recording.batteryReads.get())
            .put("actionBatteryReads", recording.batteryReads.get() - checkNotNull(actionBatteryBaseline))
            .put("transportAllocations", allocations.get())
            .put("messageCount", container.queryRustTableCount("messages"))
            .put("pendingA", container.queryRustTableCount("pending_sends"))
            .put("pendingB", container.queryRustTableCount("pending_sends"))
            .put(
                "draftARetained",
                container.draftStore.draft(data.destination(data.RADIO_A).conversationID) == data.DRAFT_A,
            )
        val evidence = File(application.getExternalFilesDir(null), "chat-radio-notification").apply { mkdirs() }
        File(evidence, "$fixtureId-$label.json").writeText(receipt.toString(2))
        println(receipt)
    }

    suspend fun close() {
        try {
            stage("teardown-entered")
            if (installed) closeActivities()
        } finally {
            application.getSystemService(NotificationManager::class.java).cancelAll()
            application.stopService(Intent(application, ConnectionService::class.java))
            if (::container.isInitialized) {
                withContext(Dispatchers.Main.immediate) {
                    container.activeSessionProvider.mutableServices.value = null
                    container.activeSessionProvider.mutableActiveRadioId.value = null
                    withTimeout(TIMEOUT_MS) { container.appScope.coroutineContext[Job]?.cancelAndJoin() }
                }
            }
            if (installed) {
                instrumentation.runOnMainSync {
                    check(application.appGraph === container)
                    applicationField.set(application, original)
                }
            }
            if (::container.isInitialized) container.rustRuntimeController.close()
            root.deleteRecursively()
        }
        assertTrue(application.appGraph === original)
    }

    private suspend fun closeActivities() {
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        withContext(Dispatchers.Main.immediate) {
            Stage.values().flatMap { monitor.getActivitiesInStage(it) }
                .filterIsInstance<MainActivity>().distinct().forEach { it.finish() }
        }
        withTimeout(TIMEOUT_MS) {
            while (
                withContext(Dispatchers.Main.immediate) {
                    Stage.values().filter { it != Stage.DESTROYED }
                        .any { monitor.getActivitiesInStage(it).any { activity -> activity is MainActivity } }
                }
            ) {
                delay(POLL_MS)
            }
        }
        awaitProcessLifecycleStopped(TIMEOUT_MS)
        stage("own-activities-destroyed")
    }

    private fun stage(label: String) {
        val receipt = JSONObject()
            .put("fixtureId", fixtureId)
            .put("stage", label)
            .put("elapsedRealtimeMs", android.os.SystemClock.elapsedRealtime())
            .put("floodCalls", recording.floodCalls.get())
            .put("otherMethods", recording.otherMethods.toList())
            .put("ambientBatteryReads", recording.batteryReads.get())
            .put("actionBatteryReads", actionBatteryBaseline?.let { recording.batteryReads.get() - it })
        val evidence = File(application.getExternalFilesDir(null), "chat-radio-notification").apply { mkdirs() }
        File(evidence, "$fixtureId-stage-$label.json").writeText(receipt.toString(2))
        println(receipt)
    }

    private suspend fun seed() {
        val data = ChatRadioNotificationData
        val radios = listOf(data.RADIO_A, data.RADIO_B)
        container.seedRustStore(
            devices = radios.map { data.device(it) },
            channels = radios.map { data.channel(it) },
            messages = radios.map { data.message(it) },
        )
        for (radio in radios) {
            container.draftStore.setDraft(
                if (radio == data.RADIO_A) data.DRAFT_A else data.DRAFT_B,
                data.destination(radio).conversationID,
            )
        }
        val savedB = checkNotNull(container.deviceStore.fetchDeviceByRadioId(data.RADIO_B))
        container.preferencesStore.persistLastConnection(
            savedB.id,
            data.RADIO_B,
            data.device(data.RADIO_B).nodeName,
            data.DEVICE_B.value,
        )
        container.activePartitionTracker.refresh()
    }

    private suspend fun launchActivity() = coroutineScope {
        awaitProcessLifecycleStopped(TIMEOUT_MS)
        val foreground = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(TIMEOUT_MS) { container.runtimeChannels.appForegroundEvents.first() }
        }
        instrumentation.targetContext.startActivity(
            Intent(instrumentation.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        foreground.await()
    }

    private fun installReadyGraph() {
        val data = ChatRadioNotificationData
        val host = runBlocking { container.rustRuntimeController.awaitHost() }
        recording.observe(container.appScope, host.events)
        graph = RustHostServices(
            host = host,
            runtime = HostServicesRuntime(
                scope = container.appScope,
                nowEpochSeconds = { System.currentTimeMillis().toDouble() / MILLIS_PER_SECOND },
            ),
        )
        runBlocking {
            graph.activateSession(
                ConnectedRadioIdentity(data.RADIO_B, data.device(data.RADIO_B).publicKey, "Synthetic B radio"),
            )
        }
        container.activeSessionProvider.mutableServices.value = graph
        container.activeSessionProvider.mutableActiveRadioId.value = data.RADIO_B
        container.runtimeChannels.localNodeName.value = data.B_NODE_NAME
        container.runtimeChannels.connectedDefaultFloodScopeName.value = data.B_DEFAULT_SCOPE
        container.runtimeChannels.connectedKnownRegions.value = listOf(data.B_KNOWN_REGION)
        container.runtimeChannels.connectedSupportsUnscopedFloodSend = true
        container.activeSessionProvider.mutableConnectionState.value = RadioConnectionState.Ready(data.DEVICE_B.value)
    }

    private fun installTransportGuards() {
        val refuseLinks = meshLinkFactory(
            ble = { refuseTransport() },
            reconnectBle = { refuseTransport() },
            wifi = { _, _, _ -> refuseTransport() },
        )
        field(AndroidRadioTransport::class.java, "links").set(container.radioTransport, refuseLinks)
    }

    private fun refuseTransport(): Nothing {
        allocations.incrementAndGet()
        error("Physical transport allocation is forbidden in the synthetic chat fixture")
    }

    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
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
        const val TIMEOUT_MS = 8_000L
        const val POLL_MS = 25L
        const val MILLIS_PER_SECOND = 1_000L
        val applicationField = field(MeshCoreApplication::class.java, "appGraph")

        fun field(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    }
}

internal class ChatRadioNotificationSession {
    val floodCalls = AtomicInteger()
    val batteryReads = AtomicInteger()
    val otherCalls = AtomicInteger()
    val otherMethods = CopyOnWriteArrayList<String>()

    fun observe(scope: kotlinx.coroutines.CoroutineScope, events: kotlinx.coroutines.flow.Flow<PushEvent>) {
        scope.launch {
            events.collect { event ->
                when (event) {
                    is PushEvent.MeshBattery -> batteryReads.incrementAndGet()
                    is PushEvent.MeshTraceData,
                    is PushEvent.TraceSnrObserved,
                    is PushEvent.MeshDiscoverResponse,
                    is PushEvent.RxLogEntryRecorded,
                    -> {
                        otherCalls.incrementAndGet()
                        otherMethods.add(event::class.simpleName ?: "Unknown")
                    }
                    else -> Unit
                }
            }
        }
    }
}

internal class ChatRadioNotificationUi(private val stage: (String) -> Unit) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    fun tapPostedBody() {
        assertTrue(
            instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS),
        )
        var body: AccessibilityNodeInfo? = null
        await("synthetic notification body visible in SystemUI") {
            body = find { it.text?.toString() == ChatRadioNotificationData.NOTIFICATION_BODY }
            body != null
        }
        val observedBody = checkNotNull(body)
        assertEquals("com.android.systemui", observedBody.packageName?.toString())
        var clickable: AccessibilityNodeInfo? = observedBody
        while (clickable != null && !clickable.isClickable) clickable = clickable.parent
        assertTrue("SystemUI body has a clickable notification ancestor", clickable != null)
        assertTrue(checkNotNull(clickable).performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    fun assertThread(history: String, draft: String, sendLabel: String, enabled: Boolean) {
        var previous: ThreadSnapshot? = null
        var observed = ThreadSnapshot.EMPTY
        var accepted: ThreadSnapshot? = null
        runBlocking {
            withTimeoutOrNull(TIMEOUT_MS) {
                while (true) {
                    observed = threadSnapshot(history, draft, sendLabel)
                    if (observed.matches(enabled) && observed == previous) {
                        accepted = observed
                        break
                    }
                    previous = observed.takeIf { it.matches(enabled) }
                    delay(POLL_MS)
                }
            }
        }
        val captured = accepted ?: observed
        val owner = "own-debug-${captured.ownDebugPackage}"
        val content = "history-${captured.historyVisible}-draft-${captured.draftVisible}"
        val send = "send-present-${captured.sendPresent}-send-${captured.sendEnabled}"
        stage("ui-$owner-$content-$send")
        assertTrue("actual AppRoot exposes cached history, draft and expected composer readiness", accepted != null)
        assertTrue(captured.ownDebugPackage)
        assertTrue(captured.historyVisible)
        assertTrue(captured.draftVisible)
        assertTrue(captured.sendPresent)
        assertEquals(enabled, captured.sendEnabled)
    }

    private fun threadSnapshot(history: String, draft: String, sendLabel: String): ThreadSnapshot {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return ThreadSnapshot.EMPTY
        var historyVisible = false
        var draftVisible = false
        var sendPresent = false
        var sendEnabled: Boolean? = null
        val remaining = ArrayDeque<AccessibilityNodeInfo>()
        remaining.add(root)
        while (remaining.isNotEmpty()) {
            val node = remaining.removeFirst()
            if (node.text?.toString()?.contains(history) == true) historyVisible = true
            if (node.text?.toString() == draft && node.isEditable) draftVisible = true
            if (node.contentDescription?.toString() == sendLabel) {
                sendPresent = true
                sendEnabled = node.isEnabled
            }
            for (index in 0 until node.childCount) node.getChild(index)?.let(remaining::addLast)
        }
        return ThreadSnapshot(
            ownDebugPackage = root.packageName?.toString() == DEBUG_PACKAGE,
            historyVisible = historyVisible,
            draftVisible = draftVisible,
            sendPresent = sendPresent,
            sendEnabled = sendEnabled,
        )
    }

    private fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        val remaining = ArrayDeque<AccessibilityNodeInfo>()
        remaining.add(root)
        while (remaining.isNotEmpty()) {
            val node = remaining.removeFirst()
            if (predicate(node)) return node
            for (index in 0 until node.childCount) node.getChild(index)?.let(remaining::addLast)
        }
        return null
    }

    private fun await(description: String, predicate: () -> Boolean) {
        val satisfied = runBlocking {
            withTimeoutOrNull(TIMEOUT_MS) {
                while (!predicate()) delay(POLL_MS)
                true
            } ?: false
        }
        assertTrue(description, satisfied)
    }

    private data class ThreadSnapshot(
        val ownDebugPackage: Boolean,
        val historyVisible: Boolean,
        val draftVisible: Boolean,
        val sendPresent: Boolean,
        val sendEnabled: Boolean?,
    ) {
        fun matches(enabled: Boolean): Boolean {
            if (!ownDebugPackage || !historyVisible || !draftVisible) return false
            return sendPresent && sendEnabled == enabled
        }

        companion object {
            val EMPTY = ThreadSnapshot(false, false, false, false, null)
        }
    }

    private companion object {
        const val TIMEOUT_MS = 8_000L
        const val POLL_MS = 25L
        const val DEBUG_PACKAGE = "one.meshcore.app.debug"
    }
}
