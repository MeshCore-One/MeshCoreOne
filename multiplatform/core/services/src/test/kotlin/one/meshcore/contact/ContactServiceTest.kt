package one.meshcore.contact

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustChatThreadStore
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testMessageDto
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ContactServiceTest {
    private companion object {
        val RADIO_ID: Uuid = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
        val SELF_KEY: ByteArray = ByteArray(32) { 0x55 }
        val TEST_KEY: ByteArray = ByteArray(32) { (it + 1).toByte() }
        const val NOW_SECONDS: Long = 1_700_000_000L
        const val CMD_ADD_UPDATE_CONTACT: Int = 0x09
        const val CMD_REMOVE_CONTACT: Int = 0x0F
        const val CMD_SHARE_CONTACT: Int = 0x10
        const val ERR_NOT_FOUND: Byte = 0x02
        const val ERR_TABLE_FULL: Byte = 0x03

        fun key(byte: Int): ByteArray = ByteArray(32) { byte.toByte() }
    }

    private class RecordingCleanup : ContactCleanupHandling {
        val invocations = mutableListOf<Pair<Uuid, ContactCleanupReason>>()

        override suspend fun handleCleanup(contactID: Uuid, reason: ContactCleanupReason, publicKey: ByteArray) {
            invocations += contactID to reason
        }
    }

    private class RecordingSync : ContactSyncCoordinator {
        var contactsChanged = 0

        override suspend fun notifyContactsChanged() {
            contactsChanged += 1
        }

        override suspend fun notifyConversationsChanged() = Unit
    }

    @Test
    fun removeContactDelegatesCleanupToRustWhileRemoveLocalContactTriggersDeletedCleanup() = runBlocking {
        val contactID = Uuid.random()
        val localID = Uuid.random()
        val pk1 = key(0x01)
        val pk2 = key(0x02)
        val c1 = testContactDto(id = contactID, radioID = RADIO_ID, publicKey = pk1, name = "Alpha", unreadCount = 3)
        val c2 = testContactDto(id = localID, radioID = RADIO_ID, publicKey = pk2, name = "Beta", unreadCount = 1)
        val link = TestMeshLink(publicKey = SELF_KEY, initialContacts = listOf(c1, c2))
        TestRustRuntime("mc1-cs-remove-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = SELF_KEY)),
                contacts = listOf(c1, c2),
                messages = listOf(testMessageDto(radioID = RADIO_ID, contactID = contactID, text = "hi")),
            )
            val activeRadio = runtime.connectLink(link)
            val cleanup = RecordingCleanup()
            val service = ContactService(
                store = runtime.contactStore,
                now = { NOW_SECONDS },
                engine = runtime.host,
                collaborators = ContactServiceCollaborators(cleanupCoordinator = cleanup),
            )
            service.notifyNodeStorageFull()
            assertTrue(service.isNodeStorageFull.value)

            service.removeContact(activeRadio, pk1)
            assertNull(runtime.contactStore.fetchContact(contactID))
            assertTrue(
                RustChatThreadStore({ activeRadio }, runtime.hostProvider)
                    .fetchDirectMessages(contactID, 10, 0).isEmpty(),
            )
            assertTrue(cleanup.invocations.isEmpty())

            service.removeLocalContact(localID, pk2)
            assertNull(runtime.contactStore.fetchContact(localID))
            assertEquals(listOf(localID to ContactCleanupReason.DELETED), cleanup.invocations)
            assertFalse(service.isNodeStorageFull.value)
        }
    }

    @Test
    fun clearContactMessagesZeroesCountersPreservesLastMessageDateAndRunsCleanup() = runTest {
        val contactID = Uuid.random()
        val lastMessageDate = 1_700_000_000.0
        TestRustRuntime("mc1-cs-clear-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = SELF_KEY)),
                contacts = listOf(
                    testContactDto(
                        id = contactID,
                        radioID = RADIO_ID,
                        publicKey = key(0x03),
                        unreadCount = 4,
                        unreadMentionCount = 2,
                        lastMessageDate = lastMessageDate,
                    ),
                ),
                messages = listOf(testMessageDto(radioID = RADIO_ID, contactID = contactID, text = "msg")),
            )
            val cleanup = RecordingCleanup()
            val service = ContactService(
                store = runtime.contactStore,
                now = { NOW_SECONDS },
                engine = runtime.host,
                collaborators = ContactServiceCollaborators(cleanupCoordinator = cleanup),
            )
            val clearedEvent = async(start = CoroutineStart.UNDISPATCHED) { service.events().first() }

            service.clearContactMessages(contactID)

            assertEquals(ContactServiceEvent.MessagesCleared(contactID), clearedEvent.await())
            assertEquals(listOf(contactID to ContactCleanupReason.CLEARED), cleanup.invocations)
            assertTrue(
                RustChatThreadStore({ RADIO_ID }, runtime.hostProvider)
                    .fetchDirectMessages(contactID, 10, 0).isEmpty(),
            )
            val updated = runtime.contactStore.fetchContact(contactID)
            assertNull(updated?.lastMessageDate)
            assertEquals(0, updated?.unreadCount)
            assertEquals(0, updated?.unreadMentionCount)
        }
    }

    @Test
    fun updateContactPreferencesHandlesBlockUnblockNicknameAndPreservesUnrelatedFields(): Unit = runBlocking {
        val contactID = Uuid.random()
        val contact = testContactDto(
            id = contactID,
            radioID = RADIO_ID,
            publicKey = key(0x04),
            nickname = "KeepMe",
            isFavorite = true,
            isMuted = true,
            unreadCount = 5,
            unreadMentionCount = 3,
        ).copy(ocvPreset = "medium", customOCVArrayString = "custom")
        TestRustRuntime("mc1-cs-prefs-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = SELF_KEY)),
                contacts = listOf(contact),
            )
            runtime.connectLink(TestMeshLink(publicKey = SELF_KEY, initialContacts = listOf(contact)))
            val cleanup = RecordingCleanup()
            val sync = RecordingSync()
            val service = ContactService(
                store = runtime.contactStore,
                now = { NOW_SECONDS },
                engine = runtime.host,
                collaborators = ContactServiceCollaborators(syncCoordinator = sync, cleanupCoordinator = cleanup),
            )

            service.updateContactPreferences(contactID, isFavorite = true)
            var updated = runtime.contactStore.fetchContact(contactID)!!
            assertEquals("KeepMe", updated.nickname)
            assertTrue(updated.isMuted)
            assertEquals(5, updated.unreadCount)
            assertEquals(3, updated.unreadMentionCount)
            assertTrue(cleanup.invocations.isEmpty())

            service.updateContactPreferences(contactID, isBlocked = true)
            updated = runtime.contactStore.fetchContact(contactID)!!
            assertTrue(updated.isBlocked)
            assertEquals(0, updated.unreadCount)
            assertEquals("KeepMe", updated.nickname)
            assertEquals("medium", updated.ocvPreset)
            assertEquals("custom", updated.customOCVArrayString)
            assertEquals(listOf(contactID to ContactCleanupReason.BLOCKED), cleanup.invocations)

            service.updateContactPreferences(contactID, isBlocked = false)
            assertFalse(runtime.contactStore.fetchContact(contactID)!!.isBlocked)
            assertEquals(ContactCleanupReason.UNBLOCKED, cleanup.invocations.last().second)

            service.updateContactPreferences(contactID, nickname = "  Rico  ")
            assertEquals("Rico", runtime.contactStore.fetchContact(contactID)!!.nickname)
            service.updateContactPreferences(contactID, nickname = "   ")
            assertNull(runtime.contactStore.fetchContact(contactID)!!.nickname)

            val beforeSync = sync.contactsChanged
            service.updateContactAvatar(contactID, imageData = byteArrayOf(0x01, 0x02))
            assertEquals(beforeSync + 1, sync.contactsChanged)
            assertNotNull(runtime.contactStore.fetchContact(contactID)!!.avatarCacheKey)
        }
    }

    @Test
    fun resetPathFloodRoutesContactThroughRadioAndStore() = runBlocking {
        val pk = key(0x05)
        val contact = testContactDto(
            id = Uuid.random(),
            radioID = RADIO_ID,
            publicKey = pk,
            name = "Routed",
            outPathLength = 2,
            outPath = byteArrayOf(0xAA.toByte(), 0xBB.toByte()),
        )
        val link = TestMeshLink(publicKey = SELF_KEY, initialContacts = listOf(contact))
        TestRustRuntime("mc1-cs-reset-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = SELF_KEY)),
                contacts = listOf(contact),
            )
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)

            service.resetPath(activeRadio, pk)

            assertEquals(1, link.resetPathPublicKeys.size)
            assertTrue(link.resetPathPublicKeys.single().contentEquals(pk))
            val reset = runtime.contactStore.fetchContact(activeRadio, pk)
            assertEquals(CONTACT_FLOOD_PATH_SENTINEL, reset?.outPathLength)
        }
    }

    @Test
    fun addOrUpdateContactPersistsUnderCallerRadioIdAndMapsTableFull(): Unit = runBlocking {
        val otherRadio = Uuid.random()
        val pk = key(0x06)
        val link = TestMeshLink(publicKey = SELF_KEY)
        TestRustRuntime("mc1-cs-add-").use { runtime ->
            runtime.seedBackup(devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = SELF_KEY)))
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)

            service.addOrUpdateContact(
                activeRadio,
                ContactFrame(
                    publicKey = pk,
                    type = ContactType.CHAT,
                    flags = 0,
                    outPathLength = CONTACT_FLOOD_PATH_SENTINEL,
                    outPath = ByteArray(0),
                    name = "Added",
                    lastAdvertTimestamp = NOW_SECONDS,
                    latitude = 0.0,
                    longitude = 0.0,
                    lastModified = NOW_SECONDS,
                ),
            )

            assertTrue(link.sentFrames.any { it.firstOrNull()?.toInt() == CMD_ADD_UPDATE_CONTACT })
            val stored = runtime.contactStore.fetchContact(activeRadio, pk)
            assertEquals("Added", stored?.name)
            assertEquals(activeRadio, stored?.radioID)
            assertTrue(runtime.contactStore.fetchContacts(otherRadio).isEmpty())

            link.commandInterceptor = { cmd, _ ->
                if (cmd == CMD_ADD_UPDATE_CONTACT) listOf(byteArrayOf(TestMeshLink.RESP_ERR, ERR_TABLE_FULL)) else null
            }
            assertFailsWith<ContactServiceError.ContactTableFull> {
                service.addOrUpdateContact(
                    activeRadio,
                    ContactFrame(
                        publicKey = key(0x07),
                        type = ContactType.CHAT,
                        flags = 0,
                        outPathLength = CONTACT_FLOOD_PATH_SENTINEL,
                        outPath = ByteArray(0),
                        name = "Overflow",
                        lastAdvertTimestamp = NOW_SECONDS,
                        latitude = 0.0,
                        longitude = 0.0,
                        lastModified = NOW_SECONDS,
                    ),
                )
            }
        }
    }

    @Test
    fun removeContactNotFoundAndShareContactTableFullMapErrors(): Unit = runBlocking {
        val pk = key(0x08)
        val contact = testContactDto(id = Uuid.random(), radioID = RADIO_ID, publicKey = pk, name = "Ghost")
        val link = TestMeshLink(publicKey = SELF_KEY, initialContacts = listOf(contact)).apply {
            commandInterceptor = { cmd, _ ->
                when (cmd) {
                    CMD_REMOVE_CONTACT -> listOf(byteArrayOf(TestMeshLink.RESP_ERR, ERR_NOT_FOUND))
                    CMD_SHARE_CONTACT -> listOf(byteArrayOf(TestMeshLink.RESP_ERR, ERR_TABLE_FULL))
                    else -> null
                }
            }
        }
        TestRustRuntime("mc1-cs-err-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = SELF_KEY)),
                contacts = listOf(contact),
            )
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)

            service.removeContact(activeRadio, pk)
            assertNull(runtime.contactStore.fetchContact(activeRadio, pk))
            assertFailsWith<ContactServiceError.ContactNotFound> { service.removeContact(activeRadio, pk) }
            assertFailsWith<ContactServiceError.ShareContactUnavailable> { service.shareContact(pk) }
        }
    }

    @Test
    fun markHeardDualWritesDiscoverStampsPhoneClockAndSwallowsTouchFailure() = runBlocking {
        val pk = key(0x42)
        TestRustRuntime("mc1-mark-heard-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = SELF_KEY)),
                contacts = listOf(
                    testContactDto(
                        id = Uuid.random(),
                        radioID = RADIO_ID,
                        publicKey = pk,
                        name = "Hilltop",
                        lastAdvertTimestamp = 50,
                        lastModified = 50,
                    ),
                ),
            )
            val service = ContactService(store = runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)
            service.markHeard(RADIO_ID, pk)

            val discovered = runtime.discoveredNodeStore.list(RADIO_ID).single()
            assertEquals("Hilltop", discovered.name)
            assertEquals(NOW_SECONDS, discovered.lastHeardEpochSeconds)
            assertTrue(discovered.publicKey.contentEquals(pk))

            val updated = runtime.contactStore.fetchContact(RADIO_ID, pk)!!
            assertEquals(NOW_SECONDS, updated.lastHeardTimestamp)
            assertEquals(50, updated.lastModified)
            assertEquals(50, updated.lastAdvertTimestamp)

            var touchCalls = 0
            val flakyStore = object : ContactStore by runtime.contactStore {
                override suspend fun touchContactHeard(
                    radioID: Uuid,
                    publicKey: ByteArray,
                    atEpochSeconds: Long,
                ): Boolean {
                    touchCalls += 1
                    error("transient touch failure")
                }
            }
            ContactService(store = flakyStore, now = { NOW_SECONDS + 10 }, engine = runtime.host)
                .markHeard(RADIO_ID, pk)
            assertEquals(1, touchCalls)
        }
    }

    @Test
    fun discoverPathWritesOutPathAndMapsMissingContact() = runBlocking {
        val pk = key(0x33)
        val outPath = byteArrayOf(0x10, 0x20, 0x30)
        val contact = testContactDto(
            id = Uuid.random(),
            radioID = RADIO_ID,
            publicKey = pk,
            name = "Far",
            outPathLength = CONTACT_FLOOD_PATH_SENTINEL,
            outPath = byteArrayOf(0xAB.toByte()),
        )
        val link = TestMeshLink(publicKey = SELF_KEY, initialContacts = listOf(contact)).apply {
            onPathDiscovery = { destKey ->
                listOf(
                    TestMeshLink.sentFrame(byteArrayOf(1, 2, 3, 4), 10_000u),
                    byteArrayOf(TestMeshLink.PUSH_PATH_DISCOVERY_RESPONSE, 0x00) +
                        destKey.copyOf(6) +
                        byteArrayOf(3) + outPath +
                        byteArrayOf(0),
                )
            }
        }
        TestRustRuntime("mc1-cs-discover-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = SELF_KEY)),
                contacts = listOf(contact),
            )
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { NOW_SECONDS }, engine = runtime.host)

            assertFailsWith<ContactServiceError.ContactNotFound> {
                service.discoverPath(activeRadio, key(0x99))
            }

            val returned = service.discoverPath(activeRadio, pk)
            assertEquals(3, returned.outPathLength)
            val updated = runtime.contactStore.fetchContact(activeRadio, pk)!!
            assertEquals(3, updated.outPathLength)
            assertTrue(updated.outPath.contentEquals(outPath))
        }
    }

    @Test
    fun setContactFavoriteAndTelemetryPermissionsEnforceDeviceWriteAndMissingGuard() = runBlocking {
        val contactID = Uuid.random()
        val pk = key(0x09)
        val contact = testContactDto(
            id = contactID,
            radioID = RADIO_ID,
            publicKey = pk,
            name = "TestContact",
            flags = 0,
            isFavorite = false,
        )
        val link = TestMeshLink(publicKey = SELF_KEY, initialContacts = listOf(contact))
        TestRustRuntime("mc1-cs-fav-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = SELF_KEY)),
                contacts = listOf(contact),
            )
            runtime.connectLink(link)
            val sync = RecordingSync()
            val service = ContactService(
                store = runtime.contactStore,
                now = { NOW_SECONDS },
                engine = runtime.host,
                collaborators = ContactServiceCollaborators(syncCoordinator = sync),
            )

            service.setContactFavorite(contactID, isFavorite = true)
            assertTrue(link.sentFrames.any { it.firstOrNull()?.toInt() == CMD_ADD_UPDATE_CONTACT })
            assertTrue(runtime.contactStore.fetchContact(contactID)?.isFavorite == true)

            val callsBefore = link.sentFrames.size
            val syncBefore = sync.contactsChanged
            assertFailsWith<ContactServiceError.ContactNotFound> {
                service.setTelemetryPermissions(
                    contactID = Uuid.random(),
                    shareBase = true,
                    shareLocation = true,
                    shareEnvironment = true,
                )
            }
            assertEquals(callsBefore, link.sentFrames.size)
            assertEquals(syncBefore, sync.contactsChanged)
        }
    }

    @Test
    fun exportContactURIDelegatesToTheWireProducer() {
        val uri = ContactService.exportContactURI("Node", TEST_KEY, ContactType.CHAT)
        assertEquals(ContactCardUri.export("Node", TEST_KEY, ContactType.CHAT), uri)
        assertTrue(uri.startsWith("meshcore://contact/add?name=Node"))
    }
}
