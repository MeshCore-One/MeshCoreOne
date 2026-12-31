package one.meshcore.remotenode

import android.app.Application
import android.security.keystore.KeyPermanentlyInvalidatedException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import one.meshcore.model.toUppercaseHex
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.BinarySecretLoadOutcome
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

        store.storePassword(NodePasswordScope.REMOTE_ADMIN, publicKey, "secret-123")
        assertEquals("secret-123", store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))

        val originalKey = NodePasswordStorageKeys.scopedKey(NodePasswordScope.REMOTE_ADMIN, publicKey)
        val otherScopedKey = NodePasswordStorageKeys.scopedKey(NodePasswordScope.REMOTE_ADMIN, otherKey)
        val storedForOriginal = prefs.getString(originalKey)!!
        prefs.putString(otherScopedKey, storedForOriginal)
        assertNull(store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, otherKey))
        assertFalse(store.hasPassword(NodePasswordScope.REMOTE_ADMIN, otherKey))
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
        assertNull(store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
        assertFalse(store.hasPassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
    }

    @Test
    fun absentAliasDeletesStoredEntry() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        prefs.putString("nodepw." + publicKey.toUppercaseHex(), "c29tZS1kYXRhLWZvci1hbGlhcw==")
        val store = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(null))

        assertNull(store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
        assertFalse(store.hasPassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
    }

    @Test
    fun corruptAndTruncatedBase64EntriesAreDeleted() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val key = aesKey()
        val store = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(key))

        prefs.putString("nodepw." + publicKey.toUppercaseHex(), "not!valid!base64!")
        assertNull(store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
        assertFalse(store.hasPassword(NodePasswordScope.REMOTE_ADMIN, publicKey))

        val truncated = ByteArray(KeystoreNodePasswordStore.IV_BYTES)
        prefs.putString("nodepw." + publicKey.toUppercaseHex(), Base64.encode(truncated))
        assertNull(store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
        assertFalse(store.hasPassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
    }

    @Test
    fun transientKeystoreErrorsRetainStoredCiphertextAndEvictCachedKey() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val key = aesKey()
        val workingStore = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(key))
        workingStore.storePassword(NodePasswordScope.REMOTE_ADMIN, publicKey, "keep-me")
        workingStore.storePassword(NodePasswordScope.REMOTE_ADMIN, otherKey, "")
        assertEquals("", workingStore.retrievePassword(NodePasswordScope.REMOTE_ADMIN, otherKey))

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
        assertNull(transientLookupStore.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
        assertEquals(1, evicted)
        assertEquals(0, deleted)
        assertTrue(transientLookupStore.hasPassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
        assertTrue(transientLookupStore.hasPassword(NodePasswordScope.REMOTE_ADMIN, otherKey))
        assertEquals("keep-me", workingStore.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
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
        workingStore.storePassword(NodePasswordScope.REMOTE_ADMIN, publicKey, "existing")
        assertTrue(workingStore.hasPassword(NodePasswordScope.REMOTE_ADMIN, publicKey))

        val failingKeyStore = KeystoreNodePasswordStore(
            prefs = prefs,
            ioDispatcher = Dispatchers.IO,
            keyProvider = object : KeystoreSecretKeyProvider {
                override fun existingSecretKey(): SecretKey = key
                override fun getOrCreateSecretKey(): SecretKey = throw KeyStoreException("IPC timeout")
            },
        )
        assertFailsWith<KeyStoreException> {
            failingKeyStore.storePassword(NodePasswordScope.REMOTE_ADMIN, otherKey, "new-secret")
        }
        assertTrue(workingStore.hasPassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
        assertEquals("existing", workingStore.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))

        val failingPrefs = object : PreferencesStore by prefs {
            override suspend fun putString(key: String, value: String) = throw IOException("disk full")
        }
        val ioFailingStore = KeystoreNodePasswordStore(failingPrefs, Dispatchers.IO, FixedKeyProvider(key))
        assertFailsWith<IOException> {
            ioFailingStore.storePassword(NodePasswordScope.REMOTE_ADMIN, otherKey, "new-secret")
        }
    }

    @Test
    fun corruptEntryCleanupSerializesWithConcurrentStore() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val key = aesKey()
        val prefKey = "nodepw." + publicKey.toUppercaseHex()
        prefs.putString(prefKey, "not!valid!base64!")

        val store = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(key))
        val read = async(Dispatchers.Default) {
            store.retrievePasswordOutcome(NodePasswordScope.REMOTE_ADMIN, publicKey)
        }
        val write = async(Dispatchers.Default) {
            store.storePassword(NodePasswordScope.REMOTE_ADMIN, publicKey, "brand-new")
        }
        read.await()
        write.await()

        val verifyStore = KeystoreNodePasswordStore(prefs, Dispatchers.IO, FixedKeyProvider(key))
        assertEquals("brand-new", verifyStore.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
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

        seedLegacyPassword(prefs, key, publicKey, "legacy-pw")
        assertEquals("legacy-pw", store.retrievePassword(NodePasswordScope.ROOM_MEMBER, publicKey))
        assertEquals("legacy-pw", store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))

        store.deletePassword(NodePasswordScope.ROOM_MEMBER, publicKey)
        assertNull(prefs.getString(legacyKey))
        assertNull(store.retrievePassword(NodePasswordScope.ROOM_MEMBER, publicKey))
        assertFalse(store.hasPassword(NodePasswordScope.ROOM_MEMBER, publicKey))
        assertEquals("legacy-pw", store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))

        val otherLegacyKey = NodePasswordStorageKeys.legacyKey(otherKey)
        seedLegacyPassword(prefs, key, otherKey, "shared-legacy")
        store.storePassword(NodePasswordScope.ROOM_MEMBER, otherKey, "new-room")
        assertNull(prefs.getString(otherLegacyKey))
        assertEquals("new-room", store.retrievePassword(NodePasswordScope.ROOM_MEMBER, otherKey))
        assertEquals("shared-legacy", store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, otherKey))

        store.storePassword(NodePasswordScope.REMOTE_ADMIN, otherKey, "new-admin")
        assertEquals("new-room", store.retrievePassword(NodePasswordScope.ROOM_MEMBER, otherKey))
        assertEquals("new-admin", store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, otherKey))
    }

    @Test
    fun api28CorruptedKeySelfHealsOnEncryptAndDiscardsEntryOnDecryptAndBinaryRoundTrips() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val freshKey = aesKey()
        var deleted = 0
        var destroyed = 0
        var corrupted = true
        val provider = object : KeystoreSecretKeyProvider {
            override fun existingSecretKey(): SecretKey {
                if (corrupted) throw UnrecoverableKeyException("Key blob corrupted")
                return freshKey
            }

            override fun getOrCreateSecretKey(): SecretKey {
                if (corrupted) throw UnrecoverableKeyException("Key blob corrupted")
                return freshKey
            }

            override fun deleteKey(): Boolean {
                deleted++
                corrupted = false
                return true
            }
        }
        val api28Store = KeystoreNodePasswordStore(
            prefs = prefs,
            ioDispatcher = Dispatchers.IO,
            keyProvider = provider,
            onKeyDestroyed = { destroyed++ },
            sdkInt = 28,
        )

        val secret = "binary-secret-28".encodeToByteArray()
        api28Store.storeSecretUtf8(NodePasswordScope.REMOTE_ADMIN, publicKey, secret)
        assertEquals(1, deleted)
        assertEquals(1, destroyed)

        val loaded = api28Store.retrieveSecretUtf8Outcome(NodePasswordScope.REMOTE_ADMIN, publicKey)
        assertTrue(loaded is BinarySecretLoadOutcome.Found)
        assertContentEquals(secret, (loaded as BinarySecretLoadOutcome.Found).secretUtf8)

        var permanentlyInvalidatedDeleted = 0
        val invalidatedStore = KeystoreNodePasswordStore(
            prefs = prefs,
            ioDispatcher = Dispatchers.IO,
            keyProvider = object : KeystoreSecretKeyProvider {
                override fun existingSecretKey(): SecretKey =
                    throw KeyPermanentlyInvalidatedException("biometric/keystore invalidated")

                override fun getOrCreateSecretKey(): SecretKey = freshKey

                override fun deleteKey(): Boolean {
                    permanentlyInvalidatedDeleted++
                    return true
                }
            },
            sdkInt = 28,
        )
        assertEquals(
            BinarySecretLoadOutcome.NotFound,
            invalidatedStore.retrieveSecretUtf8Outcome(NodePasswordScope.REMOTE_ADMIN, publicKey),
        )
        assertEquals(1, permanentlyInvalidatedDeleted)
        assertFalse(invalidatedStore.hasPassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
    }

    private suspend fun seedLegacyPassword(
        prefs: PreferencesStore,
        key: SecretKey,
        publicKey: ByteArray,
        password: String,
    ) {
        val ciphertext = AndroidKeystoreAead(FixedKeyProvider(key))
            .encrypt(password.encodeToByteArray(), aad = publicKey)
        prefs.putString(NodePasswordStorageKeys.legacyKey(publicKey), Base64.encode(ciphertext))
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
