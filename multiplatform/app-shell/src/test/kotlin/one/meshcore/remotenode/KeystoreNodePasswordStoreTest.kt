package one.meshcore.remotenode

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import one.meshcore.model.toUppercaseHex
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PreferencesStore
import one.meshcore.security.AndroidKeystoreAead
import one.meshcore.security.KeystoreKeyMissingException
import one.meshcore.security.KeystoreSecretKeyProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class KeystoreNodePasswordStoreTest {
    private val publicKey = ByteArray(PUBLIC_KEY_BYTES) { 0x42 }
    private val otherKey = ByteArray(PUBLIC_KEY_BYTES) { 0x99.toByte() }

    @Test
    fun roundTripBindsAadAndRejectsDifferentPublicKey() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val key = aesKey()
        val store = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(key))

        store.storePassword(publicKey, "secret-123")
        assertEquals("secret-123", store.retrievePassword(publicKey))

        val storedForOriginal = prefs.getString("nodepw." + publicKey.toUppercaseHex())!!
        prefs.putString("nodepw." + otherKey.toUppercaseHex(), storedForOriginal)
        assertNull(store.retrievePassword(otherKey))
        assertFalse(store.hasPassword(otherKey))
    }

    @Test
    fun noAadCiphertextFailsClosedAndDiscardsStoredEntry() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val key = aesKey()
        val legacyCipher = Cipher.getInstance(KeystoreNodePasswordStore.TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key)
        }
        val legacyCiphertext = legacyCipher.doFinal("legacy-pw".encodeToByteArray())
        val legacyRecord = Base64.encode(legacyCipher.iv + legacyCiphertext)
        prefs.putString("nodepw." + publicKey.toUppercaseHex(), legacyRecord)

        val store = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(key))
        assertNull(store.retrievePassword(publicKey))
        assertFalse(store.hasPassword(publicKey))
    }

    @Test
    fun absentAliasDeletesStoredEntry() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        prefs.putString("nodepw." + publicKey.toUppercaseHex(), "c29tZS1kYXRhLWZvci1hbGlhcw==")
        val store = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(null))

        assertNull(store.retrievePassword(publicKey))
        assertFalse(store.hasPassword(publicKey))
    }

    @Test
    fun corruptAndTruncatedBase64EntriesAreDeleted() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val key = aesKey()
        val store = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(key))

        prefs.putString("nodepw." + publicKey.toUppercaseHex(), "not!valid!base64!")
        assertNull(store.retrievePassword(publicKey))
        assertFalse(store.hasPassword(publicKey))

        val truncated = ByteArray(KeystoreNodePasswordStore.IV_BYTES)
        prefs.putString("nodepw." + publicKey.toUppercaseHex(), Base64.encode(truncated))
        assertNull(store.retrievePassword(publicKey))
        assertFalse(store.hasPassword(publicKey))
    }

    @Test
    fun transientKeystoreErrorsRetainStoredCiphertextAndEvictCachedKey() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val key = aesKey()
        val workingStore = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(key))
        workingStore.storePassword(publicKey, "keep-me")
        workingStore.storePassword(otherKey, "")
        assertEquals("", workingStore.retrievePassword(otherKey))

        var evicted = 0
        var deleted = 0
        val transientLookupStore = KeystoreNodePasswordStore(
            prefs = prefs,
            ioDispatcher = Dispatchers.IO,
            keyProvider = object : KeystoreSecretKeyProvider {
                override fun existingSecretKey(): SecretKey? = throw UnrecoverableKeyException("transient")
                override fun getOrCreateSecretKey(): SecretKey = throw ProviderException("busy")
                override fun evictCachedKey() {
                    evicted++
                }
                override fun deleteKey(): Boolean {
                    deleted++
                    return true
                }
            },
        )
        assertNull(transientLookupStore.retrievePassword(publicKey))
        assertEquals(1, evicted)
        assertEquals(0, deleted)
        assertTrue(transientLookupStore.hasPassword(publicKey))
        assertTrue(transientLookupStore.hasPassword(otherKey))
        assertEquals("keep-me", workingStore.retrievePassword(publicKey))
    }

    @Test
    fun missingKeyErrorOnEncryptEvictsCacheAndRetriesWithoutDeleting() {
        val secretKey = aesKey()
        var evicted = 0
        var deleted = 0
        var injectMissingKeyOnFirstCreate = true

        val aead = AndroidKeystoreAead(
            object : KeystoreSecretKeyProvider {
                override fun existingSecretKey(): SecretKey = secretKey
                override fun getOrCreateSecretKey(): SecretKey {
                    if (injectMissingKeyOnFirstCreate) {
                        injectMissingKeyOnFirstCreate = false
                        throw KeystoreKeyMissingException()
                    }
                    return secretKey
                }
                override fun evictCachedKey() {
                    evicted++
                }
                override fun deleteKey(): Boolean {
                    deleted++
                    return true
                }
            },
        )

        val payload = "hello-mesh".encodeToByteArray()
        val encrypted = aead.encrypt(payload)
        assertContentEquals(payload, aead.decrypt(encrypted))
        assertEquals(1, evicted)
        assertEquals(0, deleted)
    }

    @Test
    fun storePasswordPropagatesKeystoreAndStorageFailuresWithoutDestroyingEntries(): Unit = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val key = aesKey()
        val workingStore = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(key))
        workingStore.storePassword(publicKey, "existing")
        assertTrue(workingStore.hasPassword(publicKey))

        val failingKeyStore = KeystoreNodePasswordStore(
            prefs = prefs,
            ioDispatcher = Dispatchers.IO,
            keyProvider = object : KeystoreSecretKeyProvider {
                override fun existingSecretKey(): SecretKey = key
                override fun getOrCreateSecretKey(): SecretKey = throw KeyStoreException("IPC timeout")
            },
        )
        assertFailsWith<KeyStoreException> {
            failingKeyStore.storePassword(otherKey, "new-secret")
        }
        assertTrue(workingStore.hasPassword(publicKey))
        assertEquals("existing", workingStore.retrievePassword(publicKey))

        val failingPrefs = object : PreferencesStore by prefs {
            override suspend fun putString(key: String, value: String) = throw IOException("disk full")
        }
        val ioFailingStore = KeystoreNodePasswordStore(failingPrefs, Dispatchers.IO, FixedKeyProvider(key))
        assertFailsWith<IOException> {
            ioFailingStore.storePassword(otherKey, "new-secret")
        }
    }

    @Test
    fun corruptEntryCleanupSerializesWithConcurrentStore() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val key = aesKey()
        val prefKey = "nodepw." + publicKey.toUppercaseHex()
        prefs.putString(prefKey, "not!valid!base64!")

        val store = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(key))
        val read = async(Dispatchers.Default) { store.retrievePasswordOutcome(publicKey) }
        val write = async(Dispatchers.Default) { store.storePassword(publicKey, "brand-new") }
        read.await()
        write.await()

        val verifyStore = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(key))
        assertEquals("brand-new", verifyStore.retrievePassword(publicKey))
    }

    @Test
    fun retrieveOutcomeSuccessRedactsPasswordInToString() {
        val secret = "node-admin-secret-99"
        val success = KeystoreNodePasswordStore.RetrieveOutcome.Success(secret).toString()

        assertTrue("[REDACTED]" in success)
        assertFalse(secret in success)
    }

    @Test
    fun scopedSlotsIsolateRoomMemberAndRemoteAdminAndRejectCrossScopeCiphertext() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val key = aesKey()
        val store = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(key))

        store.storePassword(NodePasswordScope.ROOM_MEMBER, publicKey, "room-guest")
        store.storePassword(NodePasswordScope.REMOTE_ADMIN, publicKey, "admin-secret")

        assertEquals("room-guest", store.retrievePassword(NodePasswordScope.ROOM_MEMBER, publicKey))
        assertEquals("admin-secret", store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))

        val roomKey = NodePasswordStorageKeys.scopedKey(NodePasswordScope.ROOM_MEMBER, publicKey)
        val adminKey = NodePasswordStorageKeys.scopedKey(NodePasswordScope.REMOTE_ADMIN, publicKey)
        val copiedRoomCiphertext = checkNotNull(prefs.getString(roomKey))
        prefs.putString(adminKey, copiedRoomCiphertext)

        assertNull(store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
        assertFalse(store.hasPassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
        assertEquals("room-guest", store.retrievePassword(NodePasswordScope.ROOM_MEMBER, publicKey))
    }

    @Test
    fun legacyEntryFallsBackForReadsAndMigratesSiblingBeforeDeletionOnScopedSaveOrDelete() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val key = aesKey()
        val store = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(key))
        val legacyKey = NodePasswordStorageKeys.legacyKey(publicKey)

        store.storePassword(publicKey, "legacy-pw")
        assertEquals("legacy-pw", store.retrievePassword(NodePasswordScope.ROOM_MEMBER, publicKey))
        assertEquals("legacy-pw", store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))

        store.deletePassword(NodePasswordScope.ROOM_MEMBER, publicKey)
        assertNull(prefs.getString(legacyKey))
        assertNull(store.retrievePassword(NodePasswordScope.ROOM_MEMBER, publicKey))
        assertFalse(store.hasPassword(NodePasswordScope.ROOM_MEMBER, publicKey))
        assertEquals("legacy-pw", store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))

        val otherLegacyKey = NodePasswordStorageKeys.legacyKey(otherKey)
        store.storePassword(otherKey, "shared-legacy")
        store.storePassword(NodePasswordScope.ROOM_MEMBER, otherKey, "new-room")
        assertNull(prefs.getString(otherLegacyKey))
        assertEquals("new-room", store.retrievePassword(NodePasswordScope.ROOM_MEMBER, otherKey))
        assertEquals("shared-legacy", store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, otherKey))

        store.storePassword(NodePasswordScope.REMOTE_ADMIN, otherKey, "new-admin")
        assertEquals("new-room", store.retrievePassword(NodePasswordScope.ROOM_MEMBER, otherKey))
        assertEquals("new-admin", store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, otherKey))
    }

    private fun aesKey(): SecretKey = KeyGenerator.getInstance("AES").apply {
        init(AES_KEY_BITS, SecureRandom())
    }.generateKey()

    private class FixedKeyProvider(private val key: SecretKey?) : KeystoreSecretKeyProvider {
        override fun existingSecretKey(): SecretKey? = key
        override fun getOrCreateSecretKey(): SecretKey = checkNotNull(key)
    }

    private companion object {
        const val PUBLIC_KEY_BYTES = 32
        const val AES_KEY_BITS = 256
    }
}
