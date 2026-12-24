package one.meshcore.android.billing

import kotlinx.coroutines.runBlocking
import one.meshcore.security.AndroidKeystoreAead
import one.meshcore.security.KeystoreSecretKeyProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class AndroidEntitlementCacheTest {
    private val tempDirs = mutableListOf<File>()

    @After
    fun cleanUp() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    @Test
    fun roundTripWriteAndReadPersistsProductIdsAndHandlesEmptyClear() = runBlocking {
        val dir = Files.createTempDirectory("entitlement-cache").toFile().also(tempDirs::add)
        val cacheFile = File(dir, AndroidEntitlementCache.FILE_NAME)
        val cache = AndroidEntitlementCache(cacheFile, AndroidKeystoreAead(FixedProvider(aesKey())))

        cache.write(setOf("theme_ember", "pro_pack"))
        assertTrue(cacheFile.isFile)
        assertEquals(setOf("pro_pack", "theme_ember"), cache.read())

        cache.write(emptySet())
        assertFalse(cacheFile.exists())
        assertEquals(emptySet<String>(), cache.read())
    }

    @Test
    fun corruptPayloadOrMissingKeyDeletesCacheFileWhileTransientErrorsPreserveIt() = runBlocking {
        val dir = Files.createTempDirectory("entitlement-cache-err").toFile().also(tempDirs::add)
        val cacheFile = File(dir, AndroidEntitlementCache.FILE_NAME)
        val workingKey = aesKey()
        val workingCache = AndroidEntitlementCache(cacheFile, AndroidKeystoreAead(FixedProvider(workingKey)))
        workingCache.write(setOf("pro_pack"))
        assertTrue(cacheFile.isFile)

        val transientProvider = object : KeystoreSecretKeyProvider {
            override fun existingSecretKey(): SecretKey = throw KeyStoreException("IPC busy")
            override fun getOrCreateSecretKey(): SecretKey = throw ProviderException("transient")
        }
        val transientCache = AndroidEntitlementCache(cacheFile, AndroidKeystoreAead(transientProvider))
        assertEquals(emptySet<String>(), transientCache.read())
        assertTrue(cacheFile.isFile)
        assertEquals(setOf("pro_pack"), workingCache.read())

        val missingKeyCache = AndroidEntitlementCache(cacheFile, AndroidKeystoreAead(FixedProvider(null)))
        assertEquals(emptySet<String>(), missingKeyCache.read())
        assertFalse(cacheFile.exists())

        cacheFile.writeBytes(byteArrayOf(0x01, 0x02))
        assertEquals(emptySet<String>(), workingCache.read())
        assertFalse(cacheFile.exists())
    }

    @Test
    fun unwritableParentDirectoryCatchesCreateTempFileFailureWithoutThrowing() = runBlocking {
        val dir = Files.createTempDirectory("entitlement-readonly").toFile().also(tempDirs::add)
        val regularFileAsParent = File(dir, "not-a-directory").apply { writeText("occupied") }
        val impossibleCacheFile = File(regularFileAsParent, AndroidEntitlementCache.FILE_NAME)
        val cache = AndroidEntitlementCache(impossibleCacheFile, AndroidKeystoreAead(FixedProvider(aesKey())))

        cache.write(setOf("theme_ember"))

        assertFalse(impossibleCacheFile.exists())
        assertEquals(emptySet<String>(), cache.read())
    }

    private fun aesKey(): SecretKey = KeyGenerator.getInstance("AES").apply {
        init(AES_BITS, SecureRandom())
    }.generateKey()

    private class FixedProvider(private val key: SecretKey?) : KeystoreSecretKeyProvider {
        override fun existingSecretKey(): SecretKey? = key

        override fun getOrCreateSecretKey(): SecretKey = key ?: error("no key")
    }

    private companion object {
        const val AES_BITS = 256
    }
}
