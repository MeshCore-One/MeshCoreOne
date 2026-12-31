package one.meshcore.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class KeystoreKeyMissingException : IllegalStateException("Keystore key missing")

interface KeystoreSecretKeyProvider {
    fun existingSecretKey(): SecretKey?

    fun getOrCreateSecretKey(): SecretKey

    fun evictCachedKey() = Unit

    fun deleteKey(): Boolean = false
}

class AndroidKeystoreAead constructor(
    private val keyProvider: KeystoreSecretKeyProvider,
    private val onKeyDestroyed: () -> Unit = {},
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) {
    constructor(
        keyAlias: String,
        onKeyDestroyed: () -> Unit = {},
    ) : this(DefaultKeystoreSecretKeyProvider(keyAlias), onKeyDestroyed)

    @Suppress("TooGenericExceptionCaught")
    fun encrypt(plaintext: ByteArray, aad: ByteArray? = null): ByteArray = try {
        encryptOnce(plaintext, aad)
    } catch (error: Exception) {
        when {
            isMissingKeyError(error, sdkInt) -> {
                keyProvider.evictCachedKey()
                encryptOnce(plaintext, aad)
            }
            isPermanentKeyInvalidation(error, sdkInt) -> {
                if (keyProvider.deleteKey()) onKeyDestroyed()
                encryptOnce(plaintext, aad)
            }
            else -> throw error
        }
    }

    private fun encryptOnce(plaintext: ByteArray, aad: ByteArray?): ByteArray {
        var keyAcquired = false
        return try {
            val key = keyProvider.getOrCreateSecretKey()
            keyAcquired = true
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.ENCRYPT_MODE, key)
                if (aad != null) updateAAD(aad)
            }
            cipher.iv + cipher.doFinal(plaintext)
        } catch (error: GeneralSecurityException) {
            if (keyAcquired && shouldEvictOnError(error)) keyProvider.evictCachedKey()
            throw error
        } catch (error: ProviderException) {
            if (!isPermanentKeyInvalidation(error, sdkInt)) keyProvider.evictCachedKey()
            throw error
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun decrypt(payload: ByteArray, aad: ByteArray? = null): ByteArray {
        require(payload.size >= IV_BYTES + GCM_TAG_BYTES) { "Encrypted payload too short" }
        return try {
            val key = keyProvider.existingSecretKey() ?: throw KeystoreKeyMissingException()
            val iv = payload.copyOf(IV_BYTES)
            val ciphertext = payload.copyOfRange(IV_BYTES, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                if (aad != null) updateAAD(aad)
            }
            cipher.doFinal(ciphertext)
        } catch (error: Exception) {
            when {
                isPermanentKeyInvalidation(error, sdkInt) -> if (keyProvider.deleteKey()) onKeyDestroyed()
                shouldEvictOnError(error) || error is ProviderException -> keyProvider.evictCachedKey()
            }
            throw error
        }
    }

    private fun shouldEvictOnError(error: Throwable): Boolean = !isPermanentKeyInvalidation(error, sdkInt) &&
        (error is UnrecoverableKeyException || error is InvalidKeyException)

    class DefaultKeystoreSecretKeyProvider(private val keyAlias: String) : KeystoreSecretKeyProvider {
        private val keyLock = Any()

        @Volatile
        private var cachedKey: SecretKey? = null

        override fun existingSecretKey(): SecretKey? = synchronized(keyLock) { existingSecretKeyLocked() }

        override fun getOrCreateSecretKey(): SecretKey = synchronized(keyLock) { getOrCreateSecretKeyLocked() }

        override fun evictCachedKey() {
            synchronized(keyLock) { cachedKey = null }
        }

        override fun deleteKey(): Boolean = synchronized(keyLock) {
            val hadCachedKey = cachedKey != null
            cachedKey = null
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existed = keyStore.containsAlias(keyAlias)
            if (existed) keyStore.deleteEntry(keyAlias)
            existed || hadCachedKey
        }

        private fun existingSecretKeyLocked(): SecretKey? {
            cachedKey?.let { return it }
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            return (keyStore.getKey(keyAlias, null) as? SecretKey)?.also { cachedKey = it }
        }

        private fun getOrCreateSecretKeyLocked(): SecretKey {
            existingSecretKeyLocked()?.let { return it }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(KEY_SIZE_BITS)
                    .build(),
            )
            return generator.generateKey().also { cachedKey = it }
        }
    }

    companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
        const val GCM_TAG_BYTES = GCM_TAG_BITS / Byte.SIZE_BITS
        const val IV_BYTES = 12
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_SIZE_BITS = 256
        private const val MAX_CAUSE_DEPTH = 8
        private val TRANSIENT_ERROR_HINTS = listOf(
            "transient",
            "busy",
            "timeout",
            "ipc",
            "binder",
            "system error",
        )

        fun isPermanentKeyInvalidation(error: Throwable, sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
            hasCause(error) { cause ->
                cause is KeyPermanentlyInvalidatedException ||
                    isTiramisuCorruptedKeyError(cause, sdkInt) ||
                    isPreTiramisuPermanentKeyError(cause, sdkInt)
            }

        fun isMissingKeyError(error: Throwable, sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
            hasCause(error) { cause ->
                cause is KeystoreKeyMissingException ||
                    isTiramisuMissingKeyError(cause, sdkInt) ||
                    isPreTiramisuMissingKeyError(cause, sdkInt)
            }

        private fun isTiramisuMissingKeyError(cause: Throwable, sdkInt: Int): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                sdkInt >= Build.VERSION_CODES.TIRAMISU &&
                TiramisuKeyStoreErrors.isMissingKey(cause)

        private fun isTiramisuCorruptedKeyError(cause: Throwable, sdkInt: Int): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                sdkInt >= Build.VERSION_CODES.TIRAMISU &&
                TiramisuKeyStoreErrors.isCorruptedKey(cause)

        private fun isPreTiramisuMissingKeyError(cause: Throwable, sdkInt: Int): Boolean =
            sdkInt < Build.VERSION_CODES.TIRAMISU &&
                cause is UnrecoverableKeyException &&
                cause.message?.contains("not found", ignoreCase = true) == true

        private fun isPreTiramisuPermanentKeyError(cause: Throwable, sdkInt: Int): Boolean {
            if (sdkInt >= Build.VERSION_CODES.TIRAMISU) return false
            if (cause !is UnrecoverableKeyException && cause !is InvalidKeyException) return false
            if (isPreTiramisuMissingKeyError(cause, sdkInt)) return false
            val message = cause.message.orEmpty()
            return TRANSIENT_ERROR_HINTS.none { hint -> message.contains(hint, ignoreCase = true) }
        }

        private inline fun hasCause(error: Throwable, predicate: (Throwable) -> Boolean): Boolean =
            generateSequence(error) { it.cause }.take(MAX_CAUSE_DEPTH).any(predicate)
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private object TiramisuKeyStoreErrors {
    fun isMissingKey(cause: Throwable): Boolean = cause is android.security.KeyStoreException &&
        !cause.isTransientFailure &&
        !cause.isSystemError &&
        cause.numericErrorCode == android.security.KeyStoreException.ERROR_KEY_DOES_NOT_EXIST

    fun isCorruptedKey(cause: Throwable): Boolean = cause is android.security.KeyStoreException &&
        !cause.isTransientFailure &&
        !cause.isSystemError &&
        cause.numericErrorCode == android.security.KeyStoreException.ERROR_KEY_CORRUPTED
}
