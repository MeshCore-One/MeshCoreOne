import com.sun.jna.Library
import com.sun.jna.Native
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import uniffi.mc1_app.*
import uniffi.mc1_codecs.*
import uniffi.mc1_ffi.*
import uniffi.mc1_store.*
import uniffi.meshcore.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.Deflater
import kotlin.concurrent.withLock

private interface PosixLib : Library {
    fun open(path: String, oflag: Int): Int
    fun lseek(fd: Int, offset: Long, whence: Int): Long
    fun read(fd: Int, buf: ByteArray, count: Long): Long
    fun close(fd: Int): Int
    companion object {
        val INSTANCE: PosixLib = Native.load("c", PosixLib::class.java)
        const val O_RDONLY = 0
        const val SEEK_SET = 0
    }
}

private class NoopSecretStore : FfiSecretStore {
    override fun loadSecret(publicKey: ByteArray): FfiSecretLoadResult = FfiSecretLoadResult.NotFound
    override fun saveSecret(publicKey: ByteArray, secretUtf8: ByteArray): FfiSecretWriteResult = FfiSecretWriteResult.Ok
    override fun deleteSecret(publicKey: ByteArray): FfiSecretWriteResult = FfiSecretWriteResult.Ok
}

private class RecordingObserver : Mc1EventObserver {
    private val lock = ReentrantLock()
    private val cond = lock.newCondition()
    private val transport = ArrayDeque<TransportDirective>()
    private val events = ArrayDeque<PushEvent>()
    private val dirtyScopes = ArrayDeque<UByte>()

    override fun onEvents(batch: FfiEventBatch) {
        lock.withLock {
            transport.addAll(batch.transportControl)
            events.addAll(batch.events)
            if (batch.dirtyScopesBits != 0u.toUByte()) dirtyScopes.addLast(batch.dirtyScopesBits)
            cond.signalAll()
        }
    }

    fun waitTransport(timeoutMs: Long = 5_000, predicate: (TransportDirective) -> Boolean): TransportDirective? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.withLock {
            while (true) {
                val idx = transport.indexOfFirst(predicate)
                if (idx >= 0) return transport.removeAt(idx)
                val rem = deadline - System.nanoTime()
                if (rem <= 0) return transport.indexOfFirst(predicate).takeIf { it >= 0 }?.let { transport.removeAt(it) }
                cond.awaitNanos(rem)
            }
        }
    }

    fun waitFor(timeoutMs: Long = 5_000, predicate: (PushEvent) -> Boolean): PushEvent? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.withLock {
            while (true) {
                val idx = events.indexOfFirst(predicate)
                if (idx >= 0) return events.removeAt(idx)
                val rem = deadline - System.nanoTime()
                if (rem <= 0) return events.indexOfFirst(predicate).takeIf { it >= 0 }?.let { events.removeAt(it) }
                cond.awaitNanos(rem)
            }
        }
    }

    fun waitDirtyScopes(timeoutMs: Long = 5_000, predicate: (UByte) -> Boolean): UByte? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.withLock {
            while (true) {
                val idx = dirtyScopes.indexOfFirst(predicate)
                if (idx >= 0) return dirtyScopes.removeAt(idx)
                val rem = deadline - System.nanoTime()
                if (rem <= 0) return dirtyScopes.indexOfFirst(predicate).takeIf { it >= 0 }?.let { dirtyScopes.removeAt(it) }
                cond.awaitNanos(rem)
            }
        }
    }

    fun drainAll() = lock.withLock {
        transport.clear()
        events.clear()
        dirtyScopes.clear()
    }
}

private fun putU32Le(v: UInt) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()
private fun putU16Le(v: UShort) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
private fun padBytes(s: String, len: Int) = s.toByteArray(Charsets.UTF_8).copyOf(len)
private fun ByteArray.toBase64(): String = Base64.getEncoder().encodeToString(this)
private fun ByteArray.toUuidString(): String {
    require(size == 16)
    val hex = joinToString("") { "%02X".format(it.toInt() and 0xFF) }
    return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
}

private fun deflateRaw(input: ByteArray): ByteArray {
    val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
    try {
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) out.write(buf, 0, n)
        }
        return out.toByteArray()
    } finally {
        deflater.end()
    }
}

private fun seedRuntimeFromBackup(runtime: Mc1Runtime, dir: File, json: String, cancel: FfiCancelToken) {
    val file = File(dir, "seed-${System.nanoTime()}.mc1backup")
    file.writeBytes(deflateRaw(json.toByteArray(Charsets.UTF_8)))
    val staged = runtime.stageBackupFromPath(file.absolutePath, cancel)
    runtime.commitStagedBackup(staged, 1_700_000_000u, null, cancel)
}

private fun selfInfoFrame(publicKey: ByteArray, name: String): ByteArray =
    byteArrayOf(0x05, 0x01, 20, 22) + publicKey + ByteArray(12) +
        putU32Le(915_000u) + putU32Le(250_000u) + byteArrayOf(10, 5) + name.toByteArray(Charsets.UTF_8)

private fun deviceInfoFrame(maxChannels: Byte): ByteArray =
    byteArrayOf(0x0D, 10, 50, maxChannels) + putU32Le(123_456u) +
        padBytes("2026-01-01", 12) + padBytes("KotlinTestRadio", 40) + padBytes("1.11.0", 20)

private fun channelInfoFrame(index: Byte, name: String, secret: ByteArray): ByteArray =
    byteArrayOf(0x12, index) + padBytes(name, 32) + secret

private val PUB_SECRET = byteArrayOf(
    0x8b.toByte(), 0x33, 0x87.toByte(), 0xe9.toByte(), 0xc5.toByte(), 0xcd.toByte(), 0xea.toByte(), 0x6a,
    0xc9.toByte(), 0xe5.toByte(), 0xed.toByte(), 0xba.toByte(), 0xa1.toByte(), 0x15, 0xcd.toByte(), 0x72,
)

private fun deviceBackupJson(radioId: ByteArray, nodeName: String, knownRegions: List<String> = emptyList()): String {
    val regions = knownRegions.joinToString(",", "[", "]") { "\"$it\"" }
    return """{
        "advertLocationPolicy":0,
        "bandwidth":250000,
        "blePin":123456,
        "buildDate":"2026-01-01",
        "clientRepeat":false,
        "codingRate":5,
        "connectionMethods":[],
        "firmwareVersion":10,
        "firmwareVersionString":"1.11.0",
        "frequency":915000,
        "id":"${ByteArray(16) { 0x01 }.toUuidString()}",
        "isActive":true,
        "knownRegions":$regions,
        "lastConnected":1700000000.0,
        "lastContactSync":0,
        "latitude":0.0,
        "longitude":0.0,
        "manualAddContacts":false,
        "manufacturerName":"MC",
        "maxChannels":8,
        "maxContacts":100,
        "maxTxPower":22,
        "multiAcks":0,
        "nodeName":"$nodeName",
        "pathHashMode":0,
        "publicKey":"${ByteArray(32) { 0xAA.toByte() }.toBase64()}",
        "radioID":"${radioId.toUuidString()}",
        "spreadingFactor":10,
        "telemetryModeBase":0,
        "telemetryModeEnv":0,
        "telemetryModeLoc":0,
        "txPower":20
    }"""
}

private fun contactBackupJson(id: ByteArray, radioId: ByteArray, pk: ByteArray, name: String, avatar: ByteArray? = null): String {
    val avatarField = avatar?.let { "\"avatarImageData\":\"${it.toBase64()}\"," } ?: ""
    return """{
        $avatarField
        "flags":0,
        "id":"${id.toUuidString()}",
        "isBlocked":false,
        "isFavorite":false,
        "isMuted":false,
        "isMyNode":false,
        "isPinned":false,
        "lastAdvertTimestamp":0,
        "lastMessageDate":1700000100.0,
        "lastModified":0,
        "latitude":0.0,
        "longitude":0.0,
        "name":"$name",
        "outPath":"",
        "outPathLength":255,
        "publicKey":"${pk.toBase64()}",
        "radioID":"${radioId.toUuidString()}",
        "typeRawValue":1,
        "unreadCount":1,
        "unreadMentionCount":0
    }"""
}

private fun messageBackupJson(id: ByteArray, radioId: ByteArray, contactId: ByteArray, text: String): String = """{
    "contactID":"${contactId.toUuidString()}",
    "containsSelfMention":false,
    "createdAt":1700000100.0,
    "direction":0,
    "failureSeen":false,
    "heardRepeats":0,
    "id":"${id.toUuidString()}",
    "isRead":false,
    "linkPreviewFetched":false,
    "maxRetryAttempts":0,
    "mentionSeen":false,
    "pathLength":0,
    "radioID":"${radioId.toUuidString()}",
    "regionScopeMatches":[],
    "retryAttempt":0,
    "routeType":0,
    "sendCount":1,
    "senderNodeName":"Alice",
    "sortDate":1700000100.0,
    "status":2,
    "text":"$text",
    "textType":0,
    "timestamp":1700000100,
    "timestampCorrected":false
}"""

private fun sessionBackupJson(id: ByteArray, radioId: ByteArray, pk: ByteArray, name: String, lastMsg: Double): String = """{
    "id":"${id.toUuidString()}",
    "isConnected":false,
    "isPinned":false,
    "lastMessageDate":$lastMsg,
    "lastSyncTimestamp":0,
    "latitude":0.0,
    "longitude":0.0,
    "name":"$name",
    "neighborCount":0,
    "notificationLevel":0,
    "permissionLevel":1,
    "publicKey":"${pk.toBase64()}",
    "radioID":"${radioId.toUuidString()}",
    "role":3,
    "unreadCount":0
}"""

private fun roomMsgBackupJson(
    id: ByteArray, sessionId: ByteArray, prefix: ByteArray, text: String, ts: UInt, createdAt: Double, dedup: String,
): String = """{
    "authorKeyPrefix":"${prefix.toBase64()}",
    "authorName":"Ranger",
    "createdAt":$createdAt,
    "deduplicationKey":"$dedup",
    "failureSeen":false,
    "id":"${id.toUuidString()}",
    "isFromSelf":false,
    "maxRetryAttempts":0,
    "retryAttempt":0,
    "sessionID":"${sessionId.toUuidString()}",
    "statusRawValue":2,
    "text":"$text",
    "timestamp":$ts
}"""

private fun backupEnvelopeJson(
    devices: List<String> = emptyList(),
    contacts: List<String> = emptyList(),
    messages: List<String> = emptyList(),
    sessions: List<String> = emptyList(),
    roomMessages: List<String> = emptyList(),
): String = """{
    "appBuild":"1",
    "appVersion":"1.9.0",
    "blockedChannelSenders":[],
    "channels":[],
    "contacts":[${contacts.joinToString(",")}],
    "devices":[${devices.joinToString(",")}],
    "discoveredNodes":[],
    "exportDate":1700000000.0,
    "manifest":{
        "blockedChannelSenderCount":0,
        "channelCount":0,
        "contactCount":${contacts.size},
        "deviceCount":${devices.size},
        "discoveredNodeCount":0,
        "messageCount":${messages.size},
        "messageRepeatCount":0,
        "nodeStatusSnapshotCount":0,
        "reactionCount":0,
        "remoteNodeSessionCount":${sessions.size},
        "roomMessageCount":${roomMessages.size},
        "savedTracePathCount":0
    },
    "messageRepeats":[],
    "messages":[${messages.joinToString(",")}],
    "nodeStatusSnapshots":[],
    "reactions":[],
    "remoteNodeSessions":[${sessions.joinToString(",")}],
    "roomMessages":[${roomMessages.joinToString(",")}],
    "savedTracePaths":[],
    "version":2
}"""

private fun withTempDirs(prefix: String, block: (File, String, String) -> Unit) {
    val tmp = Files.createTempDirectory(prefix).toFile()
    try {
        block(tmp, File(tmp, "db").absolutePath, File(tmp, "staging").absolutePath)
    } finally {
        tmp.deleteRecursively()
    }
}

private fun connectHandshake(
    runtime: Mc1Runtime, observer: RecordingObserver, transportId: ByteArray, publicKey: ByteArray, nodeName: String,
): Pair<ULong, ByteArray> {
    var mono = 1_000UL
    val unix = 1_700_000_000u
    runtime.transportConnected(
        transportId,
        ConnectionMethodDto.Bluetooth(nodeName, transportId),
        null,
        mono, unix,
    )
    var readyGen: ULong? = null
    var readyRadio: ByteArray? = null
    var syncDone = false
    var clockDone = false
    while (!(readyGen != null && syncDone && clockDone)) {
        val send = observer.waitTransport(timeoutMs = 50) { it is TransportDirective.SendFrame } as? TransportDirective.SendFrame
        if (send != null) {
            mono += 10UL
            runtime.writeCompleted(send.generation, send.writeId, WriteOutcome.ACKED, EngineClock(mono, unix))
            val cmd = send.bytes.firstOrNull()?.toInt()?.and(0xFF) ?: continue
            val replies = when (cmd) {
                0x01 -> listOf(selfInfoFrame(publicKey, nodeName))
                0x16 -> listOf(deviceInfoFrame(4))
                0x05 -> { clockDone = true; listOf(byteArrayOf(0x09) + putU32Le(unix)) }
                0x3B -> listOf(byteArrayOf(0x19, 0x00, 0x00))
                0x17 -> listOf(byteArrayOf(0x0F))
                0x04 -> listOf(byteArrayOf(0x02, 0, 0, 0, 0), byteArrayOf(0x04) + putU32Le(unix))
                0x1F -> {
                    val idx = send.bytes.getOrElse(1) { 0 }
                    listOf(if (idx == 0.toByte()) channelInfoFrame(0, "Public", PUB_SECRET) else channelInfoFrame(idx, "", ByteArray(16)))
                }
                0x0A -> listOf(byteArrayOf(0x0A))
                else -> listOf(byteArrayOf(0x00))
            }
            replies.forEach { reply ->
                mono += 10UL
                runtime.inboundFrame(send.generation, reply, EngineClock(mono, unix))
            }
            continue
        }
        val ev = observer.waitFor(timeoutMs = 50) { e ->
            e is PushEvent.SyncCompleted ||
                (e is PushEvent.ConnectionStateChanged && e.v1 is EngineConnectionState.Ready)
        } ?: continue
        when (ev) {
            is PushEvent.ConnectionStateChanged -> {
                val ready = ev.v1 as? EngineConnectionState.Ready
                if (ready != null) {
                    readyGen = ready.generation
                    readyRadio = ready.radioId
                }
            }
            is PushEvent.SyncCompleted -> syncDone = true
            else -> {}
        }
    }
    return Pair(readyGen!!, readyRadio!!)
}

class Mc1FfiContractTest {
    @Test
    fun backupQueriesSearchMutationsBorrowedFdLockAndRadioSmoke() {
        initLogging()
        withTempDirs("mc1-ffi-kotlin-") { tmp, dbDir, stagingDir ->
            val cancel = FfiCancelToken()
            val (radioId, contactId, roomId, msgId) = listOf(0x11, 0x22, 0x33, 0x44).map { b -> ByteArray(16) { b.toByte() } }
            val observer = RecordingObserver()
            val runtime = Mc1Runtime.open(dbDir, stagingDir, observer, NoopSecretStore())
            try {
                val roomMsg = roomMsgBackupJson(
                    ByteArray(16) { 0x55 }, roomId, byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()),
                    "Room beacon copy", 1_700_000_200u, 1_700_000_200.0, "kotlin-rm-1",
                )
                seedRuntimeFromBackup(
                    runtime,
                    tmp,
                    backupEnvelopeJson(
                        devices = listOf(deviceBackupJson(radioId, "KotlinNode", listOf("#west"))),
                        contacts = listOf(contactBackupJson(contactId, radioId, ByteArray(32) { 0x22 }, "Alice", ByteArray(128) { 0xAB.toByte() })),
                        messages = listOf(messageBackupJson(msgId, radioId, contactId, "Kotlin contract beacon")),
                        sessions = listOf(sessionBackupJson(roomId, radioId, ByteArray(32) { 0x33 }, "OpsRoom", 1_700_000_200.0)),
                        roomMessages = listOf(roomMsg),
                    ),
                    cancel,
                )
                observer.drainAll()
                val contacts = runtime.fetchContacts(radioId, FfiContactListFilter.ALL)
                assertEquals(1, contacts.size)
                assertTrue(contacts[0].hasAvatar)
                assertTrue(runtime.fetchWatchlistFailures(radioId).isEmpty())
                val prepared = runtime.prepareChannelMessage(radioId, "hello channel", false)
                assertEquals("hello channel", prepared.canonicalText)
                assertTrue(prepared.forceGroupText)
                assertThrows(FfiException.ChannelDataUnsupported::class.java) {
                    runtime.prepareChannelMessage(radioId, "im4:AB", false)
                }
                assertEquals(128, runtime.fetchContactAvatars(listOf(contacts[0].publicKey)).single().imageData.size)
                val dmKey = FfiConversationKey.Direct(radioId, contactId)
                assertEquals(1, runtime.fetchMessageWindow(dmKey, null, 50u).messages.size)
                assertEquals(1, runtime.fetchRoomMessages(radioId, roomId, null, null).size)
                assertEquals(
                    2,
                    runtime.searchGlobalMessages(
                        radioId,
                        "beacon",
                        FfiGlobalSearchScope(includeDirect = true, includeChannels = true, includeRooms = true),
                        false,
                        50u,
                        cancel,
                    ).size,
                )

                runtime.applyPureStoreMutation(
                    PureStoreMutation.SetConversationReadState(SearchConversationKind.DIRECT, contactId, true),
                )
                assertNotNull(observer.waitDirtyScopes { (it.toInt() and 0x02) != 0 })
                assertEquals(0u, runtime.countRecentlyBlockedMessages())
                assertEquals(2, parseRegionTree("* F\n on^ F\n").size)
                assertEquals(ParsedDefaultScope.Cleared, parseDefaultScopeReply("default scope is <null>"))
                assertEquals(119u, remoteNodeSettingsLimits().ownerInfoMaxLength)
                assertTrue(validateRemoteBehaviorFields(59, null, null).advertIntervalInvalid)
                assertTrue(validateRemoteIdentityFields("a".repeat(32), null, null).nameTooLong)
                assertEquals(WiFiCredentialsError.EMPTY_SSID, validateWifiCredentials("", ""))

                val backupFile = File(tmp, "kotlin.mc1backup")
                assertEquals(1UL, runtime.exportBackupToPath(backupFile.absolutePath, 1_700_000_400.0, "1.9.0", "190", null, cancel).manifest.deviceCount)

                val expectedFirstByte = backupFile.readBytes()[0]
                val rawFd = PosixLib.INSTANCE.open(backupFile.absolutePath, PosixLib.O_RDONLY)
                assertTrue(rawFd >= 0)
                try {
                    assertEquals(8L, PosixLib.INSTANCE.lseek(rawFd, 8L, PosixLib.SEEK_SET))
                    val staged = runtime.stageBackupFromBorrowedFd(rawFd, cancel)
                    assertEquals(1UL, staged.manifest().manifest.deviceCount)
                    staged.cancel()
                    assertEquals(8L, PosixLib.INSTANCE.lseek(rawFd, 0L, 1))
                    assertEquals(0L, PosixLib.INSTANCE.lseek(rawFd, 0L, PosixLib.SEEK_SET))
                    val probe = ByteArray(1)
                    assertEquals(1L, PosixLib.INSTANCE.read(rawFd, probe, 1L))
                    assertEquals(expectedFirstByte, probe[0])
                } finally {
                    assertEquals(0, PosixLib.INSTANCE.close(rawFd))
                }
                val commitStaged = runtime.stageBackupFromPath(backupFile.absolutePath, cancel)
                val commitResult = runtime.commitStagedBackup(commitStaged, 1_700_000_450u, null, cancel)
                assertEquals(1, commitResult.restoredDevices.size)
                assertArrayEquals(radioId, commitResult.restoredDevices[0].radioId)
                assertEquals("KotlinNode", commitResult.restoredDevices[0].nodeName)

                assertEquals(0L, runtime.prepareForBackground(500u, 600UL, 1_700_000_500u).busy)
                runtime.handleDeviceLocked(700UL, 1_700_000_600u)
                assertThrows(FfiException.DeviceLocked::class.java) {
                    runBlocking {
                        runtime.readRadioWifiCredentials(EngineClock(710UL, 1_700_000_601u))
                    }
                }
                runtime.notifyProtectedDataAvailable()

                val keyCancel = FfiCancelToken().also { it.cancel() }
                assertThrows(FfiException.Cancelled::class.java) {
                    generateVanityKeypair(ByteArray(32) { 0x42 }, "CAFE", keyCancel)
                }

                val (gen, liveRadioId) = connectHandshake(runtime, observer, ByteArray(16) { 0x09 }, ByteArray(32) { 0xCC.toByte() }, "LiveKotlinRadio")
                observer.drainAll()

                runBlocking {
                    val battDeferred = async(Dispatchers.Default) {
                        runtime.getBattery(EngineClock(5_000UL, 1_700_001_000u))
                    }
                    val sendEv = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    runtime.writeCompleted(gen, sendEv.writeId, WriteOutcome.ACKED, EngineClock(5_011UL, 1_700_001_000u))
                    runtime.inboundFrame(gen, byteArrayOf(0x0C) + putU16Le(4_050u), EngineClock(5_015UL, 1_700_001_000u))
                    val info = battDeferred.await()
                    assertEquals(4_050u.toUShort(), info.levelMv)
                }

                val badBackup = File(tmp, "invalid.mc1backup").apply { writeBytes("not-zlib".toByteArray(Charsets.UTF_8)) }
                assertThrows(FfiException.BackupInvalidFile::class.java) { runtime.stageBackupFromPath(badBackup.absolutePath, cancel) }
                val connectedStaged = runtime.stageBackupFromPath(backupFile.absolutePath, cancel)
                try {
                    assertThrows(FfiException.RadioConnected::class.java) {
                        runtime.commitStagedBackup(connectedStaged, 1_700_001_100u, null, cancel)
                    }
                } finally {
                    connectedStaged.cancel()
                }

                assertNull(runtime.removeBluetoothMethod(ByteArray(16) { 0xAA.toByte() }))

                val pref = TextRulesPreference(
                    mapOf(TextRulesKind.DIRECT_MESSAGE to TextRulesSelection.All),
                    listOf(TextRule(ByteArray(16) { 0x51 }, "spam", TextRuleLookIn.MESSAGE, TextRuleMatchKind.CONTAINS)),
                )
                runtime.dispatchSessionAction(FfiSessionAction.SetTextRulesPreference(pref), EngineClock(5_020UL, 1_700_001_010u))
                runtime.dispatchSessionAction(FfiSessionAction.SetTextRulesPreference(null), EngineClock(5_025UL, 1_700_001_010u))
                runtime.inboundFrame(
                    gen,
                    byteArrayOf(0x88.toByte(), 20, (-70).toByte(), 0x11, 0x00) + ByteArray(32) { 0x15 },
                    EngineClock(5_030UL, 1_700_001_011u),
                )
                runtime.prepareForBackground(500u, 5_035UL, 1_700_001_011u)
                val rxRows = runtime.fetchRxLogEntries(liveRadioId, 5u, 0u)
                assertEquals(1, rxRows.size)
                assertTrue(rxRows.all { it.decodedText == null && it.datagramDataType == null && it.datagramData == null })
                assertEquals(1u.toUByte(), rxRows[0].summary.pathHashSize)
                assertEquals(0u.toUByte(), rxRows[0].summary.hopCount)

                runtime.dispatchSessionAction(
                    FfiSessionAction.SetDmSendBudget(3u, 2u),
                    EngineClock(5_038UL, 1_700_001_012u),
                )
                assertEquals(4, encodeOutboundFrame(byteArrayOf(0x01)).size)
                assertThrows(FfiException.InvalidArgument::class.java) {
                    encodeOutboundFrame(ByteArray(0))
                }
                assertThrows(FfiException.InvalidState::class.java) {
                    runtime.dispatchSessionAction(
                        FfiSessionAction.StageDirectMessageRetry(
                            ByteArray(16) { 0xD1.toByte() }, ByteArray(16) { 0xD2.toByte() }, true, false, null,
                        ),
                        EngineClock(5_040UL, 1_700_001_012u),
                    )
                }
                runtime.clearDiagnosticsLogRing()
            } finally {
                runtime.shutdown()
                assertThrows(FfiException.Closed::class.java) { runtime.fetchDevices() }
                runtime.close()
            }
        }
    }

    @Test
    fun roomHistoryFetchOrderingContracts() {
        initLogging()
        withTempDirs("mc1-ffi-kotlin-order-") { tmp, dbDir, stagingDir ->
            val cancel = FfiCancelToken()
            val radioId = ByteArray(16) { 0x12 }
            val roomId = ByteArray(16) { 0x34 }
            val rows = listOf(
                Triple(0x51.toByte(), 1_700_000_100u to 10.0, "m1"),
                Triple(0x52.toByte(), 1_700_000_200u to 20.0, "m2"),
                Triple(0x53.toByte(), 1_700_000_200u to 30.0, "m3"),
                Triple(0x54.toByte(), 1_700_000_300u to 40.0, "m4"),
            ).map { (b, timing, label) ->
                roomMsgBackupJson(ByteArray(16) { b }, roomId, byteArrayOf(1, 2, 3, 4), label, timing.first, timing.second, "ord-$label")
            }

            val runtime = Mc1Runtime.open(dbDir, stagingDir, RecordingObserver(), NoopSecretStore())
            try {
                seedRuntimeFromBackup(
                    runtime,
                    tmp,
                    backupEnvelopeJson(
                        devices = listOf(deviceBackupJson(radioId, "KotlinOrderNode")),
                        sessions = listOf(sessionBackupJson(roomId, radioId, ByteArray(32) { 0x44 }, "OrderRoom", 1_700_000_300.0)),
                        roomMessages = rows,
                    ),
                    cancel,
                )
                assertEquals(listOf("m1", "m2", "m3", "m4"), runtime.fetchRoomMessages(radioId, roomId, null, null).map { it.text })
                assertEquals(listOf("m4", "m3", "m2"), runtime.fetchRoomMessagesNewest(radioId, roomId, 3u).map { it.text })
                val beforeCursor = MessagePageCursor(40.0, 1_700_000_300u, 40.0, ByteArray(16) { 0x54 })
                assertEquals(listOf("m3", "m2"), runtime.fetchRoomMessagesBefore(radioId, roomId, beforeCursor, 2u).map { it.text })
            } finally {
                runtime.shutdown()
                runtime.close()
            }
        }
    }

    @Test
    fun radioPresetCatalogExportsCanonicalPresets() {
        val catalog = radioPresetCatalog()
        assertEquals(30, catalog.presets.size)
        assertEquals(3, catalog.repeatPresets.size)
        assertEquals(36, catalog.countries.size)
        assertEquals(51, catalog.countries.firstOrNull { it.id == "US" }?.subdivisions?.size)
        assertEquals("US-CA", matchSubdivision("US", "california"))
        assertEquals("CA-PE", matchSubdivision("CA", "pei"))
        assertNull(matchSubdivision("US", "zz"))
        assertEquals("los angeles", matchCounty("US", "US-CA", "los angeles"))
        assertNull(matchCounty("US", "US-CA", "sacramento"))
        assertTrue(catalog.presets.any { it.id == "us-ca" && it.frequencyKhz == 910_525u })
        assertTrue(catalog.repeatPresets.any { it.id == "repeat-918" && it.frequencyKhz == 918_000u })
        assertTrue(catalog.limits.frequencyMinKhz < catalog.limits.frequencyMaxKhz)
        validateRadioParams(910_525u, 62_500u, 7u, 5u, 20, 22)
        assertThrows(FfiException.Op::class.java) {
            validateRadioParams(100u, 62_500u, 7u, 5u, 20, 22)
        }
    }

    @Test
    fun meshSeqSynthPlanAndStreamRenderPackedPcmAndHonorCancel() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val cancelled = FfiCancelToken()
        cancelled.cancel()
        assertNull(prepareMeshSeqPlan(ringtone, cancelled))
        assertNull(prepareMeshSeqPlan("not a sequence", null))

        val plan = prepareMeshSeqPlan(ringtone, null)
        assertNotNull(plan)
        try {
            assertTrue(plan!!.isPlayable())
            assertTrue(plan.passDurationSeconds() > 0.0)
            val stream = plan.createStream(44_100.0, false, 0.0, null)
            try {
                assertFalse(stream.isFinished())
                val firstChunk = stream.renderChunkF32Le(1_024u)
                assertNotNull(firstChunk)
                assertEquals(1_024 * 4, firstChunk!!.size)
                val buf = ByteBuffer.wrap(firstChunk).order(ByteOrder.LITTLE_ENDIAN)
                var peak = 0f
                repeat(1_024) {
                    val sample = buf.float
                    assertTrue(sample.isFinite())
                    peak = maxOf(peak, kotlin.math.abs(sample))
                }
                assertTrue(peak > 1e-4f)
                assertTrue(peak <= 0.9201f)
                var guard = 0
                while (!stream.isFinished() && guard < 200) {
                    stream.renderChunkF32Le(44_100u)
                    guard += 1
                }
                assertTrue(stream.isFinished())
                assertNull(stream.renderChunkF32Le(1_024u))
            } finally {
                stream.close()
            }

            val loopingStream = plan.createStream(44_100.0, true, 0.0, null)
            try {
                val passFrames = kotlin.math.round(plan.passDurationSeconds() * 44_100.0).toInt()
                var rendered = 0
                while (rendered < passFrames + 1_024) {
                    val chunk = loopingStream.renderChunkF32Le(4_096u)
                    assertNotNull(chunk)
                    rendered += chunk!!.size / 4
                }
                assertFalse(loopingStream.isFinished())
                loopingStream.setLooping(false)
                var loopGuard = 0
                while (!loopingStream.isFinished() && loopGuard < 200) {
                    loopingStream.renderChunkF32Le(44_100u)
                    loopGuard += 1
                }
                assertTrue(loopingStream.isFinished())
                assertNull(loopingStream.renderChunkF32Le(1_024u))
            } finally {
                loopingStream.close()
            }
        } finally {
            plan?.close()
        }
    }

    @Test
    fun meshSeqProseInspectDisplaySummaryAndChannelDraftExports() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        assertEquals("plain text", proseExcludingMeshSeq("plain text"))
        assertEquals("", proseExcludingMeshSeq(ringtone))
        assertEquals("listen now", proseExcludingMeshSeq("listen $ringtone now"))
        assertEquals(
            "listen ♪ Music sequence",
            fastMeshSeqDisplaySummary("listen $ringtone", "Music sequence"),
        )
        assertNull(fastMeshSeqDisplaySummary("plain text", "Music sequence"))

        val inspected = inspectMeshSeqPasted("\uFEFF$ringtone\u200B", 240u)
        assertTrue(inspected is MeshSeqPastedBody.Valid)
        val valid = inspected as MeshSeqPastedBody.Valid
        assertEquals(ringtone, valid.canonicalText)
        assertTrue(valid.rawPayload.isNotEmpty())
        assertNull(inspectMeshSeqPasted("sq1:AAAA", 240u))

        val giant = "sq1:" + encodeBase91(ByteArray(300) { 0x11 })
        val oversized = inspectMeshSeqPasted(giant, 240u)
        assertTrue(oversized is MeshSeqPastedBody.Oversized)
        assertTrue((oversized as MeshSeqPastedBody.Oversized).cleanedBodyBytes > 240u)

        val datagram = meshSeqEvaluateChannelDraft(ringtone, 5u, true, null)
        assertTrue(datagram is MeshSeqChannelDraft.Datagram)
        val dg = datagram as MeshSeqChannelDraft.Datagram
        assertTrue(dg.summary.isPlayable)
        assertEquals(165u, dg.maxBytes)
        assertTrue(dg.byteCount <= dg.maxBytes)

        val groupText = meshSeqEvaluateChannelDraft(ringtone, 5u, false, null)
        assertTrue(groupText is MeshSeqChannelDraft.GroupText)
        val gt = groupText as MeshSeqChannelDraft.GroupText
        assertEquals(132u, gt.maxBytes)
        assertEquals(ringtone.encodeToByteArray().size.toUInt(), gt.byteCount)

        val oversizedDraft = meshSeqEvaluateChannelDraft(giant, 5u, true, null)
        assertTrue(oversizedDraft is MeshSeqChannelDraft.Oversized)
        val ov = oversizedDraft as MeshSeqChannelDraft.Oversized
        assertEquals(165u, ov.maxBytes)
        assertTrue(ov.byteCount > ov.maxBytes)

        assertNull(meshSeqEvaluateChannelDraft("plain text", 5u, true, null))
    }

    @Test
    fun mcoImagePalettesEncodeRasterAndChannelDraftExports() {
        val palettes = mcoImagePalettes()
        assertEquals(listOf(6, 12, 24, 48, 96, 192, 48, 96, 24), palettes.fixedRgb24.map { it.size })
        assertEquals(1_536, palettes.global512Rgb24.size)
        val profile2 = palettes.fixedRgb24[2]
        assertEquals(0xFF, profile2[0].toInt() and 0xFF)
        assertEquals(0xFF, profile2[1].toInt() and 0xFF)
        assertEquals(0xFF, profile2[2].toInt() and 0xFF)
        assertEquals(0xFE, profile2[9].toInt() and 0xFF)
        assertEquals(0x24, profile2[10].toInt() and 0xFF)
        assertEquals(0x00, profile2[11].toInt() and 0xFF)
        assertEquals(0xFE, palettes.global512Rgb24[91 * 3].toInt() and 0xFF)
        assertEquals(0x24, palettes.global512Rgb24[91 * 3 + 1].toInt() and 0xFF)
        assertEquals(0x00, palettes.global512Rgb24[91 * 3 + 2].toInt() and 0xFF)

        val pixelsLe = ByteArray(16 * 16 * 2)
        pixelsLe[0] = 2
        pixelsLe[34] = 3
        val raster = McoImageRaster(
            width = 16u,
            height = 16u,
            profile = 2u,
            pixelsLe = pixelsLe,
            transparentColor = null,
        )

        val direct = mcoImageEncodeRaster(raster, McoRasterTransport.DIRECT, 5u, 42u)
        assertTrue(direct.text.startsWith("im3:"))
        assertTrue(isMcoImageText(direct.text))
        assertEquals(direct.text.encodeToByteArray().size.toUInt(), direct.wireByteCount)
        val decodedDirect = mcoImageDecodeText(direct.text)
        assertTrue(decodedDirect is McoImageContent.Raster)
        assertArrayEquals(pixelsLe, (decodedDirect as McoImageContent.Raster).image.pixelsLe)

        val channelText = mcoImageEncodeRaster(raster, McoRasterTransport.CHANNEL_TEXT, 5u, 42u)
        assertEquals(direct.text, channelText.text)
        assertEquals((5 + 2 + channelText.text.encodeToByteArray().size).toUInt(), channelText.wireByteCount)

        val channelData = mcoImageEncodeRaster(raster, McoRasterTransport.CHANNEL_DATA, 5u, 42u)
        assertTrue(channelData.text.startsWith("im4:"))
        val dataField = mcoImageDataField(channelData.text, "Alice")
        assertNotNull(dataField)
        assertEquals(dataField!!.size.toUInt(), channelData.wireByteCount)
        val decodedDoc = mcoImageDecodeText(channelData.text)
        assertTrue(decodedDoc is McoImageContent.Document)
        val doc = (decodedDoc as McoImageContent.Document).document
        assertEquals(16u.toUShort(), doc.width)
        assertEquals(16u.toUShort(), doc.height)
        assertEquals(2u.toUByte(), doc.profile)
        assertEquals(1, doc.ops.size)

        val refreshed = mcoImageRefreshNonce(channelData.text, 42u)
        assertNotEquals(channelData.text, refreshed)
        assertTrue(mcoImageDecodeText(refreshed) is McoImageContent.Document)

        val invalidRaster = McoImageRaster(0u, 1u, 0u, ByteArray(0), null)
        assertThrows(McoImageException.Damaged::class.java) {
            mcoImageEncodeRaster(invalidRaster, McoRasterTransport.DIRECT, 5u, 0u)
        }

        val datagramDraft = mcoImageEvaluateChannelDraft(channelData.text, 5u, true)
        assertTrue(datagramDraft is McoImageChannelDraft.Datagram)
        val dg = datagramDraft as McoImageChannelDraft.Datagram
        assertEquals(165u, dg.maxBytes)
        assertEquals(channelData.wireByteCount, dg.byteCount)

        val groupTextDraft = mcoImageEvaluateChannelDraft(direct.text, 5u, false)
        assertTrue(groupTextDraft is McoImageChannelDraft.GroupText)
        val gt = groupTextDraft as McoImageChannelDraft.GroupText
        assertEquals(132u, gt.maxBytes)
        assertEquals(direct.text.encodeToByteArray().size.toUInt(), gt.byteCount)

        val requiresFw = mcoImageEvaluateChannelDraft(channelData.text, 5u, false)
        assertTrue(requiresFw is McoImageChannelDraft.RequiresChannelDataFirmware)
        assertNotNull((requiresFw as McoImageChannelDraft.RequiresChannelDataFirmware).content)

        assertNull(mcoImageEvaluateChannelDraft("plain text", 5u, true))
    }

    @Test
    fun unifiedMeshCoreUrlParserAndCliPassthroughAndSetFilter() {
        val secretHex = "00112233445566778899AABBCCDDEEFF"
        val keyHex = "A1432C142E1615EAB6414856F58C90CD61E7C5901650142E5EFE4D2F1332654D"

        val mismatched = parseMeshcoreUrl(
            "meshcore://channel/add?name=%23test&secret=$secretHex&region_scope=west",
        )
        assertTrue(mismatched is ParsedMeshCoreUrl.Channel)
        val chMismatch = mismatched as ParsedMeshCoreUrl.Channel
        assertEquals("#test", chMismatch.name)
        assertEquals(16, chMismatch.secret.size)
        assertEquals("west", chMismatch.regionScope)
        assertTrue(chMismatch.hasHashtagSecretMismatch)

        val derived = parseMeshcoreUrl("meshcore://channel/add?name=%23Test")
        assertTrue(derived is ParsedMeshCoreUrl.Channel)
        val chDerived = derived as ParsedMeshCoreUrl.Channel
        assertEquals("#test", chDerived.name)
        assertEquals(16, chDerived.secret.size)
        assertNull(chDerived.regionScope)
        assertFalse(chDerived.hasHashtagSecretMismatch)

        val contact = parseMeshcoreUrl("meshcore://contact/add?name=Relay&public_key=$keyHex&type=2")
        assertTrue(contact is ParsedMeshCoreUrl.Contact)
        val c = contact as ParsedMeshCoreUrl.Contact
        assertEquals("Relay", c.name)
        assertEquals(32, c.publicKey.size)
        assertEquals(2u.toUByte(), c.contactType)

        val map = parseMeshcoreUrl("meshcore://map?lat=37.334900&lon=-122.009020")
        assertTrue(map is ParsedMeshCoreUrl.Map)
        val m = map as ParsedMeshCoreUrl.Map
        assertEquals(37.3349, m.latitude, 1e-6)
        assertEquals(-122.00902, m.longitude, 1e-6)

        val send = parseMeshcoreUrl(
            "meshcore://send?kind=contact&id=a0000000-0000-0000-0000-000000000001&text=hi+there",
        )
        assertTrue(send is ParsedMeshCoreUrl.SendMessage)
        val s = send as ParsedMeshCoreUrl.SendMessage
        assertEquals(ParsedSendMessageKind.CONTACT, s.kind)
        assertEquals("A0000000-0000-0000-0000-000000000001", s.targetId)
        assertEquals("hi+there", s.text)
        assertNull(s.targetLabel)

        val advert = parseMeshcoreUrl("meshcore://advert?reach=flood")
        assertEquals(ParsedMeshCoreUrl.SendAdvert(flood = true), advert)
        assertNull(parseMeshcoreUrl("meshcore://unknown?foo=bar"))

        assertTrue(cliShouldSendRadioCli("gps", false))
        assertTrue(cliShouldSendRadioCli("gps fix", false))
        assertFalse(cliShouldSendRadioCli("blarg", false))
        assertTrue(cliShouldSendRadioCli("blarg", true))

        val remoteSet = cliCompletions(
            input = "set ",
            target = CliCompletionTarget.REMOTE_REPEATER,
            includeSessionCommands = true,
            radioCliEnabled = false,
            nodeNames = emptyList(),
            customVarKeys = emptyList(),
        )
        assertTrue(remoteSet.contains("name"))
        assertFalse(remoteSet.contains("public.key"))
        assertFalse(remoteSet.contains("bootloader.ver"))
        assertFalse(remoteSet.contains("pwrmgt.bootmv"))
    }

    @Test
    fun typedRfProfileAnalysisSamplesAndGreatCircleBatchSampling() {
        val flat = (0..20).map { idx ->
            RfElevationPoint(distanceFromAMeters = idx * 300.0, elevationMeters = 0.0)
        }
        val clear = rfAnalyzeProfile(
            samples = flat,
            startHeightM = 50.0,
            endHeightM = 50.0,
            frequencyMhz = 910.0,
            refractionK = 1.0,
            useFirstSampleAsOrigin = false,
        )
        assertEquals(RfClearanceStatus.CLEAR, clear.clearanceStatus)
        assertEquals(6000.0, clear.distanceMeters)
        assertTrue(clear.obstructionPoints.isEmpty())
        assertTrue(clear.peakObstructionPerRegion.isEmpty())

        val multiRidge = (0..40).map { idx ->
            val elev = when (idx) {
                7 -> 60.0
                8 -> 95.0
                9 -> 65.0
                20 -> 70.0
                21 -> 120.0
                22 -> 65.0
                32 -> 60.0
                33 -> 85.0
                else -> 0.0
            }
            RfElevationPoint(distanceFromAMeters = idx * 250.0, elevationMeters = elev)
        }
        val blocked = rfAnalyzeProfile(
            samples = multiRidge,
            startHeightM = 40.0,
            endHeightM = 40.0,
            frequencyMhz = 906.0,
            refractionK = 1.33,
            useFirstSampleAsOrigin = false,
        )
        assertEquals(RfClearanceStatus.BLOCKED, blocked.clearanceStatus)
        assertTrue(blocked.obstructionPoints.isNotEmpty())
        assertEquals(
            listOf(2000.0, 5250.0, 8250.0),
            blocked.peakObstructionPerRegion.map { it.distanceFromAMeters },
        )

        val segment = listOf(
            RfElevationPoint(5000.0, 100.0),
            RfElevationPoint(7500.0, 120.0),
            RfElevationPoint(10000.0, 140.0),
        )
        val quads = rfBuildProfileSamples(
            samples = segment,
            startHeightM = 10.0,
            endHeightM = 20.0,
            frequencyMhz = 906.0,
            refractionK = 1.33,
        )
        assertEquals(3, quads.size)
        assertEquals(5000.0, quads[0].x)
        assertEquals(110.0, quads[0].yLos)
        assertEquals(0.0, quads[0].fresnelRadius)
        assertEquals(7500.0, quads[1].x)
        assertEquals(135.0, quads[1].yLos)
        assertTrue(quads[1].fresnelRadius > 0.0)
        assertEquals(10000.0, quads[2].x)
        assertEquals(160.0, quads[2].yLos)
        assertEquals(0.0, quads[2].fresnelRadius)
        assertTrue(rfBuildProfileSamples(emptyList(), 10.0, 10.0, 906.0, 1.33).isEmpty())

        val totalDistance = rfDistanceMeters(37.7749, -122.4194, 37.8049, -122.3894)
        assertTrue(rfSampleGreatCircle(37.7749, -122.4194, 37.8049, -122.3894, 0u).isEmpty())
        assertTrue(rfSampleGreatCircle(0.0, 0.0, 0.0, 180.0, 10u).isEmpty())

        val one = rfSampleGreatCircle(37.7749, -122.4194, 37.8049, -122.3894, 1u)
        assertEquals(1, one.size)
        assertEquals(37.7749, one[0].latitude)
        assertEquals(0.0, one[0].distanceMeters)

        val batch = rfSampleGreatCircle(37.7749, -122.4194, 37.8049, -122.3894, 25u)
        assertEquals(25, batch.size)
        assertEquals(37.7749, batch.first().latitude)
        assertEquals(0.0, batch.first().distanceMeters)
        assertEquals(37.8049, batch.last().latitude)
        assertEquals(totalDistance, batch.last().distanceMeters)
        val mid = rfInterpolateCoordinate(37.7749, -122.4194, 37.8049, -122.3894, 0.5)
        assertNotNull(mid)
        assertEquals(mid!!.latitude, batch[12].latitude)
        assertEquals(mid.longitude, batch[12].longitude)
    }
}
