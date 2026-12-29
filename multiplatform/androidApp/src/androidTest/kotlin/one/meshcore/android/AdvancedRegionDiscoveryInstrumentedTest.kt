package one.meshcore.android

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.zacsweers.metro.createGraphFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.android.di.AndroidAppGraph
import one.meshcore.channel.RegionDiscoverUiResult
import one.meshcore.connection.AndroidRadioTransport
import one.meshcore.connection.ConnectionIntent
import one.meshcore.connection.RadioConnectionState
import one.meshcore.connection.meshLinkFactory
import one.meshcore.model.Uuid
import one.meshcore.rust.ConnectedRadioIdentity
import one.meshcore.rust.HostServicesRuntime
import one.meshcore.rust.RustHostServices
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class AdvancedRegionDiscoveryInstrumentedTest {
    @Test
    fun discoverySavesDistinctNamesWithoutChangingTheDefault() = withFixture { fixture ->
        val result = RegionDiscoverUiResult.Completed(listOf("Alps", "Alps", ChatRegionOwnerFixture.KEEP_A), false)
        val actual = fixture.onMain {
            fixture.container.radioSettingsController.discoverAndAddKnownRegions { owner ->
                assertSame(fixture.container.radioTransport.services, owner)
                result
            }
        }
        assertEquals(result, actual)
        val expected = originalRegions + "Alps"
        assertEquals(expected, savedRegions(fixture))
        assertEquals(expected, fixture.container.runtimeChannels.connectedKnownRegions.value)
        assertEquals(
            ChatRegionOwnerFixture.REGION_A,
            fixture.container.runtimeChannels.connectedDefaultFloodScopeName.value,
        )
        assertEquals(
            ChatRegionOwnerFixture.REGION_A,
            fixture.container.deviceStore.fetchDeviceByRadioId(
                ChatRadioNotificationData.RADIO_A,
            )!!.defaultFloodScopeName,
        )
        assertTrue(fixture.captured.defaultNames.isEmpty())
        assertBUnchanged(fixture)
    }

    @Test
    fun replacementRadioDiscardsResultsBeforeSaving() = replacement(sameRadio = false)

    @Test
    fun replacementSessionOnSameRadioDiscardsResultsBeforeSaving() = replacement(sameRadio = true)

    @Test
    fun cancellationDoesNotSaveOrPublishCandidates() = withFixture { fixture ->
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val action = fixture.launchAction {
            fixture.container.radioSettingsController.discoverAndAddKnownRegions {
                entered.complete(Unit)
                release.await()
                RegionDiscoverUiResult.Completed(listOf("Alps"), false)
            }
        }
        entered.await()
        action.cancelAndJoin()
        assertEquals(originalRegions, savedRegions(fixture))
        assertEquals(originalRegions, fixture.container.runtimeChannels.connectedKnownRegions.value)
        assertBUnchanged(fixture)
    }

    @Test
    fun unsuccessfulAndEmptyResultsDoNotMutateKnownRegions() = withFixture { fixture ->
        val results = listOf(
            RegionDiscoverUiResult.SendFailed,
            RegionDiscoverUiResult.NoRepeaters,
            RegionDiscoverUiResult.ErrorLoading,
            RegionDiscoverUiResult.Completed(emptyList(), true),
            RegionDiscoverUiResult.Completed(emptyList(), false),
        )
        for (result in results) {
            assertEquals(
                result,
                fixture.onMain { fixture.container.radioSettingsController.discoverAndAddKnownRegions { result } },
            )
            assertEquals(originalRegions, savedRegions(fixture))
            assertEquals(originalRegions, fixture.container.runtimeChannels.connectedKnownRegions.value)
        }
        assertBUnchanged(fixture)
    }

    @Test
    fun discoveryFailurePropagatesWithoutSaving() = withFixture { fixture ->
        val failure = IllegalStateException("Synthetic discovery failure")
        try {
            fixture.onMain { fixture.container.radioSettingsController.discoverAndAddKnownRegions { throw failure } }
            error("Discovery failure must propagate")
        } catch (actual: IllegalStateException) {
            assertSame(failure, actual)
        }
        assertEquals(originalRegions, savedRegions(fixture))
        assertEquals(originalRegions, fixture.container.runtimeChannels.connectedKnownRegions.value)
    }

    @Test
    fun missingDeviceCannotReportSavedRegions() = withFixture { fixture ->
        val deviceA =
            checkNotNull(fixture.container.deviceStore.fetchDeviceByRadioId(ChatRadioNotificationData.RADIO_A))
        fixture.container.deviceStore.deleteDevice(deviceA.radioID)
        val result = RegionDiscoverUiResult.Completed(listOf("Alps"), false)
        var rejected = false
        try {
            fixture.onMain { fixture.container.radioSettingsController.discoverAndAddKnownRegions { result } }
        } catch (_: uniffi.mc1_ffi.FfiException.NotFound) {
            rejected = true
        }
        assertTrue("Missing device must fail saving", rejected)
        assertEquals(originalRegions, fixture.container.runtimeChannels.connectedKnownRegions.value)
        assertBUnchanged(fixture)
    }

    @Test
    fun committedNamesCannotPublishToReplacementRadio() = lateWrite(sameRadio = false)

    @Test
    fun committedNamesCannotPublishToReplacementSessionOnSameRadio() = lateWrite(sameRadio = true)

    private fun lateWrite(sameRadio: Boolean) = withFixture { fixture ->
        val committed = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            val action = fixture.launchAction {
                fixture.container.radioSettingsController.discoverAndAddKnownRegions(
                    onAfterPersist = {
                        committed.complete(Unit)
                        release.await()
                    },
                ) {
                    RegionDiscoverUiResult.Completed(listOf("Alps"), false)
                }
            }
            committed.await()
            assertEquals(originalRegions + "Alps", savedRegions(fixture))
            fixture.replaceOwner(sameRadio)
            release.complete(Unit)
            try {
                fixture.join(action)
                error("A replaced owner must not report success")
            } catch (_: CancellationException) {
            }
            val current = if (sameRadio) ChatRegionOwnerFixture.REPLACEMENT_A else ChatRegionOwnerFixture.REGION_B
            assertEquals(listOf(current), fixture.container.runtimeChannels.connectedKnownRegions.value)
            assertEquals(originalRegions + "Alps", savedRegions(fixture))
            assertBUnchanged(fixture)
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun anOrdinarilyReturnedResultCannotSaveAfterCallerCancellation() = withFixture { fixture ->
        val action = fixture.launchAction {
            fixture.container.radioSettingsController.discoverAndAddKnownRegions {
                currentCoroutineContext().cancel()
                RegionDiscoverUiResult.Completed(listOf("Alps"), false)
            }
        }
        action.join()
        assertTrue(action.isCancelled)
        assertEquals(originalRegions, savedRegions(fixture))
        assertEquals(originalRegions, fixture.container.runtimeChannels.connectedKnownRegions.value)
    }

    private fun replacement(sameRadio: Boolean) = withFixture { fixture ->
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val action = fixture.launchAction {
            fixture.container.radioSettingsController.discoverAndAddKnownRegions {
                entered.complete(Unit)
                release.await()
                RegionDiscoverUiResult.Completed(listOf("Alps"), false)
            }
        }
        entered.await()
        fixture.replaceOwner(sameRadio)
        release.complete(Unit)
        try {
            fixture.join(action)
            error("A replaced owner must not report success")
        } catch (_: CancellationException) {
        }
        assertEquals(originalRegions, savedRegions(fixture))
        val current = if (sameRadio) ChatRegionOwnerFixture.REPLACEMENT_A else ChatRegionOwnerFixture.REGION_B
        assertEquals(listOf(current), fixture.container.runtimeChannels.connectedKnownRegions.value)
        assertBUnchanged(fixture)
    }

    private suspend fun savedRegions(fixture: ChatRegionOwnerFixture): List<String> =
        fixture.container.deviceStore.fetchDeviceByRadioId(ChatRadioNotificationData.RADIO_A)!!.knownRegions

    private suspend fun assertBUnchanged(fixture: ChatRegionOwnerFixture) {
        val device = fixture.container.deviceStore.fetchDeviceByRadioId(ChatRadioNotificationData.RADIO_B)!!
        assertEquals(listOf(ChatRegionOwnerFixture.REGION_B), device.knownRegions)
        assertEquals(ChatRegionOwnerFixture.REGION_B, device.defaultFloodScopeName)
    }

    private fun withFixture(block: suspend (ChatRegionOwnerFixture) -> Unit) = runBlocking {
        val fixture = ChatRegionOwnerFixture()
        try {
            fixture.open()
            withTimeout(ChatRegionOwnerFixture.TIMEOUT_MS) {
                fixture.container.runtimeChannels.connectedKnownRegions.first { it == originalRegions }
                assertEquals(ChatRadioNotificationData.RADIO_A, fixture.container.radioTransport.radioId)
                block(fixture)
            }
            fixture.assertNoPhysicalWork()
        } finally {
            fixture.close()
        }
    }

    private companion object {
        val originalRegions = listOf(ChatRegionOwnerFixture.REGION_A, ChatRegionOwnerFixture.KEEP_A)
    }
}

internal class ChatRegionOwnerFixture {
    private val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        as MeshCoreApplication
    private val root = File(application.cacheDir, "chat-region-owner-${System.nanoTime()}")
    private val graphs = mutableListOf<RustHostServices>()
    private val allocations = AtomicInteger()
    private val committed = CompletableDeferred<Unit>()
    private val releaseCommit = CompletableDeferred<Unit>()
    private var originalDao: Pair<Field, Any>? = null
    lateinit var container: AndroidAppGraph
        private set
    val captured = SessionCalls()
    val replacement = SessionCalls()

    suspend fun open() {
        check(application.packageName == DEBUG_PACKAGE)
        val live = application.appGraph.radioTransport
        check(live.services == null)
        check(field(AndroidRadioTransport::class.java, "link").get(live) == null)
        root.mkdirs()
        onMain {
            container = createGraphFactory<AndroidAppGraph.Factory>().create(IsolatedContext(application, root))
            installTransportGuards()
        }
        container.appSessionCoordinator.awaitInitialOfflineData()
        container.connectionIntentStore.persist(ConnectionIntent.UserDisconnected)
        val data = ChatRadioNotificationData
        container.seedRustStore(
            devices = listOf(
                data.device(data.RADIO_A)
                    .copy(knownRegions = listOf(REGION_A, KEEP_A), defaultFloodScopeName = REGION_A),
                data.device(data.RADIO_B)
                    .copy(knownRegions = listOf(REGION_B), defaultFloodScopeName = REGION_B),
            ),
            channels = listOf(
                data.channel(data.RADIO_A).copy(regionScope = REGION_A),
                data.channel(data.RADIO_B).copy(regionScope = REGION_B),
            ),
        )
        val rustHost = container.rustRuntimeController.awaitHost()
        onMain {
            container.appSessionCoordinator.startRadioSessionObservers()
            installOwner(rustHost, data.RADIO_A, captured, defaultName = null, known = emptyList())
        }
        withTimeout(TIMEOUT_MS) {
            container.runtimeChannels.connectedDefaultFloodScopeName.first { it == REGION_A }
        }
        onMain {
            container.runtimeChannels.connectedSupportsUnscopedFloodSend = true
        }
    }

    suspend fun awaitCommitted() = withTimeout(TIMEOUT_MS) { committed.await() }

    fun release() {
        releaseCommit.complete(Unit)
    }

    suspend fun replaceOwner(sameRadio: Boolean) {
        val rustHost = container.rustRuntimeController.awaitHost()
        onMain {
            val radio = if (sameRadio) ChatRadioNotificationData.RADIO_A else ChatRadioNotificationData.RADIO_B
            val region = if (sameRadio) REPLACEMENT_A else REGION_B
            installOwner(rustHost, radio, replacement, region, listOf(region))
        }
    }

    suspend fun launchAction(action: suspend () -> Unit): Deferred<Unit> = onMain {
        container.appScope.async(start = CoroutineStart.UNDISPATCHED) { action() }
    }

    suspend fun join(action: Deferred<Unit>) = withTimeout(TIMEOUT_MS) { action.await() }

    suspend fun assertNoPhysicalWork() {
        check(allocations.get() == 0)
        check(captured.otherCalls.get() == 0 && replacement.otherCalls.get() == 0)
        check(container.queryRustTableCount("messages") == 0)
        check(container.queryRustTableCount("pending_sends") == 0)
        val receipt = JSONObject()
            .put("fixture", "synthetic late Rust owner")
            .put("committedWriteReached", committed.isCompleted)
            .put("transportAllocations", allocations.get())
            .put("capturedBatteryReads", captured.batteryReads.get())
            .put("replacementBatteryReads", replacement.batteryReads.get())
            .put("otherCapturedCommands", captured.otherCalls.get())
            .put("otherReplacementCommands", replacement.otherCalls.get())
            .put("capturedDefaultWrites", captured.defaultNames.size)
            .put("replacementDefaultWrites", replacement.defaultNames.size)
            .put("capturedFloodWrites", captured.floodTexts.size)
            .put("replacementFloodWrites", replacement.floodTexts.size)
        println(receipt)
    }

    suspend fun close() {
        releaseCommit.complete(Unit)
        try {
            if (::container.isInitialized) {
                originalDao = null
                onMain {
                    container.activeSessionProvider.mutableServices.value = null
                    container.activeSessionProvider.mutableActiveRadioId.value = null
                    withTimeout(TIMEOUT_MS) {
                        for (graph in graphs) graph.deactivateSession()
                        container.appScope.coroutineContext[Job]?.cancelAndJoin()
                    }
                }
            }
        } finally {
            if (::container.isInitialized) container.rustRuntimeController.close()
            root.deleteRecursively()
        }
    }

    suspend fun <T> onMain(action: suspend () -> T): T = withContext(Dispatchers.Main.immediate) { action() }

    private fun installOwner(
        rustHost: one.meshcore.rust.RustRuntimeHost,
        radio: Uuid,
        calls: SessionCalls,
        defaultName: String?,
        known: List<String>,
    ) {
        val data = ChatRadioNotificationData
        val graph = RustHostServices(
            host = rustHost,
            runtime = HostServicesRuntime(
                scope = container.appScope,
                nowEpochSeconds = { NOW_SECONDS },
            ),
        )
        runBlocking {
            graph.activateSession(
                ConnectedRadioIdentity(radio, data.device(radio).publicKey, data.device(radio).nodeName),
            )
        }
        graphs += graph
        container.activeSessionProvider.mutableServices.value = graph
        container.activeSessionProvider.mutableActiveRadioId.value = radio
        container.activeSessionProvider.mutableConnectionState.value =
            RadioConnectionState.Ready(data.device(radio).radioID.value)
        container.runtimeChannels.connectedDefaultFloodScopeName.value = defaultName
        container.runtimeChannels.connectedKnownRegions.value = known
        container.runtimeChannels.connectedSupportsUnscopedFloodSend = true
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
        error("Physical transport allocation is forbidden in the region-owner fixture")
    }

    class SessionCalls {
        val defaultNames = mutableListOf<String>()
        val defaultReads = AtomicInteger()
        val floodTexts = mutableListOf<String>()
        val batteryReads = AtomicInteger()
        val otherCalls = AtomicInteger()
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

    companion object {
        const val REGION_A = "Synthetic A removed default"
        const val KEEP_A = "Synthetic A retained region"
        const val REGION_B = "Synthetic B untouched default"
        const val REPLACEMENT_A = "Synthetic new A untouched default"
        const val LOCAL_SCOPE = "Synthetic A local choice"
        const val TIMEOUT_MS = 8_000L
        private const val DEBUG_PACKAGE = "one.meshcore.app.debug"
        private const val NOW_SECONDS = 1_800_000_000.0

        private fun field(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    }
}
