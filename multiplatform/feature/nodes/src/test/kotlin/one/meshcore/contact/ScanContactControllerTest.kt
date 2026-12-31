package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.ContactDto
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import uniffi.mc1_app.ContactMutationAction
import uniffi.mc1_ffi.FfiRadioWrite
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import uniffi.mc1_ffi.PathInfo as RustPathInfo

@OptIn(ExperimentalCoroutinesApi::class)
class ScanContactControllerTest {
    private val key = ByteArray(32) { 0x01 }
    private val validUri = ContactService.exportContactURI("Node A", key, ContactType.CHAT)

    private fun TestScope.controllerScope(): CoroutineScope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))

    @Suppress("LongParameterList")
    private fun controller(
        scope: CoroutineScope,
        service: ContactService? = null,
        radioId: Uuid? = RADIO_ID,
        isRadioConnected: Boolean = service != null && radioId != null,
        maxContacts: Int? = MAX_CONTACTS,
        onScanned: (ContactDto) -> Unit = {},
        errorText: (Throwable) -> String = { LOCALIZED_ERROR },
        unmappedError: () -> String = { LOCALIZED_ERROR },
    ): ScanContactController = ScanContactController(
        scope = scope,
        dependencies = ScanContactController.Dependencies(
            contactService = { service },
            radioId = { radioId },
            isRadioConnected = { isRadioConnected },
            maxContacts = { maxContacts },
            now = { NOW_SECONDS },
            onScanned = onScanned,
            errorText = errorText,
            unmappedError = unmappedError,
        ),
    )

    private suspend fun awaitState(predicate: () -> Boolean) {
        withTimeout(5_000L) {
            while (!predicate()) delay(10L)
        }
    }

    @Test
    fun unavailableCameraAndApprovedScanImportFloodFrame() = runBlocking {
        val radioPk = ByteArray(32) { 0x61 }
        val link = TestMeshLink(publicKey = radioPk)
        TestRustRuntime("mc1-scan-ok-").use { runtime ->
            runtime.seedBackup(devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = radioPk)))
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)
            var scannedName: String? = null
            val controller = controller(
                scope = this,
                service = service,
                radioId = activeRadio,
                onScanned = { scannedName = it.name },
            )

            controller.onCameraUnavailable()
            controller.onPrimaryAction()
            assertTrue(controller.state.value.cameraUnavailable)
            assertFalse(controller.state.value.permissionDenied)
            assertTrue(link.sentFrames.none { it.firstOrNull()?.toInt() == CMD_ADD_UPDATE_CONTACT })

            controller.resetToScanner()
            assertFalse(controller.state.value.cameraUnavailable)
            controller.onDecoded(validUri)
            awaitState { controller.state.value.scannedContact != null && !controller.state.value.isResolvingScan }
            assertEquals("Node A", controller.state.value.scannedContact?.name)
            assertEquals(1, controller.state.value.selectionTick)
            assertTrue(link.sentFrames.none { it.firstOrNull()?.toInt() == CMD_ADD_UPDATE_CONTACT })

            controller.onPrimaryAction()
            awaitState { controller.state.value.successTick == 1 && !controller.state.value.isImporting }

            assertEquals(1, link.sentFrames.count { it.firstOrNull()?.toInt() == CMD_ADD_UPDATE_CONTACT })
            val saved = runtime.contactStore.fetchContact(activeRadio, key)!!
            assertEquals("Node A", saved.name)
            assertEquals(CONTACT_FLOOD_PATH_SENTINEL, saved.outPathLength)
            assertEquals("Node A", scannedName)
        }
    }

    @Test
    fun unparseableCodePermissionDenialAndScanAgainStayQuiet() = runTest {
        var reads = 0
        val controller = ScanContactController(
            scope = controllerScope(),
            dependencies = ScanContactController.Dependencies(
                contactService = { error("service".also { reads += 1 }) },
                radioId = { error("radio".also { reads += 1 }) },
                isRadioConnected = { error("connected".also { reads += 1 }) },
                maxContacts = { error("max".also { reads += 1 }) },
                now = { error("clock".also { reads += 1 }) },
                onScanned = { reads += 1 },
                errorText = { LOCALIZED_ERROR },
                unmappedError = { LOCALIZED_ERROR },
            ),
        )
        controller.onPrimaryAction()
        controller.onDecoded("garbage")
        assertEquals(ScanContactError.InvalidFormat, controller.state.value.error)
        assertEquals(1, controller.state.value.errorTick)
        controller.clearError()
        assertNull(controller.state.value.error)
        controller.onPermissionDenied()
        assertTrue(controller.state.value.permissionDenied)
        assertEquals(0, reads)

        val review = controller(scope = controllerScope())
        review.onDecoded(validUri)
        review.onDecoded("garbage")
        assertNull(review.state.value.error)
        review.resetToScanner()
        assertNull(review.state.value.scannedContact)
        review.onDecoded("garbage")
        assertEquals(ScanContactError.InvalidFormat, review.state.value.error)
    }

    @Test
    fun disconnectedAndOfflineScansReportNotConnected() = runTest {
        val disconnected = controller(scope = controllerScope(), service = null, radioId = null)
        disconnected.onDecoded(validUri)
        disconnected.onPrimaryAction()
        assertEquals(ScanContactError.NotConnected, disconnected.state.value.error)
        assertFalse(disconnected.state.value.isImporting)

        TestRustRuntime("mc1-scan-off-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            val service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)
            val offline = controller(
                scope = controllerScope(),
                service = service,
                radioId = RADIO_ID,
                isRadioConnected = false,
            )
            offline.onDecoded(validUri)
            offline.onPrimaryAction()
            assertEquals(ScanContactError.NotConnected, offline.state.value.error)
            assertFalse(offline.state.value.isImporting)
        }
    }

    @Test
    fun fullTableAndTransportFailuresSurfaceLocalizedErrorAndRecover() = runBlocking {
        val radioPk = ByteArray(32) { 0x62 }
        var errorCode: Byte? = ERR_TABLE_FULL
        val link = TestMeshLink(publicKey = radioPk).apply {
            commandInterceptor = { cmd, _ ->
                val err = errorCode
                if (cmd == CMD_ADD_UPDATE_CONTACT && err != null) {
                    listOf(byteArrayOf(TestMeshLink.RESP_ERR, err))
                } else {
                    null
                }
            }
        }
        TestRustRuntime("mc1-scan-err-").use { runtime ->
            runtime.seedBackup(devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = radioPk)))
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)
            val controller = controller(
                scope = this,
                service = service,
                radioId = activeRadio,
                errorText = { "Ein Fehler ist aufgetreten" },
            )
            controller.onDecoded(validUri)
            awaitState { controller.state.value.scannedContact != null && !controller.state.value.isResolvingScan }

            controller.onPrimaryAction()
            awaitState { controller.state.value.error != null && !controller.state.value.isImporting }
            assertEquals(ScanContactError.NodeListFull(MAX_CONTACTS), controller.state.value.error)

            errorCode = 0x01
            controller.clearError()
            controller.onPrimaryAction()
            awaitState { controller.state.value.error != null && !controller.state.value.isImporting }
            assertEquals(ScanContactError.ImportFailed("Ein Fehler ist aufgetreten"), controller.state.value.error)

            errorCode = null
            controller.clearError()
            controller.onPrimaryAction()
            awaitState { controller.state.value.successTick == 1 && !controller.state.value.isImporting }
            assertTrue(runtime.contactStore.fetchContact(activeRadio, key) != null)
        }
    }

    @Test
    fun aMissingSavedRowUsesTheLatestLocalizedCopy() = runBlocking {
        val radioPk = ByteArray(32) { 0x63 }
        var message = "first language"
        val link = TestMeshLink(publicKey = radioPk)
        TestRustRuntime("mc1-scan-miss-").use { runtime ->
            runtime.seedBackup(devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = radioPk)))
            val activeRadio = runtime.connectLink(link)
            val store = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = null
            }
            val service = ContactService(store, now = { NOW_SECONDS }, engine = runtime.host)
            val controller = controller(
                scope = this,
                service = service,
                radioId = activeRadio,
                unmappedError = { message },
            )
            controller.onDecoded(validUri)
            awaitState { controller.state.value.scannedContact != null && !controller.state.value.isResolvingScan }

            message = "second language"
            controller.onPrimaryAction()
            awaitState { controller.state.value.error != null && !controller.state.value.isImporting }

            assertEquals(ScanContactError.ImportFailed("second language"), controller.state.value.error)
            assertFalse(controller.state.value.isImporting)
        }
    }

    @Test
    fun existingKeyOffersViewWithoutReimport() = runBlocking {
        val radioPk = ByteArray(32) { 0x64 }
        val saved = testContactDto(
            id = Uuid.random(),
            radioID = RADIO_ID,
            publicKey = key,
            name = "Saved Node",
            typeRawValue = ContactType.CHAT.raw,
        )
        val link = TestMeshLink(publicKey = radioPk, initialContacts = listOf(saved))
        TestRustRuntime("mc1-scan-dup-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = radioPk)),
                contacts = listOf(saved),
            )
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)
            var openedName: String? = null
            val controller = controller(
                scope = this,
                service = service,
                radioId = activeRadio,
                onScanned = { openedName = it.name },
            )

            controller.onDecoded(validUri)
            awaitState { controller.state.value.existingContact != null && !controller.state.value.isResolvingScan }
            assertEquals("Saved Node", controller.state.value.existingContact?.name)
            controller.onPrimaryAction()
            assertTrue(link.sentFrames.none { it.firstOrNull()?.toInt() == CMD_ADD_UPDATE_CONTACT })
            assertEquals("Saved Node", openedName)
        }
    }

    @Test
    fun failedLookupStillReviewsAndCancellationOrCloseClearsFlags() = runTest {
        TestRustRuntime("mc1-scan-cancel-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            val failingStore = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = error("db locked")
            }
            val failController = controller(
                scope = controllerScope(),
                service = ContactService(failingStore, now = { NOW_SECONDS }, engine = runtime.host),
            )
            failController.onDecoded(validUri)
            assertEquals("Node A", failController.state.value.scannedContact?.name)
            assertNull(failController.state.value.existingContact)
            assertFalse(failController.state.value.isResolvingScan)

            val cancelled = CancellationException("superseded")
            val cancelStore = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? = throw cancelled
            }
            val lookupJob = SupervisorJob()
            val cancelController = controller(
                scope = CoroutineScope(lookupJob + StandardTestDispatcher(testScheduler)),
                service = ContactService(cancelStore, now = { NOW_SECONDS }, engine = runtime.host),
            )
            cancelController.onDecoded(validUri)
            val lookup = lookupJob.children.single()
            var lookupCause: Throwable? = null
            lookup.invokeOnCompletion { lookupCause = it }
            runCurrent()
            assertSame(cancelled, lookupCause)
            assertNull(cancelController.state.value.scannedContact)
            assertFalse(cancelController.state.value.isResolvingScan)
            lookupJob.cancel()

            val hangJob = SupervisorJob()
            val hangStore = object : ContactStore by runtime.contactStore {
                override suspend fun fetchContact(radioID: Uuid, publicKey: ByteArray): ContactDto? =
                    awaitCancellation()
            }
            val hangController = controller(
                scope = CoroutineScope(hangJob + StandardTestDispatcher(testScheduler)),
                service = ContactService(hangStore, now = { NOW_SECONDS }, engine = runtime.host),
            )
            hangController.onDecoded(validUri)
            runCurrent()
            val hungLookup = hangJob.children.single()
            hangController.close()
            runCurrent()
            assertTrue(hungLookup.isCancelled)
            hangJob.cancel()

            val importJob = SupervisorJob()
            val cancelBackend = object : ContactRadioBackend {
                override suspend fun activeRadioId(): Uuid = RADIO_ID
                override suspend fun applyRadioWrite(write: FfiRadioWrite): Unit = throw cancelled
                override suspend fun mutateContactReturning(
                    contactId: ByteArray,
                    action: ContactMutationAction,
                ): ContactDto? = null
                override suspend fun discoverContactPath(contactId: ByteArray, isBackground: Boolean): RustPathInfo =
                    error("unused")
                override suspend fun triggerFullSync(forceFullSync: Boolean) = Unit
            }
            val importController = controller(
                scope = CoroutineScope(importJob + StandardTestDispatcher(testScheduler)),
                service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, backend = cancelBackend),
            )
            importController.onDecoded(validUri)
            runCurrent()
            importController.onPrimaryAction()
            val importing = importJob.children.single()
            var importCause: Throwable? = null
            importing.invokeOnCompletion { importCause = it }
            runCurrent()
            assertEquals(cancelled.message, assertIs<CancellationException>(importCause).message)
            assertFalse(importController.state.value.isImporting)
            assertNull(importController.state.value.error)
            assertEquals(0, importController.state.value.successTick)
            importJob.cancel()
        }
    }

    private companion object {
        val RADIO_ID: Uuid = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
        const val NOW_SECONDS: Long = 1_700_000_000L
        const val MAX_CONTACTS = 100
        const val LOCALIZED_ERROR = "Localized error"
        const val CMD_ADD_UPDATE_CONTACT = 0x09
        const val ERR_TABLE_FULL: Byte = 0x03
    }
}
