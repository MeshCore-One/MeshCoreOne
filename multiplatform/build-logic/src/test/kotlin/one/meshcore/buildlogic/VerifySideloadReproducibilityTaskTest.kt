package one.meshcore.buildlogic

import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class VerifySideloadReproducibilityTaskTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newTask(): VerifySideloadReproducibilityTask {
        val project: Project = ProjectBuilder.builder().build()
        return project.tasks.register("verifySideloadTest", VerifySideloadReproducibilityTask::class.java).get()
    }

    private fun minimalZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun patchZipWithApkSigningBlock(zipBytes: ByteArray, pairId: Int, pairPayload: ByteArray, pairLengthOverride: Long? = null): ByteArray {
        val eocdPos = zipBytes.size - 22
        val cdOffset = ByteBuffer.wrap(zipBytes, eocdPos + 16, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val beforeCd = zipBytes.copyOfRange(0, cdOffset)
        val cdAndEocd = zipBytes.copyOfRange(cdOffset, zipBytes.size)

        val realPairLen = 4L + pairPayload.size
        val encodedPairLen = pairLengthOverride ?: realPairLen
        val pairRecord = ByteBuffer.allocate(8 + 4 + pairPayload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(encodedPairLen)
            putInt(pairId)
            put(pairPayload)
        }.array()

        val blockSize = pairRecord.size.toLong() + 8L + 16L
        val sigBlock = ByteBuffer.allocate(8 + blockSize.toInt()).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(blockSize)
            put(pairRecord)
            putLong(blockSize)
            put("APK Sig Block 42".toByteArray(Charsets.US_ASCII))
        }.array()

        val updatedCdAndEocd = cdAndEocd.copyOf()
        val relEocdPos = updatedCdAndEocd.size - 22
        ByteBuffer.wrap(updatedCdAndEocd, relEocdPos + 16, 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cdOffset + sigBlock.size)

        return beforeCd + sigBlock + updatedCdAndEocd
    }

    @Test
    fun acceptsMinimalUnsignedZipWithoutSigningBlock() {
        val apk = File(tempFolder.root, "minimal.apk")
        apk.writeBytes(minimalZipBytes(mapOf("AndroidManifest.xml" to byteArrayOf(1, 2, 3))))

        newTask().verifyApkFile(apk)
    }

    @Test
    fun rejectsForbiddenDexPrefixes() {
        for (prefix in listOf(
            "Lcom/google/android/datatransport/cct/CctBackendFactory;",
            "Lcom/google/mlkit/vision/barcode/BarcodeScanner;",
            "Lcom/google/android/odml/image/MlImage;",
        )) {
            val apk = File(tempFolder.root, "forbidden-${prefix.hashCode()}.apk")
            apk.writeBytes(minimalZipBytes(mapOf("classes2.dex" to prefix.toByteArray(Charsets.US_ASCII))))
            val failure = runCatching { newTask().verifyApkFile(apk) }.exceptionOrNull()
            assertTrue("Expected failure for $prefix, got $failure", failure is IllegalArgumentException)
        }
    }

    @Test
    fun rejectsSigningBlockPairLenOverrunEvenBetweenOneAndEightBytes() {
        val baseZip = minimalZipBytes(mapOf("classes.dex" to byteArrayOf(0x64, 0x65, 0x78)))
        for (overrun in listOf(1L, 4L, 8L)) {
            val payload = ByteArray(4)
            val realLen = 4L + payload.size
            val apk = File(tempFolder.root, "overrun-$overrun.apk")
            apk.writeBytes(
                patchZipWithApkSigningBlock(
                    zipBytes = baseZip,
                    pairId = 0x7109871a,
                    pairPayload = payload,
                    pairLengthOverride = realLen + overrun,
                ),
            )
            val failure = runCatching { newTask().verifyApkFile(apk) }.exceptionOrNull()
            assertTrue("Expected failure for overrun=$overrun, got $failure", failure is IllegalArgumentException)
        }
    }

    @Test
    fun rejectsInvalidCentralDirectoryOffsetAndTruncatedFiles() {
        val truncated = File(tempFolder.root, "tiny.apk")
        truncated.writeBytes(ByteArray(10))
        assertTrue(runCatching { newTask().verifyApkFile(truncated) }.exceptionOrNull() is IllegalArgumentException)

        val baseZip = minimalZipBytes(mapOf("classes.dex" to byteArrayOf(0x01)))
        val corruptedCd = baseZip.copyOf()
        val eocdPos = corruptedCd.size - 22
        ByteBuffer.wrap(corruptedCd, eocdPos + 16, 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(eocdPos + 100)
        val badCdFile = File(tempFolder.root, "bad-cd.apk")
        badCdFile.writeBytes(corruptedCd)
        assertTrue(runCatching { newTask().verifyApkFile(badCdFile) }.exceptionOrNull() is IllegalArgumentException)
    }
}
