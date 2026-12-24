package one.meshcore.buildlogic

import com.android.build.api.variant.BuiltArtifactsLoader
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.inject.Inject

@DisableCachingByDefault(because = "Verification check with no cacheable file output")
abstract class VerifyArchiveSoAlignmentTask : DefaultTask() {
    @get:Inject
    abstract val execOperations: ExecOperations

    @get:Optional
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apkDirectory: DirectoryProperty

    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val bundleFile: RegularFileProperty

    @get:Input
    abstract val soPrefix: Property<String>

    @get:Internal
    abstract val sdkDirectory: DirectoryProperty

    @get:Internal
    abstract val ndkHome: Property<String>

    @get:Input
    abstract val ndkVersion: Property<String>

    @get:Input
    abstract val allowedAbis: SetProperty<String>

    @get:Input
    abstract val requireStored: Property<Boolean>

    @get:Internal
    abstract val builtArtifactsLoader: Property<BuiltArtifactsLoader>

    private fun readStoredSoDataOffsets(archiveFile: File, prefix: String): Map<String, Long> {
        RandomAccessFile(archiveFile, "r").use { raf ->
            val len = raf.length()
            val minScan = maxOf(0L, len - 22L - 65535L)
            var eocdOffset = -1L
            for (pos in (len - 22L) downTo minScan) {
                raf.seek(pos)
                val sig = Integer.reverseBytes(raf.readInt())
                if (sig == 0x06054b50) {
                    eocdOffset = pos
                    break
                }
            }
            require(eocdOffset >= 0L) { "Cannot locate ZIP EOCD in ${archiveFile.name}" }
            val eocdBuf = ByteArray(22)
            raf.seek(eocdOffset)
            raf.readFully(eocdBuf)
            val eocd = ByteBuffer.wrap(eocdBuf).order(ByteOrder.LITTLE_ENDIAN)
            val totalEntries = eocd.getShort(10).toInt() and 0xFFFF
            val cdOffset = eocd.getInt(16).toLong() and 0xFFFFFFFFL

            val offsets = mutableMapOf<String, Long>()
            var cursor = cdOffset
            val header = ByteArray(46)
            val lfh = ByteArray(30)
            for (i in 0 until totalEntries) {
                raf.seek(cursor)
                raf.readFully(header)
                val cd = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val sig = cd.getInt(0)
                require(sig == 0x02014b50) {
                    "Invalid ZIP central directory signature at $cursor in ${archiveFile.name}"
                }
                val method = cd.getShort(10).toInt() and 0xFFFF
                val nameLen = cd.getShort(28).toInt() and 0xFFFF
                val extraLen = cd.getShort(30).toInt() and 0xFFFF
                val commentLen = cd.getShort(32).toInt() and 0xFFFF
                val localHeaderOffset = cd.getInt(42).toLong() and 0xFFFFFFFFL
                val nameBytes = ByteArray(nameLen)
                raf.readFully(nameBytes)
                val name = nameBytes.toString(Charsets.UTF_8)
                if (method == ZipEntry.STORED && name.startsWith(prefix) && name.endsWith(".so")) {
                    raf.seek(localHeaderOffset)
                    raf.readFully(lfh)
                    val lb = ByteBuffer.wrap(lfh).order(ByteOrder.LITTLE_ENDIAN)
                    require(lb.getInt(0) == 0x04034b50) { "Invalid local file header at $localHeaderOffset for $name" }
                    val lfhNameLen = lb.getShort(26).toInt() and 0xFFFF
                    val lfhExtraLen = lb.getShort(28).toInt() and 0xFFFF
                    offsets[name] = localHeaderOffset + 30L + lfhNameLen + lfhExtraLen
                }
                cursor += 46L + nameLen + extraLen + commentLen
            }
            return offsets
        }
    }

    @TaskAction
    fun verify() {
        val archiveFile = if (bundleFile.isPresent) {
            bundleFile.get().asFile
        } else {
            val artifacts = checkNotNull(builtArtifactsLoader.get().load(apkDirectory.get())) {
                "Cannot load release APK metadata"
            }
            File(artifacts.elements.single().outputFile)
        }
        val sdkPrebuilt = sdkDirectory.get().asFile.resolve("ndk/${ndkVersion.get()}/toolchains/llvm/prebuilt")
        val envNdkDir = ndkHome.orNull?.takeIf { it.isNotBlank() }?.let(::File)
        val prebuilt = if (sdkPrebuilt.isDirectory) {
            sdkPrebuilt
        } else {
            envNdkDir?.resolve("toolchains/llvm/prebuilt")
        }
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        val osArch = System.getProperty("os.arch").orEmpty().lowercase()
        val preferredHostTags = when {
            "mac" in osName -> if ("aarch64" in osArch || "arm64" in osArch) {
                listOf("darwin-arm64", "darwin-x86_64")
            } else {
                listOf("darwin-x86_64", "darwin-arm64")
            }
            "linux" in osName -> if ("aarch64" in osArch || "arm64" in osArch) {
                listOf("linux-aarch64", "linux-x86_64")
            } else {
                listOf("linux-x86_64", "linux-aarch64")
            }
            "win" in osName -> listOf("windows-x86_64", "windows")
            else -> emptyList()
        }
        val readelfName = if ("win" in osName) "llvm-readelf.exe" else "llvm-readelf"
        val hostDir = prebuilt?.let { dir ->
            preferredHostTags
                .map { dir.resolve(it) }
                .firstOrNull { it.resolve("bin/$readelfName").isFile }
                ?: dir.listFiles()
                    ?.filter { it.isDirectory && it.resolve("bin/$readelfName").isFile }
                    ?.sortedBy { it.name }
                    ?.firstOrNull()
        }
        val readelf = checkNotNull(hostDir?.resolve("bin/$readelfName")) {
            "llvm-readelf not found under $sdkPrebuilt or $envNdkDir"
        }
        require(readelf.isFile) { "llvm-readelf not found at ${readelf.absolutePath}" }

        val minAlign = 0x4000L
        val prefix = soPrefix.get()
        val permittedAbis = allowedAbis.get()
        val scratch = temporaryDir
        scratch.deleteRecursively()
        scratch.mkdirs()

        val storedDataOffsets = readStoredSoDataOffsets(archiveFile, prefix)
        var checkedCount = 0
        ZipFile(archiveFile).use { zip ->
            val entries = zip.entries().asSequence()
                .filter { !it.isDirectory && it.name.startsWith(prefix) && it.name.endsWith(".so") }
                .toList()
            require(entries.isNotEmpty()) { "No native libraries packaged in ${archiveFile.name}" }

            for (entry in entries) {
                val abi = entry.name.removePrefix(prefix).substringBefore('/')
                require(abi in permittedAbis) {
                    "Unexpected ABI directory '$abi' in ${archiveFile.name} (${entry.name}); allowed=$permittedAbis"
                }
                val storedOffset = storedDataOffsets[entry.name]
                if (requireStored.get() && storedOffset == null) {
                    throw GradleException(
                        "${entry.name} in ${archiveFile.name} must be STORED uncompressed for 16 KB page alignment",
                    )
                }
                if (storedOffset != null) {
                    require(storedOffset % minAlign == 0L) {
                        "16 KB ZIP entry alignment FAILED for ${entry.name}: data offset 0x%x mod 0x4000 != 0".format(
                            storedOffset,
                        )
                    }
                }
                val extracted = File(scratch, entry.name.replace('/', '_'))
                zip.getInputStream(entry).use { input ->
                    extracted.outputStream().use { output -> input.copyTo(output) }
                }
                val out = ByteArrayOutputStream()
                execOperations.exec {
                    commandLine(readelf.absolutePath, "-l", extracted.absolutePath)
                    standardOutput = out
                }.assertNormalExitValue()

                val segments = out.toString(Charsets.UTF_8.name()).lineSequence()
                    .filter { it.trimStart().startsWith("LOAD") }
                    .map { line -> line.trim().split(Regex("\\s+")).map { it.removePrefix("0x").toLongOrNull(16) } }
                    .toList()
                require(segments.isNotEmpty()) { "No LOAD segments found in ${entry.name}" }
                for (values in segments) {
                    val offset = requireNotNull(values.getOrNull(1)) { "Unparsed LOAD offset in ${entry.name}" }
                    val vaddr = requireNotNull(values.getOrNull(2)) { "Unparsed LOAD vaddr in ${entry.name}" }
                    val align = requireNotNull(values.lastOrNull()) { "Unparsed LOAD alignment in ${entry.name}" }
                    require(align >= minAlign) {
                        "16 KB alignment FAILED for ${entry.name}: LOAD align 0x%x < 0x4000".format(align)
                    }
                    require(offset % minAlign == vaddr % minAlign) {
                        "16 KB alignment FAILED for ${entry.name}: offset 0x%x != vaddr 0x%x mod 0x4000".format(
                            offset,
                            vaddr,
                        )
                    }
                }
                checkedCount += 1
            }
        }
        logger.lifecycle("16 KB alignment OK: ${archiveFile.name} ($checkedCount .so files verified)")
    }
}
