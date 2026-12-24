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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

@DisableCachingByDefault(because = "Verification check with no cacheable file output")
abstract class VerifyJnaR8RetentionTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apkDirectory: DirectoryProperty

    @get:Internal
    abstract val builtArtifactsLoader: Property<BuiltArtifactsLoader>

    @TaskAction
    fun verify() {
        val artifacts = checkNotNull(builtArtifactsLoader.get().load(apkDirectory.get())) {
            "Cannot load release APK metadata"
        }
        val apkFile = File(artifacts.elements.single().outputFile)
        val summary = verifyApkFile(apkFile)
        logger.lifecycle(
            "JNA R8 retention check OK (${apkFile.name}): " +
                "${summary.checkedStructures} Structure classes (${summary.checkedUniffiStructures} uniffi), " +
                "${summary.checkedUniffiCallbacks} uniffi Callback interfaces",
        )
    }

    internal data class VerificationSummary(
        val checkedStructures: Int,
        val checkedUniffiStructures: Int,
        val checkedUniffiCallbacks: Int,
    )

    internal fun verifyApkFile(apkFile: File): VerificationSummary {
        val classes = LinkedHashMap<String, DexClassInfo>()
        var dexCount = 0
        ZipFile(apkFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!entry.name.startsWith("classes") || !entry.name.endsWith(".dex")) continue
                dexCount += 1
                val dexBytes = zip.getInputStream(entry).use { it.readBytes() }
                for (cls in parseDexClasses(dexBytes, entry.name)) {
                    classes[cls.descriptor] = cls
                }
            }
        }
        require(dexCount > 0) {
            "JNA R8 retention FAILED: ${apkFile.name} contains no classes*.dex entries"
        }

        val failures = mutableListOf<String>()
        var checkedStructures = 0
        var checkedUniffiStructures = 0
        var checkedUniffiCallbacks = 0

        for (cls in classes.values) {
            if (isStructureSubclass(cls, classes)) {
                if (cls.descriptor == JNA_UNION || cls.isAbstract || cls.isInterface) continue
                checkedStructures += 1
                if (cls.descriptor.startsWith(UNIFFI_PREFIX)) {
                    checkedUniffiStructures += 1
                }
                val resolvedFieldOrder = resolveFieldOrder(cls, classes)
                val hasGetFieldOrder = hasVirtualMethodInHierarchy(cls, classes, "getFieldOrder")
                if (resolvedFieldOrder == null && !hasGetFieldOrder) {
                    failures += "${cls.descriptor}: missing runtime @Structure.FieldOrder and getFieldOrder()"
                } else if (resolvedFieldOrder != null) {
                    val hierarchyFields = collectInstanceFieldsInHierarchy(cls, classes)
                    val missingFields = resolvedFieldOrder.filter { it !in hierarchyFields }
                    if (missingFields.isNotEmpty()) {
                        failures += "${cls.descriptor}: @Structure.FieldOrder references missing fields $missingFields"
                    }
                }
                if (!cls.hasAnyConstructor) {
                    failures += "${cls.descriptor}: missing <init> constructor"
                }
                if (implementsInHierarchy(cls, classes, JNA_BY_VALUE) ||
                    implementsInHierarchy(cls, classes, JNA_BY_REFERENCE)
                ) {
                    if (!cls.hasNoArgConstructor) {
                        failures += "${cls.descriptor}: ByValue/ByReference Structure missing no-arg <init>()V"
                    }
                }
            } else if (cls.isInterface &&
                cls.descriptor.startsWith(UNIFFI_PREFIX) &&
                implementsInHierarchy(cls, classes, JNA_CALLBACK)
            ) {
                checkedUniffiCallbacks += 1
                if ("callback" !in cls.virtualMethods) {
                    failures += "${cls.descriptor}: Callback interface missing callback(...) method"
                }
            }
        }

        require(checkedUniffiStructures > 0) {
            "JNA R8 retention FAILED: no uniffi.* Structure subclasses found in ${apkFile.name}"
        }
        require(checkedUniffiCallbacks > 0) {
            "JNA R8 retention FAILED: no uniffi.* Callback interfaces found in ${apkFile.name}"
        }
        require(failures.isEmpty()) {
            "JNA R8 retention FAILED in ${apkFile.name} (${failures.size} issues):\n" +
                failures.joinToString("\n") { "  - $it" }
        }
        return VerificationSummary(
            checkedStructures = checkedStructures,
            checkedUniffiStructures = checkedUniffiStructures,
            checkedUniffiCallbacks = checkedUniffiCallbacks,
        )
    }

    private fun isStructureSubclass(cls: DexClassInfo, classes: Map<String, DexClassInfo>): Boolean {
        var current = cls.superclass
        val visited = HashSet<String>()
        while (current != null && visited.add(current)) {
            if (current == JNA_STRUCTURE) return true
            current = classes[current]?.superclass
        }
        return false
    }

    private fun implementsInHierarchy(
        cls: DexClassInfo,
        classes: Map<String, DexClassInfo>,
        targetInterface: String,
    ): Boolean {
        val queue = ArrayDeque<DexClassInfo>()
        val visited = HashSet<String>()
        queue.add(cls)
        visited.add(cls.descriptor)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (iface in current.interfaces) {
                if (iface == targetInterface) return true
                if (visited.add(iface)) {
                    classes[iface]?.let { queue.add(it) }
                }
            }
            val sup = current.superclass
            if (sup != null && visited.add(sup)) {
                classes[sup]?.let { queue.add(it) }
            }
        }
        return false
    }

    private fun resolveFieldOrder(cls: DexClassInfo, classes: Map<String, DexClassInfo>): List<String>? {
        var current: DexClassInfo? = cls
        val visited = HashSet<String>()
        while (current != null && visited.add(current.descriptor)) {
            if (current.descriptor == JNA_STRUCTURE) return null
            if (current.fieldOrder != null) return current.fieldOrder
            current = current.superclass?.let { classes[it] }
        }
        return null
    }

    private fun hasVirtualMethodInHierarchy(
        cls: DexClassInfo,
        classes: Map<String, DexClassInfo>,
        methodName: String,
    ): Boolean {
        var current: DexClassInfo? = cls
        val visited = HashSet<String>()
        while (current != null && visited.add(current.descriptor)) {
            if (current.descriptor == JNA_STRUCTURE) return false
            if (methodName in current.virtualMethods) return true
            current = current.superclass?.let { classes[it] }
        }
        return false
    }

    private fun collectInstanceFieldsInHierarchy(
        cls: DexClassInfo,
        classes: Map<String, DexClassInfo>,
    ): Set<String> {
        val fields = HashSet<String>()
        var current: DexClassInfo? = cls
        val visited = HashSet<String>()
        while (current != null && visited.add(current.descriptor)) {
            if (current.descriptor == JNA_STRUCTURE) break
            fields.addAll(current.instanceFields)
            current = current.superclass?.let { classes[it] }
        }
        return fields
    }

    private data class DexClassInfo(
        val descriptor: String,
        val accessFlags: Int,
        val superclass: String?,
        val interfaces: List<String>,
        val fieldOrder: List<String>?,
        val instanceFields: Set<String>,
        val hasAnyConstructor: Boolean,
        val hasNoArgConstructor: Boolean,
        val virtualMethods: Set<String>,
    ) {
        val isInterface: Boolean get() = (accessFlags and ACC_INTERFACE) != 0
        val isAbstract: Boolean get() = (accessFlags and ACC_ABSTRACT) != 0
    }

    private data class DexMethodId(
        val protoIdx: Int,
        val name: String,
    )

    private data class DexProtoId(
        val returnType: String,
        val hasParameters: Boolean,
    )

    private fun parseDexClasses(bytes: ByteArray, entryName: String): List<DexClassInfo> {
        require(
            bytes.size >= 112 &&
                bytes[0] == 'd'.code.toByte() &&
                bytes[1] == 'e'.code.toByte() &&
                bytes[2] == 'x'.code.toByte() &&
                bytes[3] == '\n'.code.toByte(),
        ) {
            "Invalid DEX header in $entryName"
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val stringIdsSize = buf.getInt(56)
        val stringIdsOff = buf.getInt(60)
        val typeIdsSize = buf.getInt(64)
        val typeIdsOff = buf.getInt(68)
        val protoIdsSize = buf.getInt(72)
        val protoIdsOff = buf.getInt(76)
        val fieldIdsSize = buf.getInt(80)
        val fieldIdsOff = buf.getInt(84)
        val methodIdsSize = buf.getInt(88)
        val methodIdsOff = buf.getInt(92)
        val classDefsSize = buf.getInt(96)
        val classDefsOff = buf.getInt(100)

        val strings = Array(stringIdsSize) { idx ->
            val dataOff = buf.getInt(stringIdsOff + idx * 4)
            readDexString(bytes, dataOff)
        }
        val types = Array(typeIdsSize) { idx ->
            strings[buf.getInt(typeIdsOff + idx * 4)]
        }
        val protos = Array(protoIdsSize) { idx ->
            val base = protoIdsOff + idx * 12
            val returnType = types[buf.getInt(base + 4)]
            val paramsOff = buf.getInt(base + 8)
            DexProtoId(returnType = returnType, hasParameters = paramsOff != 0)
        }
        val fieldNames = Array(fieldIdsSize) { idx ->
            strings[buf.getInt(fieldIdsOff + idx * 8 + 4)]
        }
        val methods = Array(methodIdsSize) { idx ->
            val base = methodIdsOff + idx * 8
            val protoIdx = buf.getShort(base + 2).toInt() and 0xFFFF
            val name = strings[buf.getInt(base + 4)]
            DexMethodId(protoIdx = protoIdx, name = name)
        }

        val result = ArrayList<DexClassInfo>(classDefsSize)
        for (i in 0 until classDefsSize) {
            val base = classDefsOff + i * 32
            val classIdx = buf.getInt(base)
            val accessFlags = buf.getInt(base + 4)
            val superIdx = buf.getInt(base + 8)
            val interfacesOff = buf.getInt(base + 12)
            val annotationsOff = buf.getInt(base + 20)
            val classDataOff = buf.getInt(base + 24)

            val interfaces = if (interfacesOff == 0) {
                emptyList()
            } else {
                val count = buf.getInt(interfacesOff)
                List(count) { j ->
                    val typeIdx = buf.getShort(interfacesOff + 4 + j * 2).toInt() and 0xFFFF
                    types[typeIdx]
                }
            }

            val fieldOrder = readFieldOrderAnnotation(bytes, buf, annotationsOff, strings, types)

            val instanceFields = HashSet<String>()
            var hasAnyConstructor = false
            var hasNoArgConstructor = false
            val virtualMethods = HashSet<String>()

            if (classDataOff != 0) {
                val cursor = IntArray(1) { classDataOff }
                val staticFieldsSize = readUleb128(bytes, cursor)
                val instanceFieldsSize = readUleb128(bytes, cursor)
                val directMethodsSize = readUleb128(bytes, cursor)
                val virtualMethodsSize = readUleb128(bytes, cursor)

                repeat(staticFieldsSize) {
                    readUleb128(bytes, cursor)
                    readUleb128(bytes, cursor)
                }

                var fieldIdx = 0
                repeat(instanceFieldsSize) {
                    fieldIdx += readUleb128(bytes, cursor)
                    readUleb128(bytes, cursor)
                    instanceFields.add(fieldNames[fieldIdx])
                }

                var directMethodIdx = 0
                repeat(directMethodsSize) {
                    directMethodIdx += readUleb128(bytes, cursor)
                    readUleb128(bytes, cursor)
                    readUleb128(bytes, cursor)
                    val method = methods[directMethodIdx]
                    if (method.name == "<init>") {
                        hasAnyConstructor = true
                        val proto = protos[method.protoIdx]
                        if (!proto.hasParameters && proto.returnType == "V") {
                            hasNoArgConstructor = true
                        }
                    }
                }

                var virtualMethodIdx = 0
                repeat(virtualMethodsSize) {
                    virtualMethodIdx += readUleb128(bytes, cursor)
                    readUleb128(bytes, cursor)
                    readUleb128(bytes, cursor)
                    virtualMethods.add(methods[virtualMethodIdx].name)
                }
            }

            result.add(
                DexClassInfo(
                    descriptor = types[classIdx],
                    accessFlags = accessFlags,
                    superclass = if (superIdx == NO_INDEX) null else types[superIdx],
                    interfaces = interfaces,
                    fieldOrder = fieldOrder,
                    instanceFields = instanceFields,
                    hasAnyConstructor = hasAnyConstructor,
                    hasNoArgConstructor = hasNoArgConstructor,
                    virtualMethods = virtualMethods,
                ),
            )
        }
        return result
    }

    private fun readFieldOrderAnnotation(
        bytes: ByteArray,
        buf: ByteBuffer,
        annotationsOff: Int,
        strings: Array<String>,
        types: Array<String>,
    ): List<String>? {
        if (annotationsOff == 0) return null
        val classAnnotationsOff = buf.getInt(annotationsOff)
        if (classAnnotationsOff == 0) return null
        val count = buf.getInt(classAnnotationsOff)
        for (i in 0 until count) {
            val itemOff = buf.getInt(classAnnotationsOff + 4 + i * 4)
            val visibility = bytes[itemOff].toInt() and 0xFF
            if (visibility != VISIBILITY_RUNTIME) continue
            val cursor = IntArray(1) { itemOff + 1 }
            val typeIdx = readUleb128(bytes, cursor)
            if (types[typeIdx] != JNA_FIELD_ORDER) continue
            val elementCount = readUleb128(bytes, cursor)
            for (e in 0 until elementCount) {
                val elemNameIdx = readUleb128(bytes, cursor)
                if (strings[elemNameIdx] == "value") {
                    return readStringArrayEncodedValue(bytes, cursor, strings)
                }
                skipEncodedValue(bytes, cursor)
            }
            return emptyList()
        }
        return null
    }

    private fun readStringArrayEncodedValue(
        bytes: ByteArray,
        cursor: IntArray,
        strings: Array<String>,
    ): List<String> {
        val header = bytes[cursor[0]++].toInt() and 0xFF
        val valueType = header and 0x1F
        require(valueType == VALUE_ARRAY) {
            "Expected VALUE_ARRAY (0x1c) for @Structure.FieldOrder value, got 0x${valueType.toString(16)}"
        }
        val size = readUleb128(bytes, cursor)
        return List(size) {
            val elemHeader = bytes[cursor[0]++].toInt() and 0xFF
            val elemType = elemHeader and 0x1F
            val elemArg = (elemHeader ushr 5) and 0x07
            require(elemType == VALUE_STRING) {
                "Expected VALUE_STRING (0x17) in @Structure.FieldOrder array, got 0x${elemType.toString(16)}"
            }
            val stringIdx = readUnsignedLittleEndianInt(bytes, cursor, elemArg + 1)
            strings[stringIdx]
        }
    }

    private fun skipEncodedValue(bytes: ByteArray, cursor: IntArray) {
        val header = bytes[cursor[0]++].toInt() and 0xFF
        val valueType = header and 0x1F
        val valueArg = (header ushr 5) and 0x07
        when (valueType) {
            VALUE_NULL, VALUE_BOOLEAN -> Unit
            VALUE_ARRAY -> {
                val size = readUleb128(bytes, cursor)
                repeat(size) { skipEncodedValue(bytes, cursor) }
            }
            VALUE_ANNOTATION -> {
                readUleb128(bytes, cursor)
                val size = readUleb128(bytes, cursor)
                repeat(size) {
                    readUleb128(bytes, cursor)
                    skipEncodedValue(bytes, cursor)
                }
            }
            else -> cursor[0] += valueArg + 1
        }
    }

    private fun readUnsignedLittleEndianInt(bytes: ByteArray, cursor: IntArray, byteCount: Int): Int {
        var value = 0
        for (i in 0 until byteCount) {
            value = value or ((bytes[cursor[0]++].toInt() and 0xFF) shl (i * 8))
        }
        return value
    }

    private fun readDexString(bytes: ByteArray, offset: Int): String {
        val cursor = IntArray(1) { offset }
        readUleb128(bytes, cursor)
        val start = cursor[0]
        var end = start
        while (end < bytes.size && bytes[end] != 0.toByte()) {
            end += 1
        }
        return String(bytes, start, end - start, Charsets.UTF_8)
    }

    private fun readUleb128(bytes: ByteArray, cursor: IntArray): Int {
        var result = 0
        var shift = 0
        while (true) {
            val b = bytes[cursor[0]++].toInt() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
    }

    companion object {
        private const val NO_INDEX = -1
        private const val ACC_INTERFACE = 0x0200
        private const val ACC_ABSTRACT = 0x0400
        private const val VISIBILITY_RUNTIME = 0x01
        private const val VALUE_STRING = 0x17
        private const val VALUE_ARRAY = 0x1C
        private const val VALUE_ANNOTATION = 0x1D
        private const val VALUE_NULL = 0x1E
        private const val VALUE_BOOLEAN = 0x1F

        private const val UNIFFI_PREFIX = "Luniffi/"
        private const val JNA_STRUCTURE = "Lcom/sun/jna/Structure;"
        private const val JNA_UNION = "Lcom/sun/jna/Union;"
        private const val JNA_FIELD_ORDER = "Lcom/sun/jna/Structure\$FieldOrder;"
        private const val JNA_BY_VALUE = "Lcom/sun/jna/Structure\$ByValue;"
        private const val JNA_BY_REFERENCE = "Lcom/sun/jna/Structure\$ByReference;"
        private const val JNA_CALLBACK = "Lcom/sun/jna/Callback;"
    }
}
