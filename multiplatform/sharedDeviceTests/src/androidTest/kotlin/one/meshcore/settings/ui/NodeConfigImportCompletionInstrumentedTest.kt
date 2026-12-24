package one.meshcore.settings.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.meshLinkFactory
import one.meshcore.core.resources.R
import one.meshcore.model.Uuid
import one.meshcore.rust.TestRustRuntime
import one.meshcore.settings.MeshCoreNodeConfig
import one.meshcore.settings.NodeConfigJson
import one.meshcore.settings.NodeConfigService
import one.meshcore.testing.testDeviceDto
import one.meshcore.transport.MeshLink
import one.meshcore.transport.MeshLinkListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class NodeConfigImportCompletionInstrumentedTest {
    @get:Rule
    val compose = createComposeRule()
    private val fixture = NodeConfigImportLifetimeFixture()
    private var evidenceName = "setup"

    @After
    fun tearDown() {
        val sessions = listOf(fixture.session, fixture.replacementSession)
        val jobs = sessions.flatMap { it.nameWriteJobs }
        jobs.forEach { it.cancel() }
        sessions.forEach { it.nameReply.cancel() }
        try {
            compose.waitUntil(TIMEOUT_MS) { jobs.all { it.isCompleted } }
            sessions.forEach {
                assertEquals(it.requestedNames.size, it.completedWrites + it.cancelledWrites)
            }
            File(evidenceDirectory(), "$evidenceName-teardown.txt").writeText(
                "jobs=${jobs.size} completedJobs=${jobs.count { it.isCompleted }} " +
                    "cancelledJobs=${jobs.count { it.isCancelled }} " +
                    "writes=${fixture.session.requestedNames.size} " +
                    "completed=${fixture.session.completedWrites} cancelled=${fixture.session.cancelledWrites}",
            )
        } finally {
            fixture.cancelOwnerScope(compose)
        }
    }

    @Test
    fun completedWriteShowsSuccessOnReplacementMountAndRefreshesOnce() {
        evidenceName = "success-remount"
        beginHeldApply()
        remount()
        compose.runOnIdle { fixture.session.nameReply.complete(Unit) }
        assertSuccess(expectedWrites = 1, expectedCancelled = 0)
        capture(evidenceName)
    }

    @Test
    fun replacementMountCancelsOriginalWriteAndRetryStartsOnlyOneFreshWrite() {
        evidenceName = "cancel-retry"
        beginHeldApply()
        val first = checkNotNull(fixture.session.nameWriteJob)
        remount()
        compose.onNodeWithText(fixture.labels.cancel).assertIsDisplayed().performClick()
        compose.waitUntil(TIMEOUT_MS) { first.isCompleted }
        awaitVisible(fixture.labels.cancelled)
        compose.runOnIdle {
            assertTrue(first.isCancelled)
            assertEquals(1, fixture.session.cancelledWrites)
            assertEquals(0, fixture.session.completedWrites)
            assertEquals(0, fixture.refreshCalls)
            fixture.session.prepareNextWrite()
        }
        confirmApply()
        compose.waitUntil(TIMEOUT_MS) { fixture.session.nameEntered.isCompleted }
        compose.runOnIdle {
            assertNotSame(first, fixture.session.nameWriteJob)
            assertEquals(2, fixture.session.requestedNames.size)
            assertEquals(1, fixture.pickCalls)
            assertEquals(0, fixture.refreshCalls)
        }
        remount()
        compose.onNodeWithText(fixture.labels.cancel).assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText(fixture.labels.selectFile).assertDoesNotExist()
        compose.runOnIdle { fixture.session.nameReply.complete(Unit) }
        assertSuccess(expectedWrites = 2, expectedCancelled = 1)
        capture(evidenceName)
    }

    @Test
    fun serviceReplacementBetweenPreviewAndConfirmationRefusesEveryWrite() {
        evidenceName = "stale-confirmation"
        renderAndPick()
        compose.onNodeWithText(fixture.labels.apply).assertIsEnabled().performClick()
        awaitVisible(fixture.labels.confirmTitle)
        compose.runOnIdle { fixture.currentService.value = fixture.replacementService }
        compose.waitForIdle()
        confirmDialog()
        awaitVisible(fixture.labels.genericError)
        compose.runOnIdle {
            assertEquals(0, fixture.session.requestedNames.size)
            assertEquals(0, fixture.replacementSession.requestedNames.size)
            assertEquals(0, fixture.replacementSession.selfReads)
            assertEquals(0, fixture.replacementSession.capabilityReads)
            assertEquals(0, fixture.refreshCalls)
        }
        compose.onNodeWithText(fixture.labels.success).assertDoesNotExist()
        capture(evidenceName)
    }

    @Test
    fun radioPartitionChangeAfterConfirmationKeepsSameServiceWriteValid() {
        evidenceName = "partition-change"
        beginHeldApply()
        compose.runOnIdle { fixture.currentRadio.value = NodeConfigImportLifetimeFixture.REPLACEMENT_RADIO }
        remount()
        compose.runOnIdle {
            assertEquals(0, fixture.session.cancelledWrites)
            assertTrue(checkNotNull(fixture.session.nameWriteJob).isActive)
            fixture.session.nameReply.complete(Unit)
        }
        assertSuccess(expectedWrites = 1, expectedCancelled = 0)
        capture(evidenceName)
    }

    @Test
    fun replacementAfterWriteBeginsReportsPartialCancellationWithoutReplacementWritesOrRefresh() {
        evidenceName = "replacement-after-write"
        beginHeldApply()
        val original = checkNotNull(fixture.session.nameWriteJob)
        val applyJob = checkNotNull(fixture.workspace.confirmedState?.importJob)
        compose.runOnIdle { fixture.currentService.value = fixture.replacementService }
        remount()
        compose.onNodeWithText(fixture.labels.cancel).assertIsDisplayed().assertIsEnabled()
        compose.runOnIdle {
            assertTrue(original.isActive)
            assertEquals(0, fixture.session.cancelledWrites)
            assertEquals(0, fixture.replacementSession.requestedNames.size)
            fixture.session.nameReply.complete(Unit)
        }
        compose.waitUntil(TIMEOUT_MS) { applyJob.isCompleted }
        awaitVisible(fixture.labels.cancelledPartial)
        compose.runOnIdle {
            assertTrue(original.isCompleted)
            assertTrue(applyJob.isCancelled)
            assertEquals(1, fixture.session.completedWrites)
            assertEquals(0, fixture.session.cancelledWrites)
            assertEquals(1, fixture.session.requestedNames.size)
            assertEquals(0, fixture.replacementSession.requestedNames.size)
            assertEquals(0, fixture.replacementSession.selfReads)
            assertEquals(0, fixture.replacementSession.capabilityReads)
            assertEquals(0, fixture.refreshCalls)
            assertFalse(checkNotNull(fixture.workspace.confirmedState).importComplete)
        }
        compose.onNodeWithText(fixture.labels.success).assertDoesNotExist()
        capture(evidenceName)
    }

    private fun beginHeldApply() {
        renderAndPick()
        confirmApply()
        compose.waitUntil(TIMEOUT_MS) { fixture.session.nameEntered.isCompleted }
        compose.onNodeWithText(fixture.labels.cancel).assertIsDisplayed().assertIsEnabled()
        compose.runOnIdle {
            assertEquals(listOf(NodeConfigImportLifetimeFixture.IMPORTED_NAME), fixture.session.requestedNames)
            assertEquals(0, fixture.refreshCalls)
            assertFalse(fixture.session.nameReply.isCompleted)
        }
    }

    private fun renderAndPick() {
        compose.setContent { fixture.Content() }
        compose.waitForIdle()
        compose.onNodeWithText(fixture.labels.selectFile).assertIsDisplayed().performClick()
        awaitVisible(fixture.labels.importedName)
        compose.runOnIdle {
            assertEquals(1, fixture.pickCalls)
            assertEquals(0, fixture.session.requestedNames.size)
        }
    }

    private fun confirmApply() {
        compose.onNodeWithText(fixture.labels.apply).assertIsEnabled().performClick()
        awaitVisible(fixture.labels.confirmTitle)
        confirmDialog()
    }

    private fun confirmDialog() =
        compose.onNode(hasText(fixture.labels.apply) and hasAnyAncestor(isDialog())).performClick()

    private fun remount() {
        compose.runOnIdle { fixture.shown.value = false }
        compose.waitForIdle()
        compose.onNodeWithTag(NodeConfigImportLifetimeFixture.MOUNT_TAG).assertDoesNotExist()
        compose.runOnIdle {
            fixture.mount.value += 1
            fixture.shown.value = true
        }
        compose.waitForIdle()
        compose.onNodeWithTag(NodeConfigImportLifetimeFixture.MOUNT_TAG).assertExists()
    }

    private fun assertSuccess(expectedWrites: Int, expectedCancelled: Int) {
        awaitVisible(fixture.labels.success)
        compose.runOnIdle {
            assertEquals(expectedWrites, fixture.session.requestedNames.size)
            assertEquals(expectedCancelled, fixture.session.cancelledWrites)
            assertEquals(1, fixture.session.completedWrites)
            assertEquals(1, fixture.refreshCalls)
            assertEquals(0, fixture.replacementSession.requestedNames.size)
            assertTrue(checkNotNull(fixture.workspace.confirmedState).importComplete)
        }
        compose.onNodeWithText(fixture.labels.cancel).assertDoesNotExist()
    }

    private fun awaitVisible(label: String) {
        compose.waitUntil(TIMEOUT_MS) {
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(label).assertIsDisplayed()
    }

    private fun capture(name: String) {
        val directory = evidenceDirectory()
        File(directory, "$name.txt").writeText(compose.onRoot().printToString())
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(directory, "$name.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, it))
        }
    }

    private fun evidenceDirectory(): File {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return File(checkNotNull(context.getExternalFilesDir(null)), EVIDENCE_DIRECTORY).apply { mkdirs() }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val PNG_QUALITY = 100
        const val EVIDENCE_DIRECTORY = "node-config-import-lifetime"
    }
}

internal class NodeConfigImportLifetimeFixture {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val workspace = NodeConfigImportWorkspace(scope)
    val session = NodeConfigImportLifetimeSession(ioScope, PUBLIC_KEY)
    private val runtime = TestRustRuntime(
        prefix = "mc1-node-config-import-",
        initialDevices = listOf(
            testDeviceDto(
                id = DEVICE_ID,
                radioID = RADIO,
                publicKey = PUBLIC_KEY,
                nodeName = NodeConfigImportLifetimeSession.CURRENT_NAME,
                isActive = true,
            ),
        ),
    )
    private val manager = AndroidRadioTransport(
        scope = ioScope,
        links = meshLinkFactory(
            ble = { error("unexpected BLE") },
            wifi = { _, _, _ -> session },
        ),
        nowEpochSeconds = { 1_700_000_000.0 },
        rustHostProvider = runtime.hostProvider,
        rustBridgeProvider = runtime.bridgeProvider,
    )
    val service = NodeConfigService(runtime.host)

    val replacementSession = NodeConfigImportLifetimeSession(ioScope, REPLACEMENT_PUBLIC_KEY)
    private val replacementRuntime = TestRustRuntime(
        prefix = "mc1-node-config-import-replacement-",
        initialDevices = listOf(
            testDeviceDto(
                id = REPLACEMENT_DEVICE_ID,
                radioID = REPLACEMENT_RADIO,
                publicKey = REPLACEMENT_PUBLIC_KEY,
                nodeName = NodeConfigImportLifetimeSession.CURRENT_NAME,
                isActive = true,
            ),
        ),
    )
    private val replacementManager = AndroidRadioTransport(
        scope = ioScope,
        links = meshLinkFactory(
            ble = { error("unexpected BLE") },
            wifi = { _, _, _ -> replacementSession },
        ),
        nowEpochSeconds = { 1_700_000_000.0 },
        rustHostProvider = replacementRuntime.hostProvider,
        rustBridgeProvider = replacementRuntime.bridgeProvider,
    )
    val replacementService = NodeConfigService(replacementRuntime.host)

    val currentService = mutableStateOf(service)
    val currentRadio = mutableStateOf(RADIO)
    val shown = mutableStateOf(true)
    val replacementShown = mutableStateOf(false)
    val mount = mutableStateOf(0)
    val serviceAvailable = mutableStateOf(true)
    var pendingPick: CompletableDeferred<String?>? = null
    var pickJob: Job? = null
    var pickCalls = 0
    var refreshCalls = 0
    val labels = Labels()
    private val json = NodeConfigJson.encode(MeshCoreNodeConfig(name = IMPORTED_NAME))

    init {
        runBlocking {
            manager.connectWifi("127.0.0.1", 5000)
            replacementManager.connectWifi("127.0.0.1", 5001)
        }
        session.trackReads = true
        replacementSession.trackReads = true
        session.activeImportJobProvider = { workspace.confirmedState?.importJob }
        replacementSession.activeImportJobProvider = { workspace.confirmedState?.importJob }
    }

    fun cancelOwnerScope(compose: ComposeContentTestRule) {
        scope.cancel()
        compose.waitUntil(CLEANUP_TIMEOUT_MS) { checkNotNull(scope.coroutineContext[Job]).isCompleted }
        ioScope.cancel()
        runtime.close()
        replacementRuntime.close()
    }

    @Composable
    fun Content() {
        labels.selectFile = stringResource(R.string.settings_config_import_select_file)
        labels.apply = stringResource(R.string.settings_config_import_apply_button_overwrite)
        labels.confirmTitle = stringResource(R.string.settings_config_import_confirm_title_overwrite)
        labels.cancel = stringResource(R.string.localizable_common_cancel)
        labels.cancelled = stringResource(R.string.settings_config_import_cancelled)
        labels.cancelledPartial = stringResource(R.string.settings_config_import_cancelled_partial)
        labels.genericError = stringResource(R.string.contacts_common_error_occurred)
        labels.invalidFile = stringResource(R.string.android_settings_config_import_error_invalid_file)
        labels.noDevice = stringResource(R.string.settings_device_info_no_device_title)
        labels.currentName = stringResource(
            R.string.settings_config_import_current,
            NodeConfigImportLifetimeSession.CURRENT_NAME,
        )
        labels.success = stringResource(R.string.settings_config_import_import_success)
        labels.importedName = stringResource(R.string.settings_config_import_new, IMPORTED_NAME)
        MaterialTheme {
            if (shown.value) {
                key(mount.value) {
                    ImportPane(MOUNT_TAG)
                }
            }
            if (replacementShown.value) {
                ImportPane(REPLACEMENT_TAG)
            }
        }
    }

    @Composable
    private fun ImportPane(tag: String) {
        Box(Modifier.testTag(tag)) {
            NodeConfigImportScreen(
                nodeConfigService = { currentService.value.takeIf { serviceAvailable.value } },
                radioId = { currentRadio.value },
                deviceNodeName = { NodeConfigImportLifetimeSession.CURRENT_NAME },
                pickJsonFile = {
                    pickCalls += 1
                    pickJob = currentCoroutineContext()[Job]
                    val pending = pendingPick
                    if (pending == null) json else pending.await()
                },
                onImportApplied = { refreshCalls += 1 },
                workspace = workspace,
            )
        }
    }

    class Labels {
        lateinit var selectFile: String
        lateinit var apply: String
        lateinit var confirmTitle: String
        lateinit var cancel: String
        lateinit var cancelled: String
        lateinit var importedName: String
        lateinit var cancelledPartial: String
        lateinit var genericError: String
        lateinit var invalidFile: String
        lateinit var noDevice: String
        lateinit var currentName: String
        lateinit var success: String
    }

    companion object {
        const val MOUNT_TAG = "node-config-import-mount"
        const val REPLACEMENT_TAG = "node-config-import-replacement"
        const val IMPORTED_NAME = "Replacement node"
        val RADIO: Uuid = Uuid.normalized("C01DF100-0000-4000-8000-000000000001")
        val REPLACEMENT_RADIO: Uuid = Uuid.normalized("C01DF100-0000-4000-8000-000000000002")
        private val DEVICE_ID: Uuid = Uuid.normalized("C01DF100-0000-4000-8000-000000000011")
        private val REPLACEMENT_DEVICE_ID: Uuid = Uuid.normalized("C01DF100-0000-4000-8000-000000000012")
        private val PUBLIC_KEY = ByteArray(32) { 0x31 }
        private val REPLACEMENT_PUBLIC_KEY = ByteArray(32) { 0x32 }
        private const val CLEANUP_TIMEOUT_MS = 5_000L
    }
}

internal class NodeConfigImportLifetimeSession(private val scope: CoroutineScope, private val publicKey: ByteArray) :
    MeshLink {
    private val connected = AtomicBoolean(false)
    private val listenerRef = AtomicReference<MeshLinkListener?>(null)
    private val unixSecs: UInt = 1_700_000_000u

    @Volatile var trackReads = false

    @Volatile var currentName = CURRENT_NAME

    @Volatile var activeImportJobProvider: (() -> Job?)? = null

    var nameReply = CompletableDeferred<Unit>()
        private set
    var nameEntered = CompletableDeferred<Unit>()
        private set
    val requestedNames = CopyOnWriteArrayList<String>()
    val nameWriteJobs = CopyOnWriteArrayList<Job>()

    @Volatile var nameWriteJob: Job? = null

    @Volatile var cancelledWrites = 0

    @Volatile var completedWrites = 0

    @Volatile var selfReads = 0

    @Volatile var capabilityReads = 0

    override val isConnected: Boolean get() = connected.get()

    override fun setListener(listener: MeshLinkListener?) {
        listenerRef.set(listener)
    }

    override suspend fun connect() {
        connected.set(true)
    }

    override suspend fun disconnect() {
        connected.set(false)
    }

    fun prepareNextWrite() {
        check(nameWriteJob?.isCompleted == true)
        nameReply = CompletableDeferred()
        nameEntered = CompletableDeferred()
    }

    override suspend fun writeFrame(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return true
        val cmd = bytes[0].toInt() and 0xFF
        if (cmd == 0x08) {
            val name = bytes.copyOfRange(1, bytes.size).decodeToString().trimEnd('\u0000')
            requestedNames += name
            val replyGate = nameReply
            val enteredGate = nameEntered
            val job = scope.launch {
                val thisJob = checkNotNull(currentCoroutineContext()[Job])
                nameWriteJob = thisJob
                nameWriteJobs += thisJob
                val importJob = activeImportJobProvider?.invoke()
                val handle = importJob?.invokeOnCompletion { cause ->
                    if (cause is CancellationException && !replyGate.isCompleted) {
                        thisJob.cancel(cause)
                    }
                }
                enteredGate.complete(Unit)
                try {
                    replyGate.await()
                    currentName = name
                    completedWrites += 1
                    listenerRef.get()?.onReceived(byteArrayOf(0x00))
                } catch (cancelled: CancellationException) {
                    cancelledWrites += 1
                    throw cancelled
                } finally {
                    handle?.dispose()
                }
            }
            nameWriteJob = job
            return true
        }
        val replies = when (cmd) {
            0x01 -> {
                if (trackReads) selfReads += 1
                listOf(buildSelfInfo())
            }
            0x16 -> {
                if (trackReads) capabilityReads += 1
                listOf(buildDeviceInfo())
            }
            0x05 -> listOf(byteArrayOf(0x09) + leU32(unixSecs))
            0x17 -> listOf(byteArrayOf(0x01, 0x01))
            0x04 -> listOf(byteArrayOf(0x02, 0, 0, 0, 0), byteArrayOf(0x04) + leU32(unixSecs))
            0x1F -> {
                val idx = if (bytes.size > 1) bytes[1] else 0
                if (idx == 0.toByte()) {
                    listOf(buildChannelInfo(0, "Public", ByteArray(16) { 0x11 }))
                } else {
                    listOf(buildChannelInfo(idx, "", ByteArray(16)))
                }
            }
            0x0A -> listOf(byteArrayOf(0x0A))
            0x14 -> listOf(byteArrayOf(0x0C) + leU16(4_050u))
            else -> listOf(byteArrayOf(0x00))
        }
        replies.forEach { listenerRef.get()?.onReceived(it) }
        return true
    }

    private fun buildSelfInfo(): ByteArray {
        val nameBytes = currentName.encodeToByteArray()
        val out = ArrayList<Byte>(64 + nameBytes.size)
        out.add(0x05)
        out.add(0x01)
        out.add(22)
        out.add(30)
        publicKey.forEach(out::add)
        repeat(12) { out.add(0) }
        leU32(910_525u).forEach(out::add)
        leU32(62_500u).forEach(out::add)
        out.add(7)
        out.add(5)
        nameBytes.forEach(out::add)
        return out.toByteArray()
    }

    private fun buildDeviceInfo(): ByteArray {
        val out = ArrayList<Byte>(80)
        out.add(0x0D)
        out.add(1)
        out.add(100)
        out.add(4)
        leU32(0u).forEach(out::add)
        fun appendPadded(s: String, len: Int) {
            val raw = s.encodeToByteArray()
            val take = minOf(raw.size, len)
            for (i in 0 until take) out.add(raw[i])
            repeat(len - take) { out.add(0) }
        }
        appendPadded("fixture", 12)
        appendPadded("fixture", 40)
        appendPadded("fixture", 20)
        return out.toByteArray()
    }

    private fun buildChannelInfo(index: Byte, name: String, secret: ByteArray): ByteArray {
        val out = ArrayList<Byte>(50)
        out.add(0x12)
        out.add(index)
        val raw = name.encodeToByteArray()
        val take = minOf(raw.size, 32)
        for (i in 0 until take) out.add(raw[i])
        repeat(32 - take) { out.add(0) }
        secret.forEach(out::add)
        return out.toByteArray()
    }

    private fun leU32(v: UInt): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()

    private fun leU16(v: UShort): ByteArray =
        ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()

    companion object {
        const val CURRENT_NAME = "Original node"
    }
}
