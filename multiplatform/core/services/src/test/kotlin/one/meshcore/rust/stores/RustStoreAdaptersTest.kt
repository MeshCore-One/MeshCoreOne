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
import one.meshcore.chat.ChatConversationID
import one.meshcore.chat.ChatFilter
import one.meshcore.chat.ChatSearchQuery
import one.meshcore.connection.RadioEndpoint
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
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
import one.meshcore.testing.testRoomMessageDto
import one.meshcore.testing.testRoomSessionDto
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
                remoteNodeSessions = listOf(
                    testRoomSessionDto(
                        id = sessionId,
                        radioID = radioId,
                        publicKey = ByteArray(32) { 0x33 },
                        name = "Room",
                    ),
                ),
                roomMessages = rows,
            )

            val roomStore = RustRoomReadStore(rt.hostProvider)
            assertNotNull(roomStore.fetchSessionById(sessionId))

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
            repo.setPreference(TextRulesPreference(rules = listOf(rule)))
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
                remoteNodeSessions = listOf(
                    testRoomSessionDto(id = sessionId, radioID = radioId, publicKey = roomPk, name = "Room"),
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
                        if (event is PushEvent.RemoteSessionRemoved) {
                            removedSessions += event.sessionId.toMc1Uuid()
                        }
                    }
                }

                host.dispatch(FfiSessionAction.RemoveRemoteNodeSession(sessionId.toFfiBytes()))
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
                remoteNodeSessions = listOf(testRoomSessionDto(id = roomId, radioID = radioId, name = "Lobby")),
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
            val roomStore = RustRoomReadStore(rt.hostProvider) { radioId }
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
}
