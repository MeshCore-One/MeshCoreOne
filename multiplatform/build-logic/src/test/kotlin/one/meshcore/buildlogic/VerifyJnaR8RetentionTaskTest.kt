package one.meshcore.buildlogic

import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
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

class VerifyJnaR8RetentionTaskTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newTask(): VerifyJnaR8RetentionTask {
        val project: Project = ProjectBuilder.builder().build()
        return project.tasks.register("verifyJnaTest", VerifyJnaR8RetentionTask::class.java).get()
    }

    private fun writeApk(name: String, dexBytes: ByteArray): File {
        val apk = File(tempFolder.root, name)
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(dexBytes)
            zip.closeEntry()
        }
        apk.writeBytes(out.toByteArray())
        return apk
    }

    @Test
    fun acceptsValidUniffiStructureByValueAndCallback() {
        val dex = SyntheticDexBuilder()
            .addClass(
                SyntheticClass(
                    descriptor = "Luniffi/mc1_ffi/RustBuffer;",
                    superclass = "Lcom/sun/jna/Structure;",
                    fieldOrder = listOf("capacity", "len", "data"),
                    instanceFields = listOf("capacity", "len", "data"),
                    hasNoArgConstructor = true,
                ),
            )
            .addClass(
                SyntheticClass(
                    descriptor = "Luniffi/mc1_ffi/RustBuffer\$ByValue;",
                    superclass = "Luniffi/mc1_ffi/RustBuffer;",
                    interfaces = listOf("Lcom/sun/jna/Structure\$ByValue;"),
                    hasNoArgConstructor = true,
                ),
            )
            .addClass(
                SyntheticClass(
                    descriptor = "Luniffi/mc1_ffi/UniffiRustFutureContinuationCallback;",
                    accessFlags = 0x0601,
                    superclass = "Ljava/lang/Object;",
                    interfaces = listOf("Lcom/sun/jna/Callback;"),
                    virtualMethods = listOf("callback"),
                ),
            )
            .build()

        val summary = newTask().verifyApkFile(writeApk("valid.apk", dex))
        assertEquals(2, summary.checkedStructures)
        assertEquals(2, summary.checkedUniffiStructures)
        assertEquals(1, summary.checkedUniffiCallbacks)
    }

    @Test
    fun rejectsStructureMissingFieldOrderAnnotationAndMethod() {
        val dex = SyntheticDexBuilder()
            .addClass(
                SyntheticClass(
                    descriptor = "Luniffi/mc1_ffi/RustBuffer;",
                    superclass = "Lcom/sun/jna/Structure;",
                    fieldOrder = null,
                    instanceFields = listOf("capacity", "len", "data"),
                    hasNoArgConstructor = true,
                ),
            )
            .addClass(
                SyntheticClass(
                    descriptor = "Luniffi/mc1_ffi/UniffiRustFutureContinuationCallback;",
                    accessFlags = 0x0601,
                    superclass = "Ljava/lang/Object;",
                    interfaces = listOf("Lcom/sun/jna/Callback;"),
                    virtualMethods = listOf("callback"),
                ),
            )
            .build()

        val failure = runCatching { newTask().verifyApkFile(writeApk("missing-field-order.apk", dex)) }.exceptionOrNull()
        assertTrue("Expected IllegalArgumentException, got $failure", failure is IllegalArgumentException)
        assertTrue(failure!!.message!!.contains("missing runtime @Structure.FieldOrder"))
    }

    @Test
    fun rejectsStructureWhoseFieldOrderNamesRenamedOrMissingField() {
        val dex = SyntheticDexBuilder()
            .addClass(
                SyntheticClass(
                    descriptor = "Luniffi/mc1_ffi/RustBuffer;",
                    superclass = "Lcom/sun/jna/Structure;",
                    fieldOrder = listOf("capacity", "len", "data"),
                    instanceFields = listOf("capacity", "a", "data"),
                    hasNoArgConstructor = true,
                ),
            )
            .addClass(
                SyntheticClass(
                    descriptor = "Luniffi/mc1_ffi/UniffiRustFutureContinuationCallback;",
                    accessFlags = 0x0601,
                    superclass = "Ljava/lang/Object;",
                    interfaces = listOf("Lcom/sun/jna/Callback;"),
                    virtualMethods = listOf("callback"),
                ),
            )
            .build()

        val failure = runCatching { newTask().verifyApkFile(writeApk("renamed-field.apk", dex)) }.exceptionOrNull()
        assertTrue("Expected IllegalArgumentException, got $failure", failure is IllegalArgumentException)
        assertTrue(failure!!.message!!.contains("missing fields [len]"))
    }

    @Test
    fun rejectsByValueStructureMissingNoArgConstructor() {
        val dex = SyntheticDexBuilder()
            .addClass(
                SyntheticClass(
                    descriptor = "Luniffi/mc1_ffi/RustBuffer;",
                    superclass = "Lcom/sun/jna/Structure;",
                    fieldOrder = listOf("capacity", "len", "data"),
                    instanceFields = listOf("capacity", "len", "data"),
                    hasNoArgConstructor = true,
                ),
            )
            .addClass(
                SyntheticClass(
                    descriptor = "Luniffi/mc1_ffi/RustBuffer\$ByValue;",
                    superclass = "Luniffi/mc1_ffi/RustBuffer;",
                    interfaces = listOf("Lcom/sun/jna/Structure\$ByValue;"),
                    hasNoArgConstructor = false,
                    hasArgConstructor = true,
                ),
            )
            .addClass(
                SyntheticClass(
                    descriptor = "Luniffi/mc1_ffi/UniffiRustFutureContinuationCallback;",
                    accessFlags = 0x0601,
                    superclass = "Ljava/lang/Object;",
                    interfaces = listOf("Lcom/sun/jna/Callback;"),
                    virtualMethods = listOf("callback"),
                ),
            )
            .build()

        val failure = runCatching { newTask().verifyApkFile(writeApk("no-default-ctor.apk", dex)) }.exceptionOrNull()
        assertTrue("Expected IllegalArgumentException, got $failure", failure is IllegalArgumentException)
        assertTrue(failure!!.message!!.contains("missing no-arg <init>()V"))
    }

    @Test
    fun rejectsCallbackInterfaceMissingCallbackMethod() {
        val dex = SyntheticDexBuilder()
            .addClass(
                SyntheticClass(
                    descriptor = "Luniffi/mc1_ffi/RustBuffer;",
                    superclass = "Lcom/sun/jna/Structure;",
                    fieldOrder = listOf("capacity", "len", "data"),
                    instanceFields = listOf("capacity", "len", "data"),
                    hasNoArgConstructor = true,
                ),
            )
            .addClass(
                SyntheticClass(
                    descriptor = "Luniffi/mc1_ffi/UniffiRustFutureContinuationCallback;",
                    accessFlags = 0x0601,
                    superclass = "Ljava/lang/Object;",
                    interfaces = listOf("Lcom/sun/jna/Callback;"),
                    virtualMethods = listOf("a"),
                ),
            )
            .build()

        val failure = runCatching { newTask().verifyApkFile(writeApk("renamed-callback.apk", dex)) }.exceptionOrNull()
        assertTrue("Expected IllegalArgumentException, got $failure", failure is IllegalArgumentException)
        assertTrue(failure!!.message!!.contains("missing callback(...)"))
    }

    @Test
    fun rejectsApkWithZeroUniffiStructures() {
        val dex = SyntheticDexBuilder()
            .addClass(
                SyntheticClass(
                    descriptor = "Lcom/example/Plain;",
                    superclass = "Ljava/lang/Object;",
                    hasNoArgConstructor = true,
                ),
            )
            .build()

        val failure = runCatching { newTask().verifyApkFile(writeApk("no-uniffi.apk", dex)) }.exceptionOrNull()
        assertTrue("Expected IllegalArgumentException, got $failure", failure is IllegalArgumentException)
        assertTrue(failure!!.message!!.contains("no uniffi.* Structure subclasses"))
    }

    private data class SyntheticClass(
        val descriptor: String,
        val accessFlags: Int = 0x0001,
        val superclass: String,
        val interfaces: List<String> = emptyList(),
        val fieldOrder: List<String>? = null,
        val instanceFields: List<String> = emptyList(),
        val hasNoArgConstructor: Boolean = false,
        val hasArgConstructor: Boolean = false,
        val virtualMethods: List<String> = emptyList(),
    )

    private class SyntheticDexBuilder {
        private val classes = mutableListOf<SyntheticClass>()

        fun addClass(cls: SyntheticClass): SyntheticDexBuilder {
            classes.add(cls)
            return this
        }

        fun build(): ByteArray {
            val stringSet = LinkedHashSet<String>()
            val typeSet = LinkedHashSet<String>()
            val fieldList = mutableListOf<Pair<String, String>>()
            val methodList = mutableListOf<Triple<String, Int, String>>()

            typeSet.add("V")
            typeSet.add("I")
            typeSet.add("Ljava/lang/Object;")
            typeSet.add("Lcom/sun/jna/Structure;")
            typeSet.add("Lcom/sun/jna/Structure\$FieldOrder;")
            stringSet.add("value")
            stringSet.add("<init>")

            for (c in classes) {
                typeSet.add(c.descriptor)
                typeSet.add(c.superclass)
                c.interfaces.forEach { typeSet.add(it) }
                c.fieldOrder?.forEach { stringSet.add(it) }
                c.instanceFields.forEach {
                    stringSet.add(it)
                    fieldList.add(c.descriptor to it)
                }
                if (c.hasNoArgConstructor) methodList.add(Triple(c.descriptor, 0, "<init>"))
                if (c.hasArgConstructor) methodList.add(Triple(c.descriptor, 1, "<init>"))
                c.virtualMethods.forEach {
                    stringSet.add(it)
                    methodList.add(Triple(c.descriptor, 0, it))
                }
            }

            typeSet.forEach { stringSet.add(it) }
            val strings = stringSet.toList()
            val strIdx = strings.withIndex().associate { it.value to it.index }
            val types = typeSet.toList()
            val typeIdx = types.withIndex().associate { it.value to it.index }

            val out = ByteArrayOutputStream()
            fun pad4() {
                while (out.size() % 4 != 0) out.write(0)
            }
            fun writeInt(v: Int) {
                out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
            }
            fun writeShort(v: Int) {
                out.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array())
            }
            fun writeUleb128(v: Int) {
                var rem = v
                do {
                    var b = rem and 0x7F
                    rem = rem ushr 7
                    if (rem != 0) b = b or 0x80
                    out.write(b)
                } while (rem != 0)
            }

            // Placeholder 112-byte header
            out.write(ByteArray(112))

            val stringIdsOff = out.size()
            out.write(ByteArray(strings.size * 4))
            val typeIdsOff = out.size()
            types.forEach { writeInt(strIdx.getValue(it)) }

            // 2 protos: 0 = ()V, 1 = (I)V
            val protoIdsOff = out.size()
            out.write(ByteArray(2 * 12))

            val fieldIdsOff = out.size()
            val fieldIdxMap = HashMap<Pair<String, String>, Int>()
            fieldList.forEachIndexed { idx, pair ->
                fieldIdxMap[pair] = idx
                writeShort(typeIdx.getValue(pair.first))
                writeShort(typeIdx.getValue("I"))
                writeInt(strIdx.getValue(pair.second))
            }

            val methodIdsOff = out.size()
            val methodIdxMap = HashMap<Triple<String, Int, String>, Int>()
            methodList.forEachIndexed { idx, triple ->
                methodIdxMap[triple] = idx
                writeShort(typeIdx.getValue(triple.first))
                writeShort(triple.second)
                writeInt(strIdx.getValue(triple.third))
            }

            val classDefsOff = out.size()
            out.write(ByteArray(classes.size * 32))

            // Data section: param type_list for proto 1 = (I)
            pad4()
            val proto1ParamsOff = out.size()
            writeInt(1)
            writeShort(typeIdx.getValue("I"))
            pad4()

            // String data items
            val stringDataOffsets = IntArray(strings.size)
            strings.forEachIndexed { idx, s ->
                stringDataOffsets[idx] = out.size()
                val utf8 = s.toByteArray(Charsets.UTF_8)
                writeUleb128(s.length)
                out.write(utf8)
                out.write(0)
            }
            pad4()

            // Per-class auxiliary sections
            val interfaceOffs = IntArray(classes.size)
            val annotationOffs = IntArray(classes.size)
            val classDataOffs = IntArray(classes.size)

            classes.forEachIndexed { idx, c ->
                if (c.interfaces.isNotEmpty()) {
                    pad4()
                    interfaceOffs[idx] = out.size()
                    writeInt(c.interfaces.size)
                    c.interfaces.forEach { writeShort(typeIdx.getValue(it)) }
                }

                if (c.fieldOrder != null) {
                    val annItemOff = out.size()
                    out.write(0x01) // VISIBILITY_RUNTIME
                    writeUleb128(typeIdx.getValue("Lcom/sun/jna/Structure\$FieldOrder;"))
                    writeUleb128(1) // 1 element: value
                    writeUleb128(strIdx.getValue("value"))
                    out.write(0x1C) // VALUE_ARRAY
                    writeUleb128(c.fieldOrder.size)
                    for (fieldName in c.fieldOrder) {
                        val sIdx = strIdx.getValue(fieldName)
                        // VALUE_STRING (0x17) with 4-byte index (valueArg = 3 -> 0x77)
                        out.write((3 shl 5) or 0x17)
                        writeInt(sIdx)
                    }
                    pad4()
                    val annSetOff = out.size()
                    writeInt(1)
                    writeInt(annItemOff)
                    pad4()
                    annotationOffs[idx] = out.size()
                    writeInt(annSetOff)
                    writeInt(0)
                    writeInt(0)
                    writeInt(0)
                }

                val instFields = c.instanceFields.map { fieldIdxMap.getValue(c.descriptor to it) }.sorted()
                val directMethods = buildList {
                    if (c.hasNoArgConstructor) add(methodIdxMap.getValue(Triple(c.descriptor, 0, "<init>")))
                    if (c.hasArgConstructor) add(methodIdxMap.getValue(Triple(c.descriptor, 1, "<init>")))
                }.sorted()
                val virtMethods = c.virtualMethods.map {
                    methodIdxMap.getValue(Triple(c.descriptor, 0, it))
                }.sorted()

                if (instFields.isNotEmpty() || directMethods.isNotEmpty() || virtMethods.isNotEmpty()) {
                    classDataOffs[idx] = out.size()
                    writeUleb128(0)
                    writeUleb128(instFields.size)
                    writeUleb128(directMethods.size)
                    writeUleb128(virtMethods.size)
                    var prev = 0
                    for (f in instFields) {
                        writeUleb128(f - prev)
                        writeUleb128(0x0001)
                        prev = f
                    }
                    prev = 0
                    for (m in directMethods) {
                        writeUleb128(m - prev)
                        writeUleb128(0x10001)
                        writeUleb128(0)
                        prev = m
                    }
                    prev = 0
                    for (m in virtMethods) {
                        writeUleb128(m - prev)
                        writeUleb128(0x0001)
                        writeUleb128(0)
                        prev = m
                    }
                }
            }

            val bytes = out.toByteArray()
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            // Header magic & section tables
            "dex\n035\u0000".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
            buf.putInt(32, bytes.size)
            buf.putInt(36, 112)
            buf.putInt(40, 0x12345678)
            buf.putInt(56, strings.size)
            buf.putInt(60, stringIdsOff)
            buf.putInt(64, types.size)
            buf.putInt(68, typeIdsOff)
            buf.putInt(72, 2)
            buf.putInt(76, protoIdsOff)
            buf.putInt(80, fieldList.size)
            buf.putInt(84, fieldIdsOff)
            buf.putInt(88, methodList.size)
            buf.putInt(92, methodIdsOff)
            buf.putInt(96, classes.size)
            buf.putInt(100, classDefsOff)

            stringDataOffsets.forEachIndexed { idx, off ->
                buf.putInt(stringIdsOff + idx * 4, off)
            }
            // Proto 0: ()V
            buf.putInt(protoIdsOff, strIdx.getValue("V"))
            buf.putInt(protoIdsOff + 4, typeIdx.getValue("V"))
            buf.putInt(protoIdsOff + 8, 0)
            // Proto 1: (I)V
            buf.putInt(protoIdsOff + 12, strIdx.getValue("V"))
            buf.putInt(protoIdsOff + 16, typeIdx.getValue("V"))
            buf.putInt(protoIdsOff + 20, proto1ParamsOff)

            classes.forEachIndexed { idx, c ->
                val base = classDefsOff + idx * 32
                buf.putInt(base, typeIdx.getValue(c.descriptor))
                buf.putInt(base + 4, c.accessFlags)
                buf.putInt(base + 8, typeIdx.getValue(c.superclass))
                buf.putInt(base + 12, interfaceOffs[idx])
                buf.putInt(base + 16, -1)
                buf.putInt(base + 20, annotationOffs[idx])
                buf.putInt(base + 24, classDataOffs[idx])
                buf.putInt(base + 28, 0)
            }
            return bytes
        }
    }
}
