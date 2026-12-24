package one.meshcore.android

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.zacsweers.metro.createGraphFactory
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import one.meshcore.android.di.AndroidAppGraph
import one.meshcore.backup.AppBackupError
import one.meshcore.backup.ContactDto
import one.meshcore.connection.RadioConnectionState
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.testing.backup.buildBackupFixtureJson
import one.meshcore.testing.backup.writeCompressedBackupJson
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException

@RunWith(AndroidJUnit4::class)
class BackupImportFixtureTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application: MeshCoreApplication
        get() = instrumentation.targetContext.applicationContext as MeshCoreApplication

    @Before
    fun setUp() {
        assertEquals(DEBUG_PACKAGE, application.packageName)
        if (fixture == null) openFixture()
        setConnectionState(RadioConnectionState.Disconnected.Idle)
    }

    @After
    fun tearDown() {
        if (fixture != null) setConnectionState(RadioConnectionState.Disconnected.Idle)
    }

    @Test
    fun aCancelledBackupPickReturnsNullWithoutOpeningAStream() {
        val provider = RecordingBackupProvider()
        var launches = 0
        val documents = MainActivityDocuments(
            context = application,
            relays = requireFixture().documentRelays,
            ioDispatcher = requireFixture().ioDispatcher,
            contentResolver = ContentResolver.wrap(provider),
            createBackupDocument = UnusedLauncher(),
            openBackupDocument = OfferOnLaunch {
                launches += 1
                requireFixture().documentRelays.backupPickWaiter.offer(null)
            },
            openNodeConfigDocument = UnusedLauncher(),
        )
        val staged = runBlocking { documents.pickStagedBackup() }
        assertNull(staged)
        assertEquals(1, launches)
        assertEquals(0, provider.openedStreams)
    }

    @Test
    fun aMalformedBackupWritesNothing() {
        val before = contactCount()
        assertThrows(AppBackupError.InvalidFile::class.java) {
            runBlocking {
                stageAndImportJson(MALFORMED_JSON)
            }
        }
        assertEquals(before, contactCount())
    }

    @Test
    fun aRestoredContactSurvivesAConnectedImportRefusal() {
        val contactId = Uuid.random()
        val json = buildBackupFixtureJson(
            appVersion = APP_VERSION,
            appBuild = APP_BUILD,
            exportDate = EXPORT_DATE,
            contacts = listOf(contact(contactId)),
        )
        try {
            val restored = runBlocking {
                checkNotNull(stageAndImportJson(json))
            }
            assertEquals(1, restored.contactsInserted)
            assertEquals(CONTACT_NAME, contactName(contactId))
            setConnectionState(RadioConnectionState.Connecting(FIXTURE_HANDLE))
            assertThrows(AppBackupError.RadioConnected::class.java) {
                runBlocking {
                    stageAndImportJson(json)
                }
            }
            assertEquals(CONTACT_NAME, contactName(contactId))
            assertEquals(1, contactsNamed(CONTACT_NAME))
        } finally {
            setConnectionState(RadioConnectionState.Disconnected.Idle)
        }
    }

    private suspend fun stageAndImportJson(json: String): one.meshcore.backup.BackupImportResult? {
        val stagingDir = requireFixture().rustRuntimeController.stagingDir
        stagingDir.mkdirs()
        val tempFile = File.createTempFile(
            "backup-fixture-",
            ".mc1backup",
            stagingDir,
        )
        return try {
            tempFile.writeCompressedBackupJson(json)
            val coordinator = requireFixture().rustRuntimeController.awaitBackupCoordinator()
            val staged = coordinator.stageHandleFromPath(tempFile.absolutePath)
            try {
                requireFixture().backupCoordinator.importStagedBackup(staged)
            } finally {
                staged.cancel()
            }
        } finally {
            tempFile.delete()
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

    private fun setConnectionState(state: RadioConnectionState) {
        requireFixture().activeSessionProvider.mutableConnectionState.value = state
    }

    private fun contactCount(): Int = runBlocking { requireFixture().contactStore.fetchContacts(RADIO).size }

    private fun contactName(id: Uuid): String? = runBlocking {
        requireFixture().contactStore.fetchContact(id)?.name
    }

    private fun contactsNamed(name: String): Int = runBlocking {
        requireFixture().contactStore.fetchContacts(RADIO).count { it.name == name }
    }

    private fun contact(id: Uuid) = ContactDto(
        id = id,
        radioID = RADIO,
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
        unreadCount = 0,
    )

    private class RecordingBackupProvider : ContentProvider() {
        var openedStreams = 0

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun getType(uri: Uri): String? = null

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0

        override fun openAssetFile(uri: Uri, mode: String, signal: CancellationSignal?): AssetFileDescriptor? {
            openedStreams += 1
            throw FileNotFoundException(STREAM_OPENED)
        }
    }

    private class OfferOnLaunch(private val offer: () -> Unit) : ActivityResultLauncher<Array<String>>() {
        override val contract: ActivityResultContract<Array<String>, *> =
            ActivityResultContracts.OpenDocument()

        override fun launch(input: Array<String>, options: ActivityOptionsCompat?) = offer()

        override fun unregister() = Unit
    }

    private class UnusedLauncher<I> : ActivityResultLauncher<I>() {
        override val contract: ActivityResultContract<I, *>
            get() = error("unused document launcher")

        override fun launch(input: I, options: ActivityOptionsCompat?) = error("unused document launcher")

        override fun unregister() = Unit
    }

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
        const val FIXTURE_DIRECTORY = "backup-import-fixture"
        const val FIXTURE_HANDLE = "backup-fixture-handle"
        const val CONTACT_NAME = "Mina"
        const val MALFORMED_JSON = "{"
        const val APP_VERSION = "1.0.0"
        const val APP_BUILD = "1"
        const val EXPORT_DATE = 1.0
        const val FLOOD_OUT_PATH_LENGTH = 255
        const val PUBLIC_KEY_LENGTH = 32
        const val CONTACT_KEY_FILL = 0x44
        const val STREAM_OPENED = "backup fixture stream opened"

        val RADIO: Uuid = Uuid.normalized("CCCCCCCC-CCCC-CCCC-CCCC-CCCCCCCCCC33")
        val CONTACT_PUBLIC_KEY = ByteArray(PUBLIC_KEY_LENGTH) { CONTACT_KEY_FILL.toByte() }

        var fixture: AndroidAppGraph? = null
        var fixtureRoot: File? = null

        fun requireFixture(): AndroidAppGraph = checkNotNull(fixture)

        @AfterClass
        @JvmStatic
        fun closeFixture() {
            fixture?.appScope?.coroutineContext?.get(Job)?.cancel()
            fixture?.rustRuntimeController?.close()
            fixtureRoot?.deleteRecursively()
            fixture = null
            fixtureRoot = null
        }
    }
}
