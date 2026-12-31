import com.sun.jna.Library
import com.sun.jna.Native
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import one.meshcore.rustffi.BleMacBytes
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import uniffi.mc1_app.*
import uniffi.mc1_codecs.*
import uniffi.mc1_ffi.*
import uniffi.mc1_store.*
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
    override fun loadSecret(scope: SecretScope, publicKey: PublicKey): FfiSecretLoadResult = FfiSecretLoadResult.NotFound
    override fun saveSecret(scope: SecretScope, publicKey: PublicKey, secretUtf8: ByteArray): FfiSecretWriteResult = FfiSecretWriteResult.Ok
    override fun deleteSecret(scope: SecretScope, publicKey: PublicKey): FfiSecretWriteResult = FfiSecretWriteResult.Ok
}

private class ScopedSecretStore : FfiSecretStore {
    private val lock = ReentrantLock()
    private val entries = mutableMapOf<Pair<SecretScope, String>, ByteArray>()

    override fun loadSecret(scope: SecretScope, publicKey: PublicKey): FfiSecretLoadResult = lock.withLock {
        entries[scope to publicKey.toHexString()]?.let { FfiSecretLoadResult.Found(it.copyOf()) }
            ?: FfiSecretLoadResult.NotFound
    }

    override fun saveSecret(scope: SecretScope, publicKey: PublicKey, secretUtf8: ByteArray): FfiSecretWriteResult = lock.withLock {
        entries[scope to publicKey.toHexString()] = secretUtf8.copyOf()
        FfiSecretWriteResult.Ok
    }

    override fun deleteSecret(scope: SecretScope, publicKey: PublicKey): FfiSecretWriteResult = lock.withLock {
        entries.remove(scope to publicKey.toHexString())
        FfiSecretWriteResult.Ok
    }

    fun getString(scope: SecretScope, publicKey: PublicKey): String? = lock.withLock {
        entries[scope to publicKey.toHexString()]?.toString(Charsets.UTF_8)
    }
}

private class RecordingObserver : Mc1EventObserver {
    private val lock = ReentrantLock()
    private val cond = lock.newCondition()
    private val transport = ArrayDeque<TransportDirective>()
    private val events = ArrayDeque<PushEvent>()
    private val rxPulses = ArrayDeque<FfiRxPacketPulse>()
    private val rxLogEntries = ArrayDeque<RxLogEntryDto>()
    private val dirtyScopes = ArrayDeque<UByte>()
    private val batches = ArrayDeque<FfiEventBatch>()

    override fun onEvents(batch: FfiEventBatch) {
        lock.withLock {
            transport.addAll(batch.transportControl)
            events.addAll(batch.events)
            rxPulses.addAll(batch.rxPulses)
            rxLogEntries.addAll(batch.rxLogEntries)
            val unionDirty = batch.scopedInvalidations.fold(batch.droppedDirtyScopesBits.toInt()) { acc, s ->
                acc or s.dirtyScopesBits.toInt()
            }.toUByte()
            if (unionDirty != 0u.toUByte()) dirtyScopes.addLast(unionDirty)
            batches.addLast(batch)
            cond.signalAll()
        }
    }

    fun waitBatch(timeoutMs: Long = 5_000, predicate: (FfiEventBatch) -> Boolean): FfiEventBatch? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.withLock {
            while (true) {
                val idx = batches.indexOfFirst(predicate)
                if (idx >= 0) return batches.removeAt(idx)
                val rem = deadline - System.nanoTime()
                if (rem <= 0) return batches.indexOfFirst(predicate).takeIf { it >= 0 }?.let { batches.removeAt(it) }
                cond.awaitNanos(rem)
            }
        }
    }

    fun waitRxPulse(timeoutMs: Long = 5_000): FfiRxPacketPulse? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.withLock {
            while (true) {
                if (rxPulses.isNotEmpty()) return rxPulses.removeFirst()
                val rem = deadline - System.nanoTime()
                if (rem <= 0) return rxPulses.removeFirstOrNull()
                cond.awaitNanos(rem)
            }
        }
    }

    fun waitRxLogEntry(timeoutMs: Long = 5_000): RxLogEntryDto? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        lock.withLock {
            while (true) {
                if (rxLogEntries.isNotEmpty()) return rxLogEntries.removeFirst()
                val rem = deadline - System.nanoTime()
                if (rem <= 0) return rxLogEntries.removeFirstOrNull()
                cond.awaitNanos(rem)
            }
        }
    }

    fun snapshotRxLogEntriesCount(): Int = lock.withLock { rxLogEntries.size }

    fun snapshotDirtyScopes(): List<UByte> = lock.withLock { dirtyScopes.toList() }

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
        rxPulses.clear()
        rxLogEntries.clear()
        dirtyScopes.clear()
        batches.clear()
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

private fun deviceInfoFrame(maxChannels: Byte, firmwareVersion: Byte = 10): ByteArray =
    byteArrayOf(0x0D, firmwareVersion, 50, maxChannels) + putU32Le(123_456u) +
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
    runtime: Mc1Runtime, observer: RecordingObserver, transportId: ByteArray, publicKey: ByteArray, nodeName: String, firmwareVersion: Byte = 10,
): Pair<ULong, RadioId> {
    var mono = 1_000UL
    val unix = 1_700_000_000u
    runtime.transportConnected(
        RadioEndpoint.Bluetooth(BluetoothAddress.CoreBluetoothUuid(transportId), nodeName),
        null,
        mono, unix,
    )
    var readyGen: ULong? = null
    var readyRadio: RadioId? = null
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
                0x16 -> listOf(deviceInfoFrame(4, firmwareVersion))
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
            val (radioIdBytes, contactId, roomId, msgId) = listOf(0x11, 0x22, 0x33, 0x44).map { b -> ByteArray(16) { b.toByte() } }
            val radioId = RadioId.fromBytes(radioIdBytes)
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
                        devices = listOf(deviceBackupJson(radioIdBytes, "KotlinNode", listOf("#west"))),
                        contacts = listOf(contactBackupJson(contactId, radioIdBytes, ByteArray(32) { 0x22 }, "Alice", ByteArray(128) { 0xAB.toByte() })),
                        messages = listOf(messageBackupJson(msgId, radioIdBytes, contactId, "Kotlin contract beacon")),
                        sessions = listOf(sessionBackupJson(roomId, radioIdBytes, ByteArray(32) { 0x33 }, "OpsRoom", 1_700_000_200.0)),
                        roomMessages = listOf(roomMsg),
                    ),
                    cancel,
                )
                observer.drainAll()
                val canonicalRadioBytes = runtime.fetchDevices().single().radioId
                assertEquals(16, canonicalRadioBytes.size)
                val radioId = RadioId.fromBytes(canonicalRadioBytes)
                val contacts = runtime.fetchContacts(radioId, FfiContactListFilter.ALL)
                assertEquals(1, contacts.size)
                assertTrue(contacts[0].hasAvatar)
                assertFalse(contacts[0].isVirtualLocalCli)
                val contactId = contacts[0].id
                assertEquals(16, contactId.size)
                val memberships = runtime.fetchRoomMemberships(FfiRoomMembershipQuery.ByRadio(radioId, false))
                assertEquals(1, memberships.size)
                val roomId = memberships[0].membership.id
                assertEquals(16, roomId.size)
                assertFalse(memberships[0].isConnected)
                assertTrue(runtime.fetchWatchlistFailures(radioId).isEmpty())
                val prepared = runtime.prepareChannelMessage(radioId, "hello channel", false)
                assertEquals("hello channel", prepared.canonicalText)
                assertTrue(prepared.forceGroupText)
                assertThrows(FfiException.ChannelDataUnsupported::class.java) {
                    runtime.prepareChannelMessage(radioId, "im4:AB", false)
                }
                assertEquals(128, runtime.fetchContactAvatars(listOf(contacts[0].publicKey)).single().imageData.size)
                val dmKey = FfiConversationKey.Direct(radioId, contactId)
                val dmWindow = runtime.fetchMessageWindow(dmKey, null, 50u)
                assertEquals(1, dmWindow.messages.size)
                assertEquals(MessageStatus.Received, dmWindow.messages[0].message.status)
                assertTrue(dmWindow.messages[0].message.admittedSeq > 0L)
                val dmSeq = dmWindow.messages[0].message.admittedSeq
                val roomMsgs = runtime.fetchRoomMessages(radioId, roomId, null, null)
                assertEquals(1, roomMsgs.size)
                assertArrayEquals(roomId, roomMsgs[0].roomMembershipId)
                assertTrue(
                    roomMsgs[0].author is RoomPostAuthor.Remote &&
                        (roomMsgs[0].author as RoomPostAuthor.Remote).prefix!!.contentEquals(
                            byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()),
                        ),
                )
                assertEquals(RoomMessageStatus.Received, roomMsgs[0].status)
                assertTrue(roomMsgs[0].admittedSeq > 0L)
                assertEquals(
                    2,
                    runtime.searchGlobalMessagesPage(
                        radioId,
                        FfiMessageSearchFilter(
                            rawQuery = "beacon",
                            scope = FfiGlobalSearchScope(includeDirect = true, includeChannels = true, includeRooms = true),
                        ),
                        null,
                        50u,
                        cancel,
                    ).hits.size,
                )

                runtime.applyPureStoreMutation(
                    PureStoreMutation.SetConversationReadState(SearchConversationKind.DIRECT, contactId, false),
                )
                val remindedContact = runtime.fetchContact(FfiContactQuery.ById(radioId, contactId))!!
                assertTrue(remindedContact.hasUnreadReminder)
                runtime.applyPureStoreMutation(
                    PureStoreMutation.SetConversationReadState(SearchConversationKind.DIRECT, contactId, true),
                )
                assertNotNull(observer.waitDirtyScopes { (it.toInt() and 0x02) != 0 })
                val readContact = runtime.fetchContact(FfiContactQuery.ById(radioId, contactId))!!
                assertFalse(readContact.hasUnreadReminder)
                assertArrayEquals(dmWindow.messages[0].message.id, readContact.lastReadMessageId)

                // clearConversation clears room messages and resets room watermark/reminder state.
                runtime.applyPureStoreMutation(
                    PureStoreMutation.SetConversationReadState(SearchConversationKind.ROOM, roomId, false),
                )
                assertTrue(runtime.fetchRoomMemberships(FfiRoomMembershipQuery.ById(roomId)).single().membership.hasUnreadReminder)
                runtime.clearConversation(
                    radioId,
                    FfiConversationTarget.Room(roomId),
                    EngineClock(550UL, 1_700_000_350u),
                )
                assertTrue(runtime.fetchRoomMessages(radioId, roomId, null, null).isEmpty())
                val clearedRoom = runtime.fetchRoomMemberships(FfiRoomMembershipQuery.ById(roomId)).single()
                assertEquals(0L, clearedRoom.membership.unreadCount)
                assertNull(clearedRoom.membership.lastReadMessageId)
                assertFalse(clearedRoom.membership.hasUnreadReminder)

                // Single-rule ChannelSenderDisplayName normalization & matching.
                val normSender = normalizeChannelSenderDisplayName("  Älice \n")!!
                assertEquals(ChannelSenderDisplayName("Älice", "älice"), normSender)
                assertTrue(channelSenderDisplayNamesMatch(" Alice ", "ALICE"))
                assertFalse(channelSenderDisplayNamesMatch("Alice", "Bob"))
                assertNull(normalizeChannelSenderDisplayName("   "))
                val cleanedMeshSeq = normalizeChannelSenderDisplayName("\u202EAda\u00A0", true)!!
                assertEquals(ChannelSenderDisplayName("Ada", "ada"), cleanedMeshSeq)
                assertNull(normalizeChannelSenderDisplayName("\uFEFF\u202E\u00A0", true))
                assertEquals(0u, runtime.countRecentlyBlockedMessages())
                assertEquals("a\nb", displayOwnerInfo("a|b"))
                assertEquals("a|b", wireOwnerInfo("a\nb"))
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
                assertArrayEquals(canonicalRadioBytes, commitResult.restoredDevices[0].radioId)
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
                    generateVanityKeypair(Seed32(ByteArray(32) { 0x42 }), "CAFE", keyCancel)
                }

                val liveBleId = ByteArray(16) { 0x09 }
                val (gen, liveRadioId) = connectHandshake(runtime, observer, liveBleId, ByteArray(32) { 0xCC.toByte() }, "LiveKotlinRadio")
                observer.drainAll()
                val liveByRadio = runtime.fetchDevice(FfiDeviceQuery.ByRadioId(liveRadioId))
                val liveByBle = runtime.fetchDevice(FfiDeviceQuery.ByBluetoothAddress(BluetoothAddress.CoreBluetoothUuid(liveBleId)))
                assertNotNull(liveByRadio)
                assertNotNull(liveByBle)
                assertArrayEquals(liveRadioId.toBytes(), liveByRadio!!.radioId)
                assertArrayEquals(liveRadioId.toBytes(), liveByBle!!.radioId)
                assertEquals(PairingState.PAIRED, liveByRadio.pairingState)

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

                assertNull(runtime.removeBluetoothMethod(BluetoothAddress.CoreBluetoothUuid(ByteArray(16) { 0xAA.toByte() })))

                val pref = TextRulesPreference(
                    mapOf(TextRulesKind.DIRECT_MESSAGE to TextRulesSelection.All),
                    listOf(TextRule(ByteArray(16) { 0x51 }, "spam", TextRuleLookIn.MESSAGE, TextRuleMatchKind.CONTAINS)),
                )
                runtime.saveTextRulesPreference(pref)
                runtime.saveTextRulesPreference(TextRulesPreference(emptyMap(), emptyList()))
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
                val tooLarge = assertThrows(FfiException.FrameTooLarge::class.java) {
                    encodeOutboundFrame(ByteArray(177) { 0x01 })
                }
                assertEquals(176u, tooLarge.max)
                assertEquals(177u, tooLarge.actual)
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
            val radioIdBytes = ByteArray(16) { 0x12 }
            val radioId = RadioId.fromBytes(radioIdBytes)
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
                        devices = listOf(deviceBackupJson(radioIdBytes, "KotlinOrderNode")),
                        sessions = listOf(sessionBackupJson(roomId, radioIdBytes, ByteArray(32) { 0x44 }, "OrderRoom", 1_700_000_300.0)),
                        roomMessages = rows,
                    ),
                    cancel,
                )
                val canonicalRadioBytes = runtime.fetchDevices().single().radioId
                assertEquals(16, canonicalRadioBytes.size)
                val canonicalRadioId = RadioId.fromBytes(canonicalRadioBytes)
                val canonicalRoomId = runtime.fetchRoomMemberships(FfiRoomMembershipQuery.ByRadio(canonicalRadioId, false)).single().membership.id
                assertEquals(16, canonicalRoomId.size)
                val allRoomMessages = runtime.fetchRoomMessages(canonicalRadioId, canonicalRoomId, null, null)
                assertEquals(listOf("m1", "m2", "m3", "m4"), allRoomMessages.map { it.text })
                val newestRoomPage = runtime.fetchRoomMessageWindowPage(
                    canonicalRadioId,
                    canonicalRoomId,
                    FfiMessagePageDirection.BEFORE,
                    null,
                    0u,
                    3u,
                    null,
                )
                assertEquals(listOf("m2", "m3", "m4"), newestRoomPage.messages.map { it.text })
                assertTrue(newestRoomPage.hasMore)
                val beforeM4Page = runtime.fetchRoomMessageWindowPage(
                    canonicalRadioId,
                    canonicalRoomId,
                    FfiMessagePageDirection.BEFORE,
                    newestRoomPage.newestCursor!!,
                    0u,
                    2u,
                    null,
                )
                assertEquals(listOf("m2", "m3"), beforeM4Page.messages.map { it.text })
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

    @Test
    fun valueEquatableCustomTypesDefensiveCopiesAndSecretRedaction() {
        val raw16a = ByteArray(16) { (it + 1).toByte() }
        val raw16b = raw16a.copyOf()
        val raw16c = ByteArray(16) { 0x99.toByte() }

        val r1 = RadioId.fromBytes(raw16a)
        val r2 = RadioId.fromBytes(raw16b)
        val r3 = RadioId.fromBytes(raw16c)
        assertEquals(r1, r2)
        assertEquals(r1.hashCode(), r2.hashCode())
        assertNotEquals(r1, r3)
        assertEquals(2, setOf(r1, r2, r3).size)
        assertEquals("primary", mapOf(r1 to "primary")[r2])
        assertEquals(r1, RadioId.fromUuid(r1.toUuid()))
        assertEquals(r1, RadioId.fromString(r1.toString()))
        assertArrayEquals(raw16a, r1.toBytes())

        val d1 = DeviceId.fromBytes(raw16a)
        val d2 = DeviceId.fromBytes(raw16b)
        val c1 = ChannelId.fromBytes(raw16a)
        val c2 = ChannelId.fromBytes(raw16b)
        val k1 = ContactId.fromBytes(raw16a)
        val k2 = ContactId.fromBytes(raw16b)
        assertEquals(d1, d2)
        assertEquals(d1.hashCode(), d2.hashCode())
        assertEquals(c1, c2)
        assertEquals(c1.hashCode(), c2.hashCode())
        assertEquals(k1, k2)
        assertEquals(k1.hashCode(), k2.hashCode())
        assertEquals(1, setOf(d1, d2).size)
        assertEquals(1, setOf(c1, c2).size)
        assertEquals(1, setOf(k1, k2).size)

        val pkInput = ByteArray(32) { 0x5A }
        val pk1 = PublicKey(pkInput)
        pkInput[0] = 0x00
        val pk2 = PublicKey(ByteArray(32) { 0x5A })
        assertEquals(pk1, pk2)
        assertEquals(pk1.hashCode(), pk2.hashCode())
        assertEquals(1, setOf(pk1, pk2).size)
        assertEquals(42, mapOf(pk1 to 42)[pk2])
        val pkOut = pk1.toBytes()
        pkOut[0] = 0x11
        assertEquals(pk1, pk2)

        val secInput = raw16a.copyOf()
        val sec1 = ChannelSecret16(secInput)
        secInput[0] = 0x7F
        val sec2 = ChannelSecret16(raw16b)
        assertEquals(sec1, sec2)
        assertEquals(sec1.hashCode(), sec2.hashCode())
        assertEquals(1, setOf(sec1, sec2).size)
        assertEquals("ChannelSecret16([REDACTED])", sec1.toString())

        val seedInput = ByteArray(32) { 0x3C }
        val seed1 = Seed32(seedInput)
        seedInput[0] = 0x00
        val seed2 = Seed32(ByteArray(32) { 0x3C })
        assertEquals(seed1, seed2)
        assertEquals(seed1.hashCode(), seed2.hashCode())
        assertEquals(1, setOf(seed1, seed2).size)
        assertEquals("Seed32([REDACTED])", seed1.toString())

        val macInput = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
        val mac1 = BleMacBytes(macInput)
        macInput[0] = 0x00
        val mac2 = BleMacBytes(byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()))
        assertEquals(mac1, mac2)
        assertEquals(mac1.hashCode(), mac2.hashCode())
        assertEquals("AA:BB:CC:DD:EE:FF", mac1.toFormattedString())
        assertEquals(BluetoothAddress.BleMac(mac1), BluetoothAddress.BleMac(mac2))
        assertEquals(1, setOf(BluetoothAddress.BleMac(mac1), BluetoothAddress.BleMac(mac2)).size)

        assertThrows(IllegalArgumentException::class.java) { RadioId.fromBytes(ByteArray(3)) }
        assertThrows(IllegalArgumentException::class.java) { PublicKey(ByteArray(3)) }
        assertThrows(IllegalArgumentException::class.java) { Seed32(ByteArray(3)) }
        assertThrows(IllegalArgumentException::class.java) { ChannelSecret16(ByteArray(3)) }
        assertThrows(IllegalArgumentException::class.java) { BleMacBytes(ByteArray(3)) }

        val generated = generateVanityKeypair(seed1, null, FfiCancelToken())
        assertEquals(generated.publicKey, PublicKey(generated.publicKey.toBytes()))
        val vcontact = zcVcontactPublicKey(generated.publicKey.toBytes())
        assertNotNull(vcontact)
        assertEquals(vcontact, PublicKey(vcontact!!.toBytes()))
    }

    @Test
    fun channelIdConversationsChannelKindSlotOccupancyChannelNotSlottedAndDeleteChannel() {
        initLogging()
        withTempDirs("mc1-ffi-kotlin-chan-") { _, dbDir, stagingDir ->
            val observer = RecordingObserver()
            val runtime = Mc1Runtime.open(dbDir, stagingDir, observer, NoopSecretStore())
            try {
                val (gen, radioId) = connectHandshake(
                    runtime,
                    observer,
                    ByteArray(16) { 0x61 },
                    ByteArray(32) { 0x62 },
                    "KotlinChanRadio",
                )
                observer.drainAll()

                val pub = runtime.fetchChannel(FfiChannelQuery.ByIndex(radioId, 0u))
                assertNotNull(pub)
                assertEquals(ChannelKind.PUBLIC, pub!!.kind)
                assertEquals(0u.toUByte(), pub.slotIndex)
                val pubBySecret = runtime.fetchChannel(FfiChannelQuery.BySecret(radioId, ChannelSecret16(PUB_SECRET)))
                assertNotNull(pubBySecret)
                assertArrayEquals(pub.id, pubBySecret!!.id)

                fun ackRadioWrite(mono: ULong, unix: UInt, op: suspend () -> Unit) = runBlocking {
                    val deferred = async(Dispatchers.Default) { op() }
                    val sendEv = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    runtime.writeCompleted(gen, sendEv.writeId, WriteOutcome.ACKED, EngineClock(mono + 1UL, unix))
                    runtime.inboundFrame(gen, byteArrayOf(0x00), EngineClock(mono + 2UL, unix))
                    deferred.await()
                }

                val privSecretA = ByteArray(16) { 0x24 }
                ackRadioWrite(6_000UL, 1_700_002_000u) {
                    runtime.applyRadioWrite(
                        FfiRadioWrite.SetChannel(1u, "AlphaTeam", ChannelSecret16(privSecretA)),
                        EngineClock(6_000UL, 1_700_002_000u),
                    )
                }
                val alpha = runtime.fetchChannel(FfiChannelQuery.BySecret(radioId, ChannelSecret16(privSecretA)))
                assertNotNull(alpha)
                val alphaId = ChannelId.fromBytes(alpha!!.id)
                assertEquals(ChannelKind.PRIVATE, alpha.kind)
                assertEquals(1u.toUByte(), alpha.slotIndex)
                assertArrayEquals(alpha.id, runtime.fetchChannel(FfiChannelQuery.ById(alphaId))!!.id)
                assertEquals(2, runtime.fetchRadioChannelSlots(radioId).size)

                val alphaMsgId = ByteArray(16) { 0x6A }
                runtime.dispatchSessionAction(
                    FfiSessionAction.SetActiveConversation(null, alphaId),
                    EngineClock(6_100UL, 1_700_002_010u),
                )
                runtime.sendChannelMessageReturning(
                    alphaMsgId,
                    alphaId,
                    "alpha msg",
                    0u,
                    false,
                    false,
                    EngineClock(6_110UL, 1_700_002_010u),
                )
                val sendMsg = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                runtime.writeCompleted(gen, sendMsg.writeId, WriteOutcome.ACKED, EngineClock(6_115UL, 1_700_002_010u))
                runtime.inboundFrame(gen, byteArrayOf(0x00), EngineClock(6_120UL, 1_700_002_010u))
                observer.drainAll()

                val privSecretB = ByteArray(16) { 0x48 }
                ackRadioWrite(6_200UL, 1_700_002_020u) {
                    runtime.applyRadioWrite(
                        FfiRadioWrite.SetChannel(1u, "BetaTeam", ChannelSecret16(privSecretB)),
                        EngineClock(6_200UL, 1_700_002_020u),
                    )
                }
                val beta = runtime.fetchChannel(FfiChannelQuery.ByIndex(radioId, 1u))!!
                val betaId = ChannelId.fromBytes(beta.id)
                assertEquals(ChannelKind.PRIVATE, beta.kind)
                assertEquals(1u.toUByte(), beta.slotIndex)

                val displacedAlpha = runtime.fetchChannel(FfiChannelQuery.ById(alphaId))!!
                assertNull(displacedAlpha.slotIndex)

                val alphaKey = FfiConversationKey.Channel(radioId, alphaId)
                val alphaWindow = runtime.fetchMessageWindow(alphaKey, null, 20u)
                assertEquals(1, alphaWindow.messages.size)
                assertEquals(FfiMessageContent.Text("alpha msg", false), alphaWindow.messages[0].content)
                assertEquals(1, runtime.fetchLastMessages(radioId, emptyList(), listOf(alphaId), 5u).size)

                val err = assertThrows(FfiException.Op::class.java) {
                    runtime.sendChannelMessageReturning(
                        ByteArray(16) { 0x6B },
                        alphaId,
                        "unslotted fail",
                        0u,
                        false,
                        false,
                        EngineClock(6_300UL, 1_700_002_030u),
                    )
                }
                assertEquals(OpError.ChannelNotSlotted, err.error)

                observer.drainAll()
                ackRadioWrite(6_400UL, 1_700_002_040u) {
                    runtime.applyRadioWrite(
                        FfiRadioWrite.DeleteChannel(radioId, betaId),
                        EngineClock(6_400UL, 1_700_002_040u),
                    )
                }
                assertNull(runtime.fetchChannel(FfiChannelQuery.ById(betaId)))
                assertEquals(1, runtime.fetchRadioChannelSlots(radioId).size)

                runtime.transportDisconnected(
                    gen,
                    uniffi.mc1_app.LinkDropReason.LOCAL_DISCONNECT,
                    EngineClock(6_500UL, 1_700_002_050u),
                )
                runBlocking {
                    runtime.applyRadioWrite(
                        FfiRadioWrite.DeleteChannel(radioId, alphaId),
                        EngineClock(6_510UL, 1_700_002_050u),
                    )
                }
                assertNull(runtime.fetchChannel(FfiChannelQuery.ById(alphaId)))
                assertTrue(runtime.fetchMessageWindow(alphaKey, null, 20u).messages.isEmpty())
            } finally {
                runtime.shutdown()
                runtime.close()
            }
        }
    }

    @Test
    fun wave3aRawByteMediaStructuredReactionsTextRulesAndSinglePassMecpSearch() {
        initLogging()
        withTempDirs("mc1-ffi-kotlin-wave3a-") { tmp, dbDir, stagingDir ->
            val cancel = FfiCancelToken()
            val seedRadioBytes = ByteArray(16) { 0x71 }
            val seedRadioId = RadioId.fromBytes(seedRadioBytes)
            val roomId = ByteArray(16) { 0x72 }
            val observer = RecordingObserver()
            val runtime = Mc1Runtime.open(dbDir, stagingDir, observer, NoopSecretStore())
            try {
                val roomMediaMsg = roomMsgBackupJson(
                    ByteArray(16) { 0x75 }, roomId, byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()),
                    "im3:ABCD", 1_700_000_200u, 1_700_000_200.0, "kotlin-rm-media",
                )
                val roomMecpMsg = roomMsgBackupJson(
                    ByteArray(16) { 0x76 }, roomId, byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()),
                    "MECP/0/M01 T01 ridge", 1_700_000_201u, 1_700_000_201.0, "kotlin-rm-mecp",
                )
                seedRuntimeFromBackup(
                    runtime,
                    tmp,
                    backupEnvelopeJson(
                        devices = listOf(deviceBackupJson(seedRadioBytes, "Wave3KotlinSeed")),
                        sessions = listOf(sessionBackupJson(roomId, seedRadioBytes, ByteArray(32) { 0x74 }, "MediaRoom", 1_700_000_201.0)),
                        roomMessages = listOf(roomMediaMsg, roomMecpMsg),
                    ),
                    cancel,
                )

                val canonicalRadioBytes = runtime.fetchDevices().single().radioId
                assertEquals(16, canonicalRadioBytes.size)
                val canonicalRadioId = RadioId.fromBytes(canonicalRadioBytes)
                val canonicalRoomId = runtime.fetchRoomMemberships(FfiRoomMembershipQuery.ByRadio(canonicalRadioId, false)).single().membership.id
                assertEquals(16, canonicalRoomId.size)
                val roomRows = runtime.fetchRoomMessages(canonicalRadioId, canonicalRoomId, null, null)
                assertEquals(2, roomRows.size)
                assertTrue(roomRows[0].hasInlineMedia)
                assertFalse(roomRows[1].hasInlineMedia)

                val mecpHits = runtime.searchConversationPage(
                    canonicalRadioId,
                    FfiConversationTarget.Room(canonicalRoomId),
                    FfiMessageSearchFilter(rawQuery = "injury"),
                    null,
                    20u,
                    cancel,
                ).hits
                assertEquals(1, mecpHits.size)
                assertEquals("MECP/0/M01 T01 ridge", mecpHits[0].text)

                // SQLite TextRules CRUD
                val rule1 = TextRule(ByteArray(16) { 0x73 }, "spammer", TextRuleLookIn.MESSAGE, TextRuleMatchKind.CONTAINS)
                val rule2 = TextRule(ByteArray(16) { 0x77 }, "noise", TextRuleLookIn.SENDER, TextRuleMatchKind.WHOLE_FIELD)
                assertTrue(runtime.upsertTextRule(rule1))
                val fetchedRules = runtime.fetchTextRules()
                assertEquals(1, fetchedRules.size)
                assertArrayEquals(rule1.id, fetchedRules[0].id)
                assertEquals("spammer", fetchedRules[0].phrase)
                assertEquals(TextRuleLookIn.MESSAGE, fetchedRules[0].lookIn)
                assertEquals(TextRuleMatchKind.CONTAINS, fetchedRules[0].matchKind)
                runtime.replaceTextRules(listOf(rule1, rule2))
                assertEquals(2, runtime.fetchTextRules().size)
                assertTrue(runtime.deleteTextRule(rule1.id))
                val key = TextRulesKey(canonicalRadioBytes, canonicalRoomId)
                runtime.setTextRulesSelection(TextRulesKind.ROOM, TextRulesSelection.Fixed(listOf(key)))
                assertTrue(runtime.setConversationTextRulesOverride(TextRulesKind.ROOM, key, null))
                val pref = runtime.fetchTextRulesPreference()
                assertEquals(1, pref.rules.size)
                runtime.saveTextRulesPreference(pref)

                // Live fw=11 radio for EnqueueChannelDatagram + *_bytes decoders + structured reactions
                val (gen, liveRadioId) = connectHandshake(
                    runtime, observer, ByteArray(16) { 0x78 }, ByteArray(32) { 0x79 }, "Wave3Kotlin", firmwareVersion = 11,
                )
                observer.drainAll()
                val pubCh = runtime.fetchChannel(FfiChannelQuery.ByIndex(liveRadioId, 0u))!!
                val pubChId = ChannelId.fromBytes(pubCh.id)

                val pixelsLe = ByteArray(16 * 16 * 2)
                pixelsLe[0] = 2
                val raster = McoImageRaster(16u, 16u, 2u, pixelsLe, null)
                val encodedImg = mcoImageEncodeRaster(raster, McoRasterTransport.CHANNEL_DATA, 11u, 42u)
                val imgBlob = mcoImageDataField(encodedImg.text, "Wave3Kotlin")!!
                val imgMsgId = ByteArray(16) { 0x7A }
                runtime.sendChannelDatagramReturning(
                    imgMsgId,
                    pubChId,
                    MessagePayloadKind.MCO_IMAGE,
                    imgBlob,
                    false,
                    EngineClock(5_000UL, 1_700_002_000u),
                )
                val s1 = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                runtime.writeCompleted(gen, s1.writeId, WriteOutcome.ACKED, EngineClock(5_005UL, 1_700_002_000u))
                runtime.inboundFrame(gen, byteArrayOf(0x00), EngineClock(5_010UL, 1_700_002_000u))
                assertNotNull(
                    observer.waitFor {
                        it is PushEvent.MessageStatusResolved &&
                            it.messageId.contentEquals(imgMsgId) &&
                            it.status == MessageStatus.ChannelOutgoing(BroadcastDeliveryStatus.SENT)
                    },
                )

                val imgView = runtime.fetchMessageById(imgMsgId)!!
                assertEquals(MessageStatus.ChannelOutgoing(BroadcastDeliveryStatus.SENT), imgView.message.status)
                assertTrue(imgView.message.admittedSeq > 0L)
                val imgBytes = (imgView.content as FfiMessageContent.McoImageBytes).v1
                val decodedImg = mcoImageDecodeBytes(imgBytes)
                assertTrue(decodedImg is McoImageContent.Document)
                val doc = (decodedImg as McoImageContent.Document).document
                assertEquals(16u.toUShort(), doc.width)
                assertEquals(16u.toUShort(), doc.height)

                val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
                val seqBlob = meshSeqDataField(ringtone, "Wave3Kotlin", 1_700_002_001u)!!
                val seqMsgId = ByteArray(16) { 0x7B }
                runtime.sendChannelDatagramReturning(
                    seqMsgId,
                    pubChId,
                    MessagePayloadKind.MESH_SEQ,
                    seqBlob,
                    false,
                    EngineClock(5_020UL, 1_700_002_001u),
                )
                val s2 = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                runtime.writeCompleted(gen, s2.writeId, WriteOutcome.ACKED, EngineClock(5_025UL, 1_700_002_001u))
                runtime.inboundFrame(gen, byteArrayOf(0x00), EngineClock(5_030UL, 1_700_002_001u))

                val seqView = runtime.fetchMessageById(seqMsgId)!!
                val seqBytes = (seqView.content as FfiMessageContent.MeshSeqBytes).v1
                val seqSummary = parseMeshSeqBytes(seqBytes)!!
                assertTrue(seqSummary.isPlayable)
                assertEquals(ringtone, seqSummary.canonicalText)
                assertEquals("Music sequence", fastMeshSeqSummaryBytes(seqBytes, "Music sequence"))
                val seqPlan = prepareMeshSeqPlanBytes(seqBytes, null)!!
                try {
                    assertTrue(seqPlan.isPlayable())
                } finally {
                    seqPlan.close()
                }

                // Structured reactions + DeleteReaction + PushEvents
                assertEquals(
                    listOf(FfiReactionSummary("🔥", 2u), FfiReactionSummary("👍", 1u)),
                    parseReactionSummary("🔥:2,👍:1"),
                )
                observer.drainAll()
                val rxnId = ByteArray(16) { 0x7C }
                runtime.dispatchSessionAction(
                    FfiSessionAction.EnqueueReaction(rxnId, imgMsgId, "🔥", null, pubChId, "Wave3Kotlin"),
                    EngineClock(5_040UL, 1_700_002_002u),
                )
                assertEquals(1, runtime.fetchActiveOutgoingReactions(liveRadioId).size)
                val s3 = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                runtime.writeCompleted(gen, s3.writeId, WriteOutcome.ACKED, EngineClock(5_045UL, 1_700_002_002u))
                runtime.inboundFrame(gen, byteArrayOf(0x01, 0x04), EngineClock(5_050UL, 1_700_002_002u))
                assertNotNull(
                    observer.waitFor {
                        it is PushEvent.ReactionStatusResolved &&
                            it.reactionId.contentEquals(rxnId) &&
                            it.status == ReactionStatus.OUTGOING_FAILED
                    },
                )
                assertEquals(ReactionStatus.OUTGOING_FAILED, runtime.fetchActiveOutgoingReactions(liveRadioId).single().status)

                runtime.dispatchSessionAction(
                    FfiSessionAction.RetryReaction(rxnId),
                    EngineClock(5_052UL, 1_700_002_002u),
                )
                val s4 = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                runtime.writeCompleted(gen, s4.writeId, WriteOutcome.ACKED, EngineClock(5_055UL, 1_700_002_002u))
                runtime.inboundFrame(gen, byteArrayOf(0x00), EngineClock(5_058UL, 1_700_002_002u))
                assertNotNull(
                    observer.waitFor {
                        it is PushEvent.ReactionStatusResolved &&
                            it.reactionId.contentEquals(rxnId) &&
                            it.status == ReactionStatus.OUTGOING_SENT
                    },
                )
                assertEquals(listOf(FfiReactionSummary("🔥", 1u)), runtime.fetchReactionSummary(imgMsgId))
                assertEquals(listOf(FfiReactionSummary("🔥", 1u)), runtime.fetchMessageById(imgMsgId)!!.reactionSummary)

                runtime.dispatchSessionAction(
                    FfiSessionAction.DeleteReaction(rxnId),
                    EngineClock(5_060UL, 1_700_002_003u),
                )
                assertNotNull(
                    observer.waitFor { it is PushEvent.ReactionDeleted && it.reactionId.contentEquals(rxnId) },
                )
                assertTrue(runtime.fetchReactionSummary(imgMsgId).isEmpty())
            } finally {
                runtime.shutdown()
                runtime.close()
            }
        }
    }

    @Test
    fun scopedSecretsSplitMembershipsAndAdminTargetsPrefixMatchSnapshotsAndFieldPatch() {
        initLogging()
        withTempDirs("mc1-ffi-kotlin-wave4-") { tmp, dbDir, stagingDir ->
            val observer = RecordingObserver()
            val secrets = ScopedSecretStore()
            val runtime = Mc1Runtime.open(dbDir, stagingDir, observer, secrets)
            try {
                val radioPk = ByteArray(32) { 0xB2.toByte() }
                val (gen, radioId) = connectHandshake(
                    runtime,
                    observer,
                    ByteArray(16) { 0xB1.toByte() },
                    radioPk,
                    "SplitKotlin",
                )
                observer.drainAll()

                fun addContact(pk: ByteArray, type: ContactType, name: String, mono: ULong, unix: UInt) = runBlocking {
                    val contact = MeshContact(
                        publicKey = pk,
                        contactType = type,
                        flags = 0u,
                        outPath = MeshPath(hashSize = 0u, bytes = ByteArray(0)),
                        advertisedName = name,
                        lastAdvertisementSecs = unix,
                        latitudeE6 = 0,
                        longitudeE6 = 0,
                        lastModifiedSecs = unix,
                    )
                    val job = async(Dispatchers.IO) {
                        runtime.applyRadioWrite(FfiRadioWrite.AddContact(contact), EngineClock(mono, unix))
                    }
                    val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(mono + 5UL, unix))
                    runtime.inboundFrame(gen, byteArrayOf(0x00), EngineClock(mono + 8UL, unix))
                    job.await()
                }

                val pkA = ByteArray(32) { 0x42.toByte() }.also { it[31] = 0x01 }
                val pkB = ByteArray(32) { 0x42.toByte() }.also { it[31] = 0x02 }
                val pkRoom = ByteArray(32) { 0x77.toByte() }.also { it[31] = 0x03 }

                addContact(pkA, ContactType.Chat, "Alpha", 2_100UL, 1_700_000_010u)
                addContact(pkB, ContactType.Chat, "Beta", 2_200UL, 1_700_000_011u)
                addContact(pkRoom, ContactType.Room, "SharedRoom", 2_300UL, 1_700_000_012u)

                // PrefixMatch: None, Unique, Ambiguous
                assertEquals(PrefixMatch.None, runtime.fetchContactByPrefix(radioId, byteArrayOf(0x99.toByte(), 0x88.toByte())))
                val unique = runtime.fetchContactByPrefix(radioId, byteArrayOf(0x77, 0x77))
                assertTrue(unique is PrefixMatch.Unique)
                val matchedRoom = (unique as PrefixMatch.Unique).v1
                assertArrayEquals(pkRoom, matchedRoom.publicKey)
                assertEquals(PrefixMatch.Ambiguous, runtime.fetchContactByPrefix(radioId, byteArrayOf(0x42, 0x42)))

                // FieldPatch: Set -> Unchanged -> Clear
                val alpha = runtime.fetchContact(FfiContactQuery.ByPublicKey(radioId, pkA))!!
                val alphaCid = one.meshcore.rustffi.ContactId.fromBytes(alpha.id)
                val afterSet = runtime.updateContactLocalFieldsReturning(
                    contactId = alphaCid,
                    nickname = FfiStringPatch.Set("AlphaNick"),
                    isBlocked = null,
                    isFavorite = null,
                    clearRemoteCli = false,
                    isPinned = true,
                    isMuted = null,
                    ocv = FfiOcvPatch.Set(preset = "liIon", customArray = "[4200,3700]"),
                    clock = EngineClock(2_400UL, 1_700_000_015u),
                )!!
                assertEquals("AlphaNick", afterSet.nickname)
                assertEquals("liIon", afterSet.ocvPreset)
                assertEquals("[4200,3700]", afterSet.customOcvArrayString)

                val afterUnchanged = runtime.updateContactLocalFieldsReturning(
                    contactId = alphaCid,
                    nickname = FfiStringPatch.Unchanged,
                    isBlocked = null,
                    isFavorite = null,
                    clearRemoteCli = false,
                    isPinned = null,
                    isMuted = true,
                    ocv = FfiOcvPatch.Unchanged,
                    clock = EngineClock(2_410UL, 1_700_000_016u),
                )!!
                assertEquals("AlphaNick", afterUnchanged.nickname)
                assertEquals("liIon", afterUnchanged.ocvPreset)
                assertTrue(afterUnchanged.isMuted)

                val afterClear = runtime.updateContactLocalFieldsReturning(
                    contactId = alphaCid,
                    nickname = FfiStringPatch.Clear,
                    isBlocked = null,
                    isFavorite = null,
                    clearRemoteCli = false,
                    isPinned = null,
                    isMuted = null,
                    ocv = FfiOcvPatch.Clear,
                    clock = EngineClock(2_420UL, 1_700_000_017u),
                )!!
                assertNull(afterClear.nickname)
                assertNull(afterClear.ocvPreset)
                assertNull(afterClear.customOcvArrayString)

                // Modality-isolated snapshots + LppSensorType + hasAnyHistory
                assertFalse(runtime.fetchNodeStatusSnapshotHistory(pkRoom, null).hasAnyHistory)
                runtime.applyPureStoreMutation(
                    PureStoreMutation.RecordSelfTelemetrySnapshot(
                        radioId = radioId,
                        nodePublicKey = PublicKey.fromBytes(radioPk),
                        telemetry = listOf(
                            TelemetrySnapshotEntryDto(1L, false, LppSensorType.VOLTAGE, 4.12),
                            TelemetrySnapshotEntryDto(2L, true, LppSensorType.TEMPERATURE, 28.5),
                        ),
                        latitude = 37.7749,
                        longitude = -122.4194,
                        altitude = 15.0,
                        capturedAt = 1_700_000_020.0,
                    ),
                )
                val selfSnaps = runtime.fetchNodeStatusSnapshots(FfiNodeSnapshotQuery.SelfTelemetry(radioId, radioPk))
                assertEquals(2, selfSnaps.size)
                val telSnap = selfSnaps.single { it.sampleKind == SnapshotSampleKind.TELEMETRY }
                assertEquals(4120u.toUShort(), telSnap.batteryMillivolts)
                assertEquals(LppSensorType.VOLTAGE, telSnap.telemetryEntries!![0].sensorType)
                assertTrue(telSnap.telemetryEntries!![1].isMcuTemperature)

                // Scoped FfiSecretStore + RoomMembershipView vs RemoteAdminTargetView
                val roomPublicKey = PublicKey.fromBytes(pkRoom)
                val sentFrame = byteArrayOf(0x06, 0x00, 0x21, 0x21, 0x21, 0x21) + putU32Le(5_000u)
                val joinOutcome = runBlocking {
                    val job = async(Dispatchers.IO) {
                        runtime.loginRemote(
                            FfiRemoteLoginTarget.JoinRoom(
                                matchedRoom.id,
                                LoginPasswordSource.Explicit("member-pw".toByteArray()),
                                LoginPasswordPersistence.StoreOrDelete(true),
                                false,
                            ),
                            null,
                            EngineClock(3_000UL, 1_700_000_025u),
                            null,
                        )
                    }
                    val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(3_005UL, 1_700_000_025u))
                    runtime.inboundFrame(gen, sentFrame, EngineClock(3_008UL, 1_700_000_025u))
                    runtime.inboundFrame(
                        gen,
                        byteArrayOf(0x85.toByte(), 0x00) + pkRoom.copyOfRange(0, 6) + byteArrayOf(0x01, 0x02),
                        EngineClock(3_010UL, 1_700_000_025u),
                    )
                    job.await()
                }
                assertEquals(SecretScope.ROOM_MEMBER, joinOutcome.scope)

                val adminOutcome = runBlocking {
                    val job = async(Dispatchers.IO) {
                        runtime.loginRemote(
                            FfiRemoteLoginTarget.Node(
                                roomPublicKey,
                                3u,
                                "SharedRoom",
                                LoginPasswordSource.Explicit("admin-pw".toByteArray()),
                                LoginPasswordPersistence.StoreOrDelete(true),
                                true,
                                false,
                                false,
                            ),
                            null,
                            EngineClock(3_100UL, 1_700_000_026u),
                            null,
                        )
                    }
                    val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(3_105UL, 1_700_000_026u))
                    runtime.inboundFrame(gen, sentFrame, EngineClock(3_108UL, 1_700_000_026u))
                    runtime.inboundFrame(
                        gen,
                        byteArrayOf(0x85.toByte(), 0x01) + pkRoom.copyOfRange(0, 6) + byteArrayOf(0x01, 0x02),
                        EngineClock(3_110UL, 1_700_000_026u),
                    )
                    job.await()
                }
                assertEquals(SecretScope.REMOTE_ADMIN, adminOutcome.scope)
                assertFalse(adminOutcome.id.contentEquals(joinOutcome.id))
                assertEquals("member-pw", secrets.getString(SecretScope.ROOM_MEMBER, roomPublicKey))
                assertEquals("admin-pw", secrets.getString(SecretScope.REMOTE_ADMIN, roomPublicKey))

                val connectedRooms = runtime.fetchRoomMemberships(FfiRoomMembershipQuery.ByRadio(radioId, true))
                val connectedAdmins = runtime.fetchRemoteAdminTargets(FfiRemoteAdminTargetQuery.ByRadio(radioId, true))
                assertEquals(1, connectedRooms.size)
                assertTrue(connectedRooms[0].isConnected)
                assertArrayEquals(joinOutcome.id, connectedRooms[0].membership.id)
                assertEquals(1, connectedAdmins.size)
                assertTrue(connectedAdmins[0].isConnected)
                assertArrayEquals(adminOutcome.id, connectedAdmins[0].target.id)

                // BackupManifest reports split roomMembershipCount and remoteAdminTargetCount
                val backupFile = File(tmp, "split.mc1backup")
                val cancel = FfiCancelToken()
                val exported = runtime.exportBackupToPath(
                    backupFile.absolutePath,
                    1_700_000_030.0,
                    "2.0.0",
                    "200",
                    null,
                    cancel,
                )
                assertEquals(1UL, exported.manifest.roomMembershipCount)
                assertEquals(1UL, exported.manifest.remoteAdminTargetCount)

                // StatusTail + fetchNodeStatusSnapshotHistory + fetchLatestNodeStatusSnapshotByKind
                val status = runBlocking {
                    val job = async(Dispatchers.IO) {
                        runtime.requestRemoteStatus(
                            FfiRemoteTarget(roomPublicKey, isBackground = false, allowFloodFallback = false),
                            3u,
                            EngineClock(3_200UL, 1_700_000_035u),
                            null,
                        )
                    }
                    val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(3_205UL, 1_700_000_035u))
                    runtime.inboundFrame(gen, sentFrame, EngineClock(3_208UL, 1_700_000_035u))
                    val statusPayload = ByteArray(52)
                    System.arraycopy(putU16Le(3950u), 0, statusPayload, 0, 2)
                    System.arraycopy(putU32Le(3600u), 0, statusPayload, 20, 4)
                    System.arraycopy(putU16Le(7u), 0, statusPayload, 48, 2)
                    System.arraycopy(putU16Le(5u), 0, statusPayload, 50, 2)
                    val statusResp = byteArrayOf(0x87.toByte(), 0x00) + pkRoom.copyOfRange(0, 6) + statusPayload
                    runtime.inboundFrame(gen, statusResp, EngineClock(3_210UL, 1_700_000_035u))
                    job.await()
                }
                assertEquals(StatusTail.Room52(7u, 5u), status.tail)

                val fullHist = runtime.fetchNodeStatusSnapshotHistory(pkRoom, null)
                assertTrue(fullHist.hasAnyHistory)
                assertEquals(1, fullHist.snapshots.size)
                val emptyHist = runtime.fetchNodeStatusSnapshotHistory(pkRoom, 1_700_099_000.0)
                assertTrue(emptyHist.snapshots.isEmpty())
                assertTrue(emptyHist.hasAnyHistory)
                val latestStatus = runtime.fetchLatestNodeStatusSnapshotByKind(pkRoom, SnapshotSampleKind.STATUS)!!
                assertEquals(3950u.toUShort(), latestStatus.batteryMillivolts)
                assertNull(runtime.fetchLatestNodeStatusSnapshotByKind(pkRoom, SnapshotSampleKind.TELEMETRY))

                // Disconnect and DeleteDevice: orphaned secrets in both scopes must be deleted.
                runtime.transportDisconnected(
                    gen,
                    uniffi.mc1_app.LinkDropReason.BOND_LOST,
                    EngineClock(4_000UL, 1_700_000_040u),
                )
                assertNotNull(
                    observer.waitFor {
                        val state = (it as? PushEvent.ConnectionStateChanged)?.v1 as? EngineConnectionState.Disconnected
                        state != null && state.generation == gen && state.reason == uniffi.mc1_app.LinkDropReason.BOND_LOST
                    },
                )
                runtime.applyEngineMutation(EngineStoreMutation.DeleteDevice(radioId), 4_100UL, 1_700_000_041u)
                assertNull(secrets.getString(SecretScope.ROOM_MEMBER, roomPublicKey))
                assertNull(secrets.getString(SecretScope.REMOTE_ADMIN, roomPublicKey))
            } finally {
                runtime.shutdown()
                runtime.close()
            }
        }
    }

    @Test
    fun nodeDirectoryTypedPacketPathsTraceHashWidthFloodScopePreferencesAndRoomAdminCli() {
        initLogging()
        withTempDirs("mc1-ffi-kotlin-4b-") { tmp, dbDir, stagingDir ->
            val observer = RecordingObserver()
            val secrets = ScopedSecretStore()
            val runtime = Mc1Runtime.open(dbDir, stagingDir, observer, secrets)
            try {
                // Outbound 0xFF means flood; inbound 0xFF means direct arrival.
                assertEquals(OutboundRoute.Flood, decodeOutboundRoute(0xFFu, ByteArray(0)))
                val direct = decodeOutboundRoute(
                    0x42u,
                    byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()),
                ) as OutboundRoute.Direct
                assertEquals(RoutingHashWidth.TWO_BYTE, direct.hashWidth)
                assertEquals(2, direct.hops.size)
                assertArrayEquals(byteArrayOf(0xAA.toByte(), 0xBB.toByte()), direct.hops[0])
                assertArrayEquals(byteArrayOf(0xCC.toByte(), 0xDD.toByte()), direct.hops[1])

                val inboundDirect = decodeMessagePacketPath(0xFFu, ByteArray(0), null) as PacketPath.RemainingDirectHops
                assertEquals(RoutingHashWidth.ONE_BYTE, inboundDirect.hashWidth)
                assertEquals(0u.toUByte(), inboundDirect.hopCount)
                assertTrue(inboundDirect.hops.isEmpty())

                val inboundFlood = decodeMessagePacketPath(0x02u, byteArrayOf(0x11, 0x22), 1u) as PacketPath.TraversedFloodHops
                assertEquals(RoutingHashWidth.ONE_BYTE, inboundFlood.hashWidth)
                assertEquals(2u.toUByte(), inboundFlood.hopCount)
                assertEquals(2, inboundFlood.hops.size)

                val (gen, radioId) = connectHandshake(
                    runtime, observer, ByteArray(16) { 0x61 }, ByteArray(32) { 0x62 }, "TypedKotlinRadio",
                )
                observer.drainAll()

                val pkSaved = ByteArray(32) { 0x71 }
                val pkMerged = ByteArray(32) { 0x72 }
                val pkUnknown = ByteArray(32) { 0x72 }.also { it[1] = 0x99.toByte() }

                listOf(
                    Triple(pkSaved, ContactType.Repeater, "SavedRep" to 2_000UL),
                    Triple(pkMerged, ContactType.Room, "AdminRoom" to 2_050UL),
                ).forEach { (pk, ctype, meta) ->
                    val (name, mono) = meta
                    runBlocking {
                        val job = async(Dispatchers.IO) {
                            runtime.applyRadioWrite(
                                FfiRadioWrite.AddContact(
                                    MeshContact(
                                        publicKey = pk,
                                        contactType = ctype,
                                        flags = ContactFlags(0),
                                        outPath = MeshPath(0u, ByteArray(0)),
                                        advertisedName = name,
                                        lastAdvertisementSecs = 1_700_000_010u,
                                        latitudeE6 = 37_770_000,
                                        longitudeE6 = -122_410_000,
                                        lastModifiedSecs = 1_700_000_010u,
                                    ),
                                ),
                                EngineClock(mono, 1_700_000_010u),
                            )
                        }
                        val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                        runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(mono + 5UL, 1_700_000_010u))
                        runtime.inboundFrame(gen, byteArrayOf(0x00), EngineClock(mono + 10UL, 1_700_000_010u))
                        job.await()
                    }
                }

                fun newAdvertFrame(pk: ByteArray, typeByte: Byte, name: String, advertSecs: UInt): ByteArray =
                    byteArrayOf(0x8A.toByte()) + pk + byteArrayOf(typeByte, 0x00, 0xFF.toByte()) +
                        ByteArray(64) + padBytes(name, 32) + putU32Le(advertSecs) +
                        putU32Le(37_780_000u) + putU32Le((-122_420_000).toUInt()) + putU32Le(advertSecs)

                runtime.inboundFrame(gen, newAdvertFrame(pkMerged, 3, "AdminRoom", 1_700_000_012u), EngineClock(2_100UL, 1_700_000_012u))
                runtime.inboundFrame(gen, newAdvertFrame(pkUnknown, 0x7F, "MysteryNode", 1_700_000_013u), EngineClock(2_110UL, 1_700_000_013u))
                runtime.prepareForBackground(500u, 2_120UL, 1_700_000_013u)

                val dir = runtime.fetchMeshNodeDirectory(radioId)
                assertEquals(3, dir.entries.size)
                val merged = runtime.fetchMeshNodeByPublicKey(radioId, pkMerged)!!
                assertEquals(MeshNodeSource.MERGED, merged.source)
                assertEquals(ContactNodeType.Room, merged.nodeType)
                val mergedContactId = merged.contactId!!
                val unknownNode = runtime.fetchMeshNodeByPublicKey(radioId, pkUnknown)!!
                assertEquals(MeshNodeSource.DISCOVERED_ONLY, unknownNode.source)
                assertEquals(ContactNodeType.Unknown(0x7Fu), unknownNode.nodeType)

                val amb = runtime.fetchMeshNodeByPrefix(radioId, byteArrayOf(0x72)) as MeshNodePrefixMatch.Ambiguous
                assertEquals(2, amb.v1.size)
                val uniq = runtime.fetchMeshNodeByPrefix(radioId, byteArrayOf(0x71)) as MeshNodePrefixMatch.Unique
                assertEquals(MeshNodeSource.SAVED_CONTACT, uniq.v1.source)
                assertEquals(ContactNodeType.Repeater, uniq.v1.nodeType)

                // RoutingHashWidth on setPathHashMode & TraceHashWidth + isAutoReturn on SavedTracePathDto + executeTrace
                val hashMode = runBlocking {
                    val job = async(Dispatchers.IO) {
                        runtime.setPathHashMode(RoutingHashWidth.THREE_BYTE, EngineClock(2_200UL, 1_700_000_020u), null)
                    }
                    val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(2_205UL, 1_700_000_020u))
                    runtime.inboundFrame(gen, byteArrayOf(0x00), EngineClock(2_210UL, 1_700_000_020u))
                    job.await()
                }
                assertEquals(RoutingHashWidth.THREE_BYTE, hashMode)

                val tracePathId = ByteArray(16) { 0x78 }
                runtime.applyPureStoreMutation(
                    PureStoreMutation.CreateSavedTracePath(
                        id = tracePathId,
                        radioId = radioId,
                        name = "FourByteLoop",
                        pathBytes = byteArrayOf(0x11, 0x22, 0x33, 0x44),
                        hashWidth = TraceHashWidth.FOUR_BYTE,
                        isAutoReturn = true,
                        createdDate = 1_700_000_021.0,
                        initialRun = null,
                    ),
                )
                val savedTraces = runtime.fetchSavedTracePaths(FfiSavedTracePathQuery.ById(tracePathId))
                assertEquals(1, savedTraces.size)
                assertEquals(TraceHashWidth.FOUR_BYTE, savedTraces[0].hashWidth)
                assertTrue(savedTraces[0].isAutoReturn)

                val eightByteTraceId = ByteArray(16) { 0x79 }
                runtime.applyPureStoreMutation(
                    PureStoreMutation.CreateSavedTracePath(
                        id = eightByteTraceId,
                        radioId = radioId,
                        name = "EightByteLoop",
                        pathBytes = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte()),
                        hashWidth = TraceHashWidth.EIGHT_BYTE,
                        isAutoReturn = false,
                        createdDate = 1_700_000_022.0,
                        initialRun = null,
                    ),
                )
                val savedEightTraces = runtime.fetchSavedTracePaths(FfiSavedTracePathQuery.ById(eightByteTraceId))
                assertEquals(1, savedEightTraces.size)
                assertEquals(TraceHashWidth.EIGHT_BYTE, savedEightTraces[0].hashWidth)
                assertFalse(savedEightTraces[0].isAutoReturn)

                val sentFrame = byteArrayOf(0x06, 0x00, 0x00, 0x00, 0x00, 0x00) + putU32Le(1_500u)
                val traceOut = runBlocking {
                    val job = async(Dispatchers.IO) {
                        runtime.executeTrace(
                            radioId, 0x5566_7788u, TraceHashWidth.FOUR_BYTE,
                            byteArrayOf(0x11, 0x22, 0x33, 0x44), TraceExecutionMode.PATH_TRACE,
                            EngineClock(2_300UL, 1_700_000_025u), 0u, null,
                        )
                    }
                    val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    assertEquals(2.toByte(), sf.bytes[9])
                    runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(2_305UL, 1_700_000_025u))
                    runtime.inboundFrame(gen, sentFrame, EngineClock(2_308UL, 1_700_000_025u))
                    val traceReply = byteArrayOf(0x89.toByte(), 0x00, 0x04, 0x02) +
                        putU32Le(0x5566_7788u) + putU32Le(0u) +
                        byteArrayOf(0x11, 0x22, 0x33, 0x44, 24, 12)
                    runtime.inboundFrame(gen, traceReply, EngineClock(2_350UL, 1_700_000_025u))
                    job.await()
                } as TraceExecutionOutput.TraceData
                assertEquals(2, traceOut.trace.path.size)
                val hop0 = traceOut.trace.path[0] as TraceHopEntry.Intermediate
                assertArrayEquals(byteArrayOf(0x11, 0x22, 0x33, 0x44), hop0.hopHash)
                assertEquals(24.toByte(), hop0.snrQuarterDb)
                assertEquals(TraceHopEntry.LocalReceiverSnr(12), traceOut.trace.path[1])

                // FloodScope on ChannelDto + SetChannelFloodScope
                val publicCh = runtime.fetchChannel(FfiChannelQuery.ByIndex(radioId, 0u))!!
                assertEquals(FloodScope.Inherit, publicCh.floodScope)
                val scopedCh = runtime.updateChannelPreferencesReturning(
                    ChannelId.fromBytes(publicCh.id),
                    null,
                    null,
                    FloodScope.Named("bay-area"),
                )!!
                assertEquals(FloodScope.Named("bay-area"), scopedCh.floodScope)
                runtime.applyEngineMutation(
                    EngineStoreMutation.AddKnownRegion(radioId, "bay-area"),
                    2_360UL,
                    1_700_000_026u,
                )
                observer.drainAll()
                runtime.applyEngineMutation(
                    EngineStoreMutation.RemoveKnownRegion(radioId, "bay-area"),
                    2_370UL,
                    1_700_000_027u,
                )
                assertNotNull(observer.waitDirtyScopes { (it.toInt() and 0x04) != 0 })
                val resetCh = runtime.fetchChannel(FfiChannelQuery.ById(ChannelId.fromBytes(publicCh.id)))!!
                assertEquals(FloodScope.Inherit, resetCh.floodScope)

                // Admin RoomMembership supports remote CLI and non-deleting disconnect
                val roomLogin = runBlocking {
                    val job = async(Dispatchers.IO) {
                        runtime.loginRemote(
                            FfiRemoteLoginTarget.JoinRoom(
                                mergedContactId,
                                LoginPasswordSource.Explicit("room-adm".toByteArray()),
                                LoginPasswordPersistence.StoreOrDelete(true),
                                false,
                            ),
                            null,
                            EngineClock(2_400UL, 1_700_000_030u),
                            null,
                        )
                    }
                    val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(2_405UL, 1_700_000_030u))
                    runtime.inboundFrame(gen, sentFrame, EngineClock(2_408UL, 1_700_000_030u))
                    runtime.inboundFrame(
                        gen,
                        byteArrayOf(0x85.toByte(), 0x01) + pkMerged.copyOfRange(0, 6) + byteArrayOf(0x02, 0x01),
                        EngineClock(2_410UL, 1_700_000_030u),
                    )
                    job.await()
                }
                assertTrue(roomLogin.isAdmin)

                val cliReply = runBlocking {
                    val job = async(Dispatchers.IO) {
                        runtime.sendRemoteCli(
                            FfiCliTarget.RemoteAdminTarget(roomLogin.id, false),
                            "get name",
                            1_000UL,
                            EngineClock(2_500UL, 1_700_000_035u),
                            null,
                        )
                    }
                    val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(2_505UL, 1_700_000_035u))
                    runtime.inboundFrame(gen, sentFrame, EngineClock(2_508UL, 1_700_000_035u))
                    val sentText = sf.bytes.copyOfRange(13, sf.bytes.size).toString(Charsets.UTF_8)
                    val prefix = if (sentText.length >= 3 && sentText[2] == ' ') sentText.substring(0, 3) else ""
                    val replyFrame = byteArrayOf(0x10, 12, 0, 0) + pkMerged.copyOfRange(0, 6) +
                        byteArrayOf(0x01, 0x01) + putU32Le(1_700_000_036u) +
                        "$prefix> AdminRoom".toByteArray(Charsets.UTF_8)
                    runtime.inboundFrame(gen, replyFrame, EngineClock(2_510UL, 1_700_000_035u))
                    job.await()
                }
                assertEquals("> AdminRoom", cliReply)

                runtime.dispatchSessionAction(
                    FfiSessionAction.LogoutRemoteNode(roomLogin.id),
                    EngineClock(2_600UL, 1_700_000_040u),
                )
                assertNotNull(observer.waitTransport { it is TransportDirective.SendFrame && it.bytes.firstOrNull() == 0x1D.toByte() })
                assertNotNull(observer.waitFor {
                    it is PushEvent.RoomMembershipUpdated &&
                        it.roomMembershipId.contentEquals(roomLogin.id) &&
                        !it.isConnected
                })
                val roomsAfterDisc = runtime.fetchRoomMemberships(FfiRoomMembershipQuery.ById(roomLogin.id))
                assertEquals(1, roomsAfterDisc.size)
                assertFalse(roomsAfterDisc[0].isConnected)

                // PresetLocation & TranslationTargetPreference round-trip on BackupUserDefaultsDto
                val prefs = BackupUserDefaultsDto(
                    appColorSchemePreference = "dark",
                    autoDeleteStaleNodesDays = null, autoPlayGifs = null, discoverySortOrder = null,
                    dmDirectAttempts = null, dmFloodAttempts = null, frequentEmojis = null,
                    hasCompletedOnboarding = null, hasSeenRepeaterDragHint = null,
                    linkPreviewsAutoResolveChannels = null, linkPreviewsAutoResolveDm = null,
                    linkPreviewsEnabled = null, liveActivityEnabled = null, lowBatteryThreshold = null,
                    mapClusteringEnabled = null, mapColorSchemePreference = null, mapFilterMainMap = null,
                    mapFilterNeighborSnr = null, mapFilterTracePath = null, mapNorthLocked = null,
                    mapShowGrid = null, mapShowLabels = null, mapStyleSelection = null, nodesSortOrder = null,
                    notificationBadgeEnabled = null, notificationSoundEnabled = null,
                    notifyChannelMessages = null, notifyContactMessages = null, notifyLowBattery = null,
                    notifyNewContacts = null, notifyNewContactsContact = null, notifyNewContactsRepeater = null,
                    notifyNewContactsRoom = null, notifyReactions = null, notifyRoomMessages = null,
                    presetLocation = PresetLocation("CA", "US", "us-ca-sf", PresetLocationSource.MANUAL),
                    quickRepliesPreferences = null, recentEmojis = null, remoteFloodFallback = null,
                    replyWithQuote = null, rxLogFilter = null, selectedThemeId = null,
                    showDiscoveredNodesOnMap = null, showIncomingHeardCount = null, showIncomingHopCount = null,
                    showIncomingPath = null, showIncomingRegion = null, showIncomingSendTime = null,
                    showInlineImages = null, showMapPreviewThumbnails = null, tracePathViewMode = null,
                    translationOffersEnabled = true,
                    translationTargetPreference = TranslationTargetPreference.Language("es"),
                )
                val backupFile = File(tmp, "prefs4b.mc1backup")
                val cancel = FfiCancelToken()
                val exported = runtime.exportBackupToPath(
                    backupFile.absolutePath, 1_700_000_050.0, "2.0.0", "200", prefs, cancel,
                )
                assertEquals(prefs.presetLocation, exported.userDefaults?.presetLocation)
                assertEquals(TranslationTargetPreference.Language("es"), exported.userDefaults?.translationTargetPreference)
                val staged = runtime.stageBackupFromPath(backupFile.absolutePath, cancel)
                try {
                    assertEquals(prefs.presetLocation, staged.manifest().userDefaults?.presetLocation)
                    assertEquals(TranslationTargetPreference.Language("es"), staged.manifest().userDefaults?.translationTargetPreference)
                } finally {
                    staged.cancel()
                }
            } finally {
                runtime.shutdown()
                runtime.close()
            }
        }
    }

    @Test
    fun typedRemoteCliRxPulseStreamingGateAndLockGatedSecretRotation() {
        initLogging()
        withTempDirs("mc1-ffi-kotlin-typed-") { _, dbDir, stagingDir ->
            val observer = RecordingObserver()
            val secrets = ScopedSecretStore()
            val runtime = Mc1Runtime.open(dbDir, stagingDir, observer, secrets)
            try {
                val (gen, radioId) = connectHandshake(
                    runtime,
                    observer,
                    ByteArray(16) { 0xE1.toByte() },
                    ByteArray(32) { 0xE2.toByte() },
                    "TypedKotlinRadio",
                )
                observer.drainAll()

                // Default streaming disabled: pulse emits with 0 entries and 0 spurious RX_LOG dirty bit.
                runtime.inboundFrame(
                    gen,
                    byteArrayOf(0x88.toByte(), 20, (-70).toByte(), 0x11, 0x00) + ByteArray(32) { 0x25 },
                    EngineClock(2_000UL, 1_700_000_050u),
                )
                val pulse1 = observer.waitRxPulse()
                assertNotNull(pulse1)
                assertEquals(radioId, pulse1!!.radioId)
                assertEquals(1_700_000_050L * 1_000L, pulse1.receivedAtMs)
                assertEquals(0, observer.snapshotRxLogEntriesCount())
                assertTrue(observer.snapshotDirtyScopes().all { (it.toInt() and 0x40) == 0 })

                observer.drainAll()
                runtime.setRxLogStreamingEnabled(true)
                runtime.inboundFrame(
                    gen,
                    byteArrayOf(0x88.toByte(), 24, (-65).toByte(), 0x11, 0x00) + ByteArray(32) { 0x26 },
                    EngineClock(2_010UL, 1_700_000_051u),
                )
                val pulse2 = observer.waitRxPulse()
                val entry2 = observer.waitRxLogEntry()
                assertNotNull(pulse2)
                assertNotNull(entry2)
                assertArrayEquals(pulse2!!.entryId, entry2!!.id)
                assertTrue(observer.snapshotDirtyScopes().all { (it.toInt() and 0x40) == 0 })
                runtime.setRxLogStreamingEnabled(false)

                observer.drainAll()
                runtime.applyPureStoreMutation(PureStoreMutation.ClearRxLogEntries(radioId))
                assertNotNull(observer.waitDirtyScopes { (it.toInt() and 0x40) != 0 })

                // GetDeviceGpsState & RepairTelemetryBaseGrants.
                val gps = runBlocking {
                    val job = async(Dispatchers.IO) {
                        runtime.getDeviceGpsState(EngineClock(2_100UL, 1_700_000_060u), null)
                    }
                    val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(2_105UL, 1_700_000_060u))
                    runtime.inboundFrame(gen, byteArrayOf(0x15) + "gps:1".toByteArray(Charsets.UTF_8), EngineClock(2_108UL, 1_700_000_060u))
                    job.await()
                }
                assertTrue(gps.isSupported && gps.isEnabled)
                runBlocking {
                    assertTrue(runtime.repairTelemetryBaseGrants(EngineClock(2_110UL, 1_700_000_061u), null).isEmpty())
                }

                // Add Room contact, login as admin, test typed CLI ops + secret rotation + lock gate.
                val roomPkBytes = ByteArray(32) { 0xE5.toByte() }
                val roomPk = PublicKey.fromBytes(roomPkBytes)
                runBlocking {
                    val job = async(Dispatchers.IO) {
                        runtime.applyRadioWrite(
                            FfiRadioWrite.AddContact(
                                MeshContact(
                                    publicKey = roomPkBytes,
                                    contactType = ContactType.Room,
                                    flags = ContactFlags(0),
                                    outPath = MeshPath(0u, ByteArray(0)),
                                    advertisedName = "TypedRoom",
                                    lastAdvertisementSecs = 0u,
                                    latitudeE6 = 0,
                                    longitudeE6 = 0,
                                    lastModifiedSecs = 0u,
                                ),
                            ),
                            EngineClock(2_200UL, 1_700_000_070u),
                        )
                    }
                    val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(2_205UL, 1_700_000_070u))
                    runtime.inboundFrame(gen, byteArrayOf(0x00), EngineClock(2_208UL, 1_700_000_070u))
                    job.await()
                }

                val roomContact = runtime.fetchContact(FfiContactQuery.ByPublicKey(radioId, roomPkBytes))!!
                val sentFrame = byteArrayOf(0x06, 0x00, 1, 2, 3, 4) + putU32Le(1_000u)
                val login = runBlocking {
                    val job = async(Dispatchers.IO) {
                        runtime.loginRemote(
                            FfiRemoteLoginTarget.JoinRoom(
                                roomContact.id,
                                LoginPasswordSource.Explicit("old-adm".toByteArray()),
                                LoginPasswordPersistence.StoreOrDelete(true),
                                false,
                            ),
                            null,
                            EngineClock(2_250UL, 1_700_000_075u),
                            null,
                        )
                    }
                    val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(2_255UL, 1_700_000_075u))
                    runtime.inboundFrame(gen, sentFrame, EngineClock(2_258UL, 1_700_000_075u))
                    runtime.inboundFrame(
                        gen,
                        byteArrayOf(0x85.toByte(), 0x01) + roomPkBytes.copyOfRange(0, 6) + byteArrayOf(0x02, 0x01),
                        EngineClock(2_260UL, 1_700_000_075u),
                    )
                    job.await()
                }
                assertTrue(login.isAdmin)
                secrets.saveSecret(SecretScope.REMOTE_ADMIN, roomPk, "old-adm".toByteArray())
                secrets.saveSecret(SecretScope.ROOM_MEMBER, roomPk, "old-room-pw".toByteArray())

                fun answerCli(reply: String, mono: ULong, unix: UInt) {
                    val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(mono + 5UL, unix))
                    runtime.inboundFrame(gen, sentFrame, EngineClock(mono + 8UL, unix))
                    val sentText = sf.bytes.copyOfRange(13, sf.bytes.size).toString(Charsets.UTF_8)
                    val prefix = if (sentText.length >= 3 && sentText[2] == '|') sentText.substring(0, 3) else ""
                    val replyFrame = byteArrayOf(0x10, 12, 0, 0) + roomPkBytes.copyOfRange(0, 6) +
                        byteArrayOf(0x01, 0x01) + putU32Le(unix + 1u) +
                        "$prefix$reply".toByteArray(Charsets.UTF_8)
                    runtime.inboundFrame(gen, replyFrame, EngineClock(mono + 10UL, unix))
                }

                val guestPw = runBlocking {
                    val job = async(Dispatchers.IO) {
                        runtime.getRoomGuestPassword(login.id, EngineClock(2_300UL, 1_700_000_080u), null)
                    }
                    answerCli("> guest-pw", 2_300UL, 1_700_000_080u)
                    job.await()
                }
                assertEquals("guest-pw", guestPw.toString(Charsets.UTF_8))

                runBlocking {
                    val job = async(Dispatchers.IO) {
                        runtime.changeRemoteAdminPassword(
                            login.id,
                            "new-adm".toByteArray(),
                            EngineClock(2_350UL, 1_700_000_085u),
                            null,
                        )
                    }
                    answerCli("password now: new-adm", 2_350UL, 1_700_000_085u)
                    job.await()
                }
                assertNull(secrets.getString(SecretScope.ROOM_MEMBER, roomPk))
                assertEquals("old-adm", secrets.getString(SecretScope.REMOTE_ADMIN, roomPk))

                runtime.handleDeviceLocked(2_400UL, 1_700_000_090u)
                assertThrows(FfiException.DeviceLocked::class.java) {
                    runBlocking {
                        runtime.getRoomGuestPassword(login.id, EngineClock(2_410UL, 1_700_000_091u), null)
                    }
                }
            } finally {
                runtime.shutdown()
                runtime.close()
            }
        }
    }

    @Test
    fun wave5CodecsKeygenDecoupledSecretsAndV2Surface() {
        initLogging()
        // 1. Codecs
        assertEquals(MeasurementSystem.METRIC, measurementSystemForLocale("en-GB"))
        assertEquals(MeasurementSystem.IMPERIAL, measurementSystemForLocale("en-US"))
        val fmt = QuickReplyPathFormat(
            QuickReplyCodecPathSeparator.COMMA,
            true,
            QuickReplyCodecZeroHopStyle.DIRECT,
        )
        val snrTpl = QuickReplyTemplate(
            "snr",
            QuickReplyCodecTemplateKind.MESSAGE_REPLY,
            listOf(QuickReplySegment.Token(QuickReplyCodecToken.SNR)),
        )
        val nanCtx = sampleQuickReplyContext(
            QuickReplyCodecTemplateKind.MESSAGE_REPLY,
            0,
            MeasurementSystem.METRIC,
        ).copy(snr = Double.NaN)
        assertEquals(
            QuickReplyResolution.Unavailable(QuickReplyCodecToken.SNR),
            resolveQuickReplyDetailed(snrTpl, nanCtx, fmt),
        )
        val roundCtx = nanCtx.copy(snr = 0.05)
        assertEquals(QuickReplyResolution.Resolved("+0.1 dB"), resolveQuickReplyDetailed(snrTpl, roundCtx, fmt))

        assertEquals(0x95u.toUByte(), encodePathLen(3u, 30u))
        // Regression witness for high-bit byte scalars (>= 0x80) across Darwin arm64 JNA ABI.
        assertEquals(PathLenDecoded(hashSize = 3u, hopCount = 0u, byteLength = 0u), decodePathLen(0x80u))
        assertEquals(PathLenDecoded(hashSize = 3u, hopCount = 2u, byteLength = 6u), decodePathLen(0x82u))
        assertNull(decodePathLen(0xC0u))
        assertNull(decodePathLen(0xFFu))
        assertEquals(2u.toUByte(), pathHashMode(0x80u))
        assertEquals(2u.toUByte(), pathHashMode(0x82u))
        assertEquals(3u.toUByte(), pathHashMode(0xC0u))
        assertEquals(3u.toUByte(), pathHashMode(0xFFu))
        val threeByteRoute = decodeOutboundRoute(0x82u, byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06))
        assertTrue(threeByteRoute is OutboundRoute.Direct && threeByteRoute.hashWidth == RoutingHashWidth.THREE_BYTE)
        val parsedMsg = parseChannelMessage("Alice:  \nhello\n  \t")!!
        assertEquals("Alice", parsedMsg.senderName)
        assertEquals("\nhello\n", parsedMsg.messageText)

        assertEquals(21, allOcvPresetInfos().size)
        val liIon = ocvPresetInfo(OcvPreset.LI_ION)
        val pct = estimateBatteryPercent(3_900u, liIon.ocvMillivolts).toInt()
        assertTrue(pct in 50..90)
        assertEquals("CM87ss", encodeMaidenhead(37.7749, -122.4194, MaidenheadPrecision.SUBSQUARE))

        val locales = mecpSupportedLocales()
        assertEquals(12, locales.size)
        assertTrue(locales.any { it.stem == "ko" })
        assertTrue(mecpDisplayText("MECP/1/R03 15", "ko").contains("15"))

        // 2. Distinct keygen errors
        val keyCancel = FfiCancelToken()
        val seed = Seed32(ByteArray(32) { 0x42 })
        assertThrows(FfiException.KeygenInvalidPrefix::class.java) {
            generateVanityKeypair(seed, "ZZZZ", keyCancel)
        }
        assertThrows(FfiException.KeygenReservedPrefix::class.java) {
            generateVanityKeypair(seed, "00", keyCancel)
        }
        assertThrows(FfiException.KeygenReservedPrefix::class.java) {
            generateVanityKeypair(seed, "FF", keyCancel)
        }

        // 3. Decoupled FfiSecretStore + V2 surface
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val latchSecrets = object : FfiSecretStore {
            override fun loadSecret(scope: SecretScope, publicKey: PublicKey): FfiSecretLoadResult = FfiSecretLoadResult.NotFound
            override fun saveSecret(scope: SecretScope, publicKey: PublicKey, secretUtf8: ByteArray): FfiSecretWriteResult {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                return FfiSecretWriteResult.Ok
            }
            override fun deleteSecret(scope: SecretScope, publicKey: PublicKey): FfiSecretWriteResult = FfiSecretWriteResult.Ok
        }

        withTempDirs("mc1-ffi-kotlin-w5-") { _, dbDir, stagingDir ->
            val observer = RecordingObserver()
            val runtime = Mc1Runtime.open(dbDir, stagingDir, observer, latchSecrets)
            try {
                val (gen, radioId) = connectHandshake(runtime, observer, ByteArray(16) { 0x51 }, ByteArray(32) { 0x52 }, "Wave5Kotlin")
                observer.drainAll()

                val alicePk = ByteArray(32) { 0x61 }
                val roomPk = ByteArray(32) { 0x62 }
                fun addContact(pk: ByteArray, type: ContactType, name: String, mono: ULong) {
                    runBlocking {
                        val job = async(Dispatchers.IO) {
                            runtime.applyRadioWrite(
                                FfiRadioWrite.AddContact(
                                    MeshContact(pk, type, 0u.toUByte(), MeshPath(0u.toUByte(), ByteArray(0)), name, 0u, 0, 0, 0u),
                                ),
                                EngineClock(mono, 1_700_000_100u),
                            )
                        }
                        val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                        runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(mono + 5UL, 1_700_000_100u))
                        runtime.inboundFrame(gen, byteArrayOf(0x00), EngineClock(mono + 8UL, 1_700_000_100u))
                        job.await()
                    }
                }
                addContact(alicePk, ContactType.Chat, "Alice", 2_000UL)
                addContact(roomPk, ContactType.Room, "W5Room", 2_020UL)
                val alice = runtime.fetchContact(FfiContactQuery.ByPublicKey(radioId, alicePk))!!
                val roomContact = runtime.fetchContact(FfiContactQuery.ByPublicKey(radioId, roomPk))!!
                val pubCh = runtime.fetchChannel(FfiChannelQuery.ByIndex(radioId, 0u.toUByte()))!!

                val login = runBlocking {
                    val job = async(Dispatchers.IO) {
                        runtime.loginRemote(
                            FfiRemoteLoginTarget.JoinRoom(
                                roomContact.id,
                                LoginPasswordSource.Explicit("pw".toByteArray()),
                                LoginPasswordPersistence.StoreOrDelete(true),
                                false,
                            ),
                            null,
                            EngineClock(2_100UL, 1_700_000_105u),
                            null,
                        )
                    }
                    val sf = observer.waitTransport { it is TransportDirective.SendFrame } as TransportDirective.SendFrame
                    runtime.writeCompleted(gen, sf.writeId, WriteOutcome.ACKED, EngineClock(2_105UL, 1_700_000_105u))
                    runtime.inboundFrame(gen, byteArrayOf(0x06, 0x00, 1, 2, 3, 4) + putU32Le(1_000u), EngineClock(2_108UL, 1_700_000_105u))
                    runtime.inboundFrame(gen, byteArrayOf(0x85.toByte(), 0x00) + roomPk.copyOfRange(0, 6) + byteArrayOf(0x02, 0x01), EngineClock(2_110UL, 1_700_000_105u))
                    assertTrue(entered.await(5, TimeUnit.SECONDS))

                    runtime.tick(EngineClock(2_150UL, 1_700_000_106u))
                    assertEquals(1, runtime.fetchConversationListSnapshot(radioId).rooms.size)
                    release.countDown()
                    job.await()
                }
                assertEquals(SecretScope.ROOM_MEMBER, login.scope)

                val aliceCid = one.meshcore.rustffi.ContactId.fromBytes(alice.id)
                val pubChId = one.meshcore.rustffi.ChannelId.fromBytes(pubCh.id)
                runtime.inboundFrame(
                    gen,
                    byteArrayOf(0x07) + alicePk.copyOfRange(0, 6) + byteArrayOf(0x00, 0x00) + putU32Le(1_700_000_109u) + "hi".toByteArray(Charsets.UTF_8),
                    EngineClock(2_190UL, 1_700_000_109u),
                )
                val dmOut = runtime.sendDirectMessageReturning(
                    ByteArray(16) { 0xE1.toByte() }, aliceCid, "kotlin v2 dm", 0u.toUByte(), null, false, false,
                    EngineClock(2_200UL, 1_700_000_110u),
                )
                assertEquals(1_700_000_110_000L, dmOut.createdAtMs)

                for (i in 0 until 4) {
                    val ts = (1_700_000_120 + i).toUInt()
                    runtime.inboundFrame(
                        gen,
                        byteArrayOf(0x08, 0x00, 0x00, 0x00) + putU32Le(ts) + "Alice: kotlin beacon $i".toByteArray(Charsets.UTF_8),
                        EngineClock((2_300 + i * 10).toULong(), ts),
                    )
                }
                val snap = runtime.fetchConversationListSnapshot(radioId)
                assertTrue(snap.contacts.any { it.id == aliceCid })
                assertTrue(snap.channels.any { it.id == pubChId && it.slotIndices.contentEquals(byteArrayOf(0)) })
                assertTrue(snap.rooms.any { it.id.contentEquals(login.id) })

                val sPage1 = runtime.searchConversationPage(
                    radioId, FfiConversationTarget.Channel(pubChId),
                    FfiMessageSearchFilter(rawQuery = "beacon", senderFilter = "Alice"),
                    null, 2u, null,
                )
                assertEquals(2, sPage1.hits.size)
                assertTrue(sPage1.hasMore)
                val sPage2 = runtime.searchConversationPage(
                    radioId, FfiConversationTarget.Channel(pubChId),
                    FfiMessageSearchFilter(rawQuery = "beacon", senderFilter = "Alice"),
                    sPage1.nextCursor, 2u, null,
                )
                assertEquals(2, sPage2.hits.size)
                assertFalse(sPage2.hasMore)
                assertEquals(4, runtime.searchGlobalMessagesPage(radioId, FfiMessageSearchFilter(rawQuery = "beacon"), null, 10u, null).hits.size)

                val wPage = runtime.fetchMessageWindowPage(FfiConversationKey.Channel(radioId, pubChId), FfiMessagePageDirection.BEFORE, null, 0u, 2u, null)
                assertEquals(2, wPage.messages.size)
                assertTrue(wPage.hasMore)

                observer.drainAll()
                runtime.clearConversation(radioId, FfiConversationTarget.Direct(aliceCid), EngineClock(2_400UL, 1_700_000_130u))
                val clearBatch = observer.waitBatch { batch ->
                    batch.changedConversations.any { it is FfiConversationKey.Direct && it.radioId == radioId && it.contactId.contentEquals(alice.id) } &&
                        batch.scopedInvalidations.any { it.radioId == radioId && (it.dirtyScopesBits.toInt() and 0x03) == 0x03 }
                }
                assertNotNull(clearBatch)

                val unknownId = one.meshcore.rustffi.ContactId.fromBytes(ByteArray(16) { 0xFE.toByte() })
                val removed = runtime.removeContacts(radioId, listOf(aliceCid, unknownId))
                assertEquals(listOf(aliceCid), removed.removedIds)
                assertEquals(listOf(unknownId), removed.skippedIds)
            } finally {
                release.countDown()
                runtime.shutdown()
                runtime.close()
            }
        }
    }
}
