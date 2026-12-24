package one.meshcore.pathedit.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import one.meshcore.backup.ConnectionMethod
import one.meshcore.backup.ContactDto
import one.meshcore.contact.ContactService
import one.meshcore.contact.ContactStore
import one.meshcore.model.Uuid
import one.meshcore.pathedit.PathEditFixtures
import one.meshcore.pathedit.PathManagementViewModel
import one.meshcore.pathedit.RecentHopsStore
import one.meshcore.pathedit.insert
import one.meshcore.prefs.InMemoryPreferencesStore
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testDeviceDto
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w1024dp-h768dp-mdpi")
@OptIn(ExperimentalTestApi::class)
class PathEditSaveLifetimeTest {
    @Test
    fun aSaveStartedBeforeTheSheetClosesStillStoresThePath() {
        val radio = PathEditFixtures.uuid(RADIO_INDEX)
        val deviceId = PathEditFixtures.uuid(DEVICE_INDEX)
        val radioKey = ByteArray(32) { 0x01 }
        val contact = PathEditFixtures.contact(radioID = radio)
        val radioWriteStarted = CompletableDeferred<Unit>()
        val releaseRadioWrite = CompletableDeferred<Unit>()
        val runtime = TestRustRuntime(prefix = "mc1-ui-path-save-")
        val modelScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val device = testDeviceDto(
                id = deviceId,
                radioID = radio,
                publicKey = radioKey,
                connectionMethods = listOf(ConnectionMethod.Bluetooth(deviceId, "TestRadio")),
            )
            val link = TestMeshLink(
                publicKey = radioKey,
                initialContacts = listOf(contact),
            ).apply {
                commandInterceptor = { cmd, _ ->
                    if (cmd == CMD_UPDATE_CONTACT) {
                        radioWriteStarted.complete(Unit)
                        releaseRadioWrite.await()
                        listOf(byteArrayOf(TestMeshLink.RESP_OK))
                    } else {
                        null
                    }
                }
            }
            runBlocking {
                runtime.seedBackup(devices = listOf(device), contacts = listOf(contact))
                runtime.connectLink(link, transportId = deviceId, connectionMethod = device.connectionMethods.first())
            }
            val service = ContactService(store = runtime.contactStore, now = { 0L }, engine = runtime.host)
            val viewModel = PathManagementViewModel(
                scope = modelScope,
                recents = RecentHopsStore(InMemoryPreferencesStore()),
                dependencies = PathManagementViewModel.Dependencies(
                    contactService = { service },
                    radioId = { radio },
                    hashSize = { 1 },
                    errorText = { it.message.orEmpty() },
                ),
            )
            var shown by mutableStateOf(true)

            runComposeUiTest {
                setContent {
                    if (shown) PathEditingSheet(viewModel = viewModel, contact = contact, onDismiss = {})
                }
                waitUntil("the sheet loads contacts", TIMEOUT_MS) {
                    viewModel.state.value.allContacts.isNotEmpty()
                }
                waitForIdle()
                viewModel.insert(PathEditFixtures.key(HOP_PREFIX), "Hop")
                waitForIdle()

                onNodeWithText("Save").performClick()
                waitUntil("the radio write starts", TIMEOUT_MS) { radioWriteStarted.isCompleted }
                shown = false
                waitForIdle()
                releaseRadioWrite.complete(Unit)

                waitUntil("the path is stored", TIMEOUT_MS) {
                    storedPathLength(runtime.contactStore, radio, contact) == 1
                }
                val saved = runBlocking { runtime.contactStore.fetchContact(radio, contact.publicKey) }
                assertEquals(1, saved?.outPathLength)
                assertContentEquals(byteArrayOf(HOP_PREFIX.toByte()), saved?.outPath)
            }
        } finally {
            releaseRadioWrite.complete(Unit)
            modelScope.cancel()
            runtime.close()
        }
    }

    private fun storedPathLength(store: ContactStore, radio: Uuid, contact: ContactDto): Int? = runBlocking {
        store.fetchContact(radio, contact.publicKey)?.outPathLength
    }

    private companion object {
        const val RADIO_INDEX = 100
        const val DEVICE_INDEX = 101
        const val HOP_PREFIX = 0xA1
        const val CMD_UPDATE_CONTACT = 0x09
        const val TIMEOUT_MS = 5_000L
    }
}
