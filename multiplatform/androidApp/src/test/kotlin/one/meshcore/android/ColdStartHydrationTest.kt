package one.meshcore.android

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.test.core.app.ApplicationProvider
import dev.zacsweers.metro.createGraphFactory
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import one.meshcore.android.di.AndroidAppGraph
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.DeviceDto
import one.meshcore.connection.lastConnectedDeviceHandle
import one.meshcore.connection.lastConnectedDeviceId
import one.meshcore.connection.lastConnectedDeviceName
import one.meshcore.connection.lastConnectedRadioId
import one.meshcore.connection.persistLastConnection
import one.meshcore.model.NotificationLevel
import one.meshcore.model.Uuid
import one.meshcore.prefs.PersistenceKeys
import one.meshcore.rust.RustRuntimeHostProvider
import one.meshcore.rust.stores.RustConversationListStore
import one.meshcore.tools.NoiseFloorViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    application = Application::class,
    instrumentedPackages = ["org.maplibre.android"],
    shadows = [ShadowMapLibre::class],
)
class ColdStartHydrationTest {
    private lateinit var storageRoot: File

    @Before
    fun setUp() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        storageRoot = File(base.cacheDir, "cold-start-hydration-${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        storageRoot.deleteRecursively()
    }

    @Test
    fun persistedOnboardingConnectionAndDatabaseSurviveGraphRecreation() = runBlocking {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val radioId = Uuid.normalized("11111111-1111-1111-1111-111111111111")
        val deviceId = Uuid.normalized("22222222-2222-2222-2222-222222222222")
        val channelId = Uuid.normalized("33333333-3333-3333-3333-333333333333")
        val persistedDeviceId: Uuid

        val firstGraph = createGraphFactory<AndroidAppGraph.Factory>().create(IsolatedStorageContext(base, storageRoot))
        try {
            firstGraph.onboardingStateStore.complete()
            firstGraph.seedRustStore(
                devices = listOf(
                    DeviceDto(
                        id = deviceId,
                        radioID = radioId,
                        publicKey = ByteArray(32) { 0x11 },
                        nodeName = "Field Radio",
                        firmwareVersion = 11,
                        firmwareVersionString = "1.14",
                        manufacturerName = "MeshCore",
                        buildDate = "2026-01-01",
                        maxContacts = 100,
                        maxChannels = 8,
                        frequency = 915_000,
                        bandwidth = 250_000,
                        spreadingFactor = 10,
                        codingRate = 5,
                        txPower = 20,
                        maxTxPower = 22,
                        latitude = 0.0,
                        longitude = 0.0,
                        blePin = 0,
                        manualAddContacts = false,
                        autoAddConfig = 0,
                        autoAddMaxHops = 0,
                        multiAcks = 1,
                        telemetryModeBase = 0,
                        telemetryModeLoc = 0,
                        telemetryModeEnv = 0,
                        advertLocationPolicy = 0,
                        clientRepeat = false,
                        pathHashMode = 0,
                        lastConnected = 1_700_000_000.0,
                        lastContactSync = 0,
                        isActive = true,
                    ),
                ),
                channels = listOf(
                    ChannelDto(
                        id = channelId,
                        radioID = radioId,
                        index = 0,
                        name = "Public",
                        secret = ByteArray(16) { 0x22 },
                        isEnabled = true,
                        lastMessageDate = null,
                        unreadCount = 2,
                        unreadMentionCount = 0,
                        notificationLevel = NotificationLevel.ALL,
                        isPinned = false,
                    ),
                ),
            )
            persistedDeviceId = checkNotNull(firstGraph.deviceStore.fetchDeviceByRadioId(radioId)).id
            firstGraph.preferencesStore.persistLastConnection(
                deviceId = persistedDeviceId,
                radioId = radioId,
                deviceName = "Field Radio",
                handle = "AA:BB:CC:DD:EE:FF",
            )
        } finally {
            firstGraph.rustRuntimeController.close()
            firstGraph.appScope.cancel()
            firstGraph.dataStoreScope.cancel()
        }

        val secondGraph = createGraphFactory<AndroidAppGraph.Factory>().create(
            IsolatedStorageContext(base, storageRoot),
        )
        try {
            assertEquals(true, secondGraph.preferencesStore.getBoolean(PersistenceKeys.HAS_COMPLETED_ONBOARDING))
            assertEquals("AA:BB:CC:DD:EE:FF", secondGraph.preferencesStore.lastConnectedDeviceHandle())
            assertEquals("Field Radio", secondGraph.preferencesStore.lastConnectedDeviceName())
            assertEquals(radioId, secondGraph.preferencesStore.lastConnectedRadioId())
            assertEquals(persistedDeviceId, secondGraph.preferencesStore.lastConnectedDeviceId())

            val restoredDevice = secondGraph.deviceStore.fetchDeviceById(persistedDeviceId)
            assertNotNull(restoredDevice)
            assertEquals("Field Radio", restoredDevice!!.nodeName)
            val conversations = RustConversationListStore(
                RustRuntimeHostProvider { secondGraph.rustRuntimeController.awaitHost() },
            )
            val restoredChannels = conversations.fetchChannels(radioId)
            assertEquals(1, restoredChannels.size)
            assertEquals("Public", restoredChannels.single().name)
        } finally {
            secondGraph.rustRuntimeController.close()
            secondGraph.appScope.cancel()
            secondGraph.dataStoreScope.cancel()
        }
    }

    @Test
    fun appGraphConstructionDefersNoBackupDirAndWiresNoiseFloorViewModel() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val context = IsolatedStorageContext(base, storageRoot, mainThread = Thread.currentThread())
        val graph = createGraphFactory<AndroidAppGraph.Factory>().create(context)
        try {
            assertNotNull(graph.rustRuntimeController)
            assertEquals(0, context.mainThreadNoBackupDirAccessCount)

            val noiseFloor = graph.metroViewModelFactory.create(
                NoiseFloorViewModel::class,
                CreationExtras.Empty,
            )
            assertNotNull(noiseFloor)
            noiseFloor.close()

            assertNotNull(graph.rustRuntimeController.stagingDir)
            assertEquals(1, context.mainThreadNoBackupDirAccessCount)
        } finally {
            graph.rustRuntimeController.close()
            graph.appScope.cancel()
            graph.dataStoreScope.cancel()
        }
    }

    private class IsolatedStorageContext(
        base: Context,
        private val root: File,
        private val mainThread: Thread? = null,
    ) : ContextWrapper(base) {
        private val files = File(root, "files").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val dbs = File(root, "databases").apply { mkdirs() }
        var mainThreadNoBackupDirAccessCount: Int = 0
            private set

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = files

        override fun getCacheDir(): File = cache

        override fun getNoBackupFilesDir(): File {
            if (mainThread != null && Thread.currentThread() === mainThread) {
                mainThreadNoBackupDirAccessCount++
            }
            return noBackup
        }

        override fun getDatabasePath(name: String): File =
            if (name.startsWith(File.separator)) File(name) else File(dbs, name)
    }
}
