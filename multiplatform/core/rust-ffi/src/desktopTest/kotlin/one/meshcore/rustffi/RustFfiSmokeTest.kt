package one.meshcore.rustffi

import one.meshcore.model.Uuid
import uniffi.mc1_ffi.FfiEventBatch
import uniffi.mc1_ffi.FfiSecretLoadResult
import uniffi.mc1_ffi.FfiSecretStore
import uniffi.mc1_ffi.FfiSecretWriteResult
import uniffi.mc1_ffi.Mc1EventObserver
import uniffi.mc1_ffi.Mc1Runtime
import uniffi.mc1_ffi.initLogging
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RustFfiSmokeTest {
    @Test
    fun uuidBytesRoundTripMatchesRfc4122BigEndian() {
        val original = Uuid("01234567-89AB-CDEF-0123-456789ABCDEF")
        val bytes = original.toFfiBytes()
        assertEquals(16, bytes.size)
        assertContentEquals(
            byteArrayOf(
                0x01,
                0x23,
                0x45,
                0x67,
                0x89.toByte(),
                0xAB.toByte(),
                0xCD.toByte(),
                0xEF.toByte(),
                0x01,
                0x23,
                0x45,
                0x67,
                0x89.toByte(),
                0xAB.toByte(),
                0xCD.toByte(),
                0xEF.toByte(),
            ),
            bytes,
        )
        assertEquals(original, bytes.toMc1Uuid())
        assertFailsWith<IllegalArgumentException> { ByteArray(15).toMc1Uuid() }
    }

    @Test
    fun runtimeOpensAndQueriesInsideMultiplatformGradle() {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-mp-ffi-").toFile()
        try {
            val dbDir = File(tmp, "db").absolutePath
            val stagingDir = File(tmp, "staging").absolutePath

            val observer = object : Mc1EventObserver {
                override fun onEvents(batch: FfiEventBatch) = Unit
            }
            val secretStore = object : FfiSecretStore {
                override fun loadSecret(publicKey: ByteArray): FfiSecretLoadResult = FfiSecretLoadResult.NotFound
                override fun saveSecret(publicKey: ByteArray, secretUtf8: ByteArray): FfiSecretWriteResult =
                    FfiSecretWriteResult.Ok
                override fun deleteSecret(publicKey: ByteArray): FfiSecretWriteResult = FfiSecretWriteResult.Ok
            }
            val runtime = Mc1Runtime.open(dbDir, stagingDir, observer, secretStore)
            try {
                assertEquals(emptyList(), runtime.fetchDevices())
            } finally {
                runtime.shutdown()
                runtime.close()
            }
        } finally {
            tmp.deleteRecursively()
        }
    }
}
