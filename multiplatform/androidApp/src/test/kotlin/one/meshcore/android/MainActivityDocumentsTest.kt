package one.meshcore.android

import android.app.Application
import android.net.Uri
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.backup.AppBackupError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class MainActivityDocumentsTest {
    @Test
    fun readNodeConfigJsonTextReadsValidConfigWithinCap() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val streams = AndroidDocumentStreams(app, StandardTestDispatcher(testScheduler))
        val file = File(app.cacheDir, "valid-node-config.json")
        val payload = """{"name":"Relay","radio_settings":{"frequency":910525}}"""
        file.writeText(payload)
        try {
            val text = streams.readNodeConfigJsonText(Uri.fromFile(file))
            assertEquals(payload, text)
        } finally {
            file.delete()
        }
    }

    @Test
    fun readNodeConfigJsonTextAcceptsExact2MbBoundary() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val streams = AndroidDocumentStreams(app, StandardTestDispatcher(testScheduler))
        val uri = Uri.parse("content://one.meshcore.test/config-exact-2mb.json")
        val exactLimit = AndroidDocumentStreams.MAX_NODE_CONFIG_JSON_BYTES
        val stream = RepeatingByteInputStream(totalBytes = exactLimit)
        shadowOf(app.contentResolver).registerInputStream(uri, stream)

        val text = streams.readNodeConfigJsonText(uri)

        assertEquals(exactLimit, text.length)
        assertEquals(exactLimit, stream.bytesRead)
    }

    @Test
    fun readNodeConfigJsonTextRejectsOversizedStreamBeforeBufferingEntireFile() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val streams = AndroidDocumentStreams(app, StandardTestDispatcher(testScheduler))
        val uri = Uri.parse("content://one.meshcore.test/config-oversized.json")
        val limit = AndroidDocumentStreams.MAX_NODE_CONFIG_JSON_BYTES
        val fourMegabytes = limit * 2
        val stream = RepeatingByteInputStream(totalBytes = fourMegabytes)
        shadowOf(app.contentResolver).registerInputStream(uri, stream)

        try {
            streams.readNodeConfigJsonText(uri)
            fail("Expected AppBackupError.FileTooLarge for stream exceeding 2 MB cap")
        } catch (error: AppBackupError.FileTooLarge) {
            assertEquals(limit, error.maxBytes)
            assertTrue("actualBytes=${error.actualBytes} should exceed $limit", error.actualBytes > limit)
            assertTrue(
                "Expected streaming read to stop right after crossing 2 MB cap, but read ${stream.bytesRead} bytes",
                stream.bytesRead < fourMegabytes,
            )
            assertTrue(
                "Expected at least one chunk past limit to trigger cap, got ${stream.bytesRead}",
                stream.bytesRead > limit,
            )
        }
    }

    private class RepeatingByteInputStream(private val totalBytes: Int) : InputStream() {
        var bytesRead: Int = 0
            private set

        override fun read(): Int {
            if (bytesRead >= totalBytes) return -1
            bytesRead += 1
            return 'a'.code
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (bytesRead >= totalBytes) return -1
            val count = minOf(len, totalBytes - bytesRead)
            b.fill('a'.code.toByte(), off, off + count)
            bytesRead += count
            return count
        }
    }
}
