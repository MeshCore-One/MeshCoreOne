package one.meshcore.android

import kotlinx.coroutines.test.runTest
import one.meshcore.testing.settings.enableDebugLogCollectionForTest
import one.meshcore.testing.settings.resetDebugLogCollectionAfterTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CrashLogRecorderTest {
    @Test
    fun recordsRedactedValidJsonlBoundedByCapAndRetainsWhenCollectionDisabled() = runTest {
        val dir = createTempDirectory("crash-recorder-test").toFile()
        try {
            resetDebugLogCollectionAfterTest()

            val channelSecret = "abcdef0123456789abcdef0123456789"
            val largeSuffix = "x".repeat(40_000)
            CrashLogRecorder.record(
                thread = Thread.currentThread(),
                error = IllegalStateException(
                    "boom secret=$channelSecret uri=meshcore://ch?key=supersecret $largeSuffix",
                ),
                filesDir = dir,
            )

            val file = CrashLogRecorder.pendingCrashFile(dir)
            assertTrue(file.exists())
            assertTrue(file.length() <= CrashLogRecorder.MAX_PENDING_FILE_BYTES)
            val lines = file.readLines().filter { it.isNotBlank() }
            assertEquals(1, lines.size)
            val parsed = JSONObject(lines.single())
            val message = parsed.getString("message")
            assertFalse(message.contains(channelSecret))
            assertFalse(message.contains("supersecret"))
            assertTrue(message.contains("[REDACTED]"))

            CrashLogRecorder.ingestPendingCrashLogs(dir)
            assertTrue(file.exists())
            assertTrue(CrashLogRecorder.hasPendingCrashLogs(dir))
            assertEquals(1, CrashLogRecorder.readPendingCrashLogs(dir).size)

            enableDebugLogCollectionForTest()
            CrashLogRecorder.ingestPendingCrashLogs(dir)
            assertFalse(file.exists())
            assertFalse(CrashLogRecorder.hasPendingCrashLogs(dir))
        } finally {
            resetDebugLogCollectionAfterTest()
            dir.deleteRecursively()
        }
    }

    @Test
    fun installDefersFilesDirResolutionUntilRecordRuns() {
        val dir = createTempDirectory("crash-recorder-lazy-test").toFile()
        try {
            var providerCalls = 0
            CrashLogRecorder.install {
                providerCalls += 1
                dir
            }
            assertEquals(0, providerCalls)

            CrashLogRecorder.record(
                thread = Thread.currentThread(),
                error = RuntimeException("lazy-crash"),
            )
            assertEquals(1, providerCalls)
            val entries = CrashLogRecorder.readPendingCrashLogs(dir)
            assertEquals(1, entries.size)
            assertTrue(entries.single().message.contains("lazy-crash"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun capsStoredCrashEntriesToMostRecentFive() {
        val dir = createTempDirectory("crash-recorder-cap-test").toFile()
        try {
            repeat(7) { idx ->
                CrashLogRecorder.record(
                    thread = Thread.currentThread(),
                    error = RuntimeException("crash-marker-$idx"),
                    filesDir = dir,
                )
            }
            val entries = CrashLogRecorder.readPendingCrashLogs(dir)
            assertEquals(5, entries.size)
            assertTrue(entries.first().message.contains("crash-marker-2"))
            assertTrue(entries.last().message.contains("crash-marker-6"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
