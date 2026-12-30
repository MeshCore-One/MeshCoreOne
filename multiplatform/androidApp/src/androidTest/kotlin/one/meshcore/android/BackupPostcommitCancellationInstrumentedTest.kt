package one.meshcore.android

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Build
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metro.createDynamicGraphFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import one.meshcore.android.BackupPostcommitGate.Stage
import one.meshcore.android.di.AndroidAppGraph
import one.meshcore.android.di.AndroidNotificationActionsController
import one.meshcore.backup.BackupImportResult
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.DraftStore
import one.meshcore.chat.ui.TimestampFormatting
import one.meshcore.connection.lastConnectedRadioId
import one.meshcore.core.resources.R
import one.meshcore.di.AppCoroutineScope
import one.meshcore.di.AppStoragePaths
import one.meshcore.di.DataStoreScope
import one.meshcore.di.IoDispatcher
import one.meshcore.model.Uuid
import one.meshcore.prefs.DataStorePreferencesStore
import one.meshcore.prefs.PreferenceWrite
import one.meshcore.prefs.PreferencesStore
import one.meshcore.session.PlatformShortcutsBridge
import one.meshcore.settings.ui.BackupSettingsScreen
import one.meshcore.settings.ui.BackupSettingsWorkspace
import one.meshcore.testing.backup.writeCompressedBackupJson
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

@RunWith(AndroidJUnit4::class)
class BackupPostcommitCancellationInstrumentedTest {
    @get:Rule val testName = TestName()

    @Test fun preferencesRestoreCancellationReportsCommittedSuccess() = checkPostcommit(
        Stage.PREFERENCES,
        cancel = true,
    )

    @Test fun preferencesRestoreLiveImportReportsSuccess() = checkPostcommit(Stage.PREFERENCES, cancel = false)

    @Test fun postcommitRefreshCancellationReportsCommittedSuccess() = checkPostcommit(Stage.REFRESH, cancel = true)

    @Test fun postcommitRefreshLiveImportReportsSuccess() = checkPostcommit(Stage.REFRESH, cancel = false)

    @Test
    fun beforeAppImportCancellationReportsNoChanges() {
        val fixture = BackupPostcommitFixture(Stage.BEFORE, testName.methodName)
        try {
            fixture.open()
            val before = runBlocking { fixture.graph.rows.snapshot() }
            fixture.start()
            assertFalse(fixture.enteredAppImport)
            fixture.cancel()
            fixture.settle()
            assertEquals(before, runBlocking { fixture.graph.rows.snapshot() })
            val outcome = fixture.ui.visible(fixture.ui.cancelled) &&
                !fixture.ui.visible(fixture.ui.success) &&
                fixture.result == null &&
                !fixture.enteredAppImport
            fixture.record(outcome, committed = false, published = false)
            assertTrue("LAST: pre-entry cancellation is truthful and does not import", outcome)
        } finally {
            fixture.close()
        }
    }

    private fun checkPostcommit(stage: Stage, cancel: Boolean) {
        val fixture = BackupPostcommitFixture(stage, testName.methodName)
        try {
            fixture.open()
            fixture.start()
            assertTrue(fixture.enteredAppImport)
            val committed = runBlocking {
                fixture.graph.rows.snapshot().also {
                    fixture.graph.rows.assertCounts(it, copies = 1)
                    fixture.graph.assertCommittedDraftSafety()
                }
            }
            if (cancel) fixture.cancel()
            fixture.settle()
            assertEquals(committed, runBlocking { fixture.graph.rows.snapshot() })
            runBlocking { fixture.graph.assertCommittedDraftSafety() }
            val published = runBlocking { fixture.graph.publishedDiscover() }
            val outcome = fixture.ui.visible(fixture.ui.success) &&
                !fixture.ui.visible(fixture.ui.cancelled) &&
                fixture.result?.totalInserted == BackupPostcommitRows.INSERTED &&
                published
            fixture.record(outcome, committed = true, published = published)
            assertTrue("LAST: committed import reports success and completes publication", outcome)
        } finally {
            fixture.close()
        }
    }
}

internal class BackupPostcommitFixture(stage: BackupPostcommitGate.Stage, private val name: String) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    val gate = BackupPostcommitGate(stage)
    val graph = BackupPostcommitGraph(gate)
    val ui = BackupPostcommitUi()
    private val workspaceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineName(BackupPostcommitGate.MARKER),
    )
    private val workspace = BackupSettingsWorkspace(workspaceScope)
    private var scenario: ActivityScenario<MainActivity>? = null
    private val output = File(instrumentation.targetContext.getExternalFilesDir(null), "backup-postcommit")
    var result: BackupImportResult? = null
        private set
    var enteredAppImport = false
        private set
    var calls = 0
        private set
    private var workspaceStopped = false

    fun open() {
        runBlocking { ui.loadLabels() }
        graph.open()
        scenario = ActivityScenario.launch(MainActivity::class.java)
        val application = instrumentation.targetContext.applicationContext as MeshCoreApplication
        runBlocking {
            withTimeout(BackupPostcommitGraph.TIMEOUT_MS) {
                application.appGraph.appSessionCoordinator.awaitInitialOfflineData()
            }
        }
        ui.await("Ordinary initial AppRoot rendered before fixture mount") {
            ui.visible(ui.welcome) || ui.visible(ui.chatsTab)
        }
        runBlocking {
            assertEquals(null, application.appGraph.preferencesStore.lastConnectedRadioId())
            assertFalse(application.appGraph.radioTransport.state.value.isConnected)
            BackupPostcommitRows(application.appGraph).assertCounts(
                BackupPostcommitRows(application.appGraph).snapshot(),
                copies = 0,
            )
        }
        check(output.mkdirs() || output.isDirectory)
        scenario?.onActivity { activity ->
            activity.setContent {
                TimestampFormatting {
                    MaterialTheme {
                        BackupSettingsScreen(
                            isRadioConnected = false,
                            workspace = workspace,
                            onImportFile = {
                                val staging = graph.container.rustRuntimeController.stagingDir
                                staging.mkdirs()
                                val archive = File.createTempFile("postcommit-", ".mc1backup", staging)
                                try {
                                    archive.writeCompressedBackupJson(graph.json)
                                    graph.container.rustRuntimeController
                                        .awaitBackupCoordinator()
                                        .stageHandleFromPath(archive.absolutePath)
                                } finally {
                                    archive.delete()
                                }
                            },
                            onImportConfirmed = { staged ->
                                calls += 1
                                gate.origin.complete(currentCoroutineContext().job)
                                try {
                                    gate.hold(BackupPostcommitGate.Stage.BEFORE)
                                    enteredAppImport = true
                                    graph.container.backupCoordinator.importStagedBackup(staged).also {
                                        result = it
                                    }
                                } finally {
                                    gate.callbackReturned.complete(Unit)
                                }
                            },
                        )
                    }
                }
            }
        }
        ui.await("Actual Backup screen mounted") { ui.visible(ui.importFile) }
    }

    fun start() {
        ui.click(ui.importFile)
        ui.await("Actual preview shown") { ui.visible(ui.preview) }
        ui.click(ui.confirm)
        runBlocking { withTimeout(BackupPostcommitGraph.TIMEOUT_MS) { gate.entered.await() } }
        assertEquals(1, calls)
        assertEquals(1, gate.calls)
        assertTrue(runBlocking { gate.origin.await().isActive })
    }

    fun cancel() {
        ui.click(ui.cancel)
        ui.await("Actual UI Cancel targets captured importing Job") {
            gate.origin.isCompleted && runBlocking { gate.origin.await().isCancelled }
        }
    }

    fun settle() {
        gate.release.complete(Unit)
        runBlocking {
            withTimeout(BackupPostcommitGraph.TIMEOUT_MS) {
                gate.origin.await().join()
                gate.returned.await()
                gate.callbackReturned.await()
            }
        }
        ui.await("Backup reaches success or cancellation destination") {
            ui.visible(ui.success) ||
                ui.visible(ui.cancelled)
        }
    }

    fun record(outcome: Boolean, committed: Boolean, published: Boolean) {
        val receipt = JSONObject().put("outcome", outcome).put("committed", committed)
            .put("publishedDiscover", published).put("originCancelled", runBlocking { gate.origin.await().isCancelled })
            .put("originCompleted", runBlocking { gate.origin.await().isCompleted })
            .put("gateReturned", gate.returned.isCompleted).put("callbackReturned", gate.callbackReturned.isCompleted)
            .put("oneImportCallback", calls == 1).put("oneGate", gate.calls == 1)
            .put("returnedAppResult", result != null).put("enteredAppImport", enteredAppImport)
            .put("successVisible", ui.visible(ui.success)).put("cancelledVisible", ui.visible(ui.cancelled))
        File(output, "$name.json").writeText(receipt.toString())
        ui.screenshot(File(output, "$name.png"))
    }

    fun close() {
        gate.release.complete(Unit)
        try {
            stopUiAndOperation()
        } finally {
            try {
                graph.close()
            } finally {
                check(output.mkdirs() || output.isDirectory)
                File(output, "$name-teardown.json").writeText(
                    graph.teardown().put("workspaceStopped", workspaceStopped)
                        .put("activityClosed", scenario == null).toString(),
                )
            }
        }
    }

    private fun stopUiAndOperation() {
        try {
            scenario?.onActivity { it.setContent {} }
        } finally {
            try {
                stopOwnedWorkspace()
            } finally {
                scenario?.close()
                scenario = null
            }
        }
    }

    private fun stopOwnedWorkspace() {
        try {
            runBlocking {
                withTimeout(BackupPostcommitGraph.TIMEOUT_MS) {
                    if (gate.origin.isCompleted) gate.origin.await().cancelAndJoin()
                }
            }
        } finally {
            runBlocking {
                withTimeout(BackupPostcommitGraph.TIMEOUT_MS) { workspaceScope.coroutineContext.job.cancelAndJoin() }
            }
            workspaceStopped = workspaceScope.coroutineContext.job.isCompleted
        }
    }
}

internal class BackupPostcommitGate(val stage: Stage) {
    val origin = CompletableDeferred<Job>()
    val entered = CompletableDeferred<CoroutineContext>()
    val returned = CompletableDeferred<Unit>()
    val callbackReturned = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    private val armed = AtomicBoolean(true)
    var calls = 0
        private set

    suspend fun hold(at: Stage, onCallerCoroutine: Boolean = true) {
        val context = currentCoroutineContext()
        val fromImport = if (onCallerCoroutine) {
            context[CoroutineName]?.name == MARKER
        } else {
            origin.isCompleted && !callbackReturned.isCompleted
        }
        if (at != stage || !fromImport || !armed.compareAndSet(true, false)) return
        check(origin.isCompleted && origin.await().isActive)
        calls += 1
        entered.complete(context)
        try {
            release.await()
        } finally {
            returned.complete(Unit)
        }
    }

    class Preferences(private val delegate: PreferencesStore, private val gate: BackupPostcommitGate) :
        PreferencesStore by delegate {
        override suspend fun putAllIfAbsent(entries: Map<String, PreferenceWrite>): List<String> =
            delegate.putAllIfAbsent(entries).also {
                gate.hold(Stage.PREFERENCES, onCallerCoroutine = false)
            }
    }

    enum class Stage { PREFERENCES, REFRESH, BEFORE }

    companion object {
        const val MARKER = "backup-postcommit-ui-origin"
    }
}

internal class BackupPostcommitGraph(val gate: BackupPostcommitGate) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application = instrumentation.targetContext.applicationContext as MeshCoreApplication
    private val root = File(application.cacheDir, "backup-postcommit-${Uuid.random().value}")
    private var instance: AndroidAppGraph? = null
    private var dataStoreJob: Job? = null
    val container get() = checkNotNull(instance)
    val rows get() = BackupPostcommitRows(container)
    val json = instrumentation.context.assets.open("backup-postcommit.json").bufferedReader().use { it.readText() }
    private val fixtureJson = JSONObject(json)
    private val radio = Uuid.normalized(fixtureJson.getJSONArray("devices").getJSONObject(0).getString("radioID"))
    val target = ChatConversationID.channel(radio, TARGET_CHANNEL_ID)
    val contrast = ChatConversationID.channel(radio, CONTRAST_CHANNEL_ID)
    var containerStopped = false
        private set
    var dataStoreStopped = false
        private set
    var databaseClosed = false
        private set
    var rootAbsent = false
        private set

    fun open() {
        assertEquals(BackupPostcommitUi.DEBUG_PACKAGE, application.packageName)
        assertTrue(root.mkdirs())
        instrumentation.runOnMainSync {
            instance = createDynamicGraphFactory<AndroidAppGraph.Factory>(
                BackupPostcommitTestBindings(gate),
            ).create(IsolatedContext(application, root))
        }
        assertNotSame(application.appGraph, container)
        assertNotSame(application.appGraph.preferencesStore, container.preferencesStore)
        dataStoreJob = container.dataStoreScope.coroutineContext.job
        assertNotSame(container.appScope.coroutineContext.job, dataStoreJob)
        assertNotSame(application.appGraph.appScope.coroutineContext.job, dataStoreJob)
        runBlocking {
            withTimeout(TIMEOUT_MS) {
                container.appSessionCoordinator.awaitInitialOfflineData()
                assertFalse(container.radioTransport.state.value.isConnected)
                assertEquals(null, container.radioTransport.services)
                assertEquals(null, container.preferencesStore.lastConnectedRadioId())
                rows.assertCounts(rows.snapshot(), copies = 0)
                container.draftStore.setDraft(TARGET_DRAFT, target)
                container.draftStore.setDraft(CONTRAST_DRAFT, contrast)
            }
        }
    }

    suspend fun assertCommittedDraftSafety() {
        val durable = DraftStore.create(container.preferencesStore)
        assertEquals(TARGET_DRAFT, durable.draft(target))
        assertEquals(CONTRAST_DRAFT, durable.draft(contrast))
        assertTrue(container.deviceStore.fetchDevices().all { it.endpoints.isEmpty() })
        container.withRustSqliteSnapshot(defaultIfMissing = { error("Rust SQLite file missing") }) { db ->
            db.rawQuery("SELECT COUNT(*) FROM messages WHERE direction_raw_value != 0", null).use { c ->
                assertTrue(c.moveToFirst() && c.getInt(0) == 0)
            }
            db.rawQuery("SELECT COUNT(*) FROM room_messages WHERE author_kind = 'self_local'", null).use { c ->
                assertTrue(c.moveToFirst() && c.getInt(0) == 0)
            }
        }
    }

    suspend fun publishedDiscover(): Boolean {
        val expectedNode = fixtureJson.getJSONArray("discoveredNodes").getJSONObject(0)
        val expectedRadioId = Uuid.normalized(expectedNode.getString("radioID"))
        val expectedPublicKey = Base64.decode(expectedNode.getString("publicKey"), Base64.DEFAULT)
        val expectedName = expectedNode.getString("name")
        val actual = container.discoveredNodeStore.list(expectedRadioId).singleOrNull() ?: return false
        return actual.radioID == expectedRadioId &&
            actual.publicKey.contentEquals(expectedPublicKey) &&
            actual.name == expectedName
    }

    fun close() {
        gate.release.complete(Unit)
        try {
            stopContainer()
        } finally {
            try {
                stopDataStore()
            } finally {
                closeFiles()
            }
        }
    }

    private fun stopContainer() {
        val value = instance ?: return
        stopContainerScope(value)
    }

    private fun stopContainerScope(value: AndroidAppGraph) {
        runBlocking { withTimeout(TIMEOUT_MS) { value.appScope.coroutineContext.job.cancelAndJoin() } }
        containerStopped = value.appScope.coroutineContext.job.isCompleted
        check(containerStopped)
    }

    private fun stopDataStore() {
        val job = dataStoreJob ?: return
        runBlocking { withTimeout(TIMEOUT_MS) { job.cancelAndJoin() } }
        dataStoreStopped = job.isCompleted
        check(dataStoreStopped)
    }

    private fun closeFiles() {
        try {
            instance?.rustRuntimeController?.close()
            databaseClosed = instance != null
        } finally {
            val removed = root.deleteRecursively()
            rootAbsent = !root.exists()
            check(removed && rootAbsent)
        }
    }

    fun teardown(): JSONObject = JSONObject().put("containerScopeStopped", containerStopped)
        .put("isolatedDataStoreScopeStopped", dataStoreStopped).put("databaseClosed", databaseClosed)
        .put("ownedRootAbsent", rootAbsent).put("radioOrSessionOpened", false)

    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = directory("files")
        override fun getCacheDir(): File = directory("cache")
        override fun getNoBackupFilesDir(): File = directory("nobackup")
        override fun getDataDir(): File = root
        override fun getDatabasePath(name: String): File = File(directory("databases"), name)
        private fun directory(name: String): File = File(root, name).apply { mkdirs() }
    }

    companion object {
        const val TIMEOUT_MS = 15_000L
        private val TARGET_CHANNEL_ID = Uuid.normalized("C0000000-0000-0000-0000-0000000000AA")
        private val CONTRAST_CHANNEL_ID = Uuid.normalized("C0000000-0000-0000-0000-0000000000BB")
        private const val TARGET_DRAFT = "Synthetic affected-slot draft"
        private const val CONTRAST_DRAFT = "Synthetic unrelated draft"
    }
}

@BindingContainer
internal class BackupPostcommitTestBindings(private val gate: BackupPostcommitGate) {
    @Provides
    @SingleIn(AppScope::class)
    fun providePreferencesStore(
        paths: AppStoragePaths,
        @AppCoroutineScope appScope: CoroutineScope,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        @DataStoreScope dataStoreScope: CoroutineScope,
    ): PreferencesStore = BackupPostcommitGate.Preferences(
        delegate = DataStorePreferencesStore.atPath(
            producePath = { paths.preferencesPath },
            cleanupScope = appScope,
            cleanupDispatcher = ioDispatcher,
            dataStoreScope = dataStoreScope,
        ),
        gate = gate,
    )

    @Provides
    @SingleIn(AppScope::class)
    fun providePlatformShortcutsBridge(
        notificationActions: Lazy<AndroidNotificationActionsController>,
    ): PlatformShortcutsBridge = object : PlatformShortcutsBridge {
        override suspend fun refreshSendMessageShortcuts() {
            gate.hold(Stage.REFRESH)
            notificationActions.value.refreshSendMessageShortcuts()
        }

        override suspend fun removeRadioShortcuts(radioId: Uuid, fallbackShortcutIds: List<String>) =
            notificationActions.value.shortcutCoordinator.removeLongLivedShortcutsForRadio(
                radioId,
                fallbackShortcutIds,
            )
    }
}

internal class BackupPostcommitRows(val graph: AndroidAppGraph) {
    suspend fun snapshot(): Map<String, List<Map<String, Any?>>> =
        graph.withRustSqliteSnapshot(defaultIfMissing = { TABLES.associateWith { emptyList() } }) { db ->
            TABLES.associateWith { table ->
                val orderBy = if (table == "radios") "radio_id" else "id"
                db.rawQuery("SELECT * FROM $table ORDER BY $orderBy", null).use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) {
                            add(
                                (0 until cursor.columnCount).associate { index ->
                                    val type = cursor.getType(index)
                                    val value: Any? = when (type) {
                                        android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                                        android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
                                        android.database.Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
                                        android.database.Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(index).toList()
                                        android.database.Cursor.FIELD_TYPE_NULL -> null
                                        else -> error("Unexpected SQLite type $type")
                                    }
                                    cursor.getColumnName(index) to (type to value)
                                },
                            )
                        }
                    }
                }
            }
        }

    fun assertCounts(snapshot: Map<String, List<Map<String, Any?>>>, copies: Int) {
        for (table in TABLES) {
            val expected = when (table) {
                "pending_sends", "remote_admin_targets" -> 0
                "messages" -> copies * MESSAGES
                else -> copies
            }
            assertEquals(table, expected, snapshot.getValue(table).size)
        }
    }

    companion object {
        const val INSERTED = 13
        private const val MESSAGES = 2
        private val TABLES = listOf(
            "radios", "contacts", "channels", "messages", "reactions", "message_repeats",
            "room_memberships", "remote_admin_targets",
            "room_messages", "saved_trace_paths", "blocked_channel_senders", "node_status_snapshots",
            "discovered_nodes", "trace_path_runs", "pending_sends",
        )
    }
}

internal class BackupPostcommitUi {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    lateinit var welcome: String
    lateinit var chatsTab: String
    lateinit var importFile: String
    lateinit var preview: String
    lateinit var confirm: String
    lateinit var cancel: String
    lateinit var cancelled: String
    lateinit var success: String

    suspend fun loadLabels() {
        welcome = ApplicationProvider.getApplicationContext<Context>().getString(R.string.onboarding_welcome_title)
        chatsTab = ApplicationProvider.getApplicationContext<Context>().getString(R.string.localizable_tabs_chats)
        importFile =
            ApplicationProvider.getApplicationContext<Context>().getString(R.string.settings_backup_import_title)
        preview =
            ApplicationProvider.getApplicationContext<Context>().getString(
                R.string.settings_backup_import_preview_title,
            )
        confirm =
            ApplicationProvider.getApplicationContext<Context>().getString(
                R.string.settings_backup_import_preview_button,
            )
        cancel =
            ApplicationProvider.getApplicationContext<Context>().getString(
                R.string.settings_backup_import_preview_cancel,
            )
        cancelled =
            ApplicationProvider.getApplicationContext<Context>().getString(
                R.string.settings_backup_import_cancelled_title,
            )
        success =
            ApplicationProvider.getApplicationContext<Context>().getString(
                R.string.settings_backup_import_success_title,
            )
    }

    fun visible(text: String): Boolean = find { it.isVisibleToUser && it.text?.toString() == text } != null

    fun await(description: String, predicate: () -> Boolean) {
        val satisfied = runBlocking {
            withTimeoutOrNull(TIMEOUT_MS) {
                while (!predicate()) delay(POLL_MS)
                true
            } ?: false
        }
        assertTrue(description, satisfied)
    }

    fun click(text: String) {
        await("Visible clickable backup control") {
            var node = find { it.isVisibleToUser && it.text?.toString() == text }
            while (node != null && !node.isClickable) node = node.parent
            node?.let { it.isEnabled && it.performAction(AccessibilityNodeInfo.ACTION_CLICK) } == true
        }
    }

    fun screenshot(file: File) {
        checkNotNull(instrumentation.uiAutomation.takeScreenshot()).let { bitmap ->
            try {
                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, it)) }
            } finally {
                bitmap.recycle()
            }
        }
    }

    private fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        val automation = instrumentation.uiAutomation
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) automation.clearCache()
        val root = automation.rootInActiveWindow ?: return null
        val remaining = ArrayDeque<AccessibilityNodeInfo>()
        remaining.add(root)
        while (remaining.isNotEmpty()) {
            val node = remaining.removeFirst()
            if (node.packageName?.toString() == DEBUG_PACKAGE && predicate(node)) return node
            for (index in 0 until node.childCount) node.getChild(index)?.let(remaining::addLast)
        }
        return null
    }

    companion object {
        const val DEBUG_PACKAGE = "one.meshcore.app.debug"
        private const val TIMEOUT_MS = 12_000L
        private const val POLL_MS = 25L
        private const val PNG_QUALITY = 100
    }
}
