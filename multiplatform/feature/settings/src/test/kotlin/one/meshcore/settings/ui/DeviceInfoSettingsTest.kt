package one.meshcore.settings.ui

import androidx.compose.ui.text.input.KeyboardType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import one.meshcore.contact.MAX_USABLE_NAME_BYTES
import one.meshcore.meshcore.BridgeErrorCode
import one.meshcore.meshcore.MeshBridgeException
import one.meshcore.settings.ConfigSections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceInfoSettingsTest {
    @Test
    fun aNameSaveWritesAndClearsTheSpinner() = runTest {
        val harness = NodeNameHarness()
        launchNodeNameSave(deviceInfoScope(), harness.nameRequest("Ada"))
        advanceUntilIdle()

        assertEquals(listOf("Ada"), harness.saved)
        assertEquals(listOf<String?>(null), harness.errors)
        assertFalse(harness.alert.isPresented)
        assertEquals(listOf(true, false), harness.saving)
    }

    @Test
    fun anEmptyNameReturnsBeforeCallbacks() = runTest {
        val harness = NodeNameHarness()
        launchNodeNameSave(deviceInfoScope(), harness.nameRequest(""))
        advanceUntilIdle()

        assertTrue(harness.saved.isEmpty())
        assertTrue(harness.errors.isEmpty())
        assertTrue(harness.saving.isEmpty())
        assertFalse(harness.alert.isPresented)
    }

    @Test
    fun anInFlightNameSaveReturnsBeforeCallbacks() = runTest {
        val harness = NodeNameHarness()
        launchNodeNameSave(deviceInfoScope(), harness.nameRequest("Ada", inFlight = true))
        advanceUntilIdle()

        assertTrue(harness.saved.isEmpty())
        assertTrue(harness.errors.isEmpty())
        assertTrue(harness.saving.isEmpty())
    }

    @Test
    fun aNameExceptionReportsTheSettingsText() = runTest {
        val harness = NodeNameHarness(save = { throw IllegalArgumentException("bad name") })
        launchNodeNameSave(deviceInfoScope(), harness.nameRequest("Ada"))
        advanceUntilIdle()

        assertEquals(listOf(null, "bad name"), harness.errors)
        assertTrue(harness.saved.isEmpty())
        assertFalse(harness.alert.isPresented)
        assertEquals(listOf(true, false), harness.saving)
    }

    @Test
    fun aRetryableNameFailureShowsTheAlert() = runTest {
        val harness = NodeNameHarness(save = { throw IllegalStateException("No radio connected") })
        launchNodeNameSave(deviceInfoScope(), harness.nameRequest("Ada"))
        advanceUntilIdle()

        assertTrue(harness.alert.isPresented)
        assertEquals("No radio connected", harness.alert.message)
        assertEquals(listOf<String?>(null), harness.errors)
        assertTrue(harness.saved.isEmpty())
        assertEquals(listOf(true, false), harness.saving)
    }

    @Test
    fun aCancelledNameSavePropagatesWithoutAFailure() = runTest {
        val cancelled = CancellationException("superseded")
        val harness = NodeNameHarness(save = { throw cancelled })
        val scope = deviceInfoScope()
        launchNodeNameSave(scope, harness.nameRequest("Ada"))
        val child = scope.coroutineContext[Job]!!.children.single()
        child.invokeOnCompletion { harness.cause = it }
        advanceUntilIdle()

        assertSame(cancelled, harness.cause)
        assertEquals(listOf<String?>(null), harness.errors)
        assertTrue(harness.saved.isEmpty())
        assertFalse(harness.alert.isPresented)
        assertEquals(listOf(true, false), harness.saving)
    }

    @Test
    fun anImportWritesTheKeyAndClearsTheDraft() = runTest {
        val harness = PrivateKeyHarness()
        val request = harness.importRequest()
        assertTrue(request.key.any { it != 0.toByte() })
        launchPrivateKeyImport(deviceInfoScope(), request)
        advanceUntilIdle()

        assertTrue(harness.imported.single().contentEquals(KEY))
        assertTrue(request.key.all { it == 0.toByte() })
        assertEquals(1, harness.cleared)
        assertEquals(1, harness.haptics)
        assertEquals(1, harness.successes)
        assertEquals(listOf<String?>(null), harness.errors)
        assertEquals(listOf(true, false), harness.importing)
        assertEquals(listOf(true, false), harness.busy)
    }

    @Test
    fun aFailedImportStillZeroizesTheKeyBuffer() = runTest {
        val harness = PrivateKeyHarness(
            write = { throw MeshBridgeException(BridgeErrorCode.DEVICE_ERROR, "no") },
        )
        val request = harness.importRequest()
        assertTrue(request.key.any { it != 0.toByte() })
        launchPrivateKeyImport(deviceInfoScope(), request)
        advanceUntilIdle()

        assertTrue(request.key.all { it == 0.toByte() })
    }

    @Test
    fun privateKeyInputDisablesAutoCorrectAndUsesPasswordKeyboard() {
        assertEquals(false, PRIVATE_KEY_KEYBOARD_OPTIONS.autoCorrectEnabled)
        assertEquals(KeyboardType.Password, PRIVATE_KEY_KEYBOARD_OPTIONS.keyboardType)
    }

    @Test
    fun nodeConfigExportRequiresConfirmationOnlyWhenNodeIdentityIsSelected() {
        assertTrue(requiresPrivateKeyExportConfirmation(ConfigSections(nodeIdentity = true)))
        assertTrue(requiresPrivateKeyExportConfirmation(ConfigSections().selectAll()))
        assertFalse(requiresPrivateKeyExportConfirmation(ConfigSections(radioSettings = true, channels = true)))
    }

    @Test
    fun nodeNameSaveClampsMultiByteUtf8To31BytesWithoutSplittingCodepoints() = runTest {
        val asciiHarness = NodeNameHarness()
        val longAscii = "A".repeat(40)
        assertTrue(longAscii.encodeToByteArray().size > MAX_USABLE_NAME_BYTES)
        launchNodeNameSave(deviceInfoScope(), asciiHarness.nameRequest(longAscii))
        advanceUntilIdle()

        val savedAscii = asciiHarness.saved.single()
        assertEquals(MAX_USABLE_NAME_BYTES, savedAscii.encodeToByteArray().size)
        assertEquals("A".repeat(31), savedAscii)

        val emojiHarness = NodeNameHarness()
        val emojiBoundary = "A".repeat(29) + "\uD83D\uDE80"
        assertEquals(33, emojiBoundary.encodeToByteArray().size)
        launchNodeNameSave(deviceInfoScope(), emojiHarness.nameRequest(emojiBoundary))
        advanceUntilIdle()

        val savedEmoji = emojiHarness.saved.single()
        assertEquals("A".repeat(29), savedEmoji)
        assertTrue(savedEmoji.encodeToByteArray().size <= MAX_USABLE_NAME_BYTES)

        val cjkHarness = NodeNameHarness()
        val cjkName = "你".repeat(11)
        assertEquals(33, cjkName.encodeToByteArray().size)
        launchNodeNameSave(deviceInfoScope(), cjkHarness.nameRequest(cjkName))
        advanceUntilIdle()

        val savedCjk = cjkHarness.saved.single()
        assertEquals("你".repeat(10), savedCjk)
        assertEquals(30, savedCjk.encodeToByteArray().size)
    }

    @Test
    fun aDisabledImportReportsThatMessage() = runTest {
        val harness = PrivateKeyHarness(
            write = { throw MeshBridgeException(BridgeErrorCode.FEATURE_DISABLED, "off") },
        )
        launchPrivateKeyImport(deviceInfoScope(), harness.importRequest())
        advanceUntilIdle()

        assertEquals(listOf(null, FEATURE), harness.errors)
        assertEquals(0, harness.cleared)
        assertEquals(0, harness.haptics)
        assertEquals(0, harness.successes)
        assertEquals(listOf(true, false), harness.importing)
        assertEquals(listOf(true, false), harness.busy)
    }

    @Test
    fun aRejectedImportReportsThatMessage() = runTest {
        val harness = PrivateKeyHarness(
            write = { throw MeshBridgeException(BridgeErrorCode.DEVICE_ERROR, "no") },
        )
        launchPrivateKeyImport(deviceInfoScope(), harness.importRequest())
        advanceUntilIdle()

        assertEquals(listOf(null, REJECTED), harness.errors)
        assertEquals(0, harness.successes)
        assertEquals(listOf(true, false), harness.busy)
    }

    @Test
    fun anUnexpectedImportExceptionUsesTheSessionText() = runTest {
        val harness = PrivateKeyHarness(write = { throw IllegalStateException("timed out") })
        launchPrivateKeyImport(deviceInfoScope(), harness.importRequest())
        advanceUntilIdle()

        assertEquals(listOf(null, "timed out"), harness.errors)
        assertEquals(0, harness.haptics)
        assertEquals(listOf(true, false), harness.importing)
    }

    @Test
    fun aCancelledImportPropagatesWithoutAFailure() = runTest {
        val cancelled = CancellationException("superseded")
        val harness = PrivateKeyHarness(write = { throw cancelled })
        val scope = deviceInfoScope()
        launchPrivateKeyImport(scope, harness.importRequest())
        val child = scope.coroutineContext[Job]!!.children.single()
        child.invokeOnCompletion { harness.cause = it }
        advanceUntilIdle()

        assertSame(cancelled, harness.cause)
        assertEquals(listOf<String?>(null), harness.errors)
        assertEquals(0, harness.cleared)
        assertEquals(0, harness.haptics)
        assertEquals(0, harness.successes)
        assertEquals(listOf(true, false), harness.importing)
        assertEquals(listOf(true, false), harness.busy)
    }

    @Test
    fun formatStorageUsesBinaryKilobytes() {
        assertEquals("0 bytes / 0 bytes", formatStorage(usedKB = 0, totalKB = 0))
        assertEquals("0 bytes / 2 MB", formatStorage(usedKB = 0, totalKB = 2048))
        assertEquals("512 KB / 2 MB", formatStorage(usedKB = 512, totalKB = 2048))
        assertEquals("1.2 MB / 4 MB", formatStorage(usedKB = 1234, totalKB = 4096))
        assertEquals("1.5 GB / 2 GB", formatStorage(usedKB = 1572864, totalKB = 2097152))
    }

    @Test
    fun formatMemoryBytesScalesAndRoundsUnits() {
        val cases = listOf(
            512L to "512 bytes",
            1023L to "1023 bytes",
            1024L to "1 KB",
            1126L to "1.1 KB",
            1536L to "1.5 KB",
            1997L to "2 KB",
            10188L to "9.9 KB",
            10189L to "10 KB",
            10393L to "10 KB",
            1024L * 1024L to "1 MB",
            1024L * 1024L * 1024L to "1 GB",
            1610612736L to "1.5 GB",
            1024L * 1024L * 1024L * 1024L to "1 TB",
            1649267441664L to "1.5 TB",
            1024L * 1024L * 1024L * 1024L * 1024L to "1024 TB",
        )
        for ((bytes, expected) in cases) {
            assertEquals(expected, formatMemoryBytes(bytes), "bytes=$bytes")
        }
    }
}

private val KEY = byteArrayOf(1, 2, 3)

private const val FEATURE = "import not supported"

private const val REJECTED = "device rejected"

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.deviceInfoScope(onError: (Throwable) -> Unit = {}): CoroutineScope = CoroutineScope(
    SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, error -> onError(error) },
)

private class NodeNameHarness(private val save: suspend (String) -> Unit = {}) {
    val alert = RetryAlertState()
    val errors = mutableListOf<String?>()
    val saving = mutableListOf<Boolean>()
    val saved = mutableListOf<String>()
    var cause: Throwable? = null

    fun nameRequest(name: String, inFlight: Boolean = false) = NodeNameSave(
        name = name,
        inFlight = inFlight,
        onSave = { value ->
            save(value)
            saved += value
        },
        onSaving = { saving += it },
        onError = { errors += it },
        settingsErrorText = { it.message ?: "settings failed" },
        retryAlert = alert,
        onMaxRetriesExceeded = {},
    )
}

private class PrivateKeyHarness(private val write: suspend (ByteArray) -> Unit = {}) {
    val errors = mutableListOf<String?>()
    val importing = mutableListOf<Boolean>()
    val busy = mutableListOf<Boolean>()
    val imported = mutableListOf<ByteArray>()
    var cleared = 0
    var haptics = 0
    var successes = 0
    var cause: Throwable? = null

    fun importRequest() = PrivateKeyImport(
        key = KEY.copyOf(),
        featureDisabledMessage = FEATURE,
        rejectedMessage = REJECTED,
        sessionText = { error -> error.message ?: "session" },
        onError = { errors += it },
        onBusyChange = { busy += it },
        onImportingChange = { importing += it },
        onImport = { key ->
            write(key)
            imported += key.copyOf()
        },
        onCleared = { cleared += 1 },
        onHapticSuccess = { haptics += 1 },
        onSuccess = { successes += 1 },
    )
}
