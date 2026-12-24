package one.meshcore.remotenode

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import one.meshcore.model.toUppercaseHex
import one.meshcore.prefs.InMemoryPreferencesStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore

@RunWith(AndroidJUnit4::class)
class KeystoreBackupRestoreInstrumentedTest {
    @Test
    fun restoredCiphertextWithoutTheKeystoreKeyIsDiscarded() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(SHARED_TEST_PACKAGE, target.packageName)
        val prefs = InMemoryPreferencesStore()
        val store = KeystoreNodePasswordStore(prefs, Dispatchers.IO)
        store.storePassword(PUBLIC_KEY, PASSWORD)
        assertEquals(PASSWORD, store.retrievePassword(PUBLIC_KEY))
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        assertTrue(keyStore.containsAlias(KEY_ALIAS))
        keyStore.deleteEntry(KEY_ALIAS)
        assertFalse(keyStore.containsAlias(KEY_ALIAS))
        assertNull(store.retrievePassword(PUBLIC_KEY))
        assertFalse(store.hasPassword(PUBLIC_KEY))
        assertNull(prefs.getString(PREF_KEY))
    }

    private companion object {
        const val SHARED_TEST_PACKAGE = "one.meshcore.test"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "one.meshcore.node_password_key"
        const val PASSWORD = "mesh-node-secret"
        const val PUBLIC_KEY_LENGTH = 32
        const val PUBLIC_KEY_FILL = 0x5A
        const val PREF_PREFIX = "nodepw."

        val PUBLIC_KEY = ByteArray(PUBLIC_KEY_LENGTH) { PUBLIC_KEY_FILL.toByte() }
        val PREF_KEY = PREF_PREFIX + PUBLIC_KEY.toUppercaseHex()
    }
}

@RunWith(AndroidJUnit4::class)
class KeystoreNodePasswordStoreInstrumentedTest {

    private val publicKey = ByteArray(32) { 0xAB.toByte() }

    @Test
    fun roundTripStoresAndRetrieves() = runBlocking {
        val store = KeystoreNodePasswordStore(InMemoryPreferencesStore(), Dispatchers.IO)
        store.storePassword(publicKey, "hunter2")
        assertTrue(store.hasPassword(publicKey))
        assertEquals("hunter2", store.retrievePassword(publicKey))
    }

    @Test
    fun overwriteKeepsLatest() = runBlocking {
        val store = KeystoreNodePasswordStore(InMemoryPreferencesStore(), Dispatchers.IO)
        store.storePassword(publicKey, "first")
        store.storePassword(publicKey, "second")
        assertEquals("second", store.retrievePassword(publicKey))
    }

    @Test
    fun deleteRemovesEntry() = runBlocking {
        val store = KeystoreNodePasswordStore(InMemoryPreferencesStore(), Dispatchers.IO)
        store.storePassword(publicKey, "gone")
        store.deletePassword(publicKey)
        assertFalse(store.hasPassword(publicKey))
        assertNull(store.retrievePassword(publicKey))
    }

    @Test
    fun undecryptableEntryTreatedAsAbsentAndDeleted() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val store = KeystoreNodePasswordStore(prefs, Dispatchers.IO)
        store.storePassword(publicKey, "valid")
        prefs.putString("nodepw." + publicKey.toUppercaseHex(), "!!!not-decryptable!!!")

        assertNull(store.retrievePassword(publicKey))
        assertFalse(store.hasPassword(publicKey))
    }
}
