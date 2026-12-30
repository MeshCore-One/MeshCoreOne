package one.meshcore.remotenode

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
        store.storePassword(NodePasswordScope.REMOTE_ADMIN, PUBLIC_KEY, PASSWORD)
        assertEquals(PASSWORD, store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, PUBLIC_KEY))
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        assertTrue(keyStore.containsAlias(KEY_ALIAS))
        keyStore.deleteEntry(KEY_ALIAS)
        assertFalse(keyStore.containsAlias(KEY_ALIAS))
        assertNull(store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, PUBLIC_KEY))
        assertFalse(store.hasPassword(NodePasswordScope.REMOTE_ADMIN, PUBLIC_KEY))
        assertNull(prefs.getString(PREF_KEY))
    }

    private companion object {
        const val SHARED_TEST_PACKAGE = "one.meshcore.test"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "one.meshcore.node_password_key"
        const val PASSWORD = "mesh-node-secret"
        const val PUBLIC_KEY_LENGTH = 32
        const val PUBLIC_KEY_FILL = 0x5A

        val PUBLIC_KEY = ByteArray(PUBLIC_KEY_LENGTH) { PUBLIC_KEY_FILL.toByte() }
        val PREF_KEY = NodePasswordStorageKeys.scopedKey(NodePasswordScope.REMOTE_ADMIN, PUBLIC_KEY)
    }
}

@RunWith(AndroidJUnit4::class)
class KeystoreNodePasswordStoreInstrumentedTest {

    private val publicKey = ByteArray(32) { 0xAB.toByte() }

    @Test
    fun roundTripStoresAndRetrieves() = runBlocking {
        val store = KeystoreNodePasswordStore(InMemoryPreferencesStore(), Dispatchers.IO)
        store.storePassword(NodePasswordScope.REMOTE_ADMIN, publicKey, "hunter2")
        assertTrue(store.hasPassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
        assertEquals("hunter2", store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
    }

    @Test
    fun overwriteKeepsLatest() = runBlocking {
        val store = KeystoreNodePasswordStore(InMemoryPreferencesStore(), Dispatchers.IO)
        store.storePassword(NodePasswordScope.REMOTE_ADMIN, publicKey, "first")
        store.storePassword(NodePasswordScope.REMOTE_ADMIN, publicKey, "second")
        assertEquals("second", store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
    }

    @Test
    fun deleteRemovesEntry() = runBlocking {
        val store = KeystoreNodePasswordStore(InMemoryPreferencesStore(), Dispatchers.IO)
        store.storePassword(NodePasswordScope.REMOTE_ADMIN, publicKey, "gone")
        store.deletePassword(NodePasswordScope.REMOTE_ADMIN, publicKey)
        assertFalse(store.hasPassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
        assertNull(store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
    }

    @Test
    fun undecryptableEntryTreatedAsAbsentAndDeleted() = runBlocking {
        val prefs = InMemoryPreferencesStore()
        val store = KeystoreNodePasswordStore(prefs, Dispatchers.IO)
        store.storePassword(NodePasswordScope.REMOTE_ADMIN, publicKey, "valid")
        prefs.putString(
            NodePasswordStorageKeys.scopedKey(NodePasswordScope.REMOTE_ADMIN, publicKey),
            "!!!not-decryptable!!!",
        )

        assertNull(store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
        assertFalse(store.hasPassword(NodePasswordScope.REMOTE_ADMIN, publicKey))
    }
}
