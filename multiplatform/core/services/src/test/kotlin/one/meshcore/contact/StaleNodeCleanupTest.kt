package one.meshcore.contact

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import one.meshcore.backup.ContactDto
import one.meshcore.connection.DevicePlatform
import one.meshcore.connection.staleCleanupBatchLimit
import one.meshcore.model.Uuid
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import uniffi.mc1_app.ContactMutationAction
import uniffi.mc1_app.OpError
import uniffi.mc1_ffi.FfiException
import uniffi.mc1_ffi.FfiRadioWrite
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import uniffi.mc1_ffi.PathInfo as RustPathInfo

private class TestCleanupPreferences(private var thresholdDays: Int = 0, private var lastRunSeconds: Long = 0L) :
    StaleNodeCleanupPreferences {
    override suspend fun thresholdDays(): Int = thresholdDays
    override suspend fun lastRunSeconds(): Long = lastRunSeconds
    override suspend fun setLastRunSeconds(epochSeconds: Long) {
        lastRunSeconds = epochSeconds
    }
}

private class TestStaleNodeRemover(
    private val result: StaleNodeRemovalResult = StaleNodeRemovalResult(removed = 0, total = 0),
    private val error: Throwable? = null,
) : StaleNodeRemoving {
    val requestedDays = mutableListOf<Int>()

    override suspend fun removeStaleNodes(olderThanDays: Int): StaleNodeRemovalResult {
        requestedDays += olderThanDays
        error?.let { throw it }
        return result
    }
}

class StaleNodeCleanupTest {
    @Test
    fun cleanupIsDisabledWhenThresholdUnset() = runTest {
        val remover = TestStaleNodeRemover()
        val scheduler = StaleNodeCleanupScheduler(
            preferences = TestCleanupPreferences(thresholdDays = 0),
            remover = remover,
            nowSeconds = { 1_000L },
            radioId = { RADIO_ID },
        )

        assertIs<StaleNodeCleanupOutcome.Disabled>(scheduler.performCleanup())
        assertTrue(remover.requestedDays.isEmpty())
    }

    @Test
    fun cleanupReturnsInterruptedWhenNoRadioIsActive() = runTest {
        val remover = TestStaleNodeRemover()
        val scheduler = StaleNodeCleanupScheduler(
            preferences = TestCleanupPreferences(thresholdDays = 7),
            remover = remover,
            nowSeconds = { 1_000L },
        )

        assertIs<StaleNodeCleanupOutcome.Interrupted>(scheduler.performCleanup())
        assertTrue(remover.requestedDays.isEmpty())
    }

    @Test
    fun cleanupIsSkippedWhileCooldownActive() = runTest {
        val now = 1_000_000L
        val remover = TestStaleNodeRemover()
        val prefs = TestCleanupPreferences(
            thresholdDays = 7,
            lastRunSeconds = now - (STALE_CLEANUP_COOLDOWN_SECONDS - 1),
        )
        val scheduler = StaleNodeCleanupScheduler(prefs, remover, nowSeconds = { now }, radioId = { RADIO_ID })

        assertIs<StaleNodeCleanupOutcome.CooldownActive>(scheduler.performCleanup())
        assertTrue(remover.requestedDays.isEmpty())
    }

    @Test
    fun cleanupRunsWhenCooldownHasElapsed() = runTest {
        val now = 1_000_000L
        val remover = TestStaleNodeRemover(StaleNodeRemovalResult(removed = 2, total = 3))
        val prefs = TestCleanupPreferences(
            thresholdDays = 7,
            lastRunSeconds = now - STALE_CLEANUP_COOLDOWN_SECONDS,
        )
        val scheduler = StaleNodeCleanupScheduler(prefs, remover, nowSeconds = { now }, radioId = { RADIO_ID })

        val outcome = scheduler.performCleanup()

        val ran = assertIs<StaleNodeCleanupOutcome.Ran>(outcome)
        assertEquals(StaleNodeRemovalResult(removed = 2, total = 3), ran.result)
        assertEquals(listOf(7), remover.requestedDays)
        assertEquals(now, prefs.lastRunSeconds())
    }

    @Test
    fun cleanupRunsWhenNeverRunBefore() = runTest {
        val remover = TestStaleNodeRemover()
        val prefs = TestCleanupPreferences(thresholdDays = 30, lastRunSeconds = 0L)
        val scheduler = StaleNodeCleanupScheduler(prefs, remover, nowSeconds = { 500L }, radioId = { RADIO_ID })

        assertIs<StaleNodeCleanupOutcome.Ran>(scheduler.performCleanup())
        assertEquals(listOf(30), remover.requestedDays)
    }

    @Test
    fun overlappingAutomaticCleanupsShareTheUpdatedCooldown() = runTest {
        val removalStarted = CompletableDeferred<Unit>()
        val releaseRemoval = CompletableDeferred<Unit>()
        var removalCount = 0
        val prefs = TestCleanupPreferences(thresholdDays = 7, lastRunSeconds = 0L)
        val scheduler = StaleNodeCleanupScheduler(
            preferences = prefs,
            remover = StaleNodeRemoving {
                removalCount += 1
                removalStarted.complete(Unit)
                releaseRemoval.await()
                StaleNodeRemovalResult(removed = 1, total = 1)
            },
            nowSeconds = { 500L },
            radioId = { RADIO_ID },
        )

        val first = async { scheduler.performCleanup() }
        removalStarted.await()
        val second = async { scheduler.performCleanup() }
        yield()
        assertEquals(1, removalCount)

        releaseRemoval.complete(Unit)
        assertIs<StaleNodeCleanupOutcome.Ran>(first.await())
        assertIs<StaleNodeCleanupOutcome.CooldownActive>(second.await())
        assertEquals(1, removalCount)
    }

    @Test
    fun forceSkipsTheCooldown() = runTest {
        val now = 1_000_000L
        val remover = TestStaleNodeRemover()
        val prefs = TestCleanupPreferences(thresholdDays = 7, lastRunSeconds = now - 1)
        val scheduler = StaleNodeCleanupScheduler(prefs, remover, nowSeconds = { now }, radioId = { RADIO_ID })

        assertIs<StaleNodeCleanupOutcome.Ran>(scheduler.performCleanup(force = true))
        assertEquals(listOf(7), remover.requestedDays)
    }

    @Test
    fun failedAndUnfinishedRemovalsDoNotStampLastRunAndCancellationPropagates() = runTest {
        val prefs = TestCleanupPreferences(thresholdDays = 7, lastRunSeconds = 0L)
        val failScheduler = StaleNodeCleanupScheduler(
            prefs,
            TestStaleNodeRemover(error = IllegalStateException("radio dropped")),
            nowSeconds = { 5_000L },
            radioId = { RADIO_ID },
        )
        assertIs<StaleNodeCleanupOutcome.Failed>(failScheduler.performCleanup())
        assertEquals(0L, prefs.lastRunSeconds())

        val cancelled = CancellationException("stopped")
        val cancelScheduler = StaleNodeCleanupScheduler(
            prefs,
            TestStaleNodeRemover(error = cancelled),
            nowSeconds = { 5_000L },
            radioId = { RADIO_ID },
        )
        assertSame(cancelled, assertFailsWith<CancellationException> { cancelScheduler.performCleanup() })
        assertEquals(0L, prefs.lastRunSeconds())

        val unfinished = TestStaleNodeRemover(StaleNodeRemovalResult(removed = 1, total = 2, finished = false))
        val interruptScheduler = StaleNodeCleanupScheduler(
            prefs,
            unfinished,
            nowSeconds = { 5_000L },
            radioId = { RADIO_ID },
        )
        assertIs<StaleNodeCleanupOutcome.Interrupted>(interruptScheduler.performCleanup(force = true))
        assertEquals(0L, prefs.lastRunSeconds())
        assertEquals(listOf(7), unfinished.requestedDays)
    }

    @Test
    fun lastRunLineShowsOnlyWhenCleanupIsOnAndAStampExists() {
        assertFalse(shouldShowStaleCleanupLastRun(thresholdDays = 0, lastRunSeconds = 1_000L))
        assertFalse(shouldShowStaleCleanupLastRun(thresholdDays = 7, lastRunSeconds = 0L))
        assertTrue(shouldShowStaleCleanupLastRun(thresholdDays = 7, lastRunSeconds = 1_000L))
    }

    private val cleanupNow = 1_000_000_000L

    private fun stale(keyByte: Int, name: String, isFavorite: Boolean = false): ContactDto = testContactDto(
        id = Uuid.random(),
        radioID = RADIO_ID,
        publicKey = ByteArray(32) { keyByte.toByte() },
        name = name,
        isFavorite = isFavorite,
        lastModified = cleanupNow - 700_000L,
    )

    private fun fresh(keyByte: Int, name: String): ContactDto = testContactDto(
        id = Uuid.random(),
        radioID = RADIO_ID,
        publicKey = ByteArray(32) { keyByte.toByte() },
        name = name,
        lastModified = cleanupNow - 100L,
    )

    private fun removedKeys(link: TestMeshLink): List<ByteArray> =
        link.sentFrames.filter { it.firstOrNull()?.toInt() == CMD_REMOVE_CONTACT }.map { it.copyOfRange(1, 33) }

    @Test
    fun removerDeletesStaleNonFavoritesAndExemptsFavoritesFreshHeardAndVContact() = runBlocking {
        val selfKey = ByteArray(32) { 0x11 }
        val vKey = requireNotNull(VContactIdentity.publicKey(selfKey))
        val staleNode = stale(0x01, "Stale")
        val staleFavorite = stale(0x02, "Stale Favorite", isFavorite = true)
        val freshNode = fresh(0x03, "Fresh")
        val heardFresh = stale(0x04, "HeardFresh").copy(lastHeardTimestamp = cleanupNow)
        val vNode = stale(0x05, "V").copy(publicKey = vKey)
        val seeded = listOf(staleNode, staleFavorite, freshNode, heardFresh, vNode)
        val link = TestMeshLink(publicKey = selfKey, initialContacts = seeded)
        TestRustRuntime("mc1-stale-basic-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = selfKey)),
                contacts = seeded,
            )
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(
                store = runtime.contactStore,
                now = { cleanupNow },
                engine = runtime.host,
                edges = ContactServiceEdges(selfPublicKey = { selfKey }),
            )
            val remover = ContactStaleNodeRemover(
                activeRadio,
                runtime.contactStore,
                service,
                nowSeconds = { cleanupNow },
            )

            val result = remover.removeStaleNodes(olderThanDays = 7)

            assertEquals(StaleNodeRemovalResult(removed = 1, total = 1), result)
            assertTrue(removedKeys(link).single().contentEquals(staleNode.publicKey))
            assertEquals(
                setOf("Stale Favorite", "Fresh", "HeardFresh", "V"),
                runtime.contactStore.fetchContacts(activeRadio).map { it.name }.toSet(),
            )
            assertEquals(StaleNodeRemovalResult(removed = 0, total = 0), remover.removeStaleNodes(olderThanDays = 7))
        }
    }

    @Test
    fun aNodeFavoritedOrHeardDuringCleanupStaysAndLeavesTheTotal() = runBlocking {
        val selfKey = ByteArray(32) { 0x12 }
        val first = stale(0x01, "Ada").copy(lastModified = cleanupNow - 900_000L)
        val favoritedMidPass = stale(0x02, "Bea").copy(lastModified = cleanupNow - 800_000L)
        val heardMidPass = stale(0x03, "Cid").copy(lastModified = cleanupNow - 750_000L)
        val seeded = listOf(first, favoritedMidPass, heardMidPass)
        val link = TestMeshLink(publicKey = selfKey, initialContacts = seeded)
        TestRustRuntime("mc1-stale-live-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = selfKey)),
                contacts = seeded,
            )
            val activeRadio = runtime.connectLink(link)
            link.commandInterceptor = { cmd, _ ->
                if (cmd == CMD_REMOVE_CONTACT) {
                    runtime.contactStore.updateContactLocalFields(
                        favoritedMidPass.id,
                        ContactLocalFieldsPatch(isFavorite = true),
                    )
                    runtime.contactStore.touchContactHeard(activeRadio, heardMidPass.publicKey, cleanupNow)
                    listOf(byteArrayOf(TestMeshLink.RESP_OK))
                } else {
                    null
                }
            }
            val service = ContactService(runtime.contactStore, now = { cleanupNow }, engine = runtime.host)
            val remover = ContactStaleNodeRemover(
                activeRadio,
                runtime.contactStore,
                service,
                nowSeconds = { cleanupNow },
            )

            val result = remover.removeStaleNodes(olderThanDays = 7)

            assertEquals(StaleNodeRemovalResult(removed = 1, total = 1), result)
            assertTrue(removedKeys(link).single().contentEquals(first.publicKey))
            val remaining = runtime.contactStore.fetchContacts(activeRadio).associateBy { it.name }
            assertEquals(setOf("Bea", "Cid"), remaining.keys)
            assertTrue(remaining.getValue("Bea").isFavorite)
            assertEquals(cleanupNow, remaining.getValue("Cid").lastHeardTimestamp)
        }
    }

    @Test
    fun aReplacedConnectionStopsCleanupAndLeavesTheRest() = runBlocking {
        val selfKey = ByteArray(32) { 0x13 }
        val first = stale(0x01, "Ada").copy(lastModified = cleanupNow - 900_000L)
        val second = stale(0x02, "Bea").copy(lastModified = cleanupNow - 800_000L)
        var current = true
        val link = TestMeshLink(publicKey = selfKey, initialContacts = listOf(first, second)).apply {
            commandInterceptor = { cmd, _ ->
                if (cmd == CMD_REMOVE_CONTACT) {
                    current = false
                    listOf(byteArrayOf(TestMeshLink.RESP_OK))
                } else {
                    null
                }
            }
        }
        TestRustRuntime("mc1-stale-replaced-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = selfKey)),
                contacts = listOf(first, second),
            )
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { cleanupNow }, engine = runtime.host)
            val remover = ContactStaleNodeRemover(
                activeRadio,
                runtime.contactStore,
                service,
                nowSeconds = { cleanupNow },
                stillCurrent = { current },
            )

            val result = remover.removeStaleNodes(olderThanDays = 7)

            assertEquals(StaleNodeRemovalResult(removed = 1, total = 2, finished = false), result)
            assertTrue(removedKeys(link).single().contentEquals(first.publicKey))
            assertEquals(setOf("Bea"), runtime.contactStore.fetchContacts(activeRadio).map { it.name }.toSet())
        }
    }

    @Test
    fun removerFallsBackLocallyOnNotFoundAndStopsOnUnexpectedRadioError() = runBlocking {
        val selfKey = ByteArray(32) { 0x14 }
        val ghost = stale(0x01, "Ghost")
        val link = TestMeshLink(publicKey = selfKey, initialContacts = listOf(ghost)).apply {
            commandInterceptor = { cmd, _ ->
                if (cmd == CMD_REMOVE_CONTACT) listOf(byteArrayOf(TestMeshLink.RESP_ERR, ERR_NOT_FOUND)) else null
            }
        }
        TestRustRuntime("mc1-stale-notfound-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = selfKey)),
                contacts = listOf(ghost),
            )
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(runtime.contactStore, now = { cleanupNow }, engine = runtime.host)
            val remover = ContactStaleNodeRemover(
                activeRadio,
                runtime.contactStore,
                service,
                nowSeconds = { cleanupNow },
            )

            assertEquals(StaleNodeRemovalResult(removed = 1, total = 1), remover.removeStaleNodes(olderThanDays = 7))
            assertTrue(runtime.contactStore.fetchContacts(activeRadio).isEmpty())
        }

        val kept = stale(0x02, "Kept")
        val keptLink = TestMeshLink(publicKey = selfKey, initialContacts = listOf(kept)).apply {
            commandInterceptor = { cmd, _ ->
                if (cmd == CMD_REMOVE_CONTACT) listOf(byteArrayOf(TestMeshLink.RESP_ERR, 0x01)) else null
            }
        }
        TestRustRuntime("mc1-stale-err-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = selfKey)),
                contacts = listOf(kept),
            )
            val activeRadio = runtime.connectLink(keptLink)
            val service = ContactService(runtime.contactStore, now = { cleanupNow }, engine = runtime.host)
            val remover = ContactStaleNodeRemover(
                activeRadio,
                runtime.contactStore,
                service,
                nowSeconds = { cleanupNow },
            )
            val partial = remover.removeStaleNodes(olderThanDays = 7)
            assertEquals(0, partial.removed)
            assertEquals(1, partial.total)
            assertEquals(1, runtime.contactStore.fetchContacts(activeRadio).size)
        }
    }

    @Test
    fun removeAllNonFavoritesSkipsTheVContact() = runBlocking {
        val selfKey = ByteArray(32) { 0x15 }
        val vKey = requireNotNull(VContactIdentity.publicKey(selfKey))
        val alice = testContactDto(radioID = RADIO_ID, publicKey = ByteArray(32) { 0x22 }, name = "Alice")
        val vNode = testContactDto(radioID = RADIO_ID, publicKey = vKey, name = "V")
        val link = TestMeshLink(publicKey = selfKey, initialContacts = listOf(alice, vNode))
        TestRustRuntime("mc1-stale-v-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = selfKey)),
                contacts = listOf(alice, vNode),
            )
            val activeRadio = runtime.connectLink(link)
            val service = ContactService(
                store = runtime.contactStore,
                now = { cleanupNow },
                engine = runtime.host,
                edges = ContactServiceEdges(selfPublicKey = { selfKey }),
            )
            val remover = ContactStaleNodeRemover(
                activeRadio,
                runtime.contactStore,
                service,
                nowSeconds = { cleanupNow },
            )

            assertEquals(1, remover.unfavoritedCount())
            assertEquals(StaleNodeRemovalResult(removed = 1, total = 1), remover.removeAllNonFavorites())
            assertEquals(1, removedKeys(link).size)
            assertEquals("V", runtime.contactStore.fetchContacts(activeRadio).single().name)
            assertEquals(0, remover.unfavoritedCount())
        }
    }

    @Test
    fun localCleanupFailureSkipsAndContinuesAndCancellationPropagates() = runBlocking {
        val selfKey = ByteArray(32) { 0x16 }
        val alice = stale(0x01, "Alice").copy(lastModified = cleanupNow - 900_000L)
        val bob = stale(0x02, "Bob").copy(lastModified = cleanupNow - 800_000L)
        val link = TestMeshLink(publicKey = selfKey, initialContacts = listOf(alice, bob))
        TestRustRuntime("mc1-stale-local-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = selfKey)),
                contacts = listOf(alice, bob),
            )
            val activeRadio = runtime.connectLink(link)
            var deletes = 0
            val flakyStore = object : ContactStore by runtime.contactStore {
                override suspend fun deleteContact(id: Uuid) {
                    deletes += 1
                    if (deletes == 1) error("disk full")
                    runtime.contactStore.deleteContact(id)
                }
            }
            val notFoundBackend = object : ContactRadioBackend {
                override suspend fun activeRadioId(): Uuid = activeRadio
                override suspend fun applyRadioWrite(write: FfiRadioWrite) = Unit
                override suspend fun mutateContactReturning(
                    contactId: ByteArray,
                    action: ContactMutationAction,
                ): ContactDto? = throw FfiException.Op(OpError.ContactNotFound)
                override suspend fun discoverContactPath(contactId: ByteArray, isBackground: Boolean): RustPathInfo =
                    error("unused")
                override suspend fun triggerFullSync(forceFullSync: Boolean) = Unit
            }
            val service = ContactService(flakyStore, now = { cleanupNow }, backend = notFoundBackend)
            val remover = ContactStaleNodeRemover(activeRadio, flakyStore, service, nowSeconds = { cleanupNow })

            val result = remover.removeStaleNodes(olderThanDays = 7)
            assertEquals(StaleNodeRemovalResult(removed = 1, total = 2), result)
            assertEquals(2, deletes)
            assertEquals(1, runtime.contactStore.fetchContacts(activeRadio).size)

            val cancelled = CancellationException("stopped")
            val cancelStore = object : ContactStore by runtime.contactStore {
                override suspend fun deleteContact(id: Uuid): Unit = throw cancelled
            }
            val cancelService = ContactService(cancelStore, now = { cleanupNow }, backend = notFoundBackend)
            val cancelRemover = ContactStaleNodeRemover(
                activeRadio,
                cancelStore,
                cancelService,
                nowSeconds = { cleanupNow },
            )
            assertEquals(
                cancelled.message,
                assertFailsWith<CancellationException> { cancelRemover.removeStaleNodes(olderThanDays = 7) }.message,
            )

            val cancelRadioService = ContactService(
                store = runtime.contactStore,
                now = { cleanupNow },
                backend = object : ContactRadioBackend {
                    override suspend fun activeRadioId(): Uuid = activeRadio
                    override suspend fun applyRadioWrite(write: FfiRadioWrite) = Unit
                    override suspend fun mutateContactReturning(
                        contactId: ByteArray,
                        action: ContactMutationAction,
                    ): ContactDto? = throw cancelled
                    override suspend fun discoverContactPath(
                        contactId: ByteArray,
                        isBackground: Boolean,
                    ): RustPathInfo = error("unused")
                    override suspend fun triggerFullSync(forceFullSync: Boolean) = Unit
                },
            )
            val cancelRadioRemover = ContactStaleNodeRemover(
                activeRadio,
                runtime.contactStore,
                cancelRadioService,
                nowSeconds = { cleanupNow },
            )
            assertEquals(
                cancelled.message,
                assertFailsWith<CancellationException> {
                    cancelRadioRemover.removeStaleNodes(olderThanDays = 7)
                }.message,
            )
        }
    }

    @Test
    fun missingOrReplacedConnectionStaysUnfinished() = runTest {
        TestRustRuntime("mc1-stale-conn-").use { runtime ->
            val service = ContactService(runtime.contactStore, now = { cleanupNow }, engine = runtime.host)
            var calls = 0
            val missingRadio = staleNodeRemovalForConnection(
                radioID = null,
                service = service,
                stillCurrent = { true },
            ) { _, _ ->
                calls += 1
                StaleNodeRemovalResult(removed = 1, total = 1)
            }
            val missingService = staleNodeRemovalForConnection(
                radioID = RADIO_ID,
                service = null,
                stillCurrent = { true },
            ) { _, _ ->
                calls += 1
                StaleNodeRemovalResult(removed = 1, total = 1)
            }
            assertEquals(StaleNodeRemovalResult(removed = 0, total = 0, finished = false), missingRadio)
            assertEquals(StaleNodeRemovalResult(removed = 0, total = 0, finished = false), missingService)
            assertEquals(0, calls)

            var current = true
            val replaced = staleNodeRemovalForConnection(
                radioID = RADIO_ID,
                service = service,
                stillCurrent = { current },
            ) { _, liveService ->
                assertSame(service, liveService)
                current = false
                StaleNodeRemovalResult(removed = 1, total = 2)
            }
            assertEquals(StaleNodeRemovalResult(removed = 1, total = 2, finished = false), replaced)
        }
    }

    @Test
    fun schedulerSkipsAutomaticCleanupWhenAppIsNotInForeground() = runTest {
        val remover = TestStaleNodeRemover()
        val prefs = TestCleanupPreferences(thresholdDays = 7, lastRunSeconds = 0L)
        val scheduler = StaleNodeCleanupScheduler(
            preferences = prefs,
            remover = remover,
            nowSeconds = { 5_000L },
            isAppForeground = { false },
            radioId = { RADIO_ID },
        )

        assertIs<StaleNodeCleanupOutcome.NotInForeground>(scheduler.performCleanup())
        assertTrue(remover.requestedDays.isEmpty())
    }

    @Test
    fun schedulerAppliesPerRadioRetryBackoffOnCappedPassAndHonorsSuppressBackoff() = runTest {
        var now = 10_000L
        val radioA = Uuid.normalized("A0000000-0000-0000-0000-000000000001")
        val radioB = Uuid.normalized("B0000000-0000-0000-0000-000000000002")
        var activeRadio = radioA
        var foreground = true
        var suppressBackoff = false
        val remover = TestStaleNodeRemover(
            StaleNodeRemovalResult(removed = 20, total = 20, finished = true, deferredCount = 5),
        )
        val prefs = TestCleanupPreferences(thresholdDays = 7, lastRunSeconds = 0L)
        val scheduler = StaleNodeCleanupScheduler(
            preferences = prefs,
            remover = remover,
            nowSeconds = { now },
            isAppForeground = { foreground },
            radioId = { activeRadio },
            shouldSuppressBackoff = { suppressBackoff },
        )

        val cappedOutcome = assertIs<StaleNodeCleanupOutcome.Ran>(scheduler.performCleanup())
        assertEquals(5, cappedOutcome.result.deferredCount)
        assertEquals(0L, prefs.lastRunSeconds())
        assertIs<StaleNodeCleanupOutcome.CooldownActive>(scheduler.performCleanup())

        activeRadio = radioB
        assertIs<StaleNodeCleanupOutcome.Ran>(scheduler.performCleanup())

        activeRadio = radioA
        now += STALE_CLEANUP_RETRY_COOLDOWN_SECONDS
        assertIs<StaleNodeCleanupOutcome.Ran>(scheduler.performCleanup())

        val dropRemover = TestStaleNodeRemover(StaleNodeRemovalResult(removed = 1, total = 2, finished = false))
        val dropScheduler = StaleNodeCleanupScheduler(
            preferences = prefs,
            remover = dropRemover,
            nowSeconds = { now },
            isAppForeground = { foreground },
            radioId = { radioA },
            shouldSuppressBackoff = { suppressBackoff },
        )
        suppressBackoff = true
        assertIs<StaleNodeCleanupOutcome.Interrupted>(dropScheduler.performCleanup())
        assertIs<StaleNodeCleanupOutcome.Interrupted>(dropScheduler.performCleanup())
    }

    @Test
    fun removerSortsOldestFirstCapsByPlatformPausesInBackgroundAndSuppressesDeltaSync() = runBlocking {
        assertEquals(50, DevicePlatform.NRF52.staleCleanupBatchLimit)
        assertEquals(20, DevicePlatform.ESP32.staleCleanupBatchLimit)
        assertEquals(20, DevicePlatform.UNKNOWN.staleCleanupBatchLimit)

        val selfKey = ByteArray(32) { 0x17 }
        val oldest = stale(0x01, "Oldest").copy(lastModified = cleanupNow - 900_000L)
        val middle = stale(0x02, "Middle").copy(lastModified = cleanupNow - 800_000L)
        val newest = stale(0x03, "Newest").copy(lastModified = cleanupNow - 700_000L)
        val link = TestMeshLink(publicKey = selfKey, initialContacts = listOf(newest, oldest, middle))
        TestRustRuntime("mc1-stale-batch-").use { runtime ->
            runtime.seedBackup(
                devices = listOf(testDeviceDto(radioID = RADIO_ID, publicKey = selfKey)),
                contacts = listOf(newest, oldest, middle),
            )
            val activeRadio = runtime.connectLink(link)
            var contactsChanged = 0
            val sync = object : ContactSyncCoordinator {
                override suspend fun notifyContactsChanged() {
                    contactsChanged += 1
                }

                override suspend fun notifyConversationsChanged() = Unit
            }
            val service = ContactService(
                store = runtime.contactStore,
                now = { cleanupNow },
                engine = runtime.host,
                collaborators = ContactServiceCollaborators(syncCoordinator = sync),
            )

            var continueCleanup = true
            var bulkActiveDuringRemoval = false
            link.commandInterceptor = { cmd, _ ->
                if (cmd == CMD_REMOVE_CONTACT) {
                    if (!bulkActiveDuringRemoval) {
                        bulkActiveDuringRemoval = service.isBulkContactMutationActive
                        continueCleanup = false
                    }
                    listOf(byteArrayOf(TestMeshLink.RESP_OK))
                } else {
                    null
                }
            }
            val remover = ContactStaleNodeRemover(
                radioID = activeRadio,
                contactStore = runtime.contactStore,
                contactService = service,
                nowSeconds = { cleanupNow },
                maxBatchSize = { 2 },
                shouldContinue = { continueCleanup },
            )

            val result = remover.removeStaleNodes(olderThanDays = 7)

            assertEquals(1, result.removed)
            assertEquals(1, result.total)
            assertEquals(2, result.deferredCount)
            assertTrue(result.finished)
            assertTrue(removedKeys(link).single().contentEquals(oldest.publicKey))
            assertTrue(bulkActiveDuringRemoval)
            assertEquals(1, contactsChanged)
        }
    }

    private companion object {
        val RADIO_ID: Uuid = Uuid.normalized("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA")
        const val CMD_REMOVE_CONTACT = 0x0F
        const val ERR_NOT_FOUND: Byte = 0x02
    }
}
