package one.meshcore.remotenode

import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.meshcore.prefs.PreferencesStore
import one.meshcore.rust.BinaryNodePasswordStore
import one.meshcore.rust.BinarySecretLoadOutcome
import one.meshcore.security.AndroidKeystoreAead
import one.meshcore.security.KeystoreSecretKeyProvider
import java.security.InvalidAlgorithmParameterException
import java.security.InvalidKeyException
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.AEADBadTagException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalEncodingApi::class)
class KeystoreNodePasswordStore internal constructor(
    private val prefs: PreferencesStore,
    private val ioDispatcher: CoroutineDispatcher,
    private val keyProvider: KeystoreSecretKeyProvider,
    private val onKeyDestroyed: () -> Unit = {},
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) : BinaryNodePasswordStore {
    private val prefsMutex = Mutex()
    private val keyDestroyedDuringOp = AtomicBoolean(false)

    private val aead = AndroidKeystoreAead(
        keyProvider = keyProvider,
        onKeyDestroyed = {
            keyDestroyedDuringOp.set(true)
            Log.w(LOG_TAG, "node password keystore key invalidated; previously saved passwords cannot be decrypted")
            onKeyDestroyed()
        },
        sdkInt = sdkInt,
    )

    constructor(prefs: PreferencesStore, ioDispatcher: CoroutineDispatcher) : this(
        prefs = prefs,
        ioDispatcher = ioDispatcher,
        keyProvider = AndroidKeystoreAead.DefaultKeystoreSecretKeyProvider(KEY_ALIAS),
        onKeyDestroyed = {},
    )

    constructor(
        prefs: PreferencesStore,
        ioDispatcher: CoroutineDispatcher,
        onKeyDestroyed: () -> Unit,
    ) : this(
        prefs = prefs,
        ioDispatcher = ioDispatcher,
        keyProvider = AndroidKeystoreAead.DefaultKeystoreSecretKeyProvider(KEY_ALIAS),
        onKeyDestroyed = onKeyDestroyed,
    )

    override suspend fun storePassword(scope: NodePasswordScope, publicKey: ByteArray, password: String) {
        val plaintext = password.encodeToByteArray()
        try {
            storeSecretUtf8(scope, publicKey, plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    override suspend fun storeSecretUtf8(scope: NodePasswordScope, publicKey: ByteArray, secretUtf8: ByteArray) {
        val legacyKey = NodePasswordStorageKeys.legacyKey(publicKey)
        prefsMutex.withLock {
            migrateLegacyToSiblingLocked(scope, publicKey, legacyKey)
            val slotKey = NodePasswordStorageKeys.scopedKey(scope, publicKey)
            putEncryptedBytesLocked(key = slotKey, aad = slotKey.encodeToByteArray(), plaintext = secretUtf8)
            prefs.remove(legacyKey)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun putEncryptedBytesLocked(key: String, aad: ByteArray, plaintext: ByteArray) {
        keyDestroyedDuringOp.set(false)
        val encoded = withContext(ioDispatcher) { encryptPlaintextRecord(aad, plaintext) }
        if (keyDestroyedDuringOp.getAndSet(false)) {
            clearAllEntriesLocked()
        }
        try {
            prefs.putString(key, encoded)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(LOG_TAG, "node password preference write failed: ${error::class.simpleName}")
            throw error
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun encryptPlaintextRecord(aad: ByteArray, plaintext: ByteArray): String = try {
        Base64.encode(aead.encrypt(plaintext, aad = aad))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(LOG_TAG, "node password not stored (keystore error): ${error::class.simpleName}")
        throw error
    }

    override suspend fun retrievePasswordOutcome(
        scope: NodePasswordScope,
        publicKey: ByteArray,
    ): NodePasswordLoadOutcome = when (val outcome = retrieveSecretUtf8Outcome(scope, publicKey)) {
        is BinarySecretLoadOutcome.Found -> try {
            NodePasswordLoadOutcome.Found(outcome.secretUtf8.decodeToString())
        } finally {
            outcome.secretUtf8.fill(0)
        }
        BinarySecretLoadOutcome.NotFound -> NodePasswordLoadOutcome.NotFound
        BinarySecretLoadOutcome.DeviceLocked -> NodePasswordLoadOutcome.DeviceLocked
        is BinarySecretLoadOutcome.IoError -> NodePasswordLoadOutcome.IoError(outcome.reason)
    }

    override suspend fun retrieveSecretUtf8Outcome(
        scope: NodePasswordScope,
        publicKey: ByteArray,
    ): BinarySecretLoadOutcome {
        val legacyKey = NodePasswordStorageKeys.legacyKey(publicKey)
        return prefsMutex.withLock {
            val slotKey = NodePasswordStorageKeys.scopedKey(scope, publicKey)
            when (val scoped = retrieveEntryBytesLocked(slotKey, aad = slotKey.encodeToByteArray())) {
                BinarySecretLoadOutcome.NotFound -> retrieveEntryBytesLocked(legacyKey, aad = publicKey)
                else -> scoped
            }
        }
    }

    private suspend fun retrieveEntryBytesLocked(key: String, aad: ByteArray): BinarySecretLoadOutcome {
        val stored = prefs.getString(key) ?: return BinarySecretLoadOutcome.NotFound
        keyDestroyedDuringOp.set(false)
        return when (val outcome = withContext(ioDispatcher) { decryptStoredBytes(aad, stored) }) {
            is RetrieveBytesOutcome.Success -> BinarySecretLoadOutcome.Found(outcome.plaintext)
            RetrieveBytesOutcome.PermanentInvalid -> {
                Log.w(LOG_TAG, "node password entry undecryptable; discarding")
                if (keyDestroyedDuringOp.getAndSet(false)) {
                    clearAllEntriesLocked()
                } else {
                    prefs.remove(key)
                }
                BinarySecretLoadOutcome.NotFound
            }
            is RetrieveBytesOutcome.TransientError -> {
                Log.w(LOG_TAG, "transient keystore error reading node password: ${outcome.reason}")
                BinarySecretLoadOutcome.IoError(outcome.reason)
            }
        }
    }

    override suspend fun deletePassword(scope: NodePasswordScope, publicKey: ByteArray) {
        val legacyKey = NodePasswordStorageKeys.legacyKey(publicKey)
        prefsMutex.withLock {
            migrateLegacyToSiblingLocked(scope, publicKey, legacyKey)
            prefs.remove(NodePasswordStorageKeys.scopedKey(scope, publicKey))
            prefs.remove(legacyKey)
        }
    }

    private suspend fun migrateLegacyToSiblingLocked(
        scope: NodePasswordScope,
        publicKey: ByteArray,
        legacyKey: String,
    ) {
        val sibling = scope.sibling()
        val siblingKey = NodePasswordStorageKeys.scopedKey(sibling, publicKey)
        if (prefs.getString(siblingKey) != null) return
        when (val legacy = retrieveEntryBytesLocked(legacyKey, aad = publicKey)) {
            is BinarySecretLoadOutcome.Found -> try {
                putEncryptedBytesLocked(
                    key = siblingKey,
                    aad = siblingKey.encodeToByteArray(),
                    plaintext = legacy.secretUtf8,
                )
            } finally {
                legacy.secretUtf8.fill(0)
            }
            BinarySecretLoadOutcome.NotFound -> Unit
            BinarySecretLoadOutcome.DeviceLocked -> throw RemoteNodeError.DeviceLocked
            is BinarySecretLoadOutcome.IoError -> throw IllegalStateException(legacy.reason)
        }
    }

    override suspend fun hasPassword(scope: NodePasswordScope, publicKey: ByteArray): Boolean = prefsMutex.withLock {
        prefs.getString(NodePasswordStorageKeys.scopedKey(scope, publicKey)) != null ||
            prefs.getString(NodePasswordStorageKeys.legacyKey(publicKey)) != null
    }

    private suspend fun clearAllEntriesLocked() {
        val staleKeys = prefs.snapshot().keys.filter { it.startsWith(NodePasswordStorageKeys.LEGACY_PREFIX) }
        for (key in staleKeys) {
            prefs.remove(key)
        }
    }

    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    private fun decryptStoredBytes(aad: ByteArray, stored: String): RetrieveBytesOutcome {
        val record = try {
            Base64.decode(stored)
        } catch (_: IllegalArgumentException) {
            return RetrieveBytesOutcome.PermanentInvalid
        }
        if (record.size < AndroidKeystoreAead.IV_BYTES + AndroidKeystoreAead.GCM_TAG_BYTES) {
            return RetrieveBytesOutcome.PermanentInvalid
        }

        return try {
            RetrieveBytesOutcome.Success(aead.decrypt(record, aad = aad))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: AEADBadTagException) {
            RetrieveBytesOutcome.PermanentInvalid
        } catch (error: Exception) {
            classifyDecryptFailure(error)
        }
    }

    private fun classifyDecryptFailure(error: Throwable): RetrieveBytesOutcome = when {
        AndroidKeystoreAead.isPermanentKeyInvalidation(error, sdkInt) ||
            AndroidKeystoreAead.isMissingKeyError(error, sdkInt) -> RetrieveBytesOutcome.PermanentInvalid
        error is AEADBadTagException || error is InvalidAlgorithmParameterException ->
            RetrieveBytesOutcome.PermanentInvalid
        error is InvalidKeyException ->
            RetrieveBytesOutcome.TransientError(error::class.simpleName ?: "InvalidKeyError")
        else -> RetrieveBytesOutcome.TransientError(error::class.simpleName ?: "DecryptError")
    }

    private sealed interface RetrieveBytesOutcome {
        class Success(val plaintext: ByteArray) : RetrieveBytesOutcome {
            override fun toString(): String = "Success(plaintext=[REDACTED])"
        }

        data object PermanentInvalid : RetrieveBytesOutcome
        data class TransientError(val reason: String) : RetrieveBytesOutcome
    }

    internal sealed interface RetrieveOutcome {
        data class Success(val password: String) : RetrieveOutcome {
            override fun toString(): String = "Success(password=[REDACTED])"
        }

        data object PermanentInvalid : RetrieveOutcome
        data class TransientError(val reason: String) : RetrieveOutcome
    }

    internal companion object {
        const val TRANSFORMATION = AndroidKeystoreAead.TRANSFORMATION
        const val GCM_TAG_BITS = AndroidKeystoreAead.GCM_TAG_BITS
        const val IV_BYTES = AndroidKeystoreAead.IV_BYTES
        private const val LOG_TAG = "NodePasswordStore"
        private const val KEY_ALIAS = "one.meshcore.node_password_key"
    }
}
