package one.meshcore.rust.stores

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import one.meshcore.backup.AppBackupError
import one.meshcore.backup.NodeStatusSnapshotDto
import one.meshcore.backup.RoomPostAuthor
import one.meshcore.backup.TelemetrySnapshotEntry
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatFilter
import one.meshcore.chat.ChatSearchQuery
import one.meshcore.connection.RadioEndpoint
import one.meshcore.contact.ContactLocalFieldsPatch
import one.meshcore.contact.ContactOcvPatchValue
import one.meshcore.contact.FieldPatch
import one.meshcore.contact.PrefixMatch
import one.meshcore.model.ChannelFloodScope
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.NotificationLevel
import one.meshcore.model.RemoteNodeRole
import one.meshcore.model.RoomMessageStatus
import one.meshcore.model.RoomPermissionLevel
import one.meshcore.model.Uuid
import one.meshcore.model.toUppercaseHex
import one.meshcore.remotenode.InMemoryNodePasswordStore
import one.meshcore.remotenode.LPPSensorType
import one.meshcore.remotenode.NodePasswordLoadOutcome
import one.meshcore.remotenode.NodePasswordScope
import one.meshcore.remotenode.RemoteNodeError
import one.meshcore.remotenode.ScopedNodePasswordMigration
import one.meshcore.remotenode.SnapshotSampleKind
import one.meshcore.rust.RustRuntimeHost
import one.meshcore.rust.TestMeshLink
import one.meshcore.rust.TestRustRuntime
import one.meshcore.rust.backup.RustBackupCoordinator
import one.meshcore.rust.bridge.RustEngineBridge
import one.meshcore.rust.bridge.SystemRustBridgeClock
import one.meshcore.rust.ffi.toFfiBytes
import one.meshcore.rust.ffi.toMc1Uuid
import one.meshcore.testing.testChannelDto
import one.meshcore.testing.testContactDto
import one.meshcore.testing.testDeviceDto
import one.meshcore.testing.testMessageDto
import one.meshcore.testing.testRemoteAdminTargetDto
import one.meshcore.testing.testRoomMembershipDto
import one.meshcore.testing.testRoomMessageDto
import one.meshcore.textrules.TextRulesPreference
import one.meshcore.textrules.TextRulesStore
import one.meshcore.textrules.utf16HighlightToUtf8Span
import one.meshcore.textrules.utf8SpanToUtf16Highlight
import one.meshcore.transport.WakefulScheduler
import uniffi.mc1_app.EngineConnectionState
import uniffi.mc1_app.PushEvent
import uniffi.mc1_ffi.FfiSessionAction
import uniffi.mc1_ffi.PureStoreMutation
import uniffi.mc1_ffi.initLogging
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RustStoreAdaptersTest {
    @Test
    fun uuidBytesRoundTripMatchesRfc4122BigEndian() {
        val original = Uuid("01234567-89AB-CDEF-0123-456789ABCDEF")
        val bytes = original.toFfiBytes()
        assertEquals(16, bytes.size)
        assertContentEquals(
            byteArrayOf(
                0x01,
                0x23,
                0x45,
                0x67,
                0x89.toByte(),
                0xAB.toByte(),
                0xCD.toByte(),
                0xEF.toByte(),
                0x01,
                0x23,
                0x45,
                0x67,
                0x89.toByte(),
                0xAB.toByte(),
                0xCD.toByte(),
                0xEF.toByte(),
            ),
            bytes,
        )
        assertEquals(original, bytes.toMc1Uuid())
        assertFailsWith<IllegalArgumentException> { ByteArray(15).toMc1Uuid() }
    }

    private class CountingDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        val dispatches = AtomicInteger(0)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatches.incrementAndGet()
            delegate.dispatch(context, block)
        }
    }

    @Test
    fun ioAndBackupOperationsExecuteOnIsolatedDispatchers() = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-rust-lanes-").toFile()
        val dbDir = File(tmp, "db").absolutePath
        val stagingDir = File(tmp, "staging").absolutePath
        val ioDispatcher = CountingDispatcher(Dispatchers.IO)
        val backupDispatcher = CountingDispatcher(Dispatchers.IO)
        try {
            val host = RustRuntimeHost.open(
                dbDir = dbDir,
                stagingDir = stagingDir,
                ioDispatcher = ioDispatcher,
            )
            try {
                host.runBlockingIo { it.countDebugLogEntries() }
                assertEquals(1, ioDispatcher.dispatches.get())
                assertEquals(0, backupDispatcher.dispatches.get())

                host.applyPureStoreMutation(PureStoreMutation.ClearDebugLogEntries)
                assertEquals(2, ioDispatcher.dispatches.get())
                assertEquals(0, backupDispatcher.dispatches.get())

                val backup = RustBackupCoordinator(host = host, backupDispatcher = backupDispatcher)
                val exportedPath = File(tmp, "dispatcher-check.mc1backup").absolutePath
                backup.exportToPath(exportedPath, 1_700_000_000.0, "1.0.0", "1", null)
                assertEquals(2, ioDispatcher.dispatches.get())
                assertEquals(1, backupDispatcher.dispatches.get())
            } finally {
                host.close()
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun splitMessageWindowAndSearchAdaptersWorkAgainstRealRuntime() = runBlocking {
        initLogging()
        TestRustRuntime("mc1-rust-split-queries-").use { rt ->
            val radioId = Uuid("20000000-0000-4000-8000-000000000010")
            val contactId = Uuid("20000000-0000-4000-8000-000000000011")
            val msgIds = List(5) { idx ->
                Uuid("20000000-0000-4000-8000-${(100 + idx).toString().padStart(12, '0')}")
            }
            val messages = msgIds.mapIndexed { idx, id ->
                testMessageDto(
                    id = id,
                    radioID = radioId,
                    contactID = contactId,
                    text = if (idx == 2) "beacon middle" else "dm-$idx",
                    timestamp = 1_700_000_100L + idx,
                    createdAt = (1_700_000_100L + idx).toDouble(),
                    sortDateRaw = (1_700_000_100L + idx).toDouble(),
                    direction = MessageDirection.INCOMING,
                    status = MessageStatus.Received,
                )
            }
            rt.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x11 })),
                contacts = listOf(
                    testContactDto(id = contactId, radioID = radioId, publicKey = ByteArray(32) { 0x22 }),
                ),
                channels = listOf(testChannelDto(radioID = radioId, slotIndex = 0, name = "Public")),
                messages = messages,
            )
            val chatStore = RustChatThreadStore({ radioId }, rt.hostProvider)
            val convStore = RustConversationListStore(rt.hostProvider)
            val dmConv = ChatConversationID.dm(radioId, contactId)

            val window = chatStore.fetchMessageWindow(dmConv, anchorSortDate = null, floorLimit = 3)
            assertEquals(msgIds.takeLast(3), window.messages.map { it.id })
            assertTrue(window.hasMore)

            val centered = assertNotNull(chatStore.fetchCenteredMessageWindow(dmConv, msgIds[2], 1, 1))
            assertEquals(listOf(msgIds[1], msgIds[2], msgIds[3]), centered.messages.map { it.id })
            assertTrue(centered.hasMoreOlder)
            assertTrue(centered.hasMoreNewer)

            val before = chatStore.fetchDirectMessagesBeforePage(contactId, assertNotNull(centered.oldestCursor), 2)
            assertEquals(listOf(msgIds[0]), before.messages.map { it.id })

            val after = chatStore.fetchDirectMessagesAfter(contactId, assertNotNull(centered.newestCursor), 2)
            assertEquals(listOf(msgIds[4]), after.messages.map { it.id })

            val dmHits = chatStore.searchDirectMessages(radioId, contactId, ChatSearchQuery("beacon"), 10)
            assertEquals(listOf(msgIds[2]), dmHits.map { it.id })

            val globalHits = convStore.searchGlobalMessages(radioId, ChatSearchQuery("beacon"), ChatFilter.ALL, 10)
            assertEquals(listOf(msgIds[2]), globalHits.map { it.id })
        }
    }

    @Test
    fun roomReadStorePreservesChronologicalAscOrderAcrossPages() = runBlocking {
        initLogging()
        TestRustRuntime("mc1-rust-room-paging-").use { rt ->
            val radioId = Uuid("20000000-0000-4000-8000-000000000020")
            val sessionId = Uuid("20000000-0000-4000-8000-000000000024")
            val totalMessages = 60
            val seededIds = List(totalMessages) { index ->
                Uuid("20000000-0000-4000-8000-${(1_000 + index).toString().padStart(12, '0')}")
            }
            val baseTs = 1_700_001_000L
            val rows = seededIds.mapIndexed { index, id ->
                testRoomMessageDto(
                    id = id,
                    sessionID = sessionId,
                    authorKeyPrefix = ByteArray(4) { 0x22 },
                    authorName = "Peer",
                    text = "room-$index",
                    timestamp = baseTs + index,
                    createdAt = (baseTs + index).toDouble(),
                    isFromSelf = false,
                    deduplicationKey = "rk-page-$index",
                    status = one.meshcore.model.RoomMessageStatus.Received,
                    maxRetryAttempts = 3,
                    failureSeen = true,
                )
            }
            rt.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x11 })),
                roomMemberships = listOf(
                    testRoomMembershipDto(
                        id = sessionId,
                        radioID = radioId,
                        publicKey = ByteArray(32) { 0x33 },
                        name = "Room",
                    ),
                ),
                roomMessages = rows,
            )

            val roomStore = RustRoomMembershipStore(rt.hostProvider)
            assertNotNull(roomStore.fetchMembershipById(sessionId))

            val newestPage = roomStore.fetchLatestRoomMessages(radioId, sessionId, 51)
            assertEquals(seededIds.takeLast(51), newestPage.map { it.id })

            val olderPage = roomStore.fetchRoomMessagesOlderThan(radioId, sessionId, newestPage.first(), 51)
            assertEquals(seededIds.dropLast(51), olderPage.map { it.id })
        }
    }

    @Test
    fun textRulesUtf8ToUtf16HighlightsHandleEmojiAndCjkThroughRustRoundTrip() = runBlocking {
        initLogging()
        val body = "🔥 Alert café* and 你好 🎉"
        val sender = "🚀 你好"
        val cafeStart = body.indexOf("café*")
        val cjkStart = body.indexOf("你好")
        val senderCjkStart = sender.indexOf("你好")

        val cafeHighlight = TextRulesPreference.RuleMatch.Highlight(cafeStart, "café*".length)
        val cafeUtf8 = utf16HighlightToUtf8Span(body, cafeHighlight)
        assertEquals(11u, cafeUtf8?.location)
        assertEquals(6u, cafeUtf8?.length)
        val cafeBack = utf8SpanToUtf16Highlight(body, 11, 6)
        assertEquals(cafeHighlight, cafeBack)
        assertEquals("café*", body.substring(cafeBack!!.location, cafeBack.location + cafeBack.length))

        val cjkHighlight = TextRulesPreference.RuleMatch.Highlight(cjkStart, "你好".length)
        val cjkUtf8 = utf16HighlightToUtf8Span(body, cjkHighlight)
        assertEquals(22u, cjkUtf8?.location)
        assertEquals(6u, cjkUtf8?.length)
        val cjkBack = utf8SpanToUtf16Highlight(body, 22, 6)
        assertEquals(cjkHighlight, cjkBack)
        assertEquals("你好", body.substring(cjkBack!!.location, cjkBack.location + cjkBack.length))

        val fireHighlight = TextRulesPreference.RuleMatch.Highlight(0, "🔥".length)
        val fireUtf8 = utf16HighlightToUtf8Span(body, fireHighlight)
        assertEquals(0u, fireUtf8?.location)
        assertEquals(4u, fireUtf8?.length)
        assertEquals(fireHighlight, utf8SpanToUtf16Highlight(body, 0, 4))
        val partyStart = body.indexOf("🎉")
        val partyHighlight = TextRulesPreference.RuleMatch.Highlight(partyStart, "🎉".length)
        val partyUtf8 = utf16HighlightToUtf8Span(body, partyHighlight)
        assertEquals(29u, partyUtf8?.location)
        assertEquals(4u, partyUtf8?.length)
        assertEquals(partyHighlight, utf8SpanToUtf16Highlight(body, 29, 4))

        assertNull(utf8SpanToUtf16Highlight(body, 1, 3))
        assertNull(utf8SpanToUtf16Highlight(body, 0, 2))
        assertNull(utf16HighlightToUtf8Span(body, TextRulesPreference.RuleMatch.Highlight(0, 1)))
        assertNull(utf16HighlightToUtf8Span(body, TextRulesPreference.RuleMatch.Highlight(1, 1)))
        assertNull(utf8SpanToUtf16Highlight(body, Int.MAX_VALUE, 1))
        assertNull(utf16HighlightToUtf8Span(body, TextRulesPreference.RuleMatch.Highlight(Int.MAX_VALUE, 1)))

        TestRustRuntime("mc1-rust-text-rules-utf16-").use { rt ->
            val link = TestMeshLink(publicKey = ByteArray(32) { 0x61 }, nodeName = "RulesRadio")
            rt.connectLink(link)
            val repo = RustTextRulesRepository(rt.hostProvider)
            val rule = TextRulesPreference.Rule(
                id = Uuid("20000000-0000-4000-8000-000000000099"),
                phrase = "你好",
                lookIn = TextRulesPreference.Rule.LookIn.MESSAGE_OR_SENDER,
                match = TextRulesPreference.Rule.Match.CONTAINS,
            )
            repo.savePreference(TextRulesPreference(rules = listOf(rule)))
            val ts = 1_700_000_200
            val hdr = byteArrayOf(
                0x08,
                0,
                0,
                0,
                ts.toByte(),
                (ts ushr 8).toByte(),
                (ts ushr 16).toByte(),
                (ts ushr 24).toByte(),
            )
            link.pushQueuedMessage(hdr + "$sender: $body".encodeToByteArray())
            val entry = withTimeout(5_000L) { repo.observeRecentlyBlocked().first { it.isNotEmpty() } }.single()
            assertEquals(body, entry.body)
            assertEquals(sender, entry.sender)
            val expectedBody = TextRulesPreference.RuleMatch.Highlight(cjkStart, "你好".length)
            val expectedSender = TextRulesPreference.RuleMatch.Highlight(senderCjkStart, "你好".length)
            assertEquals(listOf(expectedBody), entry.match.bodyHighlights)
            assertEquals(listOf(expectedSender), entry.match.senderHighlights)
            assertEquals("你好", entry.body.substring(expectedBody.location, expectedBody.location + expectedBody.length))
            val entrySender = assertNotNull(entry.sender)
            assertEquals(
                "你好",
                entrySender.substring(expectedSender.location, expectedSender.location + expectedSender.length),
            )
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun rxLogBurstUsesIncrementalPrependPreservesRemoteSessionRemovedAndDecaysPacketRate() = runTest {
        initLogging()
        val radioId = Uuid("30000000-0000-4000-8000-000000000001")
        val deviceId = Uuid("30000000-0000-4000-8000-000000000002")
        val sessionId = Uuid("30000000-0000-4000-8000-000000000003")
        val selfPk = ByteArray(32) { 0x71 }
        val roomPk = ByteArray(32) { 0x72 }
        val countingIo = CountingDispatcher(Dispatchers.IO)
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val baseUnixSecs = 1_700_010_000u
        val virtualNowMs = AtomicLong(baseUnixSecs.toLong() * 1_000L + 1_000L)
        val fixedClock = object : one.meshcore.rust.bridge.RustBridgeClock {
            private val mono = AtomicLong(10_000L)
            override fun monotonicMs(): ULong = mono.addAndGet(5L).toULong()
            override fun unixSeconds(): UInt = baseUnixSecs
        }
        TestRustRuntime(
            "mc1-rxlog-burst-",
            ioDispatcher = countingIo,
            writeDispatcher = Dispatchers.IO,
            clock = fixedClock,
        ).use { rt ->
            rt.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = selfPk)),
                remoteAdminTargets = listOf(
                    testRemoteAdminTargetDto(id = sessionId, radioID = radioId, publicKey = roomPk, name = "Repeater"),
                ),
            )
            val host = rt.host
            val bridge = RustEngineBridge(
                host = host,
                wakefulScheduler = WakefulScheduler.CoroutineDelay,
                clock = fixedClock,
                ioDispatcher = Dispatchers.IO,
                scope = bridgeScope,
            )
            val rxLogStore = RustRxLogStore(
                hostProvider = { host },
                activeRadioId = MutableStateFlow(radioId),
            )
            try {
                suspend fun <T> realTimeAwait(timeoutMs: Long = 10_000L, block: suspend () -> T): T =
                    withContext(Dispatchers.Default) { withTimeout(timeoutMs) { block() } }

                val link = TestMeshLink(publicKey = selfPk, nodeName = "RxBurstRadio")
                val syncDone = CompletableDeferred<Unit>()
                val syncWatcher = bridgeScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    host.events.first { it is PushEvent.SyncCompleted }
                    syncDone.complete(Unit)
                }
                val gen = bridge.attachLink(link, RadioEndpoint.Ble("AA:BB:CC:DD:EE:01", "RxBurstRadio"))
                val ready = realTimeAwait {
                    val state = host.connectionState.first {
                        it is EngineConnectionState.Ready && it.generation == gen
                    } as EngineConnectionState.Ready
                    syncDone.await()
                    state
                }
                syncWatcher.cancel()
                val liveRadioId = ready.radioId.toMc1Uuid()

                val latestEntries = MutableStateFlow<List<one.meshcore.tools.RxLogEntry>?>(null)
                val obsJob = bridgeScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    rxLogStore.observeByRadio(liveRadioId, limit = 400).collect { latestEntries.value = it }
                }
                realTimeAwait {
                    latestEntries.first { it != null }
                }
                val ioFetchesAfterInitialLoad = countingIo.dispatches.get()
                assertTrue(ioFetchesAfterInitialLoad >= 1, "Positive witness: initial SQLite fetch must run")

                val latestPpm = MutableStateFlow(-1)
                val ppmStore = RustRxLogStore(
                    hostProvider = { host },
                    activeRadioId = MutableStateFlow(liveRadioId),
                )
                val ppmJob = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    ppmStore.observePacketsPerMinute(
                        nowMsProvider = { virtualNowMs.get() },
                        windowMs = 60_000L,
                        decayTickMs = 1_000L,
                    ).collect { latestPpm.value = it }
                }
                realTimeAwait {
                    while (latestPpm.value != 0) {
                        runCurrent()
                        kotlinx.coroutines.delay(5)
                    }
                }
                val ioFetchesAfterBothSubscribed = countingIo.dispatches.get()

                val removedSessions = CopyOnWriteArrayList<Uuid>()
                val eventJob = bridgeScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    host.events.collect { event ->
                        if (event is PushEvent.RemoteAdminTargetRemoved) {
                            removedSessions += event.targetId.toMc1Uuid()
                        }
                    }
                }

                host.dispatch(FfiSessionAction.RemoveRemoteAdminTarget(sessionId.toFfiBytes()))
                val burstCount = 300
                for (i in 0 until burstCount) {
                    val frame = byteArrayOf(
                        0x88.toByte(),
                        24,
                        (-70).toByte(),
                        0x15,
                        0,
                        (i and 0xFF).toByte(),
                        ((i ushr 8) and 0xFF).toByte(),
                        0x42,
                        0x43,
                    )
                    host.runBlockingWrite { it.inboundFrame(gen, frame, host.currentClock()) }
                    if (i % 50 == 49) {
                        val expected = i + 1
                        realTimeAwait {
                            while (latestPpm.value < expected) {
                                runCurrent()
                                kotlinx.coroutines.delay(2)
                            }
                        }
                    }
                }

                realTimeAwait {
                    latestEntries.first { (it?.size ?: 0) >= burstCount }
                    while (sessionId !in removedSessions) kotlinx.coroutines.delay(5)
                    while (latestPpm.value < burstCount) {
                        runCurrent()
                        kotlinx.coroutines.delay(5)
                    }
                }

                assertEquals(
                    ioFetchesAfterBothSubscribed,
                    countingIo.dispatches.get(),
                    "observeByRadio and observePacketsPerMinute must perform 0 SQLite re-fetches during RX bursts",
                )
                assertTrue(sessionId in removedSessions, "RemoteSessionRemoved must never be dropped under RX burst")
                assertTrue(latestPpm.value >= burstCount, "Positive witness: packet rate must rise to >= $burstCount")

                virtualNowMs.addAndGet(65_000L)
                advanceTimeBy(2_000L)
                runCurrent()
                assertEquals(0, latestPpm.value, "observePacketsPerMinute must decay to 0 after 60s without traffic")

                obsJob.cancel()
                ppmJob.cancel()
                eventJob.cancel()
            } finally {
                bridge.close()
                bridgeScope.cancel()
            }
        }
    }

    @Test
    fun rxLogOverflowBumpsDirtyEpochAndReloadsMissingEntriesFromSqlite() = runBlocking {
        initLogging()
        TestRustRuntime("mc1-rxlog-overflow-").use { rt ->
            val link = TestMeshLink(publicKey = ByteArray(32) { 0x75 }, nodeName = "RxOverflow")
            val radioId = rt.connectLink(link)
            val ready = rt.host.connectionState.value as EngineConnectionState.Ready
            val store = RustRxLogStore(rt.hostProvider, activeRadioId = MutableStateFlow(radioId))
            val stallGate = CompletableDeferred<Unit>()
            val firstBlocked = CompletableDeferred<Unit>()
            val stalledSub = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                rt.host.rxLogEvents.collect {
                    firstBlocked.complete(Unit)
                    stallGate.await()
                }
            }
            val observed = MutableStateFlow<List<one.meshcore.tools.RxLogEntry>>(emptyList())
            val obsJob = launch(Dispatchers.Default) {
                store.observeByRadio(radioId, limit = 400).collect { observed.value = it }
            }
            try {
                val epochBefore = rt.host.dirtyEpochs.value.rxLog
                val totalFrames = 270
                for (i in 0 until totalFrames) {
                    val frame = byteArrayOf(
                        0x88.toByte(),
                        24,
                        (-70).toByte(),
                        0x15,
                        0,
                        (i and 0xFF).toByte(),
                        ((i ushr 8) and 0xFF).toByte(),
                        0x51,
                        0x52,
                    )
                    rt.host.runBlockingWrite { it.inboundFrame(ready.generation, frame, rt.host.currentClock()) }
                    if (i == 0) withTimeout(5_000L) { firstBlocked.await() }
                }
                withTimeout(5_000L) {
                    rt.host.dirtyEpochs.first { it.rxLog > epochBefore }
                }
                stallGate.complete(Unit)
                val finalEntries = withTimeout(5_000L) {
                    observed.first { it.size == totalFrames }
                }
                assertEquals(totalFrames, finalEntries.distinctBy { it.id }.size)
                assertEquals(store.list(radioId, limit = 400).map { it.id }.toSet(), finalEntries.map { it.id }.toSet())
            } finally {
                stallGate.complete(Unit)
                stalledSub.cancel()
                obsJob.cancel()
            }
        }
    }

    private interface PosixPipeLib : Library {
        fun pipe(fds: IntArray): Int
        fun write(fd: Int, buf: ByteArray, count: NativeLong): NativeLong
        fun close(fd: Int): Int

        companion object {
            val INSTANCE: PosixPipeLib = Native.load("c", PosixPipeLib::class.java)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun stalledSafPipeTimesOutWithoutWedgingBackupDispatcherAndClosesStagedHandles(): Unit = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-saf-pipe-timeout-").toFile()
        val dbDir = File(tmp, "db").apply { mkdirs() }
        val stagingDir = File(tmp, "staging").apply { mkdirs() }
        val backupDispatcher = Dispatchers.IO.limitedParallelism(1)
        val stagingDispatcher = Dispatchers.IO.limitedParallelism(1)
        val host = RustRuntimeHost.open(
            dbDir = dbDir.absolutePath,
            stagingDir = stagingDir.absolutePath,
            ioDispatcher = Dispatchers.IO,
            writeDispatcher = Dispatchers.IO,
            clock = SystemRustBridgeClock(),
        )
        val backup = RustBackupCoordinator(
            host = host,
            backupDispatcher = backupDispatcher,
            stagingDispatcher = stagingDispatcher,
            stagingTimeoutMs = 250L,
        )
        val fds = IntArray(2) { -1 }
        try {
            assertEquals(0, PosixPipeLib.INSTANCE.pipe(fds), "POSIX pipe creation must succeed")
            val readFd = fds[0]
            val writeFd = fds[1]
            assertTrue(readFd >= 0 && writeFd >= 0)

            val stalledStage = async {
                runCatching { backup.stageHandleFromBorrowedFd(readFd) }
            }

            val concurrentExport = File(tmp, "concurrent-export.mc1backup")
            val exportedManifest = withTimeout(5_000L) {
                backup.exportToPath(
                    outputPath = concurrentExport.absolutePath,
                    exportDateEpochSeconds = 1_700_000_000.0,
                    appVersion = "1.0.0",
                    appBuild = "1",
                    userDefaults = null,
                )
            }
            assertEquals(0uL, exportedManifest.manifest.deviceCount)
            assertTrue(concurrentExport.isFile && concurrentExport.length() > 0L)

            val stageOutcome = withTimeout(5_000L) { stalledStage.await() }
            assertTrue(
                stageOutcome.exceptionOrNull() is AppBackupError.InvalidFile,
                "Expected timeout mapped to AppBackupError.InvalidFile, got $stageOutcome",
            )

            val stagedForCancel = withTimeout(2_000L) {
                backup.stageHandleFromPath(concurrentExport.absolutePath)
            }
            stagedForCancel.cancel()
            assertFailsWith<IllegalStateException> {
                stagedForCancel.ffi.manifest()
            }

            val stagedForCommit = withTimeout(2_000L) {
                backup.stageHandleFromPath(concurrentExport.absolutePath)
            }
            backup.commitHandle(stagedForCommit)
            assertFailsWith<IllegalStateException> {
                stagedForCommit.ffi.manifest()
            }
        } finally {
            if (fds[1] >= 0) PosixPipeLib.INSTANCE.close(fds[1])
            if (fds[0] >= 0) PosixPipeLib.INSTANCE.close(fds[0])
            host.close()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun stageHandleFromBorrowedFdReadsClosedPipeToEof(): Unit = runBlocking {
        initLogging()
        val tmp = Files.createTempDirectory("mc1-saf-pipe-eof-").toFile()
        val dbDir = File(tmp, "db").apply { mkdirs() }
        val stagingDir = File(tmp, "staging").apply { mkdirs() }
        val host = RustRuntimeHost.open(
            dbDir = dbDir.absolutePath,
            stagingDir = stagingDir.absolutePath,
            ioDispatcher = Dispatchers.IO,
            writeDispatcher = Dispatchers.IO,
            clock = SystemRustBridgeClock(),
        )
        val backup = RustBackupCoordinator(
            host = host,
            backupDispatcher = Dispatchers.IO,
            stagingDispatcher = Dispatchers.IO,
            stagingTimeoutMs = 5_000L,
        )
        val fds = IntArray(2) { -1 }
        try {
            val exportFile = File(tmp, "pipe-eof.mc1backup")
            val exportedManifest = withTimeout(5_000L) {
                backup.exportToPath(
                    outputPath = exportFile.absolutePath,
                    exportDateEpochSeconds = 1_700_000_000.0,
                    appVersion = "1.0.0",
                    appBuild = "1",
                    userDefaults = null,
                )
            }
            val payload = exportFile.readBytes()
            assertTrue(payload.isNotEmpty(), "Exported backup payload must be non-empty")

            assertEquals(0, PosixPipeLib.INSTANCE.pipe(fds), "POSIX pipe creation must succeed")
            var written = 0
            while (written < payload.size) {
                val chunk = if (written == 0) payload else payload.copyOfRange(written, payload.size)
                val n = PosixPipeLib.INSTANCE.write(
                    fds[1],
                    chunk,
                    NativeLong(chunk.size.toLong()),
                ).toLong()
                assertTrue(n > 0L, "POSIX pipe write must make progress, got $n")
                written += n.toInt()
            }
            assertEquals(0, PosixPipeLib.INSTANCE.close(fds[1]))
            fds[1] = -1

            val staged = withTimeout(5_000L) {
                backup.stageHandleFromBorrowedFd(fds[0])
            }
            try {
                val manifest = staged.ffi.manifest()
                assertEquals(exportedManifest.version, manifest.version)
                assertEquals(exportedManifest.exportDate, manifest.exportDate)
                assertEquals(exportedManifest.appVersion, manifest.appVersion)
                assertEquals(exportedManifest.appBuild, manifest.appBuild)
                assertEquals(exportedManifest.manifest.deviceCount, manifest.manifest.deviceCount)
            } finally {
                staged.cancel()
            }
        } finally {
            if (fds[1] >= 0) PosixPipeLib.INSTANCE.close(fds[1])
            if (fds[0] >= 0) PosixPipeLib.INSTANCE.close(fds[0])
            host.close()
            tmp.deleteRecursively()
        }
    }

    @Test
    fun textRulesStorePersistsDirectlyToSqliteAndRoomHasInlineMediaProjectsCorrectly() = runTest {
        val radioId = Uuid("40000000-0000-4000-8000-000000000001")
        val roomId = Uuid("40000000-0000-4000-8000-000000000002")
        val plainMsgId = Uuid("40000000-0000-4000-8000-000000000003")
        val mediaMsgId = Uuid("40000000-0000-4000-8000-000000000004")
        TestRustRuntime("mc1-text-rules-sqlite-").use { rt ->
            rt.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x51 })),
                roomMemberships = listOf(testRoomMembershipDto(id = roomId, radioID = radioId, name = "Lobby")),
                roomMessages = listOf(
                    testRoomMessageDto(
                        id = plainMsgId,
                        sessionID = roomId,
                        text = "hello room",
                        deduplicationKey = "r1",
                    ),
                    testRoomMessageDto(
                        id = mediaMsgId,
                        sessionID = roomId,
                        text = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\"",
                        deduplicationKey = "r2",
                    ),
                ),
            )
            val roomStore = RustRoomMembershipStore(rt.hostProvider)
            assertFalse(assertNotNull(roomStore.fetchRoomMessage(plainMsgId)).hasInlineMedia)
            assertTrue(assertNotNull(roomStore.fetchRoomMessage(mediaMsgId)).hasInlineMedia)

            val repo = RustTextRulesRepository(rt.hostProvider)
            val store = TextRulesStore(repo)
            store.load()
            assertEquals(TextRulesPreference(), store.state.value)

            val rule1 = TextRulesPreference.Rule(
                id = Uuid("40000000-0000-4000-8000-000000000011"),
                phrase = "spam",
                lookIn = TextRulesPreference.Rule.LookIn.MESSAGE,
                match = TextRulesPreference.Rule.Match.CONTAINS,
            )
            val rule2 = TextRulesPreference.Rule(
                id = Uuid("40000000-0000-4000-8000-000000000012"),
                phrase = "bot",
                lookIn = TextRulesPreference.Rule.LookIn.SENDER,
                match = TextRulesPreference.Rule.Match.WHOLE_FIELD,
            )
            assertTrue(store.upsertRule(rule1))
            assertEquals(listOf(rule1), store.rules())
            store.replaceRules(listOf(rule1, rule2))
            assertEquals(2, store.rules().size)
            assertTrue(store.deleteRule(rule1.id))
            assertEquals(listOf(rule2), store.rules())

            val key = TextRulesPreference.Key(radioId, roomId)
            store.setSelection(TextRulesPreference.Kind.ROOM, TextRulesPreference.Selection.Fixed(setOf(key)))
            assertEquals(
                TextRulesPreference.Selection.Fixed(setOf(key)),
                store.state.value?.selection(TextRulesPreference.Kind.ROOM),
            )
            assertTrue(store.setConversationOverride(TextRulesPreference.Kind.ROOM, key, enabled = null))

            store.update {
                it.withSelection(TextRulesPreference.Kind.DIRECT_MESSAGE, TextRulesPreference.Selection.All)
            }

            val reloaded = TextRulesStore(repo)
            reloaded.load()
            assertEquals(listOf(rule2), reloaded.state.value?.rules)
            assertEquals(
                TextRulesPreference.Selection.All,
                reloaded.state.value?.selection(TextRulesPreference.Kind.DIRECT_MESSAGE),
            )
        }
    }

    @Test
    fun scopedNodePasswordMigrationPreservesSiblingAndPreventsResurrection() = runBlocking {
        val key = ByteArray(32) { 0x5A }
        val store = InMemoryNodePasswordStore()
        store.seedLegacyPassword(key, "legacy-1x")

        assertEquals("legacy-1x", store.retrievePassword(NodePasswordScope.ROOM_MEMBER, key))
        assertEquals("legacy-1x", store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, key))

        store.deletePassword(NodePasswordScope.ROOM_MEMBER, key)
        assertNull(store.retrievePassword(NodePasswordScope.ROOM_MEMBER, key))
        assertEquals("legacy-1x", store.retrievePassword(NodePasswordScope.REMOTE_ADMIN, key))
        assertFalse(store.hasPassword(NodePasswordScope.ROOM_MEMBER, key))
        assertTrue(store.hasPassword(NodePasswordScope.REMOTE_ADMIN, key))

        val store2 = InMemoryNodePasswordStore()
        store2.seedLegacyPassword(key, "legacy-shared")
        store2.storePassword(NodePasswordScope.ROOM_MEMBER, key, "room-only")
        assertEquals("room-only", store2.retrievePassword(NodePasswordScope.ROOM_MEMBER, key))
        assertEquals("legacy-shared", store2.retrievePassword(NodePasswordScope.REMOTE_ADMIN, key))
        store2.deletePassword(NodePasswordScope.ROOM_MEMBER, key)
        assertNull(store2.retrievePassword(NodePasswordScope.ROOM_MEMBER, key))
        assertEquals("legacy-shared", store2.retrievePassword(NodePasswordScope.REMOTE_ADMIN, key))

        var legacyDeleted = false
        assertFailsWith<RemoteNodeError.DeviceLocked> {
            ScopedNodePasswordMigration.deleteScoped(
                scope = NodePasswordScope.ROOM_MEMBER,
                hasSlot = { false },
                loadLegacy = { NodePasswordLoadOutcome.DeviceLocked },
                saveSlot = { _, _ -> },
                deleteSlot = {},
                deleteLegacy = { legacyDeleted = true },
            )
        }
        assertFalse(legacyDeleted)
    }

    @Test
    fun splitRoomMembershipAndRemoteAdminTargetStoresPrefixMatchAndFieldPatchWork() = runBlocking {
        initLogging()
        TestRustRuntime("mc1-rust-split-stores-").use { rt ->
            val radioId = Uuid("50000000-0000-4000-8000-000000000001")
            val roomId = Uuid("50000000-0000-4000-8000-000000000002")
            val targetId = Uuid("50000000-0000-4000-8000-000000000003")
            val uniqueContactId = Uuid("50000000-0000-4000-8000-000000000004")
            val ambigAId = Uuid("50000000-0000-4000-8000-000000000005")
            val ambigBId = Uuid("50000000-0000-4000-8000-000000000006")
            val selfMsgId = Uuid("50000000-0000-4000-8000-000000000007")
            val remoteMsgId = Uuid("50000000-0000-4000-8000-000000000008")

            val uniqueKey = ByteArray(32) { 0x10 }.apply {
                this[0] = 0x11
                this[1] = 0x22
                this[2] = 0x33
                this[3] = 0x44
            }
            val ambigKeyA = ByteArray(32) { 0xAA.toByte() }.apply { this[31] = 0x01 }
            val ambigKeyB = ByteArray(32) { 0xAA.toByte() }.apply { this[31] = 0x02 }
            val roomKey = ByteArray(32) { 0x55 }
            val repeaterKey = ByteArray(32) { 0x66 }

            rt.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x01 })),
                contacts = listOf(
                    testContactDto(id = uniqueContactId, radioID = radioId, publicKey = uniqueKey, name = "Unique"),
                    testContactDto(id = ambigAId, radioID = radioId, publicKey = ambigKeyA, name = "AmbigA"),
                    testContactDto(id = ambigBId, radioID = radioId, publicKey = ambigKeyB, name = "AmbigB"),
                ),
                roomMemberships = listOf(
                    testRoomMembershipDto(
                        id = roomId,
                        radioID = radioId,
                        publicKey = roomKey,
                        name = "Camp Room",
                        permissionLevel = RoomPermissionLevel.READ_WRITE,
                    ),
                ),
                remoteAdminTargets = listOf(
                    testRemoteAdminTargetDto(
                        id = targetId,
                        radioID = radioId,
                        publicKey = repeaterKey,
                        name = "Ridge Repeater",
                        role = RemoteNodeRole.REPEATER,
                        permissionLevel = RoomPermissionLevel.ADMIN,
                    ),
                ),
                roomMessages = listOf(
                    testRoomMessageDto(
                        id = selfMsgId,
                        sessionID = roomId,
                        text = "outbound",
                        isFromSelf = true,
                        status = RoomMessageStatus.SENT,
                        deduplicationKey = "dk-self",
                    ),
                    testRoomMessageDto(
                        id = remoteMsgId,
                        sessionID = roomId,
                        authorKeyPrefix = byteArrayOf(0x11, 0x22, 0x33, 0x44),
                        authorName = "Unique",
                        text = "inbound",
                        isFromSelf = false,
                        status = RoomMessageStatus.Received,
                        deduplicationKey = "dk-remote",
                    ),
                ),
            )

            assertEquals(roomId, rt.roomMembershipStore.fetchMembershipById(roomId)?.id)
            assertNull(rt.roomMembershipStore.fetchMembershipById(targetId))
            assertEquals(targetId, rt.remoteAdminTargetStore.fetchTargetById(targetId)?.id)
            assertNull(rt.remoteAdminTargetStore.fetchTargetById(roomId))

            val selfMsg = assertNotNull(rt.roomMembershipStore.fetchRoomMessage(selfMsgId))
            assertEquals(RoomPostAuthor.SelfLocal, selfMsg.author)
            val remoteMsg = assertNotNull(rt.roomMembershipStore.fetchRoomMessage(remoteMsgId))
            assertEquals(RoomPostAuthor.Remote(byteArrayOf(0x11, 0x22, 0x33, 0x44)), remoteMsg.author)
            assertEquals(
                RoomPostAuthor.Remote(byteArrayOf(0x11, 0x22, 0x33, 0x44)).hashCode(),
                remoteMsg.author.hashCode(),
            )

            assertEquals(
                PrefixMatch.None,
                rt.contactStore.fetchContactByPrefix(radioId, byteArrayOf(0x77, 0x77, 0x77, 0x77)),
            )
            val uniqueMatch = rt.contactStore.fetchContactByPrefix(radioId, uniqueKey.copyOf(4))
            assertEquals(uniqueContactId, (uniqueMatch as PrefixMatch.Unique).contact.id)
            assertEquals(
                PrefixMatch.Ambiguous,
                rt.contactStore.fetchContactByPrefix(radioId, ambigKeyA.copyOf(4)),
            )
            assertNull(rt.roomMembershipStore.findContactNameByKeyPrefix(radioId, ambigKeyA.copyOf(4)))
            assertEquals("Unique", rt.roomMembershipStore.findContactNameByKeyPrefix(radioId, uniqueKey.copyOf(4)))

            assertTrue(
                rt.contactStore.updateContactLocalFields(
                    uniqueContactId,
                    ContactLocalFieldsPatch(
                        nickname = FieldPatch.Set("Nick"),
                        ocv = FieldPatch.Set(ContactOcvPatchValue(preset = "custom", customArray = "4200,3600")),
                    ),
                ),
            )
            val afterSet = assertNotNull(rt.contactStore.fetchContact(uniqueContactId))
            assertEquals("Nick", afterSet.nickname)
            assertEquals("custom", afterSet.ocvPreset)
            assertEquals("4200,3600", afterSet.customOCVArrayString)

            assertTrue(
                rt.contactStore.updateContactLocalFields(
                    uniqueContactId,
                    ContactLocalFieldsPatch(isPinned = true),
                ),
            )
            val afterUnchanged = assertNotNull(rt.contactStore.fetchContact(uniqueContactId))
            assertEquals("Nick", afterUnchanged.nickname)
            assertEquals("custom", afterUnchanged.ocvPreset)
            assertTrue(afterUnchanged.isPinned)

            assertTrue(
                rt.contactStore.updateContactLocalFields(
                    uniqueContactId,
                    ContactLocalFieldsPatch(nickname = FieldPatch.Clear, ocv = FieldPatch.Clear),
                ),
            )
            val afterClear = assertNotNull(rt.contactStore.fetchContact(uniqueContactId))
            assertNull(afterClear.nickname)
            assertNull(afterClear.ocvPreset)
            assertNull(afterClear.customOCVArrayString)
        }
    }

    @Test
    fun nodeSnapshotHistoryTracksHasAnyHistorySampleKindAndTypedTelemetry() = runBlocking {
        initLogging()
        TestRustRuntime("mc1-rust-snapshots-").use { rt ->
            val radioId = Uuid("60000000-0000-4000-8000-000000000001")
            val nodeKey = ByteArray(32) { 0x42 }
            val unknownKey = ByteArray(32) { 0x99.toByte() }
            val statusId = Uuid("60000000-0000-4000-8000-000000000002")
            val telemetryId = Uuid("60000000-0000-4000-8000-000000000003")

            rt.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x01 })),
                nodeStatusSnapshots = listOf(
                    NodeStatusSnapshotDto(
                        id = statusId,
                        timestamp = 1_700_000_100.0,
                        nodePublicKey = nodeKey,
                        batteryMillivolts = 3920,
                        sampleKind = SnapshotSampleKind.STATUS,
                    ),
                    NodeStatusSnapshotDto(
                        id = telemetryId,
                        timestamp = 1_700_000_200.0,
                        nodePublicKey = nodeKey,
                        telemetryEntries = listOf(
                            TelemetrySnapshotEntry(1, LPPSensorType.TEMPERATURE, 22.5, isMcuTemperature = false),
                            TelemetrySnapshotEntry(1, LPPSensorType.TEMPERATURE, 39.0, isMcuTemperature = true),
                        ),
                        sampleKind = SnapshotSampleKind.TELEMETRY,
                    ),
                ),
            )

            val snapshots = RustNodeSnapshotStore(rt.hostProvider)
            val emptyHistory = snapshots.fetchSnapshotHistory(unknownKey, since = null)
            assertFalse(emptyHistory.hasAnyHistory)
            assertTrue(emptyHistory.snapshots.isEmpty())

            val futureWindow = snapshots.fetchSnapshotHistory(nodeKey, since = 1_800_000_000.0)
            assertTrue(futureWindow.hasAnyHistory)
            assertTrue(futureWindow.snapshots.isEmpty())

            val fullHistory = snapshots.fetchSnapshotHistory(nodeKey, since = null)
            assertTrue(fullHistory.hasAnyHistory)
            assertEquals(2, fullHistory.snapshots.size)

            val latestStatus = assertNotNull(snapshots.fetchLatestSnapshotByKind(nodeKey, SnapshotSampleKind.STATUS))
            assertEquals(statusId, latestStatus.id)
            assertEquals(SnapshotSampleKind.STATUS, latestStatus.sampleKind)

            val latestTelemetry = assertNotNull(
                snapshots.fetchLatestSnapshotByKind(nodeKey, SnapshotSampleKind.TELEMETRY),
            )
            assertEquals(telemetryId, latestTelemetry.id)
            assertEquals(
                listOf(
                    TelemetrySnapshotEntry(1, LPPSensorType.TEMPERATURE, 22.5, isMcuTemperature = false),
                    TelemetrySnapshotEntry(1, LPPSensorType.TEMPERATURE, 39.0, isMcuTemperature = true),
                ),
                latestTelemetry.telemetryEntries,
            )
        }
    }

    @Test
    fun conversationListSnapshotAndOffsetWindowPageWorkAgainstRealRuntime() = runBlocking {
        initLogging()
        TestRustRuntime("mc1-rust-v2-snapshot-").use { rt ->
            val radioId = Uuid("20000000-0000-4000-8000-000000000050")
            val contactId = Uuid("20000000-0000-4000-8000-000000000051")
            val channelId = Uuid("20000000-0000-4000-8000-000000000052")
            val roomId = Uuid("20000000-0000-4000-8000-000000000053")
            val msgIds = List(4) { idx ->
                Uuid("20000000-0000-4000-8000-${(2_000 + idx).toString().padStart(12, '0')}")
            }
            val channelMsgId = Uuid("20000000-0000-4000-8000-000000002010")
            val roomMsgId = Uuid("20000000-0000-4000-8000-000000002011")

            rt.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x11 })),
                contacts = listOf(
                    testContactDto(
                        id = contactId,
                        radioID = radioId,
                        publicKey = ByteArray(32) { 0x22 },
                        name = "Alice",
                        lastMessageDate = 1_700_000_103.0,
                        unreadCount = 2,
                    ),
                ),
                channels = listOf(
                    testChannelDto(
                        id = channelId,
                        radioID = radioId,
                        slotIndex = 0,
                        name = "Public",
                        lastMessageDate = 1_700_000_104.0,
                        unreadCount = 1,
                    ),
                ),
                roomMemberships = listOf(
                    testRoomMembershipDto(
                        id = roomId,
                        radioID = radioId,
                        publicKey = ByteArray(32) { 0x33 },
                        name = "Lobby",
                        unreadCount = 1,
                    ),
                ),
                messages = msgIds.mapIndexed { idx, id ->
                    val incoming = idx >= 2
                    testMessageDto(
                        id = id,
                        radioID = radioId,
                        contactID = contactId,
                        text = "dm-$idx",
                        timestamp = 1_700_000_100L + idx,
                        createdAt = (1_700_000_100L + idx).toDouble(),
                        sortDateRaw = (1_700_000_100L + idx).toDouble(),
                        direction = if (incoming) MessageDirection.INCOMING else MessageDirection.OUTGOING,
                        status = if (incoming) MessageStatus.Received else MessageStatus.DM_DELIVERED,
                    )
                } + testMessageDto(
                    id = channelMsgId,
                    radioID = radioId,
                    channelID = channelId,
                    text = "channel latest",
                    timestamp = 1_700_000_104L,
                    createdAt = 1_700_000_104.0,
                    sortDateRaw = 1_700_000_104.0,
                    direction = MessageDirection.INCOMING,
                    status = MessageStatus.Received,
                ),
                roomMessages = listOf(
                    testRoomMessageDto(
                        id = roomMsgId,
                        sessionID = roomId,
                        authorKeyPrefix = ByteArray(4) { 0x33 },
                        authorName = "Peer",
                        text = "room latest",
                        timestamp = 1_700_000_105L,
                        createdAt = 1_700_000_105.0,
                        isFromSelf = false,
                        deduplicationKey = "rk-snap-1",
                        status = RoomMessageStatus.Received,
                    ),
                ),
            )

            val convStore = RustConversationListStore(rt.hostProvider)
            val chatStore = RustChatThreadStore({ radioId }, rt.hostProvider)

            val snapshot = convStore.fetchConversationListSnapshot(radioId)
            assertEquals(listOf(contactId), snapshot.contacts.map { it.id })
            assertEquals(listOf(channelId), snapshot.channels.map { it.id })
            assertEquals(listOf(roomId), snapshot.rooms.map { it.id })
            assertEquals("dm-3", snapshot.lastMessages[contactId]?.text)
            assertEquals("channel latest", snapshot.lastMessages[channelId]?.text)
            assertEquals("room latest", snapshot.lastRoomMessages[roomId]?.text)
            assertEquals(2, snapshot.totalUnreadCounts.contacts)
            assertEquals(1, snapshot.totalUnreadCounts.channels)
            assertEquals(1, snapshot.totalUnreadCounts.rooms)

            val newestPage = chatStore.fetchDirectMessages(contactId, limit = 2, offset = 0)
            assertEquals(listOf(msgIds[2], msgIds[3]), newestPage.map { it.id })
            val olderOffsetPage = chatStore.fetchDirectMessages(contactId, limit = 2, offset = 2)
            assertEquals(listOf(msgIds[0], msgIds[1]), olderOffsetPage.map { it.id })
        }
    }

    @Test
    fun v2ReturningMutationsBatchRemoveAndAtomicClearWorkAgainstRealRuntime() = runBlocking {
        initLogging()
        TestRustRuntime("mc1-rust-v2-mutations-").use { rt ->
            val radioId = Uuid("20000000-0000-4000-8000-000000000060")
            val keepContactId = Uuid("20000000-0000-4000-8000-000000000061")
            val deleteContactId = Uuid("20000000-0000-4000-8000-000000000062")
            val channelId = Uuid("20000000-0000-4000-8000-000000000063")
            val roomId = Uuid("20000000-0000-4000-8000-000000000064")
            val keepKey = ByteArray(32) { 0x41 }
            val deleteKey = ByteArray(32) { 0x42 }

            rt.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x11 })),
                contacts = listOf(
                    testContactDto(
                        id = keepContactId,
                        radioID = radioId,
                        publicKey = keepKey,
                        name = "Keep",
                        lastMessageDate = 1_700_000_200.0,
                        unreadCount = 4,
                    ),
                    testContactDto(
                        id = deleteContactId,
                        radioID = radioId,
                        publicKey = deleteKey,
                        name = "Delete",
                    ),
                ),
                channels = listOf(
                    testChannelDto(
                        id = channelId,
                        radioID = radioId,
                        slotIndex = 0,
                        name = "Ops",
                        lastMessageDate = 1_700_000_201.0,
                        unreadCount = 2,
                    ),
                ),
                roomMemberships = listOf(
                    testRoomMembershipDto(
                        id = roomId,
                        radioID = radioId,
                        publicKey = ByteArray(32) { 0x43 },
                        name = "OpsRoom",
                        unreadCount = 5,
                    ),
                ),
                messages = listOf(
                    testMessageDto(
                        id = Uuid("20000000-0000-4000-8000-000000003001"),
                        radioID = radioId,
                        contactID = keepContactId,
                        text = "dm msg",
                        timestamp = 1_700_000_200L,
                        createdAt = 1_700_000_200.0,
                        sortDateRaw = 1_700_000_200.0,
                        direction = MessageDirection.INCOMING,
                        status = MessageStatus.Received,
                    ),
                    testMessageDto(
                        id = Uuid("20000000-0000-4000-8000-000000003002"),
                        radioID = radioId,
                        channelID = channelId,
                        text = "chan msg",
                        timestamp = 1_700_000_201L,
                        createdAt = 1_700_000_201.0,
                        sortDateRaw = 1_700_000_201.0,
                        direction = MessageDirection.INCOMING,
                        status = MessageStatus.Received,
                    ),
                ),
                roomMessages = listOf(
                    testRoomMessageDto(
                        id = Uuid("20000000-0000-4000-8000-000000003003"),
                        sessionID = roomId,
                        authorKeyPrefix = ByteArray(4) { 0x43 },
                        authorName = "Peer",
                        text = "room msg",
                        timestamp = 1_700_000_202L,
                        createdAt = 1_700_000_202.0,
                        isFromSelf = false,
                        deduplicationKey = "rk-clear-1",
                        status = RoomMessageStatus.Received,
                    ),
                ),
            )

            val contactStore = RustContactStore(rt.hostProvider)
            val convStore = RustConversationListStore(rt.hostProvider)
            val roomStore = RustRoomMembershipStore(rt.hostProvider)
            val chatStore = RustChatThreadStore({ radioId }, rt.hostProvider)

            val avatarUpdated = assertNotNull(contactStore.updateContactAvatar(keepContactId, byteArrayOf(1, 2, 3)))
            assertNotNull(avatarUpdated.avatarCacheKey)

            assertTrue(
                contactStore.updateContactLocalFields(
                    keepContactId,
                    ContactLocalFieldsPatch(nickname = FieldPatch.Set("Keeper"), isMuted = true),
                ),
            )
            val updatedContact = assertNotNull(contactStore.fetchContact(keepContactId))
            assertEquals("Keeper", updatedContact.nickname)
            assertTrue(updatedContact.isMuted)

            convStore.setChannelFloodScope(channelId, ChannelFloodScope.Region("pnw"))
            convStore.setChannelNotificationLevel(channelId, NotificationLevel.MENTIONS_ONLY)
            convStore.setChannelPinned(channelId, true)
            val updatedChannel = assertNotNull(convStore.fetchChannelById(channelId))
            assertEquals("pnw", updatedChannel.regionScope)
            assertEquals(NotificationLevel.MENTIONS_ONLY, updatedChannel.notificationLevel)
            assertTrue(updatedChannel.isPinned)

            convStore.setSessionNotificationLevel(roomId, NotificationLevel.MUTED)
            convStore.setSessionPinned(roomId, true)
            val updatedRoom = assertNotNull(roomStore.fetchMembershipById(roomId))
            assertEquals(NotificationLevel.MUTED, updatedRoom.notificationLevel)
            assertTrue(updatedRoom.isPinned)

            val removedIds = contactStore.deleteContacts(
                radioID = radioId,
                publicKeys = listOf(keepKey, deleteKey),
                skippingPublicKeys = { setOf(keepKey.toUppercaseHex()) },
            )
            assertEquals(listOf(deleteContactId), removedIds)
            assertNull(contactStore.fetchContact(deleteContactId))
            assertNotNull(contactStore.fetchContact(keepContactId))

            contactStore.clearDirectConversation(radioId, keepContactId)
            assertTrue(chatStore.fetchDirectMessages(keepContactId, limit = 10, offset = 0).isEmpty())
            assertEquals(0, contactStore.fetchContact(keepContactId)?.unreadCount)

            convStore.clearChannelConversation(radioId, channelId)
            assertTrue(chatStore.fetchChannelMessages(radioId, channelId, limit = 10, offset = 0).isEmpty())
            assertEquals(0, convStore.fetchChannelById(channelId)?.unreadCount)

            roomStore.clearRoomConversation(roomId)
            assertTrue(roomStore.fetchLatestRoomMessages(radioId, roomId, limit = 10).isEmpty())
            assertEquals(0, roomStore.fetchMembershipById(roomId)?.unreadCount)
        }
    }

    @Test
    fun v2SearchFiltersInRustBeforeApplyingLimit() = runBlocking {
        initLogging()
        TestRustRuntime("mc1-rust-v2-search-").use { rt ->
            val radioId = Uuid("20000000-0000-4000-8000-000000000070")
            val contactId = Uuid("20000000-0000-4000-8000-000000000071")
            val olderHitId = Uuid("20000000-0000-4000-8000-000000004001")
            val newerImageId = Uuid("20000000-0000-4000-8000-000000004002")

            rt.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x11 })),
                contacts = listOf(
                    testContactDto(id = contactId, radioID = radioId, publicKey = ByteArray(32) { 0x51 }),
                ),
                messages = listOf(
                    testMessageDto(
                        id = olderHitId,
                        radioID = radioId,
                        contactID = contactId,
                        text = "older alpha match",
                        timestamp = 1_700_000_300L,
                        createdAt = 1_700_000_300.0,
                        sortDateRaw = 1_700_000_300.0,
                        direction = MessageDirection.INCOMING,
                        status = MessageStatus.Received,
                    ),
                    testMessageDto(
                        id = newerImageId,
                        radioID = radioId,
                        contactID = contactId,
                        text = "im3:alpha_payload_ignored_by_search",
                        timestamp = 1_700_000_301L,
                        createdAt = 1_700_000_301.0,
                        sortDateRaw = 1_700_000_301.0,
                        direction = MessageDirection.INCOMING,
                        status = MessageStatus.Received,
                    ),
                ),
            )

            val chatStore = RustChatThreadStore({ radioId }, rt.hostProvider)
            val convStore = RustConversationListStore(rt.hostProvider)

            val dmHits = chatStore.searchDirectMessages(radioId, contactId, ChatSearchQuery("alpha"), limit = 1)
            assertEquals(listOf(olderHitId), dmHits.map { it.id })

            val globalHits = convStore.searchGlobalMessages(
                radioId,
                ChatSearchQuery("alpha"),
                ChatFilter.ALL,
                limit = 1,
            )
            assertEquals(listOf(olderHitId), globalHits.map { it.id })
        }
    }

    @Test
    fun batchDeleteContactsRemovesMultipleInOneInvalidationAndDiscoveredObserverSkipsContactFieldEdits() = runBlocking {
        initLogging()
        TestRustRuntime("mc1-rust-batch-del-").use { rt ->
            val radioId = Uuid("20000000-0000-4000-8000-000000000080")
            val idA = Uuid("20000000-0000-4000-8000-000000000081")
            val idB = Uuid("20000000-0000-4000-8000-000000000082")
            val idC = Uuid("20000000-0000-4000-8000-000000000083")
            val keyA = ByteArray(32) { 0x61 }
            val keyB = ByteArray(32) { 0x62 }
            val keyC = ByteArray(32) { 0x63 }
            val missingKey = ByteArray(32) { 0x64 }

            rt.seedBackup(
                devices = listOf(testDeviceDto(radioID = radioId, publicKey = ByteArray(32) { 0x11 })),
                contacts = listOf(
                    testContactDto(id = idA, radioID = radioId, publicKey = keyA, name = "A"),
                    testContactDto(id = idB, radioID = radioId, publicKey = keyB, name = "B"),
                    testContactDto(id = idC, radioID = radioId, publicKey = keyC, name = "C"),
                ),
            )

            val contactStore = RustContactStore(rt.hostProvider)
            val discoveredStore = RustDiscoveredNodeStore(rt.hostProvider)

            withTimeout(5_000L) { rt.host.dirtyEpochs.first { it.contacts >= 1L } }
            val contactsEpochBefore = rt.host.dirtyEpochs.value.contacts
            val discoveredBeforeDelete = rt.host.dirtyEpochs.value.discoveredNodes
            val removed = contactStore.deleteContacts(
                radioID = radioId,
                publicKeys = listOf(keyA, keyB, keyC, missingKey),
                skippingPublicKeys = { setOf(keyC.toUppercaseHex()) },
            )
            assertEquals(setOf(idA, idB), removed.toSet())
            assertNull(contactStore.fetchContact(idA))
            assertNull(contactStore.fetchContact(idB))
            assertNotNull(contactStore.fetchContact(idC))
            withTimeout(5_000L) { rt.host.dirtyEpochs.first { it.contacts >= contactsEpochBefore + 1L } }
            assertEquals(contactsEpochBefore + 1L, rt.host.dirtyEpochs.value.contacts)
            assertEquals(discoveredBeforeDelete, rt.host.dirtyEpochs.value.discoveredNodes)

            val contactsBeforeEdits = rt.host.dirtyEpochs.value.contacts
            val discoveredEpochBefore = rt.host.dirtyEpochs.value.discoveredNodes
            contactStore.updateContactLocalFields(idC, ContactLocalFieldsPatch(nickname = FieldPatch.Set("PinnedC")))
            withTimeout(5_000L) { rt.host.dirtyEpochs.first { it.contacts >= contactsBeforeEdits + 1L } }
            val contactsAfterNickname = rt.host.dirtyEpochs.value.contacts
            contactStore.clearUnreadCount(idC)
            withTimeout(5_000L) { rt.host.dirtyEpochs.first { it.contacts >= contactsAfterNickname + 1L } }
            assertEquals(discoveredEpochBefore, rt.host.dirtyEpochs.value.discoveredNodes)

            assertTrue(contactStore.touchContactHeard(radioId, keyC, 1_700_000_500L))
            withTimeout(5_000L) { rt.host.dirtyEpochs.first { it.discoveredNodes >= discoveredEpochBefore + 1L } }
            assertEquals(1, discoveredStore.list(radioId).size)

            val discoveredBeforeClear = rt.host.dirtyEpochs.value.discoveredNodes
            discoveredStore.clear(radioId)
            withTimeout(5_000L) { rt.host.dirtyEpochs.first { it.discoveredNodes >= discoveredBeforeClear + 1L } }
            assertTrue(discoveredStore.list(radioId).isEmpty())
        }
    }
}
