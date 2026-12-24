package one.meshcore.buildlogic

import com.android.build.api.variant.BuiltArtifactsLoader
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

@DisableCachingByDefault(because = "Verification check with no cacheable file output")
abstract class VerifySideloadReproducibilityTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apkDirectory: DirectoryProperty

    @get:Internal
    abstract val builtArtifactsLoader: Property<BuiltArtifactsLoader>

    @TaskAction
    fun verify() {
        val artifacts = checkNotNull(builtArtifactsLoader.get().load(apkDirectory.get())) {
            "Cannot load sideload release APK metadata"
        }
        val apkFile = File(artifacts.elements.single().outputFile)
        verifyApkFile(apkFile)
        logger.lifecycle("Sideload reproducibility/F-Droid check OK: ${apkFile.name}")
    }

    internal fun verifyApkFile(apkFile: File) {
        verifyNoDependencyInfoSigningBlock(apkFile)
        ZipFile(apkFile).use { zip ->
            val vcsEntry = zip.getEntry("META-INF/version-control-info.textproto")
            require(vcsEntry == null) {
                "Reproducibility FAILED: ${apkFile.name} contains META-INF/version-control-info.textproto"
            }
            val forbiddenPrefixes = listOf(
                "Lcom/google/android/gms/",
                "Lcom/google/android/play/",
                "Lcom/android/billingclient/",
                "Lcom/google/firebase/",
                "Lcom/google/android/datatransport/",
                "Lcom/google/mlkit/",
                "Lcom/google/android/odml/",
            ).map { it.toByteArray(Charsets.US_ASCII) }
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!entry.name.startsWith("classes") || !entry.name.endsWith(".dex")) continue
                val dexBytes = zip.getInputStream(entry).use { it.readBytes() }
                for (prefix in forbiddenPrefixes) {
                    require(!containsSubarray(dexBytes, prefix)) {
                        val name = prefix.toString(Charsets.US_ASCII)
                        "F-Droid check FAILED: ${entry.name} references forbidden class prefix $name"
                    }
                }
            }
        }
    }

    private fun verifyNoDependencyInfoSigningBlock(apkFile: File) {
        RandomAccessFile(apkFile, "r").use { raf ->
            val len = raf.length()
            require(len >= 22L) { "APK too small to contain ZIP EOCD: ${apkFile.name}" }
            val minScan = maxOf(0L, len - 22L - 65535L)
            var eocdOffset = -1L
            for (pos in (len - 22L) downTo minScan) {
                raf.seek(pos)
                if (Integer.reverseBytes(raf.readInt()) == 0x06054b50) {
                    eocdOffset = pos
                    break
                }
            }
            require(eocdOffset >= 0L) { "Cannot locate ZIP EOCD in ${apkFile.name}" }
            val eocdBuf = ByteArray(22)
            raf.seek(eocdOffset)
            raf.readFully(eocdBuf)
            val cdOffset = Integer.toUnsignedLong(
                ByteBuffer.wrap(eocdBuf, 16, 4).order(ByteOrder.LITTLE_ENDIAN).int,
            )
            require(cdOffset <= eocdOffset) { "Invalid ZIP central directory offset $cdOffset > $eocdOffset in ${apkFile.name}" }
            if (cdOffset < 32L) return
            val magic = ByteArray(16)
            raf.seek(cdOffset - 16L)
            raf.readFully(magic)
            if (!magic.contentEquals("APK Sig Block 42".toByteArray(Charsets.US_ASCII))) return
            val sizeBuf = ByteArray(8)
            raf.seek(cdOffset - 24L)
            raf.readFully(sizeBuf)
            val blockSize = ByteBuffer.wrap(sizeBuf).order(ByteOrder.LITTLE_ENDIAN).long
            require(blockSize in 24L..(cdOffset - 8L)) {
                "Malformed APK Signing Block size $blockSize in ${apkFile.name}"
            }
            val startSizeBuf = ByteArray(8)
            raf.seek(cdOffset - blockSize - 8L)
            raf.readFully(startSizeBuf)
            val startBlockSize = ByteBuffer.wrap(startSizeBuf).order(ByteOrder.LITTLE_ENDIAN).long
            require(startBlockSize == blockSize) {
                "Mismatched APK Signing Block sizes ($startBlockSize vs $blockSize) in ${apkFile.name}"
            }
            var cursor = cdOffset - blockSize
            val pairsEnd = cdOffset - 24L
            while (cursor < pairsEnd) {
                require(cursor + 12L <= pairsEnd) {
                    "Truncated APK Signing Block entry at $cursor in ${apkFile.name}"
                }
                val header = ByteArray(12)
                raf.seek(cursor)
                raf.readFully(header)
                val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val pairLen = bb.long
                val pairId = bb.int
                require(pairLen in 4L..(pairsEnd - cursor - 8L)) {
                    "Malformed APK Signing Block pairLen $pairLen at $cursor in ${apkFile.name}"
                }
                require(pairId != 0x504b4453) {
                    "Reproducibility FAILED: ${apkFile.name} contains APK Signing Block 0x504b4453 (dependenciesInfo)"
                }
                cursor += 8L + pairLen
            }
            require(cursor == pairsEnd) {
                "APK Signing Block cursor mismatch ($cursor vs $pairsEnd) in ${apkFile.name}"
            }
        }
    }

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        val first = needle[0]
        val limit = haystack.size - needle.size
        var i = 0
        while (i <= limit) {
            if (haystack[i] == first) {
                var matched = true
                for (j in 1 until needle.size) {
                    if (haystack[i + j] != needle[j]) {
                        matched = false
                        break
                    }
                }
                if (matched) return true
            }
            i += 1
        }
        return false
    }
}
