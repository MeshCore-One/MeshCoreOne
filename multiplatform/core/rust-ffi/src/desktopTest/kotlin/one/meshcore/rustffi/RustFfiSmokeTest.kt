package one.meshcore.rustffi

import uniffi.mc1_ffi.FfiEventBatch
import uniffi.mc1_ffi.FfiSecretLoadResult
import uniffi.mc1_ffi.FfiSecretStore
import uniffi.mc1_ffi.FfiSecretWriteResult
import uniffi.mc1_ffi.Mc1EventObserver
import uniffi.mc1_ffi.Mc1Runtime
import uniffi.mc1_ffi.initLogging
import uniffi.mc1_store.SecretScope
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class RustFfiSmokeTest {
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
                override fun loadSecret(scope: SecretScope, publicKey: PublicKey): FfiSecretLoadResult =
                    FfiSecretLoadResult.NotFound

                override fun saveSecret(
                    scope: SecretScope,
                    publicKey: PublicKey,
                    secretUtf8: ByteArray,
                ): FfiSecretWriteResult = FfiSecretWriteResult.Ok

                override fun deleteSecret(scope: SecretScope, publicKey: PublicKey): FfiSecretWriteResult =
                    FfiSecretWriteResult.Ok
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
