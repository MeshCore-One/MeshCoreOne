package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import one.meshcore.chat.ChannelMessageNotice
import one.meshcore.chat.IngestNotifier
import one.meshcore.chat.ResolvedContact
import one.meshcore.model.ContactType
import one.meshcore.model.Uuid
import one.meshcore.model.decodeHex
import one.meshcore.model.toUppercaseHex
import one.meshcore.notification.ActiveConversationState
import one.meshcore.notification.ConversationKey
import one.meshcore.notification.NotificationCoordinator
import one.meshcore.notification.RecordingPoster
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.remotenode.LocalizedLengthSymbols
import one.meshcore.remotenode.MeasurementSystem
import one.meshcore.remotenode.NodePasswordScope
import one.meshcore.remotenode.RemoteNodeService
import one.meshcore.remotenode.testSession
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.stores.RustBlockedChannelSenderStore
import one.meshcore.testing.fixtures.loadRepoFixture
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private val TEST_RADIO_ID: Uuid = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")

private fun testKey(byte: Int): ByteArray = ByteArray(32) { byte.toByte() }

private data class DeletedChannelSenderCall(val senderName: String, val radioID: Uuid)

private class RecordingSenderDeleter : ChannelMessageDeleting {
    val calls = mutableListOf<DeletedChannelSenderCall>()

    override suspend fun deleteChannelMessages(senderName: String, radioID: Uuid) {
        calls += DeletedChannelSenderCall(senderName, radioID)
    }
}

private class RecordingSyncCoordinator : ContactSyncCoordinator {
    var contactsChanged = 0
    var conversationsChanged = 0

    override suspend fun notifyContactsChanged() {
        contactsChanged += 1
    }

    override suspend fun notifyConversationsChanged() {
        conversationsChanged += 1
    }
}

private class RecordingNotifications : ContactNotificationCleanup {
    val removedForContactIDs = mutableListOf<Uuid>()
    var badgeUpdates = 0

    override suspend fun removeDeliveredNotifications(contactID: Uuid) {
        removedForContactIDs += contactID
    }

    override suspend fun updateBadgeCount() {
        badgeUpdates += 1
    }
}

private class RecordingRemoteCleanup : RemoteNodeSessionCleanup {
    val removedPublicKeys = mutableListOf<ByteArray>()

    override suspend fun removeSession(publicKey: ByteArray) {
        removedPublicKeys += publicKey.copyOf()
    }
}

private class RecordingIngestNotifier : IngestNotifier {
    val removedDeliveredForContactIDs = mutableListOf<Uuid>()
    var badgeUpdates = 0

    override suspend fun postDirectMessage(
        contact: ResolvedContact,
        text: String,
        messageID: Uuid,
        hasSelfMention: Boolean,
    ) = Unit

    override suspend fun postChannelMessage(notice: ChannelMessageNotice) = Unit

    override suspend fun recordUnresolvedChannel(channelIndex: Int, radioID: Uuid, senderTimestamp: Long) = Unit

    override suspend fun updateBadge() {
        badgeUpdates += 1
    }

    override suspend fun removeDeliveredForContact(contactID: Uuid) {
        removedDeliveredForContactIDs += contactID
    }

    override suspend fun notifyConversationsChanged() = Unit
}

@OptIn(ExperimentalCoroutinesApi::class)
class BlockedChannelSenderServiceTest {
    private class Fixture(val runtime: TestRustRuntime, deleter: ChannelMessageDeleting? = null) : AutoCloseable {
        val senderStore = RustBlockedChannelSenderStore(runtime.hostProvider)
        val channelMessages = RecordingSenderDeleter()
        val syncCoordinator = RecordingSyncCoordinator()
        var clock = 1_700_000_000L

        val service = BlockedChannelSenderService(
            store = senderStore,
            channelMessageDeleter = deleter ?: channelMessages,
            syncCoordinator = syncCoordinator,
            now = { clock },
            newId = { Uuid.random() },
        )

        suspend fun seedRadio() {
            runtime.seedBackup(devices = listOf(testDeviceDto(radioID = TEST_RADIO_ID, publicKey = testKey(0x01))))
        }

        override fun close() = runtime.close()
    }

    @Test
    fun blockPersistsDeletesChannelMessagesAndNotifiesConversations() = runTest {
        Fixture(TestRustRuntime("mc1-blk-add-", ioDispatcher = UnconfinedTestDispatcher(testScheduler))).use { f ->
            f.seedRadio()

            f.service.blockSender(TEST_RADIO_ID, "Spammer")

            val stored = f.service.blockedSenders(TEST_RADIO_ID)
            assertEquals(listOf("Spammer"), stored.map { it.name })
            assertEquals(1, f.channelMessages.calls.size)
            assertEquals("Spammer", f.channelMessages.calls[0].senderName)
            assertEquals(TEST_RADIO_ID, f.channelMessages.calls[0].radioID)
            assertEquals(1, f.syncCoordinator.conversationsChanged)
        }
    }

    @Test
    fun unblockRemovesWithoutDeletingMessages() = runTest {
        Fixture(TestRustRuntime("mc1-blk-rm-", ioDispatcher = UnconfinedTestDispatcher(testScheduler))).use { f ->
            f.seedRadio()
            f.service.blockSender(TEST_RADIO_ID, "Spammer")
            f.channelMessages.calls.clear()

            f.service.unblockSender(TEST_RADIO_ID, "Spammer")

            assertTrue(f.service.blockedSenders(TEST_RADIO_ID).isEmpty())
            assertTrue(f.channelMessages.calls.isEmpty())
        }
    }

    @Test
    fun blockingTheSameNameTwiceKeepsOneRowAndTakesTheNewDate() = runTest {
        Fixture(TestRustRuntime("mc1-blk-dup-", ioDispatcher = UnconfinedTestDispatcher(testScheduler))).use { f ->
            f.seedRadio()
            f.clock = 100L
            f.service.blockSender(TEST_RADIO_ID, "Spammer")
            f.clock = 200L
            f.service.blockSender(TEST_RADIO_ID, "Spammer")

            val stored = f.service.blockedSenders(TEST_RADIO_ID)
            assertEquals(1, stored.size)
            assertEquals(200.0, stored[0].dateBlocked)
        }
    }

    @Test
    fun blockedSendersAreListedNewestFirst() = runTest {
        Fixture(TestRustRuntime("mc1-blk-order-", ioDispatcher = UnconfinedTestDispatcher(testScheduler))).use { f ->
            f.seedRadio()
            f.clock = 100L
            f.service.blockSender(TEST_RADIO_ID, "Older")
            f.clock = 200L
            f.service.blockSender(TEST_RADIO_ID, "Newer")

            val stored = f.service.blockedSenders(TEST_RADIO_ID)
            assertEquals(listOf("Newer", "Older"), stored.map { it.name })
        }
    }

    @Test
    fun purgeExistingMessagesForBlockedNamesDeletesEachName() = runTest {
        Fixture(TestRustRuntime("mc1-blk-purge-", ioDispatcher = UnconfinedTestDispatcher(testScheduler))).use { f ->
            f.service.purgeExistingMessagesForBlockedNames(
                TEST_RADIO_ID,
                setOf("Spammer", "Bot", ""),
            )

            assertEquals(2, f.channelMessages.calls.size)
            assertEquals(setOf("Spammer", "Bot"), f.channelMessages.calls.map { it.senderName }.toSet())
        }
    }

    @Test
    fun purgeExistingMessagesForBlockedNamesNoOpsOnEmptySet() = runTest {
        Fixture(TestRustRuntime("mc1-blk-empty-", ioDispatcher = UnconfinedTestDispatcher(testScheduler))).use { f ->
            f.service.purgeExistingMessagesForBlockedNames(TEST_RADIO_ID, emptySet())
            assertTrue(f.channelMessages.calls.isEmpty())
        }
    }

    @Test
    fun cancelledPurgeStopsBeforeDeletingTheNextSender() = runTest {
        val cancelled = CancellationException("purge cancelled")
        val attempts = mutableListOf<String>()
        val deleter = ChannelMessageDeleting { senderName, _ ->
            attempts += senderName
            throw cancelled
        }
        Fixture(
            TestRustRuntime("mc1-blk-cancel-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)),
            deleter = deleter,
        ).use { f ->
            val thrown = assertFailsWith<CancellationException> {
                f.service.purgeExistingMessagesForBlockedNames(TEST_RADIO_ID, linkedSetOf("first", "second"))
            }

            assertSame(cancelled, thrown)
            assertEquals(listOf("first"), attempts)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BlockedContactsQueryTest {
    @Test
    fun blockingAContactMakesItQueryableDeletesChannelMessagesAndUnblockingRemovesIt(): Unit =
        kotlinx.coroutines.runBlocking {
            val contactID = Uuid.random()
            val selfKey = testKey(0x01)
            val zed = testContactDto(id = contactID, radioID = TEST_RADIO_ID, publicKey = testKey(0x11), name = "Zed")
            TestRustRuntime("mc1-blk-query-").use { runtime ->
                runtime.seedBackup(
                    devices = listOf(testDeviceDto(radioID = TEST_RADIO_ID, publicKey = selfKey)),
                    contacts = listOf(zed),
                )
                runtime.connectLink(one.meshcore.rust.TestMeshLink(publicKey = selfKey, initialContacts = listOf(zed)))
                val channelMessages = RecordingSenderDeleter()
                val coordinator = ContactCleanupCoordinator(
                    contactStore = runtime.contactStore,
                    channelMessageDeleter = channelMessages,
                    syncCoordinator = RecordingSyncCoordinator(),
                )
                val service = ContactService(
                    store = runtime.contactStore,
                    now = { 1_700_000_000L },
                    engine = runtime.host,
                    collaborators = ContactServiceCollaborators(cleanupCoordinator = coordinator),
                )

                service.updateContactPreferences(contactID, isBlocked = true)

                val blocked = service.getBlockedContacts(TEST_RADIO_ID)
                assertEquals(listOf(contactID), blocked.map { it.id })
                assertEquals(1, channelMessages.calls.size)
                assertEquals("Zed", channelMessages.calls[0].senderName)

                service.updateContactPreferences(contactID, isBlocked = false)
                assertTrue(service.getBlockedContacts(TEST_RADIO_ID).isEmpty())
            }
        }

    @Test
    fun blockedContactsAreSortedByName() = runTest {
        TestRustRuntime("mc1-blk-sort-", ioDispatcher = UnconfinedTestDispatcher(testScheduler)).use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = TEST_RADIO_ID, publicKey = testKey(0x01))),
                contacts = listOf(
                    testContactDto(
                        radioID = TEST_RADIO_ID,
                        publicKey = testKey(0x03),
                        name = "Charlie",
                        isBlocked = true,
                    ),
                    testContactDto(
                        radioID = TEST_RADIO_ID,
                        publicKey = testKey(0x01),
                        name = "Alice",
                        isBlocked = true,
                    ),
                    testContactDto(radioID = TEST_RADIO_ID, publicKey = testKey(0x02), name = "Bob", isBlocked = false),
                ),
            )

            val blocked = runtime.contactStore.fetchBlockedContacts(TEST_RADIO_ID)

            assertEquals(listOf("Alice", "Charlie"), blocked.map { it.name })
        }
    }
}

class ContactCardUriTest {
    private companion object {
        const val VALID_HEX = "A1432C142E1615EAB6414856F58C90CD61E7C5901650142E5EFE4D2F1332654D"

        val OTHER_HEX = "BC".repeat(32)

        fun key(): ByteArray = assertNotNull(decodeHex(VALID_HEX))

        fun roundTrip(name: String, type: ContactType = ContactType.CHAT): ContactCard {
            val uri = ContactCardUri.export(name = name, publicKey = key(), type = type)
            return assertNotNull(ContactCardUri.parse(uri), "round-trip should parse for name: $name")
        }
    }

    @Test
    fun parseFallsBackToChatForAnOutOfRangeTypeWithoutTrapping() {
        val url = "meshcore://contact/add?name=Node&public_key=$VALID_HEX&type=300"
        val result = assertNotNull(ContactCardUri.parse(url))
        assertEquals("Node", result.name)
        assertEquals(ContactType.CHAT, result.contactType)
    }

    @Test
    fun parseMapsType2ToRepeater() {
        val url = "meshcore://contact/add?name=Node&public_key=$VALID_HEX&type=2"
        assertEquals(ContactType.REPEATER, assertNotNull(ContactCardUri.parse(url)).contactType)
    }

    @Test
    fun exportEmitsTheExpectedParamOrderAndUppercaseKey() {
        val uri = ContactCardUri.export(name = "AVN2", publicKey = key(), type = ContactType.CHAT)
        assertEquals("meshcore://contact/add?name=AVN2&public_key=$VALID_HEX&type=1", uri)
    }

    @Test
    fun exportEscapesAmpersandEqualsAndPlusButLeavesQuestionLiteral() {
        assertEquals(
            "meshcore://contact/add?name=a%26b%3Dc&public_key=$VALID_HEX&type=1",
            ContactCardUri.export(name = "a&b=c", publicKey = key(), type = ContactType.CHAT),
        )
        assertEquals(
            "meshcore://contact/add?name=C%2B%2B%20dev?&public_key=$VALID_HEX&type=1",
            ContactCardUri.export(name = "C++ dev?", publicKey = key(), type = ContactType.CHAT),
        )
    }

    @Test
    fun aNameCarryingAnInjectedQueryDoesNotOverrideTheDeclaredKeyOrType() {
        val spoofName = "Alice&public_key=$OTHER_HEX&type=3"
        val declaredKey = key()

        val uri = ContactCardUri.export(name = spoofName, publicKey = declaredKey, type = ContactType.CHAT)
        val result = assertNotNull(ContactCardUri.parse(uri))

        assertContentEquals(declaredKey, result.publicKey)
        assertEquals(ContactType.CHAT, result.contactType)
        assertEquals(spoofName, result.name)
    }

    @Test
    fun namesContainingQuerySignificantCharactersRoundTripIntact() {
        for (name in listOf("a & b", "a=b", "key & value = pair", "100% sure?", "a#b")) {
            assertEquals(name, roundTrip(name).name)
        }
    }

    @Test
    fun aLiteralPlusInANameIsPreservedNotTurnedIntoASpace() {
        assertEquals("C++ dev", roundTrip("C++ dev").name)
    }

    @Test
    fun aRawPlusFromAStockQrMeansSpaceButEncodedPlusRemainsLiteral() {
        assertEquals(
            "Example Repeater",
            assertNotNull(
                ContactCardUri.parse("meshcore://contact/add?name=Example+Repeater&public_key=$VALID_HEX&type=2"),
            ).name,
        )
        assertEquals(
            "C++",
            assertNotNull(
                ContactCardUri.parse("meshcore://contact/add?name=C%2B%2B&public_key=$VALID_HEX&type=1"),
            ).name,
        )
    }

    @Test
    fun spacesColonsAndUnicodeRoundTripIntact() {
        for (name in listOf("Field Base", "12:30 rally point", "Café au lait", "北京")) {
            assertEquals(name, roundTrip(name).name)
        }
    }

    @Test
    fun everyContactTypeRoundTripsThroughExportAndParse() {
        for (type in ContactType.entries) {
            assertEquals(type, roundTrip("Node", type).contactType)
        }
    }

    @Test
    fun matchesCheckedInContactUriVectors() {
        val rows = Json.parseToJsonElement(loadRepoFixture("contact/uri-vectors.json")).jsonArray
        assertTrue(rows.isNotEmpty())
        for (row in rows) {
            val obj = row.jsonObject
            val label = obj.getValue("label").jsonPrimitive.content
            val name = obj.getValue("name").jsonPrimitive.content
            val publicKeyHex = obj.getValue("publicKeyHex").jsonPrimitive.content
            val type = assertNotNull(ContactType.fromRaw(obj.getValue("type").jsonPrimitive.int))
            val expectedUri = obj.getValue("uri").jsonPrimitive.content
            val publicKey = assertNotNull(decodeHex(publicKeyHex))

            assertEquals(
                expectedUri,
                ContactCardUri.export(name = name, publicKey = publicKey, type = type),
                "export label=$label",
            )
            val parsed = assertNotNull(ContactCardUri.parse(expectedUri), "parse label=$label")
            assertEquals(name, parsed.name, "name label=$label")
            assertEquals(publicKeyHex, parsed.publicKey.toUppercaseHex(), "publicKey label=$label")
            assertEquals(type, parsed.contactType, "type label=$label")
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ContactCleanupCoordinatorTest {
    private class Fixture(val runtime: TestRustRuntime, private val isBlocked: Boolean) : AutoCloseable {
        val channelMessages = RecordingSenderDeleter()
        val syncCoordinator = RecordingSyncCoordinator()
        val notifications = RecordingNotifications()
        val remoteNodes = RecordingRemoteCleanup()
        val contactID = Uuid.random()
        val key = testKey(0x11)

        val coordinator = ContactCleanupCoordinator(
            contactStore = runtime.contactStore,
            channelMessageDeleter = channelMessages,
            syncCoordinator = syncCoordinator,
            notifications = notifications,
            remoteNodes = remoteNodes,
        )

        suspend fun seed() {
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = TEST_RADIO_ID, publicKey = testKey(0x01))),
                contacts = listOf(
                    testContactDto(
                        id = contactID,
                        radioID = TEST_RADIO_ID,
                        publicKey = key,
                        name = "Blocked Node",
                        isBlocked = isBlocked,
                    ),
                ),
            )
        }

        override fun close() = runtime.close()
    }

    @Test
    fun blockDeletesChannelMessagesAndNotifies() = runTest {
        val runtime = TestRustRuntime("mc1-cln-blk-", ioDispatcher = UnconfinedTestDispatcher(testScheduler))
        Fixture(runtime, isBlocked = true).use { f ->
            f.seed()

            f.coordinator.handleCleanup(f.contactID, ContactCleanupReason.BLOCKED, f.key)

            assertEquals(1, f.channelMessages.calls.size)
            assertEquals("Blocked Node", f.channelMessages.calls[0].senderName)
            assertEquals(TEST_RADIO_ID, f.channelMessages.calls[0].radioID)
            assertEquals(1, f.syncCoordinator.conversationsChanged)
            assertEquals(listOf(f.contactID), f.notifications.removedForContactIDs)
            assertEquals(1, f.notifications.badgeUpdates)
        }
    }

    @Test
    fun unblockNotifiesWithoutDeletingChannelMessages() = runTest {
        val runtime = TestRustRuntime("mc1-cln-unblk-", ioDispatcher = UnconfinedTestDispatcher(testScheduler))
        Fixture(runtime, isBlocked = false).use { f ->
            f.seed()

            f.coordinator.handleCleanup(f.contactID, ContactCleanupReason.UNBLOCKED, f.key)

            assertTrue(f.channelMessages.calls.isEmpty())
            assertEquals(1, f.syncCoordinator.conversationsChanged)
            assertTrue(f.notifications.removedForContactIDs.isEmpty())
            assertEquals(1, f.notifications.badgeUpdates)
        }
    }

    @Test
    fun deleteRemovesRemoteNodeSessionAndDeliveredNotifications() = runTest {
        val runtime = TestRustRuntime("mc1-cln-del-", ioDispatcher = UnconfinedTestDispatcher(testScheduler))
        Fixture(runtime, isBlocked = false).use { f ->
            f.seed()

            f.coordinator.handleCleanup(f.contactID, ContactCleanupReason.DELETED, f.key)

            assertTrue(f.channelMessages.calls.isEmpty())
            assertEquals(listOf(f.contactID), f.notifications.removedForContactIDs)
            assertEquals(1, f.notifications.badgeUpdates)
            assertEquals(1, f.remoteNodes.removedPublicKeys.size)
            assertTrue(f.remoteNodes.removedPublicKeys[0].contentEquals(f.key))
            assertEquals(1, f.syncCoordinator.conversationsChanged)
        }
    }

    @Test
    fun missingContactSkipsBlockSideEffectsButStillUpdatesBadge() = runTest {
        val runtime = TestRustRuntime("mc1-cln-miss-", ioDispatcher = UnconfinedTestDispatcher(testScheduler))
        Fixture(runtime, isBlocked = true).use { f ->
            f.coordinator.handleCleanup(f.contactID, ContactCleanupReason.BLOCKED, f.key)

            assertTrue(f.channelMessages.calls.isEmpty())
            assertEquals(0, f.syncCoordinator.conversationsChanged)
            assertEquals(listOf(f.contactID), f.notifications.removedForContactIDs)
            assertEquals(1, f.notifications.badgeUpdates)
        }
    }

    @Test
    fun productionAdaptersForwardToNotifierAndRemoteNodeService() = runBlocking {
        val notifier = RecordingIngestNotifier()
        val passwordStore = InMemoryNodePasswordStore()
        val radioPk = testKey(0x21)
        val key = testKey(0x42)
        val sessionId = Uuid.random()
        TestRustRuntime(
            prefix = "mc1-cleanup-fwd-",
            passwordStore = passwordStore,
            initialDevices = listOf(testDeviceDto(radioID = TEST_RADIO_ID, publicKey = radioPk)),
        ).use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = TEST_RADIO_ID, publicKey = radioPk)),
                remoteAdminTargets = listOf(
                    testSession(id = sessionId, radioID = TEST_RADIO_ID, publicKey = key),
                ),
            )
            val activeRadioId = runtime.connectLink(TestMeshLink(publicKey = radioPk))
            val store = runtime.remoteAdminTargetStore
            val remote = RemoteNodeService(
                store = store,
                passwordStore = passwordStore,
                scope = this,
                engine = runtime.host,
            )
            passwordStore.seedLegacyPassword(key, "secret")

            val notifications = NotifierContactNotificationCleanup(notifier)
            val remoteCleanup = RemoteNodeServiceSessionCleanup(store, remote) { activeRadioId }
            val contactID = Uuid.random()

            notifications.removeDeliveredNotifications(contactID)
            notifications.updateBadgeCount()
            remoteCleanup.removeSession(key)

            withTimeout(2_000L) {
                while (passwordStore.retrievePassword(NodePasswordScope.REMOTE_ADMIN, key) != null) delay(10L)
            }

            assertEquals(listOf(contactID), notifier.removedDeliveredForContactIDs)
            assertEquals(1, notifier.badgeUpdates)
            assertNull(store.fetchTargetByPublicKey(activeRadioId, key))
            assertNull(passwordStore.retrievePassword(NodePasswordScope.REMOTE_ADMIN, key))
            assertEquals("secret", passwordStore.retrievePassword(NodePasswordScope.ROOM_MEMBER, key))
        }
    }

    @Test
    fun productionAdapterLeavesAnotherRadiosSessionAlone() = runBlocking {
        val passwordStore = InMemoryNodePasswordStore()
        val radioPk = testKey(0x22)
        val otherRadioPk = testKey(0x23)
        val key = testKey(0x42)
        val otherRadio = Uuid.normalized("BBBBBBBB-BBBB-BBBB-BBBB-BBBBBBBBBBBB")
        val otherId = Uuid.random()
        val mineId = Uuid.random()
        TestRustRuntime(
            prefix = "mc1-cleanup-other-",
            passwordStore = passwordStore,
        ).use { runtime ->
            runtime.seedBackup(
                devices = listOf(
                    testDeviceDto(radioID = TEST_RADIO_ID, publicKey = radioPk),
                    testDeviceDto(radioID = otherRadio, publicKey = otherRadioPk),
                ),
                remoteAdminTargets = listOf(
                    testSession(id = otherId, radioID = otherRadio, publicKey = key),
                    testSession(id = mineId, radioID = TEST_RADIO_ID, publicKey = key),
                ),
            )
            val activeRadioId = runtime.connectLink(TestMeshLink(publicKey = radioPk))
            val store = runtime.remoteAdminTargetStore
            val remote = RemoteNodeService(
                store = store,
                passwordStore = passwordStore,
                scope = this,
                engine = runtime.host,
            )
            passwordStore.seedLegacyPassword(key, "secret")

            var radioID = otherRadio
            val remoteCleanup = RemoteNodeServiceSessionCleanup(store, remote) { radioID }
            radioID = activeRadioId
            remoteCleanup.removeSession(key)

            assertNull(store.fetchTargetById(mineId))
            assertEquals(otherId, store.fetchTargetById(otherId)?.id)
            assertEquals(otherRadio, store.fetchTargetById(otherId)?.radioID)
        }
    }

    @Test
    fun roomContactCleanupClearsDeliveredRoomNotificationsAndShortcuts() = runBlocking {
        val poster = RecordingPoster()
        val notificationCoordinator = NotificationCoordinator(
            poster = poster,
            activeConversation = ActiveConversationState(),
            scope = this,
            now = { 1_700_000_000.0 },
        )
        val passwordStore = InMemoryNodePasswordStore()
        val radioPk = testKey(0x24)
        val roomKey = testKey(0x77)
        val sessionId = Uuid.random()
        val contactId = Uuid.random()
        TestRustRuntime(
            prefix = "mc1-cleanup-room-",
            passwordStore = passwordStore,
        ).use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = TEST_RADIO_ID, publicKey = radioPk)),
                remoteAdminTargets = listOf(
                    testSession(id = sessionId, radioID = TEST_RADIO_ID, publicKey = roomKey),
                ),
            )
            val activeRadioId = runtime.connectLink(TestMeshLink(publicKey = radioPk))
            val store = runtime.remoteAdminTargetStore
            val remote = RemoteNodeService(
                store = store,
                passwordStore = passwordStore,
                scope = this,
                engine = runtime.host,
            )

            val coordinator = ContactCleanupCoordinator(
                contactStore = runtime.contactStore,
                channelMessageDeleter = RecordingSenderDeleter(),
                syncCoordinator = RecordingSyncCoordinator(),
                notifications = NotifierContactNotificationCleanup(notificationCoordinator),
                remoteNodes = RemoteNodeServiceSessionCleanup(store, remote) { activeRadioId },
            )

            coordinator.handleCleanup(contactId, ContactCleanupReason.DELETED, roomKey)
            withTimeout(2_000L) {
                while (poster.badges.isEmpty()) delay(10L)
            }

            assertEquals(listOf(contactId), poster.clearedContacts)
            assertEquals(listOf(sessionId), poster.clearedRooms)
            assertEquals(
                listOf(ConversationKey.room(sessionId), ConversationKey.direct(contactId)),
                poster.removedShortcuts.flatten(),
            )
            assertEquals(listOf(0), poster.badges)
            assertNull(store.fetchTargetById(sessionId))
        }
    }
}

class ContactDistanceLabelTest {
    private val here = UserLocation(latitude = 37.7749, longitude = -122.4194)

    private fun located(latitude: Double, longitude: Double) = testContactDto(
        id = Uuid.random(),
        radioID = TEST_RADIO_ID,
        latitude = latitude,
        longitude = longitude,
    )

    @Test
    fun formatsSubKilometerInMeters() {
        assertEquals("850 m", formatRoadDistance(850.4, MeasurementSystem.METRIC))
    }

    @Test
    fun formatsKilometersWithOneDecimal() {
        assertEquals("1.2 km", formatRoadDistance(1_234.0, MeasurementSystem.METRIC))
    }

    @Test
    fun formatsImperialMiles() {
        assertEquals("0.5 mi", formatRoadDistance(850.4, MeasurementSystem.IMPERIAL))
    }

    @Test
    fun distanceLabelPresentForLocatedContactWithUserLocation() {
        val north = located(latitude = 37.7875, longitude = -122.4194)
        assertEquals("1.4 km", north.distanceLabel(here, MeasurementSystem.METRIC))
        assertEquals("0.9 mi", north.distanceLabel(here, MeasurementSystem.IMPERIAL))
    }

    @Test
    fun distanceLabelUsesInjectedLengthSymbols() {
        val north = located(latitude = 37.7875, longitude = -122.4194)
        val cyrillic = LocalizedLengthSymbols(
            kilometer = "км",
            meter = "м",
            mile = "мили",
            foot = "фут",
        )
        assertEquals("1.4 км", north.distanceLabel(here, MeasurementSystem.METRIC, cyrillic))
        assertEquals("0.9 мили", north.distanceLabel(here, MeasurementSystem.IMPERIAL, cyrillic))
    }

    @Test
    fun distanceLabelNullWhenNoUserLocation() {
        assertNull(located(latitude = 37.79, longitude = -122.40).distanceLabel(null))
    }

    @Test
    fun distanceLabelNullWhenContactHasNoCoordinate() {
        assertNull(located(latitude = 0.0, longitude = 0.0).distanceLabel(here))
    }
}
