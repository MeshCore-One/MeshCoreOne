package one.meshcore.remotenode

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import one.meshcore.model.toUppercaseHex
import one.meshcore.prefs.PreferencesStore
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
) : NodePasswordStore {
    private val prefsMutex = Mutex()
    private val keyDestroyedDuringOp = AtomicBoolean(false)

    private val aead = AndroidKeystoreAead(
        keyProvider = keyProvider,
        onKeyDestroyed = {
            keyDestroyedDuringOp.set(true)
            Log.w(LOG_TAG, "node password keystore key invalidated; previously saved passwords cannot be decrypted")
            onKeyDestroyed()
        },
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

    @Suppress("TooGenericExceptionCaught")
    override suspend fun storePassword(publicKey: ByteArray, password: String) {
        val key = prefKey(publicKey)
        prefsMutex.withLock {
            keyDestroyedDuringOp.set(false)
            val encoded = withContext(ioDispatcher) { encryptPasswordRecord(publicKey, password) }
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
    }

    @Suppress("TooGenericExceptionCaught")
    private fun encryptPasswordRecord(publicKey: ByteArray, password: String): String {
        val plaintext = password.encodeToByteArray()
        return try {
            Base64.encode(aead.encrypt(plaintext, aad = publicKey))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(LOG_TAG, "node password not stored (keystore error): ${error::class.simpleName}")
            throw error
        } finally {
            plaintext.fill(0)
        }
    }

    override suspend fun retrievePassword(publicKey: ByteArray): String? =
        when (val outcome = retrievePasswordOutcome(publicKey)) {
            is NodePasswordLoadOutcome.Found -> outcome.password
            NodePasswordLoadOutcome.NotFound,
            NodePasswordLoadOutcome.DeviceLocked,
            is NodePasswordLoadOutcome.IoError,
            -> null
        }

    override suspend fun retrievePasswordOutcome(publicKey: ByteArray): NodePasswordLoadOutcome {
        val key = prefKey(publicKey)
        return prefsMutex.withLock {
            val stored = prefs.getString(key) ?: return@withLock NodePasswordLoadOutcome.NotFound
            keyDestroyedDuringOp.set(false)
            when (val outcome = withContext(ioDispatcher) { decryptStored(publicKey, stored) }) {
                is RetrieveOutcome.Success -> NodePasswordLoadOutcome.Found(outcome.password)
                RetrieveOutcome.PermanentInvalid -> {
                    Log.w(LOG_TAG, "node password entry undecryptable; discarding")
                    if (keyDestroyedDuringOp.getAndSet(false)) {
                        clearAllEntriesLocked()
                    } else {
                        prefs.remove(key)
                    }
                    NodePasswordLoadOutcome.NotFound
                }
                is RetrieveOutcome.TransientError -> {
                    Log.w(LOG_TAG, "transient keystore error reading node password: ${outcome.reason}")
                    NodePasswordLoadOutcome.IoError(outcome.reason)
                }
            }
        }
    }

    override suspend fun deletePassword(publicKey: ByteArray) {
        prefsMutex.withLock {
            prefs.remove(prefKey(publicKey))
        }
    }

    override suspend fun hasPassword(publicKey: ByteArray): Boolean =
        prefsMutex.withLock { prefs.getString(prefKey(publicKey)) != null }

    private suspend fun clearAllEntriesLocked() {
        val staleKeys = prefs.snapshot().keys.filter { it.startsWith(KEY_PREFIX) }
        for (key in staleKeys) {
            prefs.remove(key)
        }
    }

    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    private fun decryptStored(publicKey: ByteArray, stored: String): RetrieveOutcome {
        val record = try {
            Base64.decode(stored)
        } catch (_: IllegalArgumentException) {
            return RetrieveOutcome.PermanentInvalid
        }
        if (record.size < AndroidKeystoreAead.IV_BYTES + AndroidKeystoreAead.GCM_TAG_BYTES) {
            return RetrieveOutcome.PermanentInvalid
        }

        return try {
            RetrieveOutcome.Success(decryptWithAead(record, aad = publicKey))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: AEADBadTagException) {
            RetrieveOutcome.PermanentInvalid
        } catch (error: Exception) {
            classifyDecryptFailure(error)
        }
    }

    private fun decryptWithAead(record: ByteArray, aad: ByteArray?): String {
        val plaintext = aead.decrypt(record, aad = aad)
        return try {
            plaintext.decodeToString()
        } finally {
            plaintext.fill(0)
        }
    }

    private fun classifyDecryptFailure(error: Throwable): RetrieveOutcome = when {
        AndroidKeystoreAead.isPermanentKeyInvalidation(error) ||
            AndroidKeystoreAead.isMissingKeyError(error) -> RetrieveOutcome.PermanentInvalid
        error is AEADBadTagException || error is InvalidAlgorithmParameterException -> RetrieveOutcome.PermanentInvalid
        error is InvalidKeyException -> RetrieveOutcome.TransientError(error::class.simpleName ?: "InvalidKeyError")
        else -> RetrieveOutcome.TransientError(error::class.simpleName ?: "DecryptError")
    }

    private fun prefKey(publicKey: ByteArray): String = KEY_PREFIX + publicKey.toUppercaseHex()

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
        private const val KEY_PREFIX = "nodepw."
    }
}
