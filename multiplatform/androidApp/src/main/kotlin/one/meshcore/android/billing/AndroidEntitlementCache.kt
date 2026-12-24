package one.meshcore.android.billing

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.meshcore.billing.EntitlementCache
import one.meshcore.security.AndroidKeystoreAead
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.InvalidAlgorithmParameterException
import javax.crypto.AEADBadTagException

class AndroidEntitlementCache(
    cacheFileProvider: () -> File,
    private val aead: AndroidKeystoreAead = AndroidKeystoreAead(KEY_ALIAS),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : EntitlementCache {
    constructor(
        cacheFile: File,
        aead: AndroidKeystoreAead = AndroidKeystoreAead(KEY_ALIAS),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        cacheFileProvider = { cacheFile },
        aead = aead,
        ioDispatcher = ioDispatcher,
    )

    private val cacheFile: File by lazy(LazyThreadSafetyMode.SYNCHRONIZED, cacheFileProvider)
    private val mutex = Mutex()

    @Suppress("TooGenericExceptionCaught")
    override suspend fun read(): Set<String> = mutex.withLock {
        withContext(ioDispatcher) {
            if (!cacheFile.isFile) return@withContext emptySet()
            try {
                val payload = cacheFile.readBytes()
                if (payload.isEmpty()) return@withContext emptySet()
                val plaintext = aead.decrypt(payload, aad = AAD_BYTES).decodeToString()
                plaintext.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isPermanentCacheError(error)) {
                    runCatching { cacheFile.delete() }
                }
                emptySet()
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun write(productIds: Set<String>) {
        mutex.withLock {
            withContext(ioDispatcher) {
                if (productIds.isEmpty()) {
                    runCatching {
                        if (cacheFile.exists()) cacheFile.delete()
                    }
                    return@withContext
                }
                val encoded = productIds.sorted().joinToString(separator = "\n").encodeToByteArray()
                val encrypted = runCatching { aead.encrypt(encoded, aad = AAD_BYTES) }.getOrNull()
                    ?: return@withContext
                val parent = cacheFile.parentFile
                var tempFile: File? = null
                runCatching {
                    parent?.mkdirs()
                    val created = File.createTempFile("${cacheFile.name}.", ".tmp", parent)
                    tempFile = created
                    created.writeBytes(encrypted)
                    if (!created.renameTo(cacheFile)) {
                        try {
                            Files.move(
                                created.toPath(),
                                cacheFile.toPath(),
                                StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING,
                            )
                        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                            Files.move(
                                created.toPath(),
                                cacheFile.toPath(),
                                StandardCopyOption.REPLACE_EXISTING,
                            )
                        }
                    }
                }.onFailure {
                    tempFile?.let { file -> runCatching { file.delete() } }
                }
            }
        }
    }

    private fun isPermanentCacheError(error: Throwable): Boolean = error is IllegalArgumentException ||
        error is AEADBadTagException ||
        error is InvalidAlgorithmParameterException ||
        AndroidKeystoreAead.isPermanentKeyInvalidation(error) ||
        AndroidKeystoreAead.isMissingKeyError(error)

    internal companion object {
        const val KEY_ALIAS = "one.meshcore.entitlement_cache_key"
        const val FILE_NAME = "entitlement-cache.bin"
        val AAD_BYTES = "one.meshcore.entitlement_cache:v1".encodeToByteArray()
    }
}
